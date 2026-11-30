package com.freshcheck.app.ui.scan

/** Preview status only. Capture readiness is reported separately by CameraCaptureState. */
sealed interface CameraPreviewState {
    data object Inactive : CameraPreviewState
    data object Initializing : CameraPreviewState
    /** Binding succeeded, but PreviewView has not reported visible streaming (or is now idle). */
    data object Bound : CameraPreviewState
    data object Streaming : CameraPreviewState
    data object Unavailable : CameraPreviewState
    data class Failed(val reason: CameraPreviewFailure, val canRetry: Boolean = true) : CameraPreviewState
}

enum class CameraPreviewFailure { Initialization, Binding, Camera, Cleanup }

/** All methods and callbacks are serialized on the main thread by the Android adapter. */
internal interface CameraPreviewBackend {
    fun hasPermission(): Boolean
    /** Delivers one result; creating a binding must not open a camera. */
    fun initialize(completion: (Result<CameraPreviewBinding>) -> Unit)
}

internal interface CameraPreviewBinding {
    fun hasBackCamera(): Boolean
    fun bind()
    /** Register only after successful binding. Callbacks may arrive synchronously. */
    fun observe(onStreaming: (Boolean) -> Unit, onFailure: (CameraPreviewState.Failed) -> Unit,
        onCaptureReady: (Boolean) -> Unit)
    fun capture(file: java.io.File, completion: (CameraCaptureFailure?) -> Unit)
    /** Remove observers, detach the surface and unbind only this binding's two use cases. Idempotent. */
    fun close()
}

/**
 * Android-free session rules, also used by production. No View, bitmap or saved-instance state.
 * A generation invalidates pending initialization and observer events on every stop/failure.
 */
internal class CameraPreviewSession(
    private val backend: CameraPreviewBackend,
    private val checkMainThread: () -> Unit,
    private val captures: CameraCaptureController? = null,
    private val onState: (CameraPreviewState) -> Unit
) {
    var state: CameraPreviewState = CameraPreviewState.Inactive
        private set
    private var eligible = false
    private var disposed = false
    // Cleanup could not confirm release. Never silently restart this owner on resume/recomposition.
    private var cleanupFailed = false
    private var generation = 0L
    private var pending = false
    private var lastRetryKey: Int? = null
    private var owned: CameraPreviewBinding? = null
    private var request: ScanRequest? = null
    private var captureReady = false

    fun update(active: Boolean, permissionGranted: Boolean, resumed: Boolean, retryKey: Int,
        request: ScanRequest? = null) {
        checkMainThread()
        if (disposed || cleanupFailed) return
        val wasEligible = eligible
        eligible = active && permissionGranted && resumed
        this.request = request
        updateCaptureReadiness()
        val retryRequested = lastRetryKey?.let { it != retryKey } ?: false
        lastRetryKey = retryKey
        if (!eligible) {
            if (release()) publish(CameraPreviewState.Inactive)
            return
        }
        val retryAllowed = (state as? CameraPreviewState.Failed)?.canRetry == true ||
            state == CameraPreviewState.Unavailable
        if (!wasEligible || (retryRequested && retryAllowed)) start()
    }

    fun close() {
        checkMainThread()
        if (disposed) return
        disposed = true
        eligible = false
        if (release()) publish(CameraPreviewState.Inactive)
        captures?.close()
    }

    fun capture(): Boolean {
        checkMainThread()
        if (!backend.hasPermission()) {
            if (release()) publish(CameraPreviewState.Inactive)
            return false
        }
        updateCaptureReadiness()
        val binding = owned ?: return false
        val token = generation
        return captures?.capture(isValid = {
            isCurrent(token) && owned === binding && backend.hasPermission()
        }) { file, done ->
            binding.capture(file, done)
        } ?: false
    }

    fun cancelCapture() { checkMainThread(); captures?.cancel() }
    fun discardCapture() { checkMainThread(); captures?.discard() }
    fun takeCapturedImage(): CapturedImage? {
        checkMainThread()
        if (!eligible || disposed || !backend.hasPermission()) { captures?.cancel(); return null }
        return captures?.takeCapturedImage()
    }

    private fun updateCaptureReadiness() {
        captures?.update(request, eligible && !disposed && !cleanupFailed,
            captureReady && owned != null && state == CameraPreviewState.Streaming)
    }

    private fun start() {
        if (!release()) return
        if (!backend.hasPermission()) {
            publish(CameraPreviewState.Inactive)
            return
        }
        val token = generation
        pending = true
        publish(CameraPreviewState.Initializing)
        try {
            backend.initialize { result ->
                checkMainThread()
                val candidate = result.getOrNull()
                if (!isCurrent(token) || !pending) {
                    // A late result has never bound. Do not close the current binding if a faulty
                    // backend repeats its completion with the same object.
                    if (candidate !== owned) candidate?.close()
                    return@initialize
                }
                pending = false
                if (candidate == null) {
                    fail(CameraPreviewState.Failed(CameraPreviewFailure.Initialization))
                } else {
                    attach(token, candidate)
                }
            }
        } catch (_: Exception) {
            if (isCurrent(token)) fail(CameraPreviewState.Failed(CameraPreviewFailure.Initialization))
        }
    }

    private fun attach(token: Long, candidate: CameraPreviewBinding) {
        owned = candidate // Own partially-created resources too, so every failure cleans up.
        try {
            if (!backend.hasPermission()) {
                if (release()) publish(CameraPreviewState.Inactive)
                return
            }
            if (!candidate.hasBackCamera()) {
                if (release()) publish(CameraPreviewState.Unavailable)
                return
            }
            // Check again immediately before bind, after camera enumeration.
            if (!backend.hasPermission()) {
                if (release()) publish(CameraPreviewState.Inactive)
                return
            }
            candidate.bind()
            publish(CameraPreviewState.Bound)
            candidate.observe(
                onStreaming = { streaming ->
                    checkMainThread()
                    if (isCurrent(token) && owned === candidate) {
                        publish(if (streaming) CameraPreviewState.Streaming else CameraPreviewState.Bound)
                    }
                },
                onFailure = { failure ->
                    checkMainThread()
                    if (isCurrent(token) && owned === candidate) fail(failure)
                },
                onCaptureReady = { ready ->
                    checkMainThread()
                    if (isCurrent(token) && owned === candidate) {
                        captureReady = ready
                        updateCaptureReadiness()
                    }
                }
            )
        } catch (_: SecurityException) {
            // A permission can be revoked between the final check and CameraX opening the camera.
            if (release()) publish(CameraPreviewState.Inactive)
        } catch (_: Exception) {
            fail(CameraPreviewState.Failed(CameraPreviewFailure.Binding))
        }
    }

    private fun isCurrent(token: Long) = !disposed && eligible && generation == token

    private fun fail(failure: CameraPreviewState.Failed) {
        if (release()) publish(failure)
    }

    private fun release(): Boolean {
        generation++
        pending = false
        captureReady = false
        captures?.update(request, active = false, ready = false)
        val binding = owned
        owned = null // Invalidate callbacks before removing observers or unbinding.
        if (cleanupFailed) return false
        return try {
            binding?.close()
            true
        } catch (_: Exception) {
            cleanupFailed = true
            publish(CameraPreviewState.Failed(CameraPreviewFailure.Cleanup, canRetry = false))
            false
        }
    }

    private fun publish(next: CameraPreviewState) {
        if (state != next) {
            state = next
            onState(next)
        }
        updateCaptureReadiness()
    }
}
