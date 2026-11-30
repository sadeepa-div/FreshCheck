package com.freshcheck.app.data.image

import android.content.Context
import com.freshcheck.app.data.local.database.FreshCheckDatabase
import com.freshcheck.app.data.repository.DatabaseResult
import com.freshcheck.app.integration.FreshCheckViewModel
import com.freshcheck.app.navigation.UiOperationResult
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock

/**
 * Explicit backend only. Requires an accepted ViewModel submission and the same Room database used
 * by its repository. The local mutex is not writer exclusion for existing delete/history paths.
 */
class ManagedScanPersistenceCoordinator internal constructor(
    private val images: ScanImageStore,
    private val leases: PendingScanImageLeases,
    private val publisher: ScanImageUriPublisher,
    private val resolver: ScanImageReferenceResolver,
    private val commits: ScanCommitInspector,
    private val writer: AcceptedScanWriter,
    private val clock: Clock = Clock.systemDefaultZone(),
    private val io: CoroutineDispatcher = Dispatchers.IO
) {
    companion object {
        /** Pass the SAME database that backs owner. No singleton graph, startup job or UI wiring is added. */
        fun create(context: Context, owner: FreshCheckViewModel, database: FreshCheckDatabase): ManagedScanPersistenceCoordinator {
            val images = InternalScanImageStore.create(context)
            val publication = PersistentScanImagePublication.create(context)
            return ManagedScanPersistenceCoordinator(images, ScanImageLeaseManager.create(context, images),
                publication, publication, RoomScanCommitInspector(database), ViewModelAcceptedScanWriter(owner))
        }
    }
    private val mutex = Mutex()
    private val attempted = mutableSetOf<String>()

    suspend fun save(input: ManagedScanSave): ManagedScanSaveResult = withContext(io) {
        mutex.withLock {
            managedScanProblem(input, clock)?.let { return@withLock ManagedScanSaveResult.Rejected(it) }
            var acknowledged = false
            var enteredMutation = false
            var evidence: ScanCommitInspection? = null
            val request = input.submission.request.requestId
            try {
                val before = inspectLocked(input)
                evidence = before.commit
                if (before.problems.isNotEmpty())
                    return@withLock ManagedScanSaveResult.ReconciliationRequired(before.problems.joinToString(" "), inspection = evidence)
                if ((before.lease as? ScanImageResult.Success)?.value?.state != ScanImageLeaseState.Pending)
                    return@withLock ManagedScanSaveResult.Rejected("The exact lease is not pending. Inspect existing persistence; no mutation was attempted.")
                if (before.commit != ScanCommitInspection.NotFound || request in attempted)
                    return@withLock ManagedScanSaveResult.ReconciliationRequired("This request already exists or was attempted. Inspect it; no mutation was replayed.", inspection = evidence)
                val published = publisher.publish(input.image)
                if (published !is ScanImageResult.Success || published.value != input.submission.result.imageUri || published.warnings.isNotEmpty())
                    return@withLock ManagedScanSaveResult.ReconciliationRequired("Exact URI publication was not confirmed; pending ownership is retained.", inspection = evidence)
                currentCoroutineContext().ensureActive()
                attempted += request
                enteredMutation = true
                val write = writer.save(input) // Production adapter ONLY calls existing accepted-analysis ViewModel methods.
                currentCoroutineContext().ensureActive()
                acknowledged = write is ScanWriteAcknowledgement.Confirmed
                val after = inspectLocked(input)
                evidence = after.commit
                if (!acknowledged || after.problems.isNotEmpty() || after.commit !is ScanCommitInspection.ExactMatch)
                    return@withLock ManagedScanSaveResult.ReconciliationRequired(
                        (write as? ScanWriteAcknowledgement.NotConfirmed)?.message
                            ?: "Persistence or exact post-commit evidence is incomplete. Preserve pending ownership.",
                        acknowledged, evidence)
                val receipt = after.commit.receipt
                val expected = (write as ScanWriteAcknowledgement.Confirmed).expected
                if (expected != null && expected != receipt)
                    return@withLock ManagedScanSaveResult.ReconciliationRequired("Returned IDs differ from the authoritative Room record.", true, evidence)
                if ((after.lease as? ScanImageResult.Success)?.value?.state != ScanImageLeaseState.Pending)
                    return@withLock ManagedScanSaveResult.ReconciliationRequired("Lease ownership changed during persistence.", true, evidence)
                currentCoroutineContext().ensureActive()
                // Release metadata only AFTER acknowledged mutation and fresh exact Room evidence.
                val release = leases.release(input.lease)
                currentCoroutineContext().ensureActive()
                if (release !is ScanImageResult.Success || release.warnings.isNotEmpty())
                    return@withLock ManagedScanSaveResult.ReconciliationRequired("Room is confirmed; lease release needs reconciliation. Do not replay the save.", true, evidence)
                val durable = leases.inspect(input.lease.token)
                if (durable !is ScanImageResult.Success || durable.warnings.isNotEmpty() ||
                    durable.value != ScanImageLeaseRecord(input.lease, ScanImageLeaseState.Released))
                    return@withLock ManagedScanSaveResult.ReconciliationRequired("Room is confirmed; durable lease release could not be re-read.", true, evidence)
                ManagedScanSaveResult.Confirmed(receipt)
            } catch (cancelled: CancellationException) {
                if (enteredMutation) throw ManagedScanSaveCancelled(request, cancelled)
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                ManagedScanSaveResult.ReconciliationRequired("A coordination boundary failed. Inspect Room and lease state; no mutation will be retried automatically.", acknowledged, evidence)
            }
        }
    }

    /** Safe after uncertain commit/release or object recreation. Never publishes, saves or releases anything. */
    suspend fun inspect(input: ManagedScanSave): ManagedScanReconciliation = withContext(io) {
        mutex.withLock { inspectLocked(input) }
    }

    private suspend fun inspectLocked(input: ManagedScanSave): ManagedScanReconciliation {
        managedScanProblem(input, clock)?.let {
            return ManagedScanReconciliation(listOf(it), ScanCommitInspection.Unavailable(it), null, null, null)
        }
        val problems = mutableListOf<String>()
        val uri = requireNotNull(input.submission.result.imageUri)
        val registration = try { resolver.resolve(uri) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { problems += "Authoritative URI registration could not be read."; null }
        if (registration != ScanImageReferenceResolution.Managed(input.image))
            problems += "Published URI does not resolve to the exact managed image."
        val verified = try { images.verify(input.image) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { ScanImageResult.Failure(ScanImageError.ReadFailure, "Image verification failed.") }
        if (verified !is ScanImageResult.Success || verified.warnings.isNotEmpty()) problems += "Managed bytes are not fully verified."
        val lease = try { leases.inspect(input.lease.token) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { ScanImageResult.Failure(ScanImageError.JournalUnavailable, "Lease inspection failed.") }
        if (lease !is ScanImageResult.Success || lease.warnings.isNotEmpty() || lease.value.lease != input.lease)
            problems += "Exact durable lease ownership could not be established."
        val commit = try { commits.inspect(input) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { ScanCommitInspection.Unavailable("Room inspection failed.") }
        if (commit is ScanCommitInspection.Unavailable || commit is ScanCommitInspection.Conflict)
            problems += "Room evidence is unavailable or conflicts with the intended operation."
        currentCoroutineContext().ensureActive()
        return ManagedScanReconciliation(problems.toList(), commit, lease, verified, registration)
    }
}

/** No repository mutation callbacks are exposed as a public alternate save API. */
internal class ViewModelAcceptedScanWriter(private val owner: FreshCheckViewModel) : AcceptedScanWriter {
    override suspend fun save(input: ManagedScanSave): ScanWriteAcknowledgement {
        val details = input.newFood
        return if (details == null) when (val result = owner.saveScan(input.submission)) {
            UiOperationResult.Confirmed -> ScanWriteAcknowledgement.Confirmed()
            is UiOperationResult.Failed -> ScanWriteAcknowledgement.NotConfirmed(result.message)
        } else when (val result = owner.createFoodFromScan(details, input.submission)) {
            is DatabaseResult.Success -> ScanWriteAcknowledgement.Confirmed(ScanCommitReceipt(
                input.submission.request.requestId, result.value.scanId, result.value.foodId))
            is DatabaseResult.Failure -> ScanWriteAcknowledgement.NotConfirmed(result.message)
        }
    }
}
