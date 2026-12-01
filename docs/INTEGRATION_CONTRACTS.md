# FreshCheck integration contracts — Phase 5B.2

## Current production scanner persistence boundary

Baseline: integration/camera-backend-phase5b, clean HEAD 3ba4595 (parents 048e312 and
4a45863), zero ahead/behind its tracked origin. No new merge, branch change, staging,
commit or push is part of this phase. The historical Member 1 branch restriction in
AGENTS.md is superseded by the explicit integration authorization; AGENTS.md is unchanged.

CameraX/Gallery preparation and real numerical LiteRT inference remain Member 2's existing
implementation. FreshCheckRoute now installs LocalScannerPersistence using a
RealScanPersistenceBridge retained by the SAME FreshCheckViewModel that owns accepted analysis
and the Room repository. Construction and filesystem work run on IO. No Activity or UI completion
lambda is retained. State contains metadata only; the reader pin temporarily retains its prepared
resource (including pixels) until import readers stop. FreshCheckViewModelFactory and the bridge production
factory both use FreshCheckDatabase.getInstance(applicationContext). Tests can explicitly supply
their isolated in-memory database to the same internal backend factory.

| Workflow | Current integration | Required behavior |
| --- | --- | --- |
| Before Buying, no food association | Enabled for valid non-demo local results | One standalone history record, foodId/originalFoodId null, no food creation |
| After Buying, existing food | Enabled, subject to the existing active-food/acceptance checks | Original rescanFoodId preserved; append history without replacing the item |
| After Buying, no existing food | Explicitly pending; rejected before taking an import reader | Member 1 must collect validated FoodCreationDetails; no default quantity, storage, dates, name or catalogue ID |
| Before Buying with a rescan association | Rejected by this adapter | It does not rewrite a rescan request into standalone history |
| Explicit demo | Unsaved demonstration | Never import, enroll, publish, accept or write demo data |
| Legacy externally supplied submission | Existing compatibility callback retained | Not the path for a local Camera/Gallery result; never call both paths |

### Exact original-image to Room sequence

1. FreshCheckApp registers the original ScanRequest with the existing owner. Acquisition preserves
   that complete request, camera shutter-acceptance/gallery-selection Instant and operation token.
2. ScannerAnalysisController retains the owned original encoded file through completed inference.
   retainForPersistence(originalSubmission) validates exact completed payload/request/event time
   and issues a RetainedScanImageReader. currentImage() remains a preview borrow, not an import pin.
3. The bridge consumes the request once for this owner, then checks durable attempt evidence.
   Only NotEnrolled proceeds to a fresh import. Ready/Recorded/Incomplete/Corrupt/Unavailable
   evidence blocks this invocation before importing; no existing lease is adopted.
4. InternalScanImageStore.importImage reads the pinned original JPEG/PNG file on IO. It receives
   a borrowed local file URI only as an import SOURCE. That cache path is never persisted as imageUri.
   The pin closes in finally only after the structured import call has stopped its readers.
5. Compare imported format MIME, actual byte count and SHA-256 with PreparedImageInfo, then verify
   managed bytes. Mismatch/warning/failure stops; immutable managed bytes are retained.
6. ScanImageLeaseManager.create(...).acquire(originalRequestId, image) performs fresh durable
   enrollment. The adapter confirms Ready(exactLease) and re-reads the exact Pending lease.
7. PersistentScanImagePublication publishes the verified identity. The production resolver must
   return Managed(the exact same image). Ownership is never inferred from the URI text or filename.
8. Build final = original.copy(result = original.result.copy(imageUri = publishedUri)).
   Request object/ID/mode/rescanFoodId, original Instant including nanoseconds, label, real result,
   nullable confidence, Unknown identity and demo provenance are otherwise unchanged.
9. Existing FreshCheckViewModel.acceptAnalysis(final) must return Accepted. The bridge never
   retargets the owner's current request to accept a stale result. Acceptance alone is not a save.
10. Call ManagedScanPersistenceCoordinator.save(ManagedScanSave(final, image, lease)) exactly once.
    Its existing writer calls the same accepted-owner save path, durable attempt reservation,
    Room transaction, exact read-back, acknowledged-success lease release and Released read-back.
    The bridge itself never writes a repository/DAO, reserves a second attempt or releases a lease.

Known successful image/lease/URI return values remain in the live failure evidence even when
their operation reports staging warnings. Unknown acknowledgements cannot be reconstructed as
success. The bridge retains the full final ManagedScanSave when available for exact read-only
inspection; the existing durable journal remains the restart evidence mechanism.

### Ownership, cancellation and UI completion

PreparedImageReaders defers the existing image owner's asynchronous discard until ALL import
pins close. Reset, discard, close, Scan Again and navigation cannot unlink an active import source.
The preparation/analysis ownership protocol and normal exact-owned temporary cleanup remain;
the import does not take permission ownership or delete a borrowed Gallery original. Inference's
existing future-completion reader barrier is unchanged.

Bridge jobs belong to the Activity ViewModel, so rotation does not restart a save. Logical scanner
exits/resets and owner request changes explicitly cancel the exact request's save. Back/discard can
keep the same request ID, so cancellation is explicit rather than relying only on request inequality.
A structured import must finish stopping its reader before the pin closes. A Room write already
entered may commit despite cancellation; cancellation never proves rollback or authorizes retry.

States are Idle, Preparing, Saving, Confirmed, Failed and ReconciliationRequired. Save is disabled
after the first invocation for that request, including failures; there is no implicit retry.
Confirmed is displayed only for the coordinator's acknowledged exact Room result and lease-release
confirmation, with matching request/food receipt. ReconciliationRequired is not a successful save,
even if read-only Room evidence later contains a row. Inspect save evidence invokes only reconcile
and, when full original input remains, inspect. It never promotes uncertainty to Confirmed, mutates,
republishes, releases, repairs or deletes anything. The original result's raw model diagnostics remain
visible after acceptance replaces its local display with the final managed-URI submission.

