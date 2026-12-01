package com.freshcheck.app.data.image

import android.graphics.Bitmap
import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.freshcheck.app.data.local.database.FreshCheckDatabase
import com.freshcheck.app.data.repository.*
import com.freshcheck.app.ui.myfood.FoodStorage
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.nio.file.Files
import java.time.*
import java.util.UUID

/** Isolated Room and private files; generated pixels and synthetic URI mappings only. */
@RunWith(AndroidJUnit4::class)
class ScanImageRetentionAndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var base: File
    private lateinit var db: FreshCheckDatabase
    private lateinit var store: InternalScanImageStore
    private lateinit var leases: ScanImageLeaseManager
    private lateinit var repo: FreshCheckRepository
    private val mappings = mutableMapOf<String, ManagedScanImage>()
    private val at = Instant.parse("2026-11-30T08:00:00Z")
    private val clock = Clock.fixed(at, ZoneOffset.UTC)
    private val uri = "content://test-retention/image"
    @Before fun open() {
        base = File(context.filesDir, "test-retention-${UUID.randomUUID()}").apply { check(mkdir()) }
        db = Room.inMemoryDatabaseBuilder(context, FreshCheckDatabase::class.java).build()
        repo = RoomFreshCheckRepository(db, clock)
        store = InternalScanImageStore({ base }, AndroidScanImageSource(context.contentResolver), AndroidScanImageInspector())
        leases = ScanImageLeaseManager(store, ScanImageLeaseJournal({ base }))
    }
    @After fun close() { db.close(); base.deleteRecursively() }
    private fun service(mapped: Boolean = true, manager: ScanImageLeaseManager = leases): ScanImageRetentionCoordinator {
        val resolver = ScanImageReferenceResolver { reference ->
            val image = if (mapped) mappings[reference] else null
            if (image != null) ScanImageReferenceResolution.Managed(image) else ScanImageReferenceResolution.Unresolved
        }
        return ScanImageRetentionCoordinator(store, RoomScanImageReferences(db.scanRecordDao(), resolver),
            manager, InternalScanImageRecoverySource({ base }))
    }
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private fun <T> saved(result: DatabaseResult<T>): T {
        assertTrue(result.toString(), result is DatabaseResult.Success)
        return (result as DatabaseResult.Success).value
    }
    private suspend fun image(): ManagedScanImage {
        val original = File(base, "borrowed-original.png")
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try { FileOutputStream(original).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
        val image = success(store.importImage(ImageImportRequest(Uri.fromFile(original).toString(), "request")))
        mappings[uri] = image
        val bootstrap = success(leases.acquire("bootstrap", image))
        success(leases.release(bootstrap)) // Test setup establishes a valid empty pending set.
        return image
    }
    private fun scan(request: String, mode: ScanMode = ScanMode.BeforeBuying, foodId: String? = null) =
        ScanSubmission(ScanRequest(request, mode, foodId), AnalysisResult("Synthetic apple",
            ProduceCategory.Fruit, FreshnessCondition.Fresh, confidence = null, imageUri = uri), at.minusSeconds(1))
    private fun details() = FoodCreationDetails("Synthetic apple", ProduceCategory.Fruit, 2.0,
        "pieces", FoodStorage.Refrigerated, LocalDate.now(clock))
    private suspend fun plan(image: ManagedScanImage, coordinator: ScanImageRetentionCoordinator = service()) =
        coordinator.plan(listOf(ScanImageRetentionTarget.Managed(image)))
    private fun bytes() = base.walkTopDown().filter { it.isFile }.associate { it.relativeTo(base).path to it.readBytes() }
    private fun unchanged(before: Map<String, ByteArray>) {
        val after = bytes()
        assertEquals(before.keys, after.keys)
        before.forEach { (path, bytes) -> assertArrayEquals(path, bytes, after[path]) }
    }

    @Test fun modesRescansTerminalFoodAndDetachedHistoryProtectSharedImages() = runBlocking {
        val image = image()
        saved(repo.saveScan(scan("before"), at))
        val used = saved(repo.createFoodFromScan(details(), scan("used", ScanMode.AfterBuying)))
        saved(repo.addScanToFood(used.foodId, scan("rescan", ScanMode.AfterBuying, used.foodId), at))
        val discarded = saved(repo.createFoodFromScan(details(), scan("discarded", ScanMode.AfterBuying)))
        saved(repo.markUsed(used.foodId))
        saved(repo.markDiscarded(discarded.foodId))
        saved(repo.deleteFood(used.foodId))
        saved(repo.deleteFood(discarded.foodId))
        val history = repo.observeScanHistory().first()
        val before = bytes()
        val result = plan(image)
        assertEquals(4L, result.decisions.single().matchingRoomReferences)
        assertEquals(ScanImageRetentionClassification.Retain, result.decisions.single().classification)
        assertFalse(result.deletionAuthorized)
        assertTrue(history.all { it.foodId == null })
        assertEquals(history, repo.observeScanHistory().first())
        assertEquals(1, repo.observeUsedOutcomes().first().size)
        assertEquals(1, repo.observeDiscardedOutcomes().first().size)
        unchanged(before)
    }

    @Test fun recreatedManagerProtectsMultiplePendingRequestsWithoutRelease() = runBlocking {
        val image = image()
        val pending = listOf(success(leases.acquire("one", image)), success(leases.acquire("two", image)))
        val restarted = ScanImageLeaseManager(store, ScanImageLeaseJournal({ base }))
        val before = bytes()
        val report = service(manager = restarted).recover()
        assertEquals(pending.toSet(), report.plan.decisions.single().protectingLeases!!.toSet())
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.RoomCommitOutcomeUnknown })
        assertEquals(pending.toSet(), success(restarted.pending()).toSet())
        unchanged(before)
    }

    @Test fun candidatesAreNonDestructiveAndReinspectionDetectsRoomAndLeaseChanges() = runBlocking {
        val image = image()
        val coordinator = service()
        val first = plan(image, coordinator)
        assertEquals(ScanImageRetentionClassification.VerifiedCandidateForReview, first.decisions.single().classification)
        val before = bytes()
        saved(repo.saveScan(scan("new-reference"), at))
        val next = coordinator.reinspect(first)
        assertEquals(first.inspectionId, next.revalidationOf)
        assertEquals(ScanImageRetentionClassification.Retain, next.decisions.single().classification)
        assertFalse(first.deletionAuthorized)
        unchanged(before)
        val lease = success(leases.acquire("after-plan", image))
        val afterAcquire = bytes()
        assertEquals(listOf(lease), coordinator.reinspect(first).decisions.single().protectingLeases)
        unchanged(afterAcquire)
    }

    @Test fun missingReferencedImagePreservesHistoryAndPendingEvidence() = runBlocking {
        val image = image()
        saved(repo.saveScan(scan("reference"), at))
        val lease = success(leases.acquire("uncertain-save", image))
        File(File(base, InternalScanImageStore.DIRECTORY), "${image.id}.${image.format.extension}").delete()
        val before = bytes()
        val report = service().recover()
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.PendingImageMissing })
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.ReferencedImageMissing })
        assertEquals(listOf(lease), success(leases.pending()))
        assertEquals(1, repo.observeScanHistory().first().size)
        unchanged(before)
    }

    @Test fun corruptJournalAndInterruptedImportsArePreservedWithoutRepair() = runBlocking {
        val image = image()
        File(File(base, ScanImageLeaseJournal.DIRECTORY), ScanImageLeaseJournal.SNAPSHOT).writeText("corrupt")
        File(File(base, InternalScanImageStore.DIRECTORY), ".import-interrupted.part").writeText("partial")
        File(File(base, ScanImageLeaseJournal.DIRECTORY), ".write-interrupted.part").writeText("partial")
        File(base, ".scan-image-leases-init-interrupted").mkdir()
        val before = bytes()
        val report = service().recover(listOf(image))
        assertEquals(ScanImageRetentionClassification.Blocked, report.plan.decisions.single().classification)
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.LeaseCheckFailed })
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.PossibleInterruptedImport })
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.InterruptedJournalUpdate })
        unchanged(before)
    }

    @Test fun nativeImageSymlinkIsRejectedWithoutTouchingTheOriginal() = runBlocking {
        val image = image()
        val original = File(base, "borrowed-original.png")
        val bytes = original.readBytes()
        val path = File(File(base, InternalScanImageStore.DIRECTORY), "${image.id}.${image.format.extension}").toPath()
        Files.delete(path)
        Files.createSymbolicLink(path, original.toPath())
        try {
            val result = plan(image)
            assertEquals(ScanImageRetentionClassification.Blocked, result.decisions.single().classification)
            assertTrue(ScanImageRetentionReason.UnsafePath in result.decisions.single().reasons)
            assertArrayEquals(bytes, original.readBytes())
            assertTrue(Files.isSymbolicLink(path))
        } finally { Files.deleteIfExists(path) } // Test-created link only, never its target.
    }

    @Test fun unresolvedMappingAndClosedDatabaseBothBlockCandidates() = runBlocking {
        val image = image()
        saved(repo.saveScan(scan("legacy-uri"), at))
        val before = bytes()
        val unresolved = plan(image, service(mapped = false))
        assertEquals(ScanImageRetentionClassification.Blocked, unresolved.decisions.single().classification)
        assertEquals(1L, unresolved.decisions.single().unresolvedRoomReferences)
        val coordinator = service()
        db.close()
        val failed = plan(image, coordinator)
        assertNull(failed.decisions.single().matchingRoomReferences)
        assertTrue(ScanImageRetentionReason.DatabaseFailure in failed.decisions.single().reasons)
        unchanged(before)
    }
}
