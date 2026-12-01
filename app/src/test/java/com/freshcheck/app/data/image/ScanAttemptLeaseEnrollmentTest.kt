package com.freshcheck.app.data.image

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Production enrollment hook with real isolated lease/attempt journals and synthetic image verification. */
class ScanAttemptLeaseEnrollmentTest {
    @get:Rule val temporary = TemporaryFolder()
    private val p = CoordinationPorts()
    private fun attempts() = DurableScanAttemptJournal({ temporary.root })
    private fun manager(files: LeaseJournalFiles = LeaseJournalFiles(), enroll: Boolean = true) =
        ScanImageLeaseManager(p, ScanImageLeaseJournal({ temporary.root }, files),
            enrollFreshRequest = if (enroll) attempts()::enroll else null)
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }

    @Test fun firstRequestIsEnrolledBeforeItsPendingLeaseIsReturnedAndRecreationIsIdempotent() = runBlocking {
        val lease = success(manager().acquire("fresh-request", p.input.image))
        assertEquals(ScanAttemptEvidence.Ready(lease), attempts().inspect("fresh-request"))
        assertEquals(lease, success(manager().acquire("fresh-request", p.input.image)))
    }
    @Test fun oldPendingAndReleasedRequestHistoryIsNeverRetroactivelyEnrolled() = runBlocking {
        val old = success(manager(enroll = false).acquire("legacy-request", p.input.image))
        assertEquals(old, success(manager().acquire("legacy-request", p.input.image)))
        assertEquals(ScanAttemptEvidence.NotEnrolled, attempts().inspect("legacy-request"))
        success(manager().release(old))
        success(manager().acquire("legacy-request", p.input.image))
        assertEquals(ScanAttemptEvidence.NotEnrolled, attempts().inspect("legacy-request"))
    }
    @Test fun failedLeaseCommitRetainsEnrollmentAndCannotAllocateAContradictoryToken() = runBlocking {
        val faults = object : LeaseJournalFiles() {
            override fun replaceSnapshot(part: File, destination: File) {
                if (destination.parentFile?.name == ScanImageLeaseJournal.DIRECTORY)
                    throw IOException("Synthetic interrupted lease commit")
                super.replaceSnapshot(part, destination)
            }
        }
        assertTrue(manager(faults).acquire("interrupted-request", p.input.image) is ScanImageResult.Failure)
        val original = attempts().inspect("interrupted-request")
        assertTrue(original is ScanAttemptEvidence.Ready)
        assertTrue(manager().acquire("interrupted-request", p.input.image) is ScanImageResult.Failure)
        assertEquals(original, attempts().inspect("interrupted-request"))
    }
    @Test fun corruptEnrollmentCannotBeRepairedByAnotherAcquire() = runBlocking {
        val lease = success(manager().acquire("fresh-request", p.input.image))
        val root = File(temporary.root, "${DurableScanAttemptJournal.DIRECTORY}/${ScanAttemptCodec.key("fresh-request")}")
        File(root, "lease.record").writeBytes(byteArrayOf(1))
        // Existing ownership remains queryable, but no adoption/repair of its attempt evidence occurs.
        assertEquals(lease, success(manager().acquire("fresh-request", p.input.image)))
        assertTrue(attempts().inspect("fresh-request") is ScanAttemptEvidence.Corrupt)
    }
}
