package com.freshcheck.app.data.repository

import com.freshcheck.app.ui.myfood.FoodStorage
import com.freshcheck.app.ui.result.ProduceCategory
import java.time.LocalDate

/**
 * Explicit user-confirmed input for a new inventory item, not a UI projection or Room entity.
 * Quantity, unit, storage and added date deliberately have no defaults.
 * Preserve provenance when adapting sample input; demo details must never reach production.
 */
data class FoodCreationDetails(
    val name: String,
    val category: ProduceCategory,
    val quantity: Double,
    val unit: String,
    val storage: FoodStorage,
    val added: LocalDate,
    val recheck: LocalDate? = null,
    val notes: String = "",
    val produceId: String? = null,
    val isDemo: Boolean = false
)

/** IDs become valid only after both inserts commit. The original ScanRequest is never rewritten. */
data class CreatedFoodFromScan(val foodId: String, val scanId: String)
