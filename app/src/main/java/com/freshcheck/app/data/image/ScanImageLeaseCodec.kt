package com.freshcheck.app.data.image

import java.io.*
import java.security.MessageDigest
import java.util.UUID

/** Bounded, checksummed binary snapshot. No untrusted object deserialization or implicit defaults. */
internal object ScanImageLeaseCodec {
    const val MAX_RECORDS = 10_000 // Includes released identities; no automatic pruning.
    const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAGIC = 0x46434c53 // FCLS
    private const val VERSION = 1

    fun tokenValid(value: String) = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    fun requestValid(value: String) = value.matches(Regex("[A-Za-z0-9_-]{1,128}")) &&
        !value.startsWith("demo-", ignoreCase = true)
    fun imageValid(image: ManagedScanImage) = tokenValid(image.id) && image.byteCount > 0 &&
        image.sha256.matches(Regex("[0-9a-f]{64}"))
    fun identityValid(lease: PendingScanImageLease) =
        tokenValid(lease.token) && requestValid(lease.requestId) && imageValid(lease.image)

    fun encode(records: List<ScanImageLeaseRecord>): ByteArray {
        validate(records)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(MAGIC)
            output.writeInt(VERSION)
            output.writeInt(records.size)
            records.sortedBy { it.lease.token }.forEach { record ->
                val lease = record.lease
                output.writeUTF(lease.token)
                output.writeUTF(lease.requestId)
                output.writeUTF(lease.image.id)
                output.writeUTF(lease.image.format.name)
                output.writeLong(lease.image.byteCount)
                output.writeUTF(lease.image.sha256)
                output.writeByte(if (record.state == ScanImageLeaseState.Pending) 0 else 1)
            }
        }
        val payload = bytes.toByteArray()
        if (payload.size > MAX_BYTES - 32) fail(ScanImageError.JournalFull, "Lease journal size limit reached.")
        return payload + MessageDigest.getInstance("SHA-256").digest(payload)
    }

    fun decode(bytes: ByteArray): List<ScanImageLeaseRecord> {
        if (bytes.size !in 44..MAX_BYTES) corrupt()
        val payload = bytes.copyOfRange(0, bytes.size - 32)
        if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload),
                bytes.copyOfRange(bytes.size - 32, bytes.size))) corrupt()
        try {
            DataInputStream(ByteArrayInputStream(payload)).use { input ->
                if (input.readInt() != MAGIC) corrupt()
                if (input.readInt() != VERSION)
                    fail(ScanImageError.UnsupportedJournalVersion, "Unsupported lease journal version; no records were changed.")
                val count = input.readInt()
                if (count !in 0..MAX_RECORDS) corrupt()
                val records = List(count) {
                    val token = input.readUTF()
                    val request = input.readUTF()
                    val id = input.readUTF()
                    val format = ScanImageFormat.valueOf(input.readUTF())
                    val size = input.readLong()
                    val digest = input.readUTF()
                    val state = when (input.readUnsignedByte()) {
                        0 -> ScanImageLeaseState.Pending
                        1 -> ScanImageLeaseState.Released
                        else -> corrupt()
                    }
                    ScanImageLeaseRecord(PendingScanImageLease(token, request,
                        ManagedScanImage(id, format, size, digest)), state)
                }
                if (input.available() != 0) corrupt()
                validate(records)
                return records
            }
        } catch (failure: ImageStoreFailure) { throw failure }
        catch (_: IOException) { corrupt() }
        catch (_: IllegalArgumentException) { corrupt() }
    }

    private fun validate(records: List<ScanImageLeaseRecord>) {
        if (records.size > MAX_RECORDS) fail(ScanImageError.JournalFull, "Lease journal record limit reached.")
        if (records.any { !identityValid(it.lease) } ||
            records.map { it.lease.token }.distinct().size != records.size) corrupt()
        val active = records.filter { it.state == ScanImageLeaseState.Pending }
        if (active.map { it.lease.requestId to it.lease.image }.distinct().size != active.size) corrupt()
    }
    private fun corrupt(): Nothing = fail(ScanImageError.CorruptJournal,
        "Lease journal is malformed or corrupted; ownership cannot be established.")
    private fun fail(code: ScanImageError, message: String): Nothing = throw ImageStoreFailure(code, message)
}
