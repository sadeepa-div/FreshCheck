package com.freshcheck.app.ui.scan

import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

internal data class GalleryTicket(val request: ScanRequest, val token: String) {
    fun saved() = arrayListOf(request.requestId, request.mode.name, request.rescanFoodId ?: "",
        if (request.rescanFoodId == null) "0" else "1", token)
    companion object {
        fun restored(values: List<String>): GalleryTicket {
            require(values.size == 5)
            return GalleryTicket(ScanRequest(values[0], ScanMode.valueOf(values[1]),
                if (values[3] == "1") values[2] else null), values[4])
        }
    }
}

/** Logical scanner lifetime, deliberately independent of the camera's RESUMED lifecycle. */
internal class ScannerImageController(
    private val backend: ImagePreparationBackend,
    private val checkMainThread: () -> Unit,
    private val onState: (ImagePreparationState) -> Unit,
    private val clock: Clock = Clock.systemUTC(),
    private val token: () -> String = { UUID.randomUUID().toString() }
) {
    var state = ImagePreparationState()
        private set
    private var request: ScanRequest? = null
    private var active = false
    private var closed = false
    private var picker: GalleryTicket? = null
    private var pending: Operation? = null
    private var retained: PreparedScanImage? = null
    private class Operation(val input: ImagePreparationInput) {
        val cancelled = AtomicBoolean()
        var completed = false
    }

    fun update(request: ScanRequest, active: Boolean) {
        checkMainThread()
        if (closed) return
        if (this.request != request || !active) { cancelPreparation(); discard() }
        this.request = request
        this.active = active
    }

    fun beginPicker(): GalleryTicket? {
        checkMainThread()
        val current = request ?: return null
        if (closed || !active || picker != null || pending != null) return null
        return GalleryTicket(current, token()).also {
            picker = it
            publish(state.copy(pickerOpen = true, error = null))
        }
    }

    /** Restores an outstanding launch after recreation; never launches the picker again. */
    fun restorePicker(ticket: GalleryTicket?) {
        checkMainThread()
        if (!closed && picker == null && ticket != null) {
            picker = ticket
            publish(state.copy(pickerOpen = true))
        }
    }

    fun pickerFailed(ticket: GalleryTicket) {
        checkMainThread()
        if (picker != ticket || closed) return
        picker = null
        publish(state.copy(pickerOpen = false, error = ImagePreparationError.Picker))
    }

    fun pickerResult(ticket: GalleryTicket, uri: String?) {
        checkMainThread()
        if (picker != ticket || closed) return
        picker = null
        publish(state.copy(pickerOpen = false))
        // A null result leaves the existing prepared image completely unchanged.
        if (uri == null || !active || ticket.request != request) return
        start(ImagePreparationInput.Gallery(ImageAcquisition(ticket.request, ticket.token,
            AcquisitionSource.Gallery, clock.instant()), uri))
    }

    fun prepareCamera(image: CapturedImage): Boolean {
        checkMainThread()
        if (closed || !active || image.request != request || picker != null || pending != null) {
            cleanCamera(image)
            return false
        }
        start(ImagePreparationInput.Camera(image))
        return true
    }

    private fun start(input: ImagePreparationInput) {
        val operation = Operation(input)
        pending = operation
        publish(state.copy(isPreparing = true, error = null))
        try {
            backend.prepare(input, operation.cancelled) { result ->
                checkMainThread()
                if (operation.completed) return@prepare
                operation.completed = true
                val image = result.getOrNull()
                if (closed || !active || pending !== operation || operation.cancelled.get() || request != input.acquisition.request) {
                    image?.let(::dispose)
                    (input as? ImagePreparationInput.Camera)?.image?.let(::cleanCamera)
                    return@prepare
                }
                pending = null
                if (image != null && image.info.acquisition != input.acquisition) {
                    dispose(image)
                    (input as? ImagePreparationInput.Camera)?.image?.let(::cleanCamera)
                    publish(state.copy(isPreparing = false, error = ImagePreparationError.Unreadable))
                    return@prepare
                }
                if (image != null) {
                    val previous = retained
                    retained = image
                    previous?.let(::dispose)
                    publish(state.copy(isPreparing = false, image = image.info, error = null))
                } else {
                    (input as? ImagePreparationInput.Camera)?.image?.let(::cleanCamera)
                    val failure = result.exceptionOrNull()
                    publish(state.copy(isPreparing = false,
                        error = if (failure is CancellationException) null else
                            (failure as? ImagePreparationException)?.reason ?: ImagePreparationError.Unreadable,
                        cleanupPending = state.cleanupPending || (failure as? ImagePreparationException)?.cleanupPending == true))
                }
            }
        } catch (failure: Exception) {
            pending = null
            (input as? ImagePreparationInput.Camera)?.image?.let(::cleanCamera)
            publish(state.copy(isPreparing = false, error = ImagePreparationError.Unreadable))
        }
    }

    fun cancelPreparation() {
        checkMainThread()
        pending?.cancelled?.set(true)
        pending = null
        publish(state.copy(isPreparing = false, error = null))
    }

    fun discard() {
        checkMainThread()
        val image = retained.also { retained = null }
        image?.let(::dispose)
        publish(state.copy(image = null))
    }

    fun currentImage(): PreparedScanImage? { checkMainThread(); return retained }

    /** Future Step 15 takes ownership once, then must stop reads before discard. */
    fun takePreparedImage(): PreparedScanImage? {
        checkMainThread()
        if (closed || !active) return null
        return retained.also { retained = null; publish(state.copy(image = null)) }
    }

    fun close() {
        checkMainThread()
        if (closed) return
        closed = true; active = false; picker = null
        cancelPreparation(); discard()
        publish(state.copy(pickerOpen = false))
    }

    private fun cleanCamera(image: CapturedImage) = observeCleanup(image.discard())
    private fun dispose(image: PreparedScanImage) = observeCleanup(image.discard())
    private fun observeCleanup(future: java.util.concurrent.CompletableFuture<Unit>) {
        future.whenComplete { _, failure ->
            checkMainThread()
            if (!closed && failure != null) publish(state.copy(cleanupPending = true))
        }
    }
    private fun publish(next: ImagePreparationState) {
        if (next != state) { state = next; onState(next) }
    }
}
