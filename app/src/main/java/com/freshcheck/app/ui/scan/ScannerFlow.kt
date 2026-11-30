package com.freshcheck.app.ui.scan

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.theme.FreshCheckTheme
import kotlinx.coroutines.delay
import com.freshcheck.app.navigation.UiOperationResult

/**
 * Real temporary photo capture with a separately labelled demo. No capture triggers analysis.
 * Keep ScanScreen and AnalysisResultScreen stateless for real state and asynchronous callbacks.
 */
@Composable
fun ScannerFlow(modeLabel: String, onMode: (String) -> Unit, onClose: () -> Unit, onNutrition: () -> Unit,
    onHome: () -> Unit = onClose,
    request: ScanRequest = ScanRequest("demo-request", ScanMode.entries.firstOrNull { it.label == modeLabel } ?: ScanMode.BeforeBuying),
    providedResult: AnalysisResult? = null,
    onNutritionForProduce: (String?) -> Unit = { onNutrition() },
    onNewRequest: () -> Unit = {},
    onSubmit: (ScanSubmission, (UiOperationResult) -> Unit) -> Unit = { _, done -> done(UiOperationResult.Failed("Scan persistence integration pending. Nothing saved.")) }) {
    val mode = ScanMode.entries.firstOrNull { it.label == modeLabel } ?: ScanMode.BeforeBuying
    val cameraUi = LocalScannerCameraUi.current
    val cameraPermission = cameraUi.permission()
    var stage by rememberSaveable { mutableStateOf("scanner") }
    var leaving by remember { mutableStateOf(false) }
    var previewState by remember { mutableStateOf<CameraPreviewState>(CameraPreviewState.Inactive) }
    var previewRetryKey by remember { mutableIntStateOf(0) }
    var captureState by remember(request) { mutableStateOf(CameraCaptureState()) }
    var captureControl by remember { mutableStateOf<CameraCaptureControl?>(null) }
    val scannerActive = scannerPreviewActive(stage, providedResult != null, leaving)
    val images = rememberScannerImages(request, scannerActive)
    val previewActive = scannerActive && !images.state.pickerOpen && !images.state.isPreparing
    val currentScannerActive by rememberUpdatedState(scannerActive)
    val permissionGranted = cameraPermission.status == CameraPermissionStatus.Granted
    val currentPreviewAllowed by rememberUpdatedState(previewActive && permissionGranted)
    val displayPreview = scannerPreviewForDisplay(previewActive, permissionGranted, previewState)
    // A disposed/revoked camera may no longer deliver its final capture-state callback.
    // Its stale busy flag must not block Gallery after the visible camera state is inactive.
    val displayCapture = if (previewActive && permissionGranted) captureState else CameraCaptureState()
    val closeScanner = {
        images.controller.update(request, false)
        captureControl?.cancel(); leaving = true; onClose()
    }
    var conditionName by rememberSaveable { mutableStateOf(FreshnessCondition.Fresh.name) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    val condition = FreshnessCondition.valueOf(conditionName)
    val result = providedResult ?: DemoResults.create(condition)
    val submission = ScanSubmission(request.copy(mode = mode), result)
    var saving by remember { mutableStateOf(false) }
    // Cancellation on exit prevents stale completion after closing; rotation safely restarts demo preparation.
    LaunchedEffect(stage) {
        if (stage == "loading") { delay(1400); stage = "result" }
    }
    LaunchedEffect(previewActive, permissionGranted) {
        if (!previewActive || !permissionGranted) previewState = CameraPreviewState.Inactive
    }
    BackHandler {
        if (message != null) message = null
        else if (stage != "scanner") stage = "scanner"
        else closeScanner()
    }
    AnimatedContent(providedResult != null || stage == "result", label = "Demo analysis result") { showResult ->
        if (showResult) Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            AnalysisResultScreen(result, mode, ResultActions(
                onScanAgain = { previewState = CameraPreviewState.Inactive; stage = "scanner"; onNewRequest() }, onHome = onHome,
                onSave = {
                    if (result.isDemo) message = "Inventory integration pending. This sample has not been saved."
                    else if (!saving) {
                        saving = true
                        onSubmit(submission) { outcome ->
                            saving = false
                            message = when (outcome) {
                                UiOperationResult.Confirmed -> "Repository confirmed scan persistence."
                                is UiOperationResult.Failed -> outcome.message
                            }
                        }
                    }
                },
                onNutrition = { onNutritionForProduce(result.produceId) },
                onReminder = { message = "Reminder integration pending. No reminder has been scheduled." }
            ), rescanFoodId = submission.rescanFoodId)
        } else ScanScreen(mode, {
            images.controller.update(request, false); captureControl?.cancel(); onMode(it.label)
        },
            ScannerUiState(cameraReady = displayPreview == CameraPreviewState.Streaming,
                isAnalyzing = stage == "loading", previewState = displayPreview,
                capture = displayCapture,
                imagePreparation = images.state),
            ScannerActions({
                if (!images.state.pickerOpen && !images.state.isPreparing) captureControl?.capture()
                Unit
            }, {
                if (!displayCapture.isCapturing) images.launchGallery()
            }, closeScanner,
                onRetryPreview = {
                    previewState = CameraPreviewState.Initializing
                    previewRetryKey++
                }, onCancelCapture = { captureControl?.cancel() },
                onDiscardCapture = {
                    images.controller.cancelPreparation(); images.controller.discard(); captureControl?.discard()
                }, onCancelPreparation = { images.controller.cancelPreparation() }),
            condition, { conditionName = it.name },
            onDemo = {
                images.controller.update(request, false); captureControl?.cancel()
                previewState = CameraPreviewState.Inactive; stage = "loading"
            },
            permissionContent = { CameraPermissionPanel(cameraPermission, enabled = stage != "loading") },
            preview = {
                if (permissionGranted) cameraUi.Preview(previewActive, permissionGranted, previewRetryKey,
                    request, onCaptureStateChanged = { next ->
                        captureState = next
                        if (next.hasImage && currentScannerActive) {
                            images.controller.update(request, currentScannerActive)
                            captureControl?.takeCapturedImage()?.let(images.controller::prepareCamera)
                        }
                    },
                    onCaptureControlChanged = { captureControl = it }) { next ->
                    previewState = if (currentPreviewAllowed) next else CameraPreviewState.Inactive
                }
            }, preparedImage = images.preview)
    }
    message?.let {
        AlertDialog(onDismissRequest = { message = null }, title = { Text("Coming soon") },
            text = { Text(it) }, confirmButton = { TextButton({ message = null }) { Text("Got it") } })
    }
}

