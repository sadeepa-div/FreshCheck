package com.freshcheck.app.data.image

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Real host filesystem and OS child processes. Synthetic bytes, isolated directories only. */
class ScanFilePublicationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val base get() = temporary.root.canonicalFile
    private fun synced(name: String, bytes: ByteArray) = File(base, name).also { file ->
        FileOutputStream(file).use { it.write(bytes); it.fd.sync() }
    }
    private fun probe(mode: String, part: File, destination: File): Process {
        val executable = File(System.getProperty("java.home"), "bin/" +
            if (System.getProperty("os.name").orEmpty().startsWith("Windows")) "java.exe" else "java")
        val classpath = listOf(PublicationProbe::class.java, ScanFilePublication::class.java, Unit::class.java)
            .map { File(requireNotNull(requireNotNull(it.protectionDomain).codeSource).location.toURI()).path }.distinct().joinToString(File.pathSeparator)
        return ProcessBuilder(executable.path, "-cp", classpath, PublicationProbe::class.java.name,
            mode, base.path, part.name, destination.name).redirectErrorStream(true).start()
    }
    private fun ended(process: Process): String {
        assertTrue("Child did not terminate", process.waitFor(20, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText().trim()
        assertEquals(output, 0, process.exitValue())
        return output
    }

    @Test fun atomicPublicationPreservesExactByteCountAndDigestAndConsumesOnlyOwnedPart() {
        val bytes = ByteArray(131072) { (it % 251).toByte() }
        val part = synced(".import-source.part", bytes)
        val borrowed = synced("borrowed.jpg", bytes)
        val final = File(base, "final.jpg")
        ScanFilePublication.move(part, final, base)
        assertFalse(part.exists())
        assertArrayEquals(bytes, final.readBytes())
        assertArrayEquals(bytes, borrowed.readBytes())
        assertEquals(bytes.size.toLong(), final.length())
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(bytes),
            MessageDigest.getInstance("SHA-256").digest(final.readBytes()))
    }

    @Test fun existingDestinationIsNeverReplacedAndLosingPartRemains() {
        val first = synced("final", byteArrayOf(1, 2))
        val part = synced(".import-source.part", byteArrayOf(3, 4))
        assertThrows(FileAlreadyExistsException::class.java) { ScanFilePublication.move(part, first, base) }
        assertArrayEquals(byteArrayOf(1, 2), first.readBytes())
        assertArrayEquals(byteArrayOf(3, 4), part.readBytes())
    }

    @Test fun independentConcurrentInstancesPublishExactlyOneCompleteWinner() {
        val executor = Executors.newFixedThreadPool(8)
        try {
            val final = File(base, "final")
            val parts = List(8) { synced(".import-$it.part", ByteArray(16384) { _ -> it.toByte() }) }
            val results = executor.invokeAll(parts.map { part -> Callable {
                try { ScanFilePublication.move(part, final, base); true }
                catch (_: FileAlreadyExistsException) { false }
            } }).map { it.get() }
            assertEquals(1, results.count { it })
            val winner = results.indexOf(true)
            assertArrayEquals(ByteArray(16384) { winner.toByte() }, final.readBytes())
            parts.forEachIndexed { index, file -> assertEquals(index != winner, file.exists()) }
        } finally { executor.shutdownNow() }
    }

    @Test fun independentOsProcessesAlsoCannotReplaceAConcurrentWinner() {
        val final = File(base, "final")
        val processes = List(4) { index ->
            probe("publish", synced(".import-$index.part", ByteArray(4096) { index.toByte() }), final)
        }
        try {
            val results = processes.map(::ended)
            assertEquals(1, results.count { it == "WON" })
            assertEquals(3, results.count { it == "EXISTS" })
            val winner = results.indexOf("WON")
            assertArrayEquals(ByteArray(4096) { winner.toByte() }, final.readBytes())
        } finally { processes.filter { it.isAlive }.forEach { it.destroyForcibly() } }
    }

    @Test fun observersSeeAbsentOrCompleteBytesDuringPublication() {
        val executor = Executors.newSingleThreadExecutor()
        val bytes = ByteArray(1024 * 1024) { (it % 127).toByte() }
        val final = File(base, "final")
        try {
            val observer = executor.submit(Callable {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!final.exists() && System.nanoTime() < deadline) Thread.yield()
                assertTrue(final.exists())
                assertArrayEquals(bytes, final.readBytes())
            })
            ScanFilePublication.move(synced(".import-source.part", bytes), final, base)
            observer.get(12, TimeUnit.SECONDS)
        } finally { executor.shutdownNow() }
    }

    @Test fun retainedMetadataAndLegacyAliasesHaveTheSameExactContents() {
        val part = synced(".lease-source.part", byteArrayOf(1, 2, 3))
        val final = File(base, "lease.record")
        ScanFilePublication.retainAndPublish(part, final, base, 16)
        assertTrue(part.exists())
        assertArrayEquals(part.readBytes(), final.readBytes())
        assertFalse(Files.isSameFile(part.toPath(), final.toPath()))
    }

    @Test fun oversizedRetainedCopyFailsWithoutPublishingOrDeletingSourceEvidence() {
        val part = synced(".lease-source.part", ByteArray(17))
        val final = File(base, "lease.record")
        assertThrows(IOException::class.java) { ScanFilePublication.retainAndPublish(part, final, base, 16) }
        assertFalse(final.exists())
        assertEquals(17L, part.length())
        assertEquals(2, base.listFiles()!!.size) // Original plus interrupted copy; no sweep.
    }

    @Test fun killedLockHolderReleasesOsExclusionWithoutDeletingThePermanentLock() {
        val part = synced(".import-source.part", byteArrayOf(5))
        val final = File(base, "final")
        val holder = probe("hold", part, final)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val ready = executor.submit(Callable { holder.inputStream.bufferedReader().readLine() })
            assertEquals("LOCKED", ready.get(20, TimeUnit.SECONDS))
            val writer = probe("publish", part, final)
            try {
                assertFalse(writer.waitFor(300, TimeUnit.MILLISECONDS))
                assertFalse(final.exists())
                holder.destroyForcibly()
                assertTrue(holder.waitFor(10, TimeUnit.SECONDS))
                assertEquals("WON", ended(writer))
                assertTrue(File(base, ScanFilePublication.LOCK).isFile)
                assertArrayEquals(byteArrayOf(5), final.readBytes())
            } finally { if (writer.isAlive) writer.destroyForcibly() }
        } finally {
            if (holder.isAlive) holder.destroyForcibly()
            executor.shutdownNow()
        }
    }

    @Test fun processDeathBeforeAndAfterPublicationLeavesOnlyInspectableEvidence() {
        for (mode in listOf("before", "after")) {
            val part = synced(".import-$mode.part", byteArrayOf(7))
            val final = File(base, "final-$mode")
            val child = probe(mode, part, final)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val ready = executor.submit(Callable { child.inputStream.bufferedReader().readLine() })
                assertEquals("READY", ready.get(20, TimeUnit.SECONDS))
                child.destroyForcibly()
                assertTrue(child.waitFor(10, TimeUnit.SECONDS))
                assertEquals(mode == "after", final.exists())
                assertEquals(mode == "before", part.exists())
                assertArrayEquals(byteArrayOf(7), (if (final.exists()) final else part).readBytes())
            } finally {
                if (child.isAlive) child.destroyForcibly()
                executor.shutdownNow()
            }
        }
    }

    @Test fun anInvalidLockEntryFailsClosedWithoutChangingEitherPayload() {
        check(File(base, ScanFilePublication.LOCK).mkdir())
        val part = synced(".import-source.part", byteArrayOf(1))
        val final = File(base, "final")
        assertTrue(runCatching { ScanFilePublication.move(part, final, base) }.isFailure)
        assertTrue(part.exists())
        assertFalse(final.exists())
    }
}

/** No Android/Application/Room startup; used only in this test's real child JVM processes. */
object PublicationProbe {
    @JvmStatic fun main(args: Array<String>) {
        val mode = args[0]
        val base = File(args[1])
        val part = File(base, args[2])
        val final = File(base, args[3])
        if (mode == "hold") {
            RandomAccessFile(File(base, ScanFilePublication.LOCK), "rw").use { file ->
                file.channel.lock().use {
                    println("LOCKED"); System.out.flush()
                    System.`in`.read()
                }
            }
        } else if (mode == "before" || mode == "after") {
            if (mode == "after") ScanFilePublication.move(part, final, base)
            println("READY"); System.out.flush()
            System.`in`.read()
        } else {
            try { ScanFilePublication.move(part, final, base); println("WON") }
            catch (_: FileAlreadyExistsException) { println("EXISTS") }
        }
    }
}
