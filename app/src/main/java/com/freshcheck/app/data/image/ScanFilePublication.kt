package com.freshcheck.app.data.image

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Publication protocol for ALL immutable image/identity/attempt writers in this app.
 *
 * ATOMIC_MOVE alone may replace an existing target. The permanent lock inode, an OS file lock
 * shared across processes, and a JVM lock shared across instances cover the existence check AND
 * rename. Never delete/replace the lock file. Readers need no lock: the final name is absent or
 * contains complete, synced bytes. Unsupported locking/atomic rename fails closed, without copy
 * to the final name or a non-atomic fallback.
 *
 * Reserved app-private namespaces require participating writers. This is not protection against
 * malicious same-UID code, external rollback or a legacy binary that bypasses this protocol.
 * It does not coordinate Room, lease snapshot updates or cleanup. As before, file sync is not
 * a guarantee against arbitrary power loss; no directory-fsync/power-loss guarantee is claimed.
 */
internal object ScanFilePublication {
    const val LOCK = ".scan-file-publication.lock"
    private val localLocks = ConcurrentHashMap<String, ReentrantLock>()

    /** Consumes ONLY this operation's synced staging file; never the borrowed camera/gallery file. */
    fun move(part: File, destination: File, applicationFiles: File) {
        val base = applicationFiles.canonicalFile
        require(base.isDirectory) { "Publication lock directory is unavailable." }
        require(part.parentFile == destination.parentFile && part != destination)
        checked(part.parentFile!!, part)
        checked(destination.parentFile!!, destination)
        require(Files.readAttributes(part.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile)
        val lockFile = File(base, LOCK)
        checked(base, lockFile)
        val local = localLocks.getOrPut(lockFile.path) { ReentrantLock() }
        local.lockInterruptibly()
        try {
            // NOFOLLOW_LINKS also prevents a redirected lock inode at open time.
            FileChannel.open(lockFile.toPath(), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
                channel.lock().use {
                    checked(base, lockFile)
                    require(Files.readAttributes(lockFile.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile)
                    interrupted()
                    checked(destination.parentFile!!, destination)
                    // Only NoSuchFileException means absent. Access errors must NOT permit rename.
                    val exists = try {
                        Files.readAttributes(destination.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                        true
                    } catch (_: NoSuchFileException) { false }
                    if (exists) throw FileAlreadyExistsException(destination.path)
                    interrupted()
                    Files.move(part.toPath(), destination.toPath(), ATOMIC_MOVE)
                }
            }
        } finally { local.unlock() }
    }

    /**
     * Metadata staging is durable evidence and must remain. Publish a synced sibling copy, leaving
     * the original part untouched. An interrupted copy remains ordinary staging evidence. No old
     * part is swept, adopted or repaired. The caller bounds and validates metadata on every read.
     */
    fun retainAndPublish(part: File, destination: File, applicationFiles: File, maxBytes: Int) {
        checked(part.parentFile!!, part)
        val prefix = part.name.substringBefore('-') + "-"
        val copy = Files.createTempFile(part.parentFile!!.toPath(), prefix, ".part").toFile()
        FileInputStream(part).use { input ->
            FileOutputStream(copy).use { output ->
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    interrupted()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0 || count > maxBytes - total) throw IOException("Invalid publication staging size.")
                    output.write(buffer, 0, count)
                    total += count
                }
                if (total == 0) throw IOException("Empty publication staging.")
                output.fd.sync()
            }
        }
        move(copy, destination, applicationFiles)
    }

    private fun checked(parent: File, file: File) {
        if (Files.isSymbolicLink(file.toPath()) || file.canonicalFile != file.absoluteFile ||
            file.canonicalFile.parentFile != parent)
            throw IOException("Unsafe publication path.")
    }

    private fun interrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Publication interrupted.")
    }
}
