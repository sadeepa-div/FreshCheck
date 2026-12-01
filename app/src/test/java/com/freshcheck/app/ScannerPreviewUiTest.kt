package com.freshcheck.app

import com.freshcheck.app.ui.scan.*
import org.junit.Assert.*
import org.junit.Test

class ScannerPreviewUiTest {
    @Test fun onlyTheCurrentScannerStageMayActivatePreview() {
        assertTrue(scannerPreviewActive("scanner", hasProvidedResult = false, leaving = false))
        for (stage in listOf("loading", "result", "unknown")) {
            assertFalse(scannerPreviewActive(stage, hasProvidedResult = false, leaving = false))
        }
    }

    @Test fun suppliedResultDeactivatesRetainedOutgoingScanner() {
        assertFalse(scannerPreviewActive("scanner", hasProvidedResult = true, leaving = false))
    }

    @Test fun closingWinsEvenBeforeTheNavigationCallbackRemovesTheScanner() {
        assertFalse(scannerPreviewActive("scanner", hasProvidedResult = false, leaving = true))
    }

    @Test fun lateStreamingAndErrorReportsAreMaskedWithoutPermissionOrAnActiveStage() {
        for (report in listOf(CameraPreviewState.Streaming, CameraPreviewState.Failed(CameraPreviewFailure.Camera))) {
            assertEquals(CameraPreviewState.Inactive, scannerPreviewForDisplay(false, true, report))
            assertEquals(CameraPreviewState.Inactive, scannerPreviewForDisplay(true, false, report))
        }
    }

    @Test fun eligibleScannerPreservesTheReportedState() {
        for (report in listOf(CameraPreviewState.Bound, CameraPreviewState.Streaming,
            CameraPreviewState.Unavailable, CameraPreviewState.Failed(CameraPreviewFailure.Binding))) {
            assertEquals(report, scannerPreviewForDisplay(true, true, report))
        }
    }

    @Test fun initializationAndBindingShowLoadingWithoutAnIllustrationOrRetry() {
        for (state in listOf(CameraPreviewState.Initializing, CameraPreviewState.Bound)) {
            val ui = scannerPreviewUi(state)
            assertTrue(ui.loading)
            assertFalse(ui.showIllustration)
            assertNull(ui.retryLabel)
        }
        assertNotEquals(scannerPreviewUi(CameraPreviewState.Initializing).title,
            scannerPreviewUi(CameraPreviewState.Bound).title)
    }

    @Test fun streamingShowsPositioningGuidanceWithoutLoadingOrThePlaceholder() {
        val ui = scannerPreviewUi(CameraPreviewState.Streaming)
        assertFalse(ui.loading)
        assertFalse(ui.showIllustration)
        assertNull(ui.message)
        assertNull(ui.retryLabel)
        assertTrue(ui.title.contains("inside the frame"))
    }

    @Test fun inactiveIsPausedRatherThanClaimingAnUnimplementedPreview() {
        val ui = scannerPreviewUi(CameraPreviewState.Inactive)
        assertTrue(ui.showIllustration)
        assertFalse(ui.loading)
        assertNull(ui.retryLabel)
        assertTrue(ui.hint.contains("paused"))
    }

    @Test fun eachFailureReasonHasAnExplanation() {
        CameraPreviewFailure.entries.forEach { reason ->
            val ui = scannerPreviewUi(CameraPreviewState.Failed(reason, canRetry = false))
            assertFalse(ui.message.isNullOrBlank())
            assertFalse(ui.loading)
            assertTrue(ui.showIllustration)
        }
    }

    @Test fun onlyRecoverableFailuresOfferRetry() {
        assertEquals("Retry camera", scannerPreviewUi(CameraPreviewState.Failed(CameraPreviewFailure.Camera)).retryLabel)
        assertNull(scannerPreviewUi(CameraPreviewState.Failed(CameraPreviewFailure.Camera, canRetry = false)).retryLabel)
        val cleanup = scannerPreviewUi(CameraPreviewState.Failed(CameraPreviewFailure.Cleanup, canRetry = false))
        assertNull(cleanup.retryLabel)
        assertTrue(cleanup.message!!.contains("Close and reopen"))
    }

    @Test fun unavailableBackCameraOffersAnExplicitCheckAndGalleryFallback() {
        val ui = scannerPreviewUi(CameraPreviewState.Unavailable)
        assertEquals("Check camera again", ui.retryLabel)
        assertTrue(ui.message!!.contains("Gallery"))
        assertFalse(ui.loading)
    }
}
