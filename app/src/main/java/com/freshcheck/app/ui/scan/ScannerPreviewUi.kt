package com.freshcheck.app.ui.scan

/** Read the current target stage, not AnimatedContent's retained outgoing content. */
internal fun scannerPreviewActive(stage: String, hasProvidedResult: Boolean, leaving: Boolean): Boolean =
    stage == "scanner" && !hasProvidedResult && !leaving

/** A late presentation callback must not make an inactive/permission-denied scanner look live. */
internal fun scannerPreviewForDisplay(
    active: Boolean,
    permissionGranted: Boolean,
    reported: CameraPreviewState
): CameraPreviewState = if (active && permissionGranted) reported else CameraPreviewState.Inactive

internal data class ScannerPreviewUi(
    val title: String,
    val hint: String,
    val loading: Boolean = false,
    val showIllustration: Boolean = true,
    val message: String? = null,
    val retryLabel: String? = null
)

internal fun scannerPreviewUi(state: CameraPreviewState): ScannerPreviewUi = when (state) {
    CameraPreviewState.Inactive -> ScannerPreviewUi("Live camera preview", "Preview is paused")
    CameraPreviewState.Initializing -> ScannerPreviewUi("Starting camera…", "Preparing the live preview",
        loading = true, showIllustration = false)
    CameraPreviewState.Bound -> ScannerPreviewUi("Waiting for camera image…", "Waiting for the first camera frame",
        loading = true, showIllustration = false)
    CameraPreviewState.Streaming -> ScannerPreviewUi("Position one item inside the frame", "Keep the whole item in view",
        showIllustration = false)
    CameraPreviewState.Unavailable -> ScannerPreviewUi("No back camera available", "Gallery remains available",
        message = "This device has no available back-facing camera. You can check again or continue with Gallery.",
        retryLabel = "Check camera again")
    is CameraPreviewState.Failed -> ScannerPreviewUi("Camera preview unavailable", "Gallery remains available",
        message = when {
            state.reason == CameraPreviewFailure.Cleanup ->
                "The camera could not close correctly. Close and reopen the scanner before trying again."
            !state.canRetry ->
                "Camera access is unavailable. Check your device's camera controls or reopen the scanner. Gallery remains available."
            state.reason == CameraPreviewFailure.Initialization ->
                "The camera could not start. Try again or continue with Gallery."
            state.reason == CameraPreviewFailure.Binding ->
                "The camera could not connect. Try again or continue with Gallery."
            else -> "The camera is busy or temporarily unavailable. Close other camera apps and try again, or use Gallery."
        },
        retryLabel = if (state.canRetry) "Retry camera" else null)
}
