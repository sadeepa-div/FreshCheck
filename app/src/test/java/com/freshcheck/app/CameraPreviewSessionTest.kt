package com.freshcheck.app

import com.freshcheck.app.ui.scan.CameraPreviewBackend
import com.freshcheck.app.ui.scan.CameraPreviewBinding
import com.freshcheck.app.ui.scan.CameraPreviewFailure
import com.freshcheck.app.ui.scan.CameraPreviewSession
import com.freshcheck.app.ui.scan.CameraPreviewState
import org.junit.Assert.*
import org.junit.Test

/** Synthetic sessions only: no Android runtime, permission changes, camera or production storage. */
class CameraPreviewSessionTest {
    private class Backend : CameraPreviewBackend {
        var permission = true
        var initializeFailure: Exception? = null
        val completions = mutableListOf<(Result<CameraPreviewBinding>) -> Unit>()
        override fun hasPermission() = permission
        override fun initialize(completion: (Result<CameraPreviewBinding>) -> Unit) {
            initializeFailure?.let { throw it }
            completions += completion
        }
        fun ready(binding: Binding = Binding(), index: Int = completions.lastIndex): Binding {
            completions[index](Result.success(binding))
            return binding
        }
        fun fail(index: Int = completions.lastIndex) {
            completions[index](Result.failure(IllegalStateException("Synthetic provider failure")))
        }
    }

    private class Binding : CameraPreviewBinding {
        var available = true
        var onAvailability: () -> Unit = {}
        var bindFailure: Exception? = null
        var observeFailure: Exception? = null
        var cleanupFailure: Exception? = null
        var synchronousStreaming = false
        var synchronousError: CameraPreviewState.Failed? = null
        var binds = 0
        var closes = 0
        var observations = 0
        var stream: (Boolean) -> Unit = {}
        var error: (CameraPreviewState.Failed) -> Unit = {}
        override fun hasBackCamera(): Boolean { onAvailability(); return available }
        override fun bind() { binds++; bindFailure?.let { throw it } }
        var readiness: (Boolean) -> Unit = {}
        override fun observe(onStreaming: (Boolean) -> Unit, onFailure: (CameraPreviewState.Failed) -> Unit,
            onCaptureReady: (Boolean) -> Unit) {
            observations++
            stream = onStreaming
            error = onFailure
            readiness = onCaptureReady
            observeFailure?.let { throw it }
            if (synchronousStreaming) onStreaming(true)
            synchronousError?.let(onFailure)
        }
        override fun close() { closes++; cleanupFailure?.let { throw it } }
        override fun capture(file: java.io.File, completion: (com.freshcheck.app.ui.scan.CameraCaptureFailure?) -> Unit) {
            error("Capture is not used by preview-only tests")
        }
    }

    private class Fixture {
        val backend = Backend()
        val states = mutableListOf<CameraPreviewState>()
        val ownerThread = Thread.currentThread()
        val session = CameraPreviewSession(backend,
            checkMainThread = { check(Thread.currentThread() === ownerThread) },
            onState = states::add)
        fun update(active: Boolean = true, granted: Boolean = true, resumed: Boolean = true, retry: Int = 0) {
            session.update(active, granted, resumed, retry)
        }
    }

    @Test fun everyEligibilityConditionIsRequired() {
        listOf(Triple(false, true, true), Triple(true, false, true), Triple(true, true, false)).forEach {
            val f = Fixture()
            f.update(it.first, it.second, it.third)
            assertTrue(f.backend.completions.isEmpty())
            assertEquals(CameraPreviewState.Inactive, f.session.state)
        }
    }

    @Test fun staleGrantedInputCannotOverrideAndroidPermission() {
        val f = Fixture()
        f.backend.permission = false
        f.update()
        assertTrue(f.backend.completions.isEmpty())
        assertEquals(CameraPreviewState.Inactive, f.session.state)
    }

    @Test fun recompositionDoesNotDuplicatePendingInitializationOrBinding() {
        val f = Fixture()
        repeat(10) { f.update() }
        assertEquals(1, f.backend.completions.size)
        assertEquals(CameraPreviewState.Initializing, f.session.state)
        val binding = f.backend.ready()
        repeat(10) { f.update() }
        assertEquals(1, binding.binds)
        assertEquals(1, binding.observations)
        assertEquals(1, f.backend.completions.size)
    }

