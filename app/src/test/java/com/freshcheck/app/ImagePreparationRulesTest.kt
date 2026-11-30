package com.freshcheck.app

import com.freshcheck.app.ui.scan.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class ImagePreparationRulesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun streamingCopyPreservesBytesAndHonorsInclusiveByteLimit() {
        val bytes = ByteArray(8193) { (it % 251).toByte() }
        val output = ByteArrayOutputStream()
        val result = copyBoundedImage(ByteArrayInputStream(bytes), output, bytes.size.toLong(), AtomicBoolean())
        assertArrayEquals(bytes, output.toByteArray()); assertEquals(bytes.size.toLong(), result.first)
        assertEquals(64, result.second.length)
        try {
            copyBoundedImage(ByteArrayInputStream(bytes), ByteArrayOutputStream(), bytes.size - 1L, AtomicBoolean())
            fail("Oversize input must fail")
        } catch (failure: ImagePreparationException) { assertEquals(ImagePreparationError.TooLarge, failure.reason) }
    }
    @Test fun cancellationAndEmptyInputCannotLookLikeSuccessfulPreparation() {
        try {
            copyBoundedImage(ByteArrayInputStream(byteArrayOf(1)), ByteArrayOutputStream(), 10, AtomicBoolean(true))
            fail("Must cancel")
        } catch (_: java.util.concurrent.CancellationException) { }
        try {
            copyBoundedImage(ByteArrayInputStream(byteArrayOf()), ByteArrayOutputStream(), 10, AtomicBoolean())
            fail("Empty input must fail")
        } catch (failure: ImagePreparationException) { assertEquals(ImagePreparationError.Decode, failure.reason) }
    }
    @Test fun decodedBoundsUseCeilingAndStayWithinPerBitmapLimits() {
        assertEquals(1, imageSampleSize(1024, 1024, ImageLimits()))
        assertEquals(2, imageSampleSize(1025, 1, ImageLimits()))
        assertEquals(32, imageSampleSize(32768, 1, ImageLimits()))
        assertEquals(4, imageSampleSize(2048, 1024, ImageLimits(decodedPixels = 200_000)))
    }
    @Test fun dimensionAndPixelChecksRejectOverflowAndInvalidBoundsBeforeDecode() {
        listOf(0 to 1, 1 to -1, Int.MAX_VALUE to Int.MAX_VALUE, 20000 to 20000).forEach { (w, h) ->
            try { imageSampleSize(w, h, ImageLimits()); fail("Invalid bounds accepted") }
            catch (_: ImagePreparationException) { }
        }
    }
    @Test fun allEightExifTransformsMapPixelCentersToTheExpectedUprightRaster() {
        val expected = listOf(intArrayOf(0,1,2,3,4,5), intArrayOf(2,1,0,5,4,3),
            intArrayOf(5,4,3,2,1,0), intArrayOf(3,4,5,0,1,2), intArrayOf(0,3,1,4,2,5),
            intArrayOf(3,0,4,1,5,2), intArrayOf(5,2,4,1,3,0), intArrayOf(2,5,1,4,0,3))
        for (orientation in 1..8) {
            val transform = exifTransform(3, 2, orientation)
            val pixels = IntArray(6) { -1 }
            for (y in 0..1) for (x in 0..2) {
                val matrix = transform.values
                val outX = (matrix[0] * (x + .5f) + matrix[1] * (y + .5f) + matrix[2]).toInt()
                val outY = (matrix[3] * (x + .5f) + matrix[4] * (y + .5f) + matrix[5]).toInt()
                pixels[outY * transform.width + outX] = y * 3 + x
            }
            assertArrayEquals("EXIF $orientation", expected[orientation - 1], pixels)
        }
    }
    @Test fun containerChecksIgnoreExtensionAndRejectUnsupportedOrTrailingData() {
        val jpeg = temporary.newFile("misleading.png").apply { writeBytes(byteArrayOf(-1, -40, -1, 0, -1, -39)) }
        assertEquals(PreparedImageFormat.Jpeg, imageContainer(jpeg))
        jpeg.appendBytes(byteArrayOf(0))
        try { imageContainer(jpeg); fail("Trailing bytes accepted") }
        catch (failure: ImagePreparationException) { assertEquals(ImagePreparationError.Decode, failure.reason) }
        val unsupported = temporary.newFile("fake.jpg").apply { writeText("GIF89a-synthetic") }
        try { imageContainer(unsupported); fail("GIF accepted") }
        catch (failure: ImagePreparationException) { assertEquals(ImagePreparationError.Unsupported, failure.reason) }
    }
}
