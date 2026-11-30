package com.freshcheck.app.data.image

import java.time.Instant

sealed interface ScanImageRetentionTarget {
    data class Managed(val image: ManagedScanImage) : ScanImageRetentionTarget
    /** Borrowed/unknown source: never opened, adopted or modified by retention inspection. */
    data class Unmanaged(val reference: String?) : ScanImageRetentionTarget
}

enum class ScanImageRetentionClassification { Retain, Blocked, Missing, Unmanaged, VerifiedCandidateForReview }
enum class ScanImageRetentionReason {
    RoomReference, PendingLease, UnmanagedSource, MissingImage, UnsafePath, OwnershipFailure,
    UnresolvedRoomReferences, DatabaseFailure, LeaseJournalFailure, LeaseIdentityConflict,
    JournalUpdateEvidence, FilesystemEvidenceUnavailable, InterruptedImportEvidence, UnknownFileEvidence,
    NoKnownRoomReference, NoPendingLease, InsufficientRecoveryEvidence, ProductionCoordinationRequired
}

enum class ScanImageRecoveryArtifactKind { ImageEntry, ImportTemporary, JournalTemporary, JournalInitialization, UnexpectedEntry }
/** A direct entry name and observed size, NOT an image identity, path capability or proof of abandonment. */
data class ScanImageRecoveryArtifact(val kind: ScanImageRecoveryArtifactKind, val name: String, val byteCount: Long?)
data class ScanImageRecoveryInventory(
    val imageDirectoryPresent: Boolean,
    val journalDirectoryPresent: Boolean,
    val artifacts: List<ScanImageRecoveryArtifact>
)
fun interface ScanImageRecoverySource {
    /** Read-only, no traversal of external sources and no initialization/repair/cleanup. */
    suspend fun inspect(): ScanImageResult<ScanImageRecoveryInventory>
}

data class ScanImageRetentionDecision(
    val target: ScanImageRetentionTarget,
    val classification: ScanImageRetentionClassification,
    val reasons: Set<ScanImageRetentionReason>,
    /** Null means the check failed, not zero. Counts cover all independent scan history. */
    val matchingRoomReferences: Long?,
    val unresolvedRoomReferences: Long?,
    /** Null means journal ownership was unavailable. Includes conflicting metadata for the same UUID. */
    val protectingLeases: List<PendingScanImageLease>?,
    val ownership: ScanImageResult<Unit>?
)

data class ScanImageRetentionPlan(
    val inspectionId: String,
    val inspectedAt: Instant,
    val revalidationOf: String?,
    val decisions: List<ScanImageRetentionDecision>,
    val room: ScanImageReferenceResult<ScanImageReferenceSnapshot>,
    val leases: ScanImageResult<List<PendingScanImageLease>>,
    val inventory: ScanImageResult<ScanImageRecoveryInventory>
) {
    /** Permanent phase boundary. Even a candidate with every check passing is NOT a deletion permit. */
    val deletionAuthorized: Boolean get() = false
}

enum class ScanImageRecoveryFindingKind {
    PossibleInterruptedImport, UnidentifiedImageEntry, InterruptedJournalUpdate,
    RoomCheckFailed, LeaseCheckFailed, FilesystemCheckFailed, UnresolvedReferences,
    PendingOwnershipRecorded, PendingImageMissing, ReferencedImageMissing, OwnershipUnverified,
    RoomCommitOutcomeUnknown, PossibleCommitBeforeLeaseRelease, PossibleImportToLeaseGap,
    NoRecordedRoomReference, NoPendingOwnership, InsufficientRecoveryEvidence
}
data class ScanImageRecoveryFinding(
    val kind: ScanImageRecoveryFindingKind,
    val image: ManagedScanImage? = null,
    val requestIds: List<String> = emptyList(),
    val artifact: ScanImageRecoveryArtifact? = null,
    val recommendedAction: String
)
data class ScanImageRecoveryReport(val plan: ScanImageRetentionPlan, val findings: List<ScanImageRecoveryFinding>)

interface ScanImageRetention {
    suspend fun plan(targets: List<ScanImageRetentionTarget>): ScanImageRetentionPlan
    /** Rereads every boundary; never upgrades an old plan into an execution capability. */
    suspend fun reinspect(previous: ScanImageRetentionPlan): ScanImageRetentionPlan
    /** Discovers identities only from caller metadata, mapped Room references and pending leases. */
    suspend fun recover(knownImages: List<ManagedScanImage> = emptyList()): ScanImageRecoveryReport
}
