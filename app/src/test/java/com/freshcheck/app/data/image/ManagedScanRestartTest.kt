package com.freshcheck.app.data.image

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** Real durable journals, recreated coordinators and synthetic Room/image ports. */
class ManagedScanRestartTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun journal() = DurableScanAttemptJournal({ temporary.root })
    private fun coordinator(p: CoordinationPorts) = ManagedScanPersistenceCoordinator(p, p, p, p,
        RoomScanCommitInspector(p.source), AcceptedScanWriter { p.calls += "write"; p.writeAction() },
        journal(), coordinationClock)
    private suspend fun enrolled(p: CoordinationPorts) { journal().enroll(p.input.lease) }

    @Test fun normalSaveLeavesDurableIntentAndReleasedLeaseForRestartInspection() = runBlocking {
        val p = CoordinationPorts(); enrolled(p)
        assertTrue(coordinator(p).save(p.input) is ManagedScanSaveResult.Confirmed)
        val observed = coordinator(p).reconcile(p.input.lease.requestId)
        assertTrue(observed.attempt is ScanAttemptEvidence.Recorded)
        assertTrue(observed.room is ScanRoomEvidence.Found)
        assertEquals(ScanImageLeaseState.Released, (observed.lease as ScanImageResult.Success).value.state)
    }
    @Test fun lostAcknowledgementAndLaterAbsentRoomCannotCauseRecreatedReplay() = runBlocking {
        val p = CoordinationPorts(); enrolled(p)
        p.writeAction = { p.snapshot = coordinationSnapshot(p.input); throw IOException("Lost acknowledgement") }
        assertTrue(coordinator(p).save(p.input) is ManagedScanSaveResult.ReconciliationRequired)
        p.snapshot = ScanCommitSnapshot(null) // Synthetic later unavailable history; not an application delete.
        assertTrue(coordinator(p).save(p.input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(1, p.calls.count { it == "write" })
        assertFalse(p.calls.contains("release"))
        assertTrue(coordinator(p).reconcile(p.input.lease.requestId).attempt is ScanAttemptEvidence.Recorded)
    }
    @Test fun failureWithNoRoomRowStillBlocksEveryRecreatedCoordinator() = runBlocking {
        val p = CoordinationPorts(); enrolled(p)
        p.writeAction = { ScanWriteAcknowledgement.NotConfirmed("Synthetic uncertain failure") }
        repeat(3) { assertTrue(coordinator(p).save(p.input) is ManagedScanSaveResult.ReconciliationRequired) }
        assertEquals(1, p.calls.count { it == "write" })
    }
    @Test fun independentConcurrentCoordinatorsCannotBothEnterMutation() = runBlocking {
        val p = CoordinationPorts(); enrolled(p)
        p.writeAction = { delay(20); p.snapshot = coordinationSnapshot(p.input); ScanWriteAcknowledgement.Confirmed() }
        val results = List(2) { async { coordinator(p).save(p.input) } }.awaitAll()
        assertEquals(1, p.calls.count { it == "write" })
        assertEquals(1, results.count { it is ManagedScanSaveResult.Confirmed })
    }
    @Test fun legacyLeaseWithoutEnrollmentIsReadOnlyAndCannotBeAdopted() = runBlocking {
        val p = CoordinationPorts()
        assertTrue(coordinator(p).save(p.input) is ManagedScanSaveResult.ReconciliationRequired)
        val evidence = coordinator(p).inspect(p.input)
        assertEquals(ScanAttemptEvidence.NotEnrolled, evidence.attempt)
        assertEquals(p.input.lease.requestId, evidence.requestId)
        assertTrue(p.calls.none { it in listOf("write", "release", "publish") })
    }
    @Test fun contradictoryInputAfterRestartIsExplicitAndCannotBeReplayed() = runBlocking {
        val p = CoordinationPorts(); enrolled(p); journal().claim(p.input)
        val changed = p.input.copy(submission = p.input.submission.copy(result = p.input.submission.result.copy(confidence = 0.7f)))
        val inspection = coordinator(p).inspect(changed)
        assertTrue(inspection.problems.any { it.contains("conflicts") })
        assertTrue(coordinator(p).save(changed) is ManagedScanSaveResult.ReconciliationRequired)
        assertFalse(p.calls.contains("write"))
    }
    @Test fun requestOnlyRecoveryReportsRawRoomAndPendingLeaseWithoutInventingAnalysis() = runBlocking {
        val p = CoordinationPorts(); enrolled(p); journal().claim(p.input)
        p.snapshot = coordinationSnapshot(p.input)
        val observed = coordinator(p).reconcile(p.input.lease.requestId)
        assertEquals(p.input.lease.requestId, observed.requestId)
        assertEquals(p.snapshot.scan, (observed.room as ScanRoomEvidence.Found).scan)
        assertEquals(ScanImageLeaseState.Pending, (observed.lease as ScanImageResult.Success).value.state)
        assertTrue(p.calls.none { it in listOf("write", "release", "publish") })
    }
    @Test fun unavailableRoomRemainsUnavailableAlongsideRecordedIntent() = runBlocking {
        val p = CoordinationPorts(); enrolled(p); journal().claim(p.input)
        p.readAction = { throw IOException("Synthetic unavailable Room") }
        val observed = coordinator(p).reconcile(p.input.lease.requestId)
        assertTrue(observed.room is ScanRoomEvidence.Unavailable)
        assertTrue(observed.attempt is ScanAttemptEvidence.Recorded)
        assertFalse(p.calls.contains("release"))
    }
    @Test fun cancellationAfterCommitRetainsRestartEvidenceWithoutRelease() = runBlocking {
        val p = CoordinationPorts(); enrolled(p)
        p.writeAction = { p.snapshot = coordinationSnapshot(p.input); throw CancellationException("Lost commit response") }
        try { coordinator(p).save(p.input); fail("Expected cancellation") } catch (_: CancellationException) { }
        val observed = coordinator(p).reconcile(p.input.lease.requestId)
        assertTrue(observed.room is ScanRoomEvidence.Found)
        assertEquals(ScanImageLeaseState.Pending, (observed.lease as ScanImageResult.Success).value.state)
        assertTrue(coordinator(p).save(p.input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(1, p.calls.count { it == "write" })
    }
    @Test fun corruptAttemptBlocksMutationAndRecoveryStillReadsIndependentRoomEvidence() = runBlocking {
        val p = CoordinationPorts(); enrolled(p); journal().claim(p.input)
        temporary.root.walkTopDown().first { it.name == "intent.record" }.writeBytes(byteArrayOf(1))
        p.snapshot = coordinationSnapshot(p.input)
        val observed = coordinator(p).reconcile(p.input.lease.requestId)
        assertTrue(observed.attempt is ScanAttemptEvidence.Corrupt)
        assertTrue(observed.room is ScanRoomEvidence.Found)
        assertTrue(coordinator(p).save(p.input) is ManagedScanSaveResult.ReconciliationRequired)
        assertFalse(p.calls.contains("write"))
    }
    @Test fun requestOnlyRecoveryFlagsKnownRoomContradictionsExplicitly() = runBlocking {
        val p = CoordinationPorts(); enrolled(p); journal().claim(p.input)
        val state = coordinationSnapshot(p.input)
        p.snapshot = state.copy(scan = state.scan!!.copy(imageUri = "content://contradictory"))
        val observed = coordinator(p).reconcile(p.input.lease.requestId)
        assertTrue(observed.room is ScanRoomEvidence.Found)
        assertTrue(observed.problems.any { it.contains("contradicts") })
        assertFalse(p.calls.contains("release"))
    }
    @Test fun requestOnlyRecoveryReportsMissingLinkedFoodWithoutInventingDetails() = runBlocking {
        val p = CoordinationPorts(coordinationInput(com.freshcheck.app.ui.scan.ScanMode.AfterBuying))
        enrolled(p); journal().claim(p.input)
        p.snapshot = coordinationSnapshot(p.input).copy(food = null)
        val observed = coordinator(p).reconcile(p.input.lease.requestId)
        assertTrue(observed.problems.any { it.contains("linked food record is missing") })
        assertNull((observed.room as ScanRoomEvidence.Found).linkedFood)
    }
    @Test fun absentRoomWithRecordedIntentIsExplicitlyNotRollback() = runBlocking {
        val p = CoordinationPorts(); enrolled(p); journal().claim(p.input)
        val observed = coordinator(p).inspect(p.input)
        assertEquals(ScanCommitInspection.NotFound, observed.commit)
        assertTrue(observed.problems.any { it.contains("rollback is not established") })
        assertTrue(coordinator(p).reconcile(p.input.lease.requestId).problems.any { it.contains("rollback is not established") })
    }
    @Test fun releasedLeaseWithoutAttemptDoesNotImplyCommit() = runBlocking {
        val p = CoordinationPorts(); enrolled(p)
        p.state = p.state.copy(state = ScanImageLeaseState.Released)
        val observed = coordinator(p).reconcile(p.input.lease.requestId)
        assertTrue(observed.attempt is ScanAttemptEvidence.Ready)
        assertTrue(observed.problems.any { it.contains("not commit proof") })
        assertEquals(ScanRoomEvidence.NotFound, observed.room)
    }
    @Test fun unknownRequestRecoveryCreatesNothingAndReportsMissingContext() = runBlocking {
        val p = CoordinationPorts()
        val observed = coordinator(p).reconcile("unknown-request")
        assertEquals(ScanAttemptEvidence.NotEnrolled, observed.attempt)
        assertNull(observed.lease); assertNull(observed.image); assertNull(observed.registration)
        assertTrue(observed.problems.isNotEmpty())
        assertTrue(temporary.root.listFiles()!!.isEmpty())
    }
}
