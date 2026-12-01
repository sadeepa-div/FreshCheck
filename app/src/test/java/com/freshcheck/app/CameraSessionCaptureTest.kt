package com.freshcheck.app

import com.freshcheck.app.ui.scan.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Verifies capture rules through the actual lifecycle session, using only synthetic ports. */
class CameraSessionCaptureTest {
    private class Fixture : CameraPreviewBackend, CameraPreviewBinding, CaptureFiles {
        var permission = true
        var allocation: ((Result<File>) -> Unit)? = null
        var completion: ((CameraCaptureFailure?) -> Unit)? = null
        var streaming: (Boolean) -> Unit = {}
        var readiness: (Boolean) -> Unit = {}
        var failure: (CameraPreviewState.Failed) -> Unit = {}
        var binds = 0
        var closes = 0
        var shots = 0
        var deleted = 0
        val request = ScanRequest("session-request", ScanMode.BeforeBuying)
        val controller = CameraCaptureController(this, {}, {})
        val session = CameraPreviewSession(this, {}, controller, {})
        override fun hasPermission() = permission
        override fun initialize(completion: (Result<CameraPreviewBinding>) -> Unit) { completion(Result.success(this)) }
        override fun hasBackCamera() = true
        override fun bind() { binds++ }
        override fun observe(onStreaming: (Boolean) -> Unit, onFailure: (CameraPreviewState.Failed) -> Unit,
            onCaptureReady: (Boolean) -> Unit) {
            streaming = onStreaming; readiness = onCaptureReady; failure = onFailure
        }
        override fun close() { closes++ }
        override fun capture(file: File, completion: (CameraCaptureFailure?) -> Unit) {
            shots++; this.completion = completion
        }
        override fun create(completion: (Result<File>) -> Unit) { allocation = completion }
        override fun delete(file: File, completion: (Result<Unit>) -> Unit) { deleted++; completion(Result.success(Unit)) }
        fun update(active: Boolean = true, granted: Boolean = true, resumed: Boolean = true) =
            session.update(active, granted, resumed, 0, request)
        fun ready() { update(); streaming(true); readiness(true) }
        fun allocate() { allocation!!(Result.success(File("synthetic-session.jpg"))) }
    }

    @Test fun boundAndStreamingAreInsufficientWithoutIndependentCaptureReadiness() {
        val f = Fixture(); f.update()
        assertFalse(f.session.capture())
        f.streaming(true); assertFalse(f.session.capture())
        f.readiness(true); assertTrue(f.session.capture())
        assertTrue(f.controller.state.isCapturing)
        assertEquals(CameraPreviewState.Streaming, f.session.state)
        assertEquals(1, f.binds)
    }

    @Test fun readinessWithoutVisiblePreviewDoesNotEnableCapture() {
        val f = Fixture(); f.update(); f.readiness(true)
        assertFalse(f.controller.state.ready)
        f.streaming(true); assertTrue(f.controller.state.ready)
        f.streaming(false); assertFalse(f.controller.state.ready)
    }

    @Test fun pausePermissionLossAndDeactivationRejectLateSuccessAndReleaseBinding() {
        repeat(3) { reason ->
            val f = Fixture(); f.ready(); f.session.capture(); f.allocate()
            f.update(active = reason != 0, granted = reason != 1, resumed = reason != 2)
            assertEquals(1, f.closes)
            assertEquals(0, f.deleted)
            f.completion!!(null)
            assertEquals(1, f.deleted)
            assertFalse(f.controller.state.hasImage)
            assertFalse(f.controller.state.ready)
        }
    }

    @Test fun permissionIsRecheckedBeforeAllocationHandoffAndAtSuccess() {
        listOf(true, false).forEach { revokeBeforeWrite ->
            val f = Fixture(); f.ready(); f.session.capture()
            if (revokeBeforeWrite) f.permission = false
            f.allocate()
            if (!revokeBeforeWrite) { f.permission = false; f.completion!!(null) }
            assertEquals(if (revokeBeforeWrite) 0 else 1, f.shots)
            assertEquals(1, f.deleted)
            assertFalse(f.controller.state.hasImage)
        }
    }

    @Test fun cameraFailureRevokesCaptureAndCleansAnAlreadyCapturedImage() {
        val f = Fixture(); f.ready(); f.session.capture(); f.allocate(); f.completion!!(null)
        assertTrue(f.controller.state.hasImage)
        f.failure(CameraPreviewState.Failed(CameraPreviewFailure.Camera))
        assertFalse(f.controller.state.ready)
        assertEquals(1, f.deleted)
        assertEquals(1, f.closes)
    }

    @Test fun disposalBeforeFileAllocationNeverInvokesClosedCamera() {
        val f = Fixture(); f.ready(); f.session.capture(); f.session.close(); f.allocate()
        assertEquals(0, f.shots)
        assertEquals(1, f.deleted)
        assertFalse(f.controller.state.ready)
    }

    @Test fun explicitTransferSurvivesSessionDisposalAndKeepsItsOriginalIdentity() {
        val f = Fixture(); f.ready(); f.session.capture(); f.allocate(); f.completion!!(null)
        val image = f.session.takeCapturedImage()!!
        f.session.close()
        assertEquals(0, f.deleted)
        assertEquals(f.request, image.request)
        image.discard()
        assertEquals(1, f.deleted)
    }
}
