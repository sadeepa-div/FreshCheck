package com.freshcheck.app

import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.freshcheck.app.ai.ImagePreprocessor
import com.freshcheck.app.ui.scan.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Generated labelled fixtures only. Every MediaStore row below is created and deleted by this test. */
@SdkSuppress(minSdkVersion = 29)
class ImagePreparationAndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val io = Executors.newSingleThreadExecutor()
    private val main = ContextCompat.getMainExecutor(context)
    private val request = ScanRequest("synthetic-image-test", ScanMode.AfterBuying, "synthetic-food")
    private fun acquisition() = ImageAcquisition(request, UUID.randomUUID().toString(), AcquisitionSource.Gallery,
        Instant.parse("2026-11-30T10:00:00Z"))
    private val rows = mutableListOf<Uri>()
    private val fixtures = mutableListOf<File>()
    @After fun cleanup() {
        rows.forEach { context.contentResolver.delete(it, null, null) }
        fixtures.forEach { it.delete() }
        io.shutdown(); assertTrue(io.awaitTermination(15, TimeUnit.SECONDS))
    }
    private fun store(bytes: ByteArray, mime: String = "image/png"): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "FreshCheck-SYNTHETIC-${UUID.randomUUID()}")
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/FreshCheckSyntheticTests")
        }
        return requireNotNull(context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)).also {
            rows += it
            context.contentResolver.openOutputStream(it)!!.use { output -> output.write(bytes) }
        }
    }
    private fun encoded(width: Int = 3, height: Int = 2, orientation: Int = 1,
        jpeg: Boolean = false): File {
        val file = File.createTempFile("SYNTHETIC-", if (jpeg) ".jpg" else ".png", context.cacheDir)
        fixtures += file
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.rgb(32, 128, 224))
            if (width == 3 && height == 2) {
                intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.CYAN, Color.MAGENTA)
                    .forEachIndexed { index, color -> bitmap.setPixel(index % 3, index / 3, color) }
            }
            file.outputStream().use { bitmap.compress(if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString()); saveAttributes()
        }
        return file
    }
    private fun prepare(backend: ImagePreparationBackend, input: ImagePreparationInput,
        cancelled: AtomicBoolean = AtomicBoolean()): Result<PreparedScanImage> {
        assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
        var result: Result<PreparedScanImage>? = null
        val done = CountDownLatch(1)
        backend.prepare(input, cancelled) {
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            result = it; done.countDown()
        }
        assertTrue("Preparation timed out", done.await(20, TimeUnit.SECONDS))
        return result!!
    }
    private fun backend(limits: ImageLimits = ImageLimits()) = AndroidImagePreparation(context, io, main, limits)
    private fun discard(image: PreparedScanImage) { image.discard().get(15, TimeUnit.SECONDS) }
    private fun camera(file: File) = CapturedImage(request, "original-camera-token", Instant.parse("2026-11-30T09:59:00Z"), file,
        object : CaptureFiles {
            override fun create(completion: (Result<File>) -> Unit) = error("Not used")
            override fun delete(file: File, completion: (Result<Unit>) -> Unit) {
                val result = runCatching { check(file.delete() || !file.exists()); Unit }
                main.execute { completion(result) }
            }
        })

    @Test fun galleryPngAppliesAllEightExifOrientationsOnceAndPreservesOriginalBytes() {
        val expected = listOf(intArrayOf(0,1,2,3,4,5), intArrayOf(2,1,0,5,4,3),
            intArrayOf(5,4,3,2,1,0), intArrayOf(3,4,5,0,1,2), intArrayOf(0,3,1,4,2,5),
            intArrayOf(3,0,4,1,5,2), intArrayOf(5,2,4,1,3,0), intArrayOf(2,5,1,4,0,3))
        val colors = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.CYAN, Color.MAGENTA)
        for (orientation in 1..8) {
            val bytes = encoded(orientation = orientation).readBytes()
            val uri = store(bytes)
            val result = prepare(backend(), ImagePreparationInput.Gallery(acquisition(), uri.toString())).getOrThrow() as PreparedBitmapImage
            try {
                val bitmap = result.bitmapOrNull()!!
                assertEquals(if (orientation in 5..8) 2 else 3, bitmap.width)
                assertEquals(if (orientation in 5..8) 3 else 2, bitmap.height)
                expected[orientation - 1].forEachIndexed { index, pixel ->
                    assertEquals("Orientation $orientation pixel $index", colors[pixel], bitmap.getPixel(index % bitmap.width, index / bitmap.width))
                }
                assertEquals(orientation, result.info.exifOrientation)
                assertArrayEquals(bytes, result.originalFile.readBytes())
                assertTrue(ImagePreprocessor(ImagePreprocessor.ResizePolicy.STRETCH).preprocess(bitmap).isSuccess)
            } finally { discard(result) }
            assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        }
    }
    @Test fun cameraAndGalleryJpegUseTheSameDecoderAndKeepCaptureIdentity() {
        val source = encoded(96, 64, 6, jpeg = true)
        val bytes = source.readBytes()
        val captured = camera(source)
        val cameraImage = prepare(backend(), ImagePreparationInput.Camera(captured)).getOrThrow() as PreparedBitmapImage
        val uri = store(bytes, "image/jpeg")
        val galleryImage = prepare(backend(), ImagePreparationInput.Gallery(acquisition(), uri.toString())).getOrThrow() as PreparedBitmapImage
        try {
            assertTrue(cameraImage.bitmapOrNull()!!.sameAs(galleryImage.bitmapOrNull()!!))
            assertEquals(captured.request, cameraImage.info.acquisition.request)
            assertEquals(captured.operationToken, cameraImage.info.acquisition.token)
            assertEquals(captured.capturedAt, cameraImage.info.acquisition.acquiredAt)
            assertArrayEquals(bytes, source.readBytes())
        } finally { discard(cameraImage); discard(galleryImage) }
        assertFalse(source.exists())
        assertFalse(galleryImage.originalFile.exists())
        assertNull(cameraImage.bitmapOrNull())
        assertNull(galleryImage.bitmapOrNull())
        assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
    }
    @Test fun largeImageIsDownsampledToBoundedSoftwareSrgbPixels() {
        val bytes = encoded(2048, 1536).readBytes()
        val uri = store(bytes)
        val image = prepare(backend(), ImagePreparationInput.Gallery(acquisition(), uri.toString())).getOrThrow() as PreparedBitmapImage
        try {
            val bitmap = image.bitmapOrNull()!!
            assertEquals(2048, image.info.sourceWidth)
            assertTrue(bitmap.width <= 1024 && bitmap.height <= 1024)
            assertTrue(bitmap.allocationByteCount <= 1024 * 1024 * 4)
            assertEquals(Bitmap.Config.ARGB_8888, bitmap.config)
            assertTrue(bitmap.colorSpace!!.isSrgb)
            assertTrue(bitmap.isPremultiplied)
        } finally { discard(image) }
    }
    @Test fun byteDimensionAndPixelLimitsFailBeforePublishingAnImage() {
        val bytes = encoded().readBytes(); val uri = store(bytes)
        for (limits in listOf(ImageLimits(maxBytes = 8), ImageLimits(maxDimension = 2), ImageLimits(maxPixels = 5))) {
            val failure = prepare(backend(limits), ImagePreparationInput.Gallery(acquisition(), uri.toString())).exceptionOrNull()
            assertEquals(ImagePreparationError.TooLarge, (failure as ImagePreparationException).reason)
        }
        assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
    }
    @Test fun unsupportedAndCorruptContentFailEvenWithAnImageMimeType() {
        for (bytes in listOf("GIF89a-synthetic".toByteArray(), byteArrayOf(-1, -40, -1, 0, -1, -39))) {
            val uri = store(bytes)
            val result = prepare(backend(), ImagePreparationInput.Gallery(acquisition(), uri.toString()))
            assertTrue(result.isFailure)
            assertTrue((result.exceptionOrNull() as ImagePreparationException).reason in
                listOf(ImagePreparationError.Unsupported, ImagePreparationError.Decode))
            assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        }
    }
    @Test fun actualContentNotProviderMimeOrNameDeterminesSupportedFormat() {
        val bytes = encoded(jpeg = true).readBytes(); val uri = store(bytes, "image/png")
        val image = prepare(backend(), ImagePreparationInput.Gallery(acquisition(), uri.toString())).getOrThrow()
        try { assertEquals(PreparedImageFormat.Jpeg, image.info.format) } finally { discard(image) }
    }
    @Test fun cancellationAndOversizeReadsCloseBorrowedStreamsOffMain() {
        val bytes = encoded().readBytes()
        for (cancel in listOf(false, true)) {
            val directory = File(context.cacheDir, "selected_images_v1")
            val previousFiles = directory.list()?.toSet().orEmpty()
            val closed = AtomicBoolean(); val flag = AtomicBoolean()
            val service = AndroidImagePreparation(context, io, main,
                if (cancel) ImageLimits() else ImageLimits(maxBytes = 8)) {
                assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
                object : ByteArrayInputStream(bytes) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        if (cancel) flag.set(true)
                        return super.read(buffer, offset, length)
                    }
                    override fun close() { closed.set(true); super.close() }
                }
            }
            val failure = prepare(service, ImagePreparationInput.Gallery(acquisition(), "content://synthetic/stream"), flag).exceptionOrNull()
            if (cancel) assertTrue(failure is java.util.concurrent.CancellationException)
            else assertEquals(ImagePreparationError.TooLarge, (failure as ImagePreparationException).reason)
            assertTrue(closed.get())
            assertEquals("Failed/cancelled copies must not remain", previousFiles, directory.list()?.toSet().orEmpty())
        }
    }
    @Test fun readPermissionFailureIsExplicitAndDoesNotPublishAnImage() {
        val service = AndroidImagePreparation(context, io, main) { throw SecurityException("Synthetic revoked grant") }
        val result = prepare(service, ImagePreparationInput.Gallery(acquisition(), "content://synthetic/revoked"))
        assertEquals(ImagePreparationError.Permission, (result.exceptionOrNull() as ImagePreparationException).reason)
    }
    @Test fun packagedManifestDoesNotRequestBroadStoragePermissions() {
        @Suppress("DEPRECATION")
        val permissions = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertTrue(permissions.none { it in setOf("android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_VISUAL_USER_SELECTED") })
    }
    @Test fun cameraAndGalleryPreparedImagesExecuteTheRealProductionAnalysisPipeline() {
        val fixture = encoded(96, 64, 6, jpeg = true)
        val bytes = fixture.readBytes()
        val captured = camera(fixture)
        val uri = store(bytes, "image/jpeg")
        val service = AndroidScannerAnalysis(context)
        val images = listOf(
            prepare(backend(), ImagePreparationInput.Camera(captured)).getOrThrow(),
            prepare(backend(), ImagePreparationInput.Gallery(acquisition(), uri.toString())).getOrThrow())
        try {
            val results = images.map { image ->
                lateinit var future: java.util.concurrent.CompletableFuture<com.freshcheck.app.ai.PredictionResult>
                InstrumentationRegistry.getInstrumentation().runOnMainSync { future = service.analyze(image) }
                val prediction = future.get(90, TimeUnit.SECONDS) as com.freshcheck.app.ai.PredictionResult.Success
                val submission = realSubmission(image.info, prediction)
                assertFalse(submission.result.isDemo)
                assertEquals(image.info.acquisition.request, submission.request)
                assertEquals(image.info.acquisition.acquiredAt, submission.scannedAt)
                assertArrayEquals(bytes, image.originalFile.readBytes())
                prediction.scores
            }
            assertEquals(results[0], results[1])
        } finally { service.close(); images.forEach(::discard) }
    }
    @Test fun productionAnalysisRejectsMissingPixelsWithoutAFallbackPrediction() {
        val service = AndroidScannerAnalysis(context)
        try {
            val image = SyntheticPreparedImage(ImagePreparationInput.Gallery(acquisition(), "content://synthetic/no-pixels"))
            val result = service.analyze(image).get(30, TimeUnit.SECONDS) as com.freshcheck.app.ai.PredictionResult.Failure
            assertEquals(com.freshcheck.app.ai.PredictionResult.FailureReason.INVALID_INPUT, result.reason)
        } finally { service.close() }
    }
    @Test @SdkSuppress(minSdkVersion = 33) fun pickerContractUsesOneImageWithoutAllowMultiple() {
        val intent = ActivityResultContracts.PickVisualMedia().createIntent(context,
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        assertEquals(MediaStore.ACTION_PICK_IMAGES, intent.action)
        assertEquals("image/*", intent.type)
        assertFalse(intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
    }
}
