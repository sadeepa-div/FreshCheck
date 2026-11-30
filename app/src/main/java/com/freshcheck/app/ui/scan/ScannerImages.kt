package com.freshcheck.app.ui.scan

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import java.util.UUID
import java.util.concurrent.Executors

// Late copy/decode callbacks and cleanup must outlive Activity/configuration changes.
private val imageWorker = Executors.newSingleThreadExecutor { task ->
    Thread(task, "FreshCheck-image-preparation").apply { isDaemon = true }
}

internal val LocalImagePreparationFactory = staticCompositionLocalOf<(Context) -> ImagePreparationBackend> {
    { context -> AndroidImagePreparation(context.applicationContext, imageWorker, ContextCompat.getMainExecutor(context)) }
}

private fun checkImageMain() {
    check(Looper.myLooper() == Looper.getMainLooper()) { "Image state must be accessed on main." }
}

/** Retains one logical scanner image across configuration changes; never retains an Activity. */
internal class ScannerImagesOwner : ViewModel() {
    var state by mutableStateOf(ImagePreparationState())
        private set
    var analysisState by mutableStateOf(ScannerAnalysisState())
        private set
    lateinit var analysis: ScannerAnalysisController
        private set
    private var session: String? = null
    private var controller: ScannerImageController? = null
    fun open(id: String, request: ScanRequest, backend: () -> ImagePreparationBackend,
        analysisBackend: () -> ScannerAnalysisBackend, main: java.util.concurrent.Executor): ScannerImageController {
        checkImageMain()
        if (session != id || controller == null) {
            controller?.close()
            if (::analysis.isInitialized) analysis.close()
            session = id
            state = ImagePreparationState()
            analysisState = ScannerAnalysisState()
            analysis = ScannerAnalysisController(analysisBackend(), main, ::checkImageMain,
                { analysisState = it }).also { it.update(request, true) }
            controller = ScannerImageController(backend(), ::checkImageMain, { state = it }).also { it.update(request, true) }
        }
        return checkNotNull(controller)
    }
    fun end(id: String) {
        checkImageMain()
        if (session == id) { controller?.close(); analysis.close(); controller = null; session = null }
    }
    override fun onCleared() { controller?.close(); if (::analysis.isInitialized) analysis.close(); controller = null }
}

internal data class ScannerImagesUi(
    val state: ImagePreparationState,
    val controller: ScannerImageController,
    val launchGallery: () -> Unit,
    val preview: @Composable BoxScope.() -> Unit,
    val analysis: ScannerAnalysisController,
    val analysisState: ScannerAnalysisState,
    val analysisPreview: @Composable BoxScope.() -> Unit
)

private fun Context.imageActivity(): ComponentActivity {
    var current = this
    while (current is ContextWrapper) {
        if (current is ComponentActivity) return current
        val next = current.baseContext
        if (next === current) break
        current = next
    }
    error("Scanner image selection requires a ComponentActivity")
}

@Composable
internal fun rememberScannerImages(request: ScanRequest, active: Boolean): ScannerImagesUi {
    val context = LocalContext.current
    val app = context.applicationContext
    val activity = context.imageActivity()
    val backend = LocalImagePreparationFactory.current
    val analysisBackend = LocalScannerAnalysisFactory.current
    val owner = remember(activity) { ViewModelProvider(activity)[ScannerImagesOwner::class.java] }
    val sessionId = rememberSaveable { UUID.randomUUID().toString() }
    val controller = remember(owner, sessionId) { owner.open(sessionId, request, { backend(app) },
        { analysisBackend(app) }, ContextCompat.getMainExecutor(app)) }
    // Only small identity fields survive process recreation, never bitmap or image bytes.
    var pendingTicket by rememberSaveable { mutableStateOf<List<String>?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val ticket = pendingTicket?.let(GalleryTicket::restored)
        pendingTicket = null
        if (ticket != null) {
            controller.update(request, active)
            controller.restorePicker(ticket)
            controller.pickerResult(ticket, uri?.toString())
        }
    }
    SideEffect {
        controller.update(request, active)
        owner.analysis.update(request, active)
        controller.restorePicker(pendingTicket?.let(GalleryTicket::restored))
    }
    DisposableEffect(owner, sessionId, activity) {
        onDispose { if (!activity.isChangingConfigurations) owner.end(sessionId) }
    }
    val state = owner.state.copy(pickerOpen = pendingTicket != null || owner.state.pickerOpen)
    val bitmap = (controller.currentImage() as? PreparedBitmapImage)?.bitmapOrNull()
    val analyzedBitmap = (owner.analysis.currentImage() as? PreparedBitmapImage)?.bitmapOrNull()
    return ScannerImagesUi(state, controller, launchGallery = {
        controller.update(request, active)
        val ticket = controller.beginPicker()
        if (ticket != null) {
            pendingTicket = ticket.saved()
            try { launcher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            catch (_: Exception) { pendingTicket = null; controller.pickerFailed(ticket) }
        }
    }, preview = {
        bitmap?.let { Image(it.asImageBitmap(), "Selected photo, orientation corrected",
            Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }, analysis = owner.analysis, analysisState = owner.analysisState, analysisPreview = {
        analyzedBitmap?.let { Image(it.asImageBitmap(), "Analysed photo, orientation corrected",
            Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    })
}
