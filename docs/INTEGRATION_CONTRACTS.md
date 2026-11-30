# FreshCheck integration contracts — Member 3 Phase 4B.8

Room inventory/history/outcomes and reminders are connected through FreshCheckRoute and
FreshCheckViewModel. CameraX, gallery/inference and the new-food form are not connected here.
Managed image coordination/recovery factories are explicit backend APIs, not an installed scanner adapter.
Reminder preferences use the existing private SharedPreferences store; no DataStore integration is claimed.

See [MEMBER3_BACKEND_HANDOFF.md](MEMBER3_BACKEND_HANDOFF.md) for the current wiring audit,
exact save sequence, issue register, team inputs and unexecuted device checklist. Readiness is
READY WITH BLOCKERS: 344 JVM tests pass, 116 Android methods compile, and native execution is outstanding.
Historical phase wording below describes its original boundary unless superseded explicitly.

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
