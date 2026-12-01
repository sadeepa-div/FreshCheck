package com.freshcheck.app.data.image

import com.freshcheck.app.ui.scan.ScanMode
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ManagedScanPersistenceCoordinatorTest {
    private fun reconciliation(result: ManagedScanSaveResult): ManagedScanSaveResult.ReconciliationRequired {
        assertTrue(result.toString(), result is ManagedScanSaveResult.ReconciliationRequired)
        return result as ManagedScanSaveResult.ReconciliationRequired
    }
    @Test fun standaloneSaveConfirmsExactRoomRecordBeforeDurableRelease() = runBlocking {
        val p = CoordinationPorts()
        val result = p.coordinator().save(p.input)
        assertEquals(ManagedScanSaveResult.Confirmed(ScanCommitReceipt("synthetic-request", "committed-scan", null)), result)
        assertTrue(p.calls.indexOf("write") < p.calls.indexOf("release"))
        assertTrue(p.calls.subList(p.calls.indexOf("write") + 1, p.calls.indexOf("release")).contains("room"))
        assertEquals(ScanImageLeaseState.Released, p.state.state)
    }
    @Test fun rescanPreservesExistingFoodIdAndMode() = runBlocking {
        val p = CoordinationPorts(coordinationInput(ScanMode.AfterBuying, "existing-food"))
        val result = p.coordinator().save(p.input) as ManagedScanSaveResult.Confirmed
        assertEquals("existing-food", result.receipt.foodId)
        assertEquals(ScanMode.AfterBuying, p.snapshot.scan!!.mode)
        assertEquals("existing-food", p.snapshot.scan!!.originalFoodId)
    }
    @Test fun atomicCreationConfirmsFoodAndInitialScanAndReturnedIds() = runBlocking {
        val p = CoordinationPorts(coordinationInput(ScanMode.AfterBuying))
        val result = p.coordinator().save(p.input) as ManagedScanSaveResult.Confirmed
        assertEquals("created-food", result.receipt.foodId)
        assertEquals(p.input.newFood!!.quantity, p.snapshot.food!!.quantity, 0.0)
    }
    @Test fun mismatchedLeaseRequestAndImageAreRejectedWithoutBoundaryCalls() = runBlocking {
        val p = CoordinationPorts()
        for (bad in listOf(p.input.copy(lease = p.input.lease.copy(requestId = "different")),
            p.input.copy(image = p.input.image.copy(byteCount = 21)),
            p.input.copy(lease = p.input.lease.copy(token = "invalid")))) {
            assertTrue(p.coordinator().save(bad) is ManagedScanSaveResult.Rejected)
        }
        assertTrue(p.calls.isEmpty())
    }
    @Test fun demoAndMissingOrFutureTimestampsAreRejectedBeforePersistence() = runBlocking {
        val p = CoordinationPorts()
        val s = p.input.submission
        for (bad in listOf(s.copy(result = s.result.copy(isDemo = true)), s.copy(scannedAt = null),
            s.copy(scannedAt = coordinationNow.plusSeconds(1)),
            s.copy(request = s.request.copy(requestId = "demo-request")))) {
            assertTrue(p.coordinator().save(p.input.copy(submission = bad)) is ManagedScanSaveResult.Rejected)
        }
        assertTrue(p.calls.isEmpty())
    }
    @Test fun invalidNewFoodShapeNeverCallsPersistence() = runBlocking {
        val p = CoordinationPorts(coordinationInput(ScanMode.AfterBuying))
        for (bad in listOf(p.input.copy(newFood = null),
            p.input.copy(newFood = p.input.newFood!!.copy(isDemo = true)),
            p.input.copy(newFood = p.input.newFood!!.copy(quantity = Double.NaN)))) {
            assertTrue(p.coordinator().save(bad) is ManagedScanSaveResult.Rejected)
        }
        assertTrue(p.calls.isEmpty())
    }
    @Test fun unresolvedOrDifferentRegistrationPreservesLeaseAndNeverPublishes() = runBlocking {
        for (mapping in listOf(ScanImageReferenceResolution.Unresolved, ScanImageReferenceResolution.External,
            ScanImageReferenceResolution.Managed(coordinationInput().image.copy(sha256 = "b".repeat(64))))) {
            val p = CoordinationPorts().apply { registration = mapping }
            reconciliation(p.coordinator().save(p.input))
            assertFalse(p.calls.contains("write")); assertFalse(p.calls.contains("release")); assertFalse(p.calls.contains("publish"))
        }
    }
    @Test fun missingChangedOrUnverifiableBytesPreventMutation() = runBlocking {
        for (error in listOf(ScanImageError.MissingImage, ScanImageError.IntegrityMismatch, ScanImageError.UnsafePath)) {
            val p = CoordinationPorts().apply { imageResult = ScanImageResult.Failure(error, "Synthetic verification failure") }
            reconciliation(p.coordinator().save(p.input))
            assertFalse(p.calls.contains("write")); assertEquals(ScanImageLeaseState.Pending, p.state.state)
        }
    }
    @Test fun corruptLeaseJournalAndWarningsBlockMutation() = runBlocking {
        val p = CoordinationPorts().apply { leaseFailure = ScanImageResult.Failure(ScanImageError.CorruptJournal, "Synthetic corrupt journal") }
        reconciliation(p.coordinator().save(p.input))
        p.leaseFailure = null
        p.leaseWarnings = setOf(ScanImageWarning.TemporaryCleanupPending)
        reconciliation(p.coordinator().save(p.input))
        assertFalse(p.calls.contains("write"))
    }
    @Test fun exactLeaseRecordIdentityAndPendingStateAreRequired() = runBlocking {
        val p = CoordinationPorts()
        p.state = p.state.copy(lease = p.input.lease.copy(requestId = "another"))
        reconciliation(p.coordinator().save(p.input))
        p.state = ScanImageLeaseRecord(p.input.lease, ScanImageLeaseState.Released)
        assertTrue(p.coordinator().save(p.input) is ManagedScanSaveResult.Rejected)
        assertFalse(p.calls.contains("write"))
    }
    @Test fun failedPublicationOrChangedUriCannotRewriteAcceptedSubmission() = runBlocking {
        for (result in listOf(ScanImageResult.Failure(ScanImageError.IdentityUnavailable, "Synthetic failure"),
            ScanImageResult.Success("content://another/image"))) {
            val p = CoordinationPorts().apply { publication = result }
            reconciliation(p.coordinator().save(p.input))
            assertFalse(p.calls.contains("write")); assertEquals(ScanImageLeaseState.Pending, p.state.state)
        }
    }
    @Test fun preexistingExactRequestIsInspectedWithoutReplayOrAutomaticRelease() = runBlocking {
        val p = CoordinationPorts().apply { snapshot = coordinationSnapshot(input) }
        val result = reconciliation(p.coordinator().save(p.input))
        assertTrue(result.inspection is ScanCommitInspection.ExactMatch)
        assertFalse(p.calls.contains("write")); assertFalse(p.calls.contains("release"))
    }
    @Test fun preexistingConflictingRequestBlocksMutation() = runBlocking {
        val p = CoordinationPorts().apply {
            snapshot = coordinationSnapshot(input).let { it.copy(scan = it.scan!!.copy(imageUri = "content://other")) }
        }
        reconciliation(p.coordinator().save(p.input))
        assertFalse(p.calls.contains("write")); assertFalse(p.calls.contains("release"))
    }
    @Test fun databaseReadFailureNeverBecomesPermissionToMutate() = runBlocking {
        val p = CoordinationPorts().apply { readAction = { throw IOException("Synthetic Room failure") } }
        reconciliation(p.coordinator().save(p.input))
        assertFalse(p.calls.contains("write")); assertEquals(ScanImageLeaseState.Pending, p.state.state)
    }
    @Test fun unacknowledgedRepositoryFailureIsNotRetriedEvenIfTheRowIsAbsent() = runBlocking {
        val p = CoordinationPorts().apply { writeAction = { ScanWriteAcknowledgement.NotConfirmed("Synthetic repository failure") } }
        val c = p.coordinator()
        assertFalse(reconciliation(c.save(p.input)).databaseAcknowledged)
        reconciliation(c.save(p.input))
        assertEquals(1, p.calls.count { it == "write" }); assertFalse(p.calls.contains("release"))
    }
    @Test fun commitWithoutAcknowledgementReturnsReconciliationAndRetainsLease() = runBlocking {
        val p = CoordinationPorts().apply {
            writeAction = { snapshot = coordinationSnapshot(input); ScanWriteAcknowledgement.NotConfirmed("Commit acknowledgement lost") }
        }
        val result = reconciliation(p.coordinator().save(p.input))
        assertFalse(result.databaseAcknowledged)
        assertTrue(result.inspection is ScanCommitInspection.ExactMatch)
        assertEquals(ScanImageLeaseState.Pending, p.state.state)
    }
    @Test fun exceptionAfterCommitIsRecoverableThroughReadOnlyInspection() = runBlocking {
        val p = CoordinationPorts().apply {
            writeAction = { snapshot = coordinationSnapshot(input); throw IOException("Interrupted response") }
        }
        val c = p.coordinator()
        reconciliation(c.save(p.input))
        val before = p.calls.count { it == "write" }
        val observed = c.inspect(p.input)
        assertTrue(observed.commit is ScanCommitInspection.ExactMatch)
        assertEquals(before, p.calls.count { it == "write" }); assertFalse(p.calls.contains("release"))
    }
    @Test fun acknowledgedSaveWithMissingOrDifferentRowNeverReleases() = runBlocking {
        for (snapshot in listOf(ScanCommitSnapshot(null), coordinationSnapshot(coordinationInput()).let {
            it.copy(scan = it.scan!!.copy(confidence = 0.5f))
        })) {
            val p = CoordinationPorts().apply { writeAction = { this.snapshot = snapshot; ScanWriteAcknowledgement.Confirmed() } }
            assertTrue(reconciliation(p.coordinator().save(p.input)).databaseAcknowledged)
            assertFalse(p.calls.contains("release"))
        }
    }
    @Test fun creationReturnIdsMustMatchTheExactRoomReceipt() = runBlocking {
        val p = CoordinationPorts(coordinationInput(ScanMode.AfterBuying)).apply {
            writeAction = { snapshot = coordinationSnapshot(input); ScanWriteAcknowledgement.Confirmed(
                ScanCommitReceipt(input.submission.request.requestId, "wrong-scan", "created-food")) }
        }
        reconciliation(p.coordinator().save(p.input))
        assertFalse(p.calls.contains("release"))
    }
    @Test fun identityOrLeaseChangesDuringWritePreventRelease() = runBlocking {
        val p = CoordinationPorts().apply {
            writeAction = {
                snapshot = coordinationSnapshot(input)
                registration = ScanImageReferenceResolution.Unresolved
                ScanWriteAcknowledgement.Confirmed()
            }
        }
        reconciliation(p.coordinator().save(p.input))
        assertFalse(p.calls.contains("release"))
    }
    @Test fun failedReleaseKeepsPendingOwnershipAndSurfacesConfirmedRoomEvidence() = runBlocking {
        val p = CoordinationPorts().apply { releaseResult = ScanImageResult.Failure(ScanImageError.JournalUnavailable, "Synthetic release failure") }
        val c = p.coordinator()
        val result = reconciliation(c.save(p.input))
        assertTrue(result.databaseAcknowledged); assertTrue(result.inspection is ScanCommitInspection.ExactMatch)
        assertEquals(ScanImageLeaseState.Pending, p.state.state)
        reconciliation(c.save(p.input))
        assertEquals(1, p.calls.count { it == "write" })
    }
    @Test fun releaseWarningOrUncertainDurableReleaseIsNotNormalSuccess() = runBlocking {
        val p = CoordinationPorts().apply { releaseResult = ScanImageResult.Success(Unit, setOf(ScanImageWarning.TemporaryCleanupPending)) }
        assertTrue(reconciliation(p.coordinator().save(p.input)).databaseAcknowledged)
    }
    @Test fun failedReleaseAcknowledgementMayAlreadyBeDurableAndInspectionReportsThat() = runBlocking {
        val p = CoordinationPorts().apply {
            releaseAction = { state = state.copy(state = ScanImageLeaseState.Released); throw IOException("Lost lease acknowledgement") }
        }
        val c = p.coordinator()
        reconciliation(c.save(p.input))
        val inspected = c.inspect(p.input)
        assertEquals(ScanImageLeaseState.Released, (inspected.lease as ScanImageResult.Success).value.state)
        assertTrue(inspected.commit is ScanCommitInspection.ExactMatch)
    }
    @Test fun cancellationDuringMutationPropagatesAndNeverReleasesOrReplays() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val p = CoordinationPorts().apply { writeAction = { entered.complete(Unit); awaitCancellation() } }
        val c = p.coordinator()
        val work = async { c.save(p.input) }
        entered.await(); work.cancel()
        try { work.await(); fail("Expected cancellation") } catch (_: CancellationException) { }
        // A canceled Deferred can expose the parent Job cancellation cause instead of the inner wrapper.
        reconciliation(c.save(p.input))
        assertEquals(1, p.calls.count { it == "write" }); assertFalse(p.calls.contains("release"))
    }
    @Test fun cancellationAfterCommitLeavesReadOnlyRecoveryEvidence() = runBlocking {
        val p = CoordinationPorts().apply {
            writeAction = { snapshot = coordinationSnapshot(input); throw CancellationException("Synthetic lost commit response") }
        }
        val c = p.coordinator()
        try { c.save(p.input); fail("Expected cancellation") } catch (_: ManagedScanSaveCancelled) { }
        assertTrue(c.inspect(p.input).commit is ScanCommitInspection.ExactMatch)
        assertEquals(ScanImageLeaseState.Pending, p.state.state)
    }
    @Test fun cancellationDuringReleaseReportsUncertainDurableOwnership() = runBlocking {
        val p = CoordinationPorts().apply {
            releaseAction = { state = state.copy(state = ScanImageLeaseState.Released); throw CancellationException("Synthetic interrupted release") }
        }
        val c = p.coordinator()
        try { c.save(p.input); fail("Expected cancellation") } catch (_: ManagedScanSaveCancelled) { }
        assertEquals(ScanImageLeaseState.Released, (c.inspect(p.input).lease as ScanImageResult.Success).value.state)
    }
    @Test fun concurrentDuplicateCallsPerformOnlyOneMutationAndRelease() = runBlocking {
        val p = CoordinationPorts()
        val c = p.coordinator()
        val results = List(2) { async { c.save(p.input) } }.awaitAll()
        assertEquals(1, results.count { it is ManagedScanSaveResult.Confirmed })
        assertEquals(1, p.calls.count { it == "write" }); assertEquals(1, p.calls.count { it == "release" })
    }
    @Test fun failedPostReleaseReadDoesNotClaimNormalCompletion() = runBlocking {
        val p = CoordinationPorts().apply {
            inspectAction = { if (state.state == ScanImageLeaseState.Released) throw IOException("Synthetic lost journal read") }
        }
        val result = reconciliation(p.coordinator().save(p.input))
        assertTrue(result.databaseAcknowledged)
        assertEquals(ScanImageLeaseState.Released, p.state.state)
    }
    @Test fun cancellationDuringPreparationNeverEntersTheMutationBoundary() = runBlocking {
        val p = CoordinationPorts().apply { resolveAction = { throw CancellationException("Synthetic canceled preparation") } }
        try { p.coordinator().save(p.input); fail("Expected cancellation") } catch (_: CancellationException) { }
        assertFalse(p.calls.contains("write")); assertFalse(p.calls.contains("release"))
        assertEquals(ScanImageLeaseState.Pending, p.state.state)
    }
    @Test fun independentlyChangedLeaseDuringPersistenceIsNotReleasedAgain() = runBlocking {
        val p = CoordinationPorts().apply {
            writeAction = {
                snapshot = coordinationSnapshot(input)
                state = state.copy(state = ScanImageLeaseState.Released)
                ScanWriteAcknowledgement.Confirmed()
            }
        }
        assertTrue(reconciliation(p.coordinator().save(p.input)).databaseAcknowledged)
        assertFalse(p.calls.contains("release"))
    }
    @Test fun recreatedCoordinatorInspectionIsReadOnlyAndDoesNotReacquireOrRepublish() = runBlocking {
        val p = CoordinationPorts().apply { snapshot = coordinationSnapshot(input) }
        val observed = p.coordinator().inspect(p.input)
        assertTrue(observed.commit is ScanCommitInspection.ExactMatch)
        assertFalse(p.calls.any { it in listOf("write", "release", "publish") })
        assertEquals(ScanImageLeaseState.Pending, p.state.state)
    }
}
