package com.freshcheck.app

import com.freshcheck.app.ai.PredictionResult
import com.freshcheck.app.ui.result.FreshnessCondition
import com.freshcheck.app.ui.result.ProduceCategory
import com.freshcheck.app.ui.scan.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

class ScannerAnalysisTest {
    private val request = ScanRequest("analysis", ScanMode.AfterBuying, "original-food")
    private val time = Instant.parse("2026-11-30T10:00:00Z")
    private fun success() = PredictionResult.fromScores(floatArrayOf(.1f, .2f, .7f),
        listOf("Fresh", "Use Soon", "Visibly Spoiled")) as PredictionResult.Success
    private inner class Image(source: AcquisitionSource = AcquisitionSource.Camera,
        identity: ScanRequest = request, token: String = "capture-token") : PreparedScanImage {
        override val info = PreparedImageInfo(ImageAcquisition(identity, token, source, time),
            PreparedImageFormat.Jpeg, 100, "test-hash", 640, 480, 640, 480, 6)
        override val originalFile = File("synthetic-test-image")
        var releases = 0
        override fun discard() = CompletableFuture.completedFuture(Unit).also { releases++ }
    }
    private class Backend : ScannerAnalysisBackend {
        val work = mutableListOf<CompletableFuture<PredictionResult>>()
        var closed = false
        override fun analyze(image: PreparedScanImage) = CompletableFuture<PredictionResult>().also { work += it }
        override fun close() { closed = true }
    }
    private fun controller(backend: Backend) = ScannerAnalysisController(backend, Executor { it.run() }, {}, {})
        .also { it.update(request, true) }

