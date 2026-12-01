package com.freshcheck.app.data.local.dao

import androidx.room.*
import com.freshcheck.app.data.local.entity.ScanRecordEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ScanRecordDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(scan: ScanRecordEntity)
    @Query("SELECT * FROM scan_records ORDER BY scannedAt DESC, id")
    fun observeAll(): Flow<List<ScanRecordEntity>>
    @Query("SELECT * FROM scan_records WHERE foodId = :foodId ORDER BY scannedAt DESC, id")
    fun observeForFood(foodId: String): Flow<List<ScanRecordEntity>>
    @Query("SELECT * FROM scan_records WHERE id = :id")
    suspend fun findById(id: String): ScanRecordEntity?
    /** Unique request identity; read-only confirmation, never an upsert or retry instruction. */
    @Query("SELECT * FROM scan_records WHERE requestId = :requestId COLLATE BINARY")
    suspend fun findByRequestId(requestId: String): ScanRecordEntity?
    /** Exact persisted text, across ALL scan history. No URI normalization or inventory join. */
    @Query("SELECT COUNT(*) FROM scan_records WHERE imageUri = :reference COLLATE BINARY")
    suspend fun countImageReferences(reference: String): Long

    /** Read transaction also preserves consistency across large Android cursor windows. */
    @Transaction
    @Query("SELECT imageUri, COUNT(*) AS referenceCount FROM scan_records " +
        "GROUP BY imageUri COLLATE BINARY ORDER BY imageUri COLLATE BINARY")
    suspend fun imageReferenceSnapshot(): List<ScanImageReferenceCount>

    @Query("DELETE FROM scan_records WHERE id = :id")
    suspend fun delete(id: String): Int
    @Query("DELETE FROM scan_records")
    suspend fun clear(): Int
}

/** Read-only query projection, not an entity or schema change. */
data class ScanImageReferenceCount(val imageUri: String?, val referenceCount: Long)
