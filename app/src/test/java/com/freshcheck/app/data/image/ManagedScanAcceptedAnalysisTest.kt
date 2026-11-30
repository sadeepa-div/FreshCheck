package com.freshcheck.app.data.image

import androidx.lifecycle.ViewModelStore
import com.freshcheck.app.integration.*
import com.freshcheck.app.ui.scan.ScanMode
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*

/** Real ViewModel entry points with a synthetic repository and a separate synthetic read model. */
@OptIn(ExperimentalCoroutinesApi::class)
class ManagedScanAcceptedAnalysisTest {
    private val dispatcher = StandardTestDispatcher()
    private val stores = mutableListOf<ViewModelStore>()
    @Before fun main() = Dispatchers.setMain(dispatcher)
    @After fun clear() {
        stores.forEach { it.clear() }
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }
    private fun owner(repo: FakeFreshCheckRepository) = FreshCheckViewModel({ repo }, dispatcher, coordinationClock).also {
        stores += ViewModelStore().apply { put("synthetic-owner", it) }
    }
    private fun coordinator(p: CoordinationPorts, owner: FreshCheckViewModel, repo: FakeFreshCheckRepository): ManagedScanPersistenceCoordinator {
        val adapter = ViewModelAcceptedScanWriter(owner)
        val writer = AcceptedScanWriter { input ->
            val ack = adapter.save(input)
            if (ack is ScanWriteAcknowledgement.Confirmed) {
                val row = repo.history.value.single()
                val snapshot = coordinationSnapshot(input)
                p.snapshot = snapshot.copy(scan = snapshot.scan!!.copy(id = row.id, foodId = row.foodId,
                    originalFoodId = row.foodId), food = snapshot.food?.copy(id = requireNotNull(row.foodId)))
            }
            ack
        }
        return ManagedScanPersistenceCoordinator(p, p, p, p, RoomScanCommitInspector(p.source, dispatcher),
            writer, p.attempts, coordinationClock, dispatcher)
    }
    @Test fun unacceptedAnalysisCannotReachTheRepositoryOrReleaseALease() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository(); val vm = owner(repo); runCurrent()
        val p = CoordinationPorts()
        vm.onScanRequest(p.input.submission.request)
        val result = coordinator(p, vm, repo).save(p.input)
        assertTrue(result is ManagedScanSaveResult.ReconciliationRequired)
        assertTrue(repo.calls.isEmpty()); assertFalse(p.calls.contains("release"))
    }
    @Test fun exactAcceptedStandalonePayloadUsesExistingSavePath() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository(); val vm = owner(repo); runCurrent()
        val p = CoordinationPorts()
        vm.onScanRequest(p.input.submission.request)
        assertEquals(AnalysisAcceptance.Accepted, vm.acceptAnalysis(p.input.submission))
        val result = coordinator(p, vm, repo).save(p.input)
        assertTrue(result.toString(), result is ManagedScanSaveResult.Confirmed)
        assertEquals(listOf("scan"), repo.calls)
        assertEquals(p.input.submission, repo.saved)
    }
    @Test fun exactAcceptedNewFoodUsesExistingAtomicCreationPathAndIds() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository(); val vm = owner(repo); runCurrent()
        val p = CoordinationPorts(coordinationInput(ScanMode.AfterBuying))
        vm.onScanRequest(p.input.submission.request)
        vm.acceptAnalysis(p.input.submission)
        val result = coordinator(p, vm, repo).save(p.input) as ManagedScanSaveResult.Confirmed
        assertEquals(listOf("create"), repo.calls)
        assertEquals(repo.food.value.single().id, result.receipt.foodId)
        assertEquals(p.input.newFood, repo.creationDetails)
        assertEquals(p.input.submission, repo.saved)
    }
    @Test fun alteredAcceptedResultIsRejectedByViewModelEvenWithMatchingImageAndLease() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository(); val vm = owner(repo); runCurrent()
        val p = CoordinationPorts()
        vm.onScanRequest(p.input.submission.request); vm.acceptAnalysis(p.input.submission)
        val changed = p.input.copy(submission = p.input.submission.copy(result = p.input.submission.result.copy(confidence = 0.5f)))
        assertTrue(coordinator(p, vm, repo).save(changed) is ManagedScanSaveResult.ReconciliationRequired)
        assertTrue(repo.calls.isEmpty()); assertFalse(p.calls.contains("release"))
    }
    @Test fun closedRequestWhileImagePublicationIsPendingCannotBeSaved() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository(); val vm = owner(repo); runCurrent()
        val p = CoordinationPorts()
        vm.onScanRequest(p.input.submission.request); vm.acceptAnalysis(p.input.submission)
        vm.onScanClosed()
        assertTrue(coordinator(p, vm, repo).save(p.input) is ManagedScanSaveResult.ReconciliationRequired)
        assertTrue(repo.calls.isEmpty()); assertEquals(ScanImageLeaseState.Pending, p.state.state)
    }
    @Test fun noReadyRepositoryIsNotASaveOrLeaseRelease() = runTest(dispatcher) {
        val repo = FakeFreshCheckRepository()
        repo.inventorySource = kotlinx.coroutines.flow.emptyFlow()
        val vm = owner(repo); runCurrent()
        val p = CoordinationPorts()
        vm.onScanRequest(p.input.submission.request); vm.acceptAnalysis(p.input.submission)
        assertTrue(coordinator(p, vm, repo).save(p.input) is ManagedScanSaveResult.ReconciliationRequired)
        assertTrue(repo.calls.isEmpty()); assertFalse(p.calls.contains("release"))
    }
}
