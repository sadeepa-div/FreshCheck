package com.freshcheck.app.data.image

import java.io.InputStream

/**
 * Sources are BORROWED and read-only. The caller retains source ownership and supplies current
 * read permission; importing neither obtains a persistent grant nor deletes/releases the source.
 * requestId identifies the future scanner handoff, not a food ID or destination filename.
 */
data class ImageImportRequest(val sourceUri: String, val requestId: String, val isDemo: Boolean = false)

enum class ScanImageFormat(val extension: String, val mimeType: String) {
    Jpeg("jpg", "image/jpeg"), Png("png", "image/png")
}

/**
 * Opaque metadata for an immutable file in this store's reserved directory. Not a renderer URI.
 * Ownership/readability must be verified through the store, never inferred from a URI scheme.
 * This is not a capability against malicious code running with the application's own UID.
 */
data class ManagedScanImage(
    val id: String,
    val format: ScanImageFormat,
    val byteCount: Long,
    val sha256: String
)

data class ScanImageConfig(
    val maxBytes: Long = 20L * 1024 * 1024,
    val maxPixels: Long = 100_000_000,
    val maxDimension: Int = 32768
) {
    init {
        require(maxBytes > 0 && maxPixels > 0 && maxDimension > 0)
        require(maxDimension <= 32768) { "Dimension limit must not exceed the decoder safety limit." }
    }
}

enum class ScanImageError {
    InvalidRequest, UnsupportedSource, PermissionDenied, UnreadableSource, EmptySource,
    TooLarge, UnsupportedImage, InsufficientStorage, StorageFailure, UnsafePath,
    NameCollision, InvalidReference, MissingImage, IntegrityMismatch, ReadFailure,
    InvalidLease, LeaseNotFound, CorruptJournal, JournalUnavailable, JournalFull, UnsupportedJournalVersion,
    IdentityUnavailable, CorruptIdentity, IdentityConflict, UnsupportedIdentityVersion
}
enum class ScanImageWarning { TemporaryCleanupPending }
sealed interface ScanImageResult<out T> {
    data class Success<T>(val value: T, val warnings: Set<ScanImageWarning> = emptySet()) : ScanImageResult<T>
    data class Failure(
        val error: ScanImageError,
        val message: String,
        val temporaryCleanupPending: Boolean = false
    ) : ScanImageResult<Nothing>
}

interface ScanImageStore {
    /** Cancellable; success means fully written/validated private bytes, not a Room save or lease. */
    suspend fun importImage(request: ImageImportRequest): ScanImageResult<ManagedScanImage>
    suspend fun verify(image: ManagedScanImage): ScanImageResult<Unit>

    /**
     * Opens only a verified owned file. The block runs on IO and must consume the stream here.
     * The store closes it before returning. Do not retain/return the stream or mutate its file.
     */
    suspend fun <T> read(image: ManagedScanImage, block: (InputStream) -> T): ScanImageResult<T>
}

/** Durable publication is implemented by PersistentScanImagePublication; publication is not a Room save or lease. */
interface ScanImageUriPublisher {
    /** Must first verify ownership and return a tested content/file URI for ProduceImage. */
    suspend fun publish(image: ManagedScanImage): ScanImageResult<String>
}

/** Immutable lease identity. Importing an image alone does not acquire one. */
data class PendingScanImageLease(val token: String, val requestId: String, val image: ManagedScanImage)
enum class ScanImageLeaseState { Pending, Released }
data class ScanImageLeaseRecord(val lease: PendingScanImageLease, val state: ScanImageLeaseState)
interface PendingScanImageLeases {
    suspend fun acquire(requestId: String, image: ManagedScanImage): ScanImageResult<PendingScanImageLease>
    /** Metadata only; inspection does not certify that image bytes remain available. */
    suspend fun inspect(token: String): ScanImageResult<ScanImageLeaseRecord>
    /** Never filters missing images out of recorded ownership. Unavailable journals fail explicitly. */
    suspend fun pending(): ScanImageResult<List<PendingScanImageLease>>
    /** Exact identity required. Releases pending ownership only; never deletes an image. */
    suspend fun release(lease: PendingScanImageLease): ScanImageResult<Unit>
}