State and callbacks are scoped to the exact original request; animated outgoing actions cannot
confirm a newer request. After acceptance, the retained managed-save entry blocks the legacy
onSubmit callback too. A deliberate Scan Again means a NEW acquisition, not resubmitting an old
uncertain payload with a replacement request ID.

### Remaining team decisions and runtime limits

- Member 1: implement a real details form for new After Buying food. Collect name, category, finite
  positive quantity, unit, storage and added date, with explicit optional re-check/notes/produceId.
  Validate it, retain the original accepted request/event and extend the bridge's reviewed creation
  input to the existing atomic food-plus-initial-scan coordinator contract. No form is supplied here.
- Member 2: training-index evidence, canonical catalogue mapping and spatial preprocessing parity
  are still unverified. Preserve Unidentified produce / Unknown / Uncertain, null confidence,
  null produceId and null guidance. Current Room/ViewModel validation permits this honest history
  snapshot. No mapper, model asset, threshold or validation rule is weakened by this phase.
- Display: originals retain their EXIF bytes. Preparation shows upright pixels; ProduceImage still
  decodes without applying EXIF. Accepted result/history display can differ in rotation/reflection.
  A separate reviewed display correction with generated eight-orientation tests is required.
- Recovery: there is no atomic transaction across filesystem and Room. Import-before-enrollment
  can leave an image without request evidence. Full payload and UI state are not durable and cannot
  be reconstructed from journal hashes. Use existing reconcile(requestId) for read-only restart
  evidence; no automatic replay, release, adoption or cleanup is installed.
- Single-process UI/lease synchronization is not global or cross-process writer exclusion. Existing
  durable reservations and Room unique requestId protection remain conditional on preserved evidence.
  Backup/restore settings are unchanged; mixed generations, rolled-back reservation evidence,
  power loss, storage limits and permanent metadata growth remain existing limitations.
- Physical-device testing is required for actual CameraX/Picker grants, orientation, provider reads
  after process kill, cancellation while importing/saving, request changes, external-UID denial,
  Room history/rescans, reminders, reboot and restore. Compilation is not Android execution.

See the current Phase 5B.2 sections in [image persistence](IMAGE_PERSISTENCE.md) and
[backend handoff](MEMBER3_BACKEND_HANDOFF.md). Reminder preferences/WorkManager behavior,
Room version 1/exported schema, provider security and backup policy remain unchanged.

### Phase 5B.2 validation

December 1, 2026, final run after explicit cancellation hardening:

| Requested task/check | Actual result |
| --- | --- |
| :app:assembleDebug | Passed |
| :app:testDebugUnitTest | 546 passed; 0 failed; 0 skipped, confirmed in generated Gradle HTML summary |
| :app:assembleDebugAndroidTest | Passed compilation/packaging; 208 test methods in compiled sources, not Android execution |
| :app:lintDebug | Passed; 0 errors, 37 warnings, 3 notes |
| git diff --check | Passed; new untracked source files independently checked for trailing whitespace/conflict markers |
| Git index/status | Empty index; cached diff check passed; 9 modified and 6 intentional new untracked files, all unstaged |

The four tasks ran with .\\gradlew.bat through Android Studio's shell tool, using only a process-local
JAVA_HOME pointing to Android Studio's existing JBR. Final build: BUILD SUCCESSFUL in 58s.
All executed JVM runs passed. The 515-test baseline gained five ownership tests and 26 bridge
tests (31 additions). The ownership guard was tested before any import wiring was installed.
The final three bridge tests cover explicit same-request discard, mismatched cancellation identity
and cancellation during a Room wait. No synthetic test result is wired into production inference.

Android compilation adds nine real preparation/managed provider/Room integration cases and five
UI cases to 194 existing methods. The native suite uses generated JPEG/PNG fixtures, isolated
filesDir/cacheDir and in-memory Room; UI port cases explicitly use synthetic ports. None of the
208 methods was executed in this phase, and no emulator was started. Actual process termination,
native provider security/IO, SQLite execution, CameraX/Picker grants and lifecycle behavior remain
device validation work. Historical InventoryFlowTest runtime failure evidence is not a new result
from this phase and is not claimed fixed by compilation.

Lint totals match Phase 5B.1. The only finding touching a modified production file is the existing
FreshCheckRoute Uri.parse -> KTX suggestion in notification settings code, outside changed lines.
No new bridge/guard/test lint finding, baseline, suppression or dependency upgrade was introduced.

## Historical contracts and phase evidence

The remaining sections preserve their original phase boundaries and results. The Phase 5B.2
contract above supersedes older statements that scanner persistence is entirely unwired.
Member 3's historical 344/116 and Member 2's earlier device results are separate evidence;
neither is a combined Phase 5B.2 Android runtime pass.

Member 3 Phase 2 connects the Room foundation through FreshCheckRoute and FreshCheckViewModel.
See [DATABASE_UI_INTEGRATION.md](DATABASE_UI_INTEGRATION.md) for lifecycle, callbacks, timestamp requirements and pending scanner inputs.
See [DATABASE_FOUNDATION.md](DATABASE_FOUNDATION.md) for the Phase 1 schema and retention policy.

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
ScanSubmission combines the request with AnalysisResult and optional scannedAt: Instant. This is an unsaved proposal, not a stored scan record.
Production acceptance/saving requires the actual scannedAt supplied by Member 2; a display label or current-time fallback is not used.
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
If it is missing for Before Buying, retain standalone history without requiring an inventory item.
A new After Buying item instead requires the explicit creation path and FoodCreationDetails below.
Assign the real scan ID in the persistence layer, return confirmation only after commit and update observable snapshots.
Never persist isDemo results.

