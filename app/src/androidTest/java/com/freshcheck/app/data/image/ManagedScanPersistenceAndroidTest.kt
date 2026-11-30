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
    private suspend fun input(mode: ScanMode = ScanMode.BeforeBuying, foodId: String? = null, legacy: Boolean = false): ManagedScanSave {
        val source = File(base, "generated-${UUID.randomUUID()}.png")
        val bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        try { FileOutputStream(source).use { bitmap.eraseColor(0xff47a875.toInt()); check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
        val images = InternalScanImageStore.create(context)
        val request = ScanRequest(UUID.randomUUID().toString(), mode, foodId)
        val image = success(images.importImage(ImageImportRequest(Uri.fromFile(source).toString(), request.requestId)))
        val manager = if (legacy) ScanImageLeaseManager(images, ScanImageLeaseJournal({ base }))
            else ScanImageLeaseManager.create(context, images)
        val lease = success(manager.acquire(request.requestId, image))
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

    private fun assertScanIdentity(input: ManagedScanSave, row: ScanRecordEntity, expectedFoodId: String?) {
        assertEquals(input.submission.request.requestId, row.requestId)
        assertEquals(input.submission.request.mode, row.mode)
        assertEquals(expectedFoodId, row.foodId)
        assertEquals(expectedFoodId, row.originalFoodId)
        assertEquals(Instant.ofEpochMilli(requireNotNull(input.submission.scannedAt).toEpochMilli()), row.scannedAt)
        assertEquals(input.submission.result.imageUri, row.imageUri)
        assertEquals(input.submission.result.condition, row.condition)
        assertEquals(input.submission.result.confidence, row.confidence)
    }
    private fun assertFilesPreserved(before: Map<String, String>, allowLeaseSnapshotChange: Boolean = false) {
        val after = snapshotFiles()
        assertTrue("Existing files disappeared", after.keys.containsAll(before.keys))
        before.forEach { (path, content) ->
            val leaseSnapshot = path.replace('\\', '/') == "${ScanImageLeaseJournal.DIRECTORY}/${ScanImageLeaseJournal.SNAPSHOT}"
            if (!allowLeaseSnapshotChange || !leaseSnapshot) assertEquals(path, content, after[path])
        }
    }

    @Test fun acceptedStandaloneSaveConfirmsRoomAndDurablyReleasesWithoutDeletingBytes() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val result = ManagedScanPersistenceCoordinator.create(context, vm, db).save(input)
        assertTrue(result.toString(), result is ManagedScanSaveResult.Confirmed)
        val row = db.scanRecordDao().findByRequestId(input.submission.request.requestId)!!
        assertScanIdentity(input, row, null)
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
        assertScanIdentity(input, row, "existing-food")
        assertEquals("existing-food", row.foodId); assertEquals("existing-food", row.originalFoodId)
        assertEquals(1, db.foodItemDao().observeAll().first().size)
        assertEquals(ScanImageLeaseState.Released, success(leases().inspect(input.lease.token)).state)
    }
    @Test fun acceptedCreationCommitsOneLinkedPairAndConfirmsReturnedIds() = runBlocking {
        val vm = owner(); val input = input(ScanMode.AfterBuying); accept(vm, input)
        val result = ManagedScanPersistenceCoordinator.create(context, vm, db).save(input) as ManagedScanSaveResult.Confirmed
        val row = db.scanRecordDao().findByRequestId(input.submission.request.requestId)!!
        val food = db.foodItemDao().findById(result.receipt.foodId!!)!!
        assertScanIdentity(input, row, result.receipt.foodId)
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
            RoomScanCommitInspector(db), ViewModelAcceptedScanWriter(vm), DurableScanAttemptJournal.create(context))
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
    @Test fun freshFactoryEnrollmentAndIntentSurviveComponentRecreation() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        assertEquals(ScanAttemptEvidence.Ready(input.lease), DurableScanAttemptJournal.create(context).inspect(input.lease.requestId))
        assertTrue(ManagedScanPersistenceCoordinator.create(context, vm, db).save(input) is ManagedScanSaveResult.Confirmed)
        val before = snapshotFiles()
        val report = ManagedScanPersistenceCoordinator.create(context, vm, db).reconcile(input.lease.requestId)
        assertEquals(input.lease.requestId, report.requestId)
        assertEquals(ScanAttemptEvidence.Recorded(ScanAttemptCodec.describe(input)), report.attempt)
        assertEquals(input.submission.result.imageUri, (report.room as ScanRoomEvidence.Found).scan.imageUri)
        assertEquals(ScanImageLeaseState.Released, success(report.lease!!).state)
        assertEquals(before, snapshotFiles())
    }
    @Test fun preUpgradeLeaseIsNotRetroactivelyEnrolledByAcquireOrSave() = runBlocking {
        val vm = owner(); val input = input(legacy = true); accept(vm, input)
        assertEquals(input.lease, success(leases().acquire(input.lease.requestId, input.image)))
        val before = snapshotFiles()
        val coordinator = ManagedScanPersistenceCoordinator.create(context, vm, db)
        assertTrue(coordinator.save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(ScanAttemptEvidence.NotEnrolled, coordinator.reconcile(input.lease.requestId).attempt)
        assertNull(db.scanRecordDao().findByRequestId(input.lease.requestId))
        assertEquals(before, snapshotFiles())
    }
    @Test fun absentRoomAfterFailedAttemptDoesNotPermitARecreatedMutation() = runBlocking {
        var writes = 0
        val uncertain = object : FreshCheckRepository by repo {
            override suspend fun saveScan(submission: ScanSubmission, scannedAt: Instant): DatabaseResult<String> {
                writes++
                return DatabaseResult.Failure(DatabaseError.Storage, "Synthetic unconfirmed boundary")
            }
        }
        val vm = owner(uncertain); val input = input(); accept(vm, input)
        repeat(3) {
            assertTrue(ManagedScanPersistenceCoordinator.create(context, vm, db).save(input) is ManagedScanSaveResult.ReconciliationRequired)
        }
        assertEquals(1, writes)
        assertNull(db.scanRecordDao().findByRequestId(input.lease.requestId))
        assertTrue(DurableScanAttemptJournal.create(context).inspect(input.lease.requestId) is ScanAttemptEvidence.Recorded)
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
    }
    @Test fun concurrentIndependentCoordinatorsPreserveOneActualRoomScan() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val results = List(2) { async(Dispatchers.Default) {
            ManagedScanPersistenceCoordinator.create(context, vm, db).save(input)
        } }.awaitAll()
        assertEquals(1, results.count { it is ManagedScanSaveResult.Confirmed })
        assertEquals(1, db.scanRecordDao().observeAll().first().size)
        assertEquals(ScanImageLeaseState.Released, success(leases().inspect(input.lease.token)).state)
    }
    @Test fun cancellationAtDurableReservationLeavesIncompleteEvidenceAndNoRoomWrite() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val images = InternalScanImageStore.create(context)
        val publication = PersistentScanImagePublication.create(context)
        val files = object : ScanAttemptFiles() {
            override fun directory(file: File) {
                super.directory(file)
                if (file.name == "attempt") throw CancellationException("Synthetic interrupted reservation")
            }
        }
        val coordinator = ManagedScanPersistenceCoordinator(images, leases(), publication, publication,
            RoomScanCommitInspector(db), ViewModelAcceptedScanWriter(vm), DurableScanAttemptJournal({ base }, files))
        try { coordinator.save(input); fail("Expected cancellation") } catch (_: CancellationException) { }
        val recreated = ManagedScanPersistenceCoordinator.create(context, vm, db)
        assertTrue(recreated.reconcile(input.lease.requestId).attempt is ScanAttemptEvidence.Incomplete)
        assertTrue(recreated.save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertNull(db.scanRecordDao().findByRequestId(input.lease.requestId))
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
    }
    @Test fun nativeAttemptSymlinkCannotRedirectRecoveryOrPermitASave() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val directory = File(base, "${DurableScanAttemptJournal.DIRECTORY}/${ScanAttemptCodec.key(input.lease.requestId)}")
        val target = File(base, "synthetic-symlink-target").apply { check(mkdir()) }
        java.nio.file.Files.createSymbolicLink(File(directory, "attempt").toPath(), target.toPath())
        val coordinator = ManagedScanPersistenceCoordinator.create(context, vm, db)
        assertTrue(coordinator.reconcile(input.lease.requestId).attempt is ScanAttemptEvidence.Corrupt)
        assertTrue(coordinator.save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertTrue(target.listFiles()!!.isEmpty())
        assertNull(db.scanRecordDao().findByRequestId(input.lease.requestId))
    }
    @Test fun realReleaseRunsOnlyAfterAcknowledgedAtomicCreationAndExactReadBack() = runBlocking {
        var repositoryAcknowledged = false
        val acknowledged = object : FreshCheckRepository by repo {
            override suspend fun createFoodFromScan(details: FoodCreationDetails, submission: ScanSubmission): DatabaseResult<CreatedFoodFromScan> {
                val result = repo.createFoodFromScan(details, submission)
                repositoryAcknowledged = result is DatabaseResult.Success
                return result
            }
        }
        val vm = owner(acknowledged); val input = input(ScanMode.AfterBuying); accept(vm, input)
        val durable = leases()
        var releaseCalls = 0
        val checkedRelease = object : PendingScanImageLeases by durable {
            override suspend fun release(lease: PendingScanImageLease): ScanImageResult<Unit> {
                releaseCalls++
                assertTrue(repositoryAcknowledged)
                val evidence = RoomScanCommitInspector(db).inspect(input) as ScanCommitInspection.ExactMatch
                assertNotNull(db.foodItemDao().findById(evidence.receipt.foodId!!))
                assertScanIdentity(input, db.scanRecordDao().findByRequestId(input.lease.requestId)!!, evidence.receipt.foodId)
                assertEquals(ScanImageLeaseState.Pending, success(durable.inspect(lease.token)).state)
                assertTrue(DurableScanAttemptJournal.create(context).inspect(lease.requestId) is ScanAttemptEvidence.Recorded)
                return durable.release(lease)
            }
        }
        val publication = PersistentScanImagePublication.create(context)
        val before = snapshotFiles()
        val coordinator = ManagedScanPersistenceCoordinator(InternalScanImageStore.create(context), checkedRelease,
            publication, publication, RoomScanCommitInspector(db), ViewModelAcceptedScanWriter(vm),
            DurableScanAttemptJournal.create(context))
        assertTrue(coordinator.save(input) is ManagedScanSaveResult.Confirmed)
        assertEquals(1, releaseCalls)
        assertEquals(ScanImageLeaseState.Released, success(durable.inspect(input.lease.token)).state)
        assertFilesPreserved(before, allowLeaseSnapshotChange = true)
    }
    @Test fun atomicScanInsertRollbackPreservesManagedAssetsIntentAndPendingOwnership() = runBlocking {
        var writes = 0
        val tracked = object : FreshCheckRepository by repo {
            override suspend fun createFoodFromScan(details: FoodCreationDetails, submission: ScanSubmission): DatabaseResult<CreatedFoodFromScan> {
                writes++
                return repo.createFoodFromScan(details, submission)
            }
        }
        val vm = owner(tracked); val input = input(ScanMode.AfterBuying); accept(vm, input)
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER phase7_fail_scan BEFORE INSERT ON scan_records
            BEGIN SELECT RAISE(ABORT, 'synthetic phase7 scan failure'); END
        """.trimIndent())
        val before = snapshotFiles()
        val result = ManagedScanPersistenceCoordinator.create(context, vm, db).save(input)
        assertTrue(result is ManagedScanSaveResult.ReconciliationRequired)
        assertTrue(db.foodItemDao().observeAll().first().isEmpty())
        assertTrue(db.scanRecordDao().observeAll().first().isEmpty())
        assertTrue(repo.observeAllOutcomes().first().isEmpty())
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
        val recreated = ManagedScanPersistenceCoordinator.create(context, vm, db)
        val inspection = recreated.reconcile(input.lease.requestId)
        assertEquals(ScanRoomEvidence.NotFound, inspection.room)
        assertTrue(inspection.attempt is ScanAttemptEvidence.Recorded)
        assertTrue(recreated.save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(1, writes)
        assertFilesPreserved(before)
    }
    @Test fun nativeRoomUniqueConstraintStillRejectsDirectDuplicateAfterCoordinatedSave() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val result = ManagedScanPersistenceCoordinator.create(context, vm, db).save(input) as ManagedScanSaveResult.Confirmed
        val before = snapshotFiles()
        val duplicate = repo.saveScan(input.submission, requireNotNull(input.submission.scannedAt))
        assertEquals(DatabaseError.Conflict, (duplicate as DatabaseResult.Failure).reason)
        val rows = db.scanRecordDao().observeAll().first()
        assertEquals(1, rows.size)
        assertEquals(result.receipt.scanId, rows.single().id)
        assertScanIdentity(input, rows.single(), null)
        assertEquals(before, snapshotFiles())
    }
    @Test fun changedAcceptedEventTimeIsRejectedWithoutSavingOrReleasing() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val changed = input.copy(submission = input.submission.copy(scannedAt = input.submission.scannedAt!!.minusMillis(1)))
        val before = snapshotFiles()
        assertTrue(ManagedScanPersistenceCoordinator.create(context, vm, db).save(changed) is ManagedScanSaveResult.ReconciliationRequired)
        assertNull(db.scanRecordDao().findByRequestId(input.lease.requestId))
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
        assertTrue(DurableScanAttemptJournal.create(context).inspect(input.lease.requestId) is ScanAttemptEvidence.Recorded)
        assertFilesPreserved(before)
    }
    @Test fun anotherAuthoritativePublishedUriCannotSaveAgainstTheWrongImageLease() = runBlocking {
        val vm = owner(); val first = input(); val second = input()
        val mismatch = first.copy(submission = first.submission.copy(result = first.submission.result.copy(imageUri = second.submission.result.imageUri)))
        accept(vm, mismatch)
        val before = snapshotFiles()
        assertTrue(ManagedScanPersistenceCoordinator.create(context, vm, db).save(mismatch) is ManagedScanSaveResult.ReconciliationRequired)
        assertTrue(db.scanRecordDao().observeAll().first().isEmpty())
        assertEquals(ScanAttemptEvidence.Ready(first.lease), DurableScanAttemptJournal.create(context).inspect(first.lease.requestId))
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(first.lease.token)).state)
        assertEquals(before, snapshotFiles())
    }
    @Test fun corruptIdentityRecordBlocksRoomAndPreservesCorruptionForInspection() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        File(base, "${ScanImageIdentityRegistry.DIRECTORY}/${input.image.id}.identity").writeBytes(byteArrayOf(1))
        val before = snapshotFiles()
        val coordinator = ManagedScanPersistenceCoordinator.create(context, vm, db)
        assertTrue(coordinator.save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertTrue(coordinator.inspect(input).problems.any { it.contains("registration") })
        assertNull(db.scanRecordDao().findByRequestId(input.lease.requestId))
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
        assertEquals(before, snapshotFiles())
    }
    @Test fun corruptLeaseSnapshotCannotBecomeAnEmptyOwnershipSuccessOrRoomSave() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        File(base, "${ScanImageLeaseJournal.DIRECTORY}/${ScanImageLeaseJournal.SNAPSHOT}").writeBytes(byteArrayOf(1))
        val before = snapshotFiles()
        val coordinator = ManagedScanPersistenceCoordinator.create(context, vm, db)
        assertTrue(coordinator.save(input) is ManagedScanSaveResult.ReconciliationRequired)
        val inspection = coordinator.inspect(input)
        assertEquals(ScanImageError.CorruptJournal, (inspection.lease as ScanImageResult.Failure).error)
        assertNull(db.scanRecordDao().findByRequestId(input.lease.requestId))
        assertEquals(before, snapshotFiles())
    }
    @Test fun corruptIntentAfterLostAtomicCreationAcknowledgementCannotReplayOrRelease() = runBlocking {
        var writes = 0
        val lost = object : FreshCheckRepository by repo {
            override suspend fun createFoodFromScan(details: FoodCreationDetails, submission: ScanSubmission): DatabaseResult<CreatedFoodFromScan> {
                writes++
                check(repo.createFoodFromScan(details, submission) is DatabaseResult.Success)
                throw IOException("Synthetic lost atomic creation acknowledgement")
            }
        }
        val vm = owner(lost); val input = input(ScanMode.AfterBuying); accept(vm, input)
        assertTrue(ManagedScanPersistenceCoordinator.create(context, vm, db).save(input) is ManagedScanSaveResult.ReconciliationRequired)
        val record = db.scanRecordDao().findByRequestId(input.lease.requestId)!!
        File(base, "${DurableScanAttemptJournal.DIRECTORY}/${ScanAttemptCodec.key(input.lease.requestId)}/attempt/intent.record").writeBytes(byteArrayOf(1))
        val before = snapshotFiles()
        val recreated = ManagedScanPersistenceCoordinator.create(context, vm, db)
        val inspection = recreated.inspect(input)
        assertTrue(inspection.attempt is ScanAttemptEvidence.Corrupt)
        assertTrue(inspection.commit is ScanCommitInspection.ExactMatch)
        val room = recreated.reconcile(input.lease.requestId).room as ScanRoomEvidence.Found
        assertEquals(record.foodId, room.linkedFood!!.id)
        assertEquals(input.newFood!!.quantity, room.linkedFood.quantity, 0.0)
        assertTrue(recreated.save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(1, writes)
        assertEquals(1, db.foodItemDao().observeAll().first().size)
        assertEquals(1, db.scanRecordDao().observeAll().first().size)
        assertEquals(record, db.scanRecordDao().findByRequestId(input.lease.requestId))
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
        assertEquals(before, snapshotFiles())
    }
    @Test fun partialIntentIoFailureLeavesRealRoomEmptyAndStagingEvidenceUntouched() = runBlocking {
        val vm = owner(); val input = input(); accept(vm, input)
        val before = snapshotFiles()
        val files = object : ScanAttemptFiles() {
            override fun output(file: File): FileOutputStream = object : FileOutputStream(file) {
                override fun write(bytes: ByteArray) {
                    super.write(bytes, 0, 2)
                    throw IOException("Synthetic interrupted intent write")
                }
            }
        }
        val publication = PersistentScanImagePublication.create(context)
        val coordinator = ManagedScanPersistenceCoordinator(InternalScanImageStore.create(context), leases(),
            publication, publication, RoomScanCommitInspector(db), ViewModelAcceptedScanWriter(vm),
            DurableScanAttemptJournal({ base }, files))
        assertTrue(coordinator.save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertTrue(db.scanRecordDao().observeAll().first().isEmpty())
        assertTrue(db.foodItemDao().observeAll().first().isEmpty())
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
        assertFilesPreserved(before)
        val failed = snapshotFiles()
        val recreated = ManagedScanPersistenceCoordinator.create(context, vm, db)
        assertTrue(recreated.reconcile(input.lease.requestId).attempt is ScanAttemptEvidence.Incomplete)
        assertTrue(recreated.save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(failed, snapshotFiles())
    }
    @Test fun productionResolverRetentionAndTerminalFoodRemainCompatibleWithRoomV1() = runBlocking {
        val vm = owner(); val saved = input(ScanMode.AfterBuying); accept(vm, saved)
        val receipt = (ManagedScanPersistenceCoordinator.create(context, vm, db).save(saved) as ManagedScanSaveResult.Confirmed).receipt
        val foodId = requireNotNull(receipt.foodId)
        val now = Instant.now()
        val reminder = ReminderEntity("synthetic-reminder", foodId, now.plusSeconds(3600), createdAt = now, updatedAt = now)
        assertTrue(repo.insertReminder(reminder) is DatabaseResult.Success)
        assertTrue(repo.markUsed(foodId) is DatabaseResult.Success)
        val pending = input() // Unsaved real private asset with Pending ownership.
        val history = db.scanRecordDao().observeAll().first()
        val before = snapshotFiles()
        val references = RoomScanImageReferences.create(context, db.scanRecordDao())
        val retention = ScanImageRetentionCoordinator(InternalScanImageStore.create(context), references,
            leases(), InternalScanImageRecoverySource.create(context))
        val plan = retention.plan(listOf(ScanImageRetentionTarget.Managed(saved.image), ScanImageRetentionTarget.Managed(pending.image)))
        assertFalse(plan.deletionAuthorized)
        assertTrue(plan.decisions.all { it.classification == ScanImageRetentionClassification.Retain })
        assertEquals(1L, plan.decisions.first().matchingRoomReferences)
        assertEquals(0L, plan.decisions.last().matchingRoomReferences)
        assertEquals(history, db.scanRecordDao().observeAll().first())
        assertTrue(repo.observeActiveFood().first().isEmpty())
        assertEquals(1, repo.observeUsedOutcomes().first().size)
        assertTrue(repo.observeDiscardedOutcomes().first().isEmpty())
        assertEquals(ReminderState.Disabled, repo.observeReminders(foodId).first().single().state)
        assertEquals(1, db.openHelper.readableDatabase.version)
        assertEquals(before, snapshotFiles())
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(pending.lease.token)).state)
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
