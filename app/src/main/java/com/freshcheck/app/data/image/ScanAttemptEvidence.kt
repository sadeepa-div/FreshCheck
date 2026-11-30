package com.freshcheck.app.data.image

import com.freshcheck.app.ui.scan.ScanMode
import com.freshcheck.app.ui.scan.ScanRequest
import java.io.*
import java.security.MessageDigest
import java.time.Instant

/** Proposed input evidence only: neither accepted analysis nor a Room commit certificate. */
data class ScanAttemptIntent(
    val request: ScanRequest,
    val scannedAt: Instant,
    val lease: PendingScanImageLease,
    val imageUri: String,
    val createsFood: Boolean,
    val inputSha256: String
)

sealed interface ScanAttemptEvidence {
    /** Missing enrollment is NOT permission to adopt a legacy lease or replay a save. */
    data object NotEnrolled : ScanAttemptEvidence
    data class Ready(val lease: PendingScanImageLease) : ScanAttemptEvidence
    data class Recorded(val intent: ScanAttemptIntent) : ScanAttemptEvidence
    data class Incomplete(val message: String) : ScanAttemptEvidence
    data class Corrupt(val message: String) : ScanAttemptEvidence
    data class Unavailable(val message: String) : ScanAttemptEvidence
}
internal sealed interface ScanAttemptClaim {
    data class Granted(val intent: ScanAttemptIntent) : ScanAttemptClaim
    data class Blocked(val evidence: ScanAttemptEvidence) : ScanAttemptClaim
}
internal interface ScanAttemptStore {
    suspend fun inspect(requestId: String): ScanAttemptEvidence
    suspend fun claim(input: ManagedScanSave): ScanAttemptClaim
}

/** Versioned deterministic encoding, including exact UTF-16 code units and original sub-millisecond time. */
internal object ScanAttemptCodec {
    const val MAX_RECORD_BYTES = 65536
    private const val MAX_INPUT_BYTES = 131072
    private const val MAX_CHARS = 16384
    private const val MAGIC = 0x46434154
    private const val VERSION = 1

