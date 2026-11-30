package com.freshcheck.app.data.image

import kotlinx.coroutines.*
import org.junit.Test
import org.junit.Assert.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Read-only ports fail on any attempted write, lease release, image read or import. */
class ScanImageRetentionCoordinatorTest {
    private val image = ManagedScanImage("12345678-1234-1234-1234-123456789abc", ScanImageFormat.Jpeg, 8, "a".repeat(64))
    private val other = image.copy(id = "22345678-1234-1234-1234-123456789abc")
    private fun lease(request: String = "request", managed: ManagedScanImage = image) =
        PendingScanImageLease(UUID.randomUUID().toString(), request, managed)
    private fun room(vararg rows: PersistedScanImageReference) =
        ScanImageReferenceResult.Success(ScanImageReferenceSnapshot(rows.toList(), rows.sumOf { it.referenceCount }))
    private fun mapped(count: Long = 1, managed: ManagedScanImage = image, uri: String = "content://test/image") =
        PersistedScanImageReference(uri, count, ScanImageReferenceResolution.Managed(managed))
    private class Ports : ScanImageStore, ScanImageReferences, ScanImageRecoverySource {
        var room: ScanImageReferenceResult<ScanImageReferenceSnapshot> =
            ScanImageReferenceResult.Success(ScanImageReferenceSnapshot(emptyList(), 0))
        var pending: ScanImageResult<List<PendingScanImageLease>> = ScanImageResult.Success(emptyList())
        var inventory: ScanImageResult<ScanImageRecoveryInventory> =
            ScanImageResult.Success(ScanImageRecoveryInventory(true, true, emptyList()))
        var ownership: ScanImageResult<Unit> = ScanImageResult.Success(Unit)
        var verifies = 0
        var roomCalls = 0
        var onRoom: suspend () -> Unit = {}
        var onPending: suspend () -> Unit = {}
        var onInventory: suspend () -> Unit = {}
        var onVerify: suspend () -> Unit = {}
        override suspend fun snapshot(): ScanImageReferenceResult<ScanImageReferenceSnapshot> {
            roomCalls++; onRoom(); return room
        }
        val leasePort = object : PendingScanImageLeases {
            override suspend fun pending(): ScanImageResult<List<PendingScanImageLease>> { onPending(); return pending }
            override suspend fun acquire(requestId: String, image: ManagedScanImage): ScanImageResult<PendingScanImageLease> = error("No acquire")
            override suspend fun release(lease: PendingScanImageLease): ScanImageResult<Unit> = error("No release")
            override suspend fun inspect(token: String): ScanImageResult<ScanImageLeaseRecord> = error("No per-token read")
        }
        override suspend fun inspect(): ScanImageResult<ScanImageRecoveryInventory> { onInventory(); return inventory }
        override suspend fun verify(image: ManagedScanImage): ScanImageResult<Unit> { verifies++; onVerify(); return ownership }
        override suspend fun count(reference: String?): ScanImageReferenceResult<Long> = error("Only one Room snapshot")
        override suspend fun inspect(reference: String?): ScanImageReferenceResult<PersistedScanImageReference> = error("Only one Room snapshot")
        override suspend fun inspectManaged(image: ManagedScanImage): ScanImageReferenceResult<ManagedImageReferenceInspection> = error("Only one Room snapshot")
        override suspend fun importImage(request: ImageImportRequest): ScanImageResult<ManagedScanImage> = error("No import")
        override suspend fun <T> read(image: ManagedScanImage, block: (java.io.InputStream) -> T): ScanImageResult<T> = error("Only ownership verify")
    }
    private fun coordinator(p: Ports, boundary: ScanImageCoordinationBoundary = InProcessScanImageCoordinationBoundary()) =
        ScanImageRetentionCoordinator(p, p, p.leasePort, p, boundary)
    private suspend fun plan(p: Ports) = coordinator(p).plan(listOf(ScanImageRetentionTarget.Managed(image)))
    private fun decision(plan: ScanImageRetentionPlan) = plan.decisions.single()
    private fun reasons(plan: ScanImageRetentionPlan, vararg expected: ScanImageRetentionReason) {
        assertFalse(plan.deletionAuthorized)
        assertTrue(decision(plan).reasons.toString(), decision(plan).reasons.containsAll(expected.toSet()))
    }