/** Internal UI boundary for deterministic Compose tests; production always delegates camera ownership. */
internal interface ScannerCameraUi {
    @Composable fun permission(): CameraPermissionHandler
    @Composable fun Preview(active: Boolean, permissionGranted: Boolean, retryKey: Int,
        request: ScanRequest,
        onCaptureStateChanged: (CameraCaptureState) -> Unit,
        onCaptureControlChanged: (CameraCaptureControl?) -> Unit,
        onStateChanged: (CameraPreviewState) -> Unit)
}

internal val LocalScannerCameraUi = staticCompositionLocalOf<ScannerCameraUi> { AndroidScannerCameraUi }

private object AndroidScannerCameraUi : ScannerCameraUi {
    @Composable override fun permission() = rememberCameraPermissionHandler()
    @Composable override fun Preview(active: Boolean, permissionGranted: Boolean, retryKey: Int,
        request: ScanRequest,
        onCaptureStateChanged: (CameraCaptureState) -> Unit,
        onCaptureControlChanged: (CameraCaptureControl?) -> Unit,
        onStateChanged: (CameraPreviewState) -> Unit) {
        CameraPreview(active, permissionGranted, Modifier.fillMaxSize(), retryKey, request = request,
            onCaptureStateChanged = onCaptureStateChanged, onCaptureControlChanged = onCaptureControlChanged,
            onStateChanged = onStateChanged)
    }
}
@Preview(name = "Scanner · small portrait", widthDp = 320, heightDp = 720)
@Composable
private fun ScannerPreview() {
    FreshCheckTheme {
        ScanScreen(ScanMode.BeforeBuying, {}, ScannerUiState(), ScannerActions({}, {}, {}),
            FreshnessCondition.Fresh, {}, {})
    }
}
