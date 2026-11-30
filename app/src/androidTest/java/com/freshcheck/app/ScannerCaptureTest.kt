package com.freshcheck.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistryOwner
import com.freshcheck.app.ui.scan.*
import com.freshcheck.app.ui.theme.FreshCheckTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Real controller + synthetic file/camera ports. Never opens Webcam0 or changes permission. */
class ScannerCaptureTest {
    @get:Rule val compose = createComposeRule()

    private class Camera : ScannerCameraUi, CaptureFiles {
        var permission by mutableStateOf(CameraPermissionStatus.Granted)
        var ready by mutableStateOf(true)
        var captureState by mutableStateOf(CameraCaptureState())
        var active = false
        val allocations = mutableListOf<(Result<File>) -> Unit>()
        val callbacks = mutableListOf<(CameraCaptureFailure?) -> Unit>()
        val deleted = mutableListOf<File>()
        val controller = CameraCaptureController(this, {}, { captureState = it })
        val control = object : CameraCaptureControl {
            override fun capture() = controller.capture { _, done -> callbacks += done }
            override fun cancel() = controller.cancel()
            override fun discard() = controller.discard()
            override fun takeCapturedImage() = controller.takeCapturedImage()
        }
        override fun create(completion: (Result<File>) -> Unit) { allocations += completion }
        override fun delete(file: File, completion: (Result<Unit>) -> Unit) {
            deleted += file; completion(Result.success(Unit))
        }
        fun allocated(index: Int = allocations.lastIndex) = File("synthetic-compose-$index.jpg").also {
            allocations[index](Result.success(it))
        }
        @Composable override fun permission() = CameraPermissionHandler(permission, false, false, null, {}, {}, {})
        @Composable override fun Preview(active: Boolean, permissionGranted: Boolean, retryKey: Int,
            request: ScanRequest, onCaptureStateChanged: (CameraCaptureState) -> Unit,
            onCaptureControlChanged: (CameraCaptureControl?) -> Unit,
            onStateChanged: (CameraPreviewState) -> Unit) {
            val captureCallback by rememberUpdatedState(onCaptureStateChanged)
            val controlCallback by rememberUpdatedState(onCaptureControlChanged)
            val previewCallback by rememberUpdatedState(onStateChanged)
            val readyForCapture = ready // Observe snapshot state in composition, not only SideEffect.
            SideEffect {
                this.active = active
                controller.update(request, active && permissionGranted, readyForCapture)
            }
            DisposableEffect(Unit) {
                controlCallback(control)
                onDispose { controller.update(null, false, false); controlCallback(null) }
            }
            LaunchedEffect(captureState) { captureCallback(captureState) }
            LaunchedEffect(active) { previewCallback(if (active) CameraPreviewState.Streaming else CameraPreviewState.Inactive) }
            Box(Modifier.fillMaxSize())
        }
    }

    private val camera = Camera()
    private val gallery = TestGalleryRegistry()
    private val preparation = SyntheticImageBackend()
    private var request by mutableStateOf(ScanRequest("capture-request", ScanMode.AfterBuying, "existing-food"))
    private var closed by mutableStateOf(false)
    private fun content() {
        compose.setContent { FreshCheckTheme {
            CompositionLocalProvider(LocalScannerCameraUi provides camera,
                LocalImagePreparationFactory provides { preparation },
                LocalActivityResultRegistryOwner provides object : ActivityResultRegistryOwner {
                    override val activityResultRegistry = gallery
                }) {
                if (!closed) ScannerFlow(request.mode.label, { request = request.copy(mode = ScanMode.entries.first { mode -> mode.label == it }) },
                    onClose = { closed = true }, onNutrition = {}, request = request)
            }
        } }
    }
    private fun shutter() = compose.onNodeWithTag("scanner-capture").performScrollTo()

