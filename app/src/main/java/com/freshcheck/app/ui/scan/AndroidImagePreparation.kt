package com.freshcheck.app.ui.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** Published pixels are read-only. Framework-held bitmap references must never be recycled early. */
internal class PreparedBitmapImage(
    override val info: PreparedImageInfo,
    override val originalFile: File,
    bitmap: Bitmap,
    private val io: Executor,
    private val main: Executor,
    private val releaseOriginal: () -> CompletableFuture<Unit>
) : PreparedScanImage {
    @Volatile private var pixels: Bitmap? = bitmap
    private var deletion: CompletableFuture<Unit>? = null
    fun bitmapOrNull(): Bitmap? = pixels

    @Synchronized override fun discard(): CompletableFuture<Unit> {
        deletion?.let { return it }
        return CompletableFuture<Unit>().also { result ->
            deletion = result
            io.execute {
                // Release our reference. Compose/rendering may still hold the previous frame;
                // let Android reclaim published pixels rather than recycling under its Canvas.
                pixels = null
                try {
                    releaseOriginal().whenComplete { _, failure -> main.execute {
                        if (failure == null) result.complete(Unit) else result.completeExceptionally(failure)
                    } }
                } catch (failure: Exception) { main.execute { result.completeExceptionally(failure) } }
            }
        }
    }
}

