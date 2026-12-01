package com.freshcheck.app.ui.scan

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** Encoded limits match Member 3; decoded images have a stricter per-bitmap memory bound. */
data class ImageLimits(
    val maxBytes: Long = 20L * 1024 * 1024,
    val maxDimension: Int = 32768,
    val maxPixels: Long = 100_000_000,
    val decodedEdge: Int = 1024,
    val decodedPixels: Long = 1024L * 1024
) {
    init {
        require(maxBytes > 0 && maxDimension in 1..32768 && maxPixels > 0)
        require(decodedEdge in 1..1024 && decodedPixels in 1..(1024L * 1024))
    }
}

enum class AcquisitionSource { Camera, Gallery }
enum class PreparedImageFormat(val mime: String) { Jpeg("image/jpeg"), Png("image/png") }
data class ImageAcquisition(val request: ScanRequest, val token: String,
    val source: AcquisitionSource, val acquiredAt: Instant)
data class PreparedImageInfo(val acquisition: ImageAcquisition, val format: PreparedImageFormat,
    val byteCount: Long, val sha256: String, val sourceWidth: Int, val sourceHeight: Int,
    val width: Int, val height: Int, val exifOrientation: Int)

enum class ImagePreparationError(val message: String) {
    Picker("The photo picker could not open. Try again."),
    Permission("This photo cannot be read. Select it again or choose another photo."),
    Unreadable("This photo could not be read. Choose another photo."),
    Unsupported("Choose a JPEG or PNG photo. Other image formats are not supported yet."),
    TooLarge("This photo is too large. Choose one under 20 MiB with smaller dimensions."),
    Decode("This photo could not be decoded. Choose a complete, undamaged JPEG or PNG."),
    Storage("The photo could not be prepared. Check available storage and try again.")
}
internal class ImagePreparationException(val reason: ImagePreparationError,
    cause: Throwable? = null, val cleanupPending: Boolean = false) : Exception(reason.message, cause)

/** No bitmap/large byte arrays in UI snapshots or saved-instance state. */
data class ImagePreparationState(val pickerOpen: Boolean = false, val isPreparing: Boolean = false,
    val image: PreparedImageInfo? = null, val error: ImagePreparationError? = null,
    val cleanupPending: Boolean = false)

/** The recipient owns both original bytes and prepared pixels until asynchronous discard. */
internal interface PreparedScanImage {
    val info: PreparedImageInfo
    val originalFile: File
    fun discard(): CompletableFuture<Unit>
}

internal sealed interface ImagePreparationInput {
    val acquisition: ImageAcquisition
    data class Gallery(override val acquisition: ImageAcquisition, val uri: String) : ImagePreparationInput
    data class Camera(val image: CapturedImage) : ImagePreparationInput {
        override val acquisition = ImageAcquisition(image.request, image.operationToken,
            AcquisitionSource.Camera, image.capturedAt)
    }
}

/** Owns a transferred camera input after invocation. Completion is once, on main, including cancellation. */
internal fun interface ImagePreparationBackend {
    fun prepare(input: ImagePreparationInput, cancelled: AtomicBoolean,
        completion: (Result<PreparedScanImage>) -> Unit)
}

internal fun checkImageCancellation(cancelled: AtomicBoolean) {
    if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException("Image preparation cancelled")
}

/** Streaming byte limit; never trusts MIME, provider size, display name or filename extension. */
internal fun copyBoundedImage(input: InputStream, output: OutputStream, limit: Long,
    cancelled: AtomicBoolean): Pair<Long, String> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(8192)
    var count = 0L
    while (true) {
        checkImageCancellation(cancelled)
        val read = input.read(buffer)
        checkImageCancellation(cancelled)
        if (read < 0) break
        if (read == 0) continue
        if (count > limit - read) throw ImagePreparationException(ImagePreparationError.TooLarge)
        output.write(buffer, 0, read)
        digest.update(buffer, 0, read)
        count += read
    }
    checkImageCancellation(cancelled)
    if (count == 0L) throw ImagePreparationException(ImagePreparationError.Decode)
    return count to digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** Same standalone container boundaries required by Member 3's managed image importer. */
internal fun imageContainer(file: File): PreparedImageFormat = RandomAccessFile(file, "r").use { stream ->
    val size = stream.length()
    if (size < 4) throw ImagePreparationException(ImagePreparationError.Unsupported)
    val header = ByteArray(minOf(8L, size).toInt()).also { stream.readFully(it) }
    if (header[0] == 0xff.toByte() && header[1] == 0xd8.toByte() && header[2] == 0xff.toByte()) {
        stream.seek(size - 2)
        if (stream.readUnsignedByte() != 255 || stream.readUnsignedByte() != 217)
            throw ImagePreparationException(ImagePreparationError.Decode)
        return@use PreparedImageFormat.Jpeg
    }
    val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    if (size >= 20 && header.contentEquals(png)) {
        val end = byteArrayOf(0, 0, 0, 0, 0x49, 0x45, 0x4e, 0x44, 0xae.toByte(), 0x42, 0x60, 0x82.toByte())
        stream.seek(size - end.size)
        val actual = ByteArray(end.size).also { stream.readFully(it) }
        if (!actual.contentEquals(end)) throw ImagePreparationException(ImagePreparationError.Decode)
        return@use PreparedImageFormat.Png
    }
    throw ImagePreparationException(ImagePreparationError.Unsupported)
}

internal fun imageSampleSize(width: Int, height: Int, limits: ImageLimits): Int {
    if (width <= 0 || height <= 0) throw ImagePreparationException(ImagePreparationError.Decode)
    if (width > limits.maxDimension || height > limits.maxDimension || width.toLong() * height > limits.maxPixels)
        throw ImagePreparationException(ImagePreparationError.TooLarge)
    var sample = 1
    fun side(value: Int) = (value + sample - 1) / sample
    while (side(width) > limits.decodedEdge || side(height) > limits.decodedEdge ||
        side(width).toLong() * side(height) > limits.decodedPixels) sample *= 2
    return sample
}

internal data class ExifTransform(val width: Int, val height: Int, val values: FloatArray)

/** Pixel-edge transforms for all eight EXIF orientations, including transpose/transverse. */
internal fun exifTransform(width: Int, height: Int, orientation: Int): ExifTransform {
    require(width > 0 && height > 0)
    val w = width.toFloat(); val h = height.toFloat()
    val values = when (orientation) {
        0, 1 -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)
        2 -> floatArrayOf(-1f, 0f, w, 0f, 1f, 0f)
        3 -> floatArrayOf(-1f, 0f, w, 0f, -1f, h)
        4 -> floatArrayOf(1f, 0f, 0f, 0f, -1f, h)
        5 -> floatArrayOf(0f, 1f, 0f, 1f, 0f, 0f)
        6 -> floatArrayOf(0f, -1f, h, 1f, 0f, 0f)
        7 -> floatArrayOf(0f, -1f, h, -1f, 0f, w)
        8 -> floatArrayOf(0f, 1f, 0f, -1f, 0f, w)
        else -> throw ImagePreparationException(ImagePreparationError.Decode)
    }
    return ExifTransform(if (orientation in 5..8) height else width,
        if (orientation in 5..8) width else height, values + floatArrayOf(0f, 0f, 1f))
}
