package com.freshcheck.app.data.image

import android.content.Context
import kotlinx.coroutines.*
import java.io.*
import java.net.URI
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID

/**
 * Reserved filesDir/scan_images_v1 namespace. No final-image delete/update, Room, journal or UI API.
 * All production IO is dispatched to IO. Internal ports allow isolated JVM fault tests.
 */
class InternalScanImageStore internal constructor(
    private val applicationFiles: () -> File,
    private val source: ScanImageSource,
    private val inspector: ScanImageInspector,
    private val config: ScanImageConfig = ScanImageConfig(),
    private val files: ScanImageFiles = ScanImageFiles(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val storageFull: (IOException) -> Boolean = { false },
    private val diagnostic: (String, Throwable) -> Unit = { _, _ -> }
) : ScanImageStore {
    companion object {
        const val DIRECTORY = "scan_images_v1"
        private const val BUFFER_SIZE = 8192
        fun create(context: Context, config: ScanImageConfig = ScanImageConfig()): InternalScanImageStore {
            val app = context.applicationContext
            return InternalScanImageStore({ app.filesDir }, AndroidScanImageSource(app.contentResolver),
                AndroidScanImageInspector(), config, storageFull = ::androidStorageFull,
                diagnostic = scanFileDiagnostics(app))
        }
    }

    override suspend fun importImage(request: ImageImportRequest): ScanImageResult<ManagedScanImage> =
        withContext(io) {
            val context = currentCoroutineContext()
            runInterruptible { importBlocking(request) { context.ensureActive() } }
        }

    private fun importBlocking(request: ImageImportRequest, checkActive: () -> Unit): ScanImageResult<ManagedScanImage> {
        var temporary: File? = null
        var primary: Throwable? = null
        var cleanupPending = false
        var result: ScanImageResult<ManagedScanImage>? = null
        try {
            checkActive()
            validateRequest(request)
            val root = root(create = true)
            val candidate = files.createTemporary(root)
            checkTemporary(root, candidate)
            temporary = candidate
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            val input = try { source.open(request.sourceUri) }
                catch (error: IOException) { throw ImageStoreFailure(ScanImageError.UnreadableSource, "Image source could not be opened.").apply { initCause(error) } }
            input.use { borrowed ->
                files.output(candidate).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        checkActive()
                        var count = sourceRead { borrowed.read(buffer) }
                        if (count == 0) {
                            val one = sourceRead { borrowed.read() }
                            if (one < 0) break
                            buffer[0] = one.toByte()
                            count = 1
                        }
                        if (count < 0) break
                        if (count.toLong() > config.maxBytes - size)
                            fail(ScanImageError.TooLarge, "Image exceeds the configured byte limit.")
                        if (root.usableSpace in 1 until count.toLong())
                            fail(ScanImageError.InsufficientStorage, "Not enough private storage for this image.")
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        size += count
                    }
                    if (size == 0L) fail(ScanImageError.EmptySource, "Image source is empty.")
                    output.fd.sync()
                }
            }
            checkActive()
            val format = supportedContainer(candidate)
                ?: fail(ScanImageError.UnsupportedImage, "Only complete JPEG and PNG images are supported.")
            if (!inspector.isDecodable(candidate, format, config))
                fail(ScanImageError.UnsupportedImage, "Image cannot be decoded within the configured format and dimension limits.")
            checkActive()
            val hash = digest.digest().toHex()
            var completed: ManagedScanImage? = null
            repeat(4) {
                if (completed == null) {
                    checkActive()
                    val id = newId()
                    if (!validId(id)) fail(ScanImageError.InvalidReference, "Invalid generated image ID.")
                    val reference = ManagedScanImage(id, format, size, hash)
                    val destination = ownedPath(root, reference)
                    try {
                        // Atomic new directory entry for complete, synced bytes; NEVER replaces a file.
                        files.publish(candidate, destination, root.parentFile!!)
                        completed = reference
                    } catch (_: FileAlreadyExistsException) {
                        // A collision gets another ID, never an overwrite.
                    }
                }
            }
            result = ScanImageResult.Success(completed
                ?: fail(ScanImageError.NameCollision, "Could not allocate a unique image filename."))
        } catch (cancelled: CancellationException) {
            primary = cancelled
            throw cancelled
        } catch (failure: Exception) {
            try { checkActive() } catch (cancelled: CancellationException) {
                primary = cancelled
                throw cancelled
            }
            result = errorResult(failure, ScanImageError.StorageFailure)
        } catch (fatal: Error) {
            primary = fatal
            throw fatal
        } finally {
            temporary?.let { part ->
                try {
                    checkTemporary(root(create = false), part)
                    files.removeTemporary(part)
                } catch (cleanup: Exception) {
                    cleanupPending = true
                    diagnostic("Image staging cleanup", cleanup)
                    primary?.addSuppressed(cleanup)
                }
            }
        }
        return when (val completedResult = checkNotNull(result)) {
            is ScanImageResult.Success -> if (cleanupPending)
                completedResult.copy(warnings = setOf(ScanImageWarning.TemporaryCleanupPending)) else completedResult
            is ScanImageResult.Failure -> completedResult.copy(temporaryCleanupPending = cleanupPending)
        }
    }

    override suspend fun verify(image: ManagedScanImage): ScanImageResult<Unit> = read(image) { Unit }

    override suspend fun <T> read(image: ManagedScanImage, block: (InputStream) -> T): ScanImageResult<T> =
        withContext(io) {
            val context = currentCoroutineContext()
            runInterruptible {
                try {
                    context.ensureActive()
                    validateReference(image)
                    val root = root(create = false)
                    val file = ownedPath(root, image)
                    if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
                        fail(ScanImageError.MissingImage, "Managed image is missing.")
                    if (file.length() != image.byteCount)
                        fail(ScanImageError.IntegrityMismatch, "Managed image length changed.")
                    val digest = MessageDigest.getInstance("SHA-256")
                    FileInputStream(file).use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var total = 0L
                        while (true) {
                            context.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > image.byteCount) fail(ScanImageError.IntegrityMismatch, "Managed image changed.")
                            digest.update(buffer, 0, count)
                        }
                        if (total != image.byteCount || digest.digest().toHex() != image.sha256)
                            fail(ScanImageError.IntegrityMismatch, "Managed image bytes changed.")
                    }
                    context.ensureActive()
                    // Re-check containment before reopening. The reserved directory is trusted app-private storage.
                    val reopened = ownedPath(root(create = false), image)
                    FileInputStream(reopened).use { ScanImageResult.Success(block(it)) }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    context.ensureActive()
                    errorResult(failure, ScanImageError.ReadFailure)
                }
            }
        }

    private fun root(create: Boolean): File {
        val base = applicationFiles().canonicalFile
        if (!base.isDirectory) fail(ScanImageError.UnsafePath, "Application files directory is unavailable.")
        val root = File(base, DIRECTORY)
        if (Files.isSymbolicLink(root.toPath()) || root.canonicalFile != root.absoluteFile)
            fail(ScanImageError.UnsafePath, "Managed directory must not redirect to another path.")
        if (create && !Files.exists(root.toPath(), NOFOLLOW_LINKS)) {
            try { Files.createDirectory(root.toPath()) } catch (_: FileAlreadyExistsException) { }
        }
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
            fail(ScanImageError.MissingImage, "Managed image directory is unavailable.")
        return root
    }

    private fun ownedPath(root: File, image: ManagedScanImage): File {
        validateReference(image)
        val path = File(root, "${image.id}.${image.format.extension}")
        if (Files.isSymbolicLink(path.toPath()) || path.canonicalFile.parentFile != root ||
            path.canonicalFile != path.absoluteFile)
            fail(ScanImageError.UnsafePath, "Managed image path is outside its reserved directory.")
        return path
    }

    private fun checkTemporary(root: File, file: File) {
        if (!file.name.startsWith(".import-") || !file.name.endsWith(".part") ||
            Files.isSymbolicLink(file.toPath()) || file.canonicalFile.parentFile != root ||
            file.canonicalFile != file.absoluteFile)
            fail(ScanImageError.UnsafePath, "Temporary image path is invalid.")
    }

    private fun validateReference(image: ManagedScanImage) {
        if (!validId(image.id) || image.byteCount !in 1..config.maxBytes ||
            !image.sha256.matches(Regex("[0-9a-f]{64}")))
            fail(ScanImageError.InvalidReference, "Invalid managed image reference.")
    }

    private fun validateRequest(request: ImageImportRequest) {
        if (request.isDemo || !request.requestId.matches(Regex("[A-Za-z0-9_-]{1,128}")) ||
            request.requestId.startsWith("demo-", ignoreCase = true))
            fail(ScanImageError.InvalidRequest, "A real scan request ID and non-demo source are required.")
        val uri = try { URI(request.sourceUri) } catch (_: Exception) {
            fail(ScanImageError.InvalidRequest, "Malformed image source URI.")
        }
        if (uri.isOpaque || uri.scheme !in setOf("content", "file"))
            fail(ScanImageError.UnsupportedSource, "Only readable content and local file URIs are supported.")
        if (uri.path.orEmpty().split('/').any { it == "." || it == ".." })
            fail(ScanImageError.UnsafePath, "Image source must not contain path traversal.")
        if (uri.scheme == "file" && (!uri.rawAuthority.isNullOrEmpty() ||
                !uri.path.orEmpty().startsWith("/") || uri.rawQuery != null || uri.rawFragment != null))
            fail(ScanImageError.UnsupportedSource, "A local absolute file URI is required.")
        if (uri.scheme == "content" && uri.rawAuthority.isNullOrBlank())
            fail(ScanImageError.UnsupportedSource, "A content provider authority is required.")
    }

    private fun errorResult(failure: Exception, fallback: ScanImageError): ScanImageResult.Failure {
        diagnostic(if (fallback == ScanImageError.StorageFailure) "Image import" else "Managed image read", failure)
        val code = when {
            failure is ImageStoreFailure -> failure.code
            failure is SecurityException -> ScanImageError.PermissionDenied
            failure is IOException && storageFull(failure) -> ScanImageError.InsufficientStorage
            else -> fallback
        }
        return ScanImageResult.Failure(code, when (code) {
            ScanImageError.PermissionDenied -> "Read permission or private storage access was denied."
            ScanImageError.InsufficientStorage -> "Not enough private storage for this image."
            else -> if (failure is ImageStoreFailure) failure.message ?: "Image operation failed."
                else "Image operation failed; no successful result was confirmed."
        })
    }

    private fun sourceRead(block: () -> Int): Int = try { block() }
        catch (failure: IOException) {
            throw ImageStoreFailure(ScanImageError.UnreadableSource, "Image source was interrupted or unreadable.").apply { initCause(failure) }
        }
    private fun validId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun fail(code: ScanImageError, message: String): Nothing = throw ImageStoreFailure(code, message)
}

/** Narrow file port for fault tests. It has no operation for deleting a finalized image. */
internal open class ScanImageFiles {
    open fun createTemporary(root: File): File = Files.createTempFile(root.toPath(), ".import-", ".part").toFile()
    open fun output(file: File): FileOutputStream = FileOutputStream(file)
    open fun publish(temporary: File, destination: File, applicationFiles: File) {
        ScanFilePublication.move(temporary, destination, applicationFiles)
    }
    open fun removeTemporary(file: File) { Files.deleteIfExists(file.toPath()) }
}
