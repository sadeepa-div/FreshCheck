package com.freshcheck.app.data.image

import java.io.*
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** Append-only metadata. No image, lease, Room or metadata deletion/overwrite operation exists. */
internal class ScanImageIdentityRegistry(
    private val applicationFiles: () -> File,
    private val authority: String,
    private val files: IdentityRegistryFiles = IdentityRegistryFiles()
) {
    companion object {
        const val DIRECTORY = "scan_image_identities_v1"
        private const val MAX_BYTES = 2048
        private const val MAGIC = 0x46434944
        private const val VERSION = 1
    }

    init { require(authority.matches(Regex("[A-Za-z0-9_.-]+"))) }

    fun reference(image: ManagedScanImage): String {
        requireIdentity(image)
        return "content://$authority/v1/${image.id}"
    }

    /** Strict byte-for-byte namespace check is routing only; the record is the authority. */
    fun id(reference: String): String? {
        val value = reference.removePrefix("content://$authority/v1/")
        return value.takeIf { reference == "content://$authority/v1/$it" &&
            runCatching { java.util.UUID.fromString(it).toString() == it }.getOrDefault(false) }
    }

    fun lookup(reference: String, checkActive: () -> Unit): ManagedScanImage? {
        val id = id(reference) ?: return null
        checkActive()
        val root = root(create = false) ?: return null
        val record = child(root, "$id.identity")
        val attributes = attributes(record) ?: return null
        if (!attributes.isRegularFile || attributes.size() !in 1..MAX_BYTES.toLong())
            fail(ScanImageError.CorruptIdentity, "Managed image identity record is invalid.")
        val bytes = files.input(record).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(512)
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) fail(ScanImageError.IdentityUnavailable, "Identity read made no progress.")
                if (output.size() > MAX_BYTES - count)
                    fail(ScanImageError.CorruptIdentity, "Managed image identity record is oversized.")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        return decode(bytes, reference)
    }

    /** All immutable publishers join the permanent OS lock protocol across instances/processes. */
    fun register(image: ManagedScanImage, checkActive: () -> Unit): String {
        val uri = reference(image)
        lookup(uri, checkActive)?.let {
            if (it != image) fail(ScanImageError.IdentityConflict, "An immutable identity already exists for this image ID.")
            return uri
        }
        val encoded = encode(image, uri)
        val root = checkNotNull(root(create = true))
        checkActive()
        val part = files.createPart(root)
        checked(root, part)
        if (!part.name.matches(Regex("\\.register-[A-Za-z0-9_-]+\\.part")))
            fail(ScanImageError.UnsafePath, "Invalid identity staging entry.")
        files.output(part).use {
            checkActive()
            it.write(encoded)
            it.fd.sync()
        }
        checkActive()
        val destination = child(root, "${image.id}.identity")
        try {
            files.publish(part, destination, root.parentFile!!)
        } catch (_: FileAlreadyExistsException) {
            if (lookup(uri, checkActive) != image)
                fail(ScanImageError.IdentityConflict, "A competing identity publication conflicts.")
        }
        // Staging metadata is intentionally preserved, including interrupted attempts. Never sweep it.
        checkActive()
        if (lookup(uri, checkActive) != image)
            fail(ScanImageError.CorruptIdentity, "Published identity could not be confirmed.")
        return uri
    }

    private fun encode(image: ManagedScanImage, uri: String): ByteArray {
        val body = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use {
                it.writeInt(MAGIC); it.writeInt(VERSION)
                it.writeUTF(uri); it.writeUTF(image.id); it.writeUTF(image.format.name)
                it.writeLong(image.byteCount); it.writeUTF(image.sha256)
            }
        }.toByteArray()
        val encoded = body + MessageDigest.getInstance("SHA-256").digest(body)
        if (encoded.size > MAX_BYTES) fail(ScanImageError.InvalidReference, "Identity metadata exceeds its bound.")
        return encoded
    }

    private fun decode(bytes: ByteArray, expected: String): ManagedScanImage {
        try {
            if (bytes.size <= 32) fail(ScanImageError.CorruptIdentity, "Truncated identity record.")
            val body = bytes.copyOfRange(0, bytes.size - 32)
            if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(body),
                    bytes.copyOfRange(body.size, bytes.size)))
                fail(ScanImageError.CorruptIdentity, "Identity checksum mismatch.")
            return DataInputStream(ByteArrayInputStream(body)).use {
                if (it.readInt() != MAGIC) fail(ScanImageError.CorruptIdentity, "Unknown identity record.")
                if (it.readInt() != VERSION) fail(ScanImageError.UnsupportedIdentityVersion, "Unsupported identity version.")
                val uri = it.readUTF()
                val image = ManagedScanImage(it.readUTF(), ScanImageFormat.valueOf(it.readUTF()), it.readLong(), it.readUTF())
                requireIdentity(image)
                if (it.available() != 0 || uri != expected || reference(image) != expected)
                    fail(ScanImageError.CorruptIdentity, "Identity record does not match the exact registered URI.")
                image
            }
        } catch (failure: ImageStoreFailure) { throw failure }
        catch (_: Exception) { fail(ScanImageError.CorruptIdentity, "Identity record cannot be decoded.") }
    }

    private fun requireIdentity(image: ManagedScanImage) {
        if (!ScanImageLeaseCodec.imageValid(image))
            fail(ScanImageError.InvalidReference, "Invalid managed image identity.")
    }

    private fun root(create: Boolean): File? {
        val base = applicationFiles().canonicalFile
        if (!base.isDirectory) fail(ScanImageError.IdentityUnavailable, "Application files are unavailable.")
        val root = File(base, DIRECTORY)
        checked(base, root)
        var attributes = attributes(root)
        if (attributes == null && create) {
            try { Files.createDirectory(root.toPath()) } catch (_: FileAlreadyExistsException) { }
            attributes = attributes(root)
        }
        if (attributes == null) return null
        if (!attributes.isDirectory) fail(ScanImageError.UnsafePath, "Identity registry is not a private directory.")
        return root
    }

    private fun child(root: File, name: String) = File(root, name).also { checked(root, it) }
    private fun checked(root: File, file: File) {
        if (Files.isSymbolicLink(file.toPath()) || file.canonicalFile != file.absoluteFile ||
            file.canonicalFile.parentFile != root)
            fail(ScanImageError.UnsafePath, "Identity path redirects outside its reserved directory.")
    }
    private fun attributes(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) { null }
    private fun fail(code: ScanImageError, message: String): Nothing = throw ImageStoreFailure(code, message)
}

/** Fault boundary for isolated tests. Publishing never replaces a committed identity. */
internal open class IdentityRegistryFiles {
    open fun createPart(root: File): File = Files.createTempFile(root.toPath(), ".register-", ".part").toFile()
    open fun input(file: File): InputStream = FileInputStream(file)
    open fun output(file: File): FileOutputStream = FileOutputStream(file)
    open fun publish(part: File, destination: File, applicationFiles: File) {
        ScanFilePublication.retainAndPublish(part, destination, applicationFiles, 2048)
    }
}
