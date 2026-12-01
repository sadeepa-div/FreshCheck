package com.freshcheck.app

import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

/** Synthetic contract fixtures only; no inference, image IO, acceptance or persistence. */
class ScannerSubmissionCompatibilityTest {
    private val at = Instant.parse("2026-12-01T06:30:00.123456789Z")
    private val result = AnalysisResult("Synthetic unidentified produce", ProduceCategory.Unknown,
        FreshnessCondition.Uncertain, imageUri = "content://synthetic/registered-placeholder")

    @Test fun allSaveRoutesPreserveTheOriginalInstanceAndExactEventTime() {
        listOf(ScanRequest("before", ScanMode.BeforeBuying),
            ScanRequest("creation", ScanMode.AfterBuying),
            ScanRequest("rescan", ScanMode.AfterBuying, "original-food")).forEach { request ->
            val original = ScanSubmission(request, result, at)
            val selected = providedScanFor(request, request.mode, result, original)
            assertSame(original, selected)
            assertEquals(at, selected!!.scannedAt)
            assertEquals(request, selected.request)
        }
    }

    @Test fun eachChangedRequestFieldRejectsTheOldSubmission() {
        val request = ScanRequest("original", ScanMode.AfterBuying, "food")
        val original = ScanSubmission(request, result, at)
        listOf(request.copy(requestId = "another"), request.copy(mode = ScanMode.BeforeBuying),
            request.copy(rescanFoodId = "another-food"), request.copy(rescanFoodId = null)).forEach {
            assertNull(providedScanFor(it, it.mode, result, original))
        }
    }

    @Test fun inconsistentDisplayedModeCannotRetargetTheOriginalRequest() {
        val request = ScanRequest("original", ScanMode.AfterBuying)
        assertNull(providedScanFor(request, ScanMode.BeforeBuying, result, ScanSubmission(request, result, at)))
    }

    @Test fun changedDisplayedPayloadCannotReplaceOriginalUriOrConfidence() {
        val request = ScanRequest("original", ScanMode.BeforeBuying)
        val original = ScanSubmission(request, result, at)
        listOf(result.copy(imageUri = "content://synthetic/different"), result.copy(confidence = 0.5f),
            result.copy(isDemo = true)).forEach {
            assertNull(providedScanFor(request, request.mode, it, original))
        }
    }

    @Test fun bareResultNeverCreatesASubmissionOrTimestamp() {
        val request = ScanRequest("original", ScanMode.BeforeBuying)
        assertNull(providedScanFor(request, request.mode, result, null))
    }

    @Test fun missingOriginalTimeIsNeverInventedByCompatibilitySelection() {
        val request = ScanRequest("legacy", ScanMode.BeforeBuying)
        val original = ScanSubmission(request, result)
        val selected = providedScanFor(request, request.mode, result, original)
        assertSame(original, selected)
        assertNull(selected!!.scannedAt) // ScannerFlow must keep this display-only.
    }

    @Test fun fullSubmissionNeedsNoSeparatelyReconstructedResult() {
        val request = ScanRequest("original", ScanMode.BeforeBuying)
        val original = ScanSubmission(request, result, at)
        assertSame(original, providedScanFor(request, request.mode, null, original))
    }

    @Test fun selectionDoesNotClearDemoProvenance() {
        val request = ScanRequest("demo-request", ScanMode.AfterBuying)
        val demo = ScanSubmission(request, DemoResults.create(FreshnessCondition.Uncertain))
        assertSame(demo, providedScanFor(request, request.mode, null, demo))
        assertTrue(demo.result.isDemo)
        assertNull(demo.scannedAt)
    }
}
