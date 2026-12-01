package com.freshcheck.app.data.image

import androidx.lifecycle.ViewModelStore
import com.freshcheck.app.data.mapper.toEntity
import com.freshcheck.app.data.repository.*
import com.freshcheck.app.integration.*
import com.freshcheck.app.ui.result.*
import com.freshcheck.app.ui.scan.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.*
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Real file store, lease/identity/attempt journals and coordinator with actual ViewModel acceptance.
 * Only Android decoding and the repository/Room read boundary are synthetic here; native Room is
 * covered separately by instrumentation. These structural JPEG bytes are not a real photograph.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ManagedImageFilesIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val owners = mutableListOf<ViewModelStore>()
    private val fakeRepository = FakeFreshCheckRepository()
    private var committed = ScanCommitSnapshot(null)
    private var writes = 0
    private var loseAcknowledgement = false
    private val repository = object : FreshCheckRepository by fakeRepository {
        override suspend fun saveScan(submission: ScanSubmission, scannedAt: Instant): DatabaseResult<String> {
            writes++
            val result = fakeRepository.saveScan(submission, scannedAt)
            if (result is DatabaseResult.Success) {
                committed = ScanCommitSnapshot(submission.toEntity(result.value, Instant.ofEpochMilli(scannedAt.toEpochMilli())))
                if (loseAcknowledgement) throw IOException("Synthetic lost repository acknowledgement")
            }
            return result
        }
    }
    @Before fun main() = Dispatchers.setMain(dispatcher)
    @After fun clear() {
        owners.forEach { it.clear() }
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }
    private fun attempts(files: ScanAttemptFiles = ScanAttemptFiles()) = DurableScanAttemptJournal({ temporary.root }, files)
    private fun images() = InternalScanImageStore({ temporary.root },
        ScanImageSource { FileInputStream(File(java.net.URI(it))) }, ScanImageInspector { _, _, _ -> true })
    private fun leases() = ScanImageLeaseManager(images(), ScanImageLeaseJournal({ temporary.root }),
        enrollFreshRequest = attempts()::enroll)
    private fun publication() = PersistentScanImagePublication(images(),
        ScanImageIdentityRegistry({ temporary.root }, "com.freshcheck.synthetic.scanimages"))
    private fun <T> success(result: ScanImageResult<T>): T {
        assertTrue(result.toString(), result is ScanImageResult.Success)
        return (result as ScanImageResult.Success).value
    }
    private suspend fun input(): ManagedScanSave {
        val source = File(temporary.root, "synthetic-${UUID.randomUUID()}.jpg").apply {
            writeBytes(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 1, 2, 3, 4, 0xff.toByte(), 0xd9.toByte()))
        }
        val request = ScanRequest(UUID.randomUUID().toString(), ScanMode.BeforeBuying)
        val image = success(images().importImage(ImageImportRequest(source.toURI().toString(), request.requestId)))
        val lease = success(leases().acquire(request.requestId, image))
        val uri = success(publication().publish(image))
        return ManagedScanSave(ScanSubmission(request,
            AnalysisResult("Synthetic produce", ProduceCategory.Unknown, FreshnessCondition.Uncertain, imageUri = uri),
            coordinationNow.minusSeconds(1).plusNanos(123456)), image, lease)
    }
    private suspend fun accepted(input: ManagedScanSave): FreshCheckViewModel {
        val vm = FreshCheckViewModel({ repository }, dispatcher, coordinationClock)
        owners += ViewModelStore().apply { put("synthetic-owner", vm) }
        dispatcher.scheduler.runCurrent()
        vm.onScanRequest(input.submission.request)
        assertEquals(AnalysisAcceptance.Accepted, vm.acceptAnalysis(input.submission))
        return vm
    }
    private fun coordinator(vm: FreshCheckViewModel, files: ScanAttemptFiles = ScanAttemptFiles()) =
        ManagedScanPersistenceCoordinator(images(), leases(), publication(), publication(),
            RoomScanCommitInspector(ScanCommitSource { committed }), ViewModelAcceptedScanWriter(vm),
            attempts(files), coordinationClock)
    private fun snapshot() = temporary.root.walkTopDown().filter { it.isFile }.associate {
        it.relativeTo(temporary.root).path to Base64.getEncoder().encodeToString(it.readBytes())
    }

    @Test fun acceptedSaveCrossesAllRealFileComponentsAndSurvivesTheirRecreation() = runTest(dispatcher) {
        val input = input()
        val vm = accepted(input)
        assertTrue(coordinator(vm).save(input) is ManagedScanSaveResult.Confirmed)
        assertEquals(input.submission, fakeRepository.saved)
        assertEquals(ScanImageLeaseState.Released, success(leases().inspect(input.lease.token)).state)
        assertEquals(ScanAttemptEvidence.Recorded(ScanAttemptCodec.describe(input)), attempts().inspect(input.lease.requestId))
        val before = snapshot()
        val report = coordinator(vm).reconcile(input.lease.requestId)
        assertTrue(report.room is ScanRoomEvidence.Found)
        assertEquals(ScanImageReferenceResolution.Managed(input.image), report.registration)
        assertTrue(report.image is ScanImageResult.Success)
        assertEquals(before, snapshot())
        success(images().verify(input.image))
    }
    @Test fun realLeaseJournalCorruptionBlocksTheWriterAndPreservesAllFailureEvidence() = runTest(dispatcher) {
        val input = input(); val vm = accepted(input)
        File(temporary.root, "${ScanImageLeaseJournal.DIRECTORY}/${ScanImageLeaseJournal.SNAPSHOT}").writeBytes(byteArrayOf(1))
        val before = snapshot()
        assertTrue(coordinator(vm).save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(0, writes)
        assertEquals(before, snapshot())
        assertEquals(ScanAttemptEvidence.Ready(input.lease), attempts().inspect(input.lease.requestId))
        success(images().verify(input.image))
    }
    @Test fun realIdentityCorruptionDoesNotBecomeUnknownOwnershipOrASave() = runTest(dispatcher) {
        val input = input(); val vm = accepted(input)
        File(temporary.root, "${ScanImageIdentityRegistry.DIRECTORY}/${input.image.id}.identity").writeBytes(byteArrayOf(1))
        val before = snapshot()
        assertTrue(coordinator(vm).save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(0, writes)
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
        assertEquals(before, snapshot())
    }
    @Test fun realPartialIntentWriteStrandsTheRequestWithoutTouchingOtherAssets() = runTest(dispatcher) {
        val input = input(); val vm = accepted(input)
        val before = snapshot()
        val files = object : ScanAttemptFiles() {
            override fun output(file: File): FileOutputStream = object : FileOutputStream(file) {
                override fun write(bytes: ByteArray) {
                    super.write(bytes, 0, 2)
                    throw IOException("Synthetic interrupted intent write")
                }
            }
        }
        assertTrue(coordinator(vm, files).save(input) is ManagedScanSaveResult.ReconciliationRequired)
        before.forEach { (path, bytes) -> assertEquals(path, bytes, snapshot()[path]) }
        val afterFailure = snapshot()
        assertTrue(attempts().inspect(input.lease.requestId) is ScanAttemptEvidence.Incomplete)
        assertTrue(coordinator(vm).save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(0, writes)
        assertEquals(afterFailure, snapshot())
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
    }
    @Test fun lostResponseWithRealJournalsCannotReplayThroughAFreshAcceptedOwner() = runTest(dispatcher) {
        val input = input(); val vm = accepted(input)
        loseAcknowledgement = true
        assertTrue(coordinator(vm).save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(1, writes)
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(input.lease.token)).state)
        committed = ScanCommitSnapshot(null) // Simulated read-model absence; not actual Room deletion.
        val before = snapshot()
        val recreatedOwner = accepted(input)
        assertTrue(coordinator(recreatedOwner).save(input) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(1, writes)
        assertEquals(before, snapshot())
        assertTrue(coordinator(recreatedOwner).reconcile(input.lease.requestId).attempt is ScanAttemptEvidence.Recorded)
    }
    @Test fun anotherValidPublishedImageCannotReplaceTheAcceptedLeaseIdentity() = runTest(dispatcher) {
        val original = input()
        val other = input()
        val mismatched = original.copy(submission = original.submission.copy(
            result = original.submission.result.copy(imageUri = other.submission.result.imageUri)))
        val vm = accepted(mismatched)
        val before = snapshot()
        assertTrue(coordinator(vm).save(mismatched) is ManagedScanSaveResult.ReconciliationRequired)
        assertEquals(0, writes)
        assertEquals(before, snapshot())
        assertEquals(ScanAttemptEvidence.Ready(original.lease), attempts().inspect(original.lease.requestId))
        assertEquals(ScanImageLeaseState.Pending, success(leases().inspect(original.lease.token)).state)
    }
}
