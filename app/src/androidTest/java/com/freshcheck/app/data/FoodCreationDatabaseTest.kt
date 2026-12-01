package com.freshcheck.app.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.freshcheck.app.data.local.database.FreshCheckDatabase
import com.freshcheck.app.data.local.entity.FoodStatus
import com.freshcheck.app.data.repository.*
import com.freshcheck.app.ui.myfood.FoodStorage
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.time.*
import java.util.UUID

/** Real Room transactions, isolated databases and synthetic fixtures; never production records. */
@RunWith(AndroidJUnit4::class)
class FoodCreationDatabaseTest {
    private lateinit var db: FreshCheckDatabase
    private lateinit var repo: FreshCheckRepository
    private val now = Instant.parse("2026-11-30T08:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext, FreshCheckDatabase::class.java
        ).build()
        repo = RoomFreshCheckRepository(db, clock)
    }
    @After fun close() = db.close()
    private fun details() = FoodCreationDetails("User-confirmed apple", ProduceCategory.Fruit,
        2.0, "pieces", FoodStorage.Refrigerated, LocalDate.now(clock),
        recheck = LocalDate.now(clock).plusDays(1), notes = "Explicit user input", produceId = "apple")
    private fun scan(requestId: String = "creation-request") = ScanSubmission(
        ScanRequest(requestId, ScanMode.AfterBuying),
        AnalysisResult("Unidentified produce", ProduceCategory.Unknown, FreshnessCondition.UseSoon,
            confidence = null, imageUri = "content://test/owned-image",
            guidance = StorageGuidance("Reviewed location", "Manual check", "Reviewed handling")),
        now.minusSeconds(60))
    private fun <T> success(result: DatabaseResult<T>): T {
        assertTrue(result.toString(), result is DatabaseResult.Success)
        return (result as DatabaseResult.Success).value
    }
    private fun failure(result: DatabaseResult<*>, reason: DatabaseError) {
        assertTrue(result.toString(), result is DatabaseResult.Failure)
        assertEquals(reason, (result as DatabaseResult.Failure).reason)
    }

    @Test fun createsLinkedRecordsAndUpdatesInventoryAndIndependentHistoryFlows() = runBlocking {
        val original = scan()
        val inventory = async { withTimeout(5000) { repo.observeActiveFood().first { it.isNotEmpty() } } }
        val history = async { withTimeout(5000) { repo.observeScanHistory().first { it.isNotEmpty() } } }
        val ids = success(repo.createFoodFromScan(details(), original))
        UUID.fromString(ids.foodId)
        UUID.fromString(ids.scanId)
        assertNotEquals(ids.foodId, ids.scanId)
        val food = db.foodItemDao().findById(ids.foodId)!!
        val stored = db.scanRecordDao().findById(ids.scanId)!!
        assertEquals(FoodStatus.Active, food.status)
        assertEquals(details().name, food.name)
        assertEquals(details().produceId, food.produceId)
        assertEquals(details().quantity, food.quantity, 0.0)
        assertEquals(details().unit, food.unit)
        assertEquals(details().storage, food.storage)
        assertEquals(details().added, food.added)
        assertEquals(details().recheck, food.recheck)
        assertEquals(details().notes, food.notes)
        assertEquals(now, food.createdAt)
        assertEquals(now, food.updatedAt)
        assertEquals(ids.foodId, stored.foodId)
        assertEquals(ids.foodId, stored.originalFoodId)
        assertEquals(original.request.requestId, stored.requestId)
        assertEquals(original.request.mode, stored.mode)
        assertEquals(original.scannedAt, stored.scannedAt)
        assertEquals(original.result.produceName, stored.name)
        assertEquals(original.result.category, stored.category)
        assertNull(stored.produceId)
        assertNull(stored.confidence)
        assertEquals(original.result.imageUri, stored.imageUri)
        assertEquals(original.result.guidance!!.handling, stored.guidance!!.handling)
        assertEquals(ids.scanId, inventory.await().single().scans.single().id)
        assertEquals(ids.foodId, history.await().single().foodId)
        assertNull(original.rescanFoodId)
        assertTrue(repo.observeAllOutcomes().first().isEmpty())
        assertTrue(repo.observeReminders(ids.foodId).first().isEmpty())
    }

    @Test fun duplicateRequestRollsBackTheSecondFoodAndPreservesTheFirstSnapshot() = runBlocking {
        val ids = success(repo.createFoodFromScan(details(), scan()))
        failure(repo.createFoodFromScan(details().copy(name = "Changed user input"), scan()), DatabaseError.Conflict)
        assertEquals(listOf(ids.foodId), repo.observeAllFood().first().map { it.id })
        assertEquals(listOf(ids.scanId), repo.observeScanHistory().first().map { it.id })
        assertEquals(details().name, success(repo.findFood(ids.foodId))!!.name)
    }

    @Test fun competingRequestsWithTheSameIdentityCommitOnePairOnly() = runBlocking {
        val results = List(2) { async(Dispatchers.IO) { repo.createFoodFromScan(details(), scan()) } }.awaitAll()
        assertEquals(1, results.count { it is DatabaseResult.Success })
        assertEquals(1, results.count { it is DatabaseResult.Failure && it.reason == DatabaseError.Conflict })
        assertEquals(1, repo.observeAllFood().first().size)
        assertEquals(1, repo.observeScanHistory().first().size)
    }

    @Test fun scanInsertFailureRollsBackFoodWithoutChangingExistingRecords() = runBlocking {
        val existing = success(repo.createFoodFromScan(details(), scan("existing")))
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER fail_initial_scan BEFORE INSERT ON scan_records
            WHEN NEW.requestId = 'fail'
            BEGIN SELECT RAISE(ABORT, 'injected scan failure'); END
        """.trimIndent())
        assertTrue(repo.createFoodFromScan(details(), scan("fail")) is DatabaseResult.Failure)
        assertEquals(listOf(existing.foodId), repo.observeAllFood().first().map { it.id })
        assertEquals(listOf(existing.scanId), repo.observeScanHistory().first().map { it.id })
    }

    @Test fun foodInsertFailureNeverCreatesAStandaloneScan() = runBlocking {
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER fail_new_food BEFORE INSERT ON food_items
            BEGIN SELECT RAISE(ABORT, 'injected food failure'); END
        """.trimIndent())
        assertTrue(repo.createFoodFromScan(details(), scan()) is DatabaseResult.Failure)
        assertTrue(repo.observeAllFood().first().isEmpty())
        assertTrue(repo.observeScanHistory().first().isEmpty())
    }

    @Test fun invalidFoodAndScanInputsLeaveAllTablesUntouched() = runBlocking {
        val invalidDetails = listOf(details().copy(isDemo = true), details().copy(name = ""),
            details().copy(quantity = Double.NaN), details().copy(unit = ""),
            details().copy(added = LocalDate.now(clock).plusDays(1)),
            details().copy(recheck = LocalDate.now(clock).minusDays(1)),
            details().copy(produceId = "demo-apple"))
        invalidDetails.forEach { failure(repo.createFoodFromScan(it, scan()), DatabaseError.InvalidInput) }
        val invalidScans = listOf(scan().copy(scannedAt = null), scan().copy(scannedAt = now.plusSeconds(1)),
            scan().copy(result = DemoResults.create(FreshnessCondition.Fresh)),
            scan().copy(request = ScanRequest("demo-request", ScanMode.AfterBuying)),
            scan().copy(request = ScanRequest("before", ScanMode.BeforeBuying)),
            scan().copy(request = ScanRequest("rescan", ScanMode.AfterBuying, "missing")),
            scan().copy(result = scan().result.copy(produceId = "different")))
        invalidScans.forEach { failure(repo.createFoodFromScan(details(), it), DatabaseError.InvalidInput) }
        assertTrue(repo.observeAllFood().first().isEmpty())
        assertTrue(repo.observeScanHistory().first().isEmpty())
        assertTrue(repo.observeAllOutcomes().first().isEmpty())
        assertTrue(db.reminderDao().all().isEmpty())
    }

    @Test fun explicitCreationDoesNotReplaceExistingFoodAndPreservesRetentionRules() = runBlocking {
        val first = success(repo.createFoodFromScan(details(), scan("first")))
        failure(repo.createFoodFromScan(details(), scan("rescan").copy(
            request = ScanRequest("rescan", ScanMode.AfterBuying, first.foodId))), DatabaseError.InvalidInput)
        val second = success(repo.createFoodFromScan(details(), scan("second")))
        assertNotEquals(first.foodId, second.foodId)
        success(repo.markUsed(first.foodId))
        assertEquals(2, repo.observeScanHistory().first().size)
        success(repo.deleteFood(second.foodId))
        val detached = success(repo.findScan(second.scanId))!!
        assertNull(detached.foodId)
        assertEquals(second.foodId, detached.originalFoodId)
        assertEquals(2, repo.observeScanHistory().first().size)
        assertEquals(1, repo.observeUsedOutcomes().first().size)
        assertTrue(repo.observeDiscardedOutcomes().first().isEmpty())
    }

    @Test fun closesAndReopensAnIsolatedDatabaseWithBothRecordsAndRequestUniquenessIntact() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "test-creation-${UUID.randomUUID()}.db"
        try {
            val isolated = Room.databaseBuilder(context, FreshCheckDatabase::class.java, name).build()
            val ids = try {
                success(RoomFreshCheckRepository(isolated, clock).createFoodFromScan(details(), scan()))
            } finally { isolated.close() }
            val reopened = Room.databaseBuilder(context, FreshCheckDatabase::class.java, name).build()
            try {
                val repository = RoomFreshCheckRepository(reopened, clock)
                assertEquals(ids.foodId, repository.observeActiveFood().first().single().id)
                assertEquals(ids.scanId, repository.observeScanHistory().first().single().id)
                failure(repository.createFoodFromScan(details(), scan()), DatabaseError.Conflict)
                assertEquals(1, repository.observeAllFood().first().size)
            } finally { reopened.close() }
        } finally {
            context.deleteDatabase(name) // Only the uniquely named test-owned database.
        }
    }
}
