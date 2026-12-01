# Member 3 backend handoff — Phase 4B.8

## Executive summary and readiness

**Verdict: READY WITH BLOCKERS for team integration; device-validated release readiness is not established.**

The independent Member 3 backend implementation is available for Members 1 and 2 to integrate.
Room inventory/history/outcomes and reminders are connected to the existing app route.
Managed image import/publication/leases, coordinated saves and read-only recovery are explicit
backend APIs; their factories are not a completed camera, inference or new-food UI flow.

This audit started on clean feature/database-reminders HEAD
e8165dc8a29fc1377840494b79ff16eaee9b89bb, zero ahead/behind its tracked origin.
That checks local tracking refs, not a fresh network fetch. No branch change or Git mutation
was performed. Phase 4B.8 changes documentation only: no high-confidence production defect was
established that warranted a code correction or new regression test.

The existing 344 JVM tests pass. All 116 Android instrumentation methods compile, including
27 coordinated persistence methods, but **none were executed on Android in this audit**.
Prior phase reports also record instrumentation as unexecuted. A compiled assertion is coverage
prepared for execution, not proof that its native behavior passes.

Visual condition is never food safety, an expiry guarantee or a nutritional measurement.

## Completed phase checklist

Checked means implemented and source-reviewed, with JVM/compilation evidence as stated below;
it does not mean Android runtime verification is complete.

- [x] Phase 1: Room v1 entities, DAOs, repository, exported schema.
- [x] Phase 2: lifecycle-aware production database/UI adapter and independent observable streams.
- [x] Phase 3: persistent reminder definitions/settings, WorkManager adapters, permission/channel-aware notifications.
- [x] Phase 4A: backend-only atomic new-food plus initial-scan Room transaction.
- [x] Phase 4B.1: immutable private JPEG/PNG import and byte verification.
- [x] Phase 4B.2: durable Pending/Released leases.
- [x] Phase 4B.3: exact read-only Room URI reference queries.
- [x] Phase 4B.4: non-destructive retention/recovery inspection.
- [x] Phase 4B.5: durable authoritative identity registry and private URI publication/provider.
- [x] Phase 4B.6A: accepted-analysis save coordination and exact Room confirmation.
- [x] Phase 4B.6B: durable fresh-request enrollment, attempt reservation and read-only restart evidence.
- [x] Phase 4B.7: real-file JVM integration plus compile-ready real Room integration cases.
- [x] Phase 4B.8: final source/coverage audit and this team handoff.
- [ ] Execute Android suites and record device/API, runner totals, failures and skips.
- [ ] Connect Member 2 real acquisition/inference and Member 1 explicit new-food form.
- [ ] Validate actual process termination/reboot, external UID denial and restore scenarios.

## Architecture and actual production wiring

```mermaid
flowchart TD
    Host["Existing request owner / future Member 2 adapter"] --> Import["InternalScanImageStore"]
    Import --> Lease["ScanImageLeaseManager + fresh enrollment"]
    Lease --> Publish["PersistentScanImagePublication + identity registry"]
    Publish --> Accept["Existing FreshCheckViewModel acceptance"]
    Accept --> Coord["Explicit ManagedScanPersistenceCoordinator"]
    Coord --> Intent["Durable attempt reservation"]
    Intent --> VM["Existing ViewModel save / creation validation"]
    VM --> Repo["RoomFreshCheckRepository transaction"]
    Repo --> Proof["RoomScanCommitInspector exact read-back"]
    Proof --> Release["Acknowledged live save: release then inspect lease"]
    Publish --> Provider["Private read-only ContentProvider"]
    Provider --> Render["ProduceImage"]
    Coord --> ReadOnly["inspect / reconcile: observation only"]
```

Filesystem commits and Room commits are separate. Arrows do not imply one atomic transaction.

