package com.freshcheck.app

import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.freshcheck.app.ai.PredictionResult
import com.freshcheck.app.data.image.*
import com.freshcheck.app.integration.*
import com.freshcheck.app.ui.scan.*
import com.freshcheck.app.ui.theme.FreshCheckTheme
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.util.concurrent.CompletableFuture

/** UI port tests; actual bytes/provider/Room are covered by RealScannerPersistenceAndroidTest. */
class ScannerManagedSaveUiTest {
    @get:Rule val compose = createComposeRule()
    private val picker = TestGalleryRegistry()
    private val camera = FakeScannerCameraUi().apply { status = CameraPermissionStatus.SettingsRequired }
    private var request by mutableStateOf(ScanRequest("managed-ui-request", ScanMode.BeforeBuying))
    private var accepted by mutableStateOf<ScanSubmission?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var bridge: RealScanPersistenceBridge
    private val image = ManagedScanImage("12345678-1234-1234-1234-123456789abc", ScanImageFormat.Png, 100, "a".repeat(64))
    private val lease = PendingScanImageLease("87654321-4321-4321-4321-123456789abc", "managed-ui-request", image)
    private val uri = "content://com.freshcheck.app.scanimages/v1/${image.id}"
    private var evidence: ScanAttemptEvidence = ScanAttemptEvidence.NotEnrolled
    private var legacyWrites = 0
    @Volatile private var imports = 0
    private var writes = 0
    @Volatile private var inspections = 0
    @Volatile private var discarded = false
    private val importGate = CompletableDeferred<Unit>()
    private val saveGate = CompletableDeferred<ManagedScanSaveResult>()
    private val images = object : ScanImageStore {
        override suspend fun importImage(request: ImageImportRequest): ScanImageResult<ManagedScanImage> {
            imports++; withContext(NonCancellable) { importGate.await() }; return ScanImageResult.Success(image)
        }
        override suspend fun verify(image: ManagedScanImage): ScanImageResult<Unit> = ScanImageResult.Success(Unit)
        override suspend fun <T> read(image: ManagedScanImage, block: (java.io.InputStream) -> T): ScanImageResult<T> =
            error("Synthetic UI port never reads bytes")
    }
    private val leases = object : PendingScanImageLeases {
        override suspend fun acquire(requestId: String, image: ManagedScanImage): ScanImageResult<PendingScanImageLease> {
            evidence = ScanAttemptEvidence.Ready(lease); return ScanImageResult.Success(lease)
        }
        override suspend fun inspect(token: String): ScanImageResult<ScanImageLeaseRecord> =
            ScanImageResult.Success(ScanImageLeaseRecord(lease, ScanImageLeaseState.Pending))
        override suspend fun pending(): ScanImageResult<List<PendingScanImageLease>> = ScanImageResult.Success(listOf(lease))
        override suspend fun release(lease: PendingScanImageLease): ScanImageResult<Unit> = error("Coordinator only")
    }
    private val publication = object : ScanImageUriPublisher, ScanImageReferenceResolver {
        override suspend fun publish(image: ManagedScanImage): ScanImageResult<String> = ScanImageResult.Success(uri)
        override suspend fun resolve(reference: String): ScanImageReferenceResolution = ScanImageReferenceResolution.Managed(image)
    }
    private val attempts = object : ScanAttemptStore {
        override suspend fun inspect(requestId: String): ScanAttemptEvidence = evidence
        override suspend fun claim(input: ManagedScanSave): ScanAttemptClaim = error("Coordinator only")
    }
    private val preparation = ImagePreparationBackend { input, _, completion ->
        completion(Result.success(object : PreparedScanImage {
            override val info = PreparedImageInfo(input.acquisition, PreparedImageFormat.Png, 100, "a".repeat(64),
                8, 6, 8, 6, 1)
            override val originalFile = File("synthetic-ui-original.png").absoluteFile
            override fun discard() = CompletableFuture.completedFuture(Unit).also { discarded = true }
        }))
    }
    private val analysis = object : ScannerAnalysisBackend {
        override fun analyze(image: PreparedScanImage) = CompletableFuture.completedFuture(
            PredictionResult.fromScores(floatArrayOf(.1f, .2f, .7f), listOf("Fresh", "Use Soon", "Visibly Spoiled")))
        override fun close() = Unit
    }
    private fun content() {
        compose.setContent { FreshCheckTheme {
            bridge = remember { RealScanPersistenceBridge(scope, {
                ScannerPersistenceBackend(images, leases, publication, publication, attempts,
                    { accepted = it; AnalysisAcceptance.Accepted },
                    { writes++; saveGate.await() },
                    { id -> inspections++; ScanRestartReconciliation(id, evidence, ScanRoomEvidence.NotFound,
                        null, null, null, listOf("Read only. Missing row is not rollback.")) },
                    { ManagedScanReconciliation(emptyList(), ScanCommitInspection.NotFound, null, null, null) })
            }, { request == it }) }
            CompositionLocalProvider(LocalScannerCameraUi provides camera,
                LocalImagePreparationFactory provides { preparation }, LocalScannerAnalysisFactory provides { analysis },
                LocalScannerPersistence provides bridge,
                LocalActivityResultRegistryOwner provides object : ActivityResultRegistryOwner {
                    override val activityResultRegistry = picker
                }) {
                ScannerFlow(request.mode.label, {}, {}, {}, request = request,
                    onNewRequest = { request = request.copy(requestId = "a-deliberate-new-acquisition") },
                    providedResult = accepted?.takeIf { it.request == request }?.result,
                    providedSubmission = accepted?.takeIf { it.request == request },
                    onSubmit = { _, _ -> legacyWrites++ })
            }
        } }
    }
    private fun start() {
        compose.onNodeWithText("Gallery").performScrollTo().performClick()
        compose.runOnIdle { picker.respond(Uri.parse("content://synthetic-ui/original")) }
        compose.onNodeWithText("Analyse photo").performScrollTo().performClick()
        compose.onNodeWithText("Unidentified produce").assertExists()
    }
    private fun save() = compose.onNodeWithText("Save scan to history").performScrollTo().performClick()
    private fun phase(value: ScannerSavePhase) = compose.waitUntil(10000) {
        bridge.states.value["managed-ui-request"]?.phase == value
    }
    @After fun cancel() { importGate.complete(Unit); scope.cancel() }

