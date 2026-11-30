package com.freshcheck.app.ui.scan

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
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
import java.io.File
import java.util.concurrent.Executors

// Process-owned serial file worker must outlive disposed sessions and their late CameraX callbacks.
private val captureFileWorker = Executors.newSingleThreadExecutor { task ->
    Thread(task, "FreshCheck-capture-files").apply { isDaemon = true }
}

/**
 * Lifecycle-owned Preview + ImageCapture. Permission requests remain with the caller.
 *
 * The caller supplies the current permission grant and whether the scanner is active. This
 * component never requests permission. It also checks Android's grant before initialization/bind.
 * Only RESUMED owners may start a session. Deactivation, pause and disposal release both use cases.
 * Increment [retryKey] for an explicit retry of a retryable failure (or unavailable camera).
 * Ordinary recomposition and retry changes while healthy do not rebind the camera.
 *
 * All callbacks are on main. Preview streaming alone never enables capture. Successful JPEGs stay
 * temporarily owned by the session unless explicitly transferred. No inference/gallery/navigation.
 * Supply size, clipping and overlays using [modifier] and the caller's existing preview slot.
 */
@Composable
fun CameraPreview(
    active: Boolean,
    permissionGranted: Boolean,
    modifier: Modifier = Modifier,
    retryKey: Int = 0,
    lifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current,
    request: ScanRequest? = null,
    onCaptureStateChanged: (CameraCaptureState) -> Unit = {},
    onCaptureControlChanged: (CameraCaptureControl?) -> Unit = {},
    onStateChanged: (CameraPreviewState) -> Unit = {}
) {
    val onState by rememberUpdatedState(onStateChanged)
    val onCaptureState by rememberUpdatedState(onCaptureStateChanged)
    val onControl by rememberUpdatedState(onCaptureControlChanged)
    if (LocalInspectionMode.current) {
        Box(modifier)
        LaunchedEffect(Unit) { onState(CameraPreviewState.Inactive); onCaptureState(CameraCaptureState()) }
        return
    }
    var view by remember { mutableStateOf<PreviewView?>(null) }
    var state by remember { mutableStateOf<CameraPreviewState>(CameraPreviewState.Inactive) }
    var captureState by remember { mutableStateOf(CameraCaptureState()) }
    val currentActive by rememberUpdatedState(active)
    val currentPermission by rememberUpdatedState(permissionGranted)
    val currentRetry by rememberUpdatedState(retryKey)
    val currentRequest by rememberUpdatedState(request)
    val session = remember(view, lifecycleOwner) {
        view?.let {
            val appContext = it.context.applicationContext
            CameraPreviewSession(
                AndroidCameraPreviewBackend(appContext, it, lifecycleOwner),
                ::checkPreviewMainThread,
                CameraCaptureController(
                    TemporaryJpegFiles({ File(appContext.cacheDir, "camera_capture_v1") },
                        captureFileWorker, ContextCompat.getMainExecutor(appContext),
                        onAllocationFailure = { Log.w("FreshCheckCapture", "Temporary photo allocation failed", it) }) { failure ->
                        Log.w("FreshCheckCapture", "Temporary photo cleanup needs attention", failure)
                    }, ::checkPreviewMainThread, { next -> captureState = next })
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
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), currentRetry, currentRequest)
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
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), retryKey, request)
    }
    val control = remember(session, lifecycleOwner) {
        session?.let { owner -> object : CameraCaptureControl {
            private fun refresh() = owner.update(currentActive, currentPermission,
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED), currentRetry, currentRequest)
            override fun capture(): Boolean { refresh(); return owner.capture() }
            override fun cancel() = owner.cancelCapture()
            override fun discard() = owner.discardCapture()
            override fun takeCapturedImage(): CapturedImage? { refresh(); return owner.takeCapturedImage() }
        } }
    }
    DisposableEffect(control) {
        onControl(control)
        onDispose { onControl(null) }
    }
    LaunchedEffect(captureState, active, permissionGranted, request) { onCaptureState(captureState) }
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
    private var imageCapture: ImageCapture? = null
    private var orientation: OrientationEventListener? = null
    private var sensorRotation: Int? = null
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
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG)
            .setTargetRotation(view.display?.rotation ?: Surface.ROTATION_0)
            .build().apply { flashMode = ImageCapture.FLASH_MODE_OFF }
        imageCapture = capture
        owned.setSurfaceProvider(view.surfaceProvider)
        camera = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, owned, capture)
        val listener = object : OrientationEventListener(view.context.applicationContext) {
            override fun onOrientationChanged(degrees: Int) {
                if (!closed && degrees != ORIENTATION_UNKNOWN) {
                    sensorRotation = ImageCapture.snapToSurfaceRotation(degrees)
                    capture.targetRotation = checkNotNull(sensorRotation)
                }
            }
        }
        orientation = listener
        if (listener.canDetectOrientation()) listener.enable()
    }

    override fun observe(onStreaming: (Boolean) -> Unit, onFailure: (CameraPreviewState.Failed) -> Unit,
        onCaptureReady: (Boolean) -> Unit) {
        checkPreviewMainThread()
        check(!closed)
        val boundCamera = checkNotNull(camera)
        val errors = Observer<CameraState> { state ->
            onCaptureReady(state.type == CameraState.Type.OPEN && state.error == null && imageCapture != null)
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

    override fun capture(file: File, completion: (CameraCaptureFailure?) -> Unit) {
        checkPreviewMainThread()
        val capture = imageCapture
        if (closed || capture == null) { completion(CameraCaptureFailure.CameraClosed); return }
        capture.targetRotation = sensorRotation ?: view.display?.rotation ?: Surface.ROTATION_0
        Log.d("FreshCheckCapture", "Requesting CameraX JPEG capture")
        capture.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(),
            ContextCompat.getMainExecutor(view.context), object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    Log.d("FreshCheckCapture", "CameraX JPEG capture completed")
                    completion(null)
                }
                override fun onError(exception: ImageCaptureException) {
                    Log.w("FreshCheckCapture", "Photo capture failed: ${exception.imageCaptureError}", exception)
                    completion(when (exception.imageCaptureError) {
                        ImageCapture.ERROR_FILE_IO -> CameraCaptureFailure.Output
                        ImageCapture.ERROR_CAMERA_CLOSED, ImageCapture.ERROR_INVALID_CAMERA -> CameraCaptureFailure.CameraClosed
                        else -> CameraCaptureFailure.Capture
                    })
                }
            })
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
        val previousCapture = imageCapture.also { imageCapture = null }
        val previousOrientation = orientation.also { orientation = null }
        var cleanupFailure: Exception? = null
        fun cleanup(action: () -> Unit) {
            try { action() } catch (failure: Exception) {
                if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure?.addSuppressed(failure)
            }
        }
        cleanup { previousStream?.let { view.previewStreamState.removeObserver(it) } }
        cleanup { previousCameraObserver?.let { previousCamera?.cameraInfo?.cameraState?.removeObserver(it) } }
        cleanup { previousOrientation?.disable() }
        cleanup { previousPreview?.setSurfaceProvider(null) }
        cleanup { provider.unbind(*listOfNotNull(previousPreview, previousCapture).toTypedArray()) }
        cleanupFailure?.let { throw it }
    }
}