| Boundary | Connected now | Pending integration |
| --- | --- | --- |
| MainActivity / FreshCheckRoute | Activity ViewModel owner; lifecycle collection; persisted inventory/history/outcomes; reminder actions, settings and notification navigation | Real scanner controller and new-food form |
| FreshCheckViewModelFactory | RoomFreshCheckRepository and ReminderGraph share FreshCheckDatabase.getInstance(applicationContext) | No managed-image coordinator is injected here |
| FreshCheckIntegration.integrationActions | Existing saveScan callback calls owner.saveScan directly; food/history/reminder callbacks are connected | Managed saves must explicitly use the coordinator with image and lease; the current callback is not that adapter |
| ManagedScanPersistenceCoordinator.create | Builds store, production leases/enrollment, publication/resolver, durable attempts and Room inspector; writer calls the existing owner | Caller must pass the SAME database backing that owner's repository; the factory cannot prove this |
| ManagedScanImageProvider | Manifest-installed, private same-UID URI reader; ProduceImage already supports content URIs | No scanner flow currently produces these references through the backend pipeline |
| RoomScanImageReferences.create | Explicit production authoritative resolver factory | Context-free constructor intentionally keeps Unresolved defaults |
| Retention and recovery | Explicit read-only APIs | No startup image recovery executor, cleanup or automatic ownership release |

Do not bypass the coordinator by calling the old saveScan callback for a new managed-image
workflow. The old path still enforces owner acceptance and Room uniqueness, but does not acquire
durable attempt protection or perform coordinated lease release. Low-level repository/DAO APIs
are trusted backend primitives, not alternate accepted-analysis entry points.

## Room v1 responsibilities and compatibility

Source: [FreshCheckDatabase](../app/src/main/java/com/freshcheck/app/data/local/database/FreshCheckDatabase.kt),
[repository](../app/src/main/java/com/freshcheck/app/data/repository/RoomFreshCheckRepository.kt),
[schema](../app/schemas/com.freshcheck.app.data.local.database.FreshCheckDatabase/1.json).

Database name: freshcheck.db. Version: **1**. Exported identity hash:
a51a177d3f63ba6ed239447059143dc1. Schema/database-definition history last changes at
bf18733 (foundation). This phase makes no migration, enum, column, index or dependency change.
There is no destructive migration fallback. Historical reminder enum expansion keeps TEXT
columns compatible, but old binaries that do not know newer enum values are not safe downgrades.

| Entity | Responsibility and invariant |
| --- | --- |
| FoodItemEntity | Stable item identity, explicit quantity/unit/storage/dates and Active/Used/Discarded status |
| ScanRecordEntity | Immutable analysis snapshot; unique requestId with ABORT insertion; nullable live foodId with SET NULL, retained originalFoodId; exact persisted URI |
| FoodOutcomeEntity | Independent terminal snapshot, unique foodId; no cascading food FK |
| ReminderEntity | Food FK with CASCADE; due instant, configuration revision, enabled/state; stored state is not proof of visible notification |

Repository transactions create food plus initial scan together; validate an active rescan target;
record terminal status/outcome/reminder invalidation together; and disable stale reminder
definitions when an edit changes the re-check date. Food deletion detaches history, removes
reminder definitions through the FK and preserves outcome snapshots. Scan deletion/clearing is
an explicit existing operation and does not delete managed image bytes.

Epoch-millisecond Instants and epoch-day dates are the Room representation. Original sub-millisecond
event time remains in intent evidence; exact Room inspection compares at millisecond precision.
Enum names are persisted; renaming/removing names requires a compatibility decision.

## The three save contracts

| Intent | Required original request | Extra input | Persisted result |
| --- | --- | --- | --- |
| Standalone Before Buying | BeforeBuying, rescanFoodId = null | No FoodCreationDetails | One history row; no inventory item invented |
| Existing-food rescan | Original request with existing active rescanFoodId, preserving original mode | No FoodCreationDetails | New scan on the SAME food identity; no replacement item |
| New After Buying item | AfterBuying, rescanFoodId = null | Explicit validated FoodCreationDetails | One Room transaction creates distinct food/scan IDs and their association |

New After Buying is not supported by the existing generic saveScan callback. Use the explicit
coordinator creation input after acceptance. FoodCreationDetails requires name, category,
finite positive quantity, unit, storage and added date; optional re-check, notes and produceId
are explicit input. Validation rejects demo provenance, invalid/future added dates, invalid
re-check ordering and conflicting non-null produce IDs. Details may differ from the scanner's
display name/category; both snapshots are preserved rather than rewriting analysis.

