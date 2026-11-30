package com.freshcheck.app

import com.freshcheck.app.ui.scan.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

class ScannerImageControllerTest {
    private class Prepared(override val info: PreparedImageInfo) : PreparedScanImage {
        override val originalFile = File("synthetic-original")
        var releases = 0
        override fun discard(): CompletableFuture<Unit> { releases++; return CompletableFuture.completedFuture(Unit) }
    }
    private class Work(val input: ImagePreparationInput, val cancelled: AtomicBoolean,
        val done: (Result<PreparedScanImage>) -> Unit)
    private class Fixture : ImagePreparationBackend {
        val request = ScanRequest("image-request", ScanMode.AfterBuying, "food-existing")
        val at = Instant.parse("2026-11-30T10:00:00Z")
        val work = mutableListOf<Work>()
        val owner = Thread.currentThread()
        var tokens = 0
        var cameraDeletes = 0
        val controller = ScannerImageController(this, { check(Thread.currentThread() === owner) }, {},
            Clock.fixed(at, ZoneOffset.UTC), { "ticket-${++tokens}" })
        override fun prepare(input: ImagePreparationInput, cancelled: AtomicBoolean,
            completion: (Result<PreparedScanImage>) -> Unit) { work += Work(input, cancelled, completion) }
        fun open() = controller.update(request, true)
        fun select(): GalleryTicket {
            val ticket = controller.beginPicker()!!
            controller.pickerResult(ticket, "content://synthetic/selected")
            return ticket
        }
        fun succeed(index: Int = work.lastIndex, acquisition: ImageAcquisition = work[index].input.acquisition): Prepared {
            return Prepared(PreparedImageInfo(acquisition, PreparedImageFormat.Png, 50, "synthetic-hash", 6, 4, 6, 4, 1))
                .also { work[index].done(Result.success(it)) }
        }
        fun camera(request: ScanRequest = this.request) = CapturedImage(request, "camera-operation", at.minusSeconds(2),
            File("synthetic-camera.jpg"), object : CaptureFiles {
                override fun create(completion: (Result<File>) -> Unit) = error("Not needed")
                override fun delete(file: File, completion: (Result<Unit>) -> Unit) {
                    cameraDeletes++; completion(Result.success(Unit))
                }
            })
    }

