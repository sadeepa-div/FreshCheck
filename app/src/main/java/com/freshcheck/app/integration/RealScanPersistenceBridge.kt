package com.freshcheck.app.integration

import com.freshcheck.app.data.image.*
import com.freshcheck.app.data.mapper.toEntity
import com.freshcheck.app.ui.scan.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock

internal enum class ScannerSavePhase { Idle, Preparing, Saving, Confirmed, Failed, ReconciliationRequired }

/** Retained in the Activity's existing ViewModel, never in saved-instance state. */
internal data class ScannerSaveState(
    val original: ScanSubmission,
    val phase: ScannerSavePhase,
    val message: String,
    val source: PreparedImageInfo? = null,
    val image: ManagedScanImage? = null,
    val lease: PendingScanImageLease? = null,
    val publishedUri: String? = null,
    val input: ManagedScanSave? = null,
    val result: ManagedScanSaveResult? = null,
    val recovery: ScanRestartReconciliation? = null,
    val exactRecovery: ManagedScanReconciliation? = null,
    val imageError: ScanImageError? = null
)

/** Production save delegates ONLY to the existing accepted-owner coordinator, never a DAO/callback. */
internal data class ScannerPersistenceBackend(
    val images: ScanImageStore,
    val leases: PendingScanImageLeases,
    val publisher: ScanImageUriPublisher,
    val resolver: ScanImageReferenceResolver,
    val attempts: ScanAttemptStore,
    val accept: suspend (ScanSubmission) -> AnalysisAcceptance,
    val save: suspend (ManagedScanSave) -> ManagedScanSaveResult,
    val reconcile: suspend (String) -> ScanRestartReconciliation,
    val inspect: suspend (ManagedScanSave) -> ManagedScanReconciliation
)

/**
 * Main-thread entry points, one invocation per request for this owner. Durable enrollment/intent
 * and Room uniqueness supply restart protection; this map is NOT durable writer exclusion.
 * UI disposal never owns the job or the source pin. Cancellation waits for the import call's
 * structured readers to terminate before finally closing the pin.
 */
