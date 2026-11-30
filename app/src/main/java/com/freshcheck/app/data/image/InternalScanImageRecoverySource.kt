package com.freshcheck.app.data.image

import android.content.Context
import kotlinx.coroutines.*
import java.io.File
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Collections

/**
 * Read-only observations of reserved private namespaces. No image identity is reconstructed from a
 * filename, and no entry is opened as image content. Nothing is created, repaired, replayed or deleted.
 */
class InternalScanImageRecoverySource internal constructor(
    private val applicationFiles: () -> File,
    private val files: ScanImageRecoveryFiles = ScanImageRecoveryFiles(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val maxEntries: Int = 10_000
) : ScanImageRecoverySource {
    init { require(maxEntries > 0) }
    companion object {
        fun create(context: Context): InternalScanImageRecoverySource {
            val app = context.applicationContext
            return InternalScanImageRecoverySource({ app.filesDir })
        }
    }

    override suspend fun inspect(): ScanImageResult<ScanImageRecoveryInventory> = withContext(io) {
        val context = currentCoroutineContext()
        try {
            val result = runInterruptible { inspectBlocking { context.ensureActive() } }
            context.ensureActive()
            ScanImageResult.Success(result)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            context.ensureActive()
            ScanImageResult.Failure(when (failure) {
                is ImageStoreFailure -> failure.code
                is SecurityException -> ScanImageError.PermissionDenied
                else -> ScanImageError.ReadFailure
            }, "Private recovery evidence could not be safely inspected; preserve all files.")
        }
    }

    private fun inspectBlocking(checkActive: () -> Unit): ScanImageRecoveryInventory {
        checkActive()
        val supplied = applicationFiles().absoluteFile
        if (attributes(supplied)?.isSymbolicLink == true) unsafe()
        val base = supplied.canonicalFile
        if (attributes(base)?.isDirectory != true)
            throw ImageStoreFailure(ScanImageError.ReadFailure, "Private files directory is unavailable.")
        val artifacts = ArrayList<ScanImageRecoveryArtifact>()
        var examined = 0
        fun inspectEntries(root: File, include: (File) -> Boolean = { true }, block: (File, BasicFileAttributes) -> Unit) {
            files.entries(root).use { entries ->
                entries.forEach { path ->
                    checkActive()
                    if (++examined > maxEntries)
                        throw ImageStoreFailure(ScanImageError.TooLarge, "Recovery inventory limit exceeded.")
                    val entry = path.toFile().absoluteFile
                    if (!include(entry)) return@forEach
                    checkedChild(root, entry)
                    val metadata = attributes(entry)
                        ?: throw ImageStoreFailure(ScanImageError.ReadFailure, "Recovery entry changed during inspection.")
                    if (metadata.isSymbolicLink || (!metadata.isRegularFile && !metadata.isDirectory)) unsafe()
                    block(entry, metadata)
                }
            }
        }
        fun directory(name: String): File? {
            val dir = File(base, name)
            checkedChild(base, dir)
            val metadata = attributes(dir) ?: return null
            if (metadata.isSymbolicLink || !metadata.isDirectory) unsafe()
            return dir
        }
        val images = directory(InternalScanImageStore.DIRECTORY)
        images?.let { root ->
            inspectEntries(root) { entry, metadata ->
                val kind = when {
                    !metadata.isRegularFile -> ScanImageRecoveryArtifactKind.UnexpectedEntry
                    entry.name.matches(Regex("\\.import-[A-Za-z0-9_-]{1,128}\\.part")) ->
                        ScanImageRecoveryArtifactKind.ImportTemporary
                    else -> ScanImageRecoveryArtifactKind.ImageEntry
                }
                artifacts += ScanImageRecoveryArtifact(kind, entry.name, if (metadata.isRegularFile) metadata.size() else null)
            }
        }
        val journal = directory(ScanImageLeaseJournal.DIRECTORY)
        journal?.let { root ->
            inspectEntries(root) { entry, metadata ->
                if (entry.name != ScanImageLeaseJournal.SNAPSHOT || !metadata.isRegularFile) {
                    val kind = if (metadata.isRegularFile &&
                        entry.name.matches(Regex("\\.write-[A-Za-z0-9_-]{1,128}\\.part")))
                        ScanImageRecoveryArtifactKind.JournalTemporary else ScanImageRecoveryArtifactKind.UnexpectedEntry
                    artifacts += ScanImageRecoveryArtifact(kind, entry.name, if (metadata.isRegularFile) metadata.size() else null)
                }
            }
        }
        // Only inspect direct initialization-directory entries; do not descend into them or other app data.
        inspectEntries(base, { it.name.startsWith(".scan-image-leases-init-") }) { entry, metadata ->
            if (entry.name.startsWith(".scan-image-leases-init-")) {
                artifacts += ScanImageRecoveryArtifact(
                    if (metadata.isDirectory) ScanImageRecoveryArtifactKind.JournalInitialization
                    else ScanImageRecoveryArtifactKind.UnexpectedEntry, entry.name, null)
            }
        }
        checkActive()
        return ScanImageRecoveryInventory(images != null, journal != null, Collections.unmodifiableList(artifacts))
    }

    private fun attributes(file: File): BasicFileAttributes? = try { files.attributes(file) }
        catch (_: NoSuchFileException) { null } // Access/IO errors must NOT look like an absent directory.
    private fun checkedChild(root: File, child: File) {
        if (child.canonicalFile != child.absoluteFile || child.canonicalFile.parentFile != root) unsafe()
    }
    private fun unsafe(): Nothing = throw ImageStoreFailure(ScanImageError.UnsafePath, "Unsafe recovery path.")
}

/** Read-only fault port for isolated tests. There is deliberately no write/delete method. */
internal open class ScanImageRecoveryFiles {
    open fun entries(directory: File): DirectoryStream<Path> = Files.newDirectoryStream(directory.toPath())
    open fun attributes(file: File): BasicFileAttributes =
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
}
