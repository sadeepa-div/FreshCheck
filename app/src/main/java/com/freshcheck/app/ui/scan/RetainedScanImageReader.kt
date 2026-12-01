package com.freshcheck.app.ui.scan

import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** Pins the ORIGINAL encoded file, not preview pixels. Close only after all import readers stop. */
internal class RetainedScanImageReader internal constructor(
    val info: PreparedImageInfo,
    val originalFile: File,
    private val release: () -> Unit
) : AutoCloseable {
    private val closed = AtomicBoolean()
    override fun close() { if (closed.compareAndSet(false, true)) release() }
}

/** Owner disposal is deferred until every pin closes. No future cancellation can unpin a reader. */
internal class PreparedImageReaders(private val image: PreparedScanImage) {
    private var readers = 0
    private var ownerReleased = false
    private var disposalStarted = false
    private val disposed = CompletableFuture<Unit>()

    @Synchronized fun retain(): RetainedScanImageReader? {
        if (ownerReleased) return null
        readers++
        return RetainedScanImageReader(image.info, image.originalFile, ::release)
    }

    @Synchronized fun discard(): CompletableFuture<Unit> {
        ownerReleased = true
        disposeIfReady()
        return disposed
    }

    @Synchronized private fun release() {
        check(readers > 0)
        readers--
        disposeIfReady()
    }

    private fun disposeIfReady() {
        if (!ownerReleased || readers != 0 || disposalStarted) return
        disposalStarted = true
        try {
            image.discard().whenComplete { _, failure ->
                if (failure == null) disposed.complete(Unit) else disposed.completeExceptionally(failure)
            }
        } catch (failure: Exception) { disposed.completeExceptionally(failure) }
    }
}
