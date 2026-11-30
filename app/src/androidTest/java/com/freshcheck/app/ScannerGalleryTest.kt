package com.freshcheck.app

import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import com.freshcheck.app.ui.scan.*
import com.freshcheck.app.ui.theme.FreshCheckTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Synthetic picker/camera/decoder boundaries; no user images, permissions or system dialogs. */
class ScannerGalleryTest {
    @get:Rule val compose = createComposeRule()
    private val restoration = StateRestorationTester(compose)
    private val gallery = TestGalleryRegistry()
    private val camera = FakeScannerCameraUi().apply { status = CameraPermissionStatus.SettingsRequired }
    private val backend = SyntheticImageBackend()
    private var request by mutableStateOf(ScanRequest("gallery-request", ScanMode.AfterBuying, "rescan-food"))
    private var closed by mutableStateOf(false)
    private val uri = Uri.parse("content://synthetic-selected/photo")
    private fun content() {
        restoration.setContent { FreshCheckTheme {
            CompositionLocalProvider(LocalScannerCameraUi provides camera,
                LocalImagePreparationFactory provides { backend },
                LocalActivityResultRegistryOwner provides object : ActivityResultRegistryOwner {
                    override val activityResultRegistry = gallery
                }) {
                if (closed) Text("Synthetic scanner closed") else ScannerFlow(request.mode.label,
                    { label -> request = request.copy(mode = ScanMode.entries.first { it.label == label }) },
                    onClose = { closed = true }, onNutrition = {}, request = request)
            }
        } }
    }
    private fun select() {
        compose.onNodeWithText("Gallery").performScrollTo().performClick()
        compose.runOnIdle { gallery.respond(uri) }
    }
    private fun ready() = compose.onNodeWithText("Gallery photo prepared. AI analysis is not connected yet.")

    @Test fun galleryWorksWithoutCameraPermissionAndLaunchesOneImageOnly() {
        content(); select()
        ready().assertExists()
        compose.runOnIdle {
            assertEquals(1, gallery.launches)
            assertEquals(ActivityResultContracts.PickVisualMedia.ImageOnly, gallery.input!!.mediaType)
            assertEquals(request, backend.work.single().input.acquisition.request)
            assertEquals(AcquisitionSource.Gallery, backend.work.single().input.acquisition.source)
        }
        compose.onNodeWithText("Flash off").assertIsNotEnabled()
    }
    @Test fun cancellationKeepsThePreviousPhotoAndDoesNotCreateAnotherPreparation() {
        content(); select(); ready().assertExists()
        compose.onNodeWithText("Gallery").performScrollTo().performClick()
        compose.runOnIdle { gallery.respond(null) }
        ready().assertExists()
        compose.runOnIdle {
            assertEquals(1, backend.work.size)
            assertFalse(backend.outputs.single().discarded)
        }
    }
    @Test fun duplicatePickerClicksAreRejected() {
        content()
        compose.onNodeWithText("Gallery").performScrollTo().performClick()
        compose.onNodeWithText("Gallery").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(1, gallery.launches); gallery.respond(null) }
        compose.onNodeWithText("Gallery").assertIsEnabled()
    }
    @Test fun cameraPauseForPickerDoesNotInvalidateItsSelection() {
        camera.status = CameraPermissionStatus.Granted
        content()
        compose.runOnIdle { assertTrue(camera.lastRequest!!.active) }
        compose.onNodeWithText("Gallery").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(camera.lastRequest!!.active); gallery.respond(uri) }
        ready().assertExists()
        compose.runOnIdle { assertEquals(1, backend.work.size) }
    }
    @Test fun cameraPermissionLossWhilePickerIsOpenDoesNotBlockGallery() {
        camera.status = CameraPermissionStatus.Granted
        content()
        compose.onNodeWithText("Gallery").performScrollTo().performClick()
        compose.runOnIdle { camera.status = CameraPermissionStatus.SettingsRequired }
        compose.runOnIdle { gallery.respond(uri) }
        ready().assertExists()
    }
    @Test fun changedRequestRejectsTheOldSelectionWithoutErrorOrPreparation() {
        content()
        compose.onNodeWithText("Gallery").performScrollTo().performClick()
        compose.runOnIdle { request = request.copy(requestId = "replacement-request") }
        compose.runOnIdle { gallery.respond(uri) }
        ready().assertDoesNotExist()
        compose.runOnIdle { assertTrue(backend.work.isEmpty()) }
    }
    @Test fun outstandingPickerIdentityRestoresWithoutLaunchingTwice() {
        content()
        compose.onNodeWithText("Gallery").performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(1, gallery.launches); gallery.respond(uri) }
        ready().assertExists()
        compose.runOnIdle { assertEquals(request, backend.work.single().input.acquisition.request) }
    }
    @Test fun invalidReplacementPreservesThePreviouslyPreparedImage() {
        backend.automatic = false; content(); select()
        compose.onNodeWithText("Preparing photo… No AI analysis is running.").assertExists()
        compose.runOnIdle { backend.succeed() }
        ready().assertExists()
        select()
        compose.runOnIdle { backend.fail(ImagePreparationError.Unsupported) }
        compose.onNodeWithText(ImagePreparationError.Unsupported.message).assertExists()
        ready().assertExists()
        compose.runOnIdle { assertFalse(backend.outputs.single().discarded) }
    }
    @Test fun cancelPreparationRejectsLateOutputAndDoesNotClearANewerOperation() {
        backend.automatic = false; content(); select()
        compose.onNodeWithText("Cancel preparation").performScrollTo().performClick()
        select()
        compose.runOnIdle { backend.succeed(0) }
        compose.onNodeWithText("Preparing photo… No AI analysis is running.").assertExists()
        compose.runOnIdle { assertTrue(backend.outputs.single().discarded); backend.succeed(1) }
        ready().assertExists()
    }
    @Test fun closeAndDiscardReleasePreparedOwnership() {
        content(); select()
        compose.onNodeWithText("Discard photo").performScrollTo().performClick()
        ready().assertDoesNotExist()
        compose.runOnIdle { assertTrue(backend.outputs[0].discarded) }
        select()
        compose.onNodeWithText("Close").performScrollTo().performClick()
        compose.onNodeWithText("Synthetic scanner closed").assertExists()
        compose.runOnIdle { assertTrue(backend.outputs[1].discarded) }
    }
    @Test fun failedPickerLaunchHasFeedbackAndCanBeRetried() {
        gallery.failToLaunch = true; content()
        compose.onNodeWithText("Gallery").performScrollTo().performClick()
        compose.onNodeWithText(ImagePreparationError.Picker.message).assertExists()
        compose.onNodeWithText("Gallery").assertIsEnabled()
        compose.runOnIdle { assertTrue(backend.work.isEmpty()) }
    }
}