    @Test fun allRoomReferencesProtectAnImageAndMultipleAliasesAreCounted() = runBlocking {
        val p = Ports().apply { room = room(mapped(2), mapped(3, uri = "file:///synthetic/alias")) }
        val result = plan(p)
        assertEquals(ScanImageRetentionClassification.Retain, decision(result).classification)
        assertEquals(5L, decision(result).matchingRoomReferences)
        reasons(result, ScanImageRetentionReason.RoomReference)
        assertEquals(1, p.roomCalls)
    }

    @Test fun multiplePendingRequestsProtectTheSameImageWithoutReleasingAnything() = runBlocking {
        val pending = listOf(lease("one"), lease("two"))
        val p = Ports().apply { this.pending = ScanImageResult.Success(pending) }
        val result = plan(p)
        assertEquals(ScanImageRetentionClassification.Retain, decision(result).classification)
        assertEquals(pending, decision(result).protectingLeases)
        reasons(result, ScanImageRetentionReason.PendingLease)
    }

    @Test fun candidateRequiresOwnershipRoomLeaseAndFilesystemChecksAndStillCannotBeDeleted() = runBlocking {
        val result = plan(Ports())
        assertEquals(ScanImageRetentionClassification.VerifiedCandidateForReview, decision(result).classification)
        reasons(result, ScanImageRetentionReason.NoKnownRoomReference, ScanImageRetentionReason.NoPendingLease,
            ScanImageRetentionReason.InsufficientRecoveryEvidence, ScanImageRetentionReason.ProductionCoordinationRequired)
    }

    @Test fun unmanagedSourcesAreNeverPassedToTheImageStoreEvenForTraversalLikeUris() = runBlocking {
        val p = Ports()
        val result = coordinator(p).plan(listOf(ScanImageRetentionTarget.Unmanaged("file:///../original.jpg")))
        assertEquals(ScanImageRetentionClassification.Unmanaged, decision(result).classification)
        reasons(result, ScanImageRetentionReason.UnmanagedSource)
        assertEquals(0, p.verifies)
    }

    @Test fun unresolvedLegacyMappingsBlockCleanupRatherThanBecomingZeroProof() = runBlocking {
        val p = Ports().apply { room = room(PersistedScanImageReference("%unknown", 4, ScanImageReferenceResolution.Unresolved)) }
        val result = plan(p)
        assertEquals(ScanImageRetentionClassification.Blocked, decision(result).classification)
        assertEquals(4L, decision(result).unresolvedRoomReferences)
        reasons(result, ScanImageRetentionReason.UnresolvedRoomReferences)
    }