The owner requires the exact current ScanRequest, non-demo ScanSubmission, actual non-future
scannedAt and exact accepted payload equality. Do not substitute Instant.now(), a display label,
a fresh request ID, a different rescan target or a URI changed after acceptance.
A new deliberate scan uses a new request; an uncertain save must never be disguised as a new scan.

## Exact acquisition, publication, acceptance and persistence sequence

1. The host opens/registers the real ScanRequest with the existing owner; Member 2 retains that
   original request through asynchronous work. Observe scanRequests; do not replace it on a late completion.
2. Supply readable bytes for that request to InternalScanImageStore.create(context).importImage.
   Originals remain borrowed and untouched. Only complete bounded JPEG/PNG import is supported.
   Member 2 owns permission lifetime, EXIF handling, preprocessing and the correspondence between
   analyzed content and stored bytes. SHA-256 proves bytes, not that AI analyzed those bytes.
3. Inspect the ScanImageResult. Failure or warnings are not a database save; retain evidence and
   stop at an uncertain boundary. Do not erase warning/staging files to force progress.
4. Acquire the exact image using ScanImageLeaseManager.create(context, store).acquire(requestId, image).
   The production factory performs fresh-request enrollment before pending lease publication.
   Keep the returned token/request/image together. Legacy leases are not automatically enrolled.
5. Publish that exact image using PersistentScanImagePublication.create(context).publish(image).
   Retain the exact returned URI. Publication verifies bytes and committed identity metadata;
   it neither saves Room history nor proves accepted analysis or ownership release.
6. Assemble the final immutable submission with that URI BEFORE owner.acceptAnalysis.
   Preserve original requestId/mode/rescanFoodId, actual event time and original analysis fields.
   Reject stale/demonstration input. Never republish under a different URI after acceptance.
7. Obtain explicit Member 1 details only for a new After Buying item. Do not invent quantity,
   dates, storage or canonical IDs from model output. Construct ManagedScanSave with the same
   submission, image, lease and optional details.
8. Invoke ManagedScanPersistenceCoordinator.create(context, owner, sameDatabase).save(input)
   once from a lifecycle-owned coroutine. It verifies all identities, published registration and
   Pending ownership, checks Room, and reserves durable intent before the owner write path.
9. Only Confirmed is normal whole-coordination success. It requires acknowledged persistence,
   exact Room read-back, matching image/URI/lease and confirmed/re-read Released ownership.
   Rejected means this invocation attempted no mutation/release; it does not prove no earlier save.
   ReconciliationRequired may include databaseAcknowledged=true: Room can have committed even
   though the complete operation is not confirmed. Inspect; never automatically retry the save.
10. Cancellation propagates. Room may have committed before an acknowledgement was lost,
    including cancellation during post-save reminder reconciliation. Preserve request and evidence.
    Never release a lease in a generic finally block.
11. On restart use reconcile(requestId) for independent raw evidence, or inspect(originalInput)
    when the COMPLETE original payload/details are available. Neither function publishes, writes,
    releases, repairs, retries or deletes anything. Neither result is a recovery execution permit.

### API illustration using synthetic placeholders only

This is documentation for an isolated fixture with generated bytes, not an installed app feature.
The fixture supplies an unaccepted synthetic submission and an owner backed by its isolated database;
it registers that request on the main thread first. No AI output is constructed here.
Never clear isDemo on a demonstration payload to make it persistable.

