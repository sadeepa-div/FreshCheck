package com.freshcheck.app.data.image

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.ComponentName
import android.content.pm.ProviderInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.freshcheck.app.data.local.database.FreshCheckDatabase
import com.freshcheck.app.data.local.entity.ScanRecordEntity
import com.freshcheck.app.ui.components.ProduceImage
import com.freshcheck.app.ui.result.FreshnessCondition
import com.freshcheck.app.ui.result.ProduceCategory
import com.freshcheck.app.ui.scan.ScanMode
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.nio.file.Files
import java.time.Instant
import java.util.UUID

/** Generated pixels, unique private test directories and isolated Room only; no production graph/data. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29) // ContentResolver.wrap is the isolated provider transport.
class ManagedScanImagePublicationAndroidTest {
    @get:Rule val compose = createComposeRule()
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var base: File
    private lateinit var isolated: Context
    private lateinit var provider: ManagedScanImageProvider
    private lateinit var resolver: ContentResolver
    private lateinit var original: ByteArray

    @Before fun setup() {
        base = File(target.filesDir, "test-image-publication-${UUID.randomUUID()}").apply { check(mkdir()) }
        isolated = object : ContextWrapper(target) {
            override fun getFilesDir(): File = base
            override fun getApplicationContext(): Context = this
            override fun getContentResolver(): ContentResolver = resolver
        }
        original = ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(0xff176b45.toInt())
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            } finally { bitmap.recycle() }
        }
        recreateProvider()
    }
    @After fun cleanup() { base.deleteRecursively() } // Only this test-created synthetic directory.
    private fun recreateProvider() {
        provider = ManagedScanImageProvider().apply {
            attachInfo(isolated, ProviderInfo().apply {
                authority = PersistentScanImagePublication.authority(isolated)
                exported = false
                grantUriPermissions = false
            })
        }
        resolver = ContentResolver.wrap(provider)
    }
    private fun publication() = PersistentScanImagePublication.create(isolated)
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private suspend fun imported(): ManagedScanImage {
        val source = File(base, "synthetic-source-${UUID.randomUUID()}.png").apply { writeBytes(original) }
        return success(InternalScanImageStore.create(isolated).importImage(
            ImageImportRequest(Uri.fromFile(source).toString(), "synthetic-request")))
    }
    private fun record(image: ManagedScanImage) = File(base, "${ScanImageIdentityRegistry.DIRECTORY}/${image.id}.identity")
    private fun bytes(image: ManagedScanImage) = File(base, "${InternalScanImageStore.DIRECTORY}/${image.id}.${image.format.extension}")
    private fun row(id: String, uri: String) = ScanRecordEntity(id, null, null, "request-$id",
        "Synthetic produce", null, ProduceCategory.Unknown, ScanMode.BeforeBuying,
        FreshnessCondition.Uncertain, null, uri, Instant.parse("2026-11-30T08:00:00Z"), null)

    @Test fun publishedUriReadsExactBytesAndDecodesAfterAllObjectsAreRecreated() = runBlocking {
        val image = imported()
        val uri = success(publication().publish(image))
        val identityBytes = record(image).readBytes()
        recreateProvider()
        assertEquals(ScanImageReferenceResolution.Managed(image), publication().resolve(uri))
        repeat(2) { assertArrayEquals(original, resolver.openInputStream(Uri.parse(uri))!!.use { it.readBytes() }) }
        val bitmap = resolver.openInputStream(Uri.parse(uri))!!.use { BitmapFactory.decodeStream(it) }
        assertNotNull(bitmap)
        assertEquals(8, bitmap!!.width)
        bitmap.recycle()
        assertEquals(uri, success(publication().publish(image)))
        assertArrayEquals(identityBytes, record(image).readBytes())
    }

    @Test fun existingProduceImageRendererReadsPublishedUriWithoutUiChanges(): Unit = runBlocking {
        val uri = success(publication().publish(imported()))
        compose.setContent {
            CompositionLocalProvider(LocalContext provides isolated) {
                ProduceImage(uri, "Synthetic published produce", Modifier.size(160.dp))
            }
        }
        compose.waitUntil(5000) {
            compose.onAllNodesWithContentDescription("Synthetic published produce").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Synthetic published produce").assertIsDisplayed()
    }

    @Test fun realStoreRejectsChangedOrMissingBytesAndKeepsAuthoritativeMetadata() = runBlocking {
        val image = imported()
        val uri = success(publication().publish(image))
        val imageFile = bytes(image)
        val saved = imageFile.readBytes()
        imageFile.writeBytes(saved.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
        assertTrue(publication().publish(image) is ScanImageResult.Failure)
        assertTrue(runCatching { resolver.openInputStream(Uri.parse(uri))!!.use { it.readBytes() } }.isFailure)
        assertEquals(ScanImageReferenceResolution.Managed(image), publication().resolve(uri))
        // Simulate unavailability by moving only this test's image; preserve its bytes.
        val preserved = File(base, "preserved-synthetic-image")
        check(imageFile.renameTo(preserved))
        assertTrue(publication().publish(image) is ScanImageResult.Failure)
        assertEquals(ScanImageReferenceResolution.Managed(image), publication().resolve(uri))
        assertTrue(record(image).exists())
    }

    @Test fun missingRegistrationNeverAdoptsEvenAValidManagedFileOrLegacyUri() = runBlocking {
        val image = imported()
        val guessed = "content://${PersistentScanImagePublication.authority(isolated)}/v1/${image.id}"
        assertEquals(ScanImageReferenceResolution.Unresolved, publication().resolve(guessed))
        assertTrue(runCatching { resolver.openInputStream(Uri.parse(guessed)) }.isFailure)
        assertEquals(ScanImageReferenceResolution.Unresolved, publication().resolve(Uri.fromFile(bytes(image)).toString()))
        assertTrue(bytes(image).exists())
    }

    @Test fun corruptIdentityFailsClosedAndPreservesItsBytes() = runBlocking {
        val image = imported()
        val uri = success(publication().publish(image))
        val damaged = byteArrayOf(1, 2, 3)
        record(image).writeBytes(damaged)
        recreateProvider()
        assertTrue(runCatching { publication().resolve(uri) }.isFailure)
        assertTrue(publication().publish(image) is ScanImageResult.Failure)
        assertTrue(runCatching { resolver.openInputStream(Uri.parse(uri)) }.isFailure)
        assertArrayEquals(damaged, record(image).readBytes())
        assertTrue(bytes(image).exists())
    }

    @Test fun providerRejectsWritesTraversalAndAliasesAndExposesOnlySafeMetadata() = runBlocking {
        val image = imported()
        val uri = Uri.parse(success(publication().publish(image)))
        for (mode in listOf("w", "rw", "rwt", "wa")) {
            assertTrue(runCatching { provider.openFile(uri, mode) }.isFailure)
        }
        assertTrue(runCatching { provider.delete(uri, null, null) }.isFailure)
        assertTrue(runCatching { provider.insert(uri, ContentValues()) }.isFailure)
        assertTrue(runCatching { provider.update(uri, ContentValues(), null, null) }.isFailure)
        for (bad in listOf(uri.toString() + "?x=1", uri.toString() + "#x",
            uri.toString().replace("/v1/", "/v1/../"), "content://external/v1/${image.id}")) {
            assertTrue(runCatching { provider.openFile(Uri.parse(bad), "r") }.isFailure)
        }
        assertEquals("image/png", provider.getType(uri))
        provider.query(uri, null, null, null, null).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(image.byteCount, cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)))
            assertEquals("${image.id}.png", cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
        }
        assertArrayEquals(original, bytes(image).readBytes())
    }

    @Test fun registryRootSymlinkIsRejectedWithoutChangingItsTargetOrImage() = runBlocking {
        val image = imported()
        val outside = File(base, "synthetic-symlink-target").apply { check(mkdir()) }
        Files.createSymbolicLink(File(base, ScanImageIdentityRegistry.DIRECTORY).toPath(), outside.toPath())
        val failed = publication().publish(image) as ScanImageResult.Failure
        assertEquals(ScanImageError.UnsafePath, failed.error)
        assertTrue(outside.listFiles()!!.isEmpty())
        assertArrayEquals(original, bytes(image).readBytes())
    }

    @Test fun recordSymlinkIsRejectedWhileTheOriginalRegistrationIsPreserved() = runBlocking {
        val image = imported()
        val uri = success(publication().publish(image))
        val committed = record(image).readBytes()
        val preserved = File(base, "preserved-synthetic-identity")
        check(record(image).renameTo(preserved))
        Files.createSymbolicLink(record(image).toPath(), preserved.toPath())
        assertTrue(runCatching { publication().resolve(uri) }.isFailure)
        assertTrue(runCatching { provider.openFile(Uri.parse(uri), "r") }.isFailure)
        assertArrayEquals(committed, preserved.readBytes())
        assertArrayEquals(original, bytes(image).readBytes())
    }

    @Test fun productionManifestProviderIsPrivateAndDoesNotGrantUriPermissions() {
        val info = target.packageManager.getProviderInfo(ComponentName(target, ManagedScanImageProvider::class.java), 0)
        assertFalse(info.exported)
        assertFalse(info.grantUriPermissions)
        assertEquals("${target.packageName}.scanimages", info.authority)
        assertTrue(info.uriPermissionPatterns.isNullOrEmpty())
    }

    @Test fun canceledProviderOpenNeverReturnsAnImageDescriptor() = runBlocking {
        val uri = Uri.parse(success(publication().publish(imported())))
        val signal = CancellationSignal().apply { cancel() }
        assertTrue(runCatching { provider.openFile(uri, "r", signal) }.isFailure)
    }

    @Test fun productionRoomResolverCountsDuplicatesAndKeepsUnknownRowsUnresolved() = runBlocking {
        val image = imported()
        val uri = success(publication().publish(image))
        val db = Room.inMemoryDatabaseBuilder(isolated, FreshCheckDatabase::class.java).build()
        try {
            db.scanRecordDao().insert(row("one", uri))
            db.scanRecordDao().insert(row("two", uri))
            db.scanRecordDao().insert(row("legacy", "content://legacy/source"))
            val refs = RoomScanImageReferences.create(isolated, db.scanRecordDao())
            val result = refs.inspectManaged(image) as ScanImageReferenceResult.Success
            assertEquals(2L, result.value.matchingReferenceCount)
            assertEquals(1L, result.value.unresolvedReferenceCount)
            record(image).writeBytes(byteArrayOf(1))
            val failed = refs.snapshot()
            assertTrue(failed is ScanImageReferenceResult.Failure)
            assertEquals(ScanImageReferenceError.Mapping, (failed as ScanImageReferenceResult.Failure).error)
            assertEquals(3, db.scanRecordDao().imageReferenceSnapshot().sumOf { it.referenceCount }.toInt())
        } finally { db.close() }
    }
}
