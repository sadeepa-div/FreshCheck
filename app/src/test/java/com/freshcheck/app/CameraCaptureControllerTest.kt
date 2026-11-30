package com.freshcheck.app

import com.freshcheck.app.ui.scan.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** Synthetic capture callbacks only: no camera, Android runtime, inference or production image. */
class CameraCaptureControllerTest {
    private class Files : CaptureFiles {
        val allocations = mutableListOf<(Result<File>) -> Unit>()
        val deleted = mutableListOf<File>()
        val deletions = mutableListOf<(Result<Unit>) -> Unit>()
        var deferDeletion = false
        override fun create(completion: (Result<File>) -> Unit) { allocations += completion }
        override fun delete(file: File, completion: (Result<Unit>) -> Unit) {
            deleted += file
            if (deferDeletion) deletions += completion else completion(Result.success(Unit))
        }
        fun allocated(index: Int = allocations.lastIndex): File = File("synthetic-$index.jpg").also {
            allocations[index](Result.success(it))
        }
    }

    private class Fixture {
        val files = Files()
        val at = Instant.parse("2026-11-30T08:00:00Z")
        val request = ScanRequest("real-request", ScanMode.AfterBuying, "existing-food")
        val states = mutableListOf<CameraCaptureState>()
        val completions = mutableListOf<(CameraCaptureFailure?) -> Unit>()
        val owner = Thread.currentThread()
        var valid = true
        var token = 0
        var starts = 0
        val capture = CameraCaptureController(files, { check(Thread.currentThread() === owner) },
            states::add, Clock.fixed(at, ZoneOffset.UTC), { "operation-${++token}" })
        fun ready(request: ScanRequest = this.request, active: Boolean = true, ready: Boolean = true) {
            capture.update(request, active, ready)
        }
        fun click(): Boolean = capture.capture(isValid = { valid }) { _, done -> starts++; completions += done }
        fun success(): File {
            ready(); assertTrue(click())
            return files.allocated().also { completions.last()(null) }
        }
    }

    @Test fun readinessAndEligibilityAreRequiredIndependentlyOfBusyState() {
        val f = Fixture()
        assertFalse(f.click())
        f.ready(ready = false); assertFalse(f.click())
        f.ready(active = false); assertFalse(f.click())
        f.ready(); assertTrue(f.click())
        assertTrue(f.capture.state.ready)
        assertTrue(f.capture.state.isCapturing)
    }

    @Test fun repeatedClicksDuringAllocationAndCameraWriteStartOnlyOneOperation() {
        val f = Fixture(); f.ready()
        assertTrue(f.click())
        repeat(20) { assertFalse(f.click()) }
        assertEquals(1, f.files.allocations.size)
        f.files.allocated()
        repeat(20) { assertFalse(f.click()) }
        assertEquals(1, f.starts)
    }

    @Test fun allocationFailureDoesNotStartCameraAndAllowsAnExplicitRetry() {
        val f = Fixture(); f.ready(); f.click()
        f.files.allocations.single()(Result.failure(java.io.IOException("Synthetic no space")))
        assertEquals(CameraCaptureFailure.Output, f.capture.state.failure)
        assertFalse(f.capture.state.isCapturing)
        assertEquals(0, f.starts)
        assertTrue(f.click())
    }

    @Test fun failedCameraWriteDeletesItsOwnOutputAndDoesNotCreateAnImage() {
        val f = Fixture(); f.ready(); f.click(); val file = f.files.allocated()
        f.completions.single()(CameraCaptureFailure.Capture)
        assertEquals(listOf(file), f.files.deleted)
        assertEquals(CameraCaptureFailure.Capture, f.capture.state.failure)
        assertFalse(f.capture.state.hasImage)
        assertFalse(f.capture.state.isCapturing)
    }

    @Test fun synchronousSecurityExceptionIsReportedAndOutputIsCleaned() {
        val f = Fixture(); f.ready()
        f.capture.capture { _, _ -> throw SecurityException("Synthetic revoked permission") }
        val file = f.files.allocated()
        assertEquals(CameraCaptureFailure.Permission, f.capture.state.failure)
        assertEquals(listOf(file), f.files.deleted)
    }

    @Test fun successRetainsExactRequestTokenAndTimeUntilExplicitTransfer() {
        val f = Fixture(); val file = f.success()
        assertTrue(f.capture.state.hasImage)
        assertTrue(f.files.deleted.isEmpty())
        val transferred = f.capture.takeCapturedImage()!!
        assertEquals(f.request, transferred.request)
        assertEquals("operation-1", transferred.operationToken)
        assertEquals(f.at, transferred.capturedAt)
        assertEquals(file, transferred.file)
        assertNull(f.capture.takeCapturedImage())
        f.capture.close()
        assertTrue(f.files.deleted.isEmpty())
        val deletion = transferred.discard()
        assertSame(deletion, transferred.discard())
        assertEquals(listOf(file), f.files.deleted)
        assertTrue(deletion.isDone)
    }

