package com.freshcheck.app.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import com.freshcheck.app.ui.scan.ImageLimits
import com.freshcheck.app.ui.scan.exifTransform
import com.freshcheck.app.ui.scan.imageSampleSize
import java.io.InputStream
import java.util.concurrent.CancellationException

/**
 * Display-only decode of borrowed local bytes. Caller runs on IO and supplies cancellation checks.
 * Reopen streams because managed provider pipes need not seek/reset. No write, import or URI change.
 * Shares the existing, tested EXIF geometry and bounded sampling policy without changing scanning.
 */
internal fun decodeProduceBitmap(
    uri: String?,
    open: (Uri) -> InputStream?,
    checkActive: () -> Unit
): Bitmap? {
    var source: Bitmap? = null
    var output: Bitmap? = null
    try {
        checkActive()
        val parsed = uri?.let(Uri::parse) ?: return null
        if (parsed.scheme !in setOf("content", "file")) return null
        val limits = ImageLimits()
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val bounds = open(parsed) ?: return null
        bounds.use { BitmapFactory.decodeStream(it, null, options) }
        val sample = imageSampleSize(options.outWidth, options.outHeight, limits)
        checkActive()
        val orientation = open(parsed)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: return null
        exifTransform(1, 1, orientation) // Reject unsupported tags before allocating pixels.
        checkActive()
        options.apply {
            inJustDecodeBounds = false
            inSampleSize = sample
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = open(parsed)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        source = decoded
        if (decoded.width > limits.decodedEdge || decoded.height > limits.decodedEdge ||
            decoded.width.toLong() * decoded.height > limits.decodedPixels ||
            decoded.allocationByteCount.toLong() > limits.decodedPixels * 4L) return null
        checkActive()
        if (orientation == ExifInterface.ORIENTATION_UNDEFINED || orientation == ExifInterface.ORIENTATION_NORMAL) {
            source = null // Transfer ownership. This bitmap may now be held by Compose/RenderThread.
            return decoded
        }
        val transform = exifTransform(decoded.width, decoded.height, orientation)
        val upright = createBitmap(transform.width, transform.height, Bitmap.Config.ARGB_8888)
        output = upright
        Canvas(upright).drawBitmap(decoded, Matrix().apply { setValues(transform.values) },
            Paint().apply { isFilterBitmap = false })
        checkActive()
        output = null // Transfer only the display bitmap; the encoded original remains unchanged.
        return upright
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null // Existing labelled illustration for missing, unreadable or corrupt images.
    } finally {
        // Only unpublished intermediates are recycled. Returned bitmaps are left to Android/GC,
        // even if cancellation drops a result during IO-to-main dispatch or composition disposal.
        source?.recycle()
        output?.recycle()
    }
}