Member 3 Phase 4A adds a backend-only creation path:
FreshCheckViewModel.createFoodFromScan(FoodCreationDetails, ScanSubmission) returns
DatabaseResult<CreatedFoodFromScan>. It requires the exact currently accepted timestamped
After Buying submission with no rescanFoodId. FoodCreationDetails is explicit user input,
not a replacement UI model: name, category, quantity, unit, storage and added date are required;
re-check date, notes and canonical produceId are optional. Demo details are rejected too.
The repository generates distinct UUIDs and commits food plus its initial scan together.
The generated food ID is attached to database records; the original request remains unchanged.
No input form, new action-contract callback, capture/inference adapter or navigation was added.
The existing saveScan action still rejects new-food saves without those explicit details.
See [Phase 4A backend contract](DATABASE_UI_INTEGRATION.md#phase-4a--atomic-new-food-and-initial-scan-backend).

HistoryActions is reused for individual deletion/clearing capabilities. Keep capabilities false until repository operations can confirm completion.
Member 3 Phase 3 now connects reminder actions/settings, persistent switches, WorkManager and permission/channel-aware notifications.
See [REMINDER_NOTIFICATIONS.md](REMINDER_NOTIFICATIONS.md) for lifecycle, consistency, tap navigation and validation.
A saved re-check date or enabled flag is not proof of enqueued work or displayed notification.
AppUiData.reminderData and AppIntegrationActions.reminders supply the separate reminder UI boundary.

## Async behavior and lifecycle

- Deliver callbacks on the main thread, once per operation. Member adapters catch service exceptions and map them to Failed.
- Loading/busy UI must prevent repeated submissions. Lifecycle owners cancel outstanding work on exit or reject stale completions by request ID.
- A completion must not imply persistence of a different request or food ID.
- Repository data remains authoritative; do not optimistically create successful scan records.
- Edit validation checks quantities, units and ISO dates before emitting a command. Stored re-check dates may be overdue.
- Do not hold image bitmaps or large database lists in saved-instance state. Persist IDs and reload production data.

## Images and nutrition

ProduceImage receives local content/file URIs, decodes off main thread with downsampling and uses an illustration on missing/unreadable input.
Member 2 supplies source read access/lifetime; Member 3 stores verified private bytes and metadata.
Managed publication needs no external URI grant. Retention is inspection only: deletionAuthorized
is always false, and no finalized-image deletion/cleanup executor exists. Remote URLs are not downloaded.

Phase 4B.5 provides PersistentScanImagePublication.create(context).publish(managedImage) for
verified private images. Persist only its confirmed content://<applicationId>.scanimages/v1/<id>
result as imageUri; ManagedScanImage itself is not a URI. Publish before acceptAnalysis so exact
payload equality is preserved. Publication is separate from import, pending lease acquisition,
analysis acceptance and Room commit; it confirms none of those other operations.

The private read-only provider allows same-UID reads without external URI grants and re-verifies
bytes on each open. Its registry persists exact ID/format/byteCount/SHA-256 metadata across object
and process recreation. RoomScanImageReferences.create(context, dao) uses the authoritative resolver.
Unknown/legacy/modified references remain unresolved; corrupt registry reads become Mapping errors.
A registered image with missing bytes remains mapped for retention, but is unreadable. Never
interpret registry resolution or zero Room references as deletion permission. No cleanup is enabled.
See IMAGE_PERSISTENCE.md, Phase 4B.5, for staging preservation, backup/restore and recovery limits.

Phase 4B.6A adds an EXPLICIT backend adapter:
ManagedScanPersistenceCoordinator.create(context, owner, database), where database is the SAME
Room database backing the owner's repository. It is not installed into the demo scanner.
After the existing owner accepts the exact original real submission, call save with
ManagedScanSave(submission, managedImage, durablePendingLease, optionalExplicitFoodCreationDetails).
The coordinator never rewrites the URI or accepts a result itself. It calls only the existing
ViewModel saveScan/createFoodFromScan paths, preserving accepted-analysis validation.

Normal Confirmed requires an acknowledged transaction, a matching authoritative Room scan
(and new-food record for creation), verified image/URI/lease identity, and a re-read durable lease
release. ReconciliationRequired is not a save-complete UI event or permission to retry. Cancellation
has no success acknowledgement. A failed release response can conceal a durable Released state.
inspect(input) only reads registry, image, lease and Room; it never retries or releases anything.
Full intended payload/food details are required for exact reconciliation and cannot be reconstructed
from the lease alone. Missing history after restart is not proof of rollback. There is no global
writer lock, durable operation ledger or atomic filesystem/Room transaction in Phase 4B.6A.

Phase 4B.6B replaces the local attempted-request set with append-only fresh-lease enrollment and
exclusive durable attempt reservation. Use ScanImageLeaseManager.create for a NEW request.
Only requests absent from all retained lease history are newly enrolled. Old Pending/Released
requests are never retroactively adopted; missing enrollment blocks coordinator saves even if
Room is empty. An existing reservation or intent always blocks replay across coordinator recreation.
An intent is proposed-input evidence, not proof of acceptance or commit.

The journal preserves exact request/mode/rescan/event/image/lease/URI metadata plus a versioned
fingerprint of all original result and explicit food fields. It cannot reconstruct real analysis
or user input. Reservation must be durably confirmed before calling the unchanged accepted-analysis
ViewModel save path. Interrupted reservations, corrupt records, contradictory staging and unavailable
stores fail conservatively without repair, retry, deletion or automatic release.

inspect(originalInput) compares the full fingerprint and current exact Room evidence.
reconcile(requestId) reads surviving intent, raw Room scan/linked food, Pending/Released lease,
registration and image verification without fabricating missing input. Missing current rows
never prove rollback; helpers never authorize retry or cleanup. Guarantees require retained evidence:
uncoordinated restore, externally removed reservations and arbitrary storage rollback remain gaps.
See IMAGE_PERSISTENCE.md, Phase 4B.6B, for the complete interruption table and durability limits.

Phase 4B.7 changes tests/documentation only. Existing Before Buying, After Buying creation and
rescan instrumentation assertions now explicitly compare original request/mode/food association,
actual event time at Room's millisecond precision and the unchanged published URI. New cases
combine real private image/lease/identity/attempt storage with accepted ViewModel coordination,
including rollback, unique requests, release ordering, corrupt evidence, mismatched input and
production-resolver retention compatibility.

JVM integration uses actual file components with a synthetic decode/repository boundary.
Instrumentation uses generated PNGs and real isolated Room; APK compilation is reported separately
from device execution. No camera result, form input, recovery action, schema migration, reminder
schedule or deletion behavior is added. These tests do not make an uncertain save retryable or
turn read-only recovery/retention evidence into an execution capability. See IMAGE_PERSISTENCE.md,
Phase 4B.7, for the exact cases and validation limitations.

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
The coordinator does not invoke camera or inference services. Phase 2 registers requests with FreshCheckViewModel;
Member 2 can observe scanRequests and return a real timestamped submission via acceptAnalysis.
Accepted analysis is distinct from confirmed persistence. The Phase 4A backend accepts explicit food details; connecting a new-food input form and Member 2's real scanner remains pending.
AppUiData.isLoading/error are displayed in the main scaffold. Adapters should also use ScannerUiState for scanner-specific loading/error presentation.
A confirmed operation updates snapshots from Member 3; the UI does not fabricate a replacement scan or claim a notification was scheduled.

## Phase 4B.8 integration gate

FreshCheckIntegration.integrationActions currently maps saveScan to owner.saveScan, not to
ManagedScanPersistenceCoordinator. Do not assume managed leases are coordinated by that callback.
Members 1/2 must add an explicit adapter carrying the original accepted submission, exact managed
image and lease, and explicit details only for new After Buying creation. Pass the SAME database
as the owner's repository and do not execute the generic callback as a second write.

The host registers the original request; import -> fresh production lease/enrollment -> exact URI
publication -> final immutable submission -> owner acceptance -> coordinator.save is the managed
handoff. Publish before acceptance. Preserve original request/mode/food target/event and URI;
rejected or uncertain results must not become fake success or automatic retry.

Only normal Confirmed completes the coordinated live save/release contract. ReconciliationRequired
can follow an actual Room commit or Released lease; cancellation also has no success acknowledgement.
Read-only inspect(originalInput) and reconcile(requestId) do not accept analysis, replay a save,
release ownership or authorize cleanup. Proposed intent is not commit proof; missing history
is not proof of rollback. A new request must not disguise a potentially committed retry.

Member 1 owns explicit food details, request lifetime/navigation and result/error presentation.
Member 2 owns real permitted bytes, source orientation/lifetime, genuine analysis and actual time.
Neither backend hashes nor accepted-analysis validation prove scientific correctness or food safety.
A new food's re-check date alone is not a reminder time or scheduled notification.

The audit changed documentation only and found no high-confidence production bug requiring a fix.
Room v1/schema, reminder policy, private provider permissions and backup configuration are unchanged.
Cross-process lease writers, power loss, arbitrary evidence rollback/mixed restore and safe cleanup
remain unsupported/unresolved; full original input is not reconstructed from fingerprints.

All requested Gradle tasks passed; a forced JVM rerun reported 344 passed, zero failed/skipped.
Android APK compilation covers 116 methods, not an executed pass count. Real Room/provider/decoder,
external-UID denial, OS process death/reboot and notification delivery await authorized device tests.
See the handoff for exact validation results and severity-ranked blockers.

## Historical Member 2 acquisition and inference checkpoints

The following original checkpoint notes are retained; Step 15 supersedes earlier pending features.
They do not claim that the combined managed persistence bridge exists.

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

### Task 14.1 — single-image Gallery acquisition and shared preparation

Gallery now uses ActivityResultContracts.PickVisualMedia with ImageOnly (one selection),
independently of camera permission and availability. No broad storage permission or persistent
URI grant is requested. A launch ticket snapshots the complete ScanRequest and a unique token;
the Gallery acquisition Instant is recorded when a non-null selection is accepted, not from EXIF
or at save time. Camera acquisition retains its original shutter-acceptance Instant and token.
The system picker can pause the camera without invalidating this logical scanner operation.
Duplicate launches are blocked. Null cancellation preserves the previous prepared image;
invalid replacement also preserves it. Navigation, changed identity, cancellation and disposal
invalidate preparation, and late results are discarded rather than attached to another request.

A scanner ViewModel retains the image/controller through Activity configuration changes. Only
the picker ticket/session identity enters saved-instance state, never image bytes or a bitmap.
A pending picker callback can restore its original ticket after recreation; it does not relaunch.
Process death does not restore already-prepared cache resources. Abrupt termination can leave
owned cache files; no startup sweep or durable recovery is claimed in this step.

AndroidImagePreparation copies a borrowed content URI into an exact-owned unique file under
cacheDir/selected_images_v1, on a serial process IO executor. It never deletes or changes the
provider's original. Camera input transfers CapturedImage ownership and borrows that original
JPEG directly without recompression. Both paths validate immutable original bytes, compute
SHA-256, inspect actual JPEG/PNG container signatures and terminal markers, and decode through
the same pipeline. MIME and filename claims are not trusted. Encoded limits match Member 3:
20 MiB inclusive, each side at most 32768 pixels and at most 100 million source pixels.
Trailing data after JPEG EOI / PNG IEND and unsupported formats are rejected.

Bounds are checked before raster allocation. Power-of-two sampling limits the software sRGB
ARGB_8888 decoded image to 1024 pixels per side / 1048576 pixels (4 MiB per raster). An additional
upright raster can coexist during EXIF transformation, and replacement temporarily retains the
previous image; this is a per-raster bound, not a whole-process memory promise. EXIF orientations
1–8, including reflected transpose/transverse, are applied once to decoded pixels. Original
bytes and EXIF remain unchanged. The existing ImagePreprocessor receives upright pixels in
future Step 15 and must not reapply EXIF. This step does not invoke inference, crop to the
decorative camera frame, create predictions or persist submissions.

PreparedScanImage owns its originalFile and prepared pixels; PreparedImageInfo contains only
identity/time, source, original format/size/hash, source/decoded dimensions and orientation.
ScannerImageController.takePreparedImage transfers ownership exactly once to the future consumer.
The recipient must stop reads before awaiting asynchronous discard. Replacement, cancellation,
failure, stale completion and normal disposal release exact-owned temporary files. Unpublished
bitmaps are recycled; published bitmap references are released without recycling while Compose
may still draw them. Cleanup failures are observable, logged and surfaced while the scanner lives.

Member 3 integration remains: import the immutable original JPEG/PNG, acquire the managed pending
lease, publish the final managed URI and preserve the acquisition Instant in the timestamped
submission before exact analysis acceptance. A cache path or borrowed picker URI is never a
durable database/history URI. The current branch deliberately leaves database code unchanged.
The already-resolved CameraX runtime EXIF library 1.4.2 is now declared directly for compile use;
no existing dependency version, model asset or inference contract was changed. Flash stays disabled.

Focused verification includes JVM controller/ownership/bounds/EXIF matrix tests, deterministic
Compose picker lifecycle/cancellation tests, and native JPEG/PNG decoding/EXIF/MediaStore tests.
Native fixtures are generated synthetic images, and only test-created MediaStore rows are deleted.
Real system-picker selection/cancel, provider grant revocation/cloud IO, Activity rotation and
physical-phone camera behavior remain separate manual checks; compilation is not device execution.

Manual Task 14.1 checklist (use labelled synthetic photos):
1. Open Scanner, press Gallery, select one JPEG/PNG, and confirm preparation feedback plus
   the upright Selected photo thumbnail. No analysis/results screen should open.
2. Open Gallery again and press system Back/Close; the previous photo must remain. Repeat
   with camera permission denied and with an unavailable camera; Gallery must still work.
3. Select a rotated/reflected photo, replace it, then Discard photo. Check exact owned cache
   cleanup under selected_images_v1 / camera_capture_v1; the provider original must remain.
4. Open the picker, rotate the Activity, and select/cancel without another automatic launch.
   Also rotate/background/resume while preparing and after preparation. Close the scanner
   during pending work; no late result may attach to a new request/rescan identity.
5. Exercise an unsupported format, corrupt/oversized source, revoked provider grant, slow/cloud
   provider and low-storage failure. Cancellation is cooperative; a blocking provider read may
   delay stream closure/cleanup until that read returns. Normal cancellation invalidates UI
   delivery immediately. No claim of forcibly interrupting arbitrary provider IO is made.
6. Capture a new real camera image after Gallery selection/discard. Confirm live preview resumes,
   the shared preparation succeeds and Flash remains disabled. Test API 26–32 picker fallback
   separately, and repeat full camera/rotation/lifecycle checks on physical phones.

Task 14.1 verification: all four requested Gradle tasks passed; 181 JVM tests passed with zero
failures/errors/skips; 73 Android tests compiled; lint has 27 warnings, three hints and zero errors.
The first focused emulator run exposed one application regression: a stale capture busy flag
after permission revocation prevented an enabled Gallery button from launching. ScannerFlow now
uses the same active/permission-filtered capture state for both display and the Gallery guard.
The complete focused rerun passed all 52 tests (zero failures/skips): CameraPermissionTest (11),
ImagePreparationAndroidTest (10), ScannerPreviewIntegrationTest (11), ScannerCaptureTest (7),
ScannerFlowTest (2) and ScannerGalleryTest (11). The unrelated InventoryFlowTest was not modified
or executed; this is not a claim that the full 73-test suite passed.

On Pixel 6 API 34, the actual Android system picker selected a labelled synthetic 4690-byte PNG.
The scanner showed Gallery photo ready and the prepared thumbnail; the app-private copy's SHA-256
matched the original. Reopening/cancelling preserved the same copy. Discard removed that copy
and left the provider source intact. A subsequent real Webcam0 capture reached Photo captured
and prepared, produced a 106655-byte JPEG and discarded its exact file successfully. No analysis
or persistence was invoked. The smoke-test-created public fixture/diagnostic files were removed
separately by the test operator, not by the Gallery pipeline. An older camera cache JPEG from
another operation was left untouched; recovery of abandoned files remains outside this step.

### Step 15 — real image inference, unsaved result ownership

Analyse photo explicitly transfers PreparedScanImage from preparation to ScannerAnalysisController.
The Activity-retained scanner owner holds both controllers across configuration changes. One
operation owns the original request/mode/rescan ID, acquisition token and Instant throughout.
ScanSubmission now adds nullable scannedAt: Instant with a default, matching Member 3's intended
timestamp contract. Local real submissions use that original acquisition Instant, never save time.

AndroidScannerAnalysis preprocesses upright software pixels on a serial background executor with
explicit experimental STRETCH resizing, then calls the existing FreshnessClassifier (serialized CPU
interpreter worker). Input stays RGB FLOAT32 0–255; no additional normalization/softmax or EXIF
transform is applied. Model assets and dependency versions are unchanged. Technical failures
produce an actionable error/retry, not a demo, fabricated class or successful assessment.

Duplicate analyses are rejected. Request changes, cancellation and disposal invalidate delivery.
Cancellation deliberately does not cancel the reader future: original bytes/pixels are retained
until preprocessing/inference completes, then stale ownership is discarded. A failed analysis
retains its image for explicit retry/discard; an unsaved result retains the image until Scan Again,
exit or replacement. Classifier close is asynchronous and serialized after its native work.

The existing model contract still lacks verified training indices and spatial preprocessing parity.
Real numerical predictions are displayed as raw output indices/scores with an explicit validation
notice. Until mapping is verified, the UI condition is Uncertain, confidence is absent, produce is
Unidentified/Unknown, produceId/guidance are null and isDemo is false. No arbitrary threshold or
food-safety claim is introduced. The separately labelled demo remains explicitly user-invoked.

Local real results never pass a temporary cache URI to persistence, and their Save action reports
integration pending without invoking a pretend repository save. Step 16 must import original bytes,
acquire the pending lease, publish a managed URI, create/accept the exact timestamped submission and
connect confirmed persistence to Member 3's coordinator. Current local results remain unsaved;
production class-label interpretation also remains blocked on training/reference evidence.

Step 15 validation (December 1, 2026): all four requested Gradle tasks passed; 189 JVM tests
passed without failures/errors/skips; 80 Android tests compiled; lint reports 27 warnings,
three hints and zero errors. The focused emulator run passed 50 of 51 cases initially; the sole
failure was a new test asserting cleanup before its posted main callback. After correcting only
that synchronization, the targeted test passed (1/1). Thus all 51 distinct focused cases are verified;
the full 80-test suite was not executed. Actual production backend tests ran prepared Camera and
Gallery JPEG fixtures through preprocessing and the bundled model, preserving original bytes/time
and obtaining identical scores. Synthetic fixtures establish execution, not accuracy or phone parity.
A stalled lint daemon recovered with a fresh-process build; no dependency/configuration change
or disabled lint check was used. Full physical-device/lifecycle verification remains pending.

## Phase 5B.1 — Combined branches, managed bridge still pending

The integration/camera-backend-phase5b baseline is clean origin/dev 048e312, already containing
Member 2 81e0582. A non-committing merge incorporates Member 3 4a45863 once. AGENTS.md's
Member 1 / feature/ui-navigation restriction is historical; the explicit integration task
authorizes this branch. AGENTS.md itself is unchanged.

The five conflict files are AndroidManifest.xml, gradle/libs.versions.toml, ScanMode.kt,
ScannerFlow.kt and this document. app/build.gradle.kts and AnalysisResultScreen.kt merged
automatically and were reviewed. CameraX/LiteRT/EXIF and Room/KSP/WorkManager dependencies,
schema export, custom FreshCheckTestRunner, all camera/notification permissions, optional camera
features, FreshCheckApplication, private image provider and private reminder receiver are retained.
No model, interpretation, Room v1 schema, backup rule or reminder behavior is changed.

ScannerFlow preserves the full original providedSubmission when requestId/mode/rescanFoodId
and any separately displayed result agree. A bare result is display-only; it never fabricates
a real ScanSubmission or scannedAt. Missing original event time cannot cross the save callback.
Matching is compatibility selection, not FreshCheckViewModel.acceptAnalysis or Room confirmation.
Request-scoped completion protection and current request/mode checks prevent stale callbacks
from confirming another scan. Before Buying history/rescan Save labels coexist with raw-output
diagnostics, Unknown/Uncertain abstention and explicitly invoked demo results.

Local Camera/Gallery inference Save remains explicitly "Managed image persistence integration
pending. Nothing saved." It does not call the old save callback, import, acquire/release a lease,
publish, accept, reserve an attempt or write Room. Existing Member 2 reader/discard lifetimes
are unchanged. No backend import is started, so this phase introduces no overlapping import
reader that could race temporary disposal. Phase 5B.2 must add a controlled ownership transfer
or reader guard BEFORE it starts importing; borrowing currentImage() without protecting its
lifetime is not sufficient. There is no complete managed Camera/AI -> Room bridge in this phase.

The required next sequence remains owned original -> InternalScanImageStore.importImage ->
verified original/managed format-size-hash agreement -> production lease acquisition/enrollment ->
URI publication -> final exact submission -> owner acceptance -> coordinator save ->
acknowledged exact Room confirmation -> normal durable lease release. Never invoke the old callback
as a second write. Cancellation/uncertain commit means read-only inspection, not save replay or
automatic recovery release. Member 1's explicit details are still required for new After Buying food.

Known display gap: AndroidImagePreparation applies EXIF rotation/reflection to prepared pixels,
but ProduceImage uses BitmapFactory without EXIF transformation. History can display the original
bytes differently. This phase deliberately does NOT implement an orientation fix or re-encode
stored originals. Phase 5B.2 needs a reviewed display policy and generated orientation tests.

The historical Member 2 emulator results above and Member 3 JVM/compilation results above are
separate branch evidence, not a combined on-device pass. This phase starts no emulator/device tests.
New compatibility JVM and compile-ready UI assertions cover timestamp/identity transport,
display-only legacy results, local Save blocking and stale completion protection.
Combined validation on December 1, 2026:

- :app:assembleDebug — passed.
- :app:testDebugUnitTest — 515 passed, zero failed and zero skipped. The generated report
  includes all eight new ScannerSubmissionCompatibilityTest cases (eight passed).
- :app:assembleDebugAndroidTest — passed compilation/packaging. There are 194 Android test
  methods, including six new ScannerProvidedSubmissionUiTest cases and one new Before Buying
  local-save-blocking case in ScannerAnalysisUiTest. The existing rescan test now targets
  the preserved "Save rescan" label. No Android test was executed and no emulator was started.
- :app:lintDebug — zero errors, 37 warnings and three notes. No lint finding targets the
  new submission compatibility helper or ScannerFlow edits.
- The combined Gradle tool response timed out at 300 seconds; the daemon log independently
  records BUILD SUCCESSFUL in 5m 9s, 85 tasks executed, followed by return to idle. JVM HTML
  and lint SARIF reports were inspected. This was a tool response timeout, not a test failure.
- git diff --check — passed for working changes. New untracked test sources were separately
  checked for whitespace/conflict markers.
- git diff --cached --check — reports three PRE-EXISTING trailing-space lines in imported
  docs/REMINDER_NOTIFICATIONS.md at 277, 299 and 321. They are space-only context lines in
  its historical fenced unified-diff example, unchanged from Member 3 4a45863. They are
  preserved, not hidden through configuration or staged unrelated formatting changes.

No new test failure was observed in executed JVM verification. The previously documented
InventoryFlowTest Avocado-selector failure is an Android runtime issue; it was not executed
or changed by this phase. Compilation does not establish that this or other device cases pass.

Final review state: integration/camera-backend-phase5b, HEAD 048e312, MERGE_HEAD 4a45863.
All five reviewed conflicts are resolved; the merge is staged but uncommitted. Only those five
conflict files were explicitly git-added. The merge automatically staged the other incoming
files. Under the instruction limiting additional staging to conflict resolutions, the modified
ScannerAnalysisUiTest and the two new regression test files remain unstaged/untracked for manual
review. Do not omit them when manually preparing the eventual commit.

### Exact Phase 5B.1 change inventory

Relative to pre-merge HEAD/origin/dev 048e312, the merge index contains 116 paths
(97 added and 19 modified). A/M below are Git index statuses; this includes preserved,
unchanged incoming Member 3 implementations as well as the reviewed combinations. No file
is deleted. The following full list is provided for manual review:

```text
M	app/build.gradle.kts
A	app/schemas/com.freshcheck.app.data.local.database.FreshCheckDatabase/1.json
A	app/src/androidTest/java/com/freshcheck/app/FreshCheckTestRunner.kt
A	app/src/androidTest/java/com/freshcheck/app/data/FoodCreationDatabaseTest.kt
A	app/src/androidTest/java/com/freshcheck/app/data/FreshCheckDatabaseTest.kt
A	app/src/androidTest/java/com/freshcheck/app/data/image/InternalScanImageStoreAndroidTest.kt
A	app/src/androidTest/java/com/freshcheck/app/data/image/ManagedScanImagePublicationAndroidTest.kt
A	app/src/androidTest/java/com/freshcheck/app/data/image/ManagedScanPersistenceAndroidTest.kt
A	app/src/androidTest/java/com/freshcheck/app/data/image/RoomScanImageReferencesAndroidTest.kt
A	app/src/androidTest/java/com/freshcheck/app/data/image/ScanImageLeaseManagerAndroidTest.kt
A	app/src/androidTest/java/com/freshcheck/app/data/image/ScanImageRetentionAndroidTest.kt
A	app/src/androidTest/java/com/freshcheck/app/reminders/ReminderAndroidTest.kt
M	app/src/main/AndroidManifest.xml
A	app/src/main/java/com/freshcheck/app/FreshCheckApplication.kt
M	app/src/main/java/com/freshcheck/app/MainActivity.kt
A	app/src/main/java/com/freshcheck/app/data/image/AndroidScanImageAccess.kt
A	app/src/main/java/com/freshcheck/app/data/image/DurableScanAttemptJournal.kt
A	app/src/main/java/com/freshcheck/app/data/image/InternalScanImageRecoverySource.kt
A	app/src/main/java/com/freshcheck/app/data/image/InternalScanImageStore.kt
A	app/src/main/java/com/freshcheck/app/data/image/ManagedScanImageProvider.kt
A	app/src/main/java/com/freshcheck/app/data/image/ManagedScanPersistenceCoordinator.kt
A	app/src/main/java/com/freshcheck/app/data/image/PersistentScanImagePublication.kt
A	app/src/main/java/com/freshcheck/app/data/image/RoomScanCommitInspector.kt
A	app/src/main/java/com/freshcheck/app/data/image/RoomScanImageReferences.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanAttemptEvidence.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanImageContent.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanImageCoordinationBoundary.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanImageIdentityRegistry.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanImageLeaseCodec.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanImageLeaseJournal.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanImageLeaseManager.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanImagePersistence.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanImageReferences.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanImageRetention.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanImageRetentionCoordinator.kt
A	app/src/main/java/com/freshcheck/app/data/image/ScanImageStore.kt
A	app/src/main/java/com/freshcheck/app/data/local/converter/DatabaseConverters.kt
A	app/src/main/java/com/freshcheck/app/data/local/dao/FoodItemDao.kt
A	app/src/main/java/com/freshcheck/app/data/local/dao/FoodOutcomeDao.kt
A	app/src/main/java/com/freshcheck/app/data/local/dao/ReminderDao.kt
A	app/src/main/java/com/freshcheck/app/data/local/dao/ScanRecordDao.kt
A	app/src/main/java/com/freshcheck/app/data/local/database/FreshCheckDatabase.kt
A	app/src/main/java/com/freshcheck/app/data/local/entity/FoodItemEntity.kt
A	app/src/main/java/com/freshcheck/app/data/local/entity/FoodOutcomeEntity.kt
A	app/src/main/java/com/freshcheck/app/data/local/entity/FoodWithScans.kt
A	app/src/main/java/com/freshcheck/app/data/local/entity/ReminderEntity.kt
A	app/src/main/java/com/freshcheck/app/data/local/entity/ScanRecordEntity.kt
A	app/src/main/java/com/freshcheck/app/data/mapper/FoodCreationMapper.kt
A	app/src/main/java/com/freshcheck/app/data/mapper/PersistenceMappers.kt
A	app/src/main/java/com/freshcheck/app/data/repository/DatabaseResult.kt
A	app/src/main/java/com/freshcheck/app/data/repository/FoodCreation.kt
A	app/src/main/java/com/freshcheck/app/data/repository/FreshCheckRepository.kt
A	app/src/main/java/com/freshcheck/app/data/repository/RoomFreshCheckRepository.kt
A	app/src/main/java/com/freshcheck/app/integration/FreshCheckIntegration.kt
A	app/src/main/java/com/freshcheck/app/integration/FreshCheckRoute.kt
A	app/src/main/java/com/freshcheck/app/integration/FreshCheckViewModel.kt
A	app/src/main/java/com/freshcheck/app/integration/FreshCheckViewModelFactory.kt
A	app/src/main/java/com/freshcheck/app/integration/UiCompletionGate.kt
M	app/src/main/java/com/freshcheck/app/navigation/FreshCheckApp.kt
M	app/src/main/java/com/freshcheck/app/navigation/IntegrationContracts.kt
A	app/src/main/java/com/freshcheck/app/reminders/AndroidReminderNotifications.kt
A	app/src/main/java/com/freshcheck/app/reminders/FoodReminderWorker.kt
A	app/src/main/java/com/freshcheck/app/reminders/ReminderCoordinator.kt
A	app/src/main/java/com/freshcheck/app/reminders/ReminderDelivery.kt
A	app/src/main/java/com/freshcheck/app/reminders/ReminderGraph.kt
A	app/src/main/java/com/freshcheck/app/reminders/ReminderModels.kt
A	app/src/main/java/com/freshcheck/app/reminders/ReminderNotificationIntent.kt
A	app/src/main/java/com/freshcheck/app/reminders/ReminderPorts.kt
A	app/src/main/java/com/freshcheck/app/reminders/ReminderPreferencesStore.kt
A	app/src/main/java/com/freshcheck/app/reminders/ReminderReconcileWorker.kt
A	app/src/main/java/com/freshcheck/app/reminders/ReminderSystemReceiver.kt
A	app/src/main/java/com/freshcheck/app/reminders/RoomReminderStore.kt
A	app/src/main/java/com/freshcheck/app/reminders/WorkManagerReminderScheduler.kt
M	app/src/main/java/com/freshcheck/app/ui/history/HistoryFlow.kt
M	app/src/main/java/com/freshcheck/app/ui/myfood/EditFoodItemScreen.kt
M	app/src/main/java/com/freshcheck/app/ui/myfood/FoodDetailsScreen.kt
M	app/src/main/java/com/freshcheck/app/ui/myfood/MyFoodFlow.kt
M	app/src/main/java/com/freshcheck/app/ui/myfood/MyFoodScreen.kt
M	app/src/main/java/com/freshcheck/app/ui/myfood/MyFoodUiState.kt
M	app/src/main/java/com/freshcheck/app/ui/profile/ProfileScreen.kt
A	app/src/main/java/com/freshcheck/app/ui/reminders/ReminderScreen.kt
A	app/src/main/java/com/freshcheck/app/ui/reminders/ReminderSettingsPanel.kt
M	app/src/main/java/com/freshcheck/app/ui/result/AnalysisResultScreen.kt
M	app/src/main/java/com/freshcheck/app/ui/scan/ScanMode.kt
M	app/src/main/java/com/freshcheck/app/ui/scan/ScannerFlow.kt
M	app/src/main/java/com/freshcheck/app/ui/settings/SettingsScreen.kt
A	app/src/main/res/drawable/ic_recheck_notification.xml
A	app/src/test/java/com/freshcheck/app/data/FoodCreationMapperTest.kt
A	app/src/test/java/com/freshcheck/app/data/PersistenceMappersTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/DurableScanAttemptJournalTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/InternalScanImageRecoverySourceTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/InternalScanImageStoreTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/ManagedImageFilesIntegrationTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/ManagedScanAcceptedAnalysisTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/ManagedScanPersistenceCoordinatorTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/ManagedScanRestartTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/PersistentScanImagePublicationTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/RoomScanCommitInspectorTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/RoomScanImageReferencesTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/ScanAttemptLeaseEnrollmentTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/ScanCoordinationFakes.kt
A	app/src/test/java/com/freshcheck/app/data/image/ScanImageLeaseManagerTest.kt
A	app/src/test/java/com/freshcheck/app/data/image/ScanImageRetentionCoordinatorTest.kt
A	app/src/test/java/com/freshcheck/app/integration/FakeFreshCheckRepository.kt
A	app/src/test/java/com/freshcheck/app/integration/FoodCreationViewModelTest.kt
A	app/src/test/java/com/freshcheck/app/integration/FreshCheckViewModelTest.kt
A	app/src/test/java/com/freshcheck/app/reminders/ReminderFakes.kt
A	app/src/test/java/com/freshcheck/app/reminders/ReminderPolicyTest.kt
M	build.gradle.kts
A	docs/DATABASE_FOUNDATION.md
A	docs/DATABASE_UI_INTEGRATION.md
A	docs/IMAGE_PERSISTENCE.md
M	docs/INTEGRATION_CONTRACTS.md
A	docs/MEMBER3_BACKEND_HANDOFF.md
A	docs/REMINDER_NOTIFICATIONS.md
M	gradle/libs.versions.toml
```

Additional compatibility-test changes deliberately outside the index:

```text
M  app/src/androidTest/java/com/freshcheck/app/ScannerAnalysisUiTest.kt
?? app/src/androidTest/java/com/freshcheck/app/ScannerProvidedSubmissionUiTest.kt
?? app/src/test/java/com/freshcheck/app/ScannerSubmissionCompatibilityTest.kt
```

The backend data/schema/reminder sources match MERGE_HEAD; model assets, AI/preparation code,
backup XML and AGENTS.md match the pre-merge HEAD. Source feature branches, origin/dev and main
were not changed. No commit, push, rebase, branch switch, recovery replay or cleanup was performed.

Phase 5B.2 starts with an ownership-protected image/result bridge, final URI publication BEFORE
owner acceptance, and exactly one ManagedScanPersistenceCoordinator.save call for persistence.
It must preserve complete original input for read-only uncertainty inspection, keep pending
ownership on cancellation/uncertain outcomes, and obtain Member 1's explicit creation details.
EXIF/history display and real-device validation remain explicit open work.
