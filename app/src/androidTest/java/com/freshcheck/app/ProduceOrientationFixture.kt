package com.freshcheck.app

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Looper
import androidx.exifinterface.media.ExifInterface
import androidx.room.Room
import com.freshcheck.app.data.image.*
import com.freshcheck.app.data.local.database.FreshCheckDatabase
import com.freshcheck.app.data.local.entity.ScanRecordEntity
import com.freshcheck.app.ui.components.decodeProduceBitmap
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.ScanMode
import kotlinx.coroutines.*
import org.junit.Assert.*
import java.io.File
import java.time.Instant
import java.util.UUID

/** Generated labelled pixels, wrapped private provider and in-memory Room; never production data. */
internal class ProduceOrientationFixture(target: Context) : AutoCloseable {
    val base = File(target.filesDir, "test-produce-orientation-${UUID.randomUUID()}").apply { check(mkdir()) }.canonicalFile
    private val cache = File(base, "cache").apply { check(mkdir()) }
    lateinit var resolver: ContentResolver
        private set
    val context: Context = object : ContextWrapper(target) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = base
        override fun getCacheDir() = cache
        override fun getContentResolver() = resolver
    }
    val db = Room.inMemoryDatabaseBuilder(context, FreshCheckDatabase::class.java).build()
    init { recreateProvider() }

    data class Sample(val original: File, val bytes: ByteArray, val image: ManagedScanImage,
        val uri: String, val row: ScanRecordEntity, val identity: ByteArray)

    fun recreateProvider() {
        val isolated = context
        val provider = ManagedScanImageProvider().apply {
            attachInfo(isolated, ProviderInfo().apply {
                authority = PersistentScanImagePublication.authority(isolated)
                exported = false
                grantUriPermissions = false
            })
        }
        resolver = ContentResolver.wrap(provider)
    }

    suspend fun sample(orientation: Int? = 1, jpeg: Boolean = false, width: Int = 96, height: Int = 64): Sample {
        val file = File(base, "SYNTHETIC-${UUID.randomUUID()}.${if (jpeg) "jpg" else "png"}")
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val colors = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.CYAN, Color.MAGENTA)
            colors.forEachIndexed { index, color ->
                canvas.drawRect((index % 3) * width / 3f, (index / 3) * height / 2f,
                    (index % 3 + 1) * width / 3f, (index / 3 + 1) * height / 2f, Paint().apply { this.color = color })
            }
            file.outputStream().use {
                check(bitmap.compress(if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() } // Fixture pixels have never been published to Compose.
        if (orientation != null) ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            saveAttributes()
        }
        val bytes = file.readBytes()
        val images = InternalScanImageStore.create(context)
        val image = success(images.importImage(ImageImportRequest(file.toURI().toString(), UUID.randomUUID().toString())))
        val uri = success(PersistentScanImagePublication.create(context).publish(image))
        val row = ScanRecordEntity(UUID.randomUUID().toString(), null, null, UUID.randomUUID().toString(),
            "SYNTHETIC orientation fixture", null, ProduceCategory.Unknown, ScanMode.BeforeBuying,
            FreshnessCondition.Uncertain, null, uri, Instant.parse("2026-12-01T10:00:00Z"), null)
        db.scanRecordDao().insert(row)
        return Sample(file, bytes, image, uri, row, identity(image).readBytes())
    }

    fun managed(sample: Sample) = File(base, "${InternalScanImageStore.DIRECTORY}/${sample.image.id}.${sample.image.format.extension}")
    private fun identity(image: ManagedScanImage) =
        File(base, "${ScanImageIdentityRegistry.DIRECTORY}/${image.id}.identity")
    fun raw(sample: Sample): Bitmap = requireNotNull(BitmapFactory.decodeByteArray(sample.bytes, 0, sample.bytes.size))

    suspend fun decode(sample: Sample): Bitmap? = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        decodeProduceBitmap(sample.uri, {
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            resolver.openInputStream(it)
        }, job::ensureActive)
    }

    suspend fun unchanged(sample: Sample) {
        assertArrayEquals(sample.bytes, sample.original.readBytes())
        assertArrayEquals(sample.bytes, managed(sample).readBytes())
        assertEquals(sample.bytes.size.toLong(), sample.image.byteCount)
        success(InternalScanImageStore.create(context).verify(sample.image)) // Includes exact SHA-256 verification.
        assertArrayEquals(sample.identity, identity(sample.image).readBytes())
        assertEquals(ScanImageReferenceResolution.Managed(sample.image),
            PersistentScanImagePublication.create(context).resolve(sample.uri))
        assertEquals(sample.row, db.scanRecordDao().findByRequestId(sample.row.requestId))
        assertEquals(sample.uri, db.scanRecordDao().findByRequestId(sample.row.requestId)!!.imageUri)
    }

    fun expected(orientation: Int) = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5), intArrayOf(2, 1, 0, 5, 4, 3),
        intArrayOf(5, 4, 3, 2, 1, 0), intArrayOf(3, 4, 5, 0, 1, 2),
        intArrayOf(0, 3, 1, 4, 2, 5), intArrayOf(3, 0, 4, 1, 5, 2),
        intArrayOf(5, 2, 4, 1, 3, 0), intArrayOf(2, 5, 1, 4, 0, 3)
    )[orientation - 1]

    fun assertPixels(bitmap: Bitmap, raw: Bitmap, orientation: Int) {
        assertEquals(if (orientation in 5..8) 64 else 96, bitmap.width)
        assertEquals(if (orientation in 5..8) 96 else 64, bitmap.height)
        val columns = bitmap.width / 32
        expected(orientation).forEachIndexed { index, source ->
            assertEquals("EXIF $orientation tile $index",
                raw.getPixel(source % 3 * 32 + 16, source / 3 * 32 + 16),
                bitmap.getPixel(index % columns * 32 + 16, index / columns * 32 + 16))
        }
    }

    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    override fun close() {
        db.close()
        base.deleteRecursively() // This constructor's unique directory only; no cache/image sweep.
    }
}
