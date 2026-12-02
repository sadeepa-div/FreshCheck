package com.freshcheck.app.data.image

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * Exact, durable URI registration. Metadata resolution does not assert current byte availability.
 * No Room save, lease acquire/release, image import, deletion or scanner side effect occurs here.
 */
class PersistentScanImagePublication internal constructor(
    private val images: ScanImageStore,
    private val registry: ScanImageIdentityRegistry,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val storageFull: (IOException) -> Boolean = { false },
    private val diagnostic: (String, Throwable) -> Unit = { _, _ -> }
) : ScanImageUriPublisher, ScanImageReferenceResolver {
    companion object {
        private val publication = Mutex()
        fun authority(context: Context): String = "${context.packageName}.scanimages"
        fun create(context: Context): PersistentScanImagePublication {
            val app = context.applicationContext
            return PersistentScanImagePublication(InternalScanImageStore.create(app),
                ScanImageIdentityRegistry({ app.filesDir }, authority(app)), storageFull = ::androidStorageFull,
                diagnostic = scanFileDiagnostics(app))
        }
    }

    override suspend fun publish(image: ManagedScanImage): ScanImageResult<String> = withContext(io) {
        try {
            registry.reference(image) // Validate metadata before touching the image store.
            // Bounded process-local serialization; not the future shared cleanup coordination protocol.
            publication.withLock {
                currentCoroutineContext().ensureActive()
                when (val verified = images.verify(image)) {
                    is ScanImageResult.Failure -> verified
                    is ScanImageResult.Success -> {
                        val context = currentCoroutineContext()
                        val registered = runInterruptible { registry.register(image) { context.ensureActive() } }
                        context.ensureActive()
                        ScanImageResult.Success(registered, verified.warnings)
                    }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            diagnostic("Identity publication", failure)
            ScanImageResult.Failure(when {
                failure is ImageStoreFailure -> failure.code
                failure is SecurityException -> ScanImageError.PermissionDenied
                failure is IOException && storageFull(failure) -> ScanImageError.InsufficientStorage
                else -> ScanImageError.IdentityUnavailable
            }, "Image URI publication was not confirmed. Preserve the image and inspect/retry the same identity.")
        }
    }

    /** Missing/unknown records remain unresolved; corrupt/unreadable records throw, so Room reports Mapping failure. */
    override suspend fun resolve(reference: String): ScanImageReferenceResolution = withContext(io) {
        val context = currentCoroutineContext()
        context.ensureActive()
        val image = runInterruptible { registry.lookup(reference) { context.ensureActive() } }
        context.ensureActive()
        image?.let { ScanImageReferenceResolution.Managed(it) } ?: ScanImageReferenceResolution.Unresolved
    }

    /** Provider reads always verify current bytes, even when registration metadata remains valid. */
    internal suspend fun readable(reference: String): ScanImageResult<ManagedScanImage> {
        val image = (resolve(reference) as? ScanImageReferenceResolution.Managed)?.image
            ?: return ScanImageResult.Failure(ScanImageError.InvalidReference, "No authoritative image registration.")
        return when (val checked = images.verify(image)) {
            is ScanImageResult.Failure -> checked
            is ScanImageResult.Success -> ScanImageResult.Success(image, checked.warnings)
        }
    }
}
