package com.freshcheck.app.integration

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.graphics.Bitmap
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.freshcheck.app.ai.PredictionResult
import com.freshcheck.app.data.image.*
import com.freshcheck.app.data.local.database.FreshCheckDatabase
import com.freshcheck.app.data.local.entity.*
import com.freshcheck.app.data.repository.*
import com.freshcheck.app.ui.myfood.FoodStorage
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/** Generated original bytes + real preparation/ownership/bridge/provider/Room. No camera or AI claim. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class RealScannerPersistenceAndroidTest {
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var base: File
    private lateinit var context: Context
    private lateinit var db: FreshCheckDatabase
    private lateinit var repo: RoomFreshCheckRepository
    private val owners = mutableListOf<ViewModelStore>()
    private val analyses = mutableListOf<ScannerAnalysisController>()
    private val worker = Executors.newSingleThreadExecutor()

    @Before fun setup() {
        base = File(target.filesDir, "test-real-scanner-bridge-${UUID.randomUUID()}").apply { check(mkdir()) }
        val files = File(base, "files").apply { check(mkdir()) }
        val cache = File(base, "cache").apply { check(mkdir()) }
        context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
            override fun getCacheDir(): File = cache
        }
        db = Room.inMemoryDatabaseBuilder(context, FreshCheckDatabase::class.java).build()
        repo = RoomFreshCheckRepository(db)
    }
    @After fun teardown() = runBlocking {
        withContext(Dispatchers.Main) { analyses.forEach { it.close() }; owners.forEach { it.clear() } }
        // Drain test-owned preparation/disposal work before fixture teardown.
        val drained = CompletableDeferred<Unit>(); worker.execute { drained.complete(Unit) }; drained.await()
        worker.shutdown()
        db.close()
        base.deleteRecursively() // Only this fixture's generated files/database; never app data.
        Unit
    }

    private suspend fun owner(repository: FreshCheckRepository = repo): FreshCheckViewModel {
        val vm = withContext(Dispatchers.Main) {
            FreshCheckViewModel({ repository }).also { owners += ViewModelStore().apply { put("bridge-test", it) } }
        }
        withTimeout(10000) { vm.uiState.first { it.inventoryConnected } }
        return vm
    }
    private fun generated(file: File, jpeg: Boolean = false, color: Int = 0xff47a875.toInt()) {
        val pixels = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        try {
            pixels.eraseColor(color)
            file.outputStream().use { check(pixels.compress(if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { pixels.recycle() }
    }
    private data class Completed(val analysis: ScannerAnalysisController, val original: ScanSubmission,
        val image: PreparedScanImage, val borrowedSource: File)

    private suspend fun completed(request: ScanRequest, source: AcquisitionSource = AcquisitionSource.Gallery): Completed {
        val at = Instant.now().minusSeconds(2).plusNanos(123)
        val borrowed = File(base, "synthetic-${UUID.randomUUID()}").also { generated(it, source == AcquisitionSource.Camera) }
        val prepared = CompletableDeferred<PreparedScanImage>()
        val backend = AndroidImagePreparation(context, worker, ContextCompat.getMainExecutor(target),
            openSource = { borrowed.inputStream() })
        val input = if (source == AcquisitionSource.Gallery)
            ImagePreparationInput.Gallery(ImageAcquisition(request, UUID.randomUUID().toString(), source, at),
                "content://synthetic-test-only/original")
        else ImagePreparationInput.Camera(CapturedImage(request, UUID.randomUUID().toString(), at, borrowed,
            object : CaptureFiles {
                override fun create(completion: (Result<File>) -> Unit) = error("Not a camera capture test")
                override fun delete(file: File, completion: (Result<Unit>) -> Unit) {
                    // The fixture preserves the generated camera source for preservation assertions.
                    completion(Result.success(Unit))
                }
            }))
        withContext(Dispatchers.Main) {
            backend.prepare(input, java.util.concurrent.atomic.AtomicBoolean()) {
                it.fold({ image -> prepared.complete(image) }, { failure -> prepared.completeExceptionally(failure) })
            }
        }
        val image = withTimeout(10000) { prepared.await() }
        val completion = CompletableDeferred<ScanSubmission>()
        val analysis = withContext(Dispatchers.Main) {
            ScannerAnalysisController(object : ScannerAnalysisBackend {
                override fun analyze(image: PreparedScanImage) = CompletableFuture.completedFuture(
                    PredictionResult.fromScores(floatArrayOf(.1f, .2f, .7f), listOf("Fresh", "Use Soon", "Visibly Spoiled")))
                override fun close() = Unit
            }, ContextCompat.getMainExecutor(target), {}, { it.completed?.let(completion::complete) }).also {
                analyses += it; it.update(request, true); check(it.analyze(image))
            }
        }
        return Completed(analysis, withTimeout(10000) { completion.await() }, image, borrowed)
    }
    private suspend fun bridge(vm: FreshCheckViewModel,
        adapt: (ScannerPersistenceBackend) -> ScannerPersistenceBackend = { it }): RealScanPersistenceBridge =
        withContext(Dispatchers.Main) {
            vm.scannerPersistence { scope ->
                RealScanPersistenceBridge(scope, { adapt(productionScannerPersistenceBackend(context, vm, db)) },
                    { vm.scanRequests.value == it })
            }
        }
    private suspend fun save(vm: FreshCheckViewModel, b: RealScanPersistenceBridge, c: Completed): ScannerSaveState {
        withContext(Dispatchers.Main) {
            vm.onScanRequest(c.original.request)
            b.save(c.original) { c.analysis.retainForPersistence(c.original) }
        }
        return terminal(b, c.original.request.requestId)
    }
    private suspend fun terminal(b: RealScanPersistenceBridge, id: String) = withTimeout(15000) {
        b.states.first { it[id]?.phase in setOf(ScannerSavePhase.Confirmed, ScannerSavePhase.Failed,
            ScannerSavePhase.ReconciliationRequired) }.getValue(id)
    }
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private suspend fun assertPending(state: ScannerSaveState) {
        val lease = requireNotNull(state.lease)
        assertEquals(ScanImageLeaseState.Pending, success(ScanImageLeaseManager.create(context,
            InternalScanImageStore.create(context)).inspect(lease.token)).state)
    }

    @Test fun bothAcquisitionBoundariesSaveExactStandaloneHistoryAndProviderReadableOriginalBytes() = runBlocking {
        val vm = owner(); val b = bridge(vm)
        AcquisitionSource.entries.forEach { source ->
            val request = ScanRequest(UUID.randomUUID().toString(), ScanMode.BeforeBuying)
            val c = completed(request, source); val bytes = c.image.originalFile.readBytes()
            val state = save(vm, b, c)
            assertEquals(state.toString(), ScannerSavePhase.Confirmed, state.phase)
            val input = requireNotNull(state.input)
            assertSame(c.original.request, input.submission.request)
            assertEquals(c.original.scannedAt, input.submission.scannedAt)
            assertEquals(c.original.result, input.submission.result.copy(imageUri = null))
            val row = db.scanRecordDao().findByRequestId(request.requestId)!!
            assertNull(row.foodId); assertNull(row.originalFoodId)
            assertEquals(request.mode, row.mode)
            assertEquals(Instant.ofEpochMilli(c.original.scannedAt!!.toEpochMilli()), row.scannedAt)
            assertEquals(input.submission.result.imageUri, row.imageUri)
            assertEquals(FreshnessCondition.Uncertain, row.condition); assertNull(row.confidence); assertNull(row.produceId)
            val provider = ManagedScanImageProvider()
            provider.attachInfo(context, ProviderInfo().apply {
                authority = PersistentScanImagePublication.authority(context); exported = false; grantUriPermissions = false
            })
            val descriptor = provider.openFile(android.net.Uri.parse(row.imageUri), "r")!!
            val actual = android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            assertArrayEquals(bytes, actual)
            assertArrayEquals(bytes, success(InternalScanImageStore.create(context).read(input.image) { it.readBytes() }))
            assertEquals(ScanImageLeaseState.Released, success(ScanImageLeaseManager.create(context,
                InternalScanImageStore.create(context)).inspect(input.lease.token)).state)
            assertTrue(c.borrowedSource.exists())
        }
        assertTrue(db.foodItemDao().observeAll().first().isEmpty())
    }
    @Test fun existingFoodRescanAndRepeatedSaveKeepOneOriginalFoodAndOneScan() = runBlocking {
        val now = Instant.now()
        db.foodItemDao().insert(FoodItemEntity("original-food", "Synthetic existing item", null, ProduceCategory.Unknown,
            2.0, "pieces", FoodStorage.Refrigerated, LocalDate.now(), null, "", FoodStatus.Active, now, now))
        val vm = owner(); val b = bridge(vm)
        val c = completed(ScanRequest(UUID.randomUUID().toString(), ScanMode.AfterBuying, "original-food"))
        val state = save(vm, b, c); assertEquals(state.toString(), ScannerSavePhase.Confirmed, state.phase)
        withContext(Dispatchers.Main) { b.save(c.original) { error("Duplicate must not borrow another reader") } }
        val row = db.scanRecordDao().findByRequestId(c.original.request.requestId)!!
        assertEquals("original-food", row.foodId); assertEquals("original-food", row.originalFoodId)
        assertEquals(1, db.scanRecordDao().observeAll().first().size)
        assertEquals(1, db.foodItemDao().observeAll().first().size)
    }
    @Test fun missingRescanFoodCannotProduceConfirmedPersistenceOrRelease() = runBlocking {
        val vm = owner(); val b = bridge(vm)
        val c = completed(ScanRequest(UUID.randomUUID().toString(), ScanMode.AfterBuying, "missing-food"))
        val state = save(vm, b, c)
        assertEquals(ScannerSavePhase.ReconciliationRequired, state.phase)
        assertNull(db.scanRecordDao().findByRequestId(c.original.request.requestId)); assertPending(state)
        assertTrue(state.input != null); assertTrue(c.borrowedSource.exists())
    }
    @Test fun newFoodWithoutFormNeverImportsEnrollsOrCreatesRoomRows() = runBlocking {
        val vm = owner(); val b = bridge(vm)
        val c = completed(ScanRequest(UUID.randomUUID().toString(), ScanMode.AfterBuying))
        val state = save(vm, b, c)
        assertEquals(ScannerSavePhase.Failed, state.phase); assertTrue(state.message.contains("explicit"))
        assertNull(state.image); assertNull(state.lease)
        assertEquals(ScanAttemptEvidence.NotEnrolled, DurableScanAttemptJournal.create(context).inspect(c.original.request.requestId))
        assertTrue(db.scanRecordDao().observeAll().first().isEmpty())
        assertTrue(db.foodItemDao().observeAll().first().isEmpty())
    }
    @Test fun validButChangedOriginalBytesFailPreparedMetadataComparisonWithoutRoomOrLease() = runBlocking {
        val vm = owner(); val b = bridge(vm)
        val c = completed(ScanRequest(UUID.randomUUID().toString(), ScanMode.BeforeBuying))
        generated(c.image.originalFile, color = 0xffdb635c.toInt()) // Only this synthetic source is changed.
        val state = save(vm, b, c)
        assertEquals(ScannerSavePhase.Failed, state.phase); assertNotNull(state.image); assertNull(state.lease)
        success(InternalScanImageStore.create(context).verify(state.image!!))
        assertNull(db.scanRecordDao().findByRequestId(c.original.request.requestId))
    }
    @Test fun missingOriginalFailsWithoutInventingManagedReferenceOrRoomSuccess() = runBlocking {
        val vm = owner(); val b = bridge(vm)
        val c = completed(ScanRequest(UUID.randomUUID().toString(), ScanMode.BeforeBuying))
        val preserved = File(base, "preserved-original")
        check(c.image.originalFile.renameTo(preserved)) // Simulated unavailable cache entry; original bytes retained.
        val state = save(vm, b, c)
        assertEquals(ScannerSavePhase.Failed, state.phase); assertNull(state.input)
        assertTrue(preserved.exists()); assertNull(db.scanRecordDao().findByRequestId(c.original.request.requestId))
    }
    @Test fun failedPublicationPreservesRealFreshEnrollmentAndPendingLeaseWithoutSaving() = runBlocking {
        val vm = owner(); val b = bridge(vm) { it.copy(publisher = object : ScanImageUriPublisher {
            override suspend fun publish(image: ManagedScanImage): ScanImageResult<String> =
                ScanImageResult.Failure(ScanImageError.IdentityUnavailable, "Synthetic unavailable registry")
        }) }
        val c = completed(ScanRequest(UUID.randomUUID().toString(), ScanMode.BeforeBuying))
        val state = save(vm, b, c)
        assertEquals(ScannerSavePhase.ReconciliationRequired, state.phase); assertPending(state)
        assertEquals(ScanAttemptEvidence.Ready(state.lease!!),
            DurableScanAttemptJournal.create(context).inspect(c.original.request.requestId))
        assertNull(db.scanRecordDao().findByRequestId(c.original.request.requestId))
    }
    @Test fun lostRoomAcknowledgementIsReadOnlyInspectableAndFreshOwnerCannotReplay() = runBlocking {
        val lost = object : FreshCheckRepository by repo {
            override suspend fun saveScan(submission: ScanSubmission, scannedAt: Instant): DatabaseResult<String> {
                check(repo.saveScan(submission, scannedAt) is DatabaseResult.Success)
                return DatabaseResult.Failure(DatabaseError.Storage, "Synthetic lost acknowledgement after real commit")
            }
        }
        val vm = owner(lost); val b = bridge(vm)
        val c = completed(ScanRequest(UUID.randomUUID().toString(), ScanMode.BeforeBuying))
        val state = save(vm, b, c)
        assertEquals(ScannerSavePhase.ReconciliationRequired, state.phase); assertPending(state)
        assertNotNull(db.scanRecordDao().findByRequestId(c.original.request.requestId))
        withContext(Dispatchers.Main) { b.inspect(c.original.request.requestId) }
        val inspected = withTimeout(10000) { b.states.first { it[c.original.request.requestId]?.recovery != null }
            .getValue(c.original.request.requestId) }
        assertTrue(inspected.exactRecovery!!.commit is ScanCommitInspection.ExactMatch)
        assertEquals(ScannerSavePhase.ReconciliationRequired, inspected.phase)
        val freshOwner = owner(); val fresh = bridge(freshOwner)
        val replacement = completed(c.original.request)
        val blocked = save(freshOwner, fresh, replacement)
        assertEquals(ScannerSavePhase.ReconciliationRequired, blocked.phase); assertNull(blocked.image)
        assertEquals(1, db.scanRecordDao().observeAll().first().size)
        assertPending(state); assertTrue(c.borrowedSource.exists())
    }
    @Test fun scannerDisposalDuringRealImportWaitKeepsOriginalReadableUntilImportTerminates() = runBlocking {
        val vm = owner()
        val entered = CompletableDeferred<Unit>(); val proceed = CompletableDeferred<Unit>()
        val b = bridge(vm) { ports -> ports.copy(images = object : ScanImageStore by ports.images {
            override suspend fun importImage(request: ImageImportRequest): ScanImageResult<ManagedScanImage> {
                entered.complete(Unit); proceed.await()
                return ports.images.importImage(request)
            }
        }) }
        val c = completed(ScanRequest(UUID.randomUUID().toString(), ScanMode.BeforeBuying))
        withContext(Dispatchers.Main) {
            vm.onScanRequest(c.original.request)
            b.save(c.original) { c.analysis.retainForPersistence(c.original) }
        }
        withTimeout(10000) { entered.await() }
        withContext(Dispatchers.Main) { c.analysis.close() }
        assertTrue(c.image.originalFile.exists())
        proceed.complete(Unit)
        val state = terminal(b, c.original.request.requestId)
        assertEquals(state.toString(), ScannerSavePhase.Confirmed, state.phase)
        success(InternalScanImageStore.create(context).verify(state.image!!))
    }
}
