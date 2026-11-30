package com.freshcheck.app.ui.scan

import java.io.File
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Capture availability is reported separately from preview streaming and operation progress. */
data class CameraCaptureState(
    val ready: Boolean = false,
    val isCapturing: Boolean = false,
    val hasImage: Boolean = false,
    val failure: CameraCaptureFailure? = null,
    val cleanupPending: Boolean = false
)

enum class CameraCaptureFailure(val message: String) {
    Output("Could not prepare a photo file. Check available storage and try again."),
    Capture("The photo could not be captured. Hold steady and try again."),
    CameraClosed("The camera is no longer ready. Reopen the scanner or retry the camera."),
    Permission("Camera access changed. Check camera permission before trying again.")
}

/** Main-thread controls. Taking an image transfers ownership exactly once; it never saves a scan. */
interface CameraCaptureControl {
    fun capture(): Boolean
    fun cancel()
    fun discard()
    fun takeCapturedImage(): CapturedImage?
}

/**
 * Read [file] only while owning this image; stop all reads before [discard]. This temporary JPEG has
 * CameraX EXIF metadata, NOT an upright bitmap, durable history URI or accepted ScanSubmission.
 * [capturedAt] is the wall-clock instant the shutter request was accepted (not sensor exposure time).
 *
 * The scanner owns this until takeCapturedImage succeeds. The recipient then owns cleanup, must
 * import immutable bytes/acquire Member 3's lease/publish a final URI before analysis acceptance,
 * and must preserve request/token/time. Never persist this cache path or rewrite an accepted URI.
 * No bitmaps/files are put into saved-instance state. Process death/cache eviction can remove it.
 */
class CapturedImage internal constructor(
    val request: ScanRequest,
    val operationToken: String,
    val capturedAt: Instant,
    val file: File,
    private val files: CaptureFiles
) {
    private var deletion: CompletableFuture<Unit>? = null

    /** Idempotent, asynchronous deletion of this exact owned output; failures remain observable. */
    @Synchronized
    fun discard(): CompletableFuture<Unit> {
        deletion?.let { return it }
        val result = CompletableFuture<Unit>()
        deletion = result
        try {
            files.delete(file) { outcome ->
                outcome.fold({ result.complete(Unit) }, { result.completeExceptionally(it) })
            }
        } catch (failure: Exception) {
            result.completeExceptionally(failure)
        }
        return result
    }
}

/** Allocation/deletion run off main; completions are serialized on main by the platform adapter. */
internal interface CaptureFiles {
    fun create(completion: (Result<File>) -> Unit)
    fun delete(file: File, completion: (Result<Unit>) -> Unit)
}

/** Android-free single-flight/ownership rules, shared by production and deterministic JVM tests. */
internal class CameraCaptureController(
    private val files: CaptureFiles,
    private val checkMainThread: () -> Unit,
    private val onState: (CameraCaptureState) -> Unit,
    private val clock: Clock = Clock.systemUTC(),
    private val newToken: () -> String = { UUID.randomUUID().toString() }
) {
    var state = CameraCaptureState()
        private set
    private var request: ScanRequest? = null
    private var active = false
    private var closed = false
    private var pending: Operation? = null
    private var retained: CapturedImage? = null

    private class Operation(val request: ScanRequest, val token: String, val at: Instant,
        val valid: () -> Boolean) {
        var terminal = false
    }

    fun update(request: ScanRequest?, active: Boolean, ready: Boolean) {
        checkMainThread()
        if (closed) return
        if (this.request != request || !active) cancel()
        this.request = request
        this.active = active
        publish(state.copy(ready = active && ready && request != null))
    }

    fun capture(isValid: () -> Boolean = { true },
        start: (File, (CameraCaptureFailure?) -> Unit) -> Unit): Boolean {
        checkMainThread()
        val original = request ?: return false
        if (closed || !active || !state.ready || pending != null) return false
        val operation = Operation(original, newToken(), clock.instant(), isValid)
        pending = operation // Block rapid clicks BEFORE even asynchronous file allocation.
        discard()
        publish(state.copy(isCapturing = true, failure = null))
        try {
            files.create { result ->
                checkMainThread()
                val file = result.getOrNull()
                if (file == null) {
                    finish(operation, null, CameraCaptureFailure.Output)
                } else if (!current(operation) || !operation.valid()) {
                    if (current(operation)) { cancel(); publish(state.copy(ready = false)) }
                    dispose(CapturedImage(operation.request, operation.token, operation.at, file, files))
                } else {
                    val image = CapturedImage(operation.request, operation.token, operation.at, file, files)
                    try {
                        start(file) { failure -> finish(operation, image, failure) }
                    } catch (_: SecurityException) {
                        finish(operation, image, CameraCaptureFailure.Permission)
                    } catch (_: Exception) {
                        finish(operation, image, CameraCaptureFailure.Capture)
                    }
                }
            }
        } catch (_: Exception) {
            finish(operation, null, CameraCaptureFailure.Output)
        }
        return true
    }

    private fun finish(operation: Operation, image: CapturedImage?, failure: CameraCaptureFailure?) {
        checkMainThread()
        if (operation.terminal) return // A repeated callback cannot delete a transferred image.
        operation.terminal = true
        if (!current(operation)) {
            image?.let(::dispose)
            return
        }
        if (!operation.valid()) {
            cancel()
            publish(state.copy(ready = false))
            image?.let(::dispose)
            return
        }
        pending = null
        if (failure != null || image == null) {
            image?.let(::dispose)
            publish(state.copy(isCapturing = false, failure = failure ?: CameraCaptureFailure.Output))
        } else {
            retained = image
            publish(state.copy(isCapturing = false, hasImage = true, failure = null))
        }
    }

    private fun current(operation: Operation) = !closed && active &&
        pending === operation && request == operation.request

    fun cancel() {
        checkMainThread()
        // CameraX may still write. Its terminal callback owns deletion, never an early unlink.
        pending = null
        discard()
        publish(state.copy(isCapturing = false, failure = null))
    }

    fun discard() {
        checkMainThread()
        val image = retained
        retained = null
        image?.let(::dispose)
        publish(state.copy(hasImage = false))
    }

    fun takeCapturedImage(): CapturedImage? {
        checkMainThread()
        if (closed || !active) return null
        return retained.also {
            retained = null
            publish(state.copy(hasImage = false))
        }
    }

    fun close() {
        checkMainThread()
        if (closed) return
        closed = true
        active = false
        cancel()
        publish(state.copy(ready = false))
    }

    private fun dispose(image: CapturedImage) {
        image.discard().whenComplete { _, failure ->
            checkMainThread()
            if (failure != null && !closed) publish(state.copy(cleanupPending = true))
        }
    }

    private fun publish(next: CameraCaptureState) {
        if (next != state) { state = next; onState(next) }
    }
}
