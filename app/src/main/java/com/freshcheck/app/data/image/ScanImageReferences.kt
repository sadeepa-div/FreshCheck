package com.freshcheck.app.data.image

/** A database lookup failure is never a successful zero count. Cancellation is always rethrown. */
enum class ScanImageReferenceError { InvalidReference, InvalidManagedIdentity, Database, Mapping, InvalidSnapshot }
sealed interface ScanImageReferenceResult<out T> {
    data class Success<T>(val value: T) : ScanImageReferenceResult<T>
    data class Failure(val error: ScanImageReferenceError, val message: String) : ScanImageReferenceResult<Nothing>
}

/**
 * Metadata classification ONLY, never file ownership/readability verification.
 * External requires an authoritative mapping policy; a content/file scheme alone proves nothing.
 */
sealed interface ScanImageReferenceResolution {
    data class Managed(val image: ManagedScanImage) : ScanImageReferenceResolution
    data object External : ScanImageReferenceResolution
    data object Unresolved : ScanImageReferenceResolution
}

/**
 * Read-only identity adapter. PersistentScanImagePublication resolves exact durable registrations.
 * Never guess managed identity from a filename, UUID substring, URI scheme or a demo reference.
 * Managed metadata must later be verified separately through ScanImageStore.
 */
fun interface ScanImageReferenceResolver {
    suspend fun resolve(reference: String): ScanImageReferenceResolution
}

/** Conservative fallback for callers without the production identity registry. Never adopts legacy values. */
object UnresolvedScanImageReferenceResolver : ScanImageReferenceResolver {
    override suspend fun resolve(reference: String) = ScanImageReferenceResolution.Unresolved
}

/** Raw persisted text is preserved exactly; null resolution is reserved for SQL NULL (no image). */
data class PersistedScanImageReference(
    val reference: String?,
    val referenceCount: Long,
    val resolution: ScanImageReferenceResolution?
) {
    /** SQL NULL groups audit scans without an image; they do not reference an image. */
    val isReferenced: Boolean get() = reference != null && referenceCount > 0
}

/** One grouped SELECT over all scan records. Entries include SQL NULL and malformed/blank text. */
data class ScanImageReferenceSnapshot(
    val references: List<PersistedScanImageReference>,
    val totalScanCount: Long
)

enum class ManagedImageReferenceStatus { Referenced, NotReferenced, Unresolved }
data class ManagedImageReferenceInspection(
    val image: ManagedScanImage,
    val matchingReferenceCount: Long,
    /** Includes unknown URI mappings and conflicting metadata for this image's UUID. */
    val unresolvedReferenceCount: Long,
    val status: ManagedImageReferenceStatus
)

/**
 * Independently callable, read-only Room reference tracking, with no image store or lease access.
 * A successful zero count/NotReferenced describes database state only, NEVER permission to delete.
 */
interface ScanImageReferences {
    /** Exact binary text count; null/blank lookup input fails rather than implying an unused image. */
    suspend fun count(reference: String?): ScanImageReferenceResult<Long>
    /** Exact count and classification. Malformed but nonblank text is counted without normalization. */
    suspend fun inspect(reference: String?): ScanImageReferenceResult<PersistedScanImageReference>
    suspend fun snapshot(): ScanImageReferenceResult<ScanImageReferenceSnapshot>
    /** Unknown references make absence inconclusive; this does not verify image ownership. */
    suspend fun inspectManaged(image: ManagedScanImage): ScanImageReferenceResult<ManagedImageReferenceInspection>
}
