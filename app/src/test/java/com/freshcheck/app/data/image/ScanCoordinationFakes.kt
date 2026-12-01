package com.freshcheck.app.data.image

import com.freshcheck.app.data.local.entity.*
import com.freshcheck.app.data.mapper.toEntity
import com.freshcheck.app.data.repository.FoodCreationDetails
import com.freshcheck.app.ui.myfood.FoodStorage
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import kotlinx.coroutines.Dispatchers
import java.io.InputStream
import java.time.*

/** Synthetic fixtures only; never application data or scanner output. */
internal val coordinationNow: Instant = Instant.parse("2026-11-30T08:00:00Z")
internal val coordinationClock: Clock = Clock.fixed(coordinationNow, ZoneOffset.UTC)
internal fun coordinationInput(mode: ScanMode = ScanMode.BeforeBuying, foodId: String? = null): ManagedScanSave {
    val image = ManagedScanImage("12345678-1234-1234-1234-123456789abc", ScanImageFormat.Png, 20, "a".repeat(64))
    val request = ScanRequest("synthetic-request", mode, foodId)
    val submission = ScanSubmission(request, AnalysisResult("Synthetic apple", ProduceCategory.Fruit,
        FreshnessCondition.Uncertain, imageUri = "content://synthetic.scanimages/v1/${image.id}", produceId = "apple"),
        coordinationNow.minusSeconds(1).plusNanos(123456))
    val details = if (mode == ScanMode.AfterBuying && foodId == null) FoodCreationDetails(
        "Confirmed synthetic apple", ProduceCategory.Fruit, 2.0, "pieces", FoodStorage.Refrigerated,
        LocalDate.now(coordinationClock), produceId = "apple") else null
    return ManagedScanSave(submission, image, PendingScanImageLease(
        "22345678-1234-1234-1234-123456789abc", request.requestId, image), details)
}
internal fun coordinationSnapshot(input: ManagedScanSave): ScanCommitSnapshot {
    val foodId = input.newFood?.let { "created-food" } ?: input.submission.rescanFoodId
    val scan = input.submission.toEntity("committed-scan",
        Instant.ofEpochMilli(requireNotNull(input.submission.scannedAt).toEpochMilli()))
        .copy(foodId = foodId, originalFoodId = foodId)
    val food = input.newFood?.let {
        FoodItemEntity(requireNotNull(foodId), it.name, it.produceId, it.category, it.quantity, it.unit,
            it.storage, it.added, it.recheck, it.notes, FoodStatus.Active, coordinationNow, coordinationNow)
    }
    return ScanCommitSnapshot(scan, food)
}
internal class CoordinationPorts(val input: ManagedScanSave = coordinationInput()) :
    ScanImageStore, PendingScanImageLeases, ScanImageUriPublisher, ScanImageReferenceResolver {
    val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
    var snapshot = ScanCommitSnapshot(null)
    var state = ScanImageLeaseRecord(input.lease, ScanImageLeaseState.Pending)
    var imageResult: ScanImageResult<Unit> = ScanImageResult.Success(Unit)
    var leaseFailure: ScanImageResult.Failure? = null
    var leaseWarnings: Set<ScanImageWarning> = emptySet()
    var releaseResult: ScanImageResult<Unit> = ScanImageResult.Success(Unit)
    var publication: ScanImageResult<String> = ScanImageResult.Success(requireNotNull(input.submission.result.imageUri))
    var registration: ScanImageReferenceResolution = ScanImageReferenceResolution.Managed(input.image)
    var resolveAction: suspend () -> Unit = {}
    var inspectAction: suspend () -> Unit = {}
    var readAction: suspend () -> Unit = {}
    var writeAction: suspend () -> ScanWriteAcknowledgement = {
        snapshot = coordinationSnapshot(input)
        ScanWriteAcknowledgement.Confirmed(input.newFood?.let {
            ScanCommitReceipt(input.submission.request.requestId, "committed-scan", "created-food")
        })
    }
    var releaseAction: suspend () -> Unit = {}
    /** Synthetic shared fixture; durable behavior is tested separately with real isolated journal files. */
    val attempts = object : ScanAttemptStore {
        var evidence: ScanAttemptEvidence = ScanAttemptEvidence.Ready(input.lease)
        override suspend fun inspect(requestId: String) = evidence
        override suspend fun claim(input: ManagedScanSave): ScanAttemptClaim = synchronized(this) {
            if (evidence !is ScanAttemptEvidence.Ready) return@synchronized ScanAttemptClaim.Blocked(evidence)
            val intent = ScanAttemptCodec.describe(input)
            evidence = ScanAttemptEvidence.Recorded(intent)
            ScanAttemptClaim.Granted(intent)
        }
    }
    val source = ScanCommitSource { calls += "room"; readAction(); snapshot }
    fun coordinator(writer: AcceptedScanWriter = AcceptedScanWriter { calls += "write"; writeAction() }) =
        ManagedScanPersistenceCoordinator(this, this, this, this,
            RoomScanCommitInspector(source, Dispatchers.Unconfined), writer, attempts, coordinationClock)
    override suspend fun verify(image: ManagedScanImage): ScanImageResult<Unit> { calls += "verify"; return imageResult }
    override suspend fun resolve(reference: String): ScanImageReferenceResolution { calls += "resolve"; resolveAction(); return registration }
    override suspend fun publish(image: ManagedScanImage): ScanImageResult<String> { calls += "publish"; return publication }
    override suspend fun inspect(token: String): ScanImageResult<ScanImageLeaseRecord> {
        calls += "lease"; inspectAction()
        return leaseFailure ?: ScanImageResult.Success(state, leaseWarnings)
    }
    override suspend fun release(lease: PendingScanImageLease): ScanImageResult<Unit> {
        calls += "release"; releaseAction()
        if (releaseResult is ScanImageResult.Success) state = state.copy(state = ScanImageLeaseState.Released)
        return releaseResult
    }
    override suspend fun pending(): ScanImageResult<List<PendingScanImageLease>> = error("No enumeration")
    override suspend fun acquire(requestId: String, image: ManagedScanImage): ScanImageResult<PendingScanImageLease> = error("No acquisition")
    override suspend fun importImage(request: ImageImportRequest): ScanImageResult<ManagedScanImage> = error("No import")
    override suspend fun <T> read(image: ManagedScanImage, block: (InputStream) -> T): ScanImageResult<T> = error("No image reads")
}
