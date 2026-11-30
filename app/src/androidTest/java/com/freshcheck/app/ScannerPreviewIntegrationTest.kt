package com.freshcheck.app

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import com.freshcheck.app.ui.theme.FreshCheckTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Synthetic preview/permission only. Never opens a camera or changes real permission/preferences. */
class ScannerPreviewIntegrationTest {
    @get:Rule val compose = createComposeRule()
    private val camera = FakeScannerCameraUi()
    private val gallery = TestGalleryRegistry()
    private var mode by mutableStateOf(ScanMode.BeforeBuying.label)
    private var provided by mutableStateOf<AnalysisResult?>(null)
    private var closed by mutableStateOf(false)
    private var honorClose = true
    private var newRequests = 0
    private var backDispatcher: OnBackPressedDispatcher? = null

    private fun content() {
        compose.setContent {
            val backOwner = LocalOnBackPressedDispatcherOwner.current
            SideEffect { backDispatcher = backOwner?.onBackPressedDispatcher }
            FreshCheckTheme {
                CompositionLocalProvider(LocalScannerCameraUi provides camera,
                    LocalActivityResultRegistryOwner provides object : ActivityResultRegistryOwner {
                        override val activityResultRegistry = gallery
                    }) {
                    if (closed) Text("Synthetic scanner closed") else ScannerFlow(mode, { mode = it },
                        onClose = { if (honorClose) closed = true }, onNutrition = {}, providedResult = provided,
                        onNewRequest = { provided = null; newRequests++ })
                }
            }
        }
    }

