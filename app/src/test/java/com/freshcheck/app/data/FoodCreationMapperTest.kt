package com.freshcheck.app.data

import com.freshcheck.app.data.local.entity.FoodStatus
import com.freshcheck.app.data.mapper.*
import com.freshcheck.app.data.repository.FoodCreationDetails
import com.freshcheck.app.ui.myfood.FoodStorage
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import org.junit.Assert.*
import org.junit.Test
import java.time.*

/** Synthetic command/analysis fixtures only. No production database or inference. */
class FoodCreationMapperTest {
    private val now = Instant.parse("2026-11-30T08:00:00Z")
    private val today = LocalDate.of(2026, 11, 30)
    private fun details() = FoodCreationDetails("Confirmed apple", ProduceCategory.Fruit, 2.5,
        "pieces", FoodStorage.Refrigerated, today, today.plusDays(2), "User notes", "apple")
    private fun scan() = ScanSubmission(ScanRequest("request", ScanMode.AfterBuying),
        AnalysisResult("Unidentified produce", ProduceCategory.Unknown, FreshnessCondition.UseSoon,
            confidence = 0.7f, imageUri = "content://test/owned",
            analyzedAtLabel = "Display text only",
            guidance = StorageGuidance("Reviewed location", "Manual check", "Reviewed handling")),
        now.minusSeconds(60))

    @Test fun associatesDistinctIdsWithoutRewritingTheOriginalRequestOrAnalysis() {
        val original = scan()
        val records = foodCreationRecords(details(), original, "food", "scan", now, today)
        assertEquals("food", records.food.id)
        assertEquals(FoodStatus.Active, records.food.status)
        assertEquals("Confirmed apple", records.food.name)
        assertEquals("apple", records.food.produceId)
        assertEquals(2.5, records.food.quantity, 0.0)
        assertEquals(details().storage, records.food.storage)
        assertEquals(details().recheck, records.food.recheck)
        assertEquals(now, records.food.createdAt)
        assertEquals(now, records.food.updatedAt)
        assertEquals("scan", records.scan.id)
        assertEquals("food", records.scan.foodId)
        assertEquals("food", records.scan.originalFoodId)
        // Everything measured/supplied by the scanner stays an independent snapshot.
        assertEquals(original.toEntity("scan", original.scannedAt!!)
            .copy(foodId = "food", originalFoodId = "food"), records.scan)
        assertNull(original.rescanFoodId)
        assertEquals("request", original.request.requestId)
        assertEquals(ProduceCategory.Unknown, records.scan.category)
        assertNull(records.scan.produceId)
    }

    @Test fun absentOptionalValuesStayAbsentAndUncertainRemainsUncertain() {
        val submission = scan().copy(result = AnalysisResult("Unknown", ProduceCategory.Unknown,
            FreshnessCondition.Uncertain))
        val records = foodCreationRecords(details().copy(recheck = null, notes = "", produceId = null),
            submission, "food", "scan", now, today)
        assertNull(records.food.recheck)
        assertNull(records.food.produceId)
        assertNull(records.scan.imageUri)
        assertNull(records.scan.confidence)
        assertNull(records.scan.guidance)
        assertEquals(FreshnessCondition.Uncertain, records.scan.condition)
    }

    @Test fun rejectsInvalidExplicitFoodFieldsUsingTheExistingEditRules() {
        val invalid = listOf(
            details().copy(name = " "),
            details().copy(quantity = 0.0), details().copy(quantity = -1.0),
            details().copy(quantity = Double.NaN), details().copy(quantity = Double.POSITIVE_INFINITY),
            details().copy(quantity = 100001.0), details().copy(unit = ""),
            details().copy(unit = "u".repeat(25)), details().copy(added = today.plusDays(1)),
            details().copy(added = LocalDate.of(1899, 12, 31)),
            details().copy(recheck = today.minusDays(1)),
            details().copy(recheck = LocalDate.of(10000, 1, 1)),
            details().copy(notes = "n".repeat(501)))
        invalid.forEach { invalidDetails ->
            assertThrows(IllegalArgumentException::class.java) {
                validateFoodCreation(invalidDetails, scan(), now, today)
            }
        }
    }

    @Test fun rejectsDemoProvenanceAndBlankOrReservedCanonicalIds() {
        val invalidDetails = listOf(details().copy(isDemo = true), details().copy(produceId = "demo-apple"),
            details().copy(produceId = " "))
        invalidDetails.forEach {
            assertThrows(IllegalArgumentException::class.java) { validateFoodCreation(it, scan(), now, today) }
        }
        val invalidScans = listOf(
            scan().copy(result = DemoResults.create(FreshnessCondition.Fresh)),
            scan().copy(result = scan().result.copy(produceId = "DEMO-apple")),
            scan().copy(result = scan().result.copy(produceName = "")),
            scan().copy(request = ScanRequest("demo-request", ScanMode.AfterBuying)),
            scan().copy(request = ScanRequest(" ", ScanMode.AfterBuying)))
        invalidScans.forEach {
            assertThrows(IllegalArgumentException::class.java) { validateFoodCreation(details(), it, now, today) }
        }
    }

    @Test fun rejectsWrongModeAndEveryRescanTargetIncludingMissingOrDemoIds() {
        val requests = listOf(ScanRequest("request", ScanMode.BeforeBuying),
            ScanRequest("request", ScanMode.AfterBuying, "existing"),
            ScanRequest("request", ScanMode.AfterBuying, "missing"),
            ScanRequest("request", ScanMode.AfterBuying, "demo-food"))
        requests.forEach {
            assertThrows(IllegalArgumentException::class.java) {
                validateFoodCreation(details(), scan().copy(request = it), now, today)
            }
        }
    }

    @Test fun requiresTheRealEventTimeWithoutUsingTheDisplayLabelOrSaveTime() {
        listOf(null, now.plusNanos(1), Instant.MIN).forEach {
            assertThrows(IllegalArgumentException::class.java) {
                validateFoodCreation(details(), scan().copy(scannedAt = it), now, today)
            }
        }
    }

    @Test fun rejectsConflictingExplicitCanonicalIdentityWithoutInventingMissingIdentity() {
        assertThrows(IllegalArgumentException::class.java) {
            validateFoodCreation(details(), scan().copy(result = scan().result.copy(produceId = "carrot")), now, today)
        }
        validateFoodCreation(details(), scan().copy(result = scan().result.copy(produceId = "apple")), now, today)
        validateFoodCreation(details().copy(produceId = null), scan(), now, today)
    }

    @Test fun validatesGeneratedStorageIdsAndKeepsExplicitLocalAddedDate() {
        listOf("demo-food" to "scan", "food" to "demo-scan", "" to "scan", "same" to "same").forEach { (foodId, scanId) ->
            assertThrows(IllegalArgumentException::class.java) {
                foodCreationRecords(details(), scan(), foodId, scanId, now, today)
            }
        }
        val midnight = Instant.parse("2026-11-29T20:00:00Z")
        val localToday = midnight.atZone(ZoneId.of("Asia/Colombo")).toLocalDate()
        val records = foodCreationRecords(details().copy(added = localToday), scan().copy(scannedAt = midnight),
            "food", "scan", midnight, localToday)
        assertEquals(LocalDate.of(2026, 11, 30), records.food.added)
        assertEquals(midnight, records.scan.scannedAt)
    }
}
