package com.freshcheck.app.ui.scan

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.util.Log
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * Reusable preview only; not connected to ScannerFlow until Task 12.3.
 *
 * The caller supplies the current permission grant and whether the scanner is active. This
 * component never requests permission. It also checks Android's grant before initialization/bind.
 * Only RESUMED owners may start a session. Deactivation, pause and disposal release its preview.
 * Increment [retryKey] for an explicit retry of a retryable failure (or unavailable camera).
 * Ordinary recomposition and retry changes while healthy do not rebind the camera.
 *
 * [onStateChanged] is delivered on the main thread. Bound and Streaming are distinct; neither
 * enables image capture. This component owns no ImageCapture, inference, gallery or navigation.
 * Supply size, clipping and overlays using [modifier] and the caller's existing preview slot.
 */
@Composable
fun CameraPreview(
    active: Boolean,
    permissionGranted: Boolean,
    modifier: Modifier = Modifier,
    retryKey: Int = 0,
    lifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current,
    onStateChanged: (CameraPreviewState) -> Unit = {}
) {
    val onState by rememberUpdatedState(onStateChanged)
    if (LocalInspectionMode.current) {
        Box(modifier)
        LaunchedEffect(Unit) { onState(CameraPreviewState.Inactive) }
        return
    }
    var view by remember { mutableStateOf<PreviewView?>(null) }
    var state by remember { mutableStateOf<CameraPreviewState>(CameraPreviewState.Inactive) }
    val currentActive by rememberUpdatedState(active)
    val currentPermission by rememberUpdatedState(permissionGranted)
    val currentRetry by rememberUpdatedState(retryKey)
    val session = remember(view, lifecycleOwner) {
        view?.let {
            CameraPreviewSession(
                AndroidCameraPreviewBackend(it.context.applicationContext, it, lifecycleOwner),
                ::checkPreviewMainThread
            ) { next -> state = next }
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { viewContext ->
            PreviewView(viewContext).apply {
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                scaleType = PreviewView.ScaleType.FILL_CENTER
                view = this
            }
        },
        onReset = null,
        onRelease = { released -> if (view === released) view = null }
    )

    DisposableEffect(session, lifecycleOwner) {
        fun refresh() {
            session?.update(currentActive, currentPermission,
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), currentRetry)
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) session?.close() else refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        refresh()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            session?.close()
        }
    }
    SideEffect {
        session?.update(active, permissionGranted,
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), retryKey)
    }
    // The scanner may clear its displayed status while inactive. Re-deliver a retained terminal
    // failure on reactivation even when this component's own state has not changed.
    LaunchedEffect(state, active, permissionGranted) { onState(state) }
}

private fun checkPreviewMainThread() {
    check(Looper.myLooper() == Looper.getMainLooper()) { "Camera preview must run on the main thread." }
}

private class AndroidCameraPreviewBackend(
    private val context: Context,
    private val view: PreviewView,
    private val lifecycleOwner: LifecycleOwner
) : CameraPreviewBackend {
    override fun hasPermission(): Boolean {
        checkPreviewMainThread()
        return ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    override fun initialize(completion: (Result<CameraPreviewBinding>) -> Unit) {
        checkPreviewMainThread()
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            // Listener runs only after completion: get() never blocks the UI waiting for CameraX.
            val result = runCatching {
                AndroidCameraPreviewBinding(future.get(), view, lifecycleOwner)
            }
            result.exceptionOrNull()?.let { Log.w("FreshCheckPreview", "Camera initialization failed", it) }
            completion(result)
        }, ContextCompat.getMainExecutor(context))
        // This is a process-wide initialization future. Do not cancel or shut down the provider.
    }
}

private class AndroidCameraPreviewBinding(
    private val provider: ProcessCameraProvider,
    private val view: PreviewView,
    private val lifecycleOwner: LifecycleOwner
) : CameraPreviewBinding {
    private var preview: Preview? = null
    private var camera: Camera? = null
    private var streamObserver: Observer<PreviewView.StreamState>? = null
    private var cameraObserver: Observer<CameraState>? = null
    private var closed = false

    override fun hasBackCamera(): Boolean {
        checkPreviewMainThread()
        return provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
    }

    override fun bind() {
        checkPreviewMainThread()
        check(!closed && preview == null) { "Preview binding already used." }
        val owned = Preview.Builder().build()
        preview = owned
        owned.setSurfaceProvider(view.surfaceProvider)
        camera = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, owned)
    }

    override fun observe(onStreaming: (Boolean) -> Unit, onFailure: (CameraPreviewState.Failed) -> Unit) {
        checkPreviewMainThread()
        check(!closed)
        val boundCamera = checkNotNull(camera)
        val errors = Observer<CameraState> { state ->
            state.error?.let { error ->
                Log.w("FreshCheckPreview", "Camera error ${error.code}", error.cause)
                onFailure(CameraPreviewState.Failed(CameraPreviewFailure.Camera,
                    canRetry = error.type == CameraState.ErrorType.RECOVERABLE))
            }
        }
        cameraObserver = errors
        boundCamera.cameraInfo.cameraState.observe(lifecycleOwner, errors)
        // observe() may synchronously deliver an error and close this binding.
        if (closed) return
        val streaming = Observer<PreviewView.StreamState> { stream ->
            onStreaming(stream == PreviewView.StreamState.STREAMING)
        }
        streamObserver = streaming
        view.previewStreamState.observe(lifecycleOwner, streaming)
    }

    override fun close() {
        checkPreviewMainThread()
        if (closed) return
        closed = true
        // Attempt every cleanup step, even if one fails. Forget references before callbacks fire.
        val previousStream = streamObserver.also { streamObserver = null }
        val previousCameraObserver = cameraObserver.also { cameraObserver = null }
        val previousCamera = camera.also { camera = null }
        val previousPreview = preview.also { preview = null }
        var cleanupFailure: Exception? = null
        fun cleanup(action: () -> Unit) {
            try { action() } catch (failure: Exception) {
                if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure?.addSuppressed(failure)
            }
        }
        cleanup { previousStream?.let { view.previewStreamState.removeObserver(it) } }
        cleanup { previousCameraObserver?.let { previousCamera?.cameraInfo?.cameraState?.removeObserver(it) } }
        cleanup { previousPreview?.setSurfaceProvider(null) }
        cleanup { previousPreview?.let { provider.unbind(it) } }
        cleanupFailure?.let { throw it }
    }
}