    private class Encoder(val bytes: ByteArrayOutputStream = ByteArrayOutputStream()) : DataOutputStream(bytes) {
        fun text(value: String) {
            require(value.length <= MAX_CHARS && bytes.size() <= MAX_INPUT_BYTES - 4 - value.length * 2)
            writeInt(value.length)
            value.forEach { writeChar(it.code) }
        }
        fun optional(value: String?) { writeBoolean(value != null); value?.let(::text) }
        fun image(value: ManagedScanImage) { text(value.id); text(value.format.name); writeLong(value.byteCount); text(value.sha256) }
        fun lease(value: PendingScanImageLease) { text(value.token); text(value.requestId); image(value.image) }
    }
    private fun DataInputStream.text(): String {
        val size = readInt()
        require(size in 0..MAX_CHARS && size <= available() / 2)
        return CharArray(size) { readChar() }.concatToString()
    }
    private fun DataInputStream.flag(): Boolean = readUnsignedByte().also { require(it in 0..1) } == 1
    private fun DataInputStream.optional() = if (flag()) text() else null
    private fun DataInputStream.image() = ManagedScanImage(text(), ScanImageFormat.valueOf(text()), readLong(), text())
    private fun DataInputStream.lease() = PendingScanImageLease(text(), text(), image()).also {
        require(ScanImageLeaseCodec.identityValid(it))
    }
    private fun payload(kind: Int, write: Encoder.() -> Unit): ByteArray {
        val output = Encoder()
        output.writeInt(MAGIC); output.writeInt(VERSION); output.writeByte(kind); write.invoke(output)
        val body = output.bytes.toByteArray()
        require(body.size <= MAX_RECORD_BYTES - 32)
        return body + MessageDigest.getInstance("SHA-256").digest(body)
    }
    private fun <T> decode(bytes: ByteArray, kind: Int, read: DataInputStream.() -> T): T {
        require(bytes.size in 42..MAX_RECORD_BYTES)
        val body = bytes.copyOfRange(0, bytes.size - 32)
        require(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(body), bytes.copyOfRange(body.size, bytes.size)))
        return DataInputStream(ByteArrayInputStream(body)).use {
            require(it.readInt() == MAGIC && it.readInt() == VERSION && it.readUnsignedByte() == kind)
            val value = read.invoke(it)
            require(it.available() == 0)
            value
        }
    }
    fun leaseBytes(lease: PendingScanImageLease): ByteArray {
        require(ScanImageLeaseCodec.identityValid(lease))
        return payload(1) { lease(lease) }
    }
    fun readLease(bytes: ByteArray): PendingScanImageLease = decode(bytes, 1) { lease() }
    fun intentBytes(intent: ScanAttemptIntent): ByteArray = payload(2) {
        lease(intent.lease); text(intent.request.mode.name); optional(intent.request.rescanFoodId)
        writeLong(intent.scannedAt.epochSecond); writeInt(intent.scannedAt.nano)
        text(intent.imageUri); writeBoolean(intent.createsFood); text(intent.inputSha256)
    }
    fun readIntent(bytes: ByteArray): ScanAttemptIntent = decode(bytes, 2) {
        val lease = lease()
        val mode = ScanMode.valueOf(text())
        val target = optional()
        target?.let { require(it.isNotBlank() && !it.startsWith("demo-", true)) }
        val second = readLong()
        val nano = readInt().also { require(it in 0..999999999) }
        val at = Instant.ofEpochSecond(second, nano.toLong()).also { it.toEpochMilli() }
        val uri = text().also { require(it.isNotBlank()) }
        val creates = flag()
        require(creates == (mode == ScanMode.AfterBuying && target == null))
        val hash = text().also { require(it.matches(Regex("[0-9a-f]{64}"))) }
        ScanAttemptIntent(ScanRequest(lease.requestId, mode, target), at, lease, uri, creates, hash)
    }
    fun describe(input: ManagedScanSave): ScanAttemptIntent {
        val submission = input.submission
        require(ScanImageLeaseCodec.identityValid(input.lease) && input.lease.image == input.image &&
            input.lease.requestId == submission.request.requestId && !submission.result.isDemo && input.newFood?.isDemo != true)
        val at = requireNotNull(submission.scannedAt)
        val uri = requireNotNull(submission.result.imageUri).also { require(it.isNotBlank()) }
        val output = Encoder()
        with(output) {
            writeInt(VERSION)
            text(submission.request.requestId); text(submission.request.mode.name); optional(submission.rescanFoodId)
            writeLong(at.epochSecond); writeInt(at.nano)
            image(input.image); lease(input.lease)
            with(submission.result) {
                text(produceName); text(category.name); text(condition.name)
                writeBoolean(confidence != null); confidence?.let { writeInt(it.toRawBits()) }
                optional(imageUri); optional(analyzedAtLabel); writeBoolean(isDemo); optional(produceId)
                writeBoolean(guidance != null)
                guidance?.let { text(it.location); text(it.recheck); text(it.handling); optional(it.reminder) }
            }
            writeBoolean(input.newFood != null)
            input.newFood?.let {
                text(it.name); text(it.category.name); writeLong(it.quantity.toRawBits()); text(it.unit); text(it.storage.name)
                writeLong(it.added.toEpochDay()); writeBoolean(it.recheck != null); it.recheck?.let { date -> writeLong(date.toEpochDay()) }
                text(it.notes); optional(it.produceId); writeBoolean(it.isDemo)
            }
        }
        require(output.bytes.size() <= MAX_INPUT_BYTES)
        val hash = hash(output.bytes.toByteArray())
        return ScanAttemptIntent(submission.request, at, input.lease, uri, input.newFood != null, hash)
    }
    fun key(requestId: String): String {
        require(ScanImageLeaseCodec.requestValid(requestId))
        return hash(requestId.toByteArray(Charsets.US_ASCII))
    }
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
