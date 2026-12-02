package com.freshcheck.app.data.image

import android.content.Context
import kotlinx.coroutines.*
import java.io.*
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

/** Append-only enrollment plus exclusive attempt reservation; never repairs, replaces or deletes evidence. */
internal class DurableScanAttemptJournal(
    private val applicationFiles: () -> File,
    private val files: ScanAttemptFiles = ScanAttemptFiles(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val diagnostic: (String, Throwable) -> Unit = { _, _ -> }
) : ScanAttemptStore {
    companion object {
        const val DIRECTORY = "scan_save_attempts_v1"
        fun create(context: Context): DurableScanAttemptJournal {
            val app = context.applicationContext
            return DurableScanAttemptJournal({ app.filesDir }, diagnostic = scanFileDiagnostics(app))
        }
    }

    /** Called only for a first-ever request in the production lease manager's retained journal. */
    internal suspend fun enroll(lease: PendingScanImageLease): Unit = operation {
        val key = ScanAttemptCodec.key(lease.requestId)
        val encoded = ScanAttemptCodec.leaseBytes(lease)
        val root = root(create = true) ?: throw IOException("Attempt root unavailable.")
        val directory = child(root, key)
        checkActive()
        try { files.directory(directory) }
        catch (_: FileAlreadyExistsException) {
            if (observe(lease.requestId) == ScanAttemptEvidence.Ready(lease)) return@operation
            throw IOException("Existing or incomplete request enrollment cannot be adopted.")
        }
        publish(directory, "lease", encoded)
        checkActive()
        if (observe(lease.requestId) != ScanAttemptEvidence.Ready(lease))
            throw IOException("Request enrollment could not be confirmed.")
    }

    override suspend fun inspect(requestId: String): ScanAttemptEvidence = try {
        operation { observe(requestId) }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: IllegalArgumentException) { ScanAttemptEvidence.Corrupt("Invalid request or attempt metadata.") }
    catch (_: UnsafeAttemptPath) { ScanAttemptEvidence.Corrupt("Attempt evidence is unsafe, redirected or contradictory.") }
    catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        ScanAttemptEvidence.Unavailable("Durable attempt evidence is unavailable; absence is not established.")
    }

    override suspend fun claim(input: ManagedScanSave): ScanAttemptClaim = try {
        operation {
            val intent = ScanAttemptCodec.describe(input)
            val before = observe(intent.request.requestId)
            if (before != ScanAttemptEvidence.Ready(input.lease)) return@operation ScanAttemptClaim.Blocked(before)
            val directory = requestDirectory(intent.request.requestId) ?: return@operation ScanAttemptClaim.Blocked(ScanAttemptEvidence.NotEnrolled)
            val attempt = child(directory, "attempt")
            checkActive()
            try { files.directory(attempt) }
            catch (_: FileAlreadyExistsException) {
                return@operation ScanAttemptClaim.Blocked(observe(intent.request.requestId))
            }
            // Creating this directory is the exclusive reservation, BEFORE any Room mutation.
            publish(attempt, "intent", ScanAttemptCodec.intentBytes(intent))
            checkActive()
            if (observe(intent.request.requestId) != ScanAttemptEvidence.Recorded(intent))
                return@operation ScanAttemptClaim.Blocked(ScanAttemptEvidence.Corrupt("Attempt publication could not be confirmed."))
            ScanAttemptClaim.Granted(intent)
        }
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        ScanAttemptClaim.Blocked(ScanAttemptEvidence.Unavailable("Attempt reservation was not confirmed. Inspect preserved evidence; never retry a mutation automatically."))
    }

    private fun observe(requestId: String): ScanAttemptEvidence {
        val directory = requestDirectory(requestId) ?: return ScanAttemptEvidence.NotEnrolled
        validateDirectory(directory, setOf("lease.record", "attempt"), "lease")
        val leaseBytes = read(child(directory, "lease.record"))
            ?: return ScanAttemptEvidence.Incomplete("Request enrollment exists without a complete lease record.")
        val lease = try { ScanAttemptCodec.readLease(leaseBytes) }
        catch (_: Exception) { return ScanAttemptEvidence.Corrupt("Lease enrollment is corrupt or has an unsupported version.") }
        if (lease.requestId != requestId) return ScanAttemptEvidence.Corrupt("Enrollment does not match the exact request ID.")
        val attempt = child(directory, "attempt")
        val attributes = attributes(attempt) ?: return ScanAttemptEvidence.Ready(lease)
        if (!attributes.isDirectory) return ScanAttemptEvidence.Corrupt("Attempt reservation is not a directory.")
        validateDirectory(attempt, setOf("intent.record"), "intent")
        val intentBytes = read(child(attempt, "intent.record"))
            ?: return ScanAttemptEvidence.Incomplete("Attempt is reserved but its complete intent is missing. Mutation status is unknown.")
        val intent = try { ScanAttemptCodec.readIntent(intentBytes) }
        catch (_: Exception) { return ScanAttemptEvidence.Corrupt("Attempt intent is corrupt or has an unsupported version.") }
        if (intent.lease != lease) return ScanAttemptEvidence.Corrupt("Attempt contradicts the original lease enrollment.")
        return ScanAttemptEvidence.Recorded(intent)
    }

    private fun requestDirectory(requestId: String): File? {
        val key = ScanAttemptCodec.key(requestId)
        val root = root(create = false) ?: return null
        val directory = child(root, key)
        val attributes = attributes(directory) ?: return null
        if (!attributes.isDirectory) throw UnsafeAttemptPath()
        return directory
    }
    private fun root(create: Boolean): File? {
        val base = applicationFiles().canonicalFile
        if (!base.isDirectory) throw IOException("Private files unavailable.")
        val root = child(base, DIRECTORY)
        var attributes = attributes(root)
        if (attributes == null && create) {
            checkActive()
            try { files.directory(root) } catch (_: FileAlreadyExistsException) { }
            attributes = attributes(root)
        }
        if (attributes == null) return null
        if (!attributes.isDirectory) throw UnsafeAttemptPath()
        return root
    }
    private fun validateDirectory(directory: File, allowed: Set<String>, prefix: String) {
        val attributes = attributes(directory) ?: throw IOException("Attempt evidence disappeared.")
        if (!attributes.isDirectory) throw UnsafeAttemptPath()
        files.entries(directory).use { entries ->
            var count = 0
            val staging = mutableListOf<File>()
            for (entry in entries) {
                checkActive()
                if (++count > 64) throw IOException("Attempt directory exceeds its evidence bound.")
                val name = entry.fileName.toString()
                val checked = child(directory, name)
                val attrs = attributes(checked) ?: throw IOException("Attempt evidence disappeared.")
                if (name == "attempt" && "attempt" in allowed) {
                    if (!attrs.isDirectory) throw UnsafeAttemptPath()
                } else if (!attrs.isRegularFile || (name !in allowed &&
                        !name.matches(Regex("\\.$prefix-[A-Za-z0-9_-]+\\.part")))) throw UnsafeAttemptPath()
                if (name.startsWith(".$prefix-")) staging += checked
            }
            val committed = child(directory, "$prefix.record")
            if (attributes(committed) != null) {
                val bytes = read(committed) ?: throw IOException("Attempt evidence disappeared.")
                // New publications retain independent synced copies; legacy hard-link aliases also
                // compare equal. Every part is bounded/read, and ANY differing/partial part blocks use.
                if (staging.any { read(it)?.contentEquals(bytes) != true }) throw UnsafeAttemptPath()
            }
        }
    }
    private fun read(file: File): ByteArray? {
        val attrs = attributes(file) ?: return null
        require(attrs.isRegularFile && attrs.size() in 1..ScanAttemptCodec.MAX_RECORD_BYTES.toLong())
        return files.input(file).use { input ->
            val buffer = ByteArray(4096)
            val output = ByteArrayOutputStream()
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) throw IOException("Attempt read made no progress.")
                require(output.size() <= ScanAttemptCodec.MAX_RECORD_BYTES - count)
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }
    private fun publish(directory: File, kind: String, bytes: ByteArray) {
        checkActive()
        val part = files.part(directory, kind)
        val checked = child(directory, part.name)
        if (checked != part || !part.name.matches(Regex("\\.$kind-[A-Za-z0-9_-]+\\.part"))) throw UnsafeAttemptPath()
        files.output(part).use {
            checkActive(); it.write(bytes); it.fd.sync()
        }
        checkActive()
        files.publish(part, child(directory, "$kind.record"), applicationFiles().canonicalFile)
        // Keep ALL staging files, even after success, cancellation, or failure.
    }
    private fun attributes(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) { null }
    private fun child(parent: File, name: String): File = File(parent, name).also {
        if (Files.isSymbolicLink(it.toPath()) || it.canonicalFile != it.absoluteFile || it.canonicalFile.parentFile != parent)
            throw UnsafeAttemptPath()
    }
    private val active = ThreadLocal<() -> Unit>()
    private fun checkActive() = checkNotNull(active.get()).invoke()
    private suspend fun <T> operation(block: () -> T): T = withContext(io) {
        val context = currentCoroutineContext()
        runInterruptible {
            active.set { context.ensureActive() }
            try { checkActive(); block().also { checkActive() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                checkActive()
                diagnostic("Attempt journal", failure)
                throw failure
            } finally { active.remove() }
        }
    }
    private class UnsafeAttemptPath : IOException("Unsafe attempt evidence path.")
}

/** No delete, replace or repair port. Tests inject faults without exhausting real storage. */
internal open class ScanAttemptFiles {
    open fun directory(file: File) { Files.createDirectory(file.toPath()) }
    open fun part(directory: File, kind: String): File = Files.createTempFile(directory.toPath(), ".$kind-", ".part").toFile()
    open fun output(file: File): FileOutputStream = FileOutputStream(file)
    open fun input(file: File): InputStream = FileInputStream(file)
    open fun entries(directory: File): java.nio.file.DirectoryStream<java.nio.file.Path> = Files.newDirectoryStream(directory.toPath())
    open fun publish(part: File, destination: File, applicationFiles: File) {
        ScanFilePublication.retainAndPublish(part, destination, applicationFiles, ScanAttemptCodec.MAX_RECORD_BYTES)
    }
}