    @Test fun galleryNeedsLogicalScannerButNoCameraPermissionOrCameraState() {
        val f = Fixture()
        assertNull(f.controller.beginPicker())
        f.open()
        assertNotNull(f.controller.beginPicker())
        assertTrue(f.controller.state.pickerOpen)
    }
    @Test fun duplicateLaunchesAndLaunchesDuringPreparationAreRejected() {
        val f = Fixture(); f.open()
        val ticket = f.controller.beginPicker()!!
        repeat(10) { assertNull(f.controller.beginPicker()) }
        f.controller.pickerResult(ticket, "content://synthetic/image")
        assertNull(f.controller.beginPicker())
        assertTrue(f.controller.state.isPreparing)
        assertEquals(1, f.work.size)
    }
    @Test fun nullPickerResultRetainsExistingImageWithoutErrorOrNewWork() {
        val f = Fixture(); f.open(); f.select(); val existing = f.succeed()
        val ticket = f.controller.beginPicker()!!
        f.controller.pickerResult(ticket, null)
        assertSame(existing, f.controller.currentImage())
        assertEquals(0, existing.releases)
        assertNull(f.controller.state.error)
        assertFalse(f.controller.state.pickerOpen)
        assertEquals(1, f.work.size)
    }
    @Test fun selectionPreservesOriginalRequestTokenAndActualResultTime() {
        val f = Fixture(); f.open(); val ticket = f.select()
        val acquisition = f.work.single().input.acquisition
        assertEquals(f.request, acquisition.request)
        assertEquals(ticket.token, acquisition.token)
        assertEquals(f.at, acquisition.acquiredAt)
        assertEquals(AcquisitionSource.Gallery, acquisition.source)
    }
    @Test fun pickerIdentityRoundTripsIncludingNullAndEmptyFoodAssociation() {
        listOf(null, "", "food-id").forEach { food ->
            val ticket = GalleryTicket(ScanRequest("request", ScanMode.AfterBuying, food), "operation")
            assertEquals(ticket, GalleryTicket.restored(ticket.saved()))
        }
    }
    @Test fun restoredPickerDoesNotLaunchAgainAndAcceptsItsOriginalResult() {
        val f = Fixture(); f.open()
        val ticket = GalleryTicket(f.request, "restored-token")
        f.controller.restorePicker(ticket)
        assertNull(f.controller.beginPicker())
        f.controller.pickerResult(ticket, "content://synthetic/image")
        assertEquals("restored-token", f.work.single().input.acquisition.token)
    }
    @Test fun changedRequestModeOrFoodRejectsOldPickerResults() {
        val original = Fixture().request
        listOf(original.copy(requestId = "new"), original.copy(mode = ScanMode.BeforeBuying),
            original.copy(rescanFoodId = "new-food")).forEach { request ->
            val f = Fixture(); f.open(); val ticket = f.controller.beginPicker()!!
            f.controller.update(request, true)
            f.controller.pickerResult(ticket, "content://synthetic/image")
            assertTrue(f.work.isEmpty()); assertNull(f.controller.state.error)
            assertFalse(f.controller.state.pickerOpen)
        }
    }
    @Test fun repeatedCallbackCannotReplaceCurrentImageOrLaunchWorkTwice() {
        val f = Fixture(); f.open(); val ticket = f.select(); val image = f.succeed()
        f.controller.pickerResult(ticket, "content://synthetic/other")
        assertEquals(1, f.work.size); assertSame(image, f.controller.currentImage())
    }
    @Test fun failedNewSelectionKeepsThePreviousImageAndShowsTheReason() {
        val f = Fixture(); f.open(); f.select(); val existing = f.succeed()
        f.select(); f.work.last().done(Result.failure(ImagePreparationException(ImagePreparationError.Unsupported)))
        assertSame(existing, f.controller.currentImage())
        assertEquals(0, existing.releases)
        assertEquals(ImagePreparationError.Unsupported, f.controller.state.error)
    }
    @Test fun successfulReplacementDiscardsPreviousImageExactlyOnce() {
        val f = Fixture(); f.open(); f.select(); val old = f.succeed()
        f.select(); val fresh = f.succeed()
        assertEquals(1, old.releases); assertSame(fresh, f.controller.currentImage())
    }
    @Test fun cancelledPreparationKeepsPreviousImageAndDiscardsLateSuccess() {
        val f = Fixture(); f.open(); f.select(); val old = f.succeed()
        f.select(); f.controller.cancelPreparation()
        assertTrue(f.work.last().cancelled.get())
        val stale = f.succeed()
        assertEquals(1, stale.releases); assertSame(old, f.controller.currentImage())
        assertNull(f.controller.state.error)
    }
    @Test fun staleCompletionCannotClearANewerOperation() {
        val f = Fixture(); f.open(); f.select(); f.controller.cancelPreparation(); f.select()
        val stale = f.succeed(index = 0)
        assertEquals(1, stale.releases)
        assertTrue(f.controller.state.isPreparing)
        val fresh = f.succeed(index = 1)
        assertSame(fresh, f.controller.currentImage())
    }
    @Test fun closedScannerRejectsPickerAndLatePreparedOutput() {
        val f = Fixture(); f.open(); f.select(); f.controller.close()
        val stale = f.succeed()
        assertEquals(1, stale.releases); assertNull(f.controller.beginPicker())
        assertNull(f.controller.currentImage())
    }
    @Test fun transferSurvivesScannerCloseAndLeavesCleanupWithTheRecipient() {
        val f = Fixture(); f.open(); f.select(); val image = f.succeed()
        assertSame(image, f.controller.takePreparedImage()); assertNull(f.controller.takePreparedImage())
        f.controller.close(); assertEquals(0, image.releases)
        image.discard(); assertEquals(1, image.releases)
    }
    @Test fun cameraPreparationPreservesCaptureIdentityAndTime() {
        val f = Fixture(); f.open(); val captured = f.camera()
        assertTrue(f.controller.prepareCamera(captured))
        val acquisition = f.work.single().input.acquisition
        assertEquals(captured.request, acquisition.request)
        assertEquals(captured.operationToken, acquisition.token)
        assertEquals(captured.capturedAt, acquisition.acquiredAt)
        assertEquals(AcquisitionSource.Camera, acquisition.source)
    }
    @Test fun staleCameraInputIsDiscardedWithoutStartingPreparation() {
        val f = Fixture(); f.open()
        assertFalse(f.controller.prepareCamera(f.camera(f.request.copy(requestId = "stale"))))
        assertEquals(1, f.cameraDeletes); assertTrue(f.work.isEmpty())
    }
    @Test fun wrongPreparedIdentityIsNeverPublished() {
        val f = Fixture(); f.open(); f.select()
        val wrong = f.succeed(acquisition = f.work.single().input.acquisition.copy(token = "wrong"))
        assertNull(f.controller.currentImage()); assertEquals(1, wrong.releases)
        assertEquals(ImagePreparationError.Unreadable, f.controller.state.error)
    }
    @Test fun launchFailureAndCancellationDoNotInventImages() {
        val f = Fixture(); f.open(); val ticket = f.controller.beginPicker()!!
        f.controller.pickerFailed(ticket)
        assertEquals(ImagePreparationError.Picker, f.controller.state.error)
        assertFalse(f.controller.state.pickerOpen); assertTrue(f.work.isEmpty())
    }
    @Test fun controlAndCallbacksRejectWrongThread() {
        val f = Fixture(); f.open(); f.select()
        val rejects = java.util.concurrent.atomic.AtomicInteger()
        val worker = Thread {
            try { f.controller.close() } catch (_: IllegalStateException) { rejects.incrementAndGet() }
            try { f.succeed() } catch (_: IllegalStateException) { rejects.incrementAndGet() }
        }
        worker.start(); worker.join()
        assertEquals(2, rejects.get())
    }
}
