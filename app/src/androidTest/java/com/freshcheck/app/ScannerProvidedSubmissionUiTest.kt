package com.freshcheck.app

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.freshcheck.app.ai.PredictionResult
import com.freshcheck.app.navigation.UiOperationResult
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import com.freshcheck.app.ui.theme.FreshCheckTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CompletableFuture

/** Synthetic UI callbacks only. No camera, inference, image import or repository is invoked. */
class ScannerProvidedSubmissionUiTest {
    @get:Rule val compose = createComposeRule()
    private val result = AnalysisResult("Synthetic provided produce", ProduceCategory.Unknown,
        FreshnessCondition.Uncertain)
    private val at = Instant.parse("2026-12-01T06:30:00.123456789Z")
    private var request by mutableStateOf(ScanRequest("provided-request", ScanMode.BeforeBuying))
    private var provided by mutableStateOf<ScanSubmission?>(ScanSubmission(request, result, at))
    private var bareResult by mutableStateOf<AnalysisResult?>(null)
    private var visible by mutableStateOf(true)
    private val submitted = mutableListOf<ScanSubmission>()
    private var completion: ((UiOperationResult) -> Unit)? = null
    private val preparation = SyntheticImageBackend()
    private val analysis = object : ScannerAnalysisBackend {
        override fun analyze(image: PreparedScanImage): CompletableFuture<PredictionResult> =
            error("Provided-result tests must not invoke inference")
        override fun close() = Unit
    }

    private fun content() = compose.setContent {
        FreshCheckTheme {
            CompositionLocalProvider(
                LocalScannerCameraUi provides FakeScannerCameraUi(),
                LocalImagePreparationFactory provides { preparation },
                LocalScannerAnalysisFactory provides { analysis }
            ) {
                if (visible) ScannerFlow(request.mode.label, {}, {}, {},
                    request = request, providedResult = bareResult, providedSubmission = provided,
                    onSubmit = { value, done -> submitted += value; completion = done })
                else Text("Synthetic scanner closed")
            }
        }
    }

    @Test fun beforeBuyingTransportsTheOriginalTimestampedSubmissionOnce() {
        val original = provided!!
        content()
        compose.onNodeWithText("Synthetic provided produce").assertExists()
        compose.onNodeWithText("Save scan to history").performScrollTo().performClick()
        compose.onNodeWithText("Save scan to history").performClick()
        compose.runOnIdle {
            assertEquals(1, submitted.size)
            assertSame(original, submitted.single())
            assertEquals(at, submitted.single().scannedAt)
            completion!!(UiOperationResult.Confirmed)
            completion!!(UiOperationResult.Confirmed)
        }
        compose.onNodeWithText("Repository confirmed scan persistence.").assertExists()
    }

    @Test fun bareRealResultRemainsDisplayOnlyWithoutAnInventedTimestamp() {
        provided = null; bareResult = result
        content()
        compose.onNodeWithText("Synthetic provided produce").assertExists()
        compose.onNodeWithText("Save scan to history").performScrollTo().performClick()
        compose.onNodeWithText("The complete original timestamped submission is required. Nothing saved.").assertExists()
        compose.runOnIdle { assertTrue(submitted.isEmpty()) }
    }

    @Test fun suppliedRealSubmissionWithoutTimeCannotInvokeTheCallback() {
        provided = provided!!.copy(scannedAt = null)
        content()
        compose.onNodeWithText("Save scan to history").performScrollTo().performClick()
        compose.onNodeWithText("The complete original timestamped submission is required. Nothing saved.").assertExists()
        compose.runOnIdle { assertTrue(submitted.isEmpty()) }
    }

    @Test fun mismatchedFoodIdentityCannotBeAttachedToTheCurrentRequest() {
        request = ScanRequest("provided-request", ScanMode.AfterBuying, "current-food")
        provided = ScanSubmission(request.copy(rescanFoodId = "different-food"), result, at)
        bareResult = result
        content()
        compose.onNodeWithText("Save rescan").performScrollTo().performClick()
        compose.onNodeWithText("The complete original timestamped submission is required. Nothing saved.").assertExists()
        compose.runOnIdle { assertTrue(submitted.isEmpty()) }
    }

    @Test fun lateCompletionCannotConfirmADifferentRescanOrClearItsBusyState() {
        request = ScanRequest("first-request", ScanMode.AfterBuying, "original-food")
        provided = ScanSubmission(request, result, at)
        content()
        compose.onNodeWithText("Save rescan").performScrollTo().performClick()
        lateinit var oldCompletion: (UiOperationResult) -> Unit
        compose.runOnIdle {
            oldCompletion = completion!!
            request = request.copy(requestId = "second-request", rescanFoodId = "second-food")
            provided = ScanSubmission(request, result, at)
        }
        compose.onNodeWithText("Rescan for food item · second-food").assertExists()
        compose.onNodeWithText("Save rescan").performScrollTo().performClick()
        compose.runOnIdle { oldCompletion(UiOperationResult.Confirmed) }
        compose.onNodeWithText("Repository confirmed scan persistence.").assertDoesNotExist()
        compose.onNodeWithText("Save rescan").performClick()
        compose.runOnIdle {
            assertEquals(2, submitted.size)
            assertEquals("second-food", submitted.last().rescanFoodId)
            assertEquals(at, submitted.last().scannedAt)
            completion!!(UiOperationResult.Failed("Synthetic second-request failure"))
        }
        compose.onNodeWithText("Synthetic second-request failure").assertExists()
    }

    @Test fun disposedScannerIgnoresAnOldCompletion() {
        content()
        compose.onNodeWithText("Save scan to history").performScrollTo().performClick()
        compose.runOnIdle { visible = false }
        compose.onNodeWithText("Synthetic scanner closed").assertExists()
        compose.runOnIdle { completion!!(UiOperationResult.Confirmed) }
        compose.onNodeWithText("Repository confirmed scan persistence.").assertDoesNotExist()
    }
}
