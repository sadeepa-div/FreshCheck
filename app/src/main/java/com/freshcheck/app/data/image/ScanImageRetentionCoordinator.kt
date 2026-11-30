package com.freshcheck.app.data.image

import kotlinx.coroutines.*
import java.time.Clock
import java.util.Collections
import java.util.UUID

/**
 * Non-destructive, point-in-time evidence only. The boundary protects participating inspectors,
 * NOT existing production imports, Room writers or lease operations. No execution API exists.
 */
class ScanImageRetentionCoordinator(
    private val images: ScanImageStore,
    private val references: ScanImageReferences,
    private val leases: PendingScanImageLeases,
    private val recoverySource: ScanImageRecoverySource,
    private val coordination: ScanImageCoordinationBoundary = InProcessScanImageCoordinationBoundary(),
    private val clock: Clock = Clock.systemUTC(),
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ScanImageRetention {
    override suspend fun plan(targets: List<ScanImageRetentionTarget>): ScanImageRetentionPlan {
        val requested = targets.toList()
        return inspect { build(requested, discover = false, previousId = null) }
    }

    override suspend fun reinspect(previous: ScanImageRetentionPlan): ScanImageRetentionPlan {
        val requested = previous.decisions.map { it.target }
        return inspect { build(requested, discover = false, previousId = previous.inspectionId) }
    }

    override suspend fun recover(knownImages: List<ManagedScanImage>): ScanImageRecoveryReport {
        val requested = knownImages.map { ScanImageRetentionTarget.Managed(it) }
        return inspect {
            val plan = build(requested, discover = true, previousId = null)
            ScanImageRecoveryReport(plan, frozen(findings(plan)))
        }
    }

    private suspend fun <T> inspect(block: suspend () -> T): T = withContext(io) {
        coordination.withAccess {
            currentCoroutineContext().ensureActive()
            val result = block()
            currentCoroutineContext().ensureActive()
            result
        }
    }

    private suspend fun build(requested: List<ScanImageRetentionTarget>, discover: Boolean, previousId: String?): ScanImageRetentionPlan {
        val room = readRoom()
        val pending = readLeases()
        val inventory = readInventory()
        val known = requested.filterIsInstance<ScanImageRetentionTarget.Managed>().map { it.image } +
            (room as? ScanImageReferenceResult.Success)?.value?.references.orEmpty().mapNotNull {
                (it.resolution as? ScanImageReferenceResolution.Managed)?.image
            } + (pending as? ScanImageResult.Success)?.value.orEmpty().map { it.image }
        val targets = if (discover) requested +
            known.map { ScanImageRetentionTarget.Managed(it) } +
            (room as? ScanImageReferenceResult.Success)?.value?.references.orEmpty()
                .filter { it.resolution == ScanImageReferenceResolution.External }
                .map { ScanImageRetentionTarget.Unmanaged(it.reference) } else requested
        val artifacts = (inventory as? ScanImageResult.Success)?.value?.artifacts.orEmpty()
        val names = known.filter(ScanImageLeaseCodec::imageValid).map { imageName(it) }.toSet()
        val global = linkedSetOf<ScanImageRetentionReason>()
        if (room is ScanImageReferenceResult.Failure) global += ScanImageRetentionReason.DatabaseFailure
        if (pending is ScanImageResult.Failure) global += ScanImageRetentionReason.LeaseJournalFailure
        if (pending is ScanImageResult.Success && pending.warnings.isNotEmpty())
            global += ScanImageRetentionReason.JournalUpdateEvidence
        if (inventory is ScanImageResult.Success && inventory.warnings.isNotEmpty())
            global += ScanImageRetentionReason.FilesystemEvidenceUnavailable
        if (inventory is ScanImageResult.Failure) {
            global += ScanImageRetentionReason.FilesystemEvidenceUnavailable
            if (inventory.error == ScanImageError.UnsafePath) global += ScanImageRetentionReason.UnsafePath
        }
        artifacts.forEach {
            when (it.kind) {
                ScanImageRecoveryArtifactKind.ImportTemporary -> global += ScanImageRetentionReason.InterruptedImportEvidence
                ScanImageRecoveryArtifactKind.JournalTemporary, ScanImageRecoveryArtifactKind.JournalInitialization ->
                    global += ScanImageRetentionReason.JournalUpdateEvidence
                ScanImageRecoveryArtifactKind.UnexpectedEntry -> global += ScanImageRetentionReason.UnknownFileEvidence
                ScanImageRecoveryArtifactKind.ImageEntry ->
                    if (it.name !in names) global += ScanImageRetentionReason.UnknownFileEvidence
            }
        }
        val decisions = targets.distinct().map { target ->
            currentCoroutineContext().ensureActive()
            decision(target, room, pending, global)
        }
        return ScanImageRetentionPlan(UUID.randomUUID().toString(), clock.instant(), previousId,
            frozen(decisions), room, pending, inventory)
    }

    private suspend fun decision(
        target: ScanImageRetentionTarget,
        room: ScanImageReferenceResult<ScanImageReferenceSnapshot>,
        pending: ScanImageResult<List<PendingScanImageLease>>,
        global: Set<ScanImageRetentionReason>
    ): ScanImageRetentionDecision {
        if (target is ScanImageRetentionTarget.Unmanaged) return ScanImageRetentionDecision(target,
            ScanImageRetentionClassification.Unmanaged, setOf(ScanImageRetentionReason.UnmanagedSource),
            null, null, null, null)
        val image = (target as ScanImageRetentionTarget.Managed).image
        val reasons = global.toMutableSet()
        val ownership = if (!ScanImageLeaseCodec.imageValid(image))
            ScanImageResult.Failure(ScanImageError.InvalidReference, "Invalid managed identity; no path was accessed.")
            else try { images.verify(image) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { ScanImageResult.Failure(ScanImageError.ReadFailure, "Ownership was not verified.") }
        if (ownership is ScanImageResult.Failure) reasons += when (ownership.error) {
            ScanImageError.MissingImage -> ScanImageRetentionReason.MissingImage
            ScanImageError.UnsafePath -> ScanImageRetentionReason.UnsafePath
            else -> ScanImageRetentionReason.OwnershipFailure
        }
        if (ownership is ScanImageResult.Success && ownership.warnings.isNotEmpty())
            reasons += ScanImageRetentionReason.OwnershipFailure
        var matches: Long? = null
        var unknown: Long? = null
        if (room is ScanImageReferenceResult.Success) {
            var matched = 0L
            var unresolved = 0L
            room.value.references.forEach { row ->
                currentCoroutineContext().ensureActive()
                when (val mapping = row.resolution) {
                    null, ScanImageReferenceResolution.External -> Unit
                    ScanImageReferenceResolution.Unresolved -> unresolved += row.referenceCount
                    is ScanImageReferenceResolution.Managed -> when {
                        mapping.image == image -> matched += row.referenceCount
                        mapping.image.id == image.id -> unresolved += row.referenceCount
                        else -> Unit
                    }
                }
            }
            matches = matched
            unknown = unresolved
            reasons += if (matched > 0) ScanImageRetentionReason.RoomReference else ScanImageRetentionReason.NoKnownRoomReference
            if (unresolved > 0) reasons += ScanImageRetentionReason.UnresolvedRoomReferences
        }
        val protected = (pending as? ScanImageResult.Success)?.value?.filter { it.image.id == image.id }
        if (protected != null) {
            reasons += if (protected.isNotEmpty()) ScanImageRetentionReason.PendingLease else ScanImageRetentionReason.NoPendingLease
            if (protected.any { it.image != image }) reasons += ScanImageRetentionReason.LeaseIdentityConflict
        }
        // Even fully checked candidates lack a durable abandonment/commit proof and writer coordination.
        val blockers = reasons.any { it !in setOf(ScanImageRetentionReason.RoomReference,
            ScanImageRetentionReason.NoKnownRoomReference, ScanImageRetentionReason.PendingLease, ScanImageRetentionReason.NoPendingLease) }
        val classification = when {
            ownership is ScanImageResult.Failure && ownership.error == ScanImageError.MissingImage ->
                ScanImageRetentionClassification.Missing
            blockers -> ScanImageRetentionClassification.Blocked
            matches != null && matches > 0 || !protected.isNullOrEmpty() -> ScanImageRetentionClassification.Retain
            else -> ScanImageRetentionClassification.VerifiedCandidateForReview
        }
        reasons += ScanImageRetentionReason.ProductionCoordinationRequired
        if (classification == ScanImageRetentionClassification.VerifiedCandidateForReview)
            reasons += ScanImageRetentionReason.InsufficientRecoveryEvidence
        return ScanImageRetentionDecision(target, classification, Collections.unmodifiableSet(reasons),
            matches, unknown, protected?.let(::frozen), ownership)
    }

    private suspend fun readRoom(): ScanImageReferenceResult<ScanImageReferenceSnapshot> = try {
        currentCoroutineContext().ensureActive()
        when (val result = references.snapshot()) {
            is ScanImageReferenceResult.Failure -> result
            is ScanImageReferenceResult.Success -> {
                var total = 0L
                val seen = HashSet<String?>()
                val valid = result.value.references.all { row ->
                    currentCoroutineContext().ensureActive()
                    total = Math.addExact(total, row.referenceCount)
                    row.referenceCount > 0 && seen.add(row.reference) &&
                        if (row.reference == null) row.resolution == null else when (val mapping = row.resolution) {
                            null -> false
                            ScanImageReferenceResolution.Unresolved -> true
                            ScanImageReferenceResolution.External -> row.reference.isNotBlank()
                            is ScanImageReferenceResolution.Managed -> row.reference.isNotBlank() &&
                                ScanImageLeaseCodec.imageValid(mapping.image)
                        }
                }
                if (!valid || total != result.value.totalScanCount) ScanImageReferenceResult.Failure(
                    ScanImageReferenceError.InvalidSnapshot, "Invalid reference evidence; preserve images.")
                else ScanImageReferenceResult.Success(result.value.copy(references = frozen(result.value.references)))
            }
        }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { ScanImageReferenceResult.Failure(ScanImageReferenceError.Database, "Room reference evidence is unavailable.") }

    private suspend fun readLeases(): ScanImageResult<List<PendingScanImageLease>> = try {
        currentCoroutineContext().ensureActive()
        when (val result = leases.pending()) {
            is ScanImageResult.Failure -> result
            is ScanImageResult.Success -> {
                val valid = result.value.all { ScanImageLeaseCodec.identityValid(it) } &&
                    result.value.map { it.token }.distinct().size == result.value.size &&
                    result.value.map { it.requestId to it.image }.distinct().size == result.value.size
                if (!valid) ScanImageResult.Failure(ScanImageError.CorruptJournal, "Invalid pending ownership evidence.")
                else result.copy(value = frozen(result.value), warnings = Collections.unmodifiableSet(result.warnings.toSet()))
            }
        }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { ScanImageResult.Failure(ScanImageError.JournalUnavailable, "Pending ownership is unavailable.") }

    private suspend fun readInventory(): ScanImageResult<ScanImageRecoveryInventory> = try {
        currentCoroutineContext().ensureActive()
        when (val result = recoverySource.inspect()) {
            is ScanImageResult.Failure -> result
            is ScanImageResult.Success -> {
                val entries = result.value.artifacts
                if (entries.any { it.name.isBlank() || it.name == "." || it.name == ".." ||
                        it.name.any { c -> c == '/' || c == '\\' || c == '\u0000' } || (it.byteCount ?: 0) < 0 } ||
                    entries.map { it.kind to it.name }.distinct().size != entries.size)
                    ScanImageResult.Failure(ScanImageError.UnsafePath, "Invalid recovery entry evidence.")
                else result.copy(value = result.value.copy(artifacts = frozen(entries)),
                    warnings = Collections.unmodifiableSet(result.warnings.toSet()))
            }
        }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { ScanImageResult.Failure(ScanImageError.ReadFailure, "Filesystem evidence is unavailable.") }

    private fun findings(plan: ScanImageRetentionPlan): List<ScanImageRecoveryFinding> {
        val found = ArrayList<ScanImageRecoveryFinding>()
        fun finding(kind: ScanImageRecoveryFindingKind, action: String, image: ManagedScanImage? = null,
            requests: List<String> = emptyList(), artifact: ScanImageRecoveryArtifact? = null) {
            found += ScanImageRecoveryFinding(kind, image, frozen(requests), artifact, action)
        }
        if (plan.room is ScanImageReferenceResult.Failure)
            finding(ScanImageRecoveryFindingKind.RoomCheckFailed, "Preserve images; restore read-only Room access before judging references.")
        if (plan.leases is ScanImageResult.Failure)
            finding(ScanImageRecoveryFindingKind.LeaseCheckFailed, "Preserve the journal and images; do not initialize, repair or assume empty ownership.")
        if (plan.inventory is ScanImageResult.Failure)
            finding(ScanImageRecoveryFindingKind.FilesystemCheckFailed, "Preserve filesystem evidence; retry inspection without following unsafe paths.")
        if ((plan.room as? ScanImageReferenceResult.Success)?.value?.references.orEmpty()
                .any { it.resolution == ScanImageReferenceResolution.Unresolved })
            finding(ScanImageRecoveryFindingKind.UnresolvedReferences,
                "Resolve URI mappings before identifying referenced files; an unknown reference is not evidence of absence.")
        val names = plan.decisions.mapNotNull { (it.target as? ScanImageRetentionTarget.Managed)?.image }
            .filter(ScanImageLeaseCodec::imageValid).map(::imageName).toSet()
        (plan.inventory as? ScanImageResult.Success)?.value?.artifacts.orEmpty().forEach { artifact ->
            when (artifact.kind) {
                ScanImageRecoveryArtifactKind.ImportTemporary -> finding(ScanImageRecoveryFindingKind.PossibleInterruptedImport,
                    "Preserve this entry; it may be an active import or a leftover hard link. Establish quiescence before future recovery.", artifact = artifact)
                ScanImageRecoveryArtifactKind.JournalTemporary, ScanImageRecoveryArtifactKind.JournalInitialization ->
                    finding(ScanImageRecoveryFindingKind.InterruptedJournalUpdate,
                        "Preserve staging evidence; do not replay or remove it. Inspect the published journal under future shared coordination.", artifact = artifact)
                ScanImageRecoveryArtifactKind.UnexpectedEntry -> finding(ScanImageRecoveryFindingKind.InsufficientRecoveryEvidence,
                    "Preserve the unexpected entry; a name alone cannot establish ownership.", artifact = artifact)
                ScanImageRecoveryArtifactKind.ImageEntry -> if (artifact.name !in names)
                    finding(ScanImageRecoveryFindingKind.UnidentifiedImageEntry,
                        "Preserve this entry; obtain trusted managed metadata, then verify through ScanImageStore. Do not infer identity from its name.", artifact = artifact)
            }
        }
        plan.decisions.forEach { entry ->
            val image = (entry.target as? ScanImageRetentionTarget.Managed)?.image ?: return@forEach
            val pending = entry.protectingLeases.orEmpty().map { it.requestId }
            if ((entry.unresolvedRoomReferences ?: 0) > 0)
                finding(ScanImageRecoveryFindingKind.UnresolvedReferences, "Resolve persisted URI mappings; unknown references block cleanup.", image)
            if (entry.matchingRoomReferences == 0L && entry.unresolvedRoomReferences == 0L)
                finding(ScanImageRecoveryFindingKind.NoRecordedRoomReference, "Absence describes this read only; do not infer abandonment or a failed commit.", image)
            if (entry.protectingLeases != null && pending.isEmpty())
                finding(ScanImageRecoveryFindingKind.NoPendingOwnership, "No pending lease is recorded in this read; do not infer that import or save work never existed.", image)
            if (pending.isNotEmpty()) {
                finding(ScanImageRecoveryFindingKind.PendingOwnershipRecorded, "Keep all pending ownership; age is not expiry evidence.", image, pending)
                finding(ScanImageRecoveryFindingKind.RoomCommitOutcomeUnknown,
                    "Verify each exact request and image association in Room before any future explicit lease release.", image, pending)
                if ((entry.matchingRoomReferences ?: 0) > 0)
                    finding(ScanImageRecoveryFindingKind.PossibleCommitBeforeLeaseRelease,
                        "The image is referenced, but that does not prove these requests committed. Preserve their leases and verify exact associations.", image, pending)
            }
            if (entry.classification == ScanImageRetentionClassification.Missing) {
                if (pending.isNotEmpty()) finding(ScanImageRecoveryFindingKind.PendingImageMissing,
                    "Preserve lease metadata; report the missing image and investigate the original request without deleting evidence.", image, pending)
                if ((entry.matchingRoomReferences ?: 0) > 0) finding(ScanImageRecoveryFindingKind.ReferencedImageMissing,
                    "Keep scan history; report unavailable image bytes rather than rewriting records or releasing ownership.", image)
            } else if (entry.ownership is ScanImageResult.Failure) finding(ScanImageRecoveryFindingKind.OwnershipUnverified,
                "Preserve evidence; ownership or byte integrity was not established.", image)
            if (entry.ownership is ScanImageResult.Success && entry.matchingRoomReferences == 0L &&
                entry.unresolvedRoomReferences == 0L && pending.isEmpty()) {
                finding(ScanImageRecoveryFindingKind.PossibleImportToLeaseGap,
                    "A finalized image can predate a lease or uncertain save. Preserve it until durable recovery evidence and shared writer coordination exist.", image)
                finding(ScanImageRecoveryFindingKind.InsufficientRecoveryEvidence,
                    "Recovery evidence is insufficient; preserve bytes and metadata. This is never a deletion authorization.", image)
            }
        }
        if ((plan.leases as? ScanImageResult.Success)?.warnings?.isNotEmpty() == true)
            finding(ScanImageRecoveryFindingKind.InterruptedJournalUpdate, "Published ownership has a staging warning; preserve all evidence for future coordinated recovery.")
        return found
    }

    private fun imageName(image: ManagedScanImage) = "${image.id}.${image.format.extension}"
    private fun <T> frozen(values: List<T>): List<T> = Collections.unmodifiableList(values.toList())
}