```kotlin
// Only in an isolated synthetic test fixture. Imports/error UI omitted for readability.
suspend fun syntheticFixtureSave(
    fixtureContext: Context,
    fixtureOwner: FreshCheckViewModel,
    fixtureDatabase: FreshCheckDatabase, // backs this exact owner's repository
    generatedPngUri: String,
    unacceptedSyntheticSubmission: ScanSubmission,
    explicitSyntheticDetails: FoodCreationDetails? // only for new After Buying
): ManagedScanSaveResult {
    fun <T> requireConfirmed(value: ScanImageResult<T>): T {
        check(value is ScanImageResult.Success && value.warnings.isEmpty()) {
            "Stop: preserve evidence and inspect the failed/uncertain image boundary."
        }
        return value.value
    }
    val store = InternalScanImageStore.create(fixtureContext)
    val image = requireConfirmed(store.importImage(ImageImportRequest(
        generatedPngUri, unacceptedSyntheticSubmission.request.requestId
    )))
    val lease = requireConfirmed(ScanImageLeaseManager.create(fixtureContext, store)
        .acquire(unacceptedSyntheticSubmission.request.requestId, image))
    val uri = requireConfirmed(PersistentScanImagePublication.create(fixtureContext).publish(image))

    // This copy is BEFORE acceptance; original request/result/event are otherwise preserved.
    val finalSubmission = unacceptedSyntheticSubmission.copy(
        result = unacceptedSyntheticSubmission.result.copy(imageUri = uri)
    )
    if (fixtureOwner.acceptAnalysis(finalSubmission) != AnalysisAcceptance.Accepted)
        return ManagedScanSaveResult.Rejected("Current fixture analysis was not accepted.")

    val input = ManagedScanSave(finalSubmission, image, lease, explicitSyntheticDetails)
    val coordinator = ManagedScanPersistenceCoordinator.create(
        fixtureContext, fixtureOwner, fixtureDatabase
    )
    return coordinator.save(input) // no retry loop and no finally-release
}
```

For actual integration, use Member 2's genuine output and actual event time, and Member 1's
user-confirmed details. Keep full original input available for exact inspection; the journal
fingerprint cannot reconstruct it. Retain requestId even if the UI coroutine is cancelled.
For an uncertain result/cancellation, a later lifecycle may call coordinator.reconcile(requestId)
read-only. Do not call syntheticFixtureSave or any generated fixture in production.

## Ownership, security and retention review

Managed files occupy only filesDir/scan_images_v1. Canonical UUID/format/size/digest metadata,
canonical containment and non-symlink paths are checked. Import validates container plus sampled
Android decode, counts actual bytes and hashes them while copying. Default byte bound is 20 MiB;
source metadata/extensions do not establish format. Import never rotates/re-encodes the original.
It uses no-replace hard-link publication, with no unsafe overwrite fallback.

Registration is append-only under scan_image_identities_v1. Only exact canonical URIs backed by
validated, bounded, checksummed committed records resolve as Managed. URI syntax is routing only.
Unknown/legacy/external references stay Unresolved without opening an external provider.
Corrupt/unreadable registry reads fail mapping. Missing/changed bytes retain identity association
but fail publication/provider reads; stale history is not silently rewritten.

The manifest provider is exported=false and grantUriPermissions=false; it additionally requires
Binder.getCallingUid() == Process.myUid(). It accepts only r opens, rejects mutations, and exposes
no filesystem paths or broad grants. Queries expose recorded metadata, not byte availability.
Two reliable pipes bound concurrent streams. ProduceImage opens on IO with downsampling and
falls back to its illustration. This source review is not a hostile-external-app test.

The store verifies a file and reopens it for consumption. Trusted same-UID mutation between
verification and read is outside the immutable-private-store contract; path checks/checksums are
not authentication against code with the app's private write access. No external exposure bug
was established. Keep all same-UID writers out of these reserved namespaces.

The lease snapshot preserves Pending and Released records; release is metadata only. The primitive
release API itself is not a Room commit verifier: future adapters must use coordinated saves,
not release independently after import/publication. Retention's deletionAuthorized getter is
unconditionally false, with no execution API. A candidate/referenced count is never deletion authority.
The recovery inventory enumerates image/lease namespaces only; it does not enumerate identity
and attempt directories. Use request-specific reconciliation too; neither view is a global atomic snapshot.

Existing import and lease primitives can remove THEIR OWN transient import/write/init files during
their operation. This is distinct from a cleanup executor. Identity and attempt staging is retained.
This audit runs no sweep and introduces no deletion/repair policy.

## Crash, corruption and restart evidence

