package com.freshcheck.app.data.image

import java.io.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal data class LeaseJournalSnapshot(
    val records: List<ScanImageLeaseRecord>,
    val temporaryCleanupPending: Boolean = false
)

/**
 * Private metadata only. Called under the manager's shared canonical-path mutex on IO.
 * Missing/corrupt published snapshots never become empty. Only acquire can initialize a new root.
 */
internal class ScanImageLeaseJournal(
    private val applicationFiles: () -> File,
    private val files: LeaseJournalFiles = LeaseJournalFiles()
) {
    companion object {
        const val DIRECTORY = "scan_image_leases_v1"
        const val SNAPSHOT = "leases.snapshot"
        private const val INIT_PREFIX = ".scan-image-leases-init-"
    }

    fun lockKey(): String = location().path

    fun load(initialize: Boolean, checkActive: () -> Unit): LeaseJournalSnapshot {
        checkActive()
        val root = location()
        var cleanupPending = false
        if (!Files.exists(root.toPath(), NOFOLLOW_LINKS)) {
            if (!initialize) fail(ScanImageError.JournalUnavailable, "No lease journal is available; ownership is unknown.")
            cleanupPending = initialize(root, checkActive)
        }
        val staleParts = checkEntries(root)
        val snapshot = File(root, SNAPSHOT)
        if (!Files.isRegularFile(snapshot.toPath(), NOFOLLOW_LINKS))
            fail(ScanImageError.CorruptJournal, "Published lease journal snapshot is missing or invalid.")
        val encoded = ByteArrayOutputStream()
        files.input(snapshot).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (encoded.size() > ScanImageLeaseCodec.MAX_BYTES - count)
                    fail(ScanImageError.CorruptJournal, "Lease journal exceeds its supported size.")
                encoded.write(buffer, 0, count)
            }
        }
        return LeaseJournalSnapshot(ScanImageLeaseCodec.decode(encoded.toByteArray()), cleanupPending || staleParts)
    }

    /** Returns a cleanup warning; atomic replacement is the metadata commit point. */
    fun write(records: List<ScanImageLeaseRecord>, checkActive: () -> Unit): Boolean {
        val root = location()
        checkEntries(root)
        return writeSnapshot(root, records, checkActive)
    }

    private fun initialize(root: File, checkActive: () -> Unit): Boolean {
        val base = checkNotNull(root.parentFile)
        var stage: File? = null
        var published = false
        var primary: Throwable? = null
        var cleanupPending = false
        try {
            val candidate = files.createStage(base)
            checkStage(base, candidate)
            stage = candidate
            cleanupPending = writeSnapshot(candidate, emptyList(), checkActive)
            checkActive()
            // In-process writers share one mutex. There is no multi-process writer support.
            if (Files.exists(root.toPath(), NOFOLLOW_LINKS))
                fail(ScanImageError.JournalUnavailable, "Lease journal appeared during initialization; retry safely.")
            files.publishDirectory(candidate, root)
            published = true
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if (!published) stage?.let { directory ->
                try {
                    checkStage(base, directory)
                    val entries = directory.listFiles()
                        ?: throw IOException("Cannot inspect unpublished journal directory.")
                    entries.forEach { entry ->
                        checkedChild(directory, entry)
                        if (entry.name != SNAPSHOT && !partName(entry.name))
                            throw IOException("Unexpected initialization file.")
                        files.removePart(entry) // Own unpublished journal metadata, never image files.
                    }
                    files.removeStage(directory)
                } catch (cleanup: Exception) {
                    primary?.addSuppressed(LeaseJournalCleanupFailure(cleanup))
                }
            }
        }
        return cleanupPending
    }

    private fun writeSnapshot(root: File, records: List<ScanImageLeaseRecord>, checkActive: () -> Unit): Boolean {
        val encoded = ScanImageLeaseCodec.encode(records)
        var temporary: File? = null
        var primary: Throwable? = null
        var cleanupPending = false
        try {
            checkActive()
            val candidate = files.createPart(root)
            checkedChild(root, candidate)
            if (!partName(candidate.name)) fail(ScanImageError.UnsafePath, "Invalid lease temporary path.")
            temporary = candidate
            files.output(candidate).use { output ->
                var offset = 0
                while (offset < encoded.size) {
                    checkActive()
                    val count = minOf(8192, encoded.size - offset)
                    output.write(encoded, offset, count)
                    offset += count
                }
                output.fd.sync()
            }
            checkActive()
            val destination = File(root, SNAPSHOT)
            checkedChild(root, destination)
            files.replaceSnapshot(candidate, destination)
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            temporary?.let {
                try {
                    checkedChild(root, it)
                    files.removePart(it)
                } catch (cleanup: Exception) {
                    cleanupPending = true
                    primary?.addSuppressed(LeaseJournalCleanupFailure(cleanup))
                }
            }
        }
        return cleanupPending
    }

    private fun location(): File {
        val base = applicationFiles().canonicalFile
        if (!base.isDirectory) fail(ScanImageError.JournalUnavailable, "Private files directory is unavailable.")
        val root = File(base, DIRECTORY)
        if (Files.isSymbolicLink(root.toPath()) || root.canonicalFile != root.absoluteFile)
            fail(ScanImageError.UnsafePath, "Lease journal directory cannot be a redirected path.")
        return root
    }

    private fun checkEntries(root: File): Boolean {
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) || root.canonicalFile != root.absoluteFile)
            fail(ScanImageError.UnsafePath, "Lease journal directory is invalid.")
        val entries = root.listFiles()
            ?: fail(ScanImageError.JournalUnavailable, "Lease journal cannot be inspected.")
        var parts = false
        entries.forEach {
            checkedChild(root, it)
            if (!Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS))
                fail(ScanImageError.CorruptJournal, "Unexpected lease journal entry.")
            when {
                it.name == SNAPSHOT -> Unit
                partName(it.name) -> parts = true // Uncommitted temporary bytes; never interpreted as records.
                else -> fail(ScanImageError.CorruptJournal, "Unexpected lease journal entry.")
            }
        }
        return parts
    }

    private fun checkedChild(root: File, file: File) {
        if (Files.isSymbolicLink(file.toPath()) || file.canonicalFile != file.absoluteFile ||
            file.canonicalFile.parentFile != root)
            fail(ScanImageError.UnsafePath, "Lease journal path escapes its reserved directory.")
    }

    private fun checkStage(base: File, stage: File) {
        checkedChild(base, stage)
        if (!stage.name.startsWith(INIT_PREFIX) || !Files.isDirectory(stage.toPath(), NOFOLLOW_LINKS))
            fail(ScanImageError.UnsafePath, "Unsafe lease initialization directory.")
    }
    private fun partName(name: String) = name.matches(Regex("\\.write-[A-Za-z0-9_-]{1,128}\\.part"))
    private fun fail(code: ScanImageError, message: String): Nothing = throw ImageStoreFailure(code, message)
}

internal class LeaseJournalCleanupFailure(cause: Exception) : IOException("Journal temporary cleanup was not confirmed.", cause)

/** Test fault port; no image path is accepted by the journal's validated call sites. */
internal open class LeaseJournalFiles {
    open fun createStage(base: File): File = Files.createTempDirectory(base.toPath(), ".scan-image-leases-init-").toFile()
    open fun createPart(root: File): File = Files.createTempFile(root.toPath(), ".write-", ".part").toFile()
    open fun input(file: File): InputStream = FileInputStream(file)
    open fun output(file: File): FileOutputStream = FileOutputStream(file)
    open fun replaceSnapshot(part: File, destination: File) {
        Files.move(part.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }
    open fun publishDirectory(stage: File, root: File) { Files.move(stage.toPath(), root.toPath(), ATOMIC_MOVE) }
    open fun removePart(file: File) { Files.deleteIfExists(file.toPath()) }
    open fun removeStage(directory: File) { Files.deleteIfExists(directory.toPath()) }
}
