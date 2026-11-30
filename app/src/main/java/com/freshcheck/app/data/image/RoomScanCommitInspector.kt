package com.freshcheck.app.data.image

import androidx.room.withTransaction
import com.freshcheck.app.data.local.database.FreshCheckDatabase
import com.freshcheck.app.data.local.entity.FoodItemEntity
import com.freshcheck.app.data.local.entity.ScanRecordEntity
import com.freshcheck.app.data.mapper.requireProductionId
import com.freshcheck.app.data.mapper.toEntity
import com.freshcheck.app.ui.scan.ScanMode
import kotlinx.coroutines.*
import java.time.Instant

internal data class ScanCommitSnapshot(val scan: ScanRecordEntity?, val food: FoodItemEntity? = null)
internal fun interface ScanCommitSource {
    suspend fun read(requestId: String): ScanCommitSnapshot
}

/** One read-only Room transaction; neither UI projections nor URI reference counts establish a commit. */
class RoomScanCommitInspector internal constructor(
    private val source: ScanCommitSource,
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ScanCommitInspector {
    constructor(database: FreshCheckDatabase) : this(ScanCommitSource { requestId ->
        database.withTransaction {
            val scan = database.scanRecordDao().findByRequestId(requestId)
            ScanCommitSnapshot(scan, scan?.foodId?.let { database.foodItemDao().findById(it) })
        }
    })

    override suspend fun evidence(requestId: String): ScanRoomEvidence = withContext(io) {
        try {
            require(ScanImageLeaseCodec.requestValid(requestId))
            val state = source.read(requestId)
            currentCoroutineContext().ensureActive()
            state.scan?.let {
                require(it.requestId == requestId)
                requireProductionId(it.id)
                it.foodId?.let(::requireProductionId)
                it.originalFoodId?.let(::requireProductionId)
                require(state.food == null || state.food.id == it.foodId)
                ScanRoomEvidence.Found(it, state.food)
            } ?: ScanRoomEvidence.NotFound
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            ScanRoomEvidence.Unavailable("Current Room evidence could not be read; absence is not established.")
        }
    }

    override suspend fun inspect(input: ManagedScanSave): ScanCommitInspection = withContext(io) {
        try {
            currentCoroutineContext().ensureActive()
            val at = requireNotNull(input.submission.scannedAt)
            val snapshot = source.read(input.submission.request.requestId)
            currentCoroutineContext().ensureActive()
            val scan = snapshot.scan ?: return@withContext ScanCommitInspection.NotFound
            requireProductionId(scan.id)
            val creates = input.submission.request.mode == ScanMode.AfterBuying && input.submission.rescanFoodId == null
            val expected = input.submission.toEntity(scan.id, Instant.ofEpochMilli(at.toEpochMilli())).let {
                if (creates) {
                    val foodId = requireNotNull(scan.foodId)
                    requireProductionId(foodId)
                    it.copy(foodId = foodId, originalFoodId = foodId)
                } else it
            }
            if (scan != expected) return@withContext ScanCommitInspection.Conflict("The request exists with a different persisted scan payload or food association.")
            if (creates) {
                val details = requireNotNull(input.newFood)
                val food = snapshot.food
                    ?: return@withContext ScanCommitInspection.Conflict("The linked new-food record is missing.")
                if (food.id == scan.id || food.id != scan.foodId || details.isDemo ||
                    food.name != details.name || food.produceId != details.produceId ||
                    food.category != details.category || food.quantity != details.quantity ||
                    food.unit != details.unit || food.storage != details.storage ||
                    food.added != details.added || food.recheck != details.recheck || food.notes != details.notes)
                    return@withContext ScanCommitInspection.Conflict("Current food details do not establish the intended atomic creation.")
            }
            ScanCommitInspection.ExactMatch(ScanCommitReceipt(scan.requestId, scan.id, scan.foodId))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            ScanCommitInspection.Unavailable("Exact Room commit evidence could not be established; preserve pending ownership.")
        }
    }
}
