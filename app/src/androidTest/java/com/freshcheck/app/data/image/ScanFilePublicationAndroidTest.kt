package com.freshcheck.app.data.image

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.freshcheck.app.ui.result.AnalysisResult
import com.freshcheck.app.ui.result.FreshnessCondition
import com.freshcheck.app.ui.result.ProduceCategory
import com.freshcheck.app.ui.scan.ScanMode
import com.freshcheck.app.ui.scan.ScanRequest
import com.freshcheck.app.ui.scan.ScanSubmission
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.*
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Every file, child process and generated pixel belongs to a fresh test directory. No app DB. */
@RunWith(AndroidJUnit4::class)
class ScanFilePublicationAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target = instrumentation.targetContext
    private lateinit var base: File
    private lateinit var isolated: Context
    @Before fun setup() {
        base = File(target.filesDir, "test-safe-publication-${UUID.randomUUID()}").apply { check(mkdir()) }.canonicalFile
        isolated = object : ContextWrapper(target) {
            override fun getFilesDir() = base
            override fun getApplicationContext(): Context = this
        }
    }
    @After fun cleanup() { base.deleteRecursively() } // Only this fixture, never production namespaces.
    private fun synced(name: String, bytes: ByteArray) = File(base, name).also {
        FileOutputStream(it).use { output -> output.write(bytes); output.fd.sync() }
    }
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private fun encoded(format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xff47a875.toInt())
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(format, 95, output)); output.toByteArray()
            }
        } finally { bitmap.recycle() }
    }
    private fun probe(mode: String, part: File, destination: File): java.lang.Process =
        ProcessBuilder("/system/bin/app_process", "/system/bin", AndroidPublicationProbe::class.java.name,
            mode, base.path, part.name, destination.name).apply {
            environment()["CLASSPATH"] = instrumentation.context.applicationInfo.sourceDir + ":" +
                target.applicationInfo.sourceDir
            redirectErrorStream(true)
        }.start()
    private fun ended(process: java.lang.Process): String {
        assertTrue("Native helper did not terminate", process.waitFor(20, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.exitValue())
        return output.lineSequence().firstOrNull { it == "WON" || it == "EXISTS" } ?: error(output)
    }
    private fun marker(process: java.lang.Process, expected: String) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val line = executor.submit(Callable {
                process.inputStream.bufferedReader().lineSequence().firstOrNull { it == expected }
            })
            assertEquals(expected, line.get(20, TimeUnit.SECONDS))
        } finally { executor.shutdownNow() }
    }

    @Test fun enforcingSelinuxDeniesHardLinksButRealJpegAndPngImportWithoutThem() = runBlocking {
        // The host records adb getenforce; untrusted apps cannot read selinuxfs/enforce.
        // Reproduce the denied syscall in this actual untrusted_app domain below.
        assertTrue(File("/proc/self/attr/current").readText().contains("untrusted_app"))
        val oldPart = synced(".import-denied.part", byteArrayOf(1))
        val denial = runCatching { Files.createLink(File(base, "denied-final").toPath(), oldPart.toPath()) }.exceptionOrNull()
        assertTrue("Expected the confirmed SELinux link denial", denial is IOException || denial is SecurityException)
        assertFalse(File(base, "denied-final").exists())
        for ((format, expected) in listOf(Bitmap.CompressFormat.JPEG to ScanImageFormat.Jpeg,
            Bitmap.CompressFormat.PNG to ScanImageFormat.Png)) {
            val bytes = encoded(format)
            val source = synced("source-${expected.extension}", bytes)
            val image = success(InternalScanImageStore.create(isolated).importImage(
                ImageImportRequest(source.toURI().toString(), "synthetic-${expected.extension}")))
            assertEquals(expected, image.format)
            assertEquals(bytes.size.toLong(), image.byteCount)
            assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }, image.sha256)
            assertArrayEquals(bytes, success(InternalScanImageStore.create(isolated).read(image) { it.readBytes() }))
            assertArrayEquals(bytes, source.readBytes())
        }
    }

    @Test fun emulatorAtomicMoveCanReplaceButLockedPublicationNeverReplacesExistingBytes() {
        val final = synced("final", byteArrayOf(1))
        val unsafe = synced(".import-unsafe.part", byteArrayOf(2))
        Files.move(unsafe.toPath(), final.toPath(), ATOMIC_MOVE) // Test-only platform behavior probe.
        assertArrayEquals(byteArrayOf(2), final.readBytes())
        val safe = synced(".import-safe.part", byteArrayOf(3))
        assertThrows(FileAlreadyExistsException::class.java) { ScanFilePublication.move(safe, final, base) }
        assertArrayEquals(byteArrayOf(2), final.readBytes())
        assertArrayEquals(byteArrayOf(3), safe.readBytes())
    }

    @Test fun realOsProcessesCompeteForOneImmutableDestination() {
        val final = File(base, "final")
        val processes = List(3) { index ->
            probe("publish", synced(".import-$index.part", ByteArray(32768) { index.toByte() }), final)
        }
        try {
            val results = processes.map(::ended)
            assertEquals(1, results.count { it == "WON" })
            assertEquals(2, results.count { it == "EXISTS" })
            assertArrayEquals(ByteArray(32768) { results.indexOf("WON").toByte() }, final.readBytes())
        } finally { processes.filter { it.isAlive }.forEach { it.destroyForcibly() } }
    }

    @Test fun killedNativeLockHolderReleasesExclusionAndKeepsPermanentLockInode() {
        val part = synced(".import-source.part", byteArrayOf(9))
        val final = File(base, "final")
        val holder = probe("hold", part, final)
        try {
            marker(holder, "LOCKED")
            val writer = probe("publish", part, final)
            try {
                assertFalse(writer.waitFor(300, TimeUnit.MILLISECONDS))
                assertFalse(final.exists())
                holder.destroyForcibly()
                assertTrue(holder.waitFor(10, TimeUnit.SECONDS))
                assertEquals("WON", ended(writer))
                assertTrue(File(base, ScanFilePublication.LOCK).isFile)
                assertArrayEquals(byteArrayOf(9), final.readBytes())
            } finally { if (writer.isAlive) writer.destroyForcibly() }
        } finally { if (holder.isAlive) holder.destroyForcibly() }
    }

    @Test fun nativeProcessDeathBeforeAndAfterRenamePreservesInspectableBytes() {
        for (mode in listOf("before", "after")) {
            val part = synced(".import-$mode.part", byteArrayOf(7))
            val final = File(base, "final-$mode")
            val process = probe(mode, part, final)
            try {
                marker(process, "READY")
                process.destroyForcibly()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                assertEquals(mode == "after", final.exists())
                assertEquals(mode == "before", part.exists())
                assertArrayEquals(byteArrayOf(7), (if (final.exists()) final else part).readBytes())
            } finally { if (process.isAlive) process.destroyForcibly() }
        }
    }

    @Test fun nativeReadersSeeOnlyCompletePublishedBytes() {
        val bytes = ByteArray(1024 * 1024) { (it % 251).toByte() }
        val final = File(base, "final")
        val executor = Executors.newSingleThreadExecutor()
        try {
            val observer = executor.submit(Callable {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!final.exists() && System.nanoTime() < deadline) Thread.yield()
                assertTrue(final.exists()); assertArrayEquals(bytes, final.readBytes())
            })
            ScanFilePublication.move(synced(".import-source.part", bytes), final, base)
            observer.get(12, TimeUnit.SECONDS)
        } finally { executor.shutdownNow() }
    }

    @Test fun identityCopiesSurviveRecreationAndConflictingMetadataCannotReplaceThem() = runBlocking {
        val source = synced("source.png", encoded(Bitmap.CompressFormat.PNG))
        val image = success(InternalScanImageStore.create(isolated).importImage(
            ImageImportRequest(source.toURI().toString(), "synthetic-identity")))
        val authority = "com.freshcheck.synthetic.scanimages"
        fun registry() = ScanImageIdentityRegistry({ base }, authority)
        val uri = registry().register(image) {}
        val root = File(base, ScanImageIdentityRegistry.DIRECTORY)
        val record = File(root, "${image.id}.identity")
        val before = record.readBytes()
        assertArrayEquals(before, root.listFiles()!!.single { it.name.endsWith(".part") }.readBytes())
        assertEquals(image, registry().lookup(uri) {})
        val conflict = runCatching { registry().register(image.copy(byteCount = image.byteCount + 1)) {} }.exceptionOrNull()
        assertEquals(ScanImageError.IdentityConflict, (conflict as ImageStoreFailure).code)
        assertArrayEquals(before, record.readBytes())
        assertEquals(uri, registry().register(image) {})
    }

    @Test fun durableEnrollmentIntentAndConflictingStagingRemainConservativeAfterRecreation() = runBlocking {
        val source = synced("source.png", encoded(Bitmap.CompressFormat.PNG))
        val request = ScanRequest("synthetic-attempt", ScanMode.BeforeBuying)
        val image = success(InternalScanImageStore.create(isolated).importImage(ImageImportRequest(source.toURI().toString(), request.requestId)))
        val lease = PendingScanImageLease(UUID.randomUUID().toString(), request.requestId, image)
        val uri = ScanImageIdentityRegistry({ base }, "com.freshcheck.synthetic.scanimages").register(image) {}
        val input = ManagedScanSave(ScanSubmission(request, AnalysisResult("Synthetic produce", ProduceCategory.Unknown,
            FreshnessCondition.Uncertain, imageUri = uri), Instant.now().minusSeconds(1)), image, lease)
        fun journal() = DurableScanAttemptJournal({ base })
        journal().enroll(lease)
        assertEquals(ScanAttemptEvidence.Ready(lease), journal().inspect(request.requestId))
        val claims = List(6) { async(Dispatchers.IO) { journal().claim(input) } }.awaitAll()
        assertEquals(1, claims.count { it is ScanAttemptClaim.Granted })
        assertEquals(5, claims.count { it is ScanAttemptClaim.Blocked })
        assertTrue(journal().inspect(request.requestId) is ScanAttemptEvidence.Recorded)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
        val directory = File(base, "${DurableScanAttemptJournal.DIRECTORY}/${ScanAttemptCodec.key(request.requestId)}/attempt")
        val record = File(directory, "intent.record").readBytes()
        File(directory, ".intent-conflicting.part").writeBytes(byteArrayOf(1))
        assertTrue(journal().inspect(request.requestId) is ScanAttemptEvidence.Corrupt)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
        assertArrayEquals(record, File(directory, "intent.record").readBytes())
        assertArrayEquals(byteArrayOf(1), File(directory, ".intent-conflicting.part").readBytes())
    }
}

/** Standalone ART child: no Application, camera, AI, Room, journal replay or production startup. */
object AndroidPublicationProbe {
    @JvmStatic fun main(args: Array<String>) {
        val mode = args[0]
        val base = File(args[1])
        val part = File(base, args[2])
        val final = File(base, args[3])
        check(Process.myUid() >= 10000)
        check(File("/proc/self/attr/current").readText().contains("untrusted_app"))
        when (mode) {
            "hold" -> RandomAccessFile(File(base, ScanFilePublication.LOCK), "rw").use { file ->
                file.channel.lock().use {
                    println("LOCKED"); System.out.flush(); System.`in`.read()
                }
            }
            "before", "after" -> {
                if (mode == "after") ScanFilePublication.move(part, final, base)
                println("READY"); System.out.flush(); System.`in`.read()
            }
            else -> try { ScanFilePublication.move(part, final, base); println("WON") }
                catch (_: FileAlreadyExistsException) { println("EXISTS") }
        }
    }
}
