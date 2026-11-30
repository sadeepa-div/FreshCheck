package com.freshcheck.app.data.image

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Opt-in outer boundary for a FUTURE shared import/lease/Room/cleanup protocol.
 * No production writer participates yet. This is not a database/filesystem transaction.
 */
interface ScanImageCoordinationBoundary {
    suspend fun <T> withAccess(block: suspend () -> T): T
}

/**
 * Serializes only callers using this exact object in one process. Non-reentrant.
 * Future lock order: this boundary before Room transactions and the lease-manager mutex.
 * Never hold an inner lock and then enter this boundary; never nest coordinator calls inside it.
 */
class InProcessScanImageCoordinationBoundary : ScanImageCoordinationBoundary {
    private val mutex = Mutex()
    override suspend fun <T> withAccess(block: suspend () -> T): T = mutex.withLock { block() }
}
