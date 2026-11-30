# FreshCheck UI integration contracts — Phase 6A

This describes UI boundaries, not implemented CameraX, LiteRT, Room, DataStore or reminder services.

## IDs and provenance

- FoodItemUi.id and ScanHistoryRecord.id are stable opaque IDs owned by Member 3. Never use list positions, produce names or timestamps as production IDs.
- produceId is a separate canonical catalogue ID, shared by Member 2's labels and the nutrition catalogue. It is not a food or scan ID.
- Production scan history is AppUiData.scanHistory. Do not reconstruct it from active food. Before Buying records may have foodId = null.
- Demo IDs use demo- prefixes and isDemo = true. Never write demonstration data through production callbacks.
- Deleting active food must follow an explicit scan-retention policy; marking Used/Discarded should retain history.

## App coordinator

FreshCheckApp accepts AppUiData and AppIntegrationActions. A lifecycle-aware ViewModel adapter should collect Member 3 flows and pass immutable snapshots.
inventoryConnected distinguishes a connected empty inventory from disconnected session samples.
activeFood, scanHistory, usedEvents and discardedEvents are independent inputs. The event collections reuse OutcomeRecord/FoodOutcome.
Loading and errors belong to supplied state. Never turn a failed load into success or silently replace real data with samples.
Home receives HomeUiState, computed with homeSummary. Zero input produces zero counts and empty sections. Its optional sample dashboard is separately labelled.
Insights receives active food, independent history and both outcome streams. Counts represent recorded items, not food weight or environmental impact.

## Member 2 — scanner input/output

ScanRequest contains requestId, ScanMode and optional rescanFoodId.
Preserve all three from Food Details through capture/inference/result and persistence.
A food rescan never creates a replacement food ID. An explicit new scan uses a new request ID; Scan Again within the flow retains the food association.
AnalysisResult contains visible condition, nullable finite confidence in [0,1], optional URI/timestamp/guidance and canonical produceId.
ScanSubmission combines the request with AnalysisResult. This is an unsaved proposal, not a stored scan record.
Supply the original request with completion so stale inference output cannot attach to a newer request.

Existing ScannerUiState, ScannerActions and ScanScreen preview slot remain available. Member 2 must provide:
- camera permission/controller lifecycle, capture and gallery state;
- URI ownership/orientation handling and off-main-thread inference;
- cancellation, unsupported input, low confidence and failure states;
- real AnalysisResult mapping, without guaranteed safety or expiry claims.
The existing ScannerFlow remains a demo adapter. Supplying a real result does not implement camera capture.

## Member 3 — mutations

FoodActions exposes distinct onMarkUsed(foodId), onMarkDiscarded(foodId), and onDelete(foodId) navigation intents.
FoodMutationActions exposes separate confirmed async operations and edit(item, completion).
Used and Discarded must record different FoodOutcome values and remove the item from active inventory atomically.
Delete is a different operation and must not invent a Used/Discarded event.
Confirmations describe each operation; UI success only follows UiOperationResult.Confirmed.
Failed(message) leaves the record available and displays failure feedback. Default callbacks return integration-pending failures.

AppIntegrationActions.saveScan receives ScanSubmission and a UiOperationResult callback.
If rescanFoodId is present, validate it and append the scan transactionally to that item.
If it is missing, retain standalone Before Buying history without requiring an inventory item.
Assign the real scan ID in the persistence layer, return confirmation only after commit and update observable snapshots.
Never persist isDemo results.

HistoryActions is reused for individual deletion/clearing capabilities. Keep capabilities false until repository operations can confirm completion.
Reminder actions/settings remain pending: connect permission, channel, stored reminder and scheduler states separately. A re-check date is not proof of scheduling.
No reminder service or database is implemented by this phase.

## Async behavior and lifecycle

- Deliver callbacks on the main thread, once per operation. Member adapters catch service exceptions and map them to Failed.
- Loading/busy UI must prevent repeated submissions. Lifecycle owners cancel outstanding work on exit or reject stale completions by request ID.
- A completion must not imply persistence of a different request or food ID.
- Repository data remains authoritative; do not optimistically create successful scan records.
- Edit validation checks quantities, units and ISO dates before emitting a command. Stored re-check dates may be overdue.
- Do not hold image bitmaps or large database lists in saved-instance state. Persist IDs and reload production data.

## Images and nutrition

