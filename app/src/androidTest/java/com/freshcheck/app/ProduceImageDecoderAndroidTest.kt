package com.freshcheck.app

import android.net.Uri
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.freshcheck.app.ui.components.decodeProduceBitmap
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.util.concurrent.CancellationException

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29) // Isolated ContentResolver.wrap fixture; all cases run on API 37.
class ProduceImageDecoderAndroidTest {
    private lateinit var fixture: ProduceOrientationFixture
    @Before fun setup() { fixture = ProduceOrientationFixture(InstrumentationRegistry.getInstrumentation().targetContext) }
    @After fun cleanup() { fixture.close() }

    private fun orientation(value: Int) = runBlocking<Unit> {
        for (jpeg in listOf(false, true)) {
            val sample = fixture.sample(value, jpeg)
            val raw = fixture.raw(sample)
            val display = requireNotNull(fixture.decode(sample))
            try {
                fixture.assertPixels(display, raw, value)
                assertFalse(display.isRecycled)
                fixture.unchanged(sample)
            } finally { raw.recycle(); display.recycle() } // Neither test bitmap was published to Compose.
        }
    }
    @Test fun exif1Normal() { orientation(1) }
    @Test fun exif2FlipHorizontal() { orientation(2) }
    @Test fun exif3Rotate180() { orientation(3) }
    @Test fun exif4FlipVertical() { orientation(4) }
    @Test fun exif5Transpose() { orientation(5) }
    @Test fun exif6Rotate90() { orientation(6) }
    @Test fun exif7Transverse() { orientation(7) }
    @Test fun exif8Rotate270() { orientation(8) }

    @Test fun absentAndUndefinedExifKeepTheOriginalRaster() = runBlocking<Unit> {
        for (orientation in listOf(null, 0)) {
            val sample = fixture.sample(orientation)
            val raw = fixture.raw(sample)
            val display = requireNotNull(fixture.decode(sample))
            try { fixture.assertPixels(display, raw, 1); fixture.unchanged(sample) }
            finally { raw.recycle(); display.recycle() }
        }
    }

    @Test fun downsamplingRemainsBoundedAfterAxisSwapping() = runBlocking<Unit> {
        val sample = fixture.sample(6, width = 4097, height = 257)
        val display = requireNotNull(fixture.decode(sample))
        try {
            assertTrue(display.width < display.height)
            assertTrue(display.width <= 1024 && display.height <= 1024)
            assertTrue(display.width.toLong() * display.height <= 1024L * 1024)
            assertTrue(display.allocationByteCount <= 4 * 1024 * 1024)
            fixture.unchanged(sample)
        } finally { display.recycle() }
    }

    @Test fun cancellationAfterDecodePropagatesAndClosesAllBorrowedStreams() = runBlocking<Unit> {
        val sample = fixture.sample(7, jpeg = true)
        var opened = 0
        var closed = 0
        var checks = 0
        val cancelled = CancellationException("SYNTHETIC decode cancellation")
        try {
            withContext(Dispatchers.IO) {
                decodeProduceBitmap(sample.uri, {
                    assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
                    opened++
                    object : FilterInputStream(ByteArrayInputStream(sample.bytes)) {
                        override fun close() { closed++; super.close() }
                    }
                }, { if (++checks == 4) throw cancelled })
            }
            fail("Cancellation must not become a fallback or success")
        } catch (actual: CancellationException) { assertSame(cancelled, actual) }
        assertEquals(3, opened)
        assertEquals(opened, closed)
        fixture.unchanged(sample)
    }

    @Test fun unsupportedAndCorruptSourcesKeepFallbackAndCloseTheStream() {
        var opened = 0
        var closed = 0
        fun decode(uri: String?) = decodeProduceBitmap(uri, {
            opened++
            object : FilterInputStream(ByteArrayInputStream("SYNTHETIC corrupt data".toByteArray())) {
                override fun close() { closed++; super.close() }
            }
        }, {})
        assertNull(decode(null))
        assertNull(decode("https://example.invalid/photo.jpg"))
        assertEquals(0, opened)
        assertNull(decode("content://synthetic/corrupt"))
        assertEquals(1, opened)
        assertEquals(opened, closed)
        assertNull(decodeProduceBitmap("file:///synthetic/missing.jpg", { null }, {}))
    }

    @Test fun invalidExifReturnsFallbackWithoutChangingRegisteredBytesOrRoom() = runBlocking<Unit> {
        val sample = fixture.sample(9, jpeg = true)
        assertNull(fixture.decode(sample))
        fixture.unchanged(sample)
    }

    @Test fun recreatedProviderAndDecoderKeepTheSameUriPixelsAndRoomRecord() = runBlocking<Unit> {
        val sample = fixture.sample(8, jpeg = true)
        val first = requireNotNull(fixture.decode(sample))
        try {
            fixture.recreateProvider()
            val second = requireNotNull(fixture.decode(sample))
            try {
                assertTrue(first.sameAs(second))
                fixture.unchanged(sample)
                assertEquals(Uri.parse(sample.uri).toString(), sample.row.imageUri)
            } finally { second.recycle() }
        } finally { first.recycle() }
    }
}
