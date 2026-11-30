package com.freshcheck.app.data.image

import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.nio.file.Files
import java.util.UUID

/** Real private image/journal files, generated pixels and isolated roots only. No Room or UI. */
@RunWith(AndroidJUnit4::class)
class ScanImageLeaseManagerAndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var base: File
    private lateinit var images: InternalScanImageStore
    @Before fun directory() {
        base = File(context.filesDir, "test-image-leases-${UUID.randomUUID()}").apply { check(mkdir()) }
        images = InternalScanImageStore({ base }, AndroidScanImageSource(context.contentResolver),
            AndroidScanImageInspector())
    }
    @After fun cleanup() { base.deleteRecursively() } // Only this test's generated assets and metadata.
    private fun manager(files: LeaseJournalFiles = LeaseJournalFiles()) = ScanImageLeaseManager(images,
        ScanImageLeaseJournal({ base }, files), storageFull = ::androidStorageFull)
    private fun snapshot() = File(File(base, ScanImageLeaseJournal.DIRECTORY), ScanImageLeaseJournal.SNAPSHOT)
    private fun bytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xff176b45.toInt())
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally { bitmap.recycle() }
    }
    private suspend fun image(): Pair<ManagedScanImage, File> {
        val source = File(base, "source-${UUID.randomUUID()}.png").apply { writeBytes(bytes()) }
        return success(images.importImage(ImageImportRequest(Uri.fromFile(source).toString(), "request"))) to source
    }
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private fun failure(result: ScanImageResult<*>, code: ScanImageError) {
        assertTrue(result.toString(), result is ScanImageResult.Failure)
        assertEquals(code, (result as ScanImageResult.Failure).error)
    }

    @Test fun acquireAndReleasePersistMetadataOutsideImagesAndPreserveBothImages() = runBlocking {
        val (image, source) = image()
        val original = source.readBytes()
        val lease = success(manager().acquire("request", image))
        assertEquals(listOf(lease), success(manager().pending()))
        assertNotEquals(File(base, InternalScanImageStore.DIRECTORY).canonicalFile, snapshot().parentFile!!.canonicalFile)
        success(manager().release(lease))
        success(manager().release(lease))
        assertTrue(success(manager().pending()).isEmpty())
        assertEquals(ScanImageLeaseState.Released, success(manager().inspect(lease.token)).state)
        assertArrayEquals(original, success(images.read(image) { it.readBytes() }))
        assertArrayEquals(original, source.readBytes())
    }

    @Test fun recreatedManagersDeduplicateAndValidateTheWholeReleaseIdentity() = runBlocking {
        val (image, _) = image()
        val lease = success(manager().acquire("request", image))
        assertEquals(lease, success(manager().acquire("request", image)))
        failure(manager().release(lease.copy(requestId = "forged")), ScanImageError.InvalidLease)
        failure(manager().release(lease.copy(image = image.copy(byteCount = image.byteCount + 1))), ScanImageError.InvalidLease)
        assertEquals(listOf(lease), success(manager().pending()))
        success(manager().release(lease))
        val next = success(manager().acquire("request", image))
        assertNotEquals(lease.token, next.token)
        success(manager().release(lease))
        assertEquals(listOf(next), success(manager().pending()))
    }

    @Test fun concurrentManagerInstancesKeepAllAcquisitionsAndIdempotentReleases() = runBlocking {
        val (image, _) = image()
        val leases = List(12) { n -> async(Dispatchers.IO) { success(manager().acquire("request-$n", image)) } }.awaitAll()
        assertEquals(12, leases.map { it.token }.distinct().size)
        assertEquals(leases.toSet(), success(manager().pending()).toSet())
        leases.flatMap { listOf(it, it) }.map { lease -> async(Dispatchers.IO) { success(manager().release(lease)) } }.awaitAll()
        assertTrue(success(manager().pending()).isEmpty())
        success(images.verify(image))
    }

    @Test fun missingAndCorruptPublishedJournalNeverBecomeAnEmptyOwnershipList() = runBlocking {
        val (image, _) = image()
        success(manager().acquire("request", image))
        snapshot().writeBytes(byteArrayOf(1, 2, 3))
        failure(manager().pending(), ScanImageError.CorruptJournal)
        failure(manager().acquire("second", image), ScanImageError.CorruptJournal)
        snapshot().delete()
        failure(manager().pending(), ScanImageError.CorruptJournal)
        success(images.verify(image))
    }

    @Test fun missingImagePreventsReleaseButDoesNotHideTheRecordedPendingLease() = runBlocking {
        val (image, source) = image()
        val lease = success(manager().acquire("request", image))
        File(File(base, InternalScanImageStore.DIRECTORY), "${image.id}.${image.format.extension}").delete()
        failure(manager().release(lease), ScanImageError.MissingImage)
        assertEquals(listOf(lease), success(manager().pending()))
        assertEquals(lease, success(manager().inspect(lease.token)).lease)
        assertTrue(source.exists())
    }

    @Test fun symlinkedJournalRootAndSnapshotAreRejectedWithoutTouchingTheirTargets() = runBlocking {
        val (image, _) = image()
        val outside = File(base, "outside").apply { check(mkdir()) }
        val root = snapshot().parentFile!!
        Files.createSymbolicLink(root.toPath(), outside.toPath())
        failure(manager().acquire("request", image), ScanImageError.UnsafePath)
        Files.delete(root.toPath())
        val lease = success(manager().acquire("request", image))
        val saved = snapshot().readBytes()
        val external = File(outside, "external.snapshot").apply { writeBytes(saved) }
        snapshot().delete()
        Files.createSymbolicLink(snapshot().toPath(), external.toPath())
        failure(manager().pending(), ScanImageError.UnsafePath)
        failure(manager().release(lease), ScanImageError.UnsafePath)
        assertArrayEquals(saved, external.readBytes())
        success(images.verify(image))
    }

    @Test fun mainThreadCallersPerformJournalResolutionAndWritesOnIo() = runBlocking {
        val (image, _) = image()
        val journal = ScanImageLeaseJournal({
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            base
        })
        val leases = ScanImageLeaseManager(images, journal)
        withContext(Dispatchers.Main) {
            val lease = success(leases.acquire("request", image))
            success(leases.inspect(lease.token))
            success(leases.release(lease))
            assertTrue(success(leases.pending()).isEmpty())
        }
    }

    @Test fun failedAtomicUpdatePreservesAnExistingSnapshotAndImageBytes() = runBlocking {
        val (image, source) = image()
        val lease = success(manager().acquire("request", image))
        val before = snapshot().readBytes()
        val fault = object : LeaseJournalFiles() {
            override fun replaceSnapshot(part: File, destination: File) { throw IOException("injected atomic move failure") }
        }
        failure(manager(fault).acquire("other", image), ScanImageError.JournalUnavailable)
        assertArrayEquals(before, snapshot().readBytes())
        assertEquals(listOf(lease), success(manager().pending()))
        assertArrayEquals(source.readBytes(), success(images.read(image) { it.readBytes() }))
    }
}
