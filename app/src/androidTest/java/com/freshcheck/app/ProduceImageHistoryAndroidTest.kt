package com.freshcheck.app

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.freshcheck.app.data.mapper.toHistory
import com.freshcheck.app.ui.components.ProduceImage
import com.freshcheck.app.ui.history.HistoryFlow
import com.freshcheck.app.ui.theme.FreshCheckTheme
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/** Production rendering/screens with synthetic fixture directories and in-memory Room only. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29) // Isolated ContentResolver.wrap fixture; all cases run on API 37.
class ProduceImageHistoryAndroidTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var fixture: ProduceOrientationFixture
    private var visible by mutableStateOf(true)
    private var dark by mutableStateOf(false)
    @Before fun setup() { fixture = ProduceOrientationFixture(InstrumentationRegistry.getInstrumentation().targetContext) }
    @After fun cleanup() {
        compose.runOnIdle { visible = false }
        compose.waitForIdle()
        fixture.close()
    }

    @Composable private fun FixtureContent(context: Context = fixture.context, content: @Composable () -> Unit) {
        if (visible) CompositionLocalProvider(LocalContext provides context) {
            FreshCheckTheme(darkTheme = dark, content = content)
        }
    }

    private fun loaded(description: String) {
        compose.waitUntil(10000) {
            compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertDisplayedPixels(sample: ProduceOrientationFixture.Sample, orientation: Int, description: String) {
        loaded(description)
        val image = compose.onNodeWithContentDescription(description).captureToImage().toPixelMap()
        val raw = fixture.raw(sample)
        try {
            val width = if (orientation in 5..8) 64 else 96
            val height = if (orientation in 5..8) 96 else 64
            val scale = min(image.width.toFloat() / width, image.height.toFloat() / height)
            val left = (image.width - width * scale) / 2
            val top = (image.height - height * scale) / 2
            val columns = width / 32
            fixture.expected(orientation).forEachIndexed { index, source ->
                val expected = raw.getPixel(source % 3 * 32 + 16, source / 3 * 32 + 16)
                val actual = image[(left + (index % columns * 32 + 16) * scale).toInt(),
                    (top + (index / columns * 32 + 16) * scale).toInt()].toArgb()
                assertEquals("red tile $index", Color.red(expected).toDouble(), Color.red(actual).toDouble(), 12.0)
                assertEquals("green tile $index", Color.green(expected).toDouble(), Color.green(actual).toDouble(), 12.0)
                assertEquals("blue tile $index", Color.blue(expected).toDouble(), Color.blue(actual).toDouble(), 12.0)
            }
        } finally { raw.recycle() } // Only the unpublished oracle bitmap.
    }

    @Test fun historyThumbnailAndDetailUseUprightPixelsWithoutChangingSavedData() = runBlocking<Unit> {
        val sample = fixture.sample(6, jpeg = true)
        val record = sample.row.toHistory(ZoneOffset.UTC)
        val description = "Scan of ${record.name}"
        compose.setContent { FixtureContent { HistoryFlow(listOf(record), {}, {}) } }
        loaded(description)
        compose.onNodeWithContentDescription(description).performScrollTo()
        assertDisplayedPixels(sample, 6, description)
        compose.onNodeWithText("View scan · ${record.name}").performScrollTo().performClick()
        loaded(description)
        compose.onNodeWithContentDescription(description).performScrollTo()
        assertDisplayedPixels(sample, 6, description)
        fixture.unchanged(sample)
    }

    @Test fun historyDetailRestoresFromSameRoomRecordAndRecreatedProvider() = runBlocking<Unit> {
        val sample = fixture.sample(7, jpeg = true)
        val record = sample.row.toHistory(ZoneOffset.UTC)
        val description = "Scan of ${record.name}"
        val restoration = StateRestorationTester(compose)
        restoration.setContent { FixtureContent { HistoryFlow(listOf(record), {}, {}) } }
        loaded(description)
        compose.onNodeWithText("View scan · ${record.name}").performScrollTo().performClick()
        loaded(description)
        fixture.recreateProvider()
        restoration.emulateSavedInstanceStateRestore()
        loaded(description)
        compose.onNodeWithContentDescription(description).performScrollTo()
        assertDisplayedPixels(sample, 7, description)
        compose.onNodeWithText("Mode · Before Buying").assertExists()
        fixture.unchanged(sample)
    }

    @Test fun orientationIsUnchangedByLightAndDarkTheme() = runBlocking<Unit> {
        val sample = fixture.sample(8)
        compose.setContent { FixtureContent { ProduceImage(sample.uri, "SYNTHETIC themed photo", Modifier.size(192.dp)) } }
        assertDisplayedPixels(sample, 8, "SYNTHETIC themed photo")
        compose.runOnIdle { dark = true }
        assertDisplayedPixels(sample, 8, "SYNTHETIC themed photo")
        fixture.unchanged(sample)
    }

    @Test fun missingAndCorruptManagedFixturesKeepTheLabelledFallbackAndRoomRecord() = runBlocking<Unit> {
        val corrupt = fixture.sample(6)
        val missing = fixture.sample(6, jpeg = true)
        val damaged = byteArrayOf(1, 2, 3)
        fixture.managed(corrupt).writeBytes(damaged) // Fault injection only in this test's directory.
        check(fixture.managed(missing).delete())
        var uri by mutableStateOf<String?>(corrupt.uri)
        compose.setContent { FixtureContent { ProduceImage(uri, "SYNTHETIC unavailable photo", Modifier.size(192.dp)) } }
        loaded("SYNTHETIC unavailable photo · illustration placeholder")
        compose.runOnIdle { uri = missing.uri }
        loaded("SYNTHETIC unavailable photo · illustration placeholder")
        compose.runOnIdle { uri = null }
        loaded("SYNTHETIC unavailable photo · illustration placeholder")
        assertArrayEquals(damaged, fixture.managed(corrupt).readBytes())
        assertFalse(fixture.managed(missing).exists())
        assertEquals(corrupt.row, fixture.db.scanRecordDao().findByRequestId(corrupt.row.requestId))
        assertEquals(missing.row, fixture.db.scanRecordDao().findByRequestId(missing.row.requestId))
    }

    @Test fun returnedDisplayBitmapIsNotRecycledWhileComposeOrItsRendererMayHoldIt() = runBlocking<Unit> {
        val sample = fixture.sample(5)
        val bitmap = requireNotNull(fixture.decode(sample))
        // This is exactly the ownership transferred by the display decoder. Published pixels are
        // deliberately left to Android/GC, including after the composable is removed.
        compose.setContent { FixtureContent {
            Image(bitmap.asImageBitmap(), "SYNTHETIC retained display", Modifier.size(192.dp))
        } }
        loaded("SYNTHETIC retained display")
        assertFalse(bitmap.isRecycled)
        compose.runOnIdle { visible = false }
        compose.waitForIdle()
        assertFalse(bitmap.isRecycled)
        compose.runOnIdle { visible = true }
        loaded("SYNTHETIC retained display")
        assertDisplayedPixels(sample, 5, "SYNTHETIC retained display")
        fixture.unchanged(sample)
        // Never recycle bitmap here: RenderThread can outlive the composition's removal.
    }

    @Test fun uriChangeAndDisposalCannotPublishALateCancelledDecode() = runBlocking<Unit> {
        val slow = fixture.sample(6, jpeg = true)
        val fast = fixture.sample(3, jpeg = true)
        val calls = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val slowUri = Uri.parse("content://synthetic.orientation/slow")
        val fastUri = Uri.parse("content://synthetic.orientation/fast")
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "image/jpeg"
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
                assertEquals("r", mode)
                val delayed = uri == slowUri && calls.incrementAndGet() == 3
                if (delayed) {
                    started.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                }
                val file = if (uri == slowUri) slow.original else fast.original
                return if (delayed) ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY,
                    Handler(Looper.getMainLooper())) { closed.countDown() }
                else ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read only")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("Read only")
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("Read only")
        }
        provider.attachInfo(fixture.context, ProviderInfo().apply { authority = "synthetic.orientation"; exported = false })
        val resolver = ContentResolver.wrap(provider)
        val context = object : ContextWrapper(fixture.context) {
            override fun getContentResolver() = resolver
        }
        var uri by mutableStateOf(slowUri.toString())
        try {
            compose.setContent { FixtureContent(context) { ProduceImage(uri, "SYNTHETIC current photo", Modifier.size(192.dp)) } }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            compose.runOnIdle { uri = fastUri.toString() }
            assertDisplayedPixels(fast, 3, "SYNTHETIC current photo")
            release.countDown()
            assertTrue(closed.await(10, TimeUnit.SECONDS))
            compose.waitForIdle()
            assertDisplayedPixels(fast, 3, "SYNTHETIC current photo")
            compose.runOnIdle { visible = false }
            compose.waitForIdle()
            compose.runOnIdle { visible = true }
            assertDisplayedPixels(fast, 3, "SYNTHETIC current photo")
            fixture.unchanged(slow)
            fixture.unchanged(fast)
        } finally { release.countDown() }
    }
}
