package com.freshcheck.app.data.image

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.freshcheck.app.data.local.database.FreshCheckDatabase
import com.freshcheck.app.data.local.entity.*
import com.freshcheck.app.data.repository.*
import com.freshcheck.app.integration.*
import com.freshcheck.app.ui.myfood.FoodStorage
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.time.*
import java.util.UUID

/** Generated PNGs, isolated filesDir, in-memory Room and real ViewModel acceptance only. */
@RunWith(AndroidJUnit4::class)
class ManagedScanPersistenceAndroidTest {
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var base: File
    private lateinit var context: Context
    private lateinit var db: FreshCheckDatabase
    private lateinit var repo: RoomFreshCheckRepository
    private val owners = mutableListOf<ViewModelStore>()
    @Before fun setup() {
        base = File(target.filesDir, "test-coordinated-scan-${UUID.randomUUID()}").apply { check(mkdir()) }
        context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = base
            override fun getApplicationContext(): Context = this
        }
        db = Room.inMemoryDatabaseBuilder(context, FreshCheckDatabase::class.java).build()
        repo = RoomFreshCheckRepository(db)
    }
    @After fun close() = runBlocking {
        withContext(Dispatchers.Main) { owners.forEach { it.clear() } }
        db.close()
        base.deleteRecursively() // Only this test-created synthetic directory.
        Unit
    }
    private suspend fun owner(repository: FreshCheckRepository = repo): FreshCheckViewModel {
        val vm = withContext(Dispatchers.Main) {
            FreshCheckViewModel({ repository }).also { owners += ViewModelStore().apply { put("test-owner", it) } }
        }
        withTimeout(5000) { vm.uiState.first { it.inventoryConnected } }
        return vm
    }
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private suspend fun input(mode: ScanMode = ScanMode.BeforeBuying, foodId: String? = null): ManagedScanSave {
        val source = File(base, "generated-${UUID.randomUUID()}.png")
        val bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        try { FileOutputStream(source).use { bitmap.eraseColor(0xff47a875.toInt()); check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
        val images = InternalScanImageStore.create(context)
        val request = ScanRequest(UUID.randomUUID().toString(), mode, foodId)
        val image = success(images.importImage(ImageImportRequest(Uri.fromFile(source).toString(), request.requestId)))
        val lease = success(ScanImageLeaseManager.create(context, images).acquire(request.requestId, image))
        val uri = success(PersistentScanImagePublication.create(context).publish(image))
        val submission = ScanSubmission(request, AnalysisResult("Synthetic produce", ProduceCategory.Unknown,
            FreshnessCondition.Uncertain, imageUri = uri), Instant.now().minusSeconds(1))
        val details = if (mode == ScanMode.AfterBuying && foodId == null) FoodCreationDetails(
            "Confirmed synthetic produce", ProduceCategory.Unknown, 2.0, "pieces", FoodStorage.Refrigerated, LocalDate.now()) else null
        return ManagedScanSave(submission, image, lease, details)
    }
    private suspend fun accept(vm: FreshCheckViewModel, input: ManagedScanSave) {
        withContext(Dispatchers.Main) { vm.onScanRequest(input.submission.request) }
        assertEquals(AnalysisAcceptance.Accepted, vm.acceptAnalysis(input.submission))
    }
    private fun leases() = ScanImageLeaseManager.create(context, InternalScanImageStore.create(context))
    private fun snapshotFiles() = base.walkTopDown().filter { it.isFile }.associate {
        it.relativeTo(base).path to java.util.Base64.getEncoder().encodeToString(it.readBytes())
    }

    @Test fun acceptedStandaloneSaveConfirmsRoomAndDurablyReleasesWithoutDeletingBytes() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val result = ManagedScanPersistenceCoordinator.create(context, vm, db).save(input)
        assertTrue(result.toString(), result is ManagedScanSaveResult.Confirmed)
        val row = db.scanRecordDao().findByRequestId(input.submission.request.requestId)!!
        assertNull(row.foodId)
        assertEquals(input.submission.result.imageUri, row.imageUri)
        assertEquals(Instant.ofEpochMilli(input.submission.scannedAt!!.toEpochMilli()), row.scannedAt)
        assertEquals(ScanImageLeaseState.Released, success(leases().inspect(input.lease.token)).state)
        success(InternalScanImageStore.create(context).verify(input.image))
    }
    @Test fun existingFoodRescanPreservesTheSameFoodIdentity() = runBlocking {
        val now = Instant.now()
        db.foodItemDao().insert(FoodItemEntity("existing-food", "Synthetic existing food", null, ProduceCategory.Unknown,
            1.0, "piece", FoodStorage.Refrigerated, LocalDate.now(), null, "", FoodStatus.Active, now, now))
        val vm = owner(); val input = input(ScanMode.AfterBuying, "existing-food"); accept(vm, input)
        val result = ManagedScanPersistenceCoordinator.create(context, vm, db).save(input) as ManagedScanSaveResult.Confirmed
        assertEquals("existing-food", result.receipt.foodId)
        val row = db.scanRecordDao().findByRequestId(input.submission.request.requestId)!!
        assertEquals("existing-food", row.foodId); assertEquals("existing-food", row.originalFoodId)
        assertEquals(1, db.foodItemDao().observeAll().first().size)
        assertEquals(ScanImageLeaseState.Released, success(leases().inspect(input.lease.token)).state)
    }
    @Test fun acceptedCreationCommitsOneLinkedPairAndConfirmsReturnedIds() = runBlocking {
        val vm = owner(); val input = input(ScanMode.AfterBuying); accept(vm, input)
        val result = ManagedScanPersistenceCoordinator.create(context, vm, db).save(input) as ManagedScanSaveResult.Confirmed
        val row = db.scanRecordDao().findByRequestId(input.submission.request.requestId)!!
        val food = db.foodItemDao().findById(result.receipt.foodId!!)!!
        assertEquals(food.id, row.foodId); assertEquals(food.id, row.originalFoodId)
        assertEquals(input.newFood!!.quantity, food.quantity, 0.0)
        assertEquals(row.id, result.receipt.scanId)
        assertEquals(ScanImageLeaseState.Released, success(leases().inspect(input.lease.token)).state)
    }
    @Test fun unacceptedPayloadCannotBypassViewModelOrInsertAnyRoomRecord() = runBlocking {
        val vm = owner(); val input = input()
        withContext(Dispatchers.Main) { vm.onScanRequest(input.submission.request) }
        val result = ManagedScanPersistenceCoordinator.create(context, vm, db).save(input)
        assertTrue(result is ManagedScanSaveResult.ReconciliationRequired)
        assertNull(db.scanRecordDao().findByRequestId(input.submission.request.requestId))
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
    }
    @Test fun commitThenLostResponseRetainsLeaseAndRecreatedInspectionDoesNotReplay() = runBlocking {
        var writes = 0
        val interrupted = object : FreshCheckRepository by repo {
            override suspend fun saveScan(submission: ScanSubmission, scannedAt: Instant): DatabaseResult<String> {
                writes++
                val result = repo.saveScan(submission, scannedAt)
                check(result is DatabaseResult.Success)
                throw IOException("Synthetic lost commit response")
            }
        }
        val vm = owner(interrupted); val input = input(); accept(vm, input)
        val result = ManagedScanPersistenceCoordinator.create(context, vm, db).save(input) as ManagedScanSaveResult.ReconciliationRequired
        assertFalse(result.databaseAcknowledged)
        val before = snapshotFiles()
        val recreated = ManagedScanPersistenceCoordinator.create(context, vm, db)
        val inspection = recreated.inspect(input)
        assertTrue(inspection.commit is ScanCommitInspection.ExactMatch)
        assertEquals(ScanImageLeaseState.Pending, success(inspection.lease!!).state)
        assertEquals(before, snapshotFiles())
        assertTrue(recreated.save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(1, writes)
    }
    @Test fun releaseFailureReturnsConfirmedRoomEvidenceAndLeavesDurablePendingOwnership() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val images = InternalScanImageStore.create(context)
        val durable = leases()
        val failedRelease = object : PendingScanImageLeases by durable {
            override suspend fun release(lease: PendingScanImageLease): ScanImageResult<Unit> =
                ScanImageResult.Failure(ScanImageError.JournalUnavailable, "Synthetic release failure")
        }
        val publication = PersistentScanImagePublication.create(context)
        val coordinator = ManagedScanPersistenceCoordinator(images, failedRelease, publication, publication,
            RoomScanCommitInspector(db), ViewModelAcceptedScanWriter(vm))
        val result = coordinator.save(input) as ManagedScanSaveResult.ReconciliationRequired
        assertTrue(result.databaseAcknowledged); assertTrue(result.inspection is ScanCommitInspection.ExactMatch)
        assertEquals(ScanImageLeaseState.Pending, success(durable.inspect(input.lease.token)).state)
        assertNotNull(db.scanRecordDao().findByRequestId(input.submission.request.requestId))
    }
    @Test fun unavailableManagedBytesPreventRoomMutationAndPreserveTheLease() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val image = File(base, "${InternalScanImageStore.DIRECTORY}/${input.image.id}.${input.image.format.extension}")
        check(image.renameTo(File(base, "preserved-synthetic-image")))
        val result = ManagedScanPersistenceCoordinator.create(context, vm, db).save(input)
        assertTrue(result is ManagedScanSaveResult.ReconciliationRequired)
        assertNull(db.scanRecordDao().findByRequestId(input.submission.request.requestId))
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
    }
    @Test fun mismatchedLeaseIsRejectedWithoutRoomOrJournalMutation() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val before = snapshotFiles()
        val wrong = input.copy(lease = input.lease.copy(requestId = "another-request"))
        assertTrue(ManagedScanPersistenceCoordinator.create(context, vm, db).save(wrong) is ManagedScanSaveResult.Rejected)
        assertNull(db.scanRecordDao().findByRequestId(input.submission.request.requestId))
        assertEquals(before, snapshotFiles())
    }
    @Test fun cancellationAfterRealCommitLeavesPendingLeaseAndExactRecoveryEvidence() = runBlocking {
        val interrupted = object : FreshCheckRepository by repo {
            override suspend fun saveScan(submission: ScanSubmission, scannedAt: Instant): DatabaseResult<String> {
                check(repo.saveScan(submission, scannedAt) is DatabaseResult.Success)
                throw CancellationException("Synthetic interrupted commit acknowledgement")
            }
        }
        val vm = owner(interrupted); val input = input(); accept(vm, input)
        val coordinator = ManagedScanPersistenceCoordinator.create(context, vm, db)
        try { coordinator.save(input); fail("Expected cancellation") } catch (_: CancellationException) { }
        val inspection = ManagedScanPersistenceCoordinator.create(context, vm, db).inspect(input)
        assertTrue(inspection.commit is ScanCommitInspection.ExactMatch)
        assertEquals(ScanImageLeaseState.Pending, success(inspection.lease!!).state)
    }
    @Test fun closedRoomIsUnavailableRatherThanAnEmptySuccessfulCommit() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        db.close()
        val result = ManagedScanPersistenceCoordinator.create(context, vm, db).save(input) as ManagedScanSaveResult.ReconciliationRequired
        assertTrue(result.inspection is ScanCommitInspection.Unavailable)
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
    }
    @Test fun releasedDuplicateCannotCreateASecondScanAndReadOnlyReconciliationPreservesFiles() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val coordinator = ManagedScanPersistenceCoordinator.create(context, vm, db)
        assertTrue(coordinator.save(input) is ManagedScanSaveResult.Confirmed)
        assertTrue(coordinator.save(input) is ManagedScanSaveResult.Rejected)
        assertEquals(1, db.scanRecordDao().observeAll().first().size)
        val before = snapshotFiles()
        val inspected = ManagedScanPersistenceCoordinator.create(context, vm, db).inspect(input)
        assertTrue(inspected.commit is ScanCommitInspection.ExactMatch)
        assertEquals(ScanImageLeaseState.Released, success(inspected.lease!!).state)
        assertEquals(before, snapshotFiles())
    }
}
