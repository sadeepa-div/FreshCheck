package com.freshcheck.app.data.image

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Single-process durable pending ownership. Every manager reloads the checked snapshot under the
 * same canonical-path mutex. Never expires a lease, deletes an image, or confirms a Room commit.
 */
class ScanImageLeaseManager internal constructor(
    private val images: ScanImageStore,
    private val journal: ScanImageLeaseJournal,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val newToken: () -> String = { UUID.randomUUID().toString() },
    private val storageFull: (IOException) -> Boolean = { false },
    private val enrollFreshRequest: (suspend (PendingScanImageLease) -> Unit)? = null
) : PendingScanImageLeases {
    companion object {
        private val locks = ConcurrentHashMap<String, Mutex>()
        fun create(context: Context, images: ScanImageStore): ScanImageLeaseManager {
            val app = context.applicationContext
            return ScanImageLeaseManager(images, ScanImageLeaseJournal({ app.filesDir }),
                storageFull = ::androidStorageFull,
                enrollFreshRequest = DurableScanAttemptJournal.create(app)::enroll)
        }
    }

    override suspend fun acquire(requestId: String, image: ManagedScanImage): ScanImageResult<PendingScanImageLease> {
        if (!ScanImageLeaseCodec.requestValid(requestId))
            return ScanImageResult.Failure(ScanImageError.InvalidRequest, "A real non-demo request ID is required.")
        if (!ScanImageLeaseCodec.imageValid(image))
            return ScanImageResult.Failure(ScanImageError.InvalidReference, "Invalid or demo-related managed image reference.")
        return operation {
            when (val verified = images.verify(image)) {
                is ScanImageResult.Failure -> verified
                is ScanImageResult.Success -> {
                    val state = load(initialize = true)
                    val existing = state.records.firstOrNull { it.state == ScanImageLeaseState.Pending &&
                        it.lease.requestId == requestId && it.lease.image == image }
                    if (existing != null) success(existing.lease, state.temporaryCleanupPending)
                    else {
                        if (state.records.size >= ScanImageLeaseCodec.MAX_RECORDS)
                            fail(ScanImageError.JournalFull, "Lease journal is full; existing ownership was preserved.")
                        var token: String? = null
                        repeat(4) {
                            if (token == null) {
                                val candidate = newToken()
                                if (!ScanImageLeaseCodec.tokenValid(candidate))
                                    fail(ScanImageError.InvalidLease, "Generated lease token is invalid.")
                                if (state.records.none { it.lease.token == candidate }) token = candidate
                            }
                        }
                        val lease = PendingScanImageLease(token
                            ?: fail(ScanImageError.NameCollision, "Unable to allocate a unique lease token."), requestId, image)
                        // Never retroactively enroll a legacy/reused request, including released journal history.
                        if (state.records.none { it.lease.requestId == requestId }) {
                            enrollFreshRequest?.invoke(lease)
                        }
                        val cleanup = write(state.records + ScanImageLeaseRecord(lease, ScanImageLeaseState.Pending))
                        success(lease, cleanup || state.temporaryCleanupPending)
                    }
                }
            }
        }
    }

    override suspend fun inspect(token: String): ScanImageResult<ScanImageLeaseRecord> {
        if (!ScanImageLeaseCodec.tokenValid(token))
            return ScanImageResult.Failure(ScanImageError.InvalidLease, "Invalid lease token.")
        return operation {
            val state = load()
            val record = state.records.firstOrNull { it.lease.token == token }
                ?: fail(ScanImageError.LeaseNotFound, "Lease token is not recorded.")
            success(record, state.temporaryCleanupPending)
        }
    }

    override suspend fun pending(): ScanImageResult<List<PendingScanImageLease>> = operation {
        val state = load()
        success(state.records.filter { it.state == ScanImageLeaseState.Pending }.map { it.lease }.toList(),
            state.temporaryCleanupPending)
    }

    override suspend fun release(lease: PendingScanImageLease): ScanImageResult<Unit> {
        if (!ScanImageLeaseCodec.identityValid(lease))
            return ScanImageResult.Failure(ScanImageError.InvalidLease, "Invalid lease identity.")
        return operation {
            val state = load()
            val record = state.records.firstOrNull { it.lease.token == lease.token }
                ?: fail(ScanImageError.LeaseNotFound, "Lease token is not recorded.")
            if (record.lease != lease) fail(ScanImageError.InvalidLease, "Lease request or image identity does not match.")
            if (record.state == ScanImageLeaseState.Released) success(Unit, state.temporaryCleanupPending)
            else when (val verified = images.verify(lease.image)) {
                is ScanImageResult.Failure -> verified // Keep pending ownership if the image cannot be verified.
                is ScanImageResult.Success -> {
                    val cleanup = write(state.records.map {
                        if (it.lease.token == lease.token) it.copy(state = ScanImageLeaseState.Released) else it
                    })
                    success(Unit, cleanup || state.temporaryCleanupPending)
                }
            }
        }
    }

    private suspend fun load(initialize: Boolean = false): LeaseJournalSnapshot {
        val context = currentCoroutineContext()
        return runInterruptible { journal.load(initialize) { context.ensureActive() } }
    }
    private suspend fun write(records: List<ScanImageLeaseRecord>): Boolean {
        val context = currentCoroutineContext()
        return runInterruptible { journal.write(records) { context.ensureActive() } }
    }

    private suspend fun <T> operation(block: suspend () -> ScanImageResult<T>): ScanImageResult<T> = withContext(io) {
        try {
            val mutex = locks.computeIfAbsent(journal.lockKey()) { Mutex() }
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                val result = block()
                currentCoroutineContext().ensureActive()
                result
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val error = when {
                failure is ImageStoreFailure -> failure.code
                failure is SecurityException -> ScanImageError.PermissionDenied
                failure is IOException && storageFull(failure) -> ScanImageError.InsufficientStorage
                else -> ScanImageError.JournalUnavailable
            }
            ScanImageResult.Failure(error, if (failure is ImageStoreFailure)
                failure.message ?: "Lease operation failed." else
                "Lease journal operation was not confirmed; inspect durable state before retrying.",
                temporaryCleanupPending = cleanupFailed(failure))
        }
    }

    // Coroutine stack-trace recovery may wrap the original exception and its suppressed cleanup error.
    private fun cleanupFailed(failure: Throwable): Boolean {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            if (current.suppressed.any { it is LeaseJournalCleanupFailure }) return true
            current = current.cause
        }
        return false
    }

    private fun <T> success(value: T, warning: Boolean) = ScanImageResult.Success(value,
        if (warning) setOf(ScanImageWarning.TemporaryCleanupPending) else emptySet())
    private fun fail(code: ScanImageError, message: String): Nothing = throw ImageStoreFailure(code, message)
}
