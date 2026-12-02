package com.freshcheck.app.integration

import com.freshcheck.app.data.image.*
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.*
import java.util.concurrent.CompletableFuture

/** Synthetic ports verify adapter ordering; native suite separately exercises actual Room/decoding. */
@OptIn(ExperimentalCoroutinesApi::class)
class RealScanPersistenceBridgeTest {
    private val at = Instant.parse("2026-11-30T10:11:12.123456789Z")
    private val clock = Clock.fixed(at.plusSeconds(10), ZoneOffset.UTC)
    private fun original(mode: ScanMode = ScanMode.BeforeBuying, food: String? = null) =
        ScanSubmission(ScanRequest("real-request", mode, food),
            AnalysisResult("Unidentified produce", ProduceCategory.Unknown, FreshnessCondition.Uncertain,
                analyzedAtLabel = at.toString()), at)

    private inner class Ports(val original: ScanSubmission = original()) : ScanImageStore, PendingScanImageLeases,
        ScanImageUriPublisher, ScanImageReferenceResolver {
        val image = ManagedScanImage("12345678-1234-1234-1234-123456789abc", ScanImageFormat.Jpeg, 100, "a".repeat(64))
        val lease = PendingScanImageLease("87654321-4321-4321-4321-123456789abc", original.request.requestId, image)
        val uri = "content://com.freshcheck.app.scanimages/v1/${image.id}"
        val info = PreparedImageInfo(ImageAcquisition(original.request, "original-token", AcquisitionSource.Camera, at),
            PreparedImageFormat.Jpeg, 100, "a".repeat(64), 8, 6, 6, 8, 6)
        val calls = mutableListOf<String>()
        var evidence: ScanAttemptEvidence = ScanAttemptEvidence.NotEnrolled
        var imported: ImageImportRequest? = null
        var importResult: ScanImageResult<ManagedScanImage> = ScanImageResult.Success(image)
        var verifyResult: ScanImageResult<Unit> = ScanImageResult.Success(Unit)
        var leaseResult: ScanImageResult<PendingScanImageLease> = ScanImageResult.Success(lease)
        var publishResult: ScanImageResult<String> = ScanImageResult.Success(uri)
        var resolution: ScanImageReferenceResolution = ScanImageReferenceResolution.Managed(image)
        var acceptance: AnalysisAcceptance = AnalysisAcceptance.Accepted
        var accepted: ScanSubmission? = null
        var saved: ManagedScanSave? = null
        var outcome: ManagedScanSaveResult = ManagedScanSaveResult.Confirmed(
            ScanCommitReceipt(original.request.requestId, "room-scan", original.request.rescanFoodId))
        var importWork: suspend () -> Unit = {}
        var publishWork: suspend () -> Unit = {}
        var saveWork: suspend () -> Unit = {}
        var current = true
        var releases = 0
        var retains = 0
        val source = object : PreparedScanImage {
            override val info = this@Ports.info
            override val originalFile = File("synthetic-original.jpg").absoluteFile
            override fun discard() = CompletableFuture.completedFuture(Unit).also { releases++ }
        }
        val readers = PreparedImageReaders(source)
        fun reader(): RetainedScanImageReader? { retains++; return readers.retain() }
        private val attempts = object : ScanAttemptStore {
            override suspend fun inspect(requestId: String): ScanAttemptEvidence { calls += "attempt-inspect"; return evidence }
            override suspend fun claim(input: ManagedScanSave): ScanAttemptClaim = error("Coordinator owns attempt reservation")
        }
        fun backend() = ScannerPersistenceBackend(this, this, this, this, attempts, { submission ->
            calls += "accept"; accepted = submission; acceptance
        }, { input ->
            calls += "save"; saved = input; saveWork(); outcome
        }, { requestId ->
            calls += "reconcile"
            ScanRestartReconciliation(requestId, evidence, ScanRoomEvidence.NotFound, null, null, null,
                listOf("Synthetic read-only evidence; missing is not rollback."))
        }, {
            calls += "inspect"
            ManagedScanReconciliation(emptyList(), ScanCommitInspection.NotFound, null, null, null)
        })
        override suspend fun importImage(request: ImageImportRequest): ScanImageResult<ManagedScanImage> {
            calls += "import"; imported = request; importWork(); return importResult
        }
        override suspend fun verify(image: ManagedScanImage): ScanImageResult<Unit> {
            calls += "verify"; return verifyResult
        }
        override suspend fun <T> read(image: ManagedScanImage, block: (java.io.InputStream) -> T): ScanImageResult<T> =
            error("No alternate image reader")
        override suspend fun acquire(requestId: String, image: ManagedScanImage): ScanImageResult<PendingScanImageLease> {
            calls += "acquire"
            if (leaseResult is ScanImageResult.Success) evidence = ScanAttemptEvidence.Ready(lease)
            return leaseResult
        }
        override suspend fun inspect(token: String): ScanImageResult<ScanImageLeaseRecord> {
            calls += "lease-inspect"; return ScanImageResult.Success(ScanImageLeaseRecord(lease, ScanImageLeaseState.Pending))
        }
        override suspend fun pending(): ScanImageResult<List<PendingScanImageLease>> = ScanImageResult.Success(listOf(lease))
        override suspend fun release(lease: PendingScanImageLease): ScanImageResult<Unit> = error("Bridge MUST NOT release")
        override suspend fun publish(image: ManagedScanImage): ScanImageResult<String> {
            calls += "publish"; publishWork(); return publishResult
        }
        override suspend fun resolve(reference: String): ScanImageReferenceResolution {
            calls += "resolve"; return resolution
        }
    }

