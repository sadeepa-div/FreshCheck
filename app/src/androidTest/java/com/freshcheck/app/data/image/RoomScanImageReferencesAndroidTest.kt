package com.freshcheck.app.data.image

import android.graphics.Bitmap
import android.net.Uri
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.freshcheck.app.data.local.database.FreshCheckDatabase
import com.freshcheck.app.data.local.entity.ScanRecordEntity
import com.freshcheck.app.data.repository.*
import com.freshcheck.app.ui.myfood.*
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

/** Isolated Room databases, synthetic URI strings/generated pixels; never production records. */
@RunWith(AndroidJUnit4::class)
class RoomScanImageReferencesAndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var db: FreshCheckDatabase
    private lateinit var repo: FreshCheckRepository
    private val at = Instant.parse("2026-11-30T08:00:00Z")
    private val clock = Clock.fixed(at, ZoneOffset.UTC)
    private val a = "content://test-reference/a"
    private val b = "content://test-reference/b"
    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(context, FreshCheckDatabase::class.java).build()
        repo = RoomFreshCheckRepository(db, clock)
    }
    @After fun close() { db.close() }
    private fun references() = RoomScanImageReferences(db.scanRecordDao())
    private fun food(id: String) = FoodItemUi(id, "Synthetic apple", ProduceCategory.Fruit,
        2.0, "pieces", FoodStorage.Refrigerated, LocalDate.now(clock), null, emptyList())
    private fun submission(request: String, uri: String?, food: String? = null,
        mode: ScanMode = ScanMode.BeforeBuying) = ScanSubmission(ScanRequest(request, mode, food),
        AnalysisResult("Synthetic apple", ProduceCategory.Fruit, FreshnessCondition.Fresh,
            confidence = null, imageUri = uri), at.minusSeconds(1))
    private fun row(id: String, uri: String?) = ScanRecordEntity(id, null, null, "request-$id",
        "Synthetic apple", null, ProduceCategory.Fruit, ScanMode.BeforeBuying,
        FreshnessCondition.Fresh, null, uri, at, null)
    private fun <T> referenceSuccess(result: ScanImageReferenceResult<T>): T {
        assertTrue(result.toString(), result is ScanImageReferenceResult.Success)
        return (result as ScanImageReferenceResult.Success).value
    }
    private fun <T> saved(result: DatabaseResult<T>): T {
        assertTrue(result.toString(), result is DatabaseResult.Success)
        return (result as DatabaseResult.Success).value
    }
    private fun failure(result: ScanImageReferenceResult<*>, error: ScanImageReferenceError) {
        assertTrue(result.toString(), result is ScanImageReferenceResult.Failure)
        assertEquals(error, (result as ScanImageReferenceResult.Failure).error)
    }

    @Test fun exactParameterizedCountsHandleZeroOneManyDifferentAndQuotedReferences() = runBlocking {
        val refs = references()
        assertEquals(0L, referenceSuccess(refs.count(a)))
        db.scanRecordDao().insert(row("one", a))
        assertEquals(1L, referenceSuccess(refs.count(a)))
        db.scanRecordDao().insert(row("two", a))
        db.scanRecordDao().insert(row("other", b))
        val quoted = "' OR 1=1 --"
        db.scanRecordDao().insert(row("quoted", quoted))
        assertEquals(2L, referenceSuccess(refs.count(a)))
        assertEquals(1L, referenceSuccess(refs.count(b)))
        assertEquals(1L, referenceSuccess(refs.count(quoted)))
        assertEquals(0L, referenceSuccess(refs.count(a.uppercase())))
        assertEquals(0L, referenceSuccess(refs.count(" $a ")))
    }

    @Test fun nullBlankMalformedAndExternalLookingReferencesArePreservedInTheSnapshot() = runBlocking {
        val values = listOf(null, null, "", "", " ", "not a URI %", a, "file:///synthetic/image.jpg")
        values.forEachIndexed { index, uri -> db.scanRecordDao().insert(row("raw-$index", uri)) }
        val refs = references()
        val state = referenceSuccess(refs.snapshot())
        assertEquals(values.size.toLong(), state.totalScanCount)
        assertEquals(mapOf(null to 2L, "" to 2L, " " to 1L, "not a URI %" to 1L,
            a to 1L, "file:///synthetic/image.jpg" to 1L),
            state.references.associate { it.reference to it.referenceCount })
        assertNull(state.references.single { it.reference == null }.resolution)
        assertFalse(state.references.single { it.reference == null }.isReferenced)
        assertTrue(state.references.filter { it.reference != null }
            .all { it.resolution == ScanImageReferenceResolution.Unresolved })
        failure(refs.count(null), ScanImageReferenceError.InvalidReference)
        failure(refs.count(""), ScanImageReferenceError.InvalidReference)
        assertEquals(2L, db.scanRecordDao().countImageReferences(""))
        assertEquals(1L, referenceSuccess(refs.count("not a URI %")))
    }

    @Test fun standaloneBeforeBuyingAndAssociatedAfterBuyingRescansAreAllCounted() = runBlocking {
        saved(repo.insertFood(food("existing")))
        val standalone = saved(repo.saveScan(submission("before", a), at))
        saved(repo.addScanToFood("existing", submission("after", a, "existing", ScanMode.AfterBuying), at))
        saved(repo.addScanToFood("existing", submission("rescan", a, "existing", ScanMode.AfterBuying), at))
        assertNull(db.scanRecordDao().findById(standalone)!!.foodId)
        assertEquals(3L, referenceSuccess(references().count(a)))
        assertEquals(3L, referenceSuccess(references().snapshot()).totalScanCount)
    }

    @Test fun atomicFoodCreationAndLaterRescanKeepTheImageAssociation() = runBlocking {
        val details = FoodCreationDetails("Synthetic apple", ProduceCategory.Fruit, 2.0,
            "pieces", FoodStorage.Refrigerated, LocalDate.now(clock))
        val created = saved(repo.createFoodFromScan(details, submission("new-food", a, mode = ScanMode.AfterBuying)))
        assertEquals(created.foodId, db.scanRecordDao().findById(created.scanId)!!.foodId)
        assertEquals(1L, referenceSuccess(references().count(a)))
        saved(repo.addScanToFood(created.foodId,
            submission("again", a, created.foodId, ScanMode.AfterBuying), at))
        assertEquals(2L, referenceSuccess(references().count(a)))
    }

    @Test fun markingFoodUsedPreservesEveryScanImageReference() = runBlocking {
        saved(repo.insertFood(food("used")))
        saved(repo.saveScan(submission("used-scan", a, "used", ScanMode.AfterBuying), at))
        saved(repo.markUsed("used"))
        assertTrue(repo.observeActiveFood().first().isEmpty())
        assertEquals(1L, referenceSuccess(references().count(a)))
        assertEquals(1L, referenceSuccess(references().snapshot()).totalScanCount)
        assertEquals(1, repo.observeUsedOutcomes().first().size)
    }

    @Test fun markingFoodDiscardedPreservesEveryScanImageReference() = runBlocking {
        saved(repo.insertFood(food("discarded")))
        saved(repo.saveScan(submission("discarded-scan", a, "discarded", ScanMode.AfterBuying), at))
        saved(repo.markDiscarded("discarded"))
        assertTrue(repo.observeActiveFood().first().isEmpty())
        assertEquals(1L, referenceSuccess(references().count(a)))
        assertEquals(1, repo.observeDiscardedOutcomes().first().size)
    }

    @Test fun deletingFoodDetachesHistoryWithoutLosingItsImageReference() = runBlocking {
        saved(repo.insertFood(food("deleted")))
        val scan = saved(repo.saveScan(submission("retained", a, "deleted", ScanMode.AfterBuying), at))
        saved(repo.deleteFood("deleted"))
        val retained = db.scanRecordDao().findById(scan)!!
        assertNull(retained.foodId)
        assertEquals("deleted", retained.originalFoodId)
        assertEquals(1L, referenceSuccess(references().count(a)))
        assertEquals(1L, referenceSuccess(references().snapshot()).totalScanCount)
        assertTrue(repo.observeAllOutcomes().first().isEmpty())
    }

    @Test fun deletingOneScanThenClearingHistoryChangesCountsWithoutDeletingFoodOrOutcomes() = runBlocking {
        saved(repo.insertFood(food("used")))
        val one = saved(repo.saveScan(submission("one", a, "used", ScanMode.AfterBuying), at))
        saved(repo.saveScan(submission("two", a), at))
        saved(repo.saveScan(submission("other", b), at))
        saved(repo.markUsed("used"))
        saved(repo.deleteScan(one))
        assertEquals(1L, referenceSuccess(references().count(a)))
        assertEquals(1L, referenceSuccess(references().count(b)))
        saved(repo.clearScanHistory())
        assertEquals(0L, referenceSuccess(references().count(a)))
        assertEquals(0L, referenceSuccess(references().snapshot()).totalScanCount)
        assertEquals(1, repo.observeAllFood().first().size)
        assertEquals(1, repo.observeUsedOutcomes().first().size)
    }

    @Test fun independentFoodsAndStandaloneHistoryCanShareOneImageReference() = runBlocking {
        for (id in listOf("first", "second")) {
            saved(repo.insertFood(food(id)))
            saved(repo.saveScan(submission("scan-$id", a, id, ScanMode.AfterBuying), at))
        }
        saved(repo.saveScan(submission("standalone", a), at))
        saved(repo.markUsed("first"))
        saved(repo.markDiscarded("second"))
        assertEquals(3L, referenceSuccess(references().count(a)))
        saved(repo.deleteFood("first"))
        saved(repo.deleteFood("second"))
        assertEquals(3L, referenceSuccess(references().count(a)))
        assertEquals(1, referenceSuccess(references().snapshot()).references.size)
    }

    @Test fun fileDatabaseReopenPreservesTheExactReferencesAndCounts() = runBlocking {
        val name = "test-image-references-${UUID.randomUUID()}.db"
        try {
            val first = Room.databaseBuilder(context, FreshCheckDatabase::class.java, name).build()
            try {
                first.scanRecordDao().insert(row("disk-one", a))
                first.scanRecordDao().insert(row("disk-two", a))
                first.scanRecordDao().insert(row("disk-malformed", "%broken"))
            } finally { first.close() }
            val reopened = Room.databaseBuilder(context, FreshCheckDatabase::class.java, name).build()
            try {
                val refs = RoomScanImageReferences(reopened.scanRecordDao())
                assertEquals(2L, referenceSuccess(refs.count(a)))
                assertEquals(3L, referenceSuccess(refs.snapshot()).totalScanCount)
            } finally { reopened.close() }
        } finally { context.deleteDatabase(name) } // Only the unique test database.
    }

    @Test fun closedDatabaseReportsFailureRatherThanAnEmptyReferenceSet() = runBlocking {
        db.scanRecordDao().insert(row("before-close", a))
        val refs = references()
        db.close()
        failure(refs.count(a), ScanImageReferenceError.Database)
        failure(refs.snapshot(), ScanImageReferenceError.Database)
    }

    @Test fun groupedSnapshotNeverExposesPartialConcurrentTransactions() = runBlocking {
        db.withTransaction {
            db.scanRecordDao().insert(row("one", a))
            db.scanRecordDao().insert(row("two", a))
        }
        val start = CompletableDeferred<Unit>()
        val writer = async(Dispatchers.IO) {
            start.await()
            repeat(40) { index ->
                db.withTransaction {
                    db.scanRecordDao().clear()
                    val uri = if (index % 2 == 0) b else a
                    db.scanRecordDao().insert(row("one", uri))
                    yield()
                    db.scanRecordDao().insert(row("two", uri))
                }
            }
        }
        val reader = async(Dispatchers.IO) {
            start.await()
            repeat(60) {
                val snapshot = referenceSuccess(references().snapshot())
                assertEquals(2L, snapshot.totalScanCount)
                assertEquals(2L, snapshot.references.single().referenceCount)
                assertTrue(snapshot.references.single().reference in listOf(a, b))
                yield()
            }
        }
        start.complete(Unit)
        withTimeout(15000) { awaitAll(writer, reader) }
        Unit
    }

    @Test fun largeGroupedSnapshotRetainsEveryReferenceAcrossCursorWindows() = runBlocking {
        // Several MiB of synthetic text, no image bytes or production files.
        val values = List(384) { "content://test-reference/window-$it/" + "x".repeat(16384) }
        db.withTransaction {
            values.forEachIndexed { index, uri -> db.scanRecordDao().insert(row("window-$index", uri)) }
        }
        val state = referenceSuccess(references().snapshot())
        assertEquals(values.size.toLong(), state.totalScanCount)
        assertEquals(values.toSet(), state.references.map { it.reference }.toSet())
        assertTrue(state.references.all { it.referenceCount == 1L })
        assertEquals(1L, referenceSuccess(references().count(values.first())))
        assertEquals(1L, referenceSuccess(references().count(values.last())))
    }

    @Test fun referenceQueriesLeaveImagesSourcesAndUnreferencedPendingLeasesUntouched() = runBlocking {
        val base = File(context.filesDir, "test-reference-assets-${UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            val source = File(base, "original.png")
            try { FileOutputStream(source).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
            finally { bitmap.recycle() }
            val images = InternalScanImageStore({ base }, AndroidScanImageSource(context.contentResolver),
                AndroidScanImageInspector())
            val image = (images.importImage(ImageImportRequest(Uri.fromFile(source).toString(), "real-request"))
                as ScanImageResult.Success).value
            val leases = ScanImageLeaseManager(images, ScanImageLeaseJournal({ base }))
            val lease = (leases.acquire("real-request", image) as ScanImageResult.Success).value
            val before = base.walkTopDown().filter { it.isFile }.associate { it.relativeTo(base).path to it.readBytes() }
            val refs = RoomScanImageReferences(db.scanRecordDao(), ScanImageReferenceResolver {
                if (it == a) ScanImageReferenceResolution.Managed(image) else ScanImageReferenceResolution.Unresolved
            })
            assertEquals(ManagedImageReferenceStatus.NotReferenced, referenceSuccess(refs.inspectManaged(image)).status)
            db.scanRecordDao().insert(row("with-image", a))
            assertEquals(ManagedImageReferenceStatus.Referenced, referenceSuccess(refs.inspectManaged(image)).status)
            referenceSuccess(refs.count(a))
            referenceSuccess(refs.inspect(a))
            referenceSuccess(refs.snapshot())
            assertEquals(listOf(lease), (leases.pending() as ScanImageResult.Success).value)
            val after = base.walkTopDown().filter { it.isFile }.associate { it.relativeTo(base).path to it.readBytes() }
            assertEquals(before.keys, after.keys)
            before.forEach { (path, bytes) -> assertArrayEquals(path, bytes, after[path]) }
            assertEquals(1, db.scanRecordDao().imageReferenceSnapshot().size)
        } finally { base.deleteRecursively() } // Only test-owned generated images and journal.
    }

    @Test fun mainThreadCallersCanUseSuspendQueriesWithoutAllowMainThreadQueries() = runBlocking {
        db.scanRecordDao().insert(row("main-call", a))
        withContext(Dispatchers.Main) {
            assertEquals(1L, referenceSuccess(references().count(a)))
            assertEquals(1L, referenceSuccess(references().snapshot()).totalScanCount)
        }
    }
}
