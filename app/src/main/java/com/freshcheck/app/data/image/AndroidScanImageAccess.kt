package com.freshcheck.app.data.image

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import android.system.ErrnoException
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

internal class AndroidScanImageSource(private val resolver: ContentResolver) : ScanImageSource {
    override fun open(uri: String): InputStream =
        resolver.openInputStream(Uri.parse(uri)) ?: throw FileNotFoundException("Image source has no stream.")
}

internal class AndroidScanImageInspector : ScanImageInspector {
    override fun isDecodable(file: File, format: ScanImageFormat, config: ScanImageConfig): Boolean {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (bounds.outMimeType != format.mimeType || width <= 0 || height <= 0 ||
                width > config.maxDimension || height > config.maxDimension ||
                width.toLong() * height > config.maxPixels) return false
            var sample = 1
            while (width / sample > 512 || height / sample > 512) sample *= 2
            val validation = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                inSampleSize = sample
                inScaled = false
            }) ?: return false
            validation.recycle() // Temporary decode only. The stored bytes are never changed.
            true
        } catch (_: RuntimeException) { false }
    }
}

internal fun androidStorageFull(error: IOException): Boolean {
    var cause: Throwable? = error
    val visited = mutableSetOf<Throwable>()
    while (cause != null && visited.add(cause)) {
        if (cause is ErrnoException && (cause.errno == OsConstants.ENOSPC || cause.errno == OsConstants.EDQUOT)) return true
        cause = cause.cause
    }
    return false
}
