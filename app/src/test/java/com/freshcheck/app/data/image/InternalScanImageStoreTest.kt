package com.freshcheck.app.data.image

import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.*
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Structural SYNTHETIC containers + fake decoder. Real Android codec tests are separate. */
class InternalScanImageStoreTest {
    private lateinit var base: File
    private val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 1, 2, 3, 4, 0xff.toByte(), 0xd9.toByte())
    @Before fun directory() { base = Files.createTempDirectory("freshcheck-image-test-").toFile().canonicalFile }
    @After fun cleanup() { base.deleteRecursively() } // Only this test's unique directory.

    private fun store(
        bytes: ByteArray = jpeg,
        opener: ScanImageSource = ScanImageSource { ByteArrayInputStream(bytes) },
        decoder: ScanImageInspector = ScanImageInspector { _, _, _ -> true },
        config: ScanImageConfig = ScanImageConfig(),
        access: ScanImageFiles = ScanImageFiles(),
        ids: () -> String = { UUID.randomUUID().toString() },
        diagnostic: (String, Throwable) -> Unit = { _, _ -> }
    ) = InternalScanImageStore({ base }, opener, decoder, config, access, newId = ids, diagnostic = diagnostic)
    private fun request(uri: String = "content://isolated/photo.jpg") = ImageImportRequest(uri, "request")
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private fun failure(result: ScanImageResult<*>, error: ScanImageError) {
        assertTrue(result.toString(), result is ScanImageResult.Failure)
        assertEquals(error, (result as ScanImageResult.Failure).error)
    }
    private fun contents() = File(base, InternalScanImageStore.DIRECTORY).listFiles()?.toList().orEmpty()
    private fun assertNoFiles() = assertTrue(contents().toString(), contents().isEmpty())

    @Test fun importPreservesBytesAndCanBeVerifiedAndReopenedByAnotherStoreInstance() = runBlocking {
        val first = store()
        val reference = success(first.importImage(request()))
        assertEquals(ScanImageFormat.Jpeg, reference.format)
        assertEquals(jpeg.size.toLong(), reference.byteCount)
        assertEquals(64, reference.sha256.length)
        assertEquals(1, contents().size)
        assertFalse(contents().single().name.endsWith(".part"))
        val reopened = store()
        success(reopened.verify(reference))
        assertArrayEquals(jpeg, success(reopened.read(reference) { it.readBytes() }))
    }

    @Test fun eachImportHasAUniqueSafeNameEvenForTheSameSourceAndRequest() = runBlocking {
        val images = store()
        val first = success(images.importImage(request()))
        val second = success(images.importImage(request()))
        assertNotEquals(first.id, second.id)
        assertEquals(2, contents().size)
        contents().forEach { assertEquals(base.canonicalFile, it.canonicalFile.parentFile?.parentFile) }
    }

    @Test fun inclusiveSizeLimitUsesBoundedReadsAndRejectsOneByteTooMuch() = runBlocking {
        var largestRead = 0
        val opener = ScanImageSource {
            object : ByteArrayInputStream(jpeg) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    largestRead = maxOf(largestRead, len)
                    return super.read(b, off, len)
                }
            }
        }
        val ref = success(store(opener = opener, config = ScanImageConfig(maxBytes = jpeg.size.toLong())).importImage(request()))
        assertEquals(jpeg.size.toLong(), ref.byteCount)
        assertTrue(largestRead <= 8192)
        failure(store(config = ScanImageConfig(maxBytes = jpeg.size - 1L)).importImage(request()), ScanImageError.TooLarge)
        assertEquals(1, contents().size) // Prior completed image is not touched.
    }

    @Test fun oversizedUnboundedSourceStopsWithoutReadingItAllOrLeavingTemporaryFiles() = runBlocking {
        var bytesRead = 0
        val source = ScanImageSource {
            object : InputStream() {
                override fun read(): Int { bytesRead++; return 1 }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    bytesRead += len
                    b.fill(1, off, off + len)
                    return len
                }
            }
        }
        failure(store(opener = source, config = ScanImageConfig(maxBytes = 9000)).importImage(request()), ScanImageError.TooLarge)
        assertTrue(bytesRead <= 16384)
        assertNoFiles()
    }

    @Test fun rejectsEmptyUnsupportedAndTruncatedInputsWithoutTrustingExtensions() = runBlocking {
        for (bytes in listOf(byteArrayOf(), "not a JPEG".toByteArray(), jpeg.dropLast(1).toByteArray(),
                "GIF89a fake".toByteArray())) {
            failure(store(bytes).importImage(request("content://isolated/looks-valid.jpg")),
                if (bytes.isEmpty()) ScanImageError.EmptySource else ScanImageError.UnsupportedImage)
            assertNoFiles()
        }
        assertEquals(ScanImageFormat.Jpeg, success(store().importImage(request("content://isolated/wrong.txt"))).format)
    }

    @Test fun aContainerWithoutADecodableImageIsRejectedBeforePublication() = runBlocking {
        failure(store(decoder = ScanImageInspector { _, _, _ -> false }).importImage(request()), ScanImageError.UnsupportedImage)
        assertNoFiles()
    }

    @Test fun permissionDeniedMissingAndInterruptedSourcesAreExplicitFailures() = runBlocking {
        failure(store(opener = ScanImageSource { throw SecurityException("denied") }).importImage(request()), ScanImageError.PermissionDenied)
        failure(store(opener = ScanImageSource { throw FileNotFoundException("missing") }).importImage(request()), ScanImageError.UnreadableSource)
        failure(store(opener = ScanImageSource {
            object : InputStream() { override fun read(): Int = throw InterruptedIOException("interrupted") }
        }).importImage(request()), ScanImageError.UnreadableSource)
        assertNoFiles()
    }

    @Test fun sourceFailureAfterPartialCopyClosesTheStreamAndRemovesThePart() = runBlocking {
        var closed = false
        var reads = 0
        val source = ScanImageSource {
            object : InputStream() {
                override fun read(): Int = 1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (reads++ > 0) throw IOException("injected source failure")
                    b.fill(1, off, off + len)
                    return len
                }
                override fun close() { closed = true }
            }
        }
        failure(store(opener = source).importImage(request()), ScanImageError.UnreadableSource)
        assertTrue(closed)
        assertNoFiles()
    }

    @Test fun writeAndPublicationFailuresRemoveTemporaryFilesWithoutExposingSuccess() = runBlocking {
        val badWrite = object : ScanImageFiles() {
            override fun output(file: File): FileOutputStream = object : FileOutputStream(file) {
                override fun write(b: ByteArray, off: Int, len: Int) { throw IOException("write failure") }
            }
        }
        failure(store(access = badWrite).importImage(request()), ScanImageError.StorageFailure)
        assertNoFiles()
        val badPublish = object : ScanImageFiles() {
            override fun publish(temporary: File, destination: File, applicationFiles: File) { throw UnsupportedOperationException("no links") }
        }
        failure(store(access = badPublish).importImage(request()), ScanImageError.StorageFailure)
        assertNoFiles()
    }

    @Test fun selinuxStylePublicationDenialKeepsTypedFailureAndOriginalCauseOutOfUiText() = runBlocking {
        val cause = IOException("synthetic link errno")
        val denied = java.nio.file.FileSystemException("/private/staging", "/private/final", "Permission denied").apply {
            initCause(cause)
        }
        var diagnostic: Throwable? = null
        val files = object : ScanImageFiles() {
            override fun publish(temporary: File, destination: File, applicationFiles: File) { throw denied }
        }
        val result = store(access = files, diagnostic = { boundary, failure ->
            assertEquals("Image import", boundary); diagnostic = failure
        }).importImage(request()) as ScanImageResult.Failure
        assertEquals(ScanImageError.StorageFailure, result.error)
        assertSame(denied, diagnostic)
        assertSame(cause, diagnostic!!.cause)
        assertFalse(result.message.contains("/private"))
        assertNoFiles()
    }

    @Test fun insufficientStorageIsReportedWithoutFillingTheDevice() = runBlocking {
        val full = object : ScanImageFiles() {
            override fun output(file: File): FileOutputStream {
                throw ImageStoreFailure(ScanImageError.InsufficientStorage, "injected quota failure")
            }
        }
        failure(store(access = full).importImage(request()), ScanImageError.InsufficientStorage)
        assertNoFiles()
    }

    @Test fun cancellationInterruptsBlockedInputAndClosesAndRemovesThePart() = runBlocking {
        val started = CountDownLatch(1)
        var closed = false
        val source = ScanImageSource {
            object : InputStream() {
                override fun read(): Int {
                    started.countDown()
                    try { CountDownLatch(1).await() } catch (_: InterruptedException) { throw InterruptedIOException("cancelled") }
                    return -1
                }
                override fun close() { closed = true }
            }
        }
        val job = async(Dispatchers.Default) { store(opener = source).importImage(request()) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        job.cancel()
        try { job.await(); fail("Cancellation must propagate") } catch (_: CancellationException) { }
        job.join()
        assertTrue(closed)
        assertNoFiles()
    }

    @Test fun cancellationBeforePublicationLeavesNoCompletedFile() = runBlocking {
        val reached = CountDownLatch(1)
        val decoder = ScanImageInspector { _, _, _ ->
            reached.countDown()
            try { CountDownLatch(1).await() } catch (_: InterruptedException) { }
            true
        }
        val job = async(Dispatchers.Default) { store(decoder = decoder).importImage(request()) }
        assertTrue(reached.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertNoFiles()
    }

    @Test fun rejectsDemoMalformedUnsupportedAndTraversalSourcesBeforeOpeningThem() = runBlocking {
        var opened = 0
        val images = store(opener = ScanImageSource { opened++; ByteArrayInputStream(jpeg) })
        for (input in listOf(request().copy(isDemo = true), request().copy(requestId = "demo-request"),
                request().copy(requestId = ""), request("not a uri"))) {
            failure(images.importImage(input), ScanImageError.InvalidRequest)
        }
        for (uri in listOf("https://example.invalid/photo", "data:image/png", "file://server/photo",
                "file:relative", "content:///missing-authority")) {
            failure(images.importImage(request(uri)), ScanImageError.UnsupportedSource)
        }
        for (uri in listOf("file:///safe/../photo.jpg", "file:///safe/%2e%2e/photo.jpg", "content://isolated/a/../b")) {
            failure(images.importImage(request(uri)), ScanImageError.UnsafePath)
        }
        assertEquals(0, opened)
        assertNoFiles()
    }

    @Test fun localSourceBytesAndLocationRemainUnchanged() = runBlocking {
        val source = File(base, "borrowed-original.jpg").apply { writeBytes(jpeg) }
        val images = store(opener = ScanImageSource { uri -> FileInputStream(File(java.net.URI(uri))) })
        val reference = success(images.importImage(request(source.toURI().toString())))
        assertTrue(source.exists())
        assertArrayEquals(jpeg, source.readBytes())
        assertArrayEquals(jpeg, success(images.read(reference) { it.readBytes() }))
    }

    @Test fun invalidForeignAndTraversalReferencesNeverOpenFilesOutsideTheStore() = runBlocking {
        val images = store()
        val reference = success(images.importImage(request()))
        for (id in listOf("../outside", reference.id + "/../x", "%2e%2e", "file:///outside", "demo-asset")) {
            failure(images.verify(reference.copy(id = id)), ScanImageError.InvalidReference)
        }
        failure(images.verify(reference.copy(sha256 = "not a digest")), ScanImageError.InvalidReference)
        failure(images.verify(reference.copy(byteCount = -1)), ScanImageError.InvalidReference)
        failure(images.verify(reference.copy(id = UUID.randomUUID().toString())), ScanImageError.MissingImage)
        val other = Files.createTempDirectory("freshcheck-other-store-").toFile()
        try {
            failure(InternalScanImageStore({ other }, ScanImageSource { ByteArrayInputStream(jpeg) },
                ScanImageInspector { _, _, _ -> true }).verify(reference), ScanImageError.MissingImage)
        } finally { other.deleteRecursively() }
        assertEquals(1, contents().size)
    }

    @Test fun changedManagedBytesAreReportedWithoutDeletingOrReplacingTheFile() = runBlocking {
        val images = store()
        val reference = success(images.importImage(request()))
        val file = contents().single()
        val changed = jpeg.copyOf().apply { this[4] = 42 }
        file.writeBytes(changed) // Fault injection by test-owned code with the same filesystem access.
        failure(images.verify(reference), ScanImageError.IntegrityMismatch)
        assertArrayEquals(changed, file.readBytes())
    }

    @Test fun filenameCollisionsNeverOverwriteAnExistingManagedImage() = runBlocking {
        val id = UUID.randomUUID().toString()
        val images = store(ids = { id })
        val original = success(images.importImage(request()))
        failure(images.importImage(request()), ScanImageError.NameCollision)
        assertArrayEquals(jpeg, success(images.read(original) { it.readBytes() }))
        assertEquals(1, contents().size)
    }

    @Test fun unsafeTemporaryPathsAreNeverOpenedOrDeleted() = runBlocking {
        val external = File(base, "unrelated.txt").apply { writeText("untouched") }
        val unsafe = object : ScanImageFiles() {
            override fun createTemporary(root: File) = external
        }
        failure(store(access = unsafe).importImage(request()), ScanImageError.UnsafePath)
        assertEquals("untouched", external.readText())
    }

    @Test fun failedTemporaryUnlinkIsVisibleEvenAfterACompleteImageWasPublished() = runBlocking {
        val failingCleanup = object : ScanImageFiles() {
            override fun removeTemporary(file: File) { throw IOException("cleanup failure") }
        }
        val result = store(access = failingCleanup).importImage(request()) as ScanImageResult.Success
        assertEquals(setOf(ScanImageWarning.TemporaryCleanupPending), result.warnings)
        assertArrayEquals(jpeg, success(store().read(result.value) { it.readBytes() }))
        assertEquals(1, contents().size) // Atomic move consumed this import's part; final bytes remain.
    }

    @Test fun failedImportAlsoReportsIncompleteTemporaryCleanup() = runBlocking {
        val failingCleanup = object : ScanImageFiles() {
            override fun removeTemporary(file: File) { throw IOException("cleanup failure") }
        }
        val result = store(bytes = byteArrayOf(), access = failingCleanup).importImage(request()) as ScanImageResult.Failure
        assertEquals(ScanImageError.EmptySource, result.error)
        assertTrue(result.temporaryCleanupPending)
        assertEquals(1, contents().size)
        assertTrue(contents().single().name.endsWith(".part"))
    }

    @Test fun readCallbackRunsOnIoAndItsStreamIsClosedAfterTheCallback() = runBlocking {
        val caller = Thread.currentThread()
        val images = store()
        val reference = success(images.importImage(request()))
        var captured: InputStream? = null
        success(images.read(reference) {
            assertNotSame(caller, Thread.currentThread())
            captured = it
            assertEquals(0xff, it.read())
        })
        assertThrows(IOException::class.java) { captured!!.read() }
        failure(images.read(reference) { throw IOException("consumer failed") }, ScanImageError.ReadFailure)
    }

    @Test fun directoryResolutionIsDeferredUntilAnIoOperation() = runBlocking {
        var accessedOn: Thread? = null
        val caller = Thread.currentThread()
        val images = InternalScanImageStore(
            { accessedOn = Thread.currentThread(); base },
            ScanImageSource { ByteArrayInputStream(jpeg) },
            ScanImageInspector { _, _, _ -> true })
        assertNull(accessedOn)
        success(images.importImage(request()))
        assertNotNull(accessedOn)
        assertNotSame(caller, accessedOn)
    }

    @Test fun invalidConfigurationCannotCreateAStoreWithUnboundedOrNonpositiveLimits() {
        assertThrows(IllegalArgumentException::class.java) { ScanImageConfig(maxBytes = 0) }
        assertThrows(IllegalArgumentException::class.java) { ScanImageConfig(maxPixels = 0) }
        assertThrows(IllegalArgumentException::class.java) { ScanImageConfig(maxDimension = 32769) }
    }
}
