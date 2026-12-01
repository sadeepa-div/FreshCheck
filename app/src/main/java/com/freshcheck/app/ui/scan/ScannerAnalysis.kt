package com.freshcheck.app.ui.scan

import com.freshcheck.app.ai.PredictionResult
import com.freshcheck.app.ui.result.AnalysisResult
import com.freshcheck.app.ui.result.FreshnessCondition
import com.freshcheck.app.ui.result.ProduceCategory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/** Borrows pixels until the future terminates. Cancellation must not release them early. */
internal interface ScannerAnalysisBackend : AutoCloseable {
    fun analyze(image: PreparedScanImage): CompletableFuture<PredictionResult>
}

internal data class ScannerAnalysisState(
    val busy: Boolean = false,
    val info: PreparedImageInfo? = null,
    val completed: ScanSubmission? = null,
    val prediction: PredictionResult.Success? = null,
    val error: String? = null,
    val cleanupPending: Boolean = false
)

/** Does not interpret unverified class indices as validated visual-condition labels. */
internal fun realSubmission(info: PreparedImageInfo, prediction: PredictionResult.Success) = ScanSubmission(
    info.acquisition.request,
    AnalysisResult("Unidentified produce", ProduceCategory.Unknown,
        if (prediction.isTrainingClassMappingVerified) prediction.predictedClass else FreshnessCondition.Uncertain,
        confidence = if (prediction.isTrainingClassMappingVerified) prediction.confidence else null,
        analyzedAtLabel = info.acquisition.acquiredAt.toString(), isDemo = false),
    scannedAt = info.acquisition.acquiredAt
)

internal fun predictionDetails(prediction: PredictionResult.Success): String =
    "Real model inference completed. Class labels are not yet validated; this photo cannot be assigned a validated freshness label. " +
        "Winning output index: ${prediction.predictedIndex}. Raw scores (indices 0, 1, 2): " +
        prediction.scores.joinToString(", ") + ". Scores are not calibrated accuracy or food safety."

/** Main-thread coordinator. Owns the original image through inference and the unsaved result. */
internal class ScannerAnalysisController(
    private val backend: ScannerAnalysisBackend,
    private val main: Executor,
    private val checkMain: () -> Unit,
    private val onState: (ScannerAnalysisState) -> Unit
) : AutoCloseable {
    var state = ScannerAnalysisState(); private set
    private var request: ScanRequest? = null
    private var active = false
    private var closed = false
    private var pending: Operation? = null
    private var retained: PreparedScanImage? = null
    private val importReaders = java.util.IdentityHashMap<PreparedScanImage, PreparedImageReaders>()
    private class Operation(val image: PreparedScanImage)

    fun update(request: ScanRequest, active: Boolean) {
        checkMain()
        if (closed) return
        if (this.request != request || !active) reset()
        this.request = request; this.active = active
    }

    /** Consumes the image even when rejected. It must have been transferred from preparation. */
    fun analyze(image: PreparedScanImage): Boolean {
        checkMain()
        if (pending?.image === image || retained === image) return false
        if (closed || !active || pending != null || image.info.acquisition.request != request) {
            dispose(image); return false
        }
        retained?.let(::dispose); retained = null
        val operation = Operation(image)
        pending = operation
        publish(ScannerAnalysisState(busy = true, info = image.info, cleanupPending = state.cleanupPending))
        val future = try { backend.analyze(image) } catch (_: Exception) {
            CompletableFuture.completedFuture(PredictionResult.Failure(PredictionResult.FailureReason.INFERENCE_FAILED))
        }
        // Never cancel this future: completion acknowledges that every reader has stopped.
        future.whenComplete { prediction, failure -> main.execute {
            checkMain()
            if (closed || !active || pending !== operation || request != image.info.acquisition.request) {
                dispose(image); return@execute
            }
            pending = null; retained = image
            val success = prediction as? PredictionResult.Success
            if (failure == null && success != null) {
                publish(state.copy(busy = false, completed = realSubmission(image.info, success), prediction = success))
            } else {
                val reason = (prediction as? PredictionResult.Failure)?.reason
                val message = when (reason) {
                    PredictionResult.FailureReason.INVALID_INPUT -> "The photo could not be preprocessed. Try another image."
                    PredictionResult.FailureReason.MODEL_LOADING_FAILED -> "The AI model could not load. Reopen the scanner and try again."
                    PredictionResult.FailureReason.INVALID_LABELS -> "The AI label configuration is invalid. No assessment was produced."
                    PredictionResult.FailureReason.TIED_SCORES, PredictionResult.FailureReason.INVALID_SCORES ->
                        "The AI output could not be interpreted. Try another image."
                    else -> "AI analysis failed. Retry or choose another image."
                }
                publish(state.copy(busy = false, error = message))
            }
        } }
        return true
    }

    fun retry(): Boolean {
        checkMain()
        if (state.error == null || pending != null) return false
        val image = retained ?: return false
        retained = null
        return analyze(image)
    }

    fun currentImage(): PreparedScanImage? { checkMain(); return retained }

    /** Exact completed inference only. Navigation may dispose the owner, but never this reader. */
    fun retainForPersistence(submission: ScanSubmission): RetainedScanImageReader? {
        checkMain()
        if (closed || !active || pending != null || state.completed != submission ||
            request != submission.request || submission.result.isDemo) return null
        val image = retained ?: return null
        if (image.info.acquisition.request != submission.request ||
            image.info.acquisition.acquiredAt != submission.scannedAt) return null
        return importReaders.getOrPut(image) { PreparedImageReaders(image) }.retain()
    }

    fun reset() {
        checkMain()
        // The stale completion releases a pending image only after its reader has finished.
        pending = null
        retained?.let(::dispose); retained = null
        publish(ScannerAnalysisState(cleanupPending = state.cleanupPending))
    }

    override fun close() {
        checkMain()
        if (closed) return
        closed = true; active = false; reset(); backend.close()
    }

    private fun dispose(image: PreparedScanImage) {
        (importReaders.remove(image)?.discard() ?: image.discard()).whenComplete { _, failure -> main.execute {
            if (!closed && failure != null) publish(state.copy(cleanupPending = true))
        } }
    }
    private fun publish(value: ScannerAnalysisState) {
        if (state != value) { state = value; onState(value) }
    }
}
