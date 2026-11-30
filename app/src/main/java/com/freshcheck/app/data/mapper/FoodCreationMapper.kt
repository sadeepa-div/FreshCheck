package com.freshcheck.app.data.mapper

import com.freshcheck.app.data.local.entity.FoodItemEntity
import com.freshcheck.app.data.local.entity.FoodStatus
import com.freshcheck.app.data.local.entity.ScanRecordEntity
import com.freshcheck.app.data.repository.FoodCreationDetails
import com.freshcheck.app.ui.myfood.FoodEditValues
import com.freshcheck.app.ui.myfood.validateFoodEdit
import com.freshcheck.app.ui.scan.ScanMode
import com.freshcheck.app.ui.scan.ScanSubmission
import java.time.Instant
import java.time.LocalDate

/** Shared validation for the repository and ViewModel, including alternate/test repositories. */
internal fun validateFoodCreation(
    details: FoodCreationDetails,
    submission: ScanSubmission,
    now: Instant,
    today: LocalDate
) {
    require(!details.isDemo) { "Demonstration food cannot be persisted." }
    require(details.name.isNotBlank()) { "Produce name is required." }
    details.produceId?.let(::requireProductionId)
    val errors = validateFoodEdit(
        FoodEditValues(details.quantity.toString(), details.unit, details.added.toString(),
            details.recheck?.toString() ?: "", details.notes), today
    )
    require(errors.isEmpty()) { errors.values.joinToString(" ") }
    require(submission.request.mode == ScanMode.AfterBuying) { "Creating food requires an After Buying scan." }
    require(submission.rescanFoodId == null) { "A rescan must update its existing food item, not create another item." }
    val event = requireNotNull(submission.scannedAt) { "The scanner must supply the actual analysis timestamp before saving." }
    require(!event.isAfter(now)) { "The analysis timestamp is in the future. Check the scanner timestamp." }
    require(runCatching { event.toEpochMilli() }.isSuccess) { "The analysis timestamp is outside the supported database range." }
    // Reuse existing provenance/name validation without replacing any scanner fields.
    submission.toEntity("validation-only", event)
    require(details.produceId == null || submission.result.produceId == null ||
        details.produceId == submission.result.produceId) {
        "The confirmed produce ID does not match the scan. Review the food details."
    }
}

internal data class FoodCreationRecords(val food: FoodItemEntity, val scan: ScanRecordEntity)

/** Attach the NEW food ID to storage records, never to request.rescanFoodId. */
internal fun foodCreationRecords(
    details: FoodCreationDetails,
    submission: ScanSubmission,
    foodId: String,
    scanId: String,
    now: Instant,
    today: LocalDate
): FoodCreationRecords {
    validateFoodCreation(details, submission, now, today)
    requireProductionId(foodId)
    requireProductionId(scanId)
    require(foodId != scanId) { "Food and scan IDs must be distinct." }
    val food = FoodItemEntity(foodId, details.name, details.produceId, details.category,
        details.quantity, details.unit, details.storage, details.added, details.recheck, details.notes,
        FoodStatus.Active, now, now)
    val scan = submission.toEntity(scanId, requireNotNull(submission.scannedAt))
        .copy(foodId = foodId, originalFoodId = foodId)
    return FoodCreationRecords(food, scan)
}