    @Test fun unknownReferencesNeverProduceAnAbsenceOrAbandonmentFindingForAKnownImage() = runBlocking {
        val p = Ports().apply { room = room(PersistedScanImageReference("legacy", 1, ScanImageReferenceResolution.Unresolved)) }
        val report = coordinator(p).recover(listOf(image))
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.UnresolvedReferences })
        assertFalse(report.findings.any { it.kind == ScanImageRecoveryFindingKind.NoRecordedRoomReference })
        assertFalse(report.findings.any { it.kind == ScanImageRecoveryFindingKind.PossibleImportToLeaseGap })
        assertEquals(ScanImageRetentionClassification.Blocked, decision(report.plan).classification)
    }

    @Test fun conflictingRoomIdentityForTheSameUuidBlocksCleanup() = runBlocking {
        val p = Ports().apply { room = room(mapped(1, image.copy(sha256 = "b".repeat(64)))) }
        reasons(plan(p), ScanImageRetentionReason.UnresolvedRoomReferences)
    }

    @Test fun conflictingLeaseIdentityStillProtectsTheImageUuid() = runBlocking {
        val p = Ports().apply { pending = ScanImageResult.Success(listOf(lease(managed = image.copy(byteCount = 9)))) }
        val result = plan(p)
        assertEquals(ScanImageRetentionClassification.Blocked, decision(result).classification)
        reasons(result, ScanImageRetentionReason.PendingLease, ScanImageRetentionReason.LeaseIdentityConflict)
    }

    @Test fun otherKnownImagesAndExplicitExternalMappingsDoNotInventMatches() = runBlocking {
        val p = Ports().apply {
            room = room(mapped(1, other), PersistedScanImageReference("external", 2, ScanImageReferenceResolution.External))
            pending = ScanImageResult.Success(listOf(lease(managed = other)))
        }
        assertEquals(ScanImageRetentionClassification.VerifiedCandidateForReview, decision(plan(p)).classification)
    }

    @Test fun databaseFailureIsExplicitAndCountsRemainUnknown() = runBlocking {
        val p = Ports().apply { room = ScanImageReferenceResult.Failure(ScanImageReferenceError.Database, "failed") }
        val result = plan(p)
        assertNull(decision(result).matchingRoomReferences)
        assertNull(decision(result).unresolvedRoomReferences)
        assertEquals(ScanImageRetentionClassification.Blocked, decision(result).classification)
        reasons(result, ScanImageRetentionReason.DatabaseFailure)
    }

    @Test fun thrownDatabaseErrorIsConservativelyCaptured() = runBlocking {
        val p = Ports().apply { onRoom = { throw IOException("query interrupted") } }
        reasons(plan(p), ScanImageRetentionReason.DatabaseFailure)
    }

    @Test fun corruptOrUnavailableLeaseJournalNeverLooksLikeNoPendingOwnership() = runBlocking {
        for (code in listOf(ScanImageError.CorruptJournal, ScanImageError.JournalUnavailable)) {
            val p = Ports().apply { pending = ScanImageResult.Failure(code, "unavailable") }
            val result = plan(p)
            assertNull(decision(result).protectingLeases)
            reasons(result, ScanImageRetentionReason.LeaseJournalFailure)
            assertFalse(ScanImageRetentionReason.NoPendingLease in decision(result).reasons)
        }
    }

    @Test fun publishedJournalWithUncommittedStagingWarningBlocksCandidates() = runBlocking {
        val p = Ports().apply {
            pending = ScanImageResult.Success(emptyList(), setOf(ScanImageWarning.TemporaryCleanupPending))
        }
        assertEquals(ScanImageRetentionClassification.Blocked, decision(plan(p)).classification)
        reasons(plan(p), ScanImageRetentionReason.JournalUpdateEvidence)
    }

    @Test fun filesystemFailureAndWarningBlockCandidateClassification() = runBlocking {
        for (inventory in listOf(
            ScanImageResult.Failure(ScanImageError.ReadFailure, "unreadable"),
            ScanImageResult.Success(ScanImageRecoveryInventory(true, true, emptyList()),
                setOf(ScanImageWarning.TemporaryCleanupPending)))) {
            val p = Ports().apply { this.inventory = inventory }
            reasons(plan(p), ScanImageRetentionReason.FilesystemEvidenceUnavailable)
        }
    }

    @Test fun ownershipAndIntegrityFailuresNeverProduceCandidates() = runBlocking {
        for (code in listOf(ScanImageError.IntegrityMismatch, ScanImageError.PermissionDenied, ScanImageError.ReadFailure)) {
            val p = Ports().apply { ownership = ScanImageResult.Failure(code, "not verified") }
            val result = plan(p)
            assertEquals(ScanImageRetentionClassification.Blocked, decision(result).classification)
            reasons(result, ScanImageRetentionReason.OwnershipFailure)
        }
    }

    @Test fun unsafePathsBlockCleanupEvenWhenReferencesAreZero() = runBlocking {
        val p = Ports().apply { ownership = ScanImageResult.Failure(ScanImageError.UnsafePath, "redirected path") }
        reasons(plan(p), ScanImageRetentionReason.UnsafePath)
        val invalid = coordinator(p).plan(listOf(ScanImageRetentionTarget.Managed(image.copy(id = "../escape"))))
        assertEquals(ScanImageRetentionClassification.Blocked, decision(invalid).classification)
        assertEquals(1, p.verifies) // Invalid identity never reaches the storage boundary.
    }

    @Test fun missingReferencedAndPendingImagesProduceBothRecoveryFindings() = runBlocking {
        val p = Ports().apply {
            room = room(mapped())
            pending = ScanImageResult.Success(listOf(lease()))
            ownership = ScanImageResult.Failure(ScanImageError.MissingImage, "missing")
        }
        val report = coordinator(p).recover()
        assertEquals(ScanImageRetentionClassification.Missing, decision(report.plan).classification)
        val kinds = report.findings.map { it.kind }
        assertTrue(ScanImageRecoveryFindingKind.PendingImageMissing in kinds)
        assertTrue(ScanImageRecoveryFindingKind.ReferencedImageMissing in kinds)
        assertEquals(1, decision(report.plan).protectingLeases!!.size)
    }

    @Test fun malformedRoomSnapshotsAndLeaseIdentitiesAreNotTrusted() = runBlocking {
        val badRoom = listOf(
            ScanImageReferenceSnapshot(listOf(mapped()), 0),
            ScanImageReferenceSnapshot(listOf(mapped(0)), 0),
            ScanImageReferenceSnapshot(listOf(mapped(), mapped()), 2),
            ScanImageReferenceSnapshot(listOf(PersistedScanImageReference("bad", 1, null)), 1))
        badRoom.forEach { state ->
            reasons(plan(Ports().apply { room = ScanImageReferenceResult.Success(state) }), ScanImageRetentionReason.DatabaseFailure)
        }
        val bad = lease().copy(requestId = "demo-request")
        reasons(plan(Ports().apply { pending = ScanImageResult.Success(listOf(bad)) }), ScanImageRetentionReason.LeaseJournalFailure)
    }

    @Test fun forgedRecoveryEntryPathsFailWithoutPassingANameToAFileOperation() = runBlocking {
        val p = Ports().apply { inventory = ScanImageResult.Success(ScanImageRecoveryInventory(true, true,
            listOf(ScanImageRecoveryArtifact(ScanImageRecoveryArtifactKind.ImageEntry, "../escape", 5)))) }
        reasons(plan(p), ScanImageRetentionReason.UnsafePath, ScanImageRetentionReason.FilesystemEvidenceUnavailable)
    }

    @Test fun importTemporaryEvidenceIsPreservedAndReportedAsPossiblyActive() = runBlocking {
        val artifact = ScanImageRecoveryArtifact(ScanImageRecoveryArtifactKind.ImportTemporary, ".import-test.part", 0)
        val p = Ports().apply { inventory = ScanImageResult.Success(ScanImageRecoveryInventory(true, true, listOf(artifact))) }
        val report = coordinator(p).recover(listOf(image))
        reasons(report.plan, ScanImageRetentionReason.InterruptedImportEvidence)
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.PossibleInterruptedImport && it.artifact == artifact })
    }

    @Test fun journalTemporaryAndInitializationEvidenceIsNotReplayed() = runBlocking {
        val p = Ports().apply { inventory = ScanImageResult.Success(ScanImageRecoveryInventory(true, true, listOf(
            ScanImageRecoveryArtifact(ScanImageRecoveryArtifactKind.JournalTemporary, ".write-test.part", 10),
            ScanImageRecoveryArtifact(ScanImageRecoveryArtifactKind.JournalInitialization, ".scan-image-leases-init-test", null)))) }
        val report = coordinator(p).recover(listOf(image))
        reasons(report.plan, ScanImageRetentionReason.JournalUpdateEvidence)
        assertEquals(2, report.findings.count { it.kind == ScanImageRecoveryFindingKind.InterruptedJournalUpdate })
    }

    @Test fun filenamesNeverBecomeManagedIdentitiesDuringRecovery() = runBlocking {
        val p = Ports().apply { inventory = ScanImageResult.Success(ScanImageRecoveryInventory(true, true, listOf(
            ScanImageRecoveryArtifact(ScanImageRecoveryArtifactKind.ImageEntry, "${image.id}.jpg", 8)))) }
        val report = coordinator(p).recover()
        assertTrue(report.plan.decisions.isEmpty())
        assertEquals(0, p.verifies)
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.UnidentifiedImageEntry })
    }

    @Test fun finalizedImageWithoutReferencesOrLeasesHasAnUnresolvedCrashWindow() = runBlocking {
        val report = coordinator(Ports()).recover(listOf(image))
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.PossibleImportToLeaseGap })
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.InsufficientRecoveryEvidence })
        assertFalse(report.plan.deletionAuthorized)
    }

    @Test fun roomReferencePlusPendingRequestDoesNotProveThatExactRequestCommitted() = runBlocking {
        val pending = lease("uncertain-request")
        val p = Ports().apply { room = room(mapped()); this.pending = ScanImageResult.Success(listOf(pending)) }
        val report = coordinator(p).recover()
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.PossibleCommitBeforeLeaseRelease })
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.RoomCommitOutcomeUnknown &&
            it.requestIds == listOf("uncertain-request") })
        reasons(report.plan, ScanImageRetentionReason.RoomReference, ScanImageRetentionReason.PendingLease)
    }

    @Test fun recoveryWithOnlyUnknownRoomUrisStillReportsUnresolvedEvidence() = runBlocking {
        val p = Ports().apply { room = room(PersistedScanImageReference("unknown", 1, ScanImageReferenceResolution.Unresolved)) }
        val report = coordinator(p).recover()
        assertTrue(report.plan.decisions.isEmpty())
        assertTrue(report.findings.any { it.kind == ScanImageRecoveryFindingKind.UnresolvedReferences })
    }

    @Test fun staleRoomPlanMustBeReinspectedAndNeverAuthorizesDeletion() = runBlocking {
        val p = Ports()
        val service = coordinator(p)
        val old = service.plan(listOf(ScanImageRetentionTarget.Managed(image)))
        p.room = room(mapped())
        val fresh = service.reinspect(old)
        assertNotEquals(old.inspectionId, fresh.inspectionId)
        assertEquals(old.inspectionId, fresh.revalidationOf)
        assertEquals(ScanImageRetentionClassification.Retain, decision(fresh).classification)
        assertEquals(ScanImageRetentionClassification.VerifiedCandidateForReview, decision(old).classification)
        assertFalse(old.deletionAuthorized)
        assertFalse(fresh.deletionAuthorized)
    }

    @Test fun newLeaseAfterAnOldPlanIsDetectedByReinspection() = runBlocking {
        val p = Ports()
        val service = coordinator(p)
        val old = service.plan(listOf(ScanImageRetentionTarget.Managed(image)))
        p.pending = ScanImageResult.Success(listOf(lease()))
        reasons(service.reinspect(old), ScanImageRetentionReason.PendingLease)
    }

    @Test fun aNonparticipatingWriterCanChangeBetweenReadsSoAPlanIsNeverAPermit() = runBlocking {
        val p = Ports()
        p.onPending = { p.room = room(mapped()) } // After the Room read, before the lease read.
        val service = coordinator(p)
        val first = service.plan(listOf(ScanImageRetentionTarget.Managed(image)))
        assertEquals(0L, decision(first).matchingRoomReferences)
        assertFalse(first.deletionAuthorized)
        reasons(service.reinspect(first), ScanImageRetentionReason.RoomReference)
    }

    @Test fun oneSharedBoundarySerializesOnlyItsParticipatingInspectors() = runBlocking {
        val p = Ports()
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        p.onRoom = {
            val n = active.incrementAndGet()
            maximum.updateAndGet { maxOf(it, n) }
            delay(20)
            active.decrementAndGet()
        }
        val boundary = InProcessScanImageCoordinationBoundary()
        List(6) { async { coordinator(p, boundary).plan(listOf(ScanImageRetentionTarget.Managed(image))) } }.awaitAll()
        assertEquals(1, maximum.get())
    }

    @Test fun cancellationAtEveryReadBoundaryPropagatesWithoutAnAcknowledgedPlan() = runBlocking {
        for (stage in 0..3) {
            val entered = CompletableDeferred<Unit>()
            val wait: suspend () -> Unit = { entered.complete(Unit); awaitCancellation() }
            val p = Ports().apply {
                when (stage) { 0 -> onRoom = wait; 1 -> onPending = wait; 2 -> onInventory = wait; else -> onVerify = wait }
            }
            var returned = false
            val task = async { plan(p); returned = true }
            entered.await()
            task.cancelAndJoin()
            assertFalse(returned)
        }
    }

    @Test fun cancellationWhileWaitingForCoordinationDoesNotReadAnyBoundary() = runBlocking {
        val boundary = InProcessScanImageCoordinationBoundary()
        val locked = CompletableDeferred<Unit>()
        val holder = launch { boundary.withAccess { locked.complete(Unit); awaitCancellation() } }
        locked.await()
        val p = Ports()
        val waiting = launch { coordinator(p, boundary).recover(listOf(image)) }
        yield()
        waiting.cancelAndJoin()
        holder.cancelAndJoin()
        assertEquals(0, p.roomCalls)
    }

    @Test fun returnedPlansAndFindingsCannotBeMutatedIntoDeletionAuthority() = runBlocking {
        val report = coordinator(Ports()).recover(listOf(image))
        try {
            (report.plan.decisions as MutableList).clear()
            fail("Immutable decisions expected")
        } catch (_: UnsupportedOperationException) { }
        try {
            (decision(report.plan).reasons as MutableSet).clear()
            fail("Immutable reasons expected")
        } catch (_: UnsupportedOperationException) { }
        try {
            (report.findings as MutableList).clear()
            fail("Immutable findings expected")
        } catch (_: UnsupportedOperationException) { }
        assertFalse(report.plan.copy(inspectionId = "forged").deletionAuthorized)
    }
}
