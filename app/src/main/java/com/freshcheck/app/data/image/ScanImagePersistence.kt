package com.freshcheck.app.data.image

import com.freshcheck.app.data.mapper.toEntity
import com.freshcheck.app.data.mapper.validateFoodCreation
import com.freshcheck.app.data.repository.FoodCreationDetails
import com.freshcheck.app.ui.scan.ScanMode
import com.freshcheck.app.ui.scan.ScanSubmission
import kotlinx.coroutines.CancellationException
import java.time.Clock

/** Already imported, leased and published input. Never rewrites the accepted submission's URI. */
data class ManagedScanSave(
    val submission: ScanSubmission,
    val image: ManagedScanImage,
    val lease: PendingScanImageLease,
    val newFood: FoodCreationDetails? = null
)

data class ScanCommitReceipt(val requestId: String, val scanId: String, val foodId: String?)

sealed interface ScanCommitInspection {
    /** No current row is not proof that a prior attempt never committed. */
    data object NotFound : ScanCommitInspection
    data class ExactMatch(val receipt: ScanCommitReceipt) : ScanCommitInspection
    data class Conflict(val message: String) : ScanCommitInspection
    data class Unavailable(val message: String) : ScanCommitInspection
}

sealed interface ManagedScanSaveResult {
    data class Confirmed(val receipt: ScanCommitReceipt) : ManagedScanSaveResult
    /** No mutation or lease release was attempted by this invocation. */
    data class Rejected(val message: String) : ManagedScanSaveResult
    data class ReconciliationRequired(
        val message: String,
        val databaseAcknowledged: Boolean = false,
        val inspection: ScanCommitInspection? = null
    ) : ManagedScanSaveResult
}

/** Point-in-time read-only evidence. Never authorizes release, mutation replay or cleanup. */
data class ManagedScanReconciliation(
    val problems: List<String>,
    val commit: ScanCommitInspection,
    val lease: ScanImageResult<ScanImageLeaseRecord>?,
    val image: ScanImageResult<Unit>?,
    val registration: ScanImageReferenceResolution?,
    val requestId: String = "",
    val attempt: ScanAttemptEvidence = ScanAttemptEvidence.NotEnrolled
)

/** Cancellation after entering the mutation boundary has no success acknowledgement. Inspect, do not replay. */
class ManagedScanSaveCancelled(val requestId: String, cause: CancellationException) :
    CancellationException("Scan persistence was interrupted; inspect the exact Room record and durable lease before any further action.") {
    init { initCause(cause) }
}

internal fun managedScanProblem(input: ManagedScanSave, clock: Clock): String? = try {
    val submission = input.submission
    require(ScanImageLeaseCodec.identityValid(input.lease)) { "Invalid durable lease identity." }
    require(input.lease.image == input.image && input.lease.requestId == submission.request.requestId) {
        "Lease, managed image and scan request do not match."
    }
    require(!submission.result.imageUri.isNullOrBlank()) { "An authoritative published image URI is required." }
    val at = requireNotNull(submission.scannedAt) { "The actual scanner event timestamp is required." }
    require(!at.isAfter(clock.instant())) { "The scan timestamp is in the future." }
    at.toEpochMilli() // Check the unchanged database's supported timestamp range.
    submission.toEntity("coordination-validation", at)
    val createsFood = submission.request.mode == ScanMode.AfterBuying && submission.rescanFoodId == null
    require(createsFood == (input.newFood != null)) { "Supply explicit new-food details only for a new After Buying scan." }
    input.newFood?.let { validateFoodCreation(it, submission, clock.instant(), java.time.LocalDate.now(clock)) }
    null
} catch (failure: IllegalArgumentException) { failure.message ?: "Invalid managed scan input." }
catch (_: ArithmeticException) { "The event timestamp exceeds the supported database range." }

sealed interface ScanRoomEvidence {
    data object NotFound : ScanRoomEvidence
    data class Found(
        val scan: com.freshcheck.app.data.local.entity.ScanRecordEntity,
        val linkedFood: com.freshcheck.app.data.local.entity.FoodItemEntity?
    ) : ScanRoomEvidence
    data class Unavailable(val message: String) : ScanRoomEvidence
}

/** No original result or food details are reconstructed from a hash or lease. */
data class ScanRestartReconciliation(
    val requestId: String,
    val attempt: ScanAttemptEvidence,
    val room: ScanRoomEvidence,
    val lease: ScanImageResult<ScanImageLeaseRecord>?,
    val image: ScanImageResult<Unit>?,
    val registration: ScanImageReferenceResolution?,
    val problems: List<String>
)

internal fun interface ScanCommitInspector {
    suspend fun inspect(input: ManagedScanSave): ScanCommitInspection
    suspend fun evidence(requestId: String): ScanRoomEvidence =
        ScanRoomEvidence.Unavailable("Raw Room evidence is unavailable through this adapter.")
}

internal sealed interface ScanWriteAcknowledgement {
    data class Confirmed(val expected: ScanCommitReceipt? = null) : ScanWriteAcknowledgement
    data class NotConfirmed(val message: String) : ScanWriteAcknowledgement
}
internal fun interface AcceptedScanWriter {
    suspend fun save(input: ManagedScanSave): ScanWriteAcknowledgement
}
