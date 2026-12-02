package com.freshcheck.app.data.image

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.security.MessageDigest
import java.util.Base64

/** Real isolated files + synthetic metadata; no real photos, Room or production graph. */
class DurableScanAttemptJournalTest {
    @get:Rule val temporary = TemporaryFolder()
    private val input = coordinationInput()
    private fun journal(files: ScanAttemptFiles = ScanAttemptFiles()) = DurableScanAttemptJournal({ temporary.root }, files)
    private fun directory() = File(temporary.root, "${DurableScanAttemptJournal.DIRECTORY}/${ScanAttemptCodec.key(input.lease.requestId)}")
    private fun leaseFile() = File(directory(), "lease.record")
    private fun intentFile() = File(directory(), "attempt/intent.record")
    private fun snapshot() = temporary.root.walkTopDown().filter { it.isFile }.associate {
        it.relativeTo(temporary.root).path to Base64.getEncoder().encodeToString(it.readBytes())
    }
    private suspend fun enroll() { journal().enroll(input.lease) }

    @Test fun missingEnrollmentIsNotReadyAndInspectionCreatesNothing() = runBlocking {
        assertEquals(ScanAttemptEvidence.NotEnrolled, journal().inspect(input.lease.requestId))
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
        assertTrue(temporary.root.listFiles()!!.isEmpty())
    }
    @Test fun enrollmentSurvivesRecreationAndDuplicateEnrollmentWritesNothing() = runBlocking {
        enroll()
        val before = snapshot()
        assertEquals(ScanAttemptEvidence.Ready(input.lease), journal().inspect(input.lease.requestId))
        journal().enroll(input.lease)
        assertEquals(before, snapshot())
    }
    @Test fun durableIntentPreservesExactDescriptorAndBlocksRecreatedClaimers() = runBlocking {
        enroll()
        assertTrue(journal().claim(input) is ScanAttemptClaim.Granted)
        assertEquals(ScanAttemptEvidence.Recorded(ScanAttemptCodec.describe(input)), journal().inspect(input.lease.requestId))
        val before = snapshot()
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
        assertEquals(before, snapshot())
    }
    @Test fun independentConcurrentJournalInstancesGrantOnlyOneAttempt() = runBlocking {
        enroll()
        val results = List(12) { async(Dispatchers.IO) { journal().claim(input) } }.awaitAll()
        assertEquals(1, results.count { it is ScanAttemptClaim.Granted })
        assertEquals(11, results.count { it is ScanAttemptClaim.Blocked })
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Recorded)
    }
    @Test fun contradictorySubmissionNeverOverwritesOriginalEvidence() = runBlocking {
        enroll(); journal().claim(input)
        val before = snapshot()
        val changed = input.copy(submission = input.submission.copy(result = input.submission.result.copy(analyzedAtLabel = "changed")))
        assertTrue(journal().claim(changed) is ScanAttemptClaim.Blocked)
        assertEquals(before, snapshot())
    }
    @Test fun differentLeaseCannotAdoptAnExistingEnrollment() = runBlocking {
        enroll()
        val before = snapshot()
        try { journal().enroll(input.lease.copy(token = "32345678-1234-1234-1234-123456789abc")); fail("Expected conflict") }
        catch (_: IOException) { }
        assertTrue(journal().claim(input.copy(lease = input.lease.copy(token = "32345678-1234-1234-1234-123456789abc"))) is ScanAttemptClaim.Blocked)
        assertEquals(before, snapshot())
    }
    @Test fun reservedAttemptWithoutRecordIsIncompleteAndPermanentlyBlocked() = runBlocking {
        enroll(); check(File(directory(), "attempt").mkdir())
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Incomplete)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
        assertFalse(intentFile().exists())
    }
    @Test fun requestEnrollmentWithoutRecordIsIncompleteNotAbsent() = runBlocking {
        check(directory().mkdirs())
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Incomplete)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
    }
    @Test fun corruptLeaseRecordIsPreservedAndNeverReady() = runBlocking {
        enroll(); leaseFile().writeBytes(byteArrayOf(1, 2, 3))
        val before = snapshot()
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Corrupt)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
        assertEquals(before, snapshot())
    }
    @Test fun corruptTruncatedAndOversizedIntentRecordsFailClosed() = runBlocking {
        enroll(); journal().claim(input)
        val original = intentFile().readBytes()
        for (bad in listOf(byteArrayOf(1), ByteArray(ScanAttemptCodec.MAX_RECORD_BYTES + 1),
            original.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })) {
            intentFile().writeBytes(bad)
            assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Corrupt)
            assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
            assertArrayEquals(bad, intentFile().readBytes())
        }
    }
    @Test fun unsupportedVersionAndTrailingBodyDataAreRejectedWithValidChecksums() = runBlocking {
        enroll(); journal().claim(input)
        val original = intentFile().readBytes()
        val body = original.copyOfRange(0, original.size - 32)
        for (invalid in listOf(body.copyOf().also { it[7] = 2 }, body + byteArrayOf(0))) {
            intentFile().writeBytes(invalid + MessageDigest.getInstance("SHA-256").digest(invalid))
            assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Corrupt)
        }
    }
    @Test fun validButContradictoryIntentCannotOverrideLeaseBinding() = runBlocking {
        enroll(); journal().claim(input)
        val changed = ScanAttemptCodec.describe(input).let {
            it.copy(lease = it.lease.copy(token = "32345678-1234-1234-1234-123456789abc"))
        }
        intentFile().writeBytes(ScanAttemptCodec.intentBytes(changed))
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Corrupt)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
    }
    @Test fun unexpectedEvidenceAndRootRedirectionFailClosed() = runBlocking {
        enroll()
        File(directory(), "unexpected").writeText("preserve")
        val before = snapshot()
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Corrupt)
        assertEquals(before, snapshot())
    }
    @Test fun regularFileInsteadOfRegistryDirectoryIsRejected() = runBlocking {
        File(temporary.root, DurableScanAttemptJournal.DIRECTORY).writeText("unrelated")
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Corrupt)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
    }
    @Test fun tooManyDirectoryEntriesFailExplicitlyInsteadOfReturningPartialSuccess() = runBlocking {
        enroll()
        repeat(65) { File(directory(), ".lease-$it.part").writeText("evidence") }
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Unavailable)
    }
    @Test fun readFailureDoesNotMasqueradeAsMissingEvidence() = runBlocking {
        enroll()
        val files = object : ScanAttemptFiles() {
            override fun input(file: File): InputStream = throw IOException("Synthetic unavailable storage")
        }
        assertTrue(journal(files).inspect(input.lease.requestId) is ScanAttemptEvidence.Unavailable)
        assertTrue(journal(files).claim(input) is ScanAttemptClaim.Blocked)
    }
    @Test fun failedEnrollmentWritePreservesIncompleteEvidence() = runBlocking {
        val files = object : ScanAttemptFiles() {
            override fun output(file: File): FileOutputStream = throw IOException("Synthetic quota failure")
        }
        try { journal(files).enroll(input.lease); fail("Expected IO failure") } catch (_: IOException) { }
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Incomplete)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
    }
    @Test fun failedIntentWritePreservesStagingAndBlocksEveryFutureClaim() = runBlocking {
        enroll()
        val files = object : ScanAttemptFiles() {
            override fun output(file: File): FileOutputStream = object : FileOutputStream(file) {
                override fun write(bytes: ByteArray) { super.write(bytes, 0, 2); throw IOException("Synthetic interrupted write") }
            }
        }
        assertTrue(journal(files).claim(input) is ScanAttemptClaim.Blocked)
        val before = snapshot()
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Incomplete)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
        assertEquals(before, snapshot())
    }
    @Test fun failedFinalizationLeavesStagingUntouchedAndNoMutationPermit() = runBlocking {
        enroll()
        val files = object : ScanAttemptFiles() {
            override fun publish(part: File, destination: File, applicationFiles: File) { throw IOException("Synthetic unsupported hard link") }
        }
        assertTrue(journal(files).claim(input) is ScanAttemptClaim.Blocked)
        val before = snapshot()
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Incomplete)
        assertEquals(before, snapshot())
    }
    @Test fun cancellationAfterReservationLeavesAnIncompleteBlockingAttempt() = runBlocking {
        enroll()
        val files = object : ScanAttemptFiles() {
            override fun directory(file: File) {
                super.directory(file)
                if (file.name == "attempt") throw CancellationException("Synthetic interrupted reservation")
            }
        }
        try { journal(files).claim(input); fail("Expected cancellation") } catch (_: CancellationException) { }
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Incomplete)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
    }
    @Test fun cancellationAfterIntentPublicationLeavesRecordedBlockingEvidence() = runBlocking {
        enroll()
        val files = object : ScanAttemptFiles() {
            override fun publish(part: File, destination: File, applicationFiles: File) {
                super.publish(part, destination, applicationFiles)
                throw CancellationException("Synthetic lost publication acknowledgement")
            }
        }
        try { journal(files).claim(input); fail("Expected cancellation") } catch (_: CancellationException) { }
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Recorded)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
    }
    @Test fun recordedEnrollmentCannotBeReinitializedEvenWithTheSameLease() = runBlocking {
        enroll(); journal().claim(input)
        val before = snapshot()
        try { journal().enroll(input.lease); fail("Expected conflict") } catch (_: IOException) { }
        assertEquals(before, snapshot())
    }
    @Test fun exactSubMillisecondTimeAndDisplayLabelsParticipateInFingerprint() {
        val original = ScanAttemptCodec.describe(input)
        val changedTime = input.copy(submission = input.submission.copy(scannedAt = input.submission.scannedAt!!.plusNanos(1)))
        val changedLabel = input.copy(submission = input.submission.copy(result = input.submission.result.copy(analyzedAtLabel = "different")))
        assertNotEquals(original.inputSha256, ScanAttemptCodec.describe(changedTime).inputSha256)
        assertNotEquals(original.inputSha256, ScanAttemptCodec.describe(changedLabel).inputSha256)
        assertEquals(input.submission.scannedAt, ScanAttemptCodec.readIntent(ScanAttemptCodec.intentBytes(original)).scannedAt)
    }
    @Test fun canonicalEncodingDistinguishesUnpairedUtf16Characters() {
        val a = input.copy(submission = input.submission.copy(result = input.submission.result.copy(produceName = "\uD800")))
        val b = input.copy(submission = input.submission.copy(result = input.submission.result.copy(produceName = "\uD801")))
        assertNotEquals(ScanAttemptCodec.describe(a).inputSha256, ScanAttemptCodec.describe(b).inputSha256)
    }
    @Test fun explicitFoodDetailsParticipateInFingerprintWithoutReconstruction() {
        val original = coordinationInput(com.freshcheck.app.ui.scan.ScanMode.AfterBuying)
        val changed = original.copy(newFood = original.newFood!!.copy(notes = "changed"))
        assertNotEquals(ScanAttemptCodec.describe(original).inputSha256, ScanAttemptCodec.describe(changed).inputSha256)
        assertEquals(ScanAttemptCodec.describe(original), ScanAttemptCodec.readIntent(ScanAttemptCodec.intentBytes(ScanAttemptCodec.describe(original))))
    }
    @Test fun oversizedInputIsRejectedWithoutCreatingAnAttempt() = runBlocking {
        enroll()
        val changed = input.copy(submission = input.submission.copy(result = input.submission.result.copy(produceName = "x".repeat(16385))))
        assertTrue(journal().claim(changed) is ScanAttemptClaim.Blocked)
        assertEquals(ScanAttemptEvidence.Ready(input.lease), journal().inspect(input.lease.requestId))
    }
    @Test fun contradictoryEnrollmentStagingIsPreservedAndBlocksMutation() = runBlocking {
        enroll()
        File(directory(), ".lease-contradictory.part").writeText("incomplete or conflicting evidence")
        val before = snapshot()
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Corrupt)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
        assertEquals(before, snapshot())
    }
    @Test fun contradictoryIntentStagingCannotBeHiddenByAValidRecord() = runBlocking {
        enroll(); journal().claim(input)
        File(intentFile().parentFile, ".intent-contradictory.part").writeText("preserve")
        val before = snapshot()
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Corrupt)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
        assertEquals(before, snapshot())
    }
    @Test fun newIndependentStagingCopiesAndLegacyHardLinkAliasesBothRemainReadable() = runBlocking {
        enroll()
        val part = directory().listFiles()!!.single { it.name.endsWith(".part") }
        assertFalse(java.nio.file.Files.isSameFile(part.toPath(), leaseFile().toPath()))
        assertArrayEquals(part.readBytes(), leaseFile().readBytes())
        java.nio.file.Files.createLink(File(directory(), ".lease-legacy.part").toPath(), leaseFile().toPath())
        assertEquals(ScanAttemptEvidence.Ready(input.lease), journal().inspect(input.lease.requestId))
        assertTrue(journal().claim(input) is ScanAttemptClaim.Granted)
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Recorded)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
    }

    @Test fun equalIndependentIntentStagingDoesNotAuthorizeReplay() = runBlocking {
        enroll(); journal().claim(input)
        File(intentFile().parentFile, ".intent-equal.part").writeBytes(intentFile().readBytes())
        val before = snapshot()
        assertTrue(journal().inspect(input.lease.requestId) is ScanAttemptEvidence.Recorded)
        assertTrue(journal().claim(input) is ScanAttemptClaim.Blocked)
        assertEquals(before, snapshot())
    }

    @Test fun inspectionOfRecordedEvidenceDoesNotChangeAnyFile() = runBlocking {
        enroll(); journal().claim(input)
        val before = snapshot()
        repeat(3) { journal().inspect(input.lease.requestId) }
        assertEquals(before, snapshot())
    }
}