ProduceImage receives local content/file URIs, decodes off main thread with downsampling and uses an illustration on missing/unreadable input.
Member 2/3 owns durable URI permissions, retention and deletion. Remote URLs are not downloaded.
Selected produceId is carried to nutrition. Supply a verified NutritionProfile for that ID; otherwise show a pending state.
The generic nutrition demo is explicitly synthetic. Neither nutrient content nor a serving mass is measured from camera pixels.

## Demo boundaries and compatibility

DemoInventory is an isolated session sample provider. Its history and outcomes remain after active-item removal; clear/reload explicitly resets the sample dataset.
Sample Used/Discarded commands may create labelled demo outcomes, never real predictions or persisted records.
Home and Insights can expose separate, visibly labelled sample exploration.
The demo saved-state snapshot changed in Phase 6A: do not rely on restoration from an older installed build. No Room migration is involved.
New nullable model fields have defaults; FoodActions intentionally replaces onRemove with three callbacks. Update callers and test fakes accordingly.

## Responsible AI

AI estimates visible external condition only. It cannot confirm food safety, internal spoilage, pathogens or chemical contamination.
Only Fresh, Use Soon and Visibly Spoiled are visual condition labels; Uncertain / Unable to Assess is separate.
Never equate confidence with safety, expiry or measurable deterioration.
Do not recommend consuming visibly spoiled produce. Uncertain inputs require another clear image/manual checking.
Reminder dates are check-in suggestions, never guaranteed expiry dates.

## Request delivery in the prepared coordinator

AppIntegrationActions.onScanRequest receives the current request when the scanner opens or its mode/request changes.
Member 2 returns ScanSubmission in AppUiData.completedAnalysis. analysisFor accepts it only if the request ID, mode and optional food ID all match.
Do not assign a UI demo request ID to real results. Root navigation generates a fresh request ID on a new scan or Scan Again while preserving the rescan food ID.
The prepared coordinator does not invoke camera or inference services; the callback is the adapter boundary.
AppUiData.isLoading/error are displayed in the main scaffold. Adapters should also use ScannerUiState for scanner-specific loading/error presentation.
A confirmed operation updates snapshots from Member 3; the UI does not fabricate a replacement scan or claim a notification was scheduled.

## Member 2 Task 13.2 — temporary CameraX capture

The scanner now binds Preview and ImageCapture together in its existing lifecycle session.
Capture availability requires an eligible resumed scanner, Android camera permission, CameraState
OPEN and visible preview streaming. It is separate from preview status and capture-in-progress.
The controller accepts only one current operation, including asynchronous file allocation.
Capture success remains on the scanner and never runs demo analysis, inference or persistence.
Gallery remains a separate pending action; Flash remains disabled and CameraX flash is explicitly off.

Each accepted shutter operation snapshots the original ScanRequest, a distinct operation token and
capturedAt: Instant from an injectable clock. This instant records shutter-request acceptance,
not exact sensor exposure time or the original EXIF date. It is never regenerated at save time.
This branch does not yet change ScanSubmission or emit production analysis. The future Member 3
adapter must reconcile its additive scannedAt field, preserve agreed event semantics and the full
request identity, and obtain the exact accepted submission before attempting confirmed persistence.

Unique JPEG files are allocated in cacheDir/camera_capture_v1 on a serial process-owned IO worker.
CameraX writes a standard SDR JPEG asynchronously; saved-file EXIF orientation is preserved.
An orientation listener updates target rotation, with display rotation as the fallback. This stage
does not decode, normalize, resize or apply EXIF transforms. Future preparation and display must
apply the same orientation policy exactly once. The decorative frame is not a model crop contract.

The session owns successful CapturedImage files until discard, replacement, request change,
deactivation, permission loss or disposal. CameraCaptureControl.takeCapturedImage transfers the
current image exactly once; after transfer, the recipient owns its asynchronous discard operation.
The recipient may borrow file read-only while it owns the image and must stop reads before discard.
It must import immutable bytes,
acquire Member 3's pending lease and publish the final managed URI before analysis acceptance.
The temporary cache path is never a durable history URI and is not submitted to the database.

