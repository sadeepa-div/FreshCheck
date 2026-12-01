package com.freshcheck.app

import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.freshcheck.app.ai.PredictionResult
import com.freshcheck.app.ui.scan.*
import com.freshcheck.app.ui.theme.FreshCheckTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CompletableFuture

class ScannerAnalysisUiTest {
    @get:Rule val compose = createComposeRule()
    private val picker = TestGalleryRegistry()
    private val camera = FakeScannerCameraUi().apply { status = CameraPermissionStatus.SettingsRequired }
    private val preparation = SyntheticImageBackend()
    private val work = mutableListOf<CompletableFuture<PredictionResult>>()
    private val backend = object : ScannerAnalysisBackend {
        override fun analyze(image: PreparedScanImage) = CompletableFuture<PredictionResult>().also { work += it }
        override fun close() = Unit
    }
    private var request by mutableStateOf(ScanRequest("real-analysis", ScanMode.AfterBuying, "existing-food"))
    private var closed by mutableStateOf(false)
    private var saves = 0
    private fun success() = PredictionResult.fromScores(floatArrayOf(.2f, .7f, .1f), listOf("Fresh", "Use Soon", "Visibly Spoiled"))
    private fun content() = compose.setContent { FreshCheckTheme {
        CompositionLocalProvider(LocalScannerCameraUi provides camera,
            LocalImagePreparationFactory provides { preparation }, LocalScannerAnalysisFactory provides { backend },
            LocalActivityResultRegistryOwner provides object : ActivityResultRegistryOwner {
                override val activityResultRegistry = picker
            }) {
            if (closed) Text("Scanner closed") else ScannerFlow(request.mode.label, {}, { closed = true }, {},
                request = request, onSubmit = { _, _ -> saves++ })
        }
    } }
    private fun start() {
        compose.onNodeWithText("Gallery").performScrollTo().performClick()
        compose.runOnIdle { picker.respond(Uri.parse("content://synthetic/photo")) }
        compose.onNodeWithText("Analyse photo").performScrollTo().performClick()
    }
    @Test fun realLoadingPreventsDuplicatesAndDisplaysUnsavedNonDemoOutput() {
        content(); start()
        compose.onNodeWithText("Analysing photo… No result has been produced yet.").assertExists()
        compose.onNodeWithText("Gallery").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(1, work.size); work.single().complete(success()) }
        compose.onNodeWithText("Unidentified produce").assertExists()
        compose.onNodeWithText("DEMONSTRATION · SAMPLE DATA").assertDoesNotExist()
        compose.onNodeWithText("Rescan for food item · existing-food").assertExists()
        compose.onNodeWithText("Real model inference completed.", substring = true).assertExists()
        compose.onNodeWithText("Save rescan").performScrollTo().performClick()
        compose.onNodeWithText("Managed image persistence integration pending. Nothing saved.").assertExists()
        compose.runOnIdle { assertEquals(0, saves) }
    }
    @Test fun realBeforeBuyingResultCannotUseTheLegacyHistoryCallback() {
        request = ScanRequest("before-analysis", ScanMode.BeforeBuying)
        content(); start()
        compose.runOnIdle { work.single().complete(success()) }
        compose.onNodeWithText("Save scan to history").performScrollTo().performClick()
        compose.onNodeWithText("Managed image persistence integration pending. Nothing saved.").assertExists()
        compose.runOnIdle { assertEquals(0, saves) }
    }
    @Test fun technicalFailureHasRetryAndNeverDisplaysADemoResult() {
        content(); start()
        compose.runOnIdle { work.single().complete(PredictionResult.Failure(PredictionResult.FailureReason.INVALID_INPUT)) }
        compose.onNodeWithText("The photo could not be preprocessed. Try another image.").assertExists()
        compose.onNodeWithText("Retry analysis").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(2, work.size); work[1].complete(success()) }
        compose.onNodeWithText("Unidentified produce").assertExists()
    }
    @Test fun cancellationWaitsForReaderThenDiscardsStaleOutput() {
        content(); start()
        compose.onNodeWithText("Cancel analysis").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(preparation.outputs.single().discarded); work.single().complete(success()) }
        compose.onNodeWithText("Unidentified produce").assertDoesNotExist()
        compose.runOnIdle { assertTrue(preparation.outputs.single().discarded) }
    }
    @Test fun requestChangeAndCloseRejectPendingResults() {
        content(); start()
        compose.runOnIdle { request = request.copy(rescanFoodId = "another-food") }
        compose.onNodeWithText("Close").performScrollTo().performClick()
        compose.runOnIdle { work.single().complete(success()) }
        compose.onNodeWithText("Scanner closed").assertExists()
        compose.runOnIdle { assertTrue(preparation.outputs.single().discarded) }
    }
    @Test fun scanAgainDiscardsResultImageAndRestoresAcquisition() {
        content(); start(); compose.runOnIdle { work.single().complete(success()) }
        compose.onNodeWithText("Scan Again").performScrollTo().performClick()
        compose.onNodeWithText("Gallery").performScrollTo().assertIsEnabled()
        compose.runOnIdle { assertTrue(preparation.outputs.single().discarded) }
    }
}
