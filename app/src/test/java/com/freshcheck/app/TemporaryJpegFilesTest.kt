package com.freshcheck.app

import com.freshcheck.app.ui.scan.TemporaryJpegFiles
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executor

class TemporaryJpegFilesTest {
    @get:Rule val temporary = TemporaryFolder()
    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }

    @Test fun allocationAndDeletionAreDispatchedAndNeverTouchUnrelatedFiles() {
        val io = Queue(); val main = Queue()
        val root = File(temporary.root, "camera_capture_v1")
        val unrelated = temporary.newFile("keep.jpg").apply { writeText("Unrelated synthetic data") }
        val store = TemporaryJpegFiles({ root }, io, main) { fail(it.message) }
        val outputs = mutableListOf<File>()
        repeat(2) { store.create { outputs += it.getOrThrow() } }
        assertFalse(root.exists()); assertTrue(outputs.isEmpty())
        io.drain(); assertTrue(outputs.isEmpty()); main.drain()
        assertEquals(2, outputs.distinct().size)
        assertTrue(outputs.all { it.parentFile == root && it.name.endsWith(".jpg") && it.exists() })
        var deleted = false
        store.delete(outputs[0]) { it.getOrThrow(); deleted = true }
        assertTrue(outputs[0].exists()); io.drain(); assertFalse(deleted); main.drain()
        assertTrue(deleted); assertFalse(outputs[0].exists()); assertTrue(outputs[1].exists())
        assertEquals("Unrelated synthetic data", unrelated.readText())
    }

    @Test fun foreignFileDeletionFailsAndPreservesItsBytes() {
        val direct = Executor { it.run() }
        val file = temporary.newFile("foreign.jpg").apply { writeText("Synthetic source") }
        var warning: Exception? = null
        val store = TemporaryJpegFiles({ File(temporary.root, "captures") }, direct, direct) { warning = it }
        var outcome: Result<Unit>? = null
        store.delete(file) { outcome = it }
        assertTrue(outcome!!.isFailure); assertNotNull(warning)
        assertEquals("Synthetic source", file.readText())
    }

    @Test fun directoryCreationFailureIsAnExplicitFailedAllocation() {
        val direct = Executor { it.run() }
        val file = temporary.newFile("blocked-directory")
        val store = TemporaryJpegFiles({ file }, direct, direct) { fail(it.message) }
        var outcome: Result<File>? = null
        store.create { outcome = it }
        assertTrue(outcome!!.isFailure)
        assertTrue(file.isFile)
    }

    @Test fun trustedParentSpellingIsCanonicalizedBeforeAllocationAndOwnedCleanup() {
        val direct = Executor { it.run() }
        val parent = temporary.newFolder("parent")
        val requested = File(parent, "../captures")
        val unrelated = temporary.newFile("preserve-source.jpg").apply { writeText("Synthetic source") }
        val store = TemporaryJpegFiles({ requested }, direct, direct) { fail(it.message) }
        var outcome: Result<File>? = null
        store.create { outcome = it }
        val file = outcome!!.getOrThrow()
        assertEquals(requested.canonicalFile, file.parentFile)
        assertEquals(file.canonicalFile, file.absoluteFile)
        store.delete(file) { it.getOrThrow() }
        assertFalse(file.exists())
        assertEquals("Synthetic source", unrelated.readText())
    }
}
