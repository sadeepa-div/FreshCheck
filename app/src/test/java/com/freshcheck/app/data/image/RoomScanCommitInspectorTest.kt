package com.freshcheck.app.data.image

import com.freshcheck.app.data.local.entity.FoodStatus
import com.freshcheck.app.ui.result.FreshnessCondition
import com.freshcheck.app.ui.scan.ScanMode
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class RoomScanCommitInspectorTest {
    private suspend fun inspect(input: ManagedScanSave, snapshot: ScanCommitSnapshot) =
        RoomScanCommitInspector(ScanCommitSource { snapshot }).inspect(input)

    @Test fun noRowIsNotFoundNotProofOfRollback() = runBlocking {
        assertEquals(ScanCommitInspection.NotFound, inspect(coordinationInput(), ScanCommitSnapshot(null)))
    }
    @Test fun timestampComparisonUsesExistingMillisecondPrecisionWithoutChangingSubmission() = runBlocking {
        val input = coordinationInput()
        val at = input.submission.scannedAt
        assertTrue(inspect(input, coordinationSnapshot(input)) is ScanCommitInspection.ExactMatch)
        assertEquals(at, input.submission.scannedAt)
        assertNotEquals(at, coordinationSnapshot(input).scan!!.scannedAt)
    }
    @Test fun allPersistedScanFieldsAreComparedRatherThanOnlyRequestOrUri() = runBlocking {
        val input = coordinationInput()
        val state = coordinationSnapshot(input)
        val scan = state.scan!!
        val different = listOf(scan.copy(requestId = "other"), scan.copy(name = "other"),
            scan.copy(produceId = null), scan.copy(mode = ScanMode.AfterBuying),
            scan.copy(condition = FreshnessCondition.Fresh), scan.copy(confidence = 0.7f),
            scan.copy(imageUri = "content://other"), scan.copy(scannedAt = scan.scannedAt.plusMillis(1)),
            scan.copy(originalFoodId = "other"), scan.copy(foodId = "other"),
            scan.copy(guidance = com.freshcheck.app.data.local.entity.StoredGuidance("x", "y", "z", null)))
        for (row in different) assertTrue(row.toString(), inspect(input, state.copy(scan = row)) is ScanCommitInspection.Conflict)
    }
    @Test fun changedOrDetachedRescanAssociationCannotConfirmTheIntendedSave() = runBlocking {
        val input = coordinationInput(ScanMode.AfterBuying, "food")
        val state = coordinationSnapshot(input)
        assertTrue(inspect(input, state) is ScanCommitInspection.ExactMatch)
        assertTrue(inspect(input, state.copy(scan = state.scan!!.copy(foodId = null))) is ScanCommitInspection.Conflict)
    }
    @Test fun atomicCreationRequiresBothScanAndMatchingFoodDetails() = runBlocking {
        val input = coordinationInput(ScanMode.AfterBuying)
        val state = coordinationSnapshot(input)
        assertTrue(inspect(input, state) is ScanCommitInspection.ExactMatch)
        assertTrue(inspect(input, state.copy(food = null)) is ScanCommitInspection.Conflict)
        val food = state.food!!
        for (different in listOf(food.copy(id = "other"), food.copy(name = "changed"), food.copy(produceId = null),
            food.copy(quantity = 3.0), food.copy(unit = "g"), food.copy(added = food.added.minusDays(1)),
            food.copy(recheck = food.added.plusDays(1)), food.copy(notes = "changed"))) {
            assertTrue(inspect(input, state.copy(food = different)) is ScanCommitInspection.Conflict)
        }
    }
    @Test fun laterTerminalStatusDoesNotInvalidateAnOtherwiseExactCreation() = runBlocking {
        val input = coordinationInput(ScanMode.AfterBuying)
        val state = coordinationSnapshot(input)
        assertTrue(inspect(input, state.copy(food = state.food!!.copy(status = FoodStatus.Used))) is ScanCommitInspection.ExactMatch)
    }
    @Test fun invalidStoredIdAndUnsupportedTimestampRemainUnavailable() = runBlocking {
        val input = coordinationInput()
        val state = coordinationSnapshot(input)
        assertTrue(inspect(input, state.copy(scan = state.scan!!.copy(id = "demo-scan"))) is ScanCommitInspection.Unavailable)
        assertTrue(inspect(input.copy(submission = input.submission.copy(scannedAt = java.time.Instant.MAX)), state) is ScanCommitInspection.Unavailable)
    }
    @Test fun databaseFailureAndCancellationNeverBecomeNotFound() = runBlocking {
        val unavailable = RoomScanCommitInspector(ScanCommitSource { throw IOException("Synthetic failure") }).inspect(coordinationInput())
        assertTrue(unavailable is ScanCommitInspection.Unavailable)
        try {
            RoomScanCommitInspector(ScanCommitSource { throw CancellationException("Synthetic cancellation") }).inspect(coordinationInput())
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
    }
}