    @Test fun streamingAloneDoesNotEnableCaptureAndFlashAlwaysStaysDisabled() {
        camera.ready = false; content()
        shutter().assertIsNotEnabled()
        compose.onNodeWithText("Gallery").assertIsEnabled()
        compose.runOnIdle { camera.ready = true }
        shutter().assertIsEnabled()
        compose.onNodeWithText("Flash off").assertIsNotEnabled()
    }

    @Test fun captureStaysInScannerPreventsDuplicatesAndNeverShowsAnAnalysis() {
        content(); shutter().performClick()
        shutter().assertIsNotEnabled().performClick()
        compose.onNodeWithText("Capturing photo… Keep the camera steady.").assertExists()
        compose.runOnIdle {
            assertEquals(1, camera.allocations.size)
            assertTrue(camera.active)
            camera.allocated(); camera.callbacks.single()(null)
        }
        compose.onNodeWithText("Photo captured and prepared. AI analysis is not connected yet.").assertExists()
        compose.onNodeWithText("DEMONSTRATION · SAMPLE DATA").assertDoesNotExist()
        compose.onNodeWithText("Flash off").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(camera.deleted.isEmpty()) }
        compose.onNodeWithText("Discard photo").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, camera.deleted.size) }
    }

    @Test fun captureFailureShowsActionableFeedbackAndReenablesShutter() {
        content(); shutter().performClick()
        compose.runOnIdle { camera.allocated(); camera.callbacks.single()(CameraCaptureFailure.Output) }
        compose.onNodeWithText(CameraCaptureFailure.Output.message).assertExists()
        shutter().assertIsEnabled()
        compose.runOnIdle { assertEquals(1, camera.deleted.size) }
    }

    @Test fun successAndFailureFeedbackStayVisibleAtTheShutterScrollPosition() {
        content(); shutter().performClick()
        compose.runOnIdle { camera.allocated(); camera.callbacks[0](null) }
        compose.onNodeWithTag("scanner-camera-feedback")
            .assertTextEquals("Photo captured · Not analyzed").assertIsDisplayed()
        shutter().performClick()
        compose.runOnIdle { camera.allocated(); camera.callbacks[1](CameraCaptureFailure.Output) }
        compose.onNodeWithTag("scanner-camera-feedback")
            .assertTextEquals("Photo capture failed · See details below").assertIsDisplayed()
    }

    @Test fun cancelAndLateOldCallbackCannotFinishANewerCapture() {
        content(); shutter().performClick()
        compose.runOnIdle { camera.allocated() }
        compose.onNodeWithText("Cancel capture").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(camera.deleted.isEmpty()) }
        shutter().performClick()
        compose.runOnIdle { camera.allocated(); camera.callbacks[0](null) }
        shutter().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(1, camera.deleted.size); camera.callbacks[1](null) }
        compose.onNodeWithText("Discard photo").assertExists()
    }

    @Test fun changedRequestRejectsPendingOutputAndCloseDiscardsRetainedPhoto() {
        content(); shutter().performClick()
        compose.runOnIdle { camera.allocated(); request = request.copy(rescanFoodId = "different-food") }
        compose.runOnIdle { camera.callbacks[0](null) }
        compose.onNodeWithText("Discard photo").assertDoesNotExist()
        shutter().performClick()
        compose.runOnIdle { camera.allocated(); camera.callbacks[1](null) }
        compose.onNodeWithText("Close").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(closed); assertEquals(2, camera.deleted.size) }
    }

    @Test fun revokedPermissionRejectsLateSuccessAndGalleryStaysIndependent() {
        content(); shutter().performClick()
        compose.runOnIdle { camera.allocated(); camera.permission = CameraPermissionStatus.SettingsRequired }
        compose.runOnIdle { camera.callbacks.single()(null) }
        shutter().assertIsNotEnabled()
        compose.onNodeWithText("Gallery").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, gallery.launches); gallery.respond(null)
            assertEquals(1, camera.deleted.size)
        }
    }
}