| Window / condition | Conservative behavior and gap |
| --- | --- |
| Import finalization before returned metadata/lease | Complete bytes may survive without recoverable request identity; preserve, never infer abandonment from filename |
| Enrollment before pending lease write | Ready/incomplete enrollment may exist without lease; save blocks; request can remain stranded |
| Lease before publication / publication before acceptance | Pending ownership/registration is not analysis acceptance; do not reconstruct analysis |
| Acceptance before reservation | Acceptance is volatile; full analysis/details are not durably reconstructible |
| Attempt directory before complete intent | Incomplete reservation blocks reuse even if no mutation happened |
| Intent before Room write | Recorded proposed input is not commit proof; no replay solely because Room is empty |
| Room commit before response / reminder reconciliation cancellation | Row/pair may exist with Pending lease; independent evidence only, no automatic replay or release |
| Acknowledged Room before release | Live path needs fresh exact evidence; restart helper cannot complete release |
| Released before final response | Inspection may find Released although caller never received Confirmed; do not reacquire/replay |
| Corrupt/partial journal or contradictory intent staging | Explicit Corrupt/Incomplete/Unavailable, preserved evidence, no repair or automatic adoption |
| Changed/missing bytes or invalid URI mapping | Fail verification/registration; keep history and ownership evidence |
| Removed/edited/detached Room history | Full exact confirmation may no longer be possible; NotFound is not rollback |
| Process restart | Reload retained metadata, no in-memory deduplication claim; OS kill/reboot testing still pending |

Attempt records are bounded/versioned/checksummed; the input fingerprint preserves original fields
and exact event nanoseconds. An exclusive attempt-directory creation permits only the participating
claimer that confirms its intent to enter the writer. The existing Room unique requestId index
is a second protection while the row exists. This is not global writer exclusion.

## Issue and decision register

Severity describes release/integration risk, not proof of an exploit. "Confirmed limitation" means
the code has that boundary; "unverified" means the behavior has not been executed on Android.
No confirmed production bug requiring a safe corrective code change was found in this audit.

| ID / severity / kind | Exact file and evidence | User impact | Recommendation / owner |
| --- | --- | --- | --- |
| A1 High — validation blocker | app/src/androidTest/java/com/freshcheck/app/data/image/ManagedScanPersistenceAndroidTest.kt; 27 methods compile; native tests not run | Native transactions, release order and rollback behavior remain unproven on device | Member 3: authorized physical-device run before release sign-off |
| A2 High — integration blocker | app/src/main/java/com/freshcheck/app/integration/FreshCheckIntegration.kt saveScan calls owner directly; coordinator factory has no UI caller | Managed save/release protocol is not the installed scanner workflow | Members 1/2/3: explicit adapter with same owner/database; preserve existing accepted validation |
| A3 High — unresolved restore policy | app/src/main/AndroidManifest.xml allowBackup=true; app/src/main/res/xml/backup_rules.xml and app/src/main/res/xml/data_extraction_rules.xml retain default rules | Room, images, leases and attempts may restore different generations; URI authority may change; older Ready evidence could lose reservation history | Team decision before claiming restore-safe deduplication; quota/privacy and coordinated generation policy required; no configuration changed |
| A4 Medium — concurrency limitation | app/src/main/java/com/freshcheck/app/data/image/ScanImageLeaseManager.kt canonical-path Mutex; ScanImageLeaseJournal.kt snapshot replacement | Multiple processes could lose read/modify/write ownership updates despite exclusive attempt reservation | Keep default-process writers; design/test cross-process protocol before adding remote processes |
| A5 Medium — intentional recovery gap | app/src/main/java/com/freshcheck/app/data/image/DurableScanAttemptJournal.kt exclusive reservation; ManagedScanPersistenceCoordinator.kt no replay | A crash before actual Room work can permanently block that request; commit/release uncertainty needs inspection | Preserve evidence; future explicit recovery decision/API, not reset/retry |
| A6 Medium — capacity limitation | app/src/main/java/com/freshcheck/app/data/image/ScanImageLeaseCodec.kt 10,000 records / 4 MiB including Released; DurableScanAttemptJournal.kt and ScanImageIdentityRegistry.kt retain parts | Storage/metadata growth can block acquisition/save; per-request read bounds are not a global storage quota | Decide capacity reporting/maintenance policy separately; no pruning in this phase |
| A7 Medium — incomplete recovery inventory | app/src/main/java/com/freshcheck/app/data/image/InternalScanImageRecoverySource.kt enumerates image/lease roots only | A retention report is not a complete identity/attempt inventory or a consistent global snapshot | Combine explicit request reconcile and original-input inspect; never enable cleanup from these reports |
| A8 Medium — reminder delivery tradeoff | app/src/main/java/com/freshcheck/app/reminders/ReminderDelivery.kt claim commits before posting; RoomReminderStore.kt leaves uncertain results Claimed | Interruption can miss a reminder; Posted does not prove visibility; WorkManager timing is approximate | Preserve behavior; manual permission/channel/clock/reboot testing and clear UI status |
| A9 Medium — trust/integration boundary | app/src/main/java/com/freshcheck/app/data/repository/RoomFreshCheckRepository.kt public lower-level mutations and explicit history clearing | Direct writes bypass owner acceptance/durable reservation; clearing history removes Room's row-based deduplication, though retained attempts still block participating saves | Keep trusted application writes through owner/coordinator; never reuse uncertain request IDs |
| A10 Low — trusted-writer limitation | app/src/main/java/com/freshcheck/app/data/image/InternalScanImageStore.kt verifies then reopens; ManagedScanImageProvider.kt same-UID reads | Arbitrary same-UID mutation is not prevented by SHA/path checks; provider saturation can cause temporary renderer fallback | Preserve immutable reserved namespaces; test concurrent reads; no hostile same-UID protection claimed |
| A11 Medium — scanner handoff pending | app/src/main/java/com/freshcheck/app/data/image/AndroidScanImageAccess.kt and ScanImageStore.kt; borrowed source, JPEG/PNG only | Lost source permission/unsupported formats/orientation mismatch can block import; no inference-to-bytes proof | Member 2 handles acquisition lifecycle/orientation and reports failures without false save success |
| D1 Low — documentation defect, corrected | docs/INTEGRATION_CONTRACTS.md opening previously called Room/DataStore/reminders unconnected, contrary to FreshCheckRoute and ReminderGraph | Team could duplicate connected backend work or mistake explicit factories for UI wiring | Corrected current scope and added canonical handoff link; historical phase sections remain labelled historical |

