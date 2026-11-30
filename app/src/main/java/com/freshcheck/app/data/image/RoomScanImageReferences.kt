package com.freshcheck.app.data.image

import com.freshcheck.app.data.local.dao.ScanImageReferenceCount
import com.freshcheck.app.data.local.dao.ScanRecordDao
import kotlinx.coroutines.*
import java.util.Collections
import java.util.UUID

/** Only suspend SELECT operations are exposed through this internal test boundary. */
internal interface ScanImageReferenceSource {
    suspend fun count(reference: String): Long
    suspend fun snapshot(): List<ScanImageReferenceCount>
}

class RoomScanImageReferences internal constructor(
    private val source: ScanImageReferenceSource,
    private val resolver: ScanImageReferenceResolver = UnresolvedScanImageReferenceResolver,
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ScanImageReferences {
    companion object {
        /** Explicit production wiring; the context-free constructor remains conservative for legacy callers. */
        fun create(context: android.content.Context, dao: ScanRecordDao): RoomScanImageReferences =
            RoomScanImageReferences(dao, PersistentScanImagePublication.create(context))
    }

    constructor(
        dao: ScanRecordDao,
        resolver: ScanImageReferenceResolver = UnresolvedScanImageReferenceResolver
    ) : this(object : ScanImageReferenceSource {
        override suspend fun count(reference: String) = dao.countImageReferences(reference)
        override suspend fun snapshot() = dao.imageReferenceSnapshot()
    }, resolver)

    override suspend fun count(reference: String?): ScanImageReferenceResult<Long> = operation {
        countExact(requireReference(reference))
    }

    override suspend fun inspect(reference: String?): ScanImageReferenceResult<PersistedScanImageReference> = operation {
        val exact = requireReference(reference)
        PersistedScanImageReference(exact, countExact(exact), resolve(exact))
    }

    override suspend fun snapshot(): ScanImageReferenceResult<ScanImageReferenceSnapshot> = operation {
        readSnapshot()
    }

    override suspend fun inspectManaged(image: ManagedScanImage): ScanImageReferenceResult<ManagedImageReferenceInspection> =
        operation {
            if (!validIdentity(image)) fail(ScanImageReferenceError.InvalidManagedIdentity, "Invalid managed image metadata.")
            val state = readSnapshot() // One SELECT, never repeated per-reference queries.
            var matches = 0L
            var unresolved = 0L
            state.references.forEach { row ->
                currentCoroutineContext().ensureActive()
                when (val mapping = row.resolution) {
                    null, ScanImageReferenceResolution.External -> Unit
                    ScanImageReferenceResolution.Unresolved -> unresolved += row.referenceCount
                    is ScanImageReferenceResolution.Managed -> when {
                        mapping.image == image -> matches += row.referenceCount
                        mapping.image.id == image.id -> unresolved += row.referenceCount
                        else -> Unit
                    }
                }
            }
            ManagedImageReferenceInspection(image, matches, unresolved, when {
                matches > 0 -> ManagedImageReferenceStatus.Referenced
                unresolved > 0 -> ManagedImageReferenceStatus.Unresolved
                else -> ManagedImageReferenceStatus.NotReferenced
            })
        }

    private suspend fun countExact(reference: String): Long {
        val count = database { source.count(reference) }
        if (count < 0) fail(ScanImageReferenceError.InvalidSnapshot, "Invalid database reference count.")
        return count
    }

    private suspend fun readSnapshot(): ScanImageReferenceSnapshot {
        val rows = database { source.snapshot() }
        val seen = HashSet<String?>()
        var total = 0L
        val mapped = rows.map { row ->
            currentCoroutineContext().ensureActive()
            if (row.referenceCount <= 0 || !seen.add(row.imageUri))
                fail(ScanImageReferenceError.InvalidSnapshot, "Invalid grouped reference snapshot.")
            total = try { Math.addExact(total, row.referenceCount) }
                catch (_: ArithmeticException) {
                    fail(ScanImageReferenceError.InvalidSnapshot, "Reference count exceeds the supported range.")
                }
            PersistedScanImageReference(row.imageUri, row.referenceCount, row.imageUri?.let { resolve(it) })
        }
        return ScanImageReferenceSnapshot(Collections.unmodifiableList(mapped), total)
    }

    private suspend fun resolve(reference: String): ScanImageReferenceResolution {
        // Blank persisted data is retained as ambiguous, never silently discarded or called external.
        if (reference.isBlank()) return ScanImageReferenceResolution.Unresolved
        return try {
            currentCoroutineContext().ensureActive()
            val mapped = resolver.resolve(reference)
            if (mapped is ScanImageReferenceResolution.Managed && !validIdentity(mapped.image))
                fail(ScanImageReferenceError.Mapping, "The URI mapper returned invalid managed image metadata.")
            mapped
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: TrackingFailure) { throw failure }
        catch (_: Exception) { fail(ScanImageReferenceError.Mapping, "Persisted image identity could not be resolved.") }
    }

    private fun requireReference(reference: String?): String {
        if (reference.isNullOrBlank())
            fail(ScanImageReferenceError.InvalidReference, "A nonblank persisted image reference is required.")
        return reference // Do not trim, normalize, decode or rewrite legacy URI text.
    }

    private fun validIdentity(image: ManagedScanImage) =
        runCatching { UUID.fromString(image.id).toString() == image.id }.getOrDefault(false) &&
            image.byteCount > 0 && image.sha256.matches(Regex("[0-9a-f]{64}"))

    private suspend fun <T> database(block: suspend () -> T): T = try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { fail(ScanImageReferenceError.Database, "Image reference query failed; no count was confirmed.") }

    private suspend fun <T> operation(block: suspend () -> T): ScanImageReferenceResult<T> = withContext(io) {
        try {
            currentCoroutineContext().ensureActive()
            val value = block()
            currentCoroutineContext().ensureActive()
            ScanImageReferenceResult.Success(value)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: TrackingFailure) {
            currentCoroutineContext().ensureActive()
            ScanImageReferenceResult.Failure(failure.error, failure.message ?: "Reference inspection failed.")
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            ScanImageReferenceResult.Failure(ScanImageReferenceError.InvalidSnapshot, "Reference inspection was not confirmed.")
        }
    }

    private class TrackingFailure(val error: ScanImageReferenceError, message: String) : Exception(message)
    private fun fail(error: ScanImageReferenceError, message: String): Nothing = throw TrackingFailure(error, message)
}
