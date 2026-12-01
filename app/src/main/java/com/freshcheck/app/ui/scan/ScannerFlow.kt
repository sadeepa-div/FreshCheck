package com.freshcheck.app.ui.scan

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.tooling.preview.Preview
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.theme.FreshCheckTheme
import kotlinx.coroutines.delay
import com.freshcheck.app.navigation.UiOperationResult
import com.freshcheck.app.integration.rememberUiCompletionGate
import com.freshcheck.app.integration.LocalScannerPersistence
import com.freshcheck.app.integration.ScannerSavePhase

/**
 * Real acquisition and explicit model analysis, with a separately labelled demo.
 * Keep ScanScreen and AnalysisResultScreen stateless for real state and asynchronous callbacks.
 */
@Composable
fun ScannerFlow(modeLabel: String, onMode: (String) -> Unit, onClose: () -> Unit, onNutrition: () -> Unit,
    onHome: () -> Unit = onClose,
    request: ScanRequest = ScanRequest("demo-request", ScanMode.entries.firstOrNull { it.label == modeLabel } ?: ScanMode.BeforeBuying),
    providedResult: AnalysisResult? = null,
    onNutritionForProduce: (String?) -> Unit = { onNutrition() },
    onNewRequest: () -> Unit = {},
    onSubmit: (ScanSubmission, (UiOperationResult) -> Unit) -> Unit = { _, done -> done(UiOperationResult.Failed("Scan persistence integration pending. Nothing saved.")) },
    providedSubmission: ScanSubmission? = null) {
    val mode = ScanMode.entries.firstOrNull { it.label == modeLabel } ?: ScanMode.BeforeBuying
    val cameraUi = LocalScannerCameraUi.current
    val cameraPermission = cameraUi.permission()
    var stage by rememberSaveable { mutableStateOf("scanner") }
    var leaving by remember { mutableStateOf(false) }
    var previewState by remember { mutableStateOf<CameraPreviewState>(CameraPreviewState.Inactive) }
    var previewRetryKey by remember { mutableIntStateOf(0) }
    var captureState by remember(request) { mutableStateOf(CameraCaptureState()) }
    var captureControl by remember { mutableStateOf<CameraCaptureControl?>(null) }
    val externalSubmission = providedScanFor(request, mode, providedResult, providedSubmission)
    val externalResult = externalSubmission?.result ?: providedResult
    val currentRequest by rememberUpdatedState(request)
    val currentMode by rememberUpdatedState(mode)
    val scannerActive = scannerPreviewActive(stage, externalResult != null, leaving)
    val images = rememberScannerImages(request, scannerActive)
    val analysis = images.analysisState
    val localSubmission = analysis.completed?.takeIf { it.request == request }
    val persistence = LocalScannerPersistence.current
    val persistenceStates = persistence?.states?.collectAsState()?.value.orEmpty()
    val managedSave = persistenceStates[request.requestId]?.takeIf { it.original.request == request }
    val managedPhase = managedSave?.phase ?: ScannerSavePhase.Idle
    var retainedDiagnostics by rememberSaveable(request) { mutableStateOf<String?>(null) }
    SideEffect { analysis.prediction?.let { retainedDiagnostics = predictionDetails(it) } }
    val previewActive = scannerActive && localSubmission == null && !analysis.busy &&
        !images.state.pickerOpen && !images.state.isPreparing
    val currentScannerActive by rememberUpdatedState(scannerActive)
    val permissionGranted = cameraPermission.status == CameraPermissionStatus.Granted
    val currentPreviewAllowed by rememberUpdatedState(previewActive && permissionGranted)
    val displayPreview = scannerPreviewForDisplay(previewActive, permissionGranted, previewState)
    // A disposed/revoked camera may no longer deliver its final capture-state callback.
    // Its stale busy flag must not block Gallery after the visible camera state is inactive.
    val displayCapture = if (previewActive && permissionGranted) captureState else CameraCaptureState()
    val closeScanner = {
        persistence?.cancel(request)
        images.controller.update(request, false)
        images.analysis.update(request, false)
        captureControl?.cancel(); leaving = true; onClose()
    }
    var conditionName by rememberSaveable { mutableStateOf(FreshnessCondition.Fresh.name) }
    var message by rememberSaveable(request) { mutableStateOf<String?>(null) }
    val condition = FreshnessCondition.valueOf(conditionName)
    // Only the complete original supplied submission can cross the legacy callback boundary.
    // A bare result is display-only; never invent a real timestamp or reconstruct its request.
    val submission = localSubmission ?: externalSubmission
    val displayed = when {
        submission != null -> ScannerDisplayedResult(submission.result, submission.request, submission,
            if (localSubmission != null) analysis.prediction?.let(::predictionDetails) else retainedDiagnostics,
            localSubmission != null)
        externalResult != null -> ScannerDisplayedResult(externalResult, request)
        stage == "result" -> ScannerDisplayedResult(DemoResults.create(condition), request)
        else -> null
    }
    val completions = key(request) { rememberUiCompletionGate() }
    var saving by remember(request) { mutableStateOf(false) }
    // Cancellation on exit prevents stale completion after closing; rotation safely restarts demo preparation.
    LaunchedEffect(stage) {
        if (stage == "loading") { delay(1400); stage = "result" }
    }
    LaunchedEffect(previewActive, permissionGranted) {
        if (!previewActive || !permissionGranted) previewState = CameraPreviewState.Inactive
    }
    BackHandler {
        if (message != null) message = null
        else if (analysis.busy || localSubmission != null) { persistence?.cancel(request); images.analysis.reset() }
        else if (stage != "scanner") stage = "scanner"
        else closeScanner()
    }
    AnimatedContent(displayed, label = "Scanner result") { shown ->
        if (shown != null) Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            val result = shown.result
            val shownSubmission = shown.submission
            AnalysisResultScreen(result, shown.request.mode, ResultActions(
                onScanAgain = {
                    if (shown.request == currentRequest) {
                        persistence?.cancel(shown.request)
                        images.analysis.reset(); previewState = CameraPreviewState.Inactive; stage = "scanner"; onNewRequest()
                    }
                },
                onHome = {
                    if (shown.request == currentRequest) {
                        persistence?.cancel(shown.request); images.analysis.update(request, false); onHome()
                    }
                },
                onSave = {
                    if (shown.request != currentRequest || shown.request.mode != currentMode)
                        message = "This scan request is stale. Nothing saved."
                    else if (result.isDemo) message = "Inventory integration pending. This sample has not been saved."
                    else if (managedSave != null) message = managedSave.message
                    else if (shown.local) {
                        if (persistence == null || shownSubmission == null)
                            message = "Managed image persistence integration pending. Nothing saved."
                        else persistence.save(shownSubmission) { images.analysis.retainForPersistence(shownSubmission) }
                    }
                    else if (shownSubmission?.scannedAt == null)
                        message = "The complete original timestamped submission is required. Nothing saved."
                    else if (!saving) {
                        saving = true
                        onSubmit(shownSubmission, completions.once { outcome ->
                            if (currentRequest == shownSubmission.request && currentMode == shownSubmission.request.mode) {
                                saving = false
                                message = when (outcome) {
                                    UiOperationResult.Confirmed -> "Repository confirmed scan persistence."
                                    is UiOperationResult.Failed -> outcome.message
                                }
                            }
                        })
                    }
                },
                onNutrition = {
                    if (shown.request == currentRequest) {
                        persistence?.cancel(shown.request); onNutritionForProduce(result.produceId)
                    }
                },
                onReminder = { message = "Reminder integration pending. No reminder has been scheduled." }
            ), rescanFoodId = shown.request.rescanFoodId,
                modelOutput = shown.details,
                saveEnabled = !saving && managedPhase == ScannerSavePhase.Idle,
                saveStatus = managedSave?.let { "${it.phase.name}: ${it.message}" } ?: if (!result.isDemo && persistence != null) {
                    if (shown.request.mode == ScanMode.AfterBuying && shown.request.rescanFoodId == null)
                        "New food saving pending · explicit food details form required."
                    else "Not saved · Save imports the original photo and waits for Room confirmation."
                } else null,
                onInspectSave = if (managedSave != null && managedPhase != ScannerSavePhase.Preparing &&
                    managedPhase != ScannerSavePhase.Saving) ({ persistence?.inspect(shown.request.requestId); Unit }) else null,
                image = { uri ->
                    if (shown.local) Box(Modifier.fillMaxWidth().height(190.dp)) { images.analysisPreview.invoke(this) }
                    else com.freshcheck.app.ui.components.ProduceImage(uri, "Produce scan image",
                        Modifier.fillMaxWidth().height(190.dp))
                })
        } else ScanScreen(mode, {
            persistence?.cancel(request)
            images.controller.update(request, false); images.analysis.update(request, false); captureControl?.cancel(); onMode(it.label)
        },
            ScannerUiState(cameraReady = displayPreview == CameraPreviewState.Streaming,
                isAnalyzing = stage == "loading" || analysis.busy, previewState = displayPreview,
                analysisBusy = analysis.busy,
                error = if (images.state.image == null) analysis.error else null,
                capture = displayCapture,
                imagePreparation = images.state.copy(image = images.state.image ?: analysis.info?.takeIf { !analysis.busy },
                    cleanupPending = images.state.cleanupPending || analysis.cleanupPending)),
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
                    persistence?.cancel(request)
                    images.controller.cancelPreparation(); images.controller.discard(); images.analysis.reset(); captureControl?.discard()
                }, onCancelPreparation = { images.controller.cancelPreparation() },
                onAnalyze = {
                    images.analysis.update(request, scannerActive)
                    val image = images.controller.takePreparedImage()
                    if (image != null) images.analysis.analyze(image) else images.analysis.retry()
                }, onCancelAnalysis = { persistence?.cancel(request); images.analysis.reset() }),
            condition, { conditionName = it.name },
            onDemo = {
                images.controller.update(request, false); images.analysis.update(request, false); captureControl?.cancel()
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
            }, preparedImage = if (images.state.image != null) images.preview else images.analysisPreview)
    }
    message?.let {
        AlertDialog(onDismissRequest = { message = null }, title = { Text("Scan status") },
            text = { Text(it) }, confirmButton = { TextButton({ message = null }) { Text("Got it") } })
    }
}

private data class ScannerDisplayedResult(
    val result: AnalysisResult,
    val request: ScanRequest,
    val submission: ScanSubmission? = null,
    val details: String? = null,
    val local: Boolean = false
)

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
