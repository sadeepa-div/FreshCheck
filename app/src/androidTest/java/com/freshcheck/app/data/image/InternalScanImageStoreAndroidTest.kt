package com.freshcheck.app.data.image

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.nio.file.Files
import java.util.UUID

/** Isolated private directories and generated pixels only. No real photographs or Room access. */
@RunWith(AndroidJUnit4::class)
class InternalScanImageStoreAndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var base: File
    @Before fun directory() {
        base = File(context.filesDir, "test-image-store-${UUID.randomUUID()}").apply { check(mkdir()) }
    }
    @After fun cleanup() { base.deleteRecursively() } // Only the directory created by this test.

    private fun bytes(format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG): ByteArray {
        val bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xff47a875.toInt())
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(format, 95, output))
                output.toByteArray()
            }
        } finally { bitmap.recycle() }
    }
    private fun store(config: ScanImageConfig = ScanImageConfig(), resolver: ContentResolver = context.contentResolver) =
        InternalScanImageStore({ base }, AndroidScanImageSource(resolver), AndroidScanImageInspector(),
            config, storageFull = ::androidStorageFull)
    private fun source(data: ByteArray = bytes()) = File(base, "source-${UUID.randomUUID()}.not-an-extension").apply { writeBytes(data) }
    private fun request(file: File) = ImageImportRequest(Uri.fromFile(file).toString(), "test-request")
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private fun failure(result: ScanImageResult<*>, code: ScanImageError) {
        assertTrue(result.toString(), result is ScanImageResult.Failure)
        assertEquals(code, (result as ScanImageResult.Failure).error)
    }
    private fun managedFiles() = File(base, InternalScanImageStore.DIRECTORY).listFiles()?.toList().orEmpty()

    @Test fun importsRealJpegAndPngAndReopensExactOriginalBytesWithoutOwningTheSource() = runBlocking {
        for ((encoding, expected) in listOf(Bitmap.CompressFormat.JPEG to ScanImageFormat.Jpeg,
                Bitmap.CompressFormat.PNG to ScanImageFormat.Png)) {
            val original = bytes(encoding)
            val borrowed = source(original)
            val reference = success(store().importImage(request(borrowed)))
            assertEquals(expected, reference.format)
            assertEquals(original.size.toLong(), reference.byteCount)
            success(store().verify(reference)) // New store object, same isolated filesDir boundary.
            assertArrayEquals(original, success(store().read(reference) { it.readBytes() }))
            assertTrue(borrowed.exists())
            assertArrayEquals(original, borrowed.readBytes())
        }
        assertEquals(2, managedFiles().size)
        assertTrue(managedFiles().none { it.name.endsWith(".part") })
    }

    @Test fun realDecoderRejectsCorruptContainersUnsupportedFormatsAndEmptyData() = runBlocking {
        val corruptJpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 0xff.toByte(), 0xd9.toByte())
        val corruptPng = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
            0, 0, 0, 0, 0x49, 0x45, 0x4e, 0x44, 0xae.toByte(), 0x42, 0x60, 0x82.toByte())
        for (invalid in listOf(corruptJpeg, corruptPng, "GIF89a".toByteArray(), bytes().dropLast(1).toByteArray())) {
            failure(store().importImage(request(source(invalid))), ScanImageError.UnsupportedImage)
        }
        failure(store().importImage(request(source(byteArrayOf()))), ScanImageError.EmptySource)
        assertTrue(managedFiles().isEmpty())
    }

    @Test fun byteAndDecodedDimensionLimitsAreEnforcedBeforeFinalization(): Unit = runBlocking {
        val original = bytes()
        val borrowed = source(original)
        failure(store(ScanImageConfig(maxBytes = original.size - 1L)).importImage(request(borrowed)), ScanImageError.TooLarge)
        failure(store(ScanImageConfig(maxPixels = 1)).importImage(request(borrowed)), ScanImageError.UnsupportedImage)
        failure(store(ScanImageConfig(maxDimension = 4)).importImage(request(borrowed)), ScanImageError.UnsupportedImage)
        assertTrue(managedFiles().isEmpty())
        success(store(ScanImageConfig(maxBytes = original.size.toLong())).importImage(request(borrowed)))
    }

    @Test fun mainThreadCallerCanImportAndConsumeOwnedBytesOffMain() = runBlocking {
        val borrowed = source()
        val images = store()
        val reference = withContext(Dispatchers.Main) { success(images.importImage(request(borrowed))) }
        withContext(Dispatchers.Main) {
            success(images.read(reference) {
                assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
                assertTrue(it.read() >= 0)
            })
        }
    }

    @Test fun symlinkedRootAndManagedFileCannotRedirectOutsideTheReservedDirectory() = runBlocking {
        val outside = File(base, "outside").apply { check(mkdir()) }
        val root = File(base, InternalScanImageStore.DIRECTORY)
        Files.createSymbolicLink(root.toPath(), outside.toPath())
        val borrowed = source()
        failure(store().importImage(request(borrowed)), ScanImageError.UnsafePath)
        Files.delete(root.toPath()) // Remove only this test's link.
        val reference = success(store().importImage(request(borrowed)))
        val managed = File(root, "${reference.id}.${reference.format.extension}")
        Files.delete(managed.toPath()) // Fault injection on this test-owned managed image.
        Files.createSymbolicLink(managed.toPath(), borrowed.toPath())
        failure(store().verify(reference), ScanImageError.UnsafePath)
        assertArrayEquals(bytes(), borrowed.readBytes())
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun readableContentSourcesImportThroughContentResolverWithoutManifestProviders() = runBlocking {
        val original = bytes()
        val borrowed = source(original)
        val resolver = ContentResolver.wrap(provider(borrowed))
        val images = store(resolver = resolver)
        val imported = success(images.importImage(ImageImportRequest("content://freshcheck.isolated/photo", "request")))
        // Provider MIME intentionally says JPEG. Byte validation correctly identifies PNG.
        assertEquals(ScanImageFormat.Png, imported.format)
        assertArrayEquals(original, success(images.read(imported) { it.readBytes() }))
        assertArrayEquals(original, borrowed.readBytes())
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun contentPermissionAndMissingSourceErrorsLeaveNoManagedFiles() = runBlocking {
        val borrowed = source()
        for ((mode, expected) in listOf("denied" to ScanImageError.PermissionDenied, "missing" to ScanImageError.UnreadableSource)) {
            val images = store(resolver = ContentResolver.wrap(provider(borrowed, mode)))
            failure(images.importImage(ImageImportRequest("content://freshcheck.isolated/photo", "request")), expected)
        }
        assertTrue(managedFiles().isEmpty())
        assertTrue(borrowed.exists())
    }

    @Test fun storageQuotaClassificationUsesErrnoWithoutFillingDisk() {
        assertTrue(androidStorageFull(IOException(ErrnoException("write", OsConstants.ENOSPC))))
        assertTrue(androidStorageFull(IOException(ErrnoException("write", OsConstants.EDQUOT))))
        assertFalse(androidStorageFull(IOException(ErrnoException("read", OsConstants.EIO))))
    }

    private fun provider(file: File, mode: String = "readable"): ContentProvider =
        object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "image/jpeg"
            override fun openFile(uri: Uri, requestedMode: String): ParcelFileDescriptor {
                check(requestedMode == "r")
                if (mode == "denied") throw SecurityException("synthetic denial")
                if (mode == "missing") throw FileNotFoundException("synthetic missing image")
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
        }.apply { attachInfo(this@InternalScanImageStoreAndroidTest.context, ProviderInfo().apply { authority = "freshcheck.isolated"; exported = false }) }
}
