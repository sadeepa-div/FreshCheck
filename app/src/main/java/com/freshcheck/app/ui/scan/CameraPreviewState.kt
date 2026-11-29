package com.freshcheck.app.ui.scan

/** Preview status only. Even [Streaming] does not imply that image capture is implemented. */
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
    fun observe(onStreaming: (Boolean) -> Unit, onFailure: (CameraPreviewState.Failed) -> Unit)
    /** Remove observers, detach the surface and unbind only this binding's preview. Idempotent. */
    fun close()
}

/**
 * Android-free session rules, also used by production. No View, bitmap or saved-instance state.
 * A generation invalidates pending initialization and observer events on every stop/failure.
 */
internal class CameraPreviewSession(
    private val backend: CameraPreviewBackend,
    private val checkMainThread: () -> Unit,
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

    fun update(active: Boolean, permissionGranted: Boolean, resumed: Boolean, retryKey: Int) {
        checkMainThread()
        if (disposed || cleanupFailed) return
        val wasEligible = eligible
        eligible = active && permissionGranted && resumed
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
    }
}
