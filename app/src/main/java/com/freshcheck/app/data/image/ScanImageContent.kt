package com.freshcheck.app.data.image

import java.io.File
import java.io.RandomAccessFile

/** Container checks plus Android decoder validation; extensions/provider MIME are never trusted. */
internal fun supportedContainer(file: File): ScanImageFormat? = RandomAccessFile(file, "r").use { input ->
    val size = input.length()
    if (size < 4) return null
    val start = ByteArray(minOf(size, 8).toInt())
    input.readFully(start)
    if (start[0] == 0xff.toByte() && start[1] == 0xd8.toByte() && start[2] == 0xff.toByte()) {
        input.seek(size - 2)
        return if (input.readUnsignedByte() == 0xff && input.readUnsignedByte() == 0xd9)
            ScanImageFormat.Jpeg else null
    }
    val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    val end = byteArrayOf(0, 0, 0, 0, 0x49, 0x45, 0x4e, 0x44, 0xae.toByte(), 0x42, 0x60, 0x82.toByte())
    if (size < 20 || !start.contentEquals(png)) return null
    input.seek(size - end.size)
    val tail = ByteArray(end.size)
    input.readFully(tail)
    if (tail.contentEquals(end)) ScanImageFormat.Png else null
}

internal fun interface ScanImageSource {
    fun open(uri: String): java.io.InputStream
}
internal fun interface ScanImageInspector {
    /** Read-only validation. Must not rotate, resize, re-encode or write the original bytes. */
    fun isDecodable(file: File, format: ScanImageFormat, config: ScanImageConfig): Boolean
}

internal class ImageStoreFailure(val code: ScanImageError, message: String) : java.io.IOException(message)