/** No IO in construction. The supplied IO executor is serial and outlives disposed UI owners. */
internal class AndroidImagePreparation(
    context: Context,
    private val io: Executor,
    private val main: Executor,
    private val limits: ImageLimits = ImageLimits(),
    private val openSource: (Uri) -> java.io.InputStream? = {
        context.applicationContext.contentResolver.openInputStream(it)
    }
) : ImagePreparationBackend {
    private val app = context.applicationContext
    private val owned = mutableSetOf<File>() // Only accessed on io.

    override fun prepare(input: ImagePreparationInput, cancelled: AtomicBoolean,
        completion: (Result<PreparedScanImage>) -> Unit) {
        io.execute {
            var local: File? = null
            var ready: Bitmap? = null
            val result: Result<PreparedScanImage> = try {
                checkImageCancellation(cancelled)
                val original: File
                val countAndHash: Pair<Long, String>
                when (input) {
                    is ImagePreparationInput.Gallery -> {
                        val uri = input.uri.toUri()
                        if (uri.scheme != "content") throw ImagePreparationException(ImagePreparationError.Unreadable)
                        original = allocate()
                        local = original
                        val source = openSource(uri)
                            ?: throw ImagePreparationException(ImagePreparationError.Unreadable)
                        countAndHash = source.use { borrowed -> FileOutputStream(original).use { destination ->
                            copyBoundedImage(borrowed, destination, limits.maxBytes, cancelled).also {
                                destination.flush(); destination.fd.sync()
                            }
                        } }
                    }
                    is ImagePreparationInput.Camera -> {
                        original = input.image.file
                        if (original.length() > limits.maxBytes) throw ImagePreparationException(ImagePreparationError.TooLarge)
                        countAndHash = original.inputStream().use {
                            copyBoundedImage(it, object : java.io.OutputStream() {
                                override fun write(value: Int) = Unit
                                override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
                            }, limits.maxBytes, cancelled)
                        }
                    }
                }
                checkImageCancellation(cancelled)
                val format = imageContainer(original)
                val decoded = decodeOriented(original, format, cancelled)
                ready = decoded.bitmap
                checkImageCancellation(cancelled)
                val info = PreparedImageInfo(input.acquisition, format, countAndHash.first, countAndHash.second,
                    decoded.sourceWidth, decoded.sourceHeight, decoded.bitmap.width, decoded.bitmap.height, decoded.orientation)
                val prepared = PreparedBitmapImage(info, original, decoded.bitmap, io, main) {
                    when (input) {
                        is ImagePreparationInput.Camera -> input.image.discard()
                        is ImagePreparationInput.Gallery -> {
                            val done = CompletableFuture<Unit>()
                            try { deleteOwned(original); done.complete(Unit) }
                            catch (failure: Exception) { done.completeExceptionally(failure) }
                            done
                        }
                    }
                }
                ready = null // Ownership passes to the prepared resource, then the controller.
                local = null
                Result.success(prepared)
            } catch (failure: Exception) {
                var cleanupPending = false
                local?.let { file -> try { deleteOwned(file) } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup); cleanupPending = true
                } }
                (input as? ImagePreparationInput.Camera)?.image?.discard()
                val mapped = when (failure) {
                    is java.util.concurrent.CancellationException -> failure
                    is ImagePreparationException -> ImagePreparationException(failure.reason, failure, cleanupPending)
                    is SecurityException -> ImagePreparationException(ImagePreparationError.Permission, failure, cleanupPending)
                    else -> ImagePreparationException(ImagePreparationError.Unreadable, failure, cleanupPending)
                }
                if (failure !is java.util.concurrent.CancellationException)
                    Log.w("FreshCheckImages", "Image preparation failed", mapped)
                Result.failure(mapped)
            } finally { ready?.recycle() }
            main.execute { completion(result) }
        }
    }

    private fun allocate(): File {
        try {
            val requested = File(app.cacheDir, "selected_images_v1")
            check(!Files.isSymbolicLink(requested.toPath()))
            val root = requested.canonicalFile
            if (!root.isDirectory && !root.mkdirs()) throw java.io.IOException("Cannot create image directory")
            check(!Files.isSymbolicLink(requested.toPath()) && requested.canonicalFile == root)
            return File.createTempFile("image-", ".source", root).also { owned += it }
        } catch (failure: Exception) { throw ImagePreparationException(ImagePreparationError.Storage, failure) }
    }

    private fun deleteOwned(file: File) {
        require(file in owned && file.canonicalFile == file.absoluteFile && !Files.isSymbolicLink(file.toPath()))
        try { Files.deleteIfExists(file.toPath()); owned -= file }
        catch (failure: Exception) { Log.w("FreshCheckImages", "Temporary image cleanup failed", failure); throw failure }
    }

    private data class Decoded(val bitmap: Bitmap, val sourceWidth: Int, val sourceHeight: Int, val orientation: Int)

    private fun decodeOriented(file: File, format: PreparedImageFormat, cancelled: AtomicBoolean): Decoded {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        if (options.outMimeType != format.mime) throw ImagePreparationException(ImagePreparationError.Decode)
        val width = options.outWidth; val height = options.outHeight
        val sample = imageSampleSize(width, height, limits)
        val orientation = file.inputStream().use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
        exifTransform(1, 1, orientation) // Validate the tag before allocating pixels.
        checkImageCancellation(cancelled)
        options.apply {
            inJustDecodeBounds = false; inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        val source = BitmapFactory.decodeFile(file.path, options)
            ?: throw ImagePreparationException(ImagePreparationError.Decode)
        var output: Bitmap? = null
        try {
            if (source.width > limits.decodedEdge || source.height > limits.decodedEdge ||
                source.width.toLong() * source.height > limits.decodedPixels ||
                source.allocationByteCount.toLong() > limits.decodedPixels * 4L)
                throw ImagePreparationException(ImagePreparationError.TooLarge)
            checkImageCancellation(cancelled)
            val transform = exifTransform(source.width, source.height, orientation)
            val upright = createBitmap(transform.width, transform.height, Bitmap.Config.ARGB_8888)
            output = upright
            val matrix = Matrix().apply { setValues(transform.values) }
            Canvas(upright).drawBitmap(source, matrix, Paint().apply { isFilterBitmap = false })
            checkImageCancellation(cancelled)
            output = null
            return Decoded(upright, width, height, orientation)
        } finally { source.recycle(); output?.recycle() }
    }
}
