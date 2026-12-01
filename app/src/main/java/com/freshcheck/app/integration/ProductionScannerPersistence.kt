package com.freshcheck.app.integration

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import com.freshcheck.app.data.image.*
import com.freshcheck.app.data.local.database.FreshCheckDatabase

/** Absent in previews/tests unless explicitly supplied. Local real saves never fall back to legacy. */
internal val LocalScannerPersistence = staticCompositionLocalOf<RealScanPersistenceBridge?> { null }

/** Called on IO. Uses the SAME singleton database as FreshCheckViewModelFactory's repository. */
internal fun productionScannerPersistenceBackend(
    context: Context,
    owner: FreshCheckViewModel,
    database: FreshCheckDatabase = FreshCheckDatabase.getInstance(context)
): ScannerPersistenceBackend {
    val app = context.applicationContext
    val images = InternalScanImageStore.create(app)
    val publication = PersistentScanImagePublication.create(app)
    val coordinator = ManagedScanPersistenceCoordinator.create(app, owner, database)
    return ScannerPersistenceBackend(images, ScanImageLeaseManager.create(app, images),
        publication, publication, DurableScanAttemptJournal.create(app),
        owner::acceptAnalysis, coordinator::save, coordinator::reconcile, coordinator::inspect)
}