    @Test fun repeatedSuccessCannotDeleteRetainedOrTransferredOutput() {
        val f = Fixture(); f.success()
        f.completions.single()(null)
        val image = f.capture.takeCapturedImage()!!
        f.completions.single()(CameraCaptureFailure.Capture)
        assertTrue(f.files.deleted.isEmpty())
        image.discard()
        assertEquals(1, f.files.deleted.size)
    }

    @Test fun replacementCaptureDiscardsThePreviousRetainedPhoto() {
        val f = Fixture(); val previous = f.success()
        assertTrue(f.click())
        assertEquals(listOf(previous), f.files.deleted)
        assertFalse(f.capture.state.hasImage)
        assertTrue(f.capture.state.isCapturing)
    }

    @Test fun discardAndRepeatedCloseDeleteRetainedPhotoOnce() {
        val f = Fixture(); val file = f.success()
        f.capture.discard(); f.capture.discard(); f.capture.close(); f.capture.close()
        assertEquals(listOf(file), f.files.deleted)
        assertFalse(f.capture.state.ready)
    }

    @Test fun cancelBeforeAllocationCleansLateFileWithoutCallingCamera() {
        val f = Fixture(); f.ready(); f.click(); f.capture.cancel()
        assertTrue(f.files.deleted.isEmpty())
        val file = f.files.allocated()
        assertEquals(listOf(file), f.files.deleted)
        assertEquals(0, f.starts)
        assertFalse(f.capture.state.hasImage)
    }

    @Test fun cancellationWaitsForWriterBeforeDeletingAndRejectsLateSuccess() {
        val f = Fixture(); f.ready(); f.click(); val file = f.files.allocated()
        f.capture.cancel()
        assertTrue(f.files.deleted.isEmpty()) // CameraX can still write this path.
        f.completions.single()(null)
        assertEquals(listOf(file), f.files.deleted)
        assertFalse(f.capture.state.hasImage)
    }

    @Test fun disposedOwnerStillCleansAFailedLateCapture() {
        val f = Fixture(); f.ready(); f.click(); val file = f.files.allocated()
        f.capture.close(); f.completions.single()(CameraCaptureFailure.CameraClosed)
        assertEquals(listOf(file), f.files.deleted)
        assertFalse(f.click())
    }

    @Test fun staleCompletionCannotClearNewOperationOrReportItsError() {
        val f = Fixture(); f.ready(); f.click(); val old = f.files.allocated()
        f.capture.cancel(); assertTrue(f.click()); val fresh = f.files.allocated()
        f.completions[0](CameraCaptureFailure.Capture)
        assertTrue(f.capture.state.isCapturing)
        assertNull(f.capture.state.failure)
        assertEquals(listOf(old), f.files.deleted)
        f.completions[1](null)
        assertEquals(fresh, f.capture.takeCapturedImage()!!.file)
    }

    @Test fun everyRequestIdentityChangeRejectsTheOldImage() {
        val requests = listOf(
            ScanRequest("replacement", ScanMode.AfterBuying, "existing-food"),
            ScanRequest("real-request", ScanMode.BeforeBuying, "existing-food"),
            ScanRequest("real-request", ScanMode.AfterBuying, "different-food"))
        requests.forEach { next ->
            val f = Fixture(); f.ready(); f.click(); val old = f.files.allocated()
            f.ready(request = next); f.completions.single()(null)
            assertFalse(f.capture.state.hasImage)
            assertEquals(listOf(old), f.files.deleted)
        }
    }

    @Test fun permissionValidationRunsAfterAllocationAndBeforeAcceptingSuccess() {
        listOf(true, false).forEach { beforeWrite ->
            val f = Fixture(); f.ready(); f.click()
            if (beforeWrite) f.valid = false
            val file = f.files.allocated()
            if (!beforeWrite) { f.valid = false; f.completions.single()(null) }
            assertEquals(if (beforeWrite) 0 else 1, f.starts)
            assertFalse(f.capture.state.hasImage)
            assertFalse(f.capture.state.ready)
            assertEquals(listOf(file), f.files.deleted)
        }
    }

    @Test fun inactiveOwnerDiscardsCompletedImageAndRejectsTransfer() {
        val f = Fixture(); val file = f.success()
        f.ready(active = false)
        assertNull(f.capture.takeCapturedImage())
        assertEquals(listOf(file), f.files.deleted)
    }

    @Test fun lateCleanupFailureIsVisibleWithoutClearingNewBusyState() {
        val f = Fixture(); f.files.deferDeletion = true
        f.success(); f.click()
        f.files.deletions.single()(Result.failure(java.io.IOException("Synthetic deletion failure")))
        assertTrue(f.capture.state.cleanupPending)
        assertTrue(f.capture.state.isCapturing)
    }

    @Test fun callbackAndControlMethodsEnforceTheOwnerThread() {
        val f = Fixture(); f.ready(); f.click()
        val rejected = java.util.concurrent.atomic.AtomicInteger()
        val thread = Thread {
            try { f.capture.cancel() } catch (_: IllegalStateException) { rejected.incrementAndGet() }
            try { f.files.allocated() } catch (_: IllegalStateException) { rejected.incrementAndGet() }
        }
        thread.start(); thread.join()
        assertEquals(2, rejected.get())
        assertTrue(f.capture.state.isCapturing)
    }
}