Power-loss durability, arbitrary external rollback and malicious same-UID writes are limitations,
not reproduced bugs. File fd.sync, atomic link/move and directory reservation do not create an
atomic Room/filesystem transaction or a guarantee that directory entries survive every power loss.

Backup remains enabled with the existing default rules. "Private files" does not mean excluded
from backup. No consistent snapshot, encryption/privacy policy, restore validation, staging exclusion
or compaction was added. Retained input fingerprints are not full user-data recovery; their existence
and image/history content still need a team privacy/backup decision.

## Member 1 responsibilities

- Keep the existing Activity-scoped owner, lifecycle collection and readiness/error state.
  Use the same singleton database as its repository when constructing the explicit coordinator.
- Add the explicit new-food form with validated FoodCreationDetails; distinguish creation from
  standalone history and existing-food rescan. Keep generated food ID separate from original request.
- Add an explicit managed save adapter/result UI. Existing generic callback cannot carry image,
  lease and new-food details. Do not call both the old save callback and coordinator for one request.
- Display Confirmed versus Rejected versus ReconciliationRequired without promising retry after
  uncertainty; show retained history even if an image is unavailable.
- Own navigation/request lifetime and prevent double taps; do not replace a stale request to
  force acceptance. Busy UI alone is not durable duplicate prevention.
- Preserve reminder screens/settings/results. Re-check date alone is not a scheduled reminder.
  No visual condition or reminder may imply food safety or guaranteed expiry.

## Member 2 responsibilities

- Observe/retain the original host ScanRequest and echo requestId, mode and rescanFoodId exactly.
  Return actual scannedAt, finite optional confidence and honest non-demo provenance.
- Supply permitted readable source bytes and handle source lifetime, orientation, selection,
  preprocessing/inference and failure/cancellation. No CameraX/LiteRT/gallery implementation is supplied here.
- Use the production store and lease factory for a genuinely new request; retain returned exact
  ManagedScanImage and lease identity. Publish the final renderer URI before acceptance.
- Ensure inference and persisted image represent the intended same input; no backend hash can prove
  that inference occurred or that its result is scientifically correct.