    private fun bridge(scope: CoroutineScope, dispatcher: CoroutineDispatcher, p: Ports) =
        RealScanPersistenceBridge(scope, { p.backend() }, { p.current && it == p.original.request }, clock, dispatcher)
    private fun state(b: RealScanPersistenceBridge) = b.states.value.getValue("real-request")

    @Test fun originalIdentityNanosecondsAndOnlyManagedUriReachAcceptanceAndOneSave() = runTest {
        val p = Ports(); val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        val final = p.accepted!!
        assertSame(p.original.request, final.request)
        assertEquals(at, final.scannedAt)
        assertEquals(p.original.result, final.result.copy(imageUri = null))
        assertEquals(p.uri, final.result.imageUri)
        assertNull(final.result.confidence); assertNull(final.result.produceId)
        assertEquals(ProduceCategory.Unknown, final.result.category)
        assertEquals(FreshnessCondition.Uncertain, final.result.condition)
        assertEquals("file", java.net.URI(p.imported!!.sourceUri).scheme)
        assertEquals(p.original.request.requestId, p.imported!!.requestId)
        assertFalse(p.imported!!.isDemo)
        assertEquals(final, p.saved!!.submission)
        assertEquals(p.image, p.saved!!.image); assertEquals(p.lease, p.saved!!.lease)
        assertNull(p.saved!!.newFood)
        assertEquals(listOf("attempt-inspect", "import", "verify", "acquire", "attempt-inspect",
            "lease-inspect", "publish", "resolve", "accept", "save"), p.calls)
        assertEquals(ScannerSavePhase.Confirmed, state(b).phase)
    }
    @Test fun standaloneBeforeBuyingCannotCreateOrAssociateFood() = runTest {
        val p = Ports(); val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        assertEquals(ScanMode.BeforeBuying, p.saved!!.submission.request.mode)
        assertNull(p.saved!!.submission.rescanFoodId); assertNull(p.saved!!.newFood)
    }
    @Test fun existingFoodRescanKeepsExactFoodIdentity() = runTest {
        val p = Ports(original(ScanMode.AfterBuying, "existing-food"))
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        assertSame(p.original.request, p.saved!!.submission.request)
        assertEquals("existing-food", p.saved!!.submission.rescanFoodId)
        assertNull(p.saved!!.newFood); assertEquals(ScannerSavePhase.Confirmed, state(b).phase)
    }
    @Test fun newFoodIsBlockedBeforeRetainingOrImportingWithoutExplicitForm() = runTest {
        val p = Ports(original(ScanMode.AfterBuying))
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        assertEquals(0, p.retains); assertTrue(p.calls.isEmpty()); assertNull(p.saved)
        assertTrue(state(b).message.contains("explicit")); assertEquals(ScannerSavePhase.Failed, state(b).phase)
    }
    @Test fun beforeBuyingWithFoodAssociationIsRejectedInsteadOfRewritingIt() = runTest {
        val p = Ports(original(ScanMode.BeforeBuying, "existing-food"))
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        assertEquals(0, p.retains); assertTrue(p.calls.isEmpty())
    }
    @Test fun duplicateClicksDuringImportAndAfterConfirmationNeverImportOrSaveTwice() = runTest {
        val p = Ports(); val gate = CompletableDeferred<Unit>(); p.importWork = { gate.await() }
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        assertEquals(ScannerSavePhase.Preparing, state(b).phase)
        b.save(p.original, p::reader); gate.complete(Unit); runCurrent()
        b.save(p.original, p::reader); runCurrent()
        assertEquals(1, p.retains); assertEquals(1, p.calls.count { it == "import" })
        assertEquals(1, p.calls.count { it == "save" })
    }
    @Test fun originalRemainsPinnedAcrossOwnerDisposalUntilImportReadersHaveStopped() = runTest {
        val p = Ports(); val gate = CompletableDeferred<Unit>()
        p.importWork = { assertEquals(0, p.releases); gate.await(); assertEquals(0, p.releases) }
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent(); p.readers.discard()
        assertEquals(0, p.releases); gate.complete(Unit); runCurrent()
        assertEquals(1, p.releases); assertEquals(ScannerSavePhase.Confirmed, state(b).phase)
    }
    @Test fun cancellationWaitsForStructuredImportReaderAndNeverAcceptsOrSaves() = runTest {
        val p = Ports(); val gate = CompletableDeferred<Unit>()
        p.importWork = { withContext(NonCancellable) { gate.await(); assertEquals(0, p.releases) } }
        val job = SupervisorJob(); val b = bridge(CoroutineScope(coroutineContext + job), StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent(); p.readers.discard(); job.cancel(); runCurrent()
        assertEquals(0, p.releases); assertNull(p.saved)
        gate.complete(Unit); runCurrent()
        assertEquals(1, p.releases); assertNull(p.accepted)
        assertEquals(ScannerSavePhase.ReconciliationRequired, state(b).phase)
    }
    @Test fun cancelledParentStillClosesPinWithoutImport() = runTest {
        val p = Ports(); val job = SupervisorJob().apply { cancel() }
        val b = bridge(CoroutineScope(coroutineContext + job), StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); p.readers.discard(); runCurrent()
        assertEquals(1, p.releases); assertFalse(p.calls.contains("import"))
    }
    @Test fun explicitDiscardCancelsSameRequestWithoutEarlyUnpinningOrLateAcceptance() = runTest {
        val p = Ports(); val gate = CompletableDeferred<Unit>()
        p.importWork = { withContext(NonCancellable) { gate.await(); assertEquals(0, p.releases) } }
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent(); p.readers.discard()
        b.cancel(p.original.request); runCurrent(); assertEquals(0, p.releases)
        gate.complete(Unit); runCurrent()
        assertEquals(1, p.releases); assertNull(p.accepted); assertNull(p.saved)
        assertEquals(ScannerSavePhase.ReconciliationRequired, state(b).phase)
        b.save(p.original, p::reader); assertEquals(1, p.retains)
    }
    @Test fun cancellationForDifferentRequestCannotStopTheOriginalSave() = runTest {
        val p = Ports(); val gate = CompletableDeferred<Unit>(); p.importWork = { gate.await() }
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        b.cancel(p.original.request.copy(rescanFoodId = "another-food"))
        b.cancel(p.original.request.copy(requestId = "different-request"))
        gate.complete(Unit); runCurrent()
        assertEquals(ScannerSavePhase.Confirmed, state(b).phase)
    }
    @Test fun explicitCancellationDuringRoomWaitRetainsInputAndCannotConfirmOrRetry() = runTest {
        val p = Ports(); val gate = CompletableDeferred<Unit>(); p.saveWork = { gate.await() }
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent(); b.cancel(p.original.request); runCurrent()
        assertEquals(ScannerSavePhase.ReconciliationRequired, state(b).phase)
        assertNotNull(state(b).input); b.save(p.original, p::reader)
        assertEquals(1, p.calls.count { it == "save" })
    }
    @Test fun staleRequestDuringImportCannotBeAcceptedOrSaved() = runTest {
        val p = Ports(); val gate = CompletableDeferred<Unit>(); p.importWork = { gate.await() }
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent(); p.current = false; gate.complete(Unit); runCurrent()
        assertNull(p.saved); assertNull(p.accepted); assertFalse(p.calls.contains("acquire"))
        assertEquals(ScannerSavePhase.Failed, state(b).phase)
    }
    @Test fun staleRequestAfterPublicationRetainsLeaseWithoutAcceptance() = runTest {
        val p = Ports(); p.publishWork = { p.current = false }
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        assertNotNull(state(b).lease); assertNull(p.saved); assertNull(p.accepted)
    }
    @Test fun changedFormatSizeOrHashCannotReachLeaseOrAcceptance() = runTest {
        listOf(Ports().image.copy(format = ScanImageFormat.Png), Ports().image.copy(byteCount = 99),
            Ports().image.copy(sha256 = "b".repeat(64))).forEach { changed ->
            val p = Ports(); p.importResult = ScanImageResult.Success(changed)
            val b = bridge(this, StandardTestDispatcher(testScheduler), p)
            b.save(p.original, p::reader); runCurrent()
            assertFalse(p.calls.contains("acquire")); assertNull(p.accepted)
            assertEquals(ScannerSavePhase.Failed, state(b).phase)
        }
    }
    @Test fun importFailureRetainsTypedErrorWithoutPromisingDiscardedSourceOrAllowingReplay() = runTest {
        val p = Ports()
        p.importResult = ScanImageResult.Failure(ScanImageError.StorageFailure, "Image operation failed.")
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        assertEquals(ScanImageError.StorageFailure, state(b).imageError)
        assertTrue(state(b).message.contains("temporary source may no longer be available"))
        assertFalse(state(b).message.contains("evidence retained"))
        p.readers.discard().join()
        assertEquals(1, p.releases)
        b.save(p.original, p::reader); runCurrent()
        assertEquals(1, p.calls.count { it == "import" })
        assertNull(p.saved)
        assertFalse(p.calls.contains("acquire"))
    }

    @Test fun missingInvalidBytesImportFailureOrWarningNeverReachRoom() = runTest {
        listOf(ScanImageResult.Failure(ScanImageError.UnreadableSource, "Synthetic missing source"),
            ScanImageResult.Success(Ports().image, setOf(ScanImageWarning.TemporaryCleanupPending))).forEach { failure ->
            val p = Ports(); p.importResult = failure
            val b = bridge(this, StandardTestDispatcher(testScheduler), p)
            b.save(p.original, p::reader); runCurrent()
            assertNull(p.accepted); assertNull(p.saved)
            b.save(p.original, p::reader); assertEquals(1, p.retains)
        }
    }
    @Test fun managedVerificationFailureNeverAcquiresLease() = runTest {
        val p = Ports(); p.verifyResult = ScanImageResult.Failure(ScanImageError.IntegrityMismatch, "Synthetic changed bytes")
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        assertFalse(p.calls.contains("acquire")); assertNull(p.saved)
    }
    @Test fun successWithStagingWarningRetainsKnownIdentityAtEveryBoundaryWithoutSaving() = runTest {
        val imported = Ports().also { it.importResult = ScanImageResult.Success(it.image,
            setOf(ScanImageWarning.TemporaryCleanupPending)) }
        val leased = Ports().also { it.leaseResult = ScanImageResult.Success(it.lease,
            setOf(ScanImageWarning.TemporaryCleanupPending)) }
        val published = Ports().also { it.publishResult = ScanImageResult.Success(it.uri,
            setOf(ScanImageWarning.TemporaryCleanupPending)) }
        listOf(imported, leased, published).forEach { p ->
            val b = bridge(this, StandardTestDispatcher(testScheduler), p)
            b.save(p.original, p::reader); runCurrent()
            assertNotNull(state(b).image)
            if (p !== imported) assertNotNull(state(b).lease)
            if (p === published) assertEquals(p.uri, state(b).publishedUri)
            assertEquals(ScannerSavePhase.ReconciliationRequired, state(b).phase)
            assertNull(p.saved); assertNull(p.accepted)
        }
    }
    @Test fun uncertainLeaseAcquisitionNeverPublishesAndNeverRetries() = runTest {
        val p = Ports(); p.leaseResult = ScanImageResult.Failure(ScanImageError.JournalUnavailable, "Synthetic uncertain lease")
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent(); b.save(p.original, p::reader)
        assertFalse(p.calls.contains("publish")); assertEquals(1, p.calls.count { it == "acquire" })
        assertEquals(ScannerSavePhase.ReconciliationRequired, state(b).phase)
    }
    @Test fun publicationFailureOrDifferentAuthoritativeIdentityNeverAccepts() = runTest {
        val p = Ports(); p.publishResult = ScanImageResult.Failure(ScanImageError.IdentityUnavailable, "Synthetic publication failure")
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent(); assertNull(p.accepted)
        val other = Ports(); other.resolution = ScanImageReferenceResolution.Managed(other.image.copy(sha256 = "b".repeat(64)))
        val next = bridge(this, StandardTestDispatcher(testScheduler), other)
        next.save(other.original, other::reader); runCurrent()
        assertNull(other.accepted); assertNotNull(state(next).lease)
        assertEquals(ScannerSavePhase.ReconciliationRequired, state(next).phase)
    }
    @Test fun rejectedAcceptanceKeepsCompleteManagedEvidenceWithoutCallingSave() = runTest {
        val p = Ports(); p.acceptance = AnalysisAcceptance.Rejected("Synthetic stale accepted-owner")
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        assertNull(p.saved); assertNotNull(state(b).input)
        assertEquals(ScannerSavePhase.Failed, state(b).phase)
    }
    @Test fun uncertainCommitNeverBecomesConfirmationOrAutomaticRetry() = runTest {
        val p = Ports(); p.outcome = ManagedScanSaveResult.ReconciliationRequired("Synthetic lost acknowledgement",
            inspection = ScanCommitInspection.ExactMatch(ScanCommitReceipt("real-request", "room-scan", null)))
        val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent(); b.save(p.original, p::reader)
        assertEquals(ScannerSavePhase.ReconciliationRequired, state(b).phase)
        assertEquals(1, p.calls.count { it == "save" }); assertNotNull(state(b).input)
        b.inspect("real-request"); runCurrent()
        assertNotNull(state(b).recovery); assertNotNull(state(b).exactRecovery)
        assertEquals(ScannerSavePhase.ReconciliationRequired, state(b).phase)
        assertEquals(1, p.calls.count { it == "save" })
    }
    @Test fun noConfirmationWhileSaveIsPendingAndCancellationRetainsInput() = runTest {
        val p = Ports(); val gate = CompletableDeferred<Unit>(); p.saveWork = { gate.await() }
        val job = SupervisorJob(); val b = bridge(CoroutineScope(coroutineContext + job), StandardTestDispatcher(testScheduler), p)
        b.save(p.original, p::reader); runCurrent()
        assertEquals(ScannerSavePhase.Saving, state(b).phase); assertNotNull(state(b).input)
        job.cancel(); runCurrent()
        assertEquals(ScannerSavePhase.ReconciliationRequired, state(b).phase)
    }
    @Test fun recreatedBridgeRejectsEveryExistingOrUnavailableDurableEvidenceBeforeImport() = runTest {
        val p = Ports()
        listOf(ScanAttemptEvidence.Ready(p.lease), ScanAttemptEvidence.Incomplete("partial"),
            ScanAttemptEvidence.Corrupt("corrupt"), ScanAttemptEvidence.Unavailable("unavailable"),
            ScanAttemptEvidence.Recorded(ScanAttemptCodec.describe(ManagedScanSave(
                p.original.copy(result = p.original.result.copy(imageUri = p.uri)), p.image, p.lease)))).forEach { evidence ->
            val priorCalls = p.calls.size; p.evidence = evidence
            val b = bridge(this, StandardTestDispatcher(testScheduler), p)
            b.save(p.original, p::reader); runCurrent()
            assertEquals(listOf("attempt-inspect"), p.calls.drop(priorCalls))
            assertEquals(ScannerSavePhase.ReconciliationRequired, state(b).phase)
        }
    }
    @Test fun alteredProvenanceDemoMissingTimeFutureTimeAndAlreadyPublishedInputAreRejected() = runTest {
        listOf(original().copy(scannedAt = null), original().copy(scannedAt = at.plusSeconds(100)),
            original().copy(result = original().result.copy(isDemo = true)),
            original().copy(result = original().result.copy(imageUri = "content://borrowed/photo"))).forEach { invalid ->
            val p = Ports(invalid); val b = bridge(this, StandardTestDispatcher(testScheduler), p)
            b.save(invalid, p::reader); runCurrent(); assertEquals(0, p.retains); assertTrue(p.calls.isEmpty())
        }
        val p = Ports(); val b = bridge(this, StandardTestDispatcher(testScheduler), p)
        val wrong = PreparedImageReaders(object : PreparedScanImage by p.source {
            override val info = p.info.copy(acquisition = p.info.acquisition.copy(acquiredAt = at.minusSeconds(1)))
        })
        b.save(p.original) { wrong.retain() }; runCurrent(); assertTrue(p.calls.isEmpty())
    }
    @Test fun conflictingReceiptAndCoordinatorRejectionNeverProduceSuccess() = runTest {
        listOf(ManagedScanSaveResult.Confirmed(ScanCommitReceipt("different-request", "scan", null)),
            ManagedScanSaveResult.Confirmed(ScanCommitReceipt("real-request", "scan", "different-food")),
            ManagedScanSaveResult.Rejected("Synthetic rejection")).forEach { outcome ->
            val p = Ports(); p.outcome = outcome; val b = bridge(this, StandardTestDispatcher(testScheduler), p)
            b.save(p.original, p::reader); runCurrent()
            assertNotEquals(ScannerSavePhase.Confirmed, state(b).phase)
        }
    }
}