Cancellation invalidates delivery immediately but does not promise CameraX has stopped writing.
Before the writer starts, a late allocation is deleted without invoking the camera. Once writing
has started, the terminal CameraX callback deletes stale, cancelled or failed output. Old callbacks
cannot clear a newer operation, deliver a photo for another request or delete a transferred image.
Filesystem cleanup operates only on exact outputs allocated by that store; it never sweeps cache,
deletes gallery sources or touches Member 3's reserved storage. Cleanup failures are logged and
shown as pending cleanup while the scanner is alive; failed discard futures remain observable.

Temporary images are not restored across activity/process recreation. Normal disposal cleans
retained images; abrupt process death or a missing terminal writer callback can leave cache files.
No startup sweep or durable recovery claim is added. A future recovery policy must distinguish
live writers and transferred ownership before deleting old temporary files.

### Capture verification

JVM tests exercise the real capture controller/session with synthetic camera and file ports;
filesystem tests use isolated temporary directories and preserve unrelated files. ScannerCaptureTest
uses the real controller with deterministic synthetic camera/file callbacks; it never opens Webcam0.
Run the requested Gradle checks, then install matching debug/test APKs on the chosen emulator and
run CameraPermissionTest, ScannerPreviewIntegrationTest, ScannerFlowTest and ScannerCaptureTest.
The unrelated InventoryFlowTest selector issue is unchanged.

Manual emulator/device checks: grant permission explicitly; wait for preview/readiness; press the
shutter repeatedly and confirm one busy operation; observe Photo captured without an analysis
screen; discard or replace it; cancel during capture; close/back/background or switch requests
while writing and confirm no late result. Rotate portrait/landscape/reverse portrait and inspect
the JPEG's EXIF-aware orientation. Confirm files disappear after normal discard/exit and late
completion, Gallery is reachable without camera permission, and Flash is always disabled.
Real CameraX JPEG writing, camera lifecycle, EXIF behavior and hardware-specific latency still
require emulator/manual and physical-device evidence; deterministic tests alone do not prove them.

### Task 13.3 — Android path aliases and actual capture verification

On the API 34 emulator, Java canonicalized the app cache from /data/user/0/com.freshcheck.app
to /data/data/com.freshcheck.app. The old canonical-equals-absolute guard incorrectly rejected
that legitimate parent alias before creating a directory or invoking ImageCapture.takePicture.
TemporaryJpegFiles now normalizes its trusted parent and allocates canonical owned paths. A
symlink at the capture directory itself remains rejected, including a recheck before allocation;
exact-file ownership and canonical/symlink checks on deletion remain in force.

Capture allocation failures and CameraX request/success callbacks now have diagnostic logs.
Short progress, success and failure feedback is also shown inside the existing preview frame,
with a polite accessibility live region. Full details remain below the shutter. This prevents
feedback from being hidden below the visible portion of a small scanner viewport.

Native filesystem regression tests failed against the old guard and pass after the correction.
They cover the actual Android cache alias, an isolated trusted-parent alias, owned deletion and
capture-directory symlink rejection. JVM coverage also checks normalized parent spelling, and a
Compose regression verifies feedback is displayed at the shutter's scroll position.

An actual Webcam0 capture on Pixel 6 API 34 reached takePictureInternal and the success callback.
The scanner retained its success state and produced a 159,130-byte JPEG whose complete raster
decoded at 1280 by 960. The installed corrected APK checksum matched the local build. This is
emulator capture evidence only; physical-phone behavior and full rotation/lifecycle testing are
still separate verification requirements. No AI analysis or persistence is implied by the photo.
Selecting Discard photo removed that JPEG (the capture directory returned to total 0), cleared
the success text and left the same app process and live scanner active.

### Step 13 checkpoint validation and pending verification

Verified before the Task 13.4 checkpoint: debug APK assembly passed; all 156 JVM tests passed
with zero failures, errors or skips; the Android test APK assembled with 52 compiled tests;
and nine relevant emulator tests passed with zero failures or skips. Lint reported 27 warnings,
three hints and zero errors. Actual 1280 by 960 JPEG capture, visible confirmation and discard
cleanup were verified on Pixel 6 API 34 with Webcam0.

Physical-phone testing, full rotation/lifecycle verification and execution of the complete
52-test Android instrumented suite remain pending. Compilation is not execution, and the nine
focused emulator passes do not establish a pass for the entire device suite. The unrelated
InventoryFlowTest Avocado-selector failure remains unchanged. Gallery selection, AI inference
integration and database persistence are outside this checkpoint.
