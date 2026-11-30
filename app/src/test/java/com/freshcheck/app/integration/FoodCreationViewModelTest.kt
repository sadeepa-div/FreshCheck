package com.freshcheck.app.integration

import androidx.lifecycle.ViewModelStore
import com.freshcheck.app.data.repository.*
import com.freshcheck.app.ui.myfood.FoodStorage
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import java.time.*

/** Fake repository and synthetic scans only; exercises the production integration boundary. */
@OptIn(ExperimentalCoroutinesApi::class)
class FoodCreationViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val stores = mutableListOf<ViewModelStore>()
    private val now = Instant.parse("2026-11-30T08:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    @Before fun main() = Dispatchers.setMain(dispatcher)
    @After fun cleanup() {
        stores.forEach { it.clear() }
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }
    private fun model(repo: FakeFreshCheckRepository, time: Clock = clock) =
        FreshCheckViewModel({ repo }, dispatcher, time).also { vm ->
            stores += ViewModelStore().apply { put("test", vm) }
        }
    private fun details() = FoodCreationDetails("Confirmed apple", ProduceCategory.Fruit,
        2.0, "pieces", FoodStorage.Refrigerated, LocalDate.now(clock), notes = "User input", produceId = "apple")
    private fun scan() = ScanSubmission(ScanRequest("new-request", ScanMode.AfterBuying),
        AnalysisResult("Apple", ProduceCategory.Fruit, FreshnessCondition.Uncertain,
            confidence = null, imageUri = "content://test/image", produceId = "apple"), now.minusSeconds(60))
    private suspend fun accept(vm: FreshCheckViewModel, submission: ScanSubmission = scan()) {
        vm.onScanRequest(submission.request)
        assertEquals(AnalysisAcceptance.Accepted, vm.acceptAnalysis(submission))
    }
    private fun failure(result: DatabaseResult<*>, reason: DatabaseError = DatabaseError.InvalidInput) {
        assertTrue(result.toString(), result is DatabaseResult.Failure)
        assertEquals(reason, (result as DatabaseResult.Failure).reason)
        assertTrue(result.message.isNotBlank())
    }

    @Test fun acceptedCreationReturnsIdsAfterOneRepositoryOperationAndUpdatesIndependentFlows() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository()
        val vm = model(repo)
        runCurrent()
        val original = scan()
        accept(vm, original)
        val result = vm.createFoodFromScan(details(), original)
        assertTrue(result.toString(), result is DatabaseResult.Success)
        val ids = (result as DatabaseResult.Success).value
        assertEquals(listOf("create"), repo.calls)
        assertEquals(details(), repo.creationDetails)
        assertEquals(original, repo.saved)
        assertNull(repo.saved!!.rescanFoodId)
        runCurrent()
        val state = vm.uiState.value
        assertEquals(ids.foodId, state.activeFood.single().id)
        assertEquals(ids.scanId, state.activeFood.single().scans.single().id)
        assertEquals(ids.foodId, state.scanHistory.single().foodId)
        assertEquals(original.result.condition, state.scanHistory.single().condition)
        assertTrue(state.usedEvents.isEmpty() && state.discardedEvents.isEmpty())
    }

    @Test fun rejectsInvalidAndDemoDetailsBeforeCallingEvenAnAlternateRepository() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository()
        val vm = model(repo)
        runCurrent()
        accept(vm)
        for (invalid in listOf(details().copy(isDemo = true), details().copy(produceId = "demo-apple"),
                details().copy(quantity = Double.NaN), details().copy(name = ""), details().copy(unit = ""))) {
            failure(vm.createFoodFromScan(invalid, scan()))
        }
        assertTrue(repo.calls.isEmpty())
        assertTrue(repo.food.value.isEmpty() && repo.history.value.isEmpty())
    }

    @Test fun rejectsBeforeBuyingAndRescanCreationWithoutGeneratingReplacementFood() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository()
        val vm = model(repo)
        runCurrent()
        for (request in listOf(ScanRequest("before", ScanMode.BeforeBuying),
                ScanRequest("existing", ScanMode.AfterBuying, "food"),
                ScanRequest("missing", ScanMode.AfterBuying, "missing-food"))) {
            val submission = scan().copy(request = request)
            accept(vm, submission)
            failure(vm.createFoodFromScan(details(), submission))
            assertEquals(request, vm.scanRequests.value)
        }
        assertTrue(repo.calls.isEmpty())
    }

    @Test fun rejectsUnacceptedAlteredClosedAndReplacedPayloads() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository()
        val vm = model(repo)
        runCurrent()
        vm.onScanRequest(scan().request)
        failure(vm.createFoodFromScan(details(), scan()))
        accept(vm)
        failure(vm.createFoodFromScan(details(), scan().copy(result = scan().result.copy(confidence = 0.8f))))
        failure(vm.createFoodFromScan(details(), scan().copy(scannedAt = now.minusSeconds(120))))
        vm.onScanRequest(ScanRequest("replacement", ScanMode.AfterBuying))
        failure(vm.createFoodFromScan(details(), scan()))
        vm.onScanClosed()
        failure(vm.createFoodFromScan(details(), scan()))
        assertTrue(repo.calls.isEmpty())
    }

    @Test fun rejectsMissingFutureAndDemoAnalysisBeforePersistence() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository()
        val vm = model(repo)
        runCurrent()
        for (submission in listOf(scan().copy(scannedAt = null), scan().copy(scannedAt = now.plusSeconds(1)),
                scan().copy(result = DemoResults.create(FreshnessCondition.Fresh)),
                scan().copy(request = ScanRequest("demo-request", ScanMode.AfterBuying)))) {
            vm.onScanRequest(submission.request)
            assertTrue(vm.acceptAnalysis(submission) is AnalysisAcceptance.Rejected)
            failure(vm.createFoodFromScan(details(), submission))
        }
        assertTrue(repo.calls.isEmpty())
    }

    @Test fun successfulRequestIsConsumedEvenAfterHistoryIsClearedInTheSameViewModel() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository()
        val vm = model(repo)
        runCurrent()
        accept(vm)
        assertTrue(vm.createFoodFromScan(details(), scan()) is DatabaseResult.Success)
        vm.clearHistory()
        failure(vm.createFoodFromScan(details(), scan()))
        assertEquals(listOf("create", "clearHistory"), repo.calls)
        assertEquals(1, repo.food.value.size)
    }

    @Test fun repositoryFailureRetainsItsReasonAndAllowsAnExplicitRetry() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository()
        val vm = model(repo)
        runCurrent()
        accept(vm)
        for (reason in listOf(DatabaseError.Conflict, DatabaseError.Storage)) {
            repo.failure = DatabaseResult.Failure(reason, "Save could not commit")
            failure(vm.createFoodFromScan(details(), scan()), reason)
            assertEquals("Save could not commit", vm.uiState.value.error)
            assertTrue(repo.food.value.isEmpty() && repo.history.value.isEmpty())
        }
        repo.failure = null
        assertTrue(vm.createFoodFromScan(details(), scan()) is DatabaseResult.Success)
    }

    @Test fun repeatedTapsCannotStartAnotherCreationWhileTheFirstIsPending() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository()
        val vm = model(repo)
        runCurrent()
        accept(vm)
        val gate = CompletableDeferred<Unit>()
        repo.barrier = gate
        val first = async { vm.createFoodFromScan(details(), scan()) }
        runCurrent()
        assertFalse(first.isCompleted)
        failure(vm.createFoodFromScan(details(), scan()), DatabaseError.Conflict)
        assertEquals(listOf("create"), repo.calls)
        gate.complete(Unit)
        assertTrue(first.await() is DatabaseResult.Success)
        failure(vm.createFoodFromScan(details(), scan()))
        assertEquals(1, repo.food.value.size)
    }

    @Test fun canceledCallerGetsNoSuccessAndCanRetryAfterCanceledWork() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository()
        val vm = model(repo)
        runCurrent()
        accept(vm)
        repo.barrier = CompletableDeferred()
        var returned = false
        val caller = launch { vm.createFoodFromScan(details(), scan()); returned = true }
        runCurrent()
        caller.cancelAndJoin()
        assertFalse(returned)
        assertTrue(repo.food.value.isEmpty() && repo.history.value.isEmpty())
        repo.barrier = null
        assertTrue(vm.createFoodFromScan(details(), scan()) is DatabaseResult.Success)
    }

    @Test fun disconnectedInventoryCannotConfirmCreation() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository().apply { inventorySource = emptyFlow() }
        val vm = model(repo)
        runCurrent()
        accept(vm)
        failure(vm.createFoodFromScan(details(), scan()), DatabaseError.Storage)
        assertTrue(repo.calls.isEmpty())
        assertFalse(vm.uiState.value.inventoryConnected)
    }

    @Test fun explicitInventoryDateUsesTheInjectedClockZoneAcrossUtcMidnight() = runTest(dispatcher) {
        val localClock = Clock.fixed(Instant.parse("2026-11-29T20:00:00Z"), ZoneId.of("Asia/Colombo"))
        val repo = FakeFreshCheckRepository()
        val vm = model(repo, localClock)
        runCurrent()
        val submission = scan().copy(scannedAt = localClock.instant())
        accept(vm, submission)
        val input = details().copy(added = LocalDate.of(2026, 11, 30))
        assertTrue(vm.createFoodFromScan(input, submission) is DatabaseResult.Success)
        assertEquals(input.added, repo.food.value.single().added)
    }
}