- Never substitute fabricated results, demo IDs, a future timestamp, a new request on uncertain retry,
  a guessed URI or a lease reconstructed from a filename.
- Pass complete original submission/image/lease and optional Member 1 details to the explicit adapter.
  On uncertainty/cancellation retain request identity and use read-only inspection.

Member 3 owns backend contract support and pending device validation. No team member should
edit reserved metadata, adopt a legacy lease, repair a registry or release uncertain ownership
to unblock the UI. Those need a separately designed recovery phase.

## Reminder setup and expectations

The existing path is FreshCheckRoute -> owner reminder commands -> ReminderCoordinator ->
RoomReminderStore + WorkManagerReminderScheduler + AndroidReminderNotifications.
FreshCheckApplication and the private system receiver enqueue reconciliation; foreground resume,
settings/definition changes and successful food mutations also reconcile.

Provide an existing active food ID plus explicit date, HH:mm, ZoneId and an overlap offset when
DST makes time ambiguous. Gaps and past times are rejected. This converts to a fixed Instant;
the original zone label is not separately persisted. A new food's re-check date does not invent
a notification time or create/schedule a reminder automatically.

Preferences default to notifications=false, rechecks=true. Delivery also needs Android permission,
app notification enablement and an enabled channel. The UI prompts contextually on supported
Android versions and offers system settings; capability is checked dynamically and revocation
at notify is handled. Permission denial preserves definitions. Enqueued is scheduling evidence;
Posted means submitted to Android. Claimed uncertainty is not automatically replayed.

Used/Discarded atomically disable definitions; deletion cascades definitions; changed re-check
dates invalidate stale schedules. Worker inputs include due/revision and re-check current food,
settings and capability. Notifications use an immutable explicit PendingIntent and a bounded
data-only navigation allowlist; the exported launcher is not authentication, but the handler only
opens an available active food and does not execute nested intents or mutations.

## Coverage and actual validation

| Boundary | Evidence reviewed | Result / remaining proof |
| --- | --- | --- |
| Mapping/validation/accepted owner | PersistenceMappersTest, FoodCreationMapperTest, FreshCheckViewModelTest, FoodCreationViewModelTest, ManagedScanAcceptedAnalysisTest | Included in 344 passing JVM tests; fake repositories are not SQLite |
| Store/identity/provider | InternalScanImageStoreTest, PersistentScanImagePublicationTest; native store/publication suites | JVM file/fault tests pass; real decode/provider/renderer and external UID behavior await device verification |
| Durable leases/enrollment/attempts | ScanImageLeaseManagerTest, ScanAttemptLeaseEnrollmentTest, DurableScanAttemptJournalTest | JVM real-file fault/recreation/concurrency checks pass; power loss and cross-process writers not established |
| Coordinated persistence/restart | ManagedScanPersistenceCoordinatorTest, ManagedScanRestartTest, ManagedImageFilesIntegrationTest, RoomScanCommitInspectorTest | JVM assertions pass; combined JVM uses synthetic decode and commit/repository ports |
| Real Room lifecycle/rollback/unique IDs | FreshCheckDatabaseTest (14), FoodCreationDatabaseTest (8), ManagedScanPersistenceAndroidTest (27) | Compiled only; no Android execution |
| References/non-destructive retention | RoomScanImageReferencesTest, InternalScanImageRecoverySourceTest, ScanImageRetentionCoordinatorTest; native reference/retention cases | JVM pass; deletionAuthorized is structurally false; native behavior unexecuted |
| Reminder policy/platform adapters | ReminderPolicyTest (19), ReminderAndroidTest (9) | JVM policy passes; WorkManager fixture tests compile; permission, OEM timing and real notification delivery unverified |
| Whole project | Existing UI tests and all backend tests retained | 344 JVM tests pass; 116 Android methods compile; method count is not an executed/pass count |

Audit validation on November 30, 2026 through Android Studio Gradle tooling:

- :app:assembleDebug — passed.
- :app:testDebugUnitTest — passed; additionally forced a fresh run with --rerun-tasks:
  **344 passed, 0 failed, 0 skipped**. Generated HTML report independently confirms totals.
