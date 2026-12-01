package com.freshcheck.app

import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import com.freshcheck.app.ui.scan.TemporaryJpegFiles
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executor

/** Real Android filesystem regression; no camera, grants, production photo or database writes. */
class TemporaryJpegFilesAndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val direct = Executor { it.run() }

    @Test fun actualAppCachePathCanAllocateAndDeleteAnOwnedTemporaryJpeg() {
        val requested = File(context.cacheDir, "capture-regression-${UUID.randomUUID()}")
        val files = TemporaryJpegFiles({ requested }, direct, direct) { throw AssertionError(it) }
        var outcome: Result<File>? = null
        var image: File? = null
        try {
            files.create { outcome = it }
            assertTrue("absolute=${requested.absolutePath}, canonical=${requested.canonicalPath}, error=${outcome?.exceptionOrNull()}",
                outcome?.isSuccess == true)
            image = outcome!!.getOrThrow()
            assertTrue(image!!.exists())
            assertEquals(requested.canonicalFile, image!!.parentFile!!.canonicalFile)
            var deleted = false
            files.delete(image!!) { it.getOrThrow(); deleted = true }
            assertTrue(deleted)
            assertFalse(image!!.exists())
        } finally {
            image?.delete()
            requested.delete()
        }
    }

    @Test fun trustedParentAliasIsAllowedButCaptureDirectorySymlinkIsRejected() {
        val sandbox = File(context.cacheDir, "capture-alias-regression-${UUID.randomUUID()}").apply { mkdirs() }
        val realParent = File(sandbox, "real-parent").apply { mkdirs() }
        val parentAlias = File(sandbox, "parent-alias")
        val requested = File(parentAlias, "captures")
        val forbiddenAlias = File(sandbox, "capture-directory-link")
        var image: File? = null
        try {
            Os.symlink(realParent.absolutePath, parentAlias.absolutePath)
            val files = TemporaryJpegFiles({ requested }, direct, direct) { throw AssertionError(it) }
            var outcome: Result<File>? = null
            files.create { outcome = it }
            assertTrue("A trusted parent alias must work: ${outcome?.exceptionOrNull()}", outcome?.isSuccess == true)
            image = outcome!!.getOrThrow()
            files.delete(image!!) { it.getOrThrow() }
            Os.symlink(realParent.absolutePath, forbiddenAlias.absolutePath)
            var forbidden: Result<File>? = null
            TemporaryJpegFiles({ forbiddenAlias }, direct, direct) { throw AssertionError(it) }
                .create { forbidden = it }
            assertTrue("The capture directory itself must not be a symlink", forbidden?.isFailure == true)
        } finally {
            image?.delete()
            Files.deleteIfExists(forbiddenAlias.toPath())
            Files.deleteIfExists(parentAlias.toPath())
            File(realParent, "captures").delete()
            realParent.delete()
            sandbox.delete()
        }
    }
}