    @Test fun streamingPreservesFrameGuidanceAndGalleryButCaptureStaysDisabled() {
        content()
        compose.onNodeWithTag("synthetic-camera-preview").assertExists()
        compose.onNodeWithTag("scanner-preview-frame").assertExists()
        compose.onNodeWithText("Position one item inside the frame").assertExists()
        compose.onNodeWithContentDescription("Capture produce image").assertIsNotEnabled()
        compose.onNodeWithText("Flash off").assertIsNotEnabled()
        compose.onNodeWithText("Gallery").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, gallery.launches); gallery.respond(null) }
        compose.runOnIdle { assertTrue(camera.lastRequest!!.active) }
    }

    @Test fun initializationAndBoundHaveDistinctLoadingLabels() {
        camera.reported = CameraPreviewState.Initializing
        content()
        compose.onNodeWithText("Starting camera…").assertExists()
        compose.onNodeWithContentDescription("Loading camera preview").assertExists()
        compose.runOnIdle { camera.reported = CameraPreviewState.Bound }
        compose.onNodeWithText("Waiting for camera image…").assertExists()
        compose.onNodeWithContentDescription("Capture produce image").assertIsNotEnabled()
        compose.runOnIdle { camera.reported = CameraPreviewState.Streaming }
        compose.onNodeWithContentDescription("Loading camera preview").assertDoesNotExist()
    }

    @Test fun recoverableFailureRetriesOnlyOnAnExplicitClick() {
        camera.reported = CameraPreviewState.Failed(CameraPreviewFailure.Camera)
        content()
        compose.onNodeWithText("Camera preview unavailable").assertExists()
        compose.runOnIdle { assertEquals(0, camera.lastRequest!!.retryKey) }
        compose.onNodeWithText("Retry camera").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, camera.lastRequest!!.retryKey) }
        compose.onNodeWithText("Gallery").performScrollTo().assertIsEnabled()
        compose.onNodeWithContentDescription("Capture produce image").assertIsNotEnabled()
    }

    @Test fun nonRecoverableFailureHasGuidanceWithoutRetry() {
        camera.reported = CameraPreviewState.Failed(CameraPreviewFailure.Camera, canRetry = false)
        content()
        compose.onNodeWithText("Check your device's camera controls", substring = true).assertExists()
        compose.onNodeWithText("Retry camera").assertDoesNotExist()
        compose.onNodeWithText("Gallery").performScrollTo().assertIsEnabled()
    }

    @Test fun unavailableBackCameraCanBeCheckedAgain() {
        camera.reported = CameraPreviewState.Unavailable
        content()
        compose.onNodeWithText("No back camera available").assertExists()
        compose.onNodeWithText("Check camera again").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, camera.lastRequest!!.retryKey) }
    }

    @Test fun denialAndSettingsStatesNeverComposePreviewAndGalleryRemainsAvailable() {
        camera.status = CameraPermissionStatus.NotRequested
        content()
        compose.onNodeWithText("Allow camera").assertExists()
        compose.onNodeWithTag("synthetic-camera-preview").assertDoesNotExist()
        compose.runOnIdle { camera.status = CameraPermissionStatus.Denied }
        compose.onNodeWithText("Try camera permission again").assertExists()
        compose.onNodeWithText("Gallery").performScrollTo().assertIsEnabled()
        compose.runOnIdle { camera.status = CameraPermissionStatus.SettingsRequired }
        compose.onNodeWithText("Open app settings").performScrollTo().assertExists()
        compose.onNodeWithTag("synthetic-camera-preview").assertDoesNotExist()
        compose.runOnIdle { assertTrue(camera.requests.isEmpty()); camera.status = CameraPermissionStatus.Granted }
        compose.onNodeWithText("Position one item inside the frame").assertExists()
        compose.runOnIdle { camera.status = CameraPermissionStatus.SettingsRequired }
        compose.onNodeWithText("Open app settings").performScrollTo().assertExists()
        compose.runOnIdle { assertEquals(0, camera.composedPreviews) }
        compose.onNodeWithText("Retry camera").assertDoesNotExist()
    }

    @Test fun providedResultDeactivatesOutgoingPreviewBeforeItsExitAnimationFinishes() {
        content()
        compose.runOnIdle { assertTrue(camera.lastRequest!!.active) }
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { provided = DemoResults.create(FreshnessCondition.UseSoon) }
        compose.mainClock.advanceTimeBy(48)
        compose.waitForIdle()
        // The false branch still exists during AnimatedContent's exit; it must receive active=false.
        compose.runOnIdle {
            assertFalse(camera.lastRequest!!.active)
            assertFalse(camera.requests.last().active)
        }
        compose.mainClock.autoAdvance = true
        compose.waitUntil(8000) {
            compose.onAllNodesWithText("DEMONSTRATION · SAMPLE DATA").fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnIdle { assertEquals(0, camera.composedPreviews) }
        compose.onNodeWithText("Scan Again").performScrollTo().performClick()
        compose.onNodeWithText("Position one item inside the frame").assertExists()
        compose.runOnIdle { assertEquals(1, newRequests); assertTrue(camera.lastRequest!!.active) }
    }

    @Test fun demoLoadingPausesPreviewAndModeAndScanAgainStillWork() {
        content()
        compose.onNodeWithText("After Buying").performClick()
        compose.runOnIdle { assertEquals(ScanMode.AfterBuying.label, mode) }
        compose.onNodeWithText("Run demo analysis").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(camera.requests.any { !it.active }) }
        compose.waitUntil(8000) {
            compose.onAllNodesWithText("DEMONSTRATION · SAMPLE DATA").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Scan Again").performScrollTo().performClick()
        compose.onNodeWithText("Position one item inside the frame").assertExists()
        compose.runOnIdle { assertTrue(camera.lastRequest!!.active) }
    }

    @Test fun closeAndBackDisposeThePreview() {
        content()
        compose.onNodeWithText("Close").performScrollTo().performClick()
        compose.onNodeWithText("Synthetic scanner closed").assertExists()
        compose.runOnIdle { assertEquals(0, camera.composedPreviews); closed = false }
        compose.onNodeWithText("Position one item inside the frame").assertExists()
        compose.runOnIdle { checkNotNull(backDispatcher).onBackPressed() }
        compose.onNodeWithText("Synthetic scanner closed").assertExists()
        compose.runOnIdle { assertEquals(0, camera.composedPreviews) }
    }

    @Test fun closeDeactivatesPreviewBeforeTheParentRemovesTheScanner() {
        honorClose = false
        content()
        compose.onNodeWithText("Close").performScrollTo().performClick()
        compose.onNodeWithText("Preview is paused").assertExists()
        compose.runOnIdle { assertFalse(camera.lastRequest!!.active); assertFalse(closed) }
    }

    @Test fun reusablePreviewRedeliversUnchangedStatusWhenActivationChanges() {
        val active = mutableStateOf(false)
        val reports = mutableListOf<CameraPreviewState>()
        compose.setContent {
            // Exercise the real composable's notification effect, but never initialize a camera.
            CameraPreview(active = active.value, permissionGranted = false,
                onStateChanged = { reports += it })
        }
        compose.runOnIdle { assertEquals(listOf(CameraPreviewState.Inactive), reports); active.value = true }
        compose.runOnIdle { assertEquals(2, reports.size); active.value = false }
        compose.runOnIdle {
            assertEquals(3, reports.size)
            assertTrue(reports.all { it == CameraPreviewState.Inactive })
        }
    }
}

internal class FakeScannerCameraUi : ScannerCameraUi {
    var status by mutableStateOf(CameraPermissionStatus.Granted)
    var reported by mutableStateOf<CameraPreviewState>(CameraPreviewState.Streaming)
    data class Request(val active: Boolean, val granted: Boolean, val retryKey: Int)
    val requests = mutableListOf<Request>()
    var lastRequest: Request? = null
    var composedPreviews = 0

    @Composable override fun permission() = CameraPermissionHandler(status, false, false, null, {}, {}, {})

    @Composable override fun Preview(active: Boolean, permissionGranted: Boolean, retryKey: Int,
        request: ScanRequest,
        onCaptureStateChanged: (CameraCaptureState) -> Unit,
        onCaptureControlChanged: (CameraCaptureControl?) -> Unit,
        onStateChanged: (CameraPreviewState) -> Unit) {
        val latestCallback by rememberUpdatedState(onStateChanged)
        val next = if (active && permissionGranted) reported else CameraPreviewState.Inactive
        DisposableEffect(Unit) {
            composedPreviews++
            onDispose { composedPreviews-- }
        }
        SideEffect {
            val request = Request(active, permissionGranted, retryKey)
            if (request != lastRequest) { requests += request; lastRequest = request }
        }
        LaunchedEffect(active, permissionGranted, retryKey, next) { latestCallback(next) }
        Box(Modifier.fillMaxSize().background(Color(0xFF10291E)).testTag("synthetic-camera-preview"))
    }
}