internal class RealScanPersistenceBridge(
    private val scope: CoroutineScope,
    private val backendProvider: suspend () -> ScannerPersistenceBackend,
    private val isCurrent: (ScanRequest) -> Boolean,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val io: CoroutineDispatcher = Dispatchers.IO
) {
    private val mutableStates = MutableStateFlow<Map<String, ScannerSaveState>>(emptyMap())
    val states = mutableStates.asStateFlow()
    private var backend: ScannerPersistenceBackend? = null
    private val construction = Mutex()
    private val saves = mutableMapOf<String, Job>()

    private suspend fun backend() = construction.withLock {
        backend ?: withContext(io) { backendProvider() }.also { backend = it }
    }

    /** Takes a reader only after input checks. Duplicate calls never obtain another reader/import. */
    fun save(original: ScanSubmission, retain: () -> RetainedScanImageReader?) {
        val id = original.request.requestId
        if (id in mutableStates.value) return
        fun reject(message: String) {
            put(ScannerSaveState(original, ScannerSavePhase.Failed, message))
        }
        originalProblem(original)?.let { reject(it); return }
        if (!isCurrent(original.request)) { reject("This request is stale or closed. Nothing saved."); return }
        val reader = retain()
        if (reader == null) { reject("The original completed scanner image is unavailable. Nothing saved."); return }
        if (reader.info.acquisition.request != original.request ||
            reader.info.acquisition.acquiredAt != original.scannedAt ||
            reader.info.acquisition.token.isBlank() || reader.info.byteCount <= 0 ||
            !reader.info.sha256.matches(Regex("[0-9a-f]{64}"))) {
            reader.close()
            reject("Original image provenance does not match the exact analysis. Nothing saved.")
            return
        }
        put(ScannerSaveState(original, ScannerSavePhase.Preparing, "Preparing original image…", source = reader.info))
        // Enters try/finally immediately, including an already-cancelled parent scope.
        saves[id] = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var storageEntered = false
            try {
                ensureActive()
                val ports = backend()
                requireCurrent(original)
                val prior = withContext(io) { ports.attempts.inspect(id) }
                if (prior != ScanAttemptEvidence.NotEnrolled) {
                    update(id, ScannerSavePhase.ReconciliationRequired,
                        "Existing or unavailable durable request evidence. Inspect it; this save will not be replayed.")
                    return@launch
                }
                requireCurrent(original)
                storageEntered = true
                val imported = try {
                    withContext(io) {
                        ports.images.importImage(ImageImportRequest(reader.originalFile.toURI().toString(), id))
                    }
                } finally { reader.close() } // No import reader may outlive the suspend import contract.
                (imported as? ScanImageResult.Success)?.value?.let { known -> replace(id) { it.copy(image = known) } }
                val image = imported.valueOrStop(id, "Image import") ?: return@launch
                if (image.format.mimeType != reader.info.format.mime || image.byteCount != reader.info.byteCount ||
                    image.sha256 != reader.info.sha256) {
                    update(id, ScannerSavePhase.Failed,
                        "Original/managed image format, size or SHA-256 differs. Nothing saved; managed evidence retained.")
                    return@launch
                }
                withContext(io) { ports.images.verify(image) }.valueOrStop(id, "Managed byte verification") ?: return@launch
                requireCurrent(original)
                val acquired = withContext(io) { ports.leases.acquire(id, image) }
                (acquired as? ScanImageResult.Success)?.value?.let { known -> replace(id) { it.copy(lease = known) } }
                val lease = acquired.valueOrStop(id, "Durable lease acquisition", uncertain = true) ?: return@launch
                if (lease.requestId != id || lease.image != image) {
                    update(id, ScannerSavePhase.ReconciliationRequired, "Lease identity differs. Ownership retained; nothing replayed.")
                    return@launch
                }
                val enrolled = withContext(io) { ports.attempts.inspect(id) }
                val pending = withContext(io) { ports.leases.inspect(lease.token) }
                if (enrolled != ScanAttemptEvidence.Ready(lease) || pending !is ScanImageResult.Success ||
                    pending.warnings.isNotEmpty() || pending.value != ScanImageLeaseRecord(lease, ScanImageLeaseState.Pending)) {
                    update(id, ScannerSavePhase.ReconciliationRequired,
                        "Exact durable enrollment and pending ownership were not confirmed. Inspect preserved evidence.")
                    return@launch
                }
                requireCurrent(original)
                val published = withContext(io) { ports.publisher.publish(image) }
                (published as? ScanImageResult.Success)?.value?.let { known -> replace(id) { it.copy(publishedUri = known) } }
                val uri = published.valueOrStop(id, "URI publication", uncertain = true) ?: return@launch
                if (withContext(io) { ports.resolver.resolve(uri) } != ScanImageReferenceResolution.Managed(image)) {
                    update(id, ScannerSavePhase.ReconciliationRequired, "Published URI identity differs. Pending ownership retained.")
                    return@launch
                }
                // The ONLY payload change is the registered managed URI, before acceptance.
                val final = original.copy(result = original.result.copy(imageUri = uri))
                val input = ManagedScanSave(final, image, lease)
                replace(id) { it.copy(input = input) }
                requireCurrent(original)
                when (val accepted = ports.accept(final)) {
                    is AnalysisAcceptance.Rejected -> {
                        update(id, ScannerSavePhase.Failed, "Analysis acceptance rejected: ${accepted.message} Pending ownership retained.")
                        return@launch
                    }
                    AnalysisAcceptance.Accepted -> Unit
                }
                requireCurrent(original)
                update(id, ScannerSavePhase.Saving, "Saving; waiting for exact Room confirmation…")
                val outcome = ports.save(input)
                when (outcome) {
                    is ManagedScanSaveResult.Confirmed -> {
                        if (outcome.receipt.requestId != id ||
                            outcome.receipt.foodId != original.request.rescanFoodId) {
                            replace(id) { it.copy(phase = ScannerSavePhase.ReconciliationRequired,
                                message = "Returned Room identity differs. Inspect; never retry.", result = outcome) }
                        } else replace(id) { it.copy(phase = ScannerSavePhase.Confirmed,
                            message = "Saved · exact Room persistence and durable lease release confirmed.", result = outcome) }
                    }
                    is ManagedScanSaveResult.Rejected -> replace(id) { it.copy(phase = ScannerSavePhase.Failed,
                        message = outcome.message + " No retry is enabled; inspect existing evidence.", result = outcome) }
                    is ManagedScanSaveResult.ReconciliationRequired -> replace(id) { it.copy(
                        phase = ScannerSavePhase.ReconciliationRequired,
                        message = outcome.message + " Do not repeat this save.", result = outcome) }
                }
            } catch (cancelled: CancellationException) {
                update(id, if (storageEntered) ScannerSavePhase.ReconciliationRequired else ScannerSavePhase.Failed,
                    "Save interrupted. No success confirmed; inspect retained evidence before any further action.")
                throw cancelled
            } catch (_: StaleScannerSave) {
                update(id, ScannerSavePhase.Failed,
                    "Request changed before persistence. Nothing saved by this bridge; managed evidence and any lease retained.")
            } catch (_: Exception) {
                update(id, ScannerSavePhase.ReconciliationRequired,
                    "A persistence boundary failed. No success confirmed; inspect evidence. No automatic retry.")
            } finally { reader.close() }
        }
    }

    /** Logical user exit, NOT configuration disposal. An entered Room mutation may already commit. */
    fun cancel(request: ScanRequest) {
        val state = mutableStates.value[request.requestId] ?: return
        val job = saves[request.requestId] ?: return
        if (state.original.request != request || !job.isActive) return
        replace(request.requestId) { it.copy(message =
            "Cancelling save; waiting for active readers. No success confirmed. Preserve recovery evidence.") }
        job.cancel(CancellationException("Original scanner request was discarded or closed."))
    }

    /** Explicit read-only inspection. Never upgrades uncertain state to Confirmed or releases a lease. */
    fun inspect(requestId: String) {
        if (requestId !in mutableStates.value) return
        scope.launch {
            try {
                val ports = backend()
                val raw = ports.reconcile(requestId)
                val input = mutableStates.value[requestId]?.input
                val exact = input?.let { ports.inspect(it) }
                replace(requestId) { it.copy(recovery = raw, exactRecovery = exact,
                    message = it.message + " Read-only inspection: " +
                        (raw.problems + exact?.problems.orEmpty()).joinToString(" ").ifBlank {
                            "Evidence available; this does not authorize replay or release."
                        }) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { replace(requestId) { it.copy(message = it.message + " Read-only evidence is unavailable.") } }
        }
    }

    private fun originalProblem(input: ScanSubmission): String? = try {
        val at = requireNotNull(input.scannedAt) { "The original acquisition timestamp is required." }
        require(!at.isAfter(clock.instant())) { "The acquisition timestamp is in the future." }
        at.toEpochMilli()
        input.toEntity("bridge-validation", at)
        require(input.result.imageUri == null) { "Expected the original local analysis, before URI publication." }
        require(input.request.requestId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid original request ID." }
        require(input.request.mode != ScanMode.BeforeBuying || input.request.rescanFoodId == null) {
            "Standalone Before Buying must not contain a food association."
        }
        require(input.request.mode != ScanMode.AfterBuying || !input.request.rescanFoodId.isNullOrBlank()) {
            "New food creation pending: an explicit food-details form is required. Nothing saved."
        }
        null
    } catch (failure: IllegalArgumentException) { failure.message ?: "Invalid original scan." }
    catch (_: ArithmeticException) { "Unsupported acquisition timestamp." }

    private fun requireCurrent(original: ScanSubmission) {
        if (!isCurrent(original.request)) throw StaleScannerSave()
    }
    private class StaleScannerSave : Exception()
    private fun put(state: ScannerSaveState) {
        mutableStates.value = mutableStates.value + (state.original.request.requestId to state)
    }
    private fun replace(id: String, change: (ScannerSaveState) -> ScannerSaveState) {
        mutableStates.value[id]?.let { put(change(it)) }
    }
    private fun update(id: String, phase: ScannerSavePhase, message: String) =
        replace(id) { it.copy(phase = phase, message = message) }

    private fun <T> ScanImageResult<T>.valueOrStop(id: String, boundary: String, uncertain: Boolean = false): T? =
        when (this) {
            is ScanImageResult.Success -> if (warnings.isEmpty()) value else {
                update(id, ScannerSavePhase.ReconciliationRequired,
                    "$boundary has unresolved staging warnings. Evidence retained; no Room success confirmed.")
                null
            }
            is ScanImageResult.Failure -> {
                replace(id) { it.copy(
                    phase = if (uncertain || temporaryCleanupPending) ScannerSavePhase.ReconciliationRequired else ScannerSavePhase.Failed,
                    message = "$boundary failed: $message No Room success confirmed. Any surviving persistence evidence is kept; the temporary source may no longer be available.",
                    imageError = error) }
                null
            }
        }
}
