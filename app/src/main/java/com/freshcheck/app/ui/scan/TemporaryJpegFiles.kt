package com.freshcheck.app.ui.scan

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executor

/** Exact-file ownership only. Never sweeps cache, deletes a source URI, or touches managed storage. */
internal class TemporaryJpegFiles(
    private val directory: () -> File,
    private val io: Executor,
    private val main: Executor,
    private val onAllocationFailure: (Exception) -> Unit = {},
    private val onCleanupFailure: (Exception) -> Unit
) : CaptureFiles {
    // Accessed only by the serial IO executor. Also retained by transferred CapturedImage handles.
    private val owned = mutableSetOf<File>()

    override fun create(completion: (Result<File>) -> Unit) {
        io.execute {
            val result = try {
                val requested = directory().absoluteFile
                // Android may expose /data/user/0 as the canonical /data/data alias. Normalize
                // the trusted parent path; reject a symlink at the capture directory itself.
                check(!Files.isSymbolicLink(requested.toPath())) { "Unsafe capture directory." }
                val root = requested.canonicalFile
                if (!root.isDirectory && !root.mkdirs()) throw IOException("Cannot create capture directory.")
                check(!Files.isSymbolicLink(requested.toPath()) && requested.canonicalFile == root) {
                    "Capture directory changed during allocation."
                }
                Result.success(File.createTempFile("capture-", ".jpg", root).also { owned += it })
            } catch (failure: Exception) {
                onAllocationFailure(failure)
                Result.failure(failure)
            }
            main.execute { completion(result) }
        }
    }

    override fun delete(file: File, completion: (Result<Unit>) -> Unit) {
        io.execute {
            val result = try {
                require(file in owned) { "Not an owned temporary capture." }
                // Do not follow a replaced symlink or delete another path through a changed parent.
                require(file.canonicalFile == file.absoluteFile && !Files.isSymbolicLink(file.toPath()))
                Files.deleteIfExists(file.toPath())
                owned -= file
                Result.success(Unit)
            } catch (failure: Exception) {
                onCleanupFailure(failure)
                Result.failure(failure)
            }
            main.execute { completion(result) }
        }
    }
}