    @Test fun bothSourcesPreserveIdentityAndTimeWithoutInventingSemanticClaims() {
        AcquisitionSource.entries.forEach { source ->
            val backend = Backend(); val owner = controller(backend); val image = Image(source)
            owner.analyze(image); assertTrue(owner.state.busy)
            backend.work.single().complete(success())
            val result = owner.state.completed!!
            assertEquals(request, result.request); assertEquals(time, result.scannedAt)
            assertEquals(image.info.acquisition, owner.state.info!!.acquisition)
            assertFalse(result.result.isDemo); assertNull(result.result.produceId)
            assertEquals(ProduceCategory.Unknown, result.result.category)
            assertEquals(FreshnessCondition.Uncertain, result.result.condition)
            assertNull(result.result.confidence); assertNull(result.result.guidance); assertNull(result.result.imageUri)
            assertEquals(0, image.releases); owner.close(); assertEquals(1, image.releases)
        }
    }
    @Test fun duplicateAnalysisDoesNotStartAnotherInference() {
        val backend = Backend(); val owner = controller(backend); val first = Image(); val duplicate = Image(token = "second")
        assertTrue(owner.analyze(first)); assertFalse(owner.analyze(duplicate))
        assertFalse(owner.analyze(first)) // A duplicate reference must not release an active reader's image.
        assertEquals(1, backend.work.size); assertEquals(1, duplicate.releases); assertEquals(0, first.releases)
    }
    @Test fun cancellationDefersDeletionUntilTheReaderHasFinished() {
        val backend = Backend(); val owner = controller(backend); val image = Image()
        owner.analyze(image); owner.reset()
        assertEquals(0, image.releases); assertFalse(owner.state.busy)
        backend.work.single().complete(success())
        assertEquals(1, image.releases); assertNull(owner.state.completed)
    }
    @Test fun staleCompletionCannotReplaceOrClearANewerAnalysis() {
        val backend = Backend(); val owner = controller(backend); val first = Image(); val second = Image(token = "new")
        owner.analyze(first); owner.reset(); owner.analyze(second)
        backend.work[0].complete(success())
        assertTrue(owner.state.busy); assertEquals(1, first.releases)
        backend.work[1].complete(success())
        assertEquals("new", owner.state.info!!.acquisition.token); assertSame(second, owner.currentImage())
    }
    @Test fun requestChangesAndDisposalRejectLateOutput() {
        val backend = Backend(); val owner = controller(backend); val image = Image()
        owner.analyze(image); owner.update(request.copy(rescanFoodId = "different"), true); owner.close()
        assertTrue(backend.closed); assertEquals(0, image.releases)
        backend.work.single().complete(success())
        assertEquals(1, image.releases); assertNull(owner.state.completed)
    }
    @Test fun wrongIdentityIsDisposedWithoutRunningTheModel() {
        val backend = Backend(); val owner = controller(backend); val image = Image(identity = request.copy(mode = ScanMode.BeforeBuying))
        assertFalse(owner.analyze(image)); assertTrue(backend.work.isEmpty()); assertEquals(1, image.releases)
    }
    @Test fun technicalFailuresAndExceptionsNeverBecomePredictionsAndAllowRetry() {
        val backend = Backend(); val owner = controller(backend); val image = Image()
        owner.analyze(image)
        backend.work[0].complete(PredictionResult.Failure(PredictionResult.FailureReason.MODEL_LOADING_FAILED))
        assertNotNull(owner.state.error); assertNull(owner.state.completed); assertNull(owner.state.prediction)
        assertTrue(owner.retry()); assertFalse(owner.retry())
        backend.work[1].completeExceptionally(IllegalStateException("synthetic failure"))
        assertNotNull(owner.state.error); assertNull(owner.state.completed)
        owner.reset(); assertEquals(1, image.releases)
    }
    @Test fun importPinSurvivesResetAndCloseUntilReaderStops() {
        val backend = Backend(); val owner = controller(backend); val image = Image()
        owner.analyze(image); backend.work.single().complete(success())
        val reader = owner.retainForPersistence(owner.state.completed!!)!!
        assertSame(image.originalFile, reader.originalFile)
        assertSame(image.info, reader.info)
        owner.reset(); owner.close()
        assertEquals(0, image.releases)
        reader.close(); reader.close()
        assertEquals(1, image.releases)
    }
    @Test fun pinsRejectBusyStaleAndNonExactResults() {
        val backend = Backend(); val owner = controller(backend); val image = Image()
        owner.analyze(image)
        assertNull(owner.retainForPersistence(realSubmission(image.info, success())))
        backend.work.single().complete(success())
        val original = owner.state.completed!!
        assertNull(owner.retainForPersistence(original.copy(scannedAt = time.plusSeconds(1))))
        assertNull(owner.retainForPersistence(original.copy(request = request.copy(requestId = "other"))))
        assertNull(owner.retainForPersistence(original.copy(result = original.result.copy(isDemo = true))))
        assertNull(owner.retainForPersistence(original.copy(result = original.result.copy(imageUri = "borrowed"))))
        owner.close(); assertNull(owner.retainForPersistence(original))
    }
    @Test fun everyReaderMustStopBeforeDisposal() {
        val backend = Backend(); val owner = controller(backend); val image = Image()
        owner.analyze(image); backend.work.single().complete(success())
        val first = owner.retainForPersistence(owner.state.completed!!)!!
        val second = owner.retainForPersistence(owner.state.completed!!)!!
        owner.update(request.copy(requestId = "next"), true)
        first.close(); assertEquals(0, image.releases)
        second.close(); assertEquals(1, image.releases)
    }
    @Test fun releasingReaderDoesNotDisposeImageStillOwnedByScanner() {
        val backend = Backend(); val owner = controller(backend); val image = Image()
        owner.analyze(image); backend.work.single().complete(success())
        owner.retainForPersistence(owner.state.completed!!)!!.close()
        assertEquals(0, image.releases); assertSame(image, owner.currentImage())
        owner.reset(); assertEquals(1, image.releases)
    }
    @Test fun deferredDisposalFailureIsReportedAfterReaderStops() {
        val image = object : PreparedScanImage {
            override val info = Image().info
            override val originalFile = File("synthetic-failing-disposal")
            override fun discard() = CompletableFuture<Unit>().also {
                it.completeExceptionally(java.io.IOException("synthetic failure"))
            }
        }
        val backend = Backend(); val owner = controller(backend)
        owner.analyze(image); backend.work.single().complete(success())
        val reader = owner.retainForPersistence(owner.state.completed!!)!!
        owner.reset(); assertFalse(owner.state.cleanupPending)
        reader.close(); assertTrue(owner.state.cleanupPending)
    }
    @Test fun successfulRetryKeepsTheOriginalAcquisitionInstant() {
        val backend = Backend(); val owner = controller(backend); val image = Image(AcquisitionSource.Gallery)
        owner.analyze(image)
        backend.work[0].complete(PredictionResult.Failure(PredictionResult.FailureReason.INFERENCE_FAILED))
        assertTrue(owner.retry()); backend.work[1].complete(success())
        assertEquals(time, owner.state.completed!!.scannedAt)
        assertTrue(predictionDetails(owner.state.prediction!!).contains("not yet validated"))
    }
}