- :app:assembleDebugAndroidTest — passed compilation and packaging, not execution.
- :app:lintDebug — passed; **0 errors, 31 warnings, 3 notes**, matching Phase 4B.7 totals.
- git diff --check — passed. The new untracked handoff was separately checked for trailing whitespace,
  conflict markers and balanced code fences; all checks passed.

No new code/tests were added solely to duplicate existing coverage. No Android device command,
emulator start, user-data deletion, cleanup, dependency upgrade or reminder/backup change was made.

## Manual Android checklist — NOT EXECUTED

These steps require a separate explicit authorization and a dedicated synthetic test installation.
Do not use an installation containing personal food history/photographs. Do not clear application
data or remove journals to make failures disappear. Record skipped tests as well as failures.

- [ ] Record physical device model, Android/API, build/commit, application ID, runner configuration
  and install context. Use API 29+ to exercise the provider suite; it is annotated minSdkVersion=29.
- [ ] Execute the intended backend instrumentation classes, then the broader suite after reviewing
  any app-startup/UI interactions. Record runner test/pass/fail/skip counts and preserve reports.
- [ ] Verify all three managed save routes with generated PNG/JPEG sources and explicit synthetic
  details; compare raw request IDs, mode, food associations, milliseconds, URI and returned IDs.
- [ ] Verify Room constraint/rollback tests and preservation of pre-existing synthetic originals,
  bytes, identity records, attempt parts and Pending ownership in each failure.
- [ ] Exercise provider/ProduceImage two-pass reads, missing/changed bytes, malformed/unknown
  references, metadata corruption, cancellation and reader capacity; retain illustration fallback.
- [ ] Use a separate test caller UID to verify non-exported provider access/grants are denied.
  Same-process ContentResolver.wrap tests do not establish a hostile caller boundary.
- [ ] Host-controlled actual process termination/relaunch at import, enrollment, publication,
  acceptance, reservation, Room commit and lease release windows; verify no automatic replay/release.
  Recreating objects inside one instrumentation process is not this test.
- [ ] Reboot and inspect URI readability, Room records, leases and attempt evidence. Distinguish
  force-stop restrictions from normal process death; do not change production recovery semantics.
- [ ] Verify notification permission denied/granted/revoked, app/channel switches, persistent
  preferences, due/revision replacement, Used/Discarded/Delete invalidation, notification taps,
  clock/timezone/DST changes and background delays. Claimed may intentionally miss delivery.
- [ ] After the team approves a restore policy, test missing/mixed generations and changed
  authority on a disposable profile. Do not claim restore safety from an ordinary reopen test.
- [ ] Test capacity/fault boundaries through isolated fault ports; do not exhaust a user's disk.

Suggested future Gradle invocation, shown only for manual use after authorization:
:app:connectedDebugAndroidTest with an appropriate android.testInstrumentationRunnerArguments.class
selection. This phase ran assembleDebugAndroidTest only, never connectedDebugAndroidTest.

## Remaining decisions, next phase and final scope

Before release: execute and triage device results; implement the explicit managed adapter/form/scanner
handoff; decide supported single-process operation, restore generations/privacy/quota policy and
user-visible unresolved-save handling. Automatic recovery execution and deletion remain out of scope.

Next independent Member 3 phase should be authorized physical-device backend verification and a
recorded host-driven crash/restart test plan. Device access is a validation blocker, not evidence
that the native tests passed. Subsequent team integration should reuse this contract without
new schemas, request substitution or duplicate write paths.

Final read-only Git verification: feature/database-reminders, HEAD e8165dc, zero ahead/behind
tracked origin. Exactly docs/IMAGE_PERSISTENCE.md and docs/INTEGRATION_CONTRACTS.md are modified;
docs/MEMBER3_BACKEND_HANDOFF.md is new/untracked. All three are unstaged. No production, test,
schema, dependency, reminder or backup file is changed. git diff --check passed. No commit or push.

Related contracts: [image persistence](IMAGE_PERSISTENCE.md),
[integration](INTEGRATION_CONTRACTS.md), [database foundation](DATABASE_FOUNDATION.md),
[database/UI](DATABASE_UI_INTEGRATION.md), [reminders](REMINDER_NOTIFICATIONS.md).