    @Test fun acceptanceAndPublishedDisplayNeverInvokeLegacyCallbackOrClaimEarlySuccess() {
        importGate.complete(Unit)
        content(); start(); save(); phase(ScannerSavePhase.Saving)
        compose.onNodeWithText("Save scan to history").assertIsNotEnabled()
        compose.onNodeWithText("Saved · exact Room", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Real model inference completed.", substring = true).assertExists()
        compose.runOnIdle {
            assertEquals(0, legacyWrites); assertEquals(1, writes)
            assertEquals(uri, accepted!!.result.imageUri)
            saveGate.complete(ManagedScanSaveResult.Confirmed(ScanCommitReceipt("managed-ui-request", "scan", null)))
        }
        phase(ScannerSavePhase.Confirmed)
        compose.onNodeWithText("Saved · exact Room", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("Save scan to history").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(0, legacyWrites); assertEquals(1, imports); assertEquals(1, writes) }
    }
    @Test fun scanAgainCannotDeleteOriginalWhileImportIsActiveOrAcceptOldRequest() {
        content(); start(); save(); phase(ScannerSavePhase.Preparing)
        compose.waitUntil(10000) { imports == 1 }
        compose.onNodeWithText("Scan Again").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(discarded); importGate.complete(Unit) }
        phase(ScannerSavePhase.ReconciliationRequired)
        compose.onNodeWithText("Gallery").performScrollTo().assertExists()
        compose.runOnIdle { assertTrue(discarded); assertNull(accepted); assertEquals(0, writes); assertEquals(0, legacyWrites) }
    }
    @Test fun oldRoomCompletionCannotConfirmANewerRequest() {
        importGate.complete(Unit); content(); start(); save(); phase(ScannerSavePhase.Saving)
        compose.onNodeWithText("Scan Again").performScrollTo().performClick()
        compose.runOnIdle { saveGate.complete(ManagedScanSaveResult.Confirmed(ScanCommitReceipt("managed-ui-request", "scan", null))) }
        phase(ScannerSavePhase.ReconciliationRequired)
        compose.onNodeWithText("Gallery").performScrollTo().assertExists()
        compose.onNodeWithText("Saved · exact Room", substring = true).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, legacyWrites) }
    }
    @Test fun uncertainResultAllowsReadOnlyInspectionButNeverReplays() {
        importGate.complete(Unit)
        saveGate.complete(ManagedScanSaveResult.ReconciliationRequired("Synthetic lost Room acknowledgement"))
        content(); start(); save(); phase(ScannerSavePhase.ReconciliationRequired)
        compose.onNodeWithText("Save scan to history").assertIsNotEnabled()
        compose.onNodeWithText("Inspect save evidence · read only").performScrollTo().performClick()
        compose.waitUntil(10000) { inspections == 1 }
        compose.runOnIdle {
            assertEquals(ScannerSavePhase.ReconciliationRequired, bridge.states.value["managed-ui-request"]!!.phase)
            assertEquals(1, writes); assertEquals(0, legacyWrites)
        }
    }
    @Test fun newAfterBuyingItemStaysPendingWithoutImportOrFakeDetails() {
        request = request.copy(mode = ScanMode.AfterBuying)
        content(); start()
        compose.onNodeWithText("Save to My Food · pending").performScrollTo().performClick()
        phase(ScannerSavePhase.Failed)
        compose.onNodeWithText("explicit food-details form", substring = true).assertExists()
        compose.runOnIdle { assertEquals(0, imports); assertEquals(0, writes); assertEquals(0, legacyWrites) }
    }
}