    @Test fun providerFailureIsExplicitAndDoesNotAutomaticallyRetry() {
        val f = Fixture()
        f.update()
        f.backend.fail()
        repeat(3) { f.update() }
        assertEquals(CameraPreviewState.Failed(CameraPreviewFailure.Initialization), f.session.state)
        assertEquals(1, f.backend.completions.size)
    }

    @Test fun synchronousInitializationExceptionIsReported() {
        val f = Fixture()
        f.backend.initializeFailure = IllegalStateException("Synthetic setup failure")
        f.update()
        assertEquals(CameraPreviewState.Failed(CameraPreviewFailure.Initialization), f.session.state)
    }

    @Test fun missingBackCameraIsUnavailableAndNeverBinds() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready(Binding().apply { available = false })
        assertEquals(CameraPreviewState.Unavailable, f.session.state)
        assertEquals(0, binding.binds)
        assertEquals(1, binding.closes)
    }

    @Test fun permissionIsRecheckedAfterAsynchronousInitialization() {
        val f = Fixture()
        f.update()
        f.backend.permission = false
        val binding = f.backend.ready()
        assertEquals(0, binding.binds)
        assertEquals(1, binding.closes)
        assertEquals(CameraPreviewState.Inactive, f.session.state)
    }

    @Test fun permissionIsRecheckedImmediatelyAfterCameraEnumeration() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready(Binding().apply { onAvailability = { f.backend.permission = false } })
        assertEquals(0, binding.binds)
        assertEquals(1, binding.closes)
        assertEquals(CameraPreviewState.Inactive, f.session.state)
    }

    @Test fun bindingFailureCleansPartiallyCreatedResources() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready(Binding().apply { bindFailure = IllegalStateException("Synthetic bind failure") })
        assertEquals(CameraPreviewState.Failed(CameraPreviewFailure.Binding), f.session.state)
        assertEquals(1, binding.closes)
        assertEquals(0, binding.observations)
        assertFalse(f.states.contains(CameraPreviewState.Bound))
    }

    @Test fun permissionRevocationDuringBindingStopsWithoutClaimingReadiness() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready(Binding().apply { bindFailure = SecurityException("Synthetic revocation") })
        assertEquals(CameraPreviewState.Inactive, f.session.state)
        assertEquals(1, binding.closes)
    }

    @Test fun bindingSuccessIsNotStreamingAndIdleReturnsToBound() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready()
        assertEquals(listOf(CameraPreviewState.Initializing, CameraPreviewState.Bound), f.states)
        binding.stream(true)
        assertEquals(CameraPreviewState.Streaming, f.session.state)
        binding.stream(false)
        assertEquals(CameraPreviewState.Bound, f.session.state)
    }

    @Test fun synchronousStreamSignalIsNotOverwrittenByBound() {
        val f = Fixture()
        f.update()
        f.backend.ready(Binding().apply { synchronousStreaming = true })
        assertEquals(CameraPreviewState.Streaming, f.session.state)
    }

    @Test fun runtimeCameraFailureClosesAndRequiresExplicitRetry() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready()
        binding.stream(true)
        val failure = CameraPreviewState.Failed(CameraPreviewFailure.Camera)
        binding.error(failure)
        binding.stream(true) // Simulate a queued observer event after removal.
        f.update()
        assertEquals(failure, f.session.state)
        assertEquals(1, binding.closes)
        assertEquals(1, f.backend.completions.size)
    }

    @Test fun explicitRetryStartsOneFreshSessionAndIgnoresOldEvents() {
        val f = Fixture()
        f.update()
        val old = f.backend.ready()
        old.error(CameraPreviewState.Failed(CameraPreviewFailure.Camera))
        repeat(4) { f.update(retry = 1) }
        assertEquals(2, f.backend.completions.size)
        old.stream(true)
        old.error(CameraPreviewState.Failed(CameraPreviewFailure.Camera))
        assertEquals(CameraPreviewState.Initializing, f.session.state)
        val fresh = f.backend.ready()
        fresh.stream(true)
        assertEquals(CameraPreviewState.Streaming, f.session.state)
        assertEquals(1, fresh.binds)
        assertEquals(1, old.closes)
    }

    @Test fun initializationFailureCanBeRetriedWithAnotherProviderRequest() {
        val f = Fixture()
        f.update()
        f.backend.fail()
        f.update(retry = 1)
        f.backend.ready()
        assertEquals(CameraPreviewState.Bound, f.session.state)
        assertEquals(2, f.backend.completions.size)
    }

    @Test fun retryKeyChangesWhileHealthyDoNotReinitialize() {
        val f = Fixture()
        f.update()
        f.update(retry = 1)
        val binding = f.backend.ready()
        f.update(retry = 2)
        binding.stream(true)
        f.update(retry = 3)
        assertEquals(1, f.backend.completions.size)
        assertEquals(1, binding.binds)
    }

    @Test fun nonRecoverableFailureRejectsRetryKey() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready()
        val failure = CameraPreviewState.Failed(CameraPreviewFailure.Camera, canRetry = false)
        binding.error(failure)
        f.update(retry = 1)
        assertEquals(failure, f.session.state)
        assertEquals(1, f.backend.completions.size)
    }

    @Test fun unavailableCameraCanBeExplicitlyCheckedAgain() {
        val f = Fixture()
        f.update()
        f.backend.ready(Binding().apply { available = false })
        f.update(retry = 1)
        f.backend.ready()
        assertEquals(CameraPreviewState.Bound, f.session.state)
    }

    @Test fun lateInitializationAfterScannerDeactivationCannotBind() {
        val f = Fixture()
        f.update()
        f.update(active = false)
        val late = f.backend.ready()
        assertEquals(0, late.binds)
        assertEquals(1, late.closes)
        assertEquals(CameraPreviewState.Inactive, f.session.state)
    }

    @Test fun lateInitializationAfterDisposalCannotBindOrRestart() {
        val f = Fixture()
        f.update()
        f.session.close()
        val late = f.backend.ready()
        f.update(retry = 1)
        assertEquals(0, late.binds)
        assertEquals(1, late.closes)
        assertEquals(1, f.backend.completions.size)
        assertEquals(CameraPreviewState.Inactive, f.session.state)
    }

    @Test fun olderInitializationCannotReplaceReactivatedSession() {
        val f = Fixture()
        f.update()
        f.update(active = false)
        f.update()
        val fresh = f.backend.ready(index = 1)
        fresh.stream(true)
        val stale = f.backend.ready(index = 0)
        f.backend.fail(index = 0)
        assertEquals(0, stale.binds)
        assertEquals(1, stale.closes)
        assertEquals(0, fresh.closes)
        assertEquals(CameraPreviewState.Streaming, f.session.state)
    }

    @Test fun repeatedCompletionCannotBindTwiceOrCloseCurrentBinding() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready()
        f.backend.ready(binding)
        assertEquals(1, binding.binds)
        assertEquals(0, binding.closes)
        assertEquals(CameraPreviewState.Bound, f.session.state)
    }

    @Test fun permissionLossAndPauseEachReleaseTheOwnedSession() {
        listOf(false, true).forEach { permissionLoss ->
            val f = Fixture()
            f.update()
            val old = f.backend.ready()
            f.update(granted = !permissionLoss, resumed = permissionLoss)
            assertEquals(1, old.closes)
            assertEquals(CameraPreviewState.Inactive, f.session.state)
            f.update()
            val fresh = f.backend.ready()
            old.stream(true)
            assertEquals(CameraPreviewState.Bound, f.session.state)
            assertEquals(1, fresh.binds)
        }
    }

    @Test fun repeatedStopAndDisposeCleanOnceAndIgnoreLateObserverEvents() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready()
        binding.stream(true)
        repeat(3) { f.update(active = false) }
        repeat(3) { f.session.close() }
        binding.stream(true)
        binding.error(CameraPreviewState.Failed(CameraPreviewFailure.Camera))
        assertEquals(1, binding.closes)
        assertEquals(CameraPreviewState.Inactive, f.session.state)
    }

    @Test fun lateProviderFailureAfterDisposalCannotChangeInactiveState() {
        val f = Fixture()
        f.update()
        f.session.close()
        f.backend.fail()
        assertEquals(CameraPreviewState.Inactive, f.session.state)
    }

    @Test fun observerSetupFailureAlsoCleansTheBinding() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready(Binding().apply { observeFailure = IllegalStateException("Synthetic observer failure") })
        assertEquals(CameraPreviewState.Failed(CameraPreviewFailure.Binding), f.session.state)
        assertEquals(1, binding.closes)
    }

    @Test fun synchronousCameraErrorDuringObserverRegistrationRemainsFailed() {
        val f = Fixture()
        f.update()
        f.backend.ready(Binding().apply {
            synchronousError = CameraPreviewState.Failed(CameraPreviewFailure.Camera)
        })
        assertEquals(CameraPreviewState.Failed(CameraPreviewFailure.Camera), f.session.state)
    }

    @Test fun cleanupExceptionIsExplicitAndRepeatedDisposeDoesNotCleanTwice() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready(Binding().apply { cleanupFailure = IllegalStateException("Synthetic cleanup failure") })
        f.session.close()
        f.session.close()
        assertEquals(CameraPreviewState.Failed(CameraPreviewFailure.Cleanup, canRetry = false), f.session.state)
        assertEquals(1, binding.closes)
    }

    @Test fun cleanupFailureCannotBeClearedByPauseRecompositionResumeOrRetry() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready(Binding().apply {
            cleanupFailure = IllegalStateException("Synthetic uncertain cleanup")
        })
        f.update(resumed = false)
        val failure = CameraPreviewState.Failed(CameraPreviewFailure.Cleanup, canRetry = false)
        assertEquals(failure, f.session.state)
        repeat(3) { f.update(resumed = false) }
        assertEquals(failure, f.session.state)
        f.update()
        f.update(retry = 1)
        binding.stream(true)
        assertEquals(failure, f.session.state)
        assertEquals(1, f.backend.completions.size)
        assertEquals(1, binding.closes)
        f.session.close()
        f.session.close()
        assertEquals(1, binding.closes)
    }

    @Test fun cleanupFailureDuringCameraErrorAlsoBlocksLifecycleRestart() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready(Binding().apply {
            cleanupFailure = IllegalStateException("Synthetic uncertain cleanup")
        })
        binding.error(CameraPreviewState.Failed(CameraPreviewFailure.Camera))
        f.update(active = false)
        f.update()
        f.update(retry = 1)
        assertEquals(CameraPreviewState.Failed(CameraPreviewFailure.Cleanup, canRetry = false), f.session.state)
        assertEquals(1, f.backend.completions.size)
    }

    @Test fun replacementOwnerDoesNotAcceptTheDisposedOwnersDelayedProviderResult() {
        val f = Fixture()
        f.update()
        f.session.close()
        // Same backend models process-wide provider initialization shared across activity owners.
        val replacement = CameraPreviewSession(f.backend, {}, onState = {})
        assertEquals(CameraPreviewState.Inactive, replacement.state)
        replacement.update(active = true, permissionGranted = true, resumed = true, retryKey = 0)
        val fresh = f.backend.ready(index = 1)
        fresh.stream(true)
        val late = f.backend.ready(index = 0)
        assertEquals(0, late.binds)
        assertEquals(1, late.closes)
        assertEquals(0, fresh.closes)
        assertEquals(CameraPreviewState.Streaming, replacement.state)
        replacement.close()
        assertEquals(1, fresh.closes)
    }

    @Test fun permissionLossWhileInitializationIsPendingRejectsTheOldCallback() {
        val f = Fixture()
        f.update()
        f.backend.permission = false
        f.update(granted = false)
        val late = f.backend.ready()
        assertEquals(0, late.binds)
        assertEquals(1, late.closes)
        f.backend.permission = true
        f.update()
        val fresh = f.backend.ready()
        assertEquals(1, fresh.binds)
        assertEquals(CameraPreviewState.Bound, f.session.state)
    }

    @Test fun callbackAndCleanupOperationsAlsoRejectTheWrongThread() {
        val f = Fixture()
        f.update()
        val binding = f.backend.ready()
        val rejected = java.util.concurrent.atomic.AtomicInteger()
        val worker = Thread {
            try { binding.stream(true) } catch (_: IllegalStateException) { rejected.incrementAndGet() }
            try { f.session.close() } catch (_: IllegalStateException) { rejected.incrementAndGet() }
        }
        worker.start()
        worker.join()
        assertEquals(2, rejected.get())
        assertEquals(CameraPreviewState.Bound, f.session.state)
        assertEquals(0, binding.closes)
        f.session.close()
        assertEquals(1, binding.closes)
    }

    @Test fun sessionOperationsRejectTheWrongThread() {
        val f = Fixture()
        var rejected = false
        val worker = Thread {
            try { f.update() } catch (_: IllegalStateException) { rejected = true }
        }
        worker.start()
        worker.join()
        assertTrue(rejected)
        assertTrue(f.backend.completions.isEmpty())
    }
}
