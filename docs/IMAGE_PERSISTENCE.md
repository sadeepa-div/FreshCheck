# Image persistence — through Phase 5C.1

## Phase 5C.1 — Android-compatible immutable publication

API 37 with SELinux enforcing denied Files.createLink on an import staging file. The old image,
identity and attempt publishers all required that operation. ScanFilePublication now replaces
those three sites without changing image paths, record encodings, request identity, Room v1,
provider/lease ownership, exclusive attempt reservation or acknowledged commit/release rules.

The permanent application-files child .scan-file-publication.lock is coordination metadata, not
an image catalogue, journal or ownership record. Never remove/replace it, including after a crash.
All three immutable publishers acquire the same canonical-path JVM lock followed by an exclusive
OS FileChannel lock. Destination absence is checked with NOFOLLOW_LINKS attributes (only
NoSuchFileException means absent), then Files.move(ATOMIC_MOVE) runs BEFORE either lock releases.
There is no copy-to-final, replace, non-atomic move, unsupported-operation or lock-failure fallback.
Atomic move alone can replace an existing target; it is not itself a no-clobber primitive.

Every production writer to these reserved namespaces must join this protocol. Across participating
instances/processes the locked check and rename cannot race, so a final name is absent or contains
the complete, already-synced file and existing destinations are never replaced. UUID collision
retries remain bounded. The lock is advisory: malicious same-UID code, external mutation/rollback,
or a legacy binary bypassing this protocol are outside this boundary. Do not run mixed-version
writers against the same namespaces. This is NOT cross-process support for the separate lease
snapshot journal, shared cleanup exclusion, or a filesystem/Room transaction.

Images move the operation-owned synced import part directly; the borrowed original is untouched.
Identity/attempt metadata must retain staging evidence, so a bounded sibling copy is written and
synced, then moved under the same protocol. Original parts are never swept. Interrupted copies
also remain parts. Attempt inspection validates every retained part against committed record bytes
with bounded reads, rather than requiring inode identity. Legacy hard-link aliases still compare
equal. ANY different, partial, oversized, unsafe or unreadable part blocks use; equal staging never
authorizes a second claim. Record/checksum versions and atomic attempt-directory creation are unchanged.

Death before rename leaves staging (and any attempt reservation); after rename it can leave a
complete unacknowledged final file/record. OS locks are released on process exit; the lock inode
remains. Inspection is read-only, incomplete/recorded attempts block replay, and no recovery
executor, pruning, lease release or Room success is invented. File sync plus atomic visibility
covers ordinary process interruption with retained storage, not arbitrary power loss: parent
directories are not fsynced. Backup rollback/mixed generations and growing evidence remain limits.

Debuggable builds log original storage exceptions and cause chains under FreshCheckStorage;
release builds do not. User messages remain static and typed ScanImageError values are retained.
The bridge stores the typed image error and warns that the temporary source may no longer exist,
instead of promising retained source bytes after reader/owner disposal.

The existing test-only Espresso dependency is updated from 3.5.1 to 3.7.0 because its older input
injection used InputManager.getInstance, removed on API 37. Two existing expression-bodied JUnit
methods now explicitly return Unit so the native runner can execute their suites. No runtime
dependency, test skip or API-level suppression is added.

Validation and isolated-device boundaries are recorded in [Phase 5C.1 validation](PHASE_5C1_VALIDATION.md).
The older phase sections below describe their historical implementation/validation where superseded.
Official API constraints: [Files.move](https://developer.android.com/reference/java/nio/file/Files#move(java.nio.file.Path,%20java.nio.file.Path,%20java.nio.file.CopyOption...))
and [FileLock](https://developer.android.com/reference/java/nio/channels/FileLock).


## Current scanner bridge and ownership contract

Phase 5B.2 installs the existing image/lease/publication/coordinator pipeline for local real
Camera/Gallery results in production FreshCheckRoute. It adds no second image store/provider,
registry format, lease format, journal, Room schema, backup rule or cleanup execution.

ScannerAnalysisController.retainForPersistence validates the exact completed original submission,
request and acquisition Instant. PreparedImageReaders issues a pin for the original encoded file;
owner discard waits for every pin. This does not copy a preview bitmap or change EXIF/model inputs.
The bridge keeps the pin through the structured import call, including cancellation, and closes it
in finally after import readers have stopped. Scanner reset/navigation can release its own ownership
without deleting an active reader's bytes. Existing temporary Camera/Gallery-copy cleanup remains
exact-owned and asynchronous after readers stop; borrowed Gallery provider originals are untouched.

RealScanPersistenceBridge, retained in the existing Activity ViewModel:
- checks original non-demo request/time/mode and supports standalone Before Buying and existing-food
  After Buying only; new-food details remain pending before import;
- blocks any existing/incomplete/corrupt/unavailable durable request enrollment before re-import;
- imports the original JPEG/PNG through InternalScanImageStore, compares MIME/byteCount/SHA-256
  with PreparedImageInfo and verifies the managed bytes;
- acquires a production pending lease, confirms its exact durable enrollment and Pending read-back;
- publishes through PersistentScanImagePublication and resolves the exact authoritative identity;
- copies ONLY the published URI into the immutable final submission, preserving original request,
  mode, rescanFoodId, acquisition token evidence, actual scannedAt and abstaining real analysis;
- requires existing owner acceptance, then calls the existing ManagedScanPersistenceCoordinator
  once with the same Room database as the owner;
- accepts only the coordinator's normal acknowledged exact Room confirmation and verified durable
  release as Confirmed. The bridge never releases a lease or calls a direct legacy repository save.

Known successful return metadata (image, lease and URI) is retained even on staging warnings.
Full original/final input and read-only inspection results remain in the live owner when available.
Warnings, publication/import failures, missing/changed bytes and acceptance failures never become
a database success; any acquired ownership stays pending unless the coordinator's live success path
authorizes release. No unreferenced image, old metadata, lease history or uncertain asset is deleted.

Logical Back/discard/exit/Scan Again, Nutrition/Home navigation and owner request changes cancel the
exact job. Rotation keeps it in the same owner. Cancellation waits for a structured import reader;
after any storage boundary it reports reconciliation required. An already-entered Room write or
release may have completed without acknowledgement. Never retry based only on missing Room data
or a retained image. Save stays disabled for the consumed request; a new deliberate acquisition is
not an uncertain-payload retry under another ID. Legacy externally provided submissions retain their
old compatibility callback, but local managed saves and accepted managed results cannot call it.

The UI's Inspect save evidence action is read-only. Raw reconcile(requestId) survives component
recreation when durable records survive; exact inspect additionally needs the original complete
ManagedScanSave. Neither method authorizes replay, ownership release, record repair or cleanup.
The full analysis/details cannot be recovered from an intent fingerprint alone. Before-enrollment
imports, interrupted acknowledgements, backup rollback/mixed generations, unsupported filesystem
primitives, cross-process/nonparticipating writers, power loss and growing metadata remain explicit
limitations. No filesystem/Room atomicity is claimed. Retention deletionAuthorized remains false.

The provider remains private, same-UID, read-only, grant-disabled and integrity-checking. The image
renderer can read registered content URIs when bytes/metadata remain available; device/restart
verification is still required. ProduceImage's existing EXIF orientation mismatch remains open:
stored original bytes are deliberately not re-encoded to conceal it.

Phase 5B.2 adds five JVM retained-reader cases and 26 bridge tests, plus nine real Android
preparation/provider/Room cases and five scanner UI cases. Final validation: all 546 JVM tests
passed with zero failures/skips; assembleDebug and assembleDebugAndroidTest passed (208 compiled
Android methods); lint passed with zero errors, 37 warnings and three notes. Synthetic results/images
are test fixtures, not production AI assessments. Native tests have NOT been run on Android.
See [integration contracts](INTEGRATION_CONTRACTS.md#phase-5b2-validation) for final task/count results
and [handoff](MEMBER3_BACKEND_HANDOFF.md) for the physical-device checklist and team inputs.

## Historical scope — Phases 4B.1–4B.8

This is an isolated Member 3 image persistence foundation on feature/database-reminders.
Phase 4B.1 provides app-private image storage; Phase 4B.2 provides durable pending leases.
Phase 4B.3 adds independently callable read-only Room reference tracking on top of existing scan
records. Only SELECT operations were added to ScanRecordDao; no production flow is wired to the
tracker. Phase 4B.4 adds independently callable, non-destructive retention planning and recovery
inspection. Phase 4B.5 adds durable URI identity registration, private read-only publication and an
explicit production Room reference-resolver factory. Phase 4B.6A adds an explicitly invoked backend
coordinator using accepted ViewModel persistence, exact Room read-back and confirmed lease release.
Phase 4B.6B adds durable fresh-request enrollment, exclusive attempt intent reservation and read-only
restart evidence. Phase 4B.7 adds integration verification only; it changes no production component.
Phase 4B.8 audits current source/coverage and adds the team handoff; it changes documentation only.
There is no orphan sweep, finalized-image deletion, unattended recovery release or FileProvider.
The Phase 4B.5 manifest declares a non-exported ContentProvider with URI grants disabled.
Room schema/version, backup rules, scanner, repository save/delete implementation, UI, startup,
WorkManager, ViewModel acceptance, navigation, CameraX and LiteRT remain unchanged.
Earlier sections describe historical phase boundaries. Phases 4B.5, 4B.6A and 4B.6B supersede their
statements about missing URI publication, commit inspection and in-memory-only attempt protection.
For current wiring, severity-ranked findings and the exact team sequence, use
[MEMBER3_BACKEND_HANDOFF.md](MEMBER3_BACKEND_HANDOFF.md). Design statements about restart durability
are conditional on retained evidence and supported primitives; native OS termination, reboot,
provider security and restore behavior have NOT been verified by compilation or JVM tests.

## Contracts and ownership

ScanImageStore.importImage accepts ImageImportRequest(sourceUri, requestId, isDemo).
Sources are borrowed read-only resources. The caller supplies current read access and keeps
ownership of the camera/gallery original. The store closes its input stream but never changes,
deletes, moves, or releases permissions for the original. Demo input and reserved demo- request
IDs are rejected before source access. Request IDs are opaque real IDs, not filenames or food IDs.

Success returns ManagedScanImage(id, format, byteCount, sha256). The store creates a distinct
UUID filename on each successful import, including repeated imports for the same request.
Import success means complete private image bytes; it does not mean an accepted analysis,
database commit, active lease, published URI or scheduled reminder.

The reference contains no arbitrary file path. Reopening requires the configured store boundary,
a canonical UUID, expected format/size/digest, an ordinary non-symlink file inside the exact
reserved directory, and matching SHA-256 bytes. A URI scheme never establishes ownership.
This is an application boundary, not a cryptographic capability against malicious code already
running with the app UID or another trusted app component that can write private files.

The API exposes verify and read(reference, block), with no finalized-image mutation/delete API.
The read block consumes a read-only stream on IO; the store closes it before returning.
Do not return or retain the stream, or block the main thread waiting for a suspend call.

PendingScanImageLease / PendingScanImageLeases are implemented separately by ScanImageLeaseManager
in Phase 4B.2. Import alone still issues no lease. Lease acquisition must succeed separately.
Reference-aware image retention, repository integration and abandoned-import recovery remain pending.

## Storage and URI strategy

Production uses only application filesDir/scan_images_v1, never cacheDir. Internal constructors
allow isolated test roots. The directory is reserved exclusively for this store, resolved from
the application's current files directory; callers do not supply destination names or paths.
Managed root/file symlinks and canonical path escape are rejected.

ManagedScanImage is the stable, opaque reference for reopening through the implemented store.
It is NOT itself a content:// or file:// URI and must not be passed to ProduceImage or stored
as ScanSubmission.result.imageUri. Phase 4B.5 implements ScanImageUriPublisher using
PersistentScanImagePublication; see the current contract below.

Phase 4B.5 declares the private <applicationId>.scanimages provider and /v1/<image-id> namespace.
The publisher verifies owned bytes before durably registering an app-readable URI. Android tests
now define output-provider and ProduceImage compatibility coverage in isolated test directories;
actual Android runtime execution remains outstanding. Source-provider tests still do not prove
real gallery permission persistence. See Phase 4B.5 for exact publication and resolution guarantees.

## Import algorithm

1. Validate provenance and a syntactically valid content:// or absolute local file:// source.
   HTTP, data, relative files, remote file authorities, and decoded dot-segment traversal fail.
2. Create a unique .import-*.part in the reserved persistent directory.
3. Copy using an 8 KiB buffer, counting actual bytes instead of trusting source size metadata.
   Compute SHA-256 while copying. Do not load the whole source into memory.
4. Flush/sync and close output, and close the borrowed input.
5. Check the encoded container and validate it with Android's decoder.
6. Publish a new directory entry only for the completed bytes, never replacing an existing file.
7. Clean up any remaining operation-owned temporary name (successful move already consumed it).
   Return the reference, or an explicit failure/warning.

Phase 5C.1 finalization uses the locked atomic-move protocol above. The operation-owned import
part is consumed by publication; final bytes are immutable. Existing names cause bounded fresh-UUID
retries without replacement. Unsupported atomic move or locking returns an explicit failure,
without an unsafe copy/replace fallback. File sync is not a guarantee against every power failure.

## Limits and supported formats

ScanImageConfig defaults:
- maxBytes: 20 MiB (20 * 1024 * 1024 bytes), inclusive and configurable.
- maxPixels: 100,000,000 decoded pixels.
- maxDimension: 32,768 pixels; configurable downward.

Only standalone JPEG and PNG are currently supported. MIME supplied by a provider and filename
extensions are ignored. The container must have the expected signature and terminal JPEG EOI
or PNG IEND bytes. Trailing payload after those endings is intentionally rejected.
GIF, WebP, HEIF/HEIC and other formats return UnsupportedImage; future gallery support must
handle that limitation explicitly.

Android validation checks decoded bounds, matching detected MIME, positive dimensions and
configured dimension/pixel limits, then decodes a sampled validation bitmap with dimensions
bounded to approximately 512 pixels per side. It recycles that bitmap immediately. This is
validation only: no stored byte is resized, rotated, re-encoded, normalized or replaced.
The validator is not a full image-conformance or AI-suitability assessment; fatal VM errors
such as OutOfMemoryError are not swallowed. JPEG/PNG codecs still need real-device verification.

## Errors and cancellation

ScanImageResult distinguishes success and explicit errors including invalid/demo input,
unsupported source, read permission denial, unreadable/missing source, empty input, byte limit,
unsupported/decode-limit failures, insufficient storage, filesystem/finalization failure,
unsafe paths, collisions, invalid/missing managed references and byte-integrity failures.

ENOSPC/EDQUOT cause chains are classified on Android. A best-effort free-space check does not
guarantee future capacity; write/sync errors are still caught. Tests inject disk/quota failures
rather than filling storage. No disk cleanup of unrelated files is attempted.

All production filesystem/stream work is dispatched to Dispatchers.IO. Copying, validation
and reading are wrapped with runInterruptible, with cancellation checks between chunks and
before publication. Interruptible blocking sources can stop promptly; providers/codecs that
ignore interruption may delay cancellation until their operation returns. Cancellation propagates
as CancellationException, never an apparent successful/failed UI completion.

On an ordinary failure or cancellation, the store tries to remove only its own validated
temporary path. Cleanup failure is visible:
- failure.temporaryCleanupPending for a failed import;
- success.warnings containing TemporaryCleanupPending if a complete image was published;
- a suppressed cleanup exception on cancellation/fatal failure.

A successfully published file is never deleted by this stage. Cancellation/process death after
publication but before result delivery may leave an unreferenced completed image. Process death
during import can leave a .part file. There is no startup recovery or automatic sweep yet.
A separately acquired Phase 4B.2 lease does not close the import-to-lease crash window or make Room integration atomic.

## Future Member 2 handoff

The future scanner supplies a readable real image and original request identity while source
access is valid. Prefer importing immutable bytes before inference, then assess those bytes and
create the actual timestamped submission with its final agreed display URI.
The current ViewModel's exact submission equality/acceptance rules must remain intact.
Do not silently replace imageUri after acceptance. Do not fabricate conditions or event times.

Member 2 owns camera/gallery acquisition, permission lifecycle, source decoding/orientation,
preprocessing and inference. The byte store deliberately does not correct EXIF orientation or
choose an ML crop policy. Agree whether the eventual display source is original or normalized.
Member 3 owns private asset storage and later database association/retention/recovery.

## Remaining decisions and later stages

- Abandoned-import recovery and safe coordination with the implemented durable lease journal.
- Safe reference-aware retention across ALL scan history, using the Phase 4B.3 read-only tracker
  plus future writer coordination, the Phase 4B.5 URI registry and fresh ownership checks.
- Repository save/delete coordination; Room and files cannot share one atomic transaction.
- Connect the implemented URI publisher/provider to the future scanner submission workflow.
- Missing-image reporting and legacy external URI behavior.
- Backup/restore and cloud/device-transfer policy. Existing default backup rules are unchanged;
  filesDir content may be eligible when the store is eventually used. Private storage is not
  the same as backup exclusion. Coordinate database and image restore, staging exclusions and quota.
- Device/reboot/process-death, provider, filesystem and URI-publication testing.

Do not delete photographs on Used/Discarded/food deletion while scan records retain references.
Never delete external originals. None of those future operations is wired in this phase.

## Tests and validation

JVM tests use unique temporary roots, synthetic container bytes, a fake decode port and fault
ports for source/file errors. They exercise the actual stream/hash/path/finalization behavior.
They do not execute Android codecs or touch production photographs.
Android tests use generated bitmap pixels, isolated private roots, actual BitmapFactory and
ContentResolver file sources, plus API 29+ test-only wrapped content providers.
The existing neutral instrumentation Application avoids production startup work.
Only test-owned directories/files are removed by test teardown.

Phase 4B.1 validation on November 30, 2026 used process-local JAVA_HOME=F:\android studio\jbr:

- .\gradlew.bat :app:assembleDebug — passed.
- .\gradlew.bat :app:testDebugUnitTest — passed, including all 23 new JVM tests plus existing regressions.
- .\gradlew.bat :app:assembleDebugAndroidTest — passed compilation and packaging of eight new Android tests.
- .\gradlew.bat :app:lint — passed with no errors and 34 nonfatal warnings. Two findings concern
  new code: UsableSpace (best-effort free-space check) and UseKtx (URI parsing style).
  No lint baseline/suppression or unrelated source changes were added.
- Final combined run: BUILD SUCCESSFUL in 1m 10s (85 tasks; 23 executed, 62 up-to-date).

Actual Android instrumentation was NOT RUN. Native decoder, actual Android filesystem/link
support, real provider grants, reboot/process death and managed URI publication remain unverified
on a device. There was no emulator startup, real photo access or disk cleanup.
The factory also defers filesDir resolution to IO; a JVM test verifies this lazy directory boundary.
The temporary provider tests register no manifest component and use only isolated generated images.

## Phase 4B.2 — Durable pending image leases

### Architecture and lifecycle

ScanImageLeaseManager implements the existing PendingScanImageLeases interface. Its factory
captures application context without reading directories on the caller thread. Filesystem work
and managed-image verification run on IO. Importing and acquiring are still separate calls.

- acquire(requestId, image): validate non-demo request/reference syntax, verify the complete
  owned image through ScanImageStore.verify, load/check the journal, then persist pending ownership.
- inspect(token): return a pending or released ScanImageLeaseRecord, or an explicit failure.
- pending(): return every recorded pending lease, including metadata for missing images.
- release(lease): compare token, request ID and every ManagedScanImage field against the stored
  identity. For active ownership, verify the image again, then atomically persist Released.

Inspection reads metadata; it is not proof that the photograph is still available. Pending
ownership is not silently filtered out when an image disappears. Active release fails if the
image is missing/corrupt/unverifiable, preserving its pending record. No operation deletes,
modifies or opens the borrowed original source for writing.

Acquiring the same request plus exactly the same image returns the same pending token, including
after manager recreation. Different requests can lease the same image; a request can hold
different images. Reacquiring a released pair creates a fresh token. Tokens are canonical UUIDs,
reserved across pending AND released records, with bounded collision retries.

Released identities remain as tombstones, enabling exact repeated release to succeed without
checking an image that may later be unavailable. An unknown token, mismatched identity or forged
release fails; it cannot release another lease or a later acquisition of the same pair.
There is no expiry clock, age-based release, metadata pruning or image garbage collector.

### Journal layout and format

The journal is filesDir/scan_image_leases_v1/leases.snapshot, a sibling of scan_images_v1.
It has no image bytes, source paths, Room schema or database tables.
ScanImageLeaseCodec uses a strict version 1 binary format:

1. FCLS magic, integer version and record count.
2. Records sorted by token: token, requestId, image UUID, format name, byte count, SHA-256,
   and explicit pending/released state byte. Text uses bounded-by-file modified UTF strings.
3. A SHA-256 checksum over the entire payload; no trailing bytes are accepted.

The decoder validates all fields, record counts, unique tokens and unique active request/image
pairs. Unknown versions, invalid states, malformed UTF, bad checksums and truncated/oversized
snapshots fail explicitly. There is no object deserialization or fallback to an empty list.

Limits are 10,000 total records (including tombstones) and 4 MiB encoded metadata.
Capacity failure preserves ownership. Future explicit maintenance/versioning must address
tombstone growth; this stage never drops old identities automatically.
The checksum detects accidental corruption, not malicious edits by code already running as
the application UID. The same trusted-app-private-files assumption as Phase 4B.1 applies.

### Atomicity and concurrency

All managers addressing the same canonical journal path use one process-wide coroutine Mutex.
Every operation reloads durable state under that lock; there is no stale per-manager cache.
This supports concurrent coroutines and independently recreated manager instances in ONE app
process/classloader. Mutex entries are retained per canonical path for that process lifetime.
Other processes or independent writers are NOT supported: atomic replacement alone would not
prevent lost read/modify/write updates. Add a cross-process protocol before using a remote worker.

Only acquisition initializes a never-published journal. It first builds a valid empty snapshot
in a unique sibling initialization directory, syncs it, then atomically publishes the directory.
Queries/release with no initialized journal return JournalUnavailable, not an empty ownership list.
An existing journal directory with a missing snapshot is corrupt and is never reinitialized.
Complete removal of the entire namespace cannot be distinguished by a later acquisition from
first use; no full data-loss recovery is claimed.

Updates write a unique .write-*.part, sync/close it, and atomically replace the snapshot using
Files.move(ATOMIC_MOVE, REPLACE_EXISTING). Atomic-move failure has no non-atomic overwrite fallback.
Only the replacement is the journal commit point. No partial record file is returned as success.
Unexpected entries, directories or root/snapshot/temp symlinks fail conservatively.
Token/request data is never interpolated into a filesystem path.

A valid snapshot remains authoritative if a recognized regular uncommitted .part is present.
Queries report TemporaryCleanupPending; they do not replay or automatically remove that part.
Malformed/unreadable published snapshots are never treated as empty or replaced by a temp file.
Initialization/write cleanup removes only validated, operation-owned journal staging metadata.
It never touches scan_images_v1 or source photographs.

### Failure, cancellation and restart policy

Permission, capacity, storage-full and filesystem errors use explicit ScanImageResult failures.
ENOSPC/EDQUOT classification reuses the Android helper. Fault tests do not fill actual storage.
Before a commit, failed writes preserve the old snapshot and try to remove their own temporary
metadata. Cleanup failure is reported via the existing warning/temporaryCleanupPending fields
or a suppressed cleanup exception on cancellation/fatal failure.

Cancellation propagates. Mutex waits are cancellable; blocking journal IO is interruptible with
checks before writing chunks and before atomic publication. An operation interrupted before
publication must not be reported successful. If replacement commits and cancellation/process
death prevents acknowledgement, durable state may already have changed. Inspect/retry the exact
identity: duplicate pending acquisition and repeated exact release remain idempotent.
An explicit error after an uncertain OS operation also requires inspecting durable state.

New manager instances reload the last complete snapshot, preserving pending ownership and
released identities. No automatic startup recovery, orphan scan, Room confirmation or image
deletion is implemented. Staged initialization directories or write parts can survive abrupt
process death. File sync and atomic rename are not a guarantee against every device power loss,
filesystem failure, external data deletion, or incomplete backup/restore.

The import-to-lease window remains: the process can die after image finalization but before a
lease commits. Such an image has no pending journal record. Do not implement a future collector
that assumes absence from this journal alone proves that an image may be deleted.

### Future Room integration (not implemented here)

A future adapter must preserve the actual request and accepted scan submission:

1. Import the real image, acquire and retain its exact lease identity.
2. Complete the real timestamped analysis and the existing validated UI handoff.
3. Commit the corresponding scan through Room (and food+scan atomically for new inventory).
4. Confirm that Room actually committed the intended request/image association.
5. Only then explicitly release pending ownership with the exact returned lease.

A Room save failure is not permission to pretend a commit occurred. If cancellation or process
death makes commit status uncertain, inspect Room by stable identity before releasing the lease.
If Room committed but lease release failed, pending ownership remains conservative protection;
future reconciliation must verify the committed reference before releasing it.

Room, the lease journal and image files are separate systems. This phase does not provide one
transaction across them. Future reference tracking must cover ALL scan records, including
standalone Before Buying, Used, Discarded and detached history. Repository save/delete flows,
ViewModel/ScanSubmission acceptance and the schema/DAOs were not modified.

Backup/device-transfer policy is still pending. Current configurations are unchanged; journal
metadata, tombstones, image references and image bytes must eventually be coordinated.
Do not restore a lease as proof of a live image, grant, accepted analysis or Room commit.

### Phase 4B.2 verification

ScanImageLeaseManagerTest uses real isolated image/journal files, a fake Android decoder and
fault-injected journal IO. Tests cover identities, ownership, duplicates, concurrency, corruption,
restart/recreation, cancellation, failed updates, capacity and preservation of generated images.
ScanImageLeaseManagerAndroidTest uses generated PNG images and isolated private directories
with the actual Android image verifier and journal filesystem APIs.
Only test-owned files are removed by test teardown.

Phase 4B.2 validation on November 30, 2026 used the existing Gradle configuration and
process-local JAVA_HOME=F:\android studio\jbr:

- .\gradlew.bat :app:assembleDebug — passed.
- .\gradlew.bat :app:testDebugUnitTest — passed: 146 JVM tests, including 38 new lease tests.
- .\gradlew.bat :app:assembleDebugAndroidTest — passed; eight new lease Android tests compiled
  and packaged, alongside existing instrumented tests. Runtime instrumentation was NOT RUN.
- .\gradlew.bat :app:lint — passed with zero errors and 34 nonfatal warnings; no findings
  reference the new lease files. No lint baseline or suppression was added.
- Final combined run: BUILD SUCCESSFUL in 32s (85 tasks; 20 executed, 65 up-to-date).
- git diff --check — passed. New test files were also inspected for trailing whitespace.

Fault tests cover pre-commit interruption, cancellation after a committed acquire/release,
cleanup failure reporting, old-snapshot preservation, and exact retry/inspection recovery.
The tests simulate failures in isolated metadata ports rather than filling real storage.
Actual runtime instrumentation, process termination/reboot and power-loss behavior are not
claimed from APK compilation or manager recreation tests. No emulator or disk cleanup was used.

## Phase 4B.3 — Read-only Room image reference tracking

### Architecture and current representation

This stage starts from Phase 4B.2 commit 3133176. ScanRecordEntity.imageUri remains nullable
text, written unchanged by PersistenceMappers and FoodCreationMapper. No managed UUID, format,
byte count or hash column exists in Room. FoodItemEntity, outcomes and reminders contain no
independent image field: inventory pictures come from their retained scan records.

ScanImageReferences is a separate read-only service implemented by RoomScanImageReferences.
The public constructor accepts the existing ScanRecordDao and an optional identity resolver;
there is no production wiring. Its internal source port exposes only suspend SELECT operations
for JVM tests. The tracker has no image-store, lease-manager, repository-write or file API.
It cannot delete files, release leases, change records, or confirm a Room save.

ManagedScanImage remains the existing UUID + format + byte count + SHA-256 metadata contract.
It is not a persisted renderer URI. There is still no FileProvider authority, URI publisher or
implemented production URI-to-managed-identity mapping.

### DAO queries and data flow

Only two read-only queries were added to ScanRecordDao:

- countImageReferences(reference): SELECT COUNT(*) WHERE imageUri equals the parameter using
  binary text comparison. A positive count also answers whether that exact string occurs.
- imageReferenceSnapshot(): one SELECT grouping imageUri with COUNT(*), ordered by binary text,
  wrapped in @Transaction so large Android cursor windows share one consistent read. Its
  ScanImageReferenceCount projection is not a Room entity or schema change.

Both queries read ALL scan_records, without food joins, status filters, mode filters or
active-inventory assumptions. Duplicate image strings count once per scan record, not once per
food or distinct image. The grouped query retains SQL NULL, empty, whitespace and malformed text.
It needs no schema, index, database version or migration change. Without an imageUri index,
these are full-table reads; future performance work requires measured need and separate scope.

The service offers:

- count(reference): exact raw-string count. Null/blank lookup arguments fail InvalidReference.
- inspect(reference): exact count plus mapping classification; isReferenced reflects the count.
- snapshot(): an immutable copied list of grouped values/classifications and total scan count.
  This total includes scans with no image, so null-image rows remain auditable.
- inspectManaged(image): validate metadata syntax, read one grouped snapshot, map every distinct
  non-null value once, then aggregate full-identity matches and unresolved references.

Values are never trimmed, decoded, canonicalized, deduplicated across URI aliases, or rewritten.
Nonblank malformed strings can still be counted exactly. Blank stored strings remain unresolved;
SQL NULL means no image and is not a possible managed match. Legacy records are not repaired.

### URI mapping and conservative interpretation

ScanImageReferenceResolver is the isolated, read-only policy interface for a later agreed URI
publisher/identity registry. The provided UnresolvedScanImageReferenceResolver intentionally
classifies every non-null persisted value as Unresolved. Blank stored values bypass the resolver
and remain unresolved. No URI scheme, filename, authority lookalike or embedded UUID proves
managed ownership. There is no final provider format invented by this phase.

A future trusted resolver may return:

- Managed(image): an association to complete ManagedScanImage metadata, not verified ownership.
- External: an authoritative determination that the reference is outside managed storage.
- Unresolved: unknown, malformed, unsupported, legacy or otherwise ambiguous mapping.

A resolver must be stable for one inspection and must not mutate files, leases or database rows.
It must not classify every content/file URI as external or guess a managed image from its name.
Invalid managed metadata or resolver exceptions fail the entire inspection rather than hiding
entries. Ownership, path safety, byte integrity and availability still require ScanImageStore
verification separately. A database match can remain valid even when its image bytes are missing.

Managed inspection reports matchingReferenceCount and unresolvedReferenceCount:

- Referenced: at least one exact metadata match. Unknown entries remain visible, so matching
  count may be a lower bound when the mapping is incomplete.
- Unresolved: no exact match, but at least one unresolved reference or conflicting metadata for
  the requested image UUID exists. Zero known matches does not establish that the image is unused.
- NotReferenced: no match or ambiguity in this snapshot under the supplied mapping policy.
  An empty database or null-only snapshot can produce this status.

Multiple aliases explicitly mapped to the same full identity have their counts added together.
Other managed UUIDs do not match. The same UUID with a different format, byte count or hash is
ambiguous, never silently treated as another unrelated image.

A raw count of zero means only that the exact string was absent at query time. Neither that
result nor NotReferenced is permission to delete an image or release pending ownership.

### Existing retention semantics

These behaviors follow the unchanged repository transactions and foreign-key policy:

| Event | Reference tracking result |
| --- | --- |
| New food plus initial scan | Counts the associated scan after its transaction commits. |
| Existing food rescan | Counts each new scan; repeated image references increment the count. |
| Mark Used | Retained scans continue to count despite removal from active inventory. |
| Mark Discarded | Retained scans continue to count in the same way; outcome remains distinct. |
| Explicit food deletion | SET NULL detaches foodId; imageUri and originalFoodId remain, so counts remain. |
| Standalone Before Buying | Counts normally with no food association. |
| Individual scan deletion | Removes only that record's contribution. |
| Clear scan history | Removes all scan contributions; does not authorize image deletion. |
| Several records share an image | Every record contributes, including across different foods. |
| Pending lease, no scan record | Room count can be zero; pending ownership remains untouched and protective. |

Scans may contain external or malformed values under existing contracts. This stage counts them
rather than changing acceptance behavior. No production save/delete operation was modified.

### Failure, cancellation and consistency

Suspend database calls and mapping run on Dispatchers.IO. The component does not use
allowMainThreadQueries, block the main thread, instantiate Room per call, or hold a file lock.
Cancellation propagates through source reads and mapping, including checks before returning a
result; it is not converted into zero, an empty snapshot, success, or ordinary failure.

ScanImageReferenceResult distinguishes success from InvalidReference, InvalidManagedIdentity,
Database, Mapping and InvalidSnapshot errors. Query exceptions return Database failures.
Invalid grouped counts, duplicate group keys and overflowing totals fail conservatively.
There is no fallback to an empty database on failure and no partially mapped successful snapshot.

The grouped SELECT runs in a Room transaction, preserving one consistent read even if Android
loads multiple cursor windows. Counts and rows are derived together, not by querying once per
image. It performs no data mutation, though Room serializes transaction work and a large snapshot
can delay competing transactions. Returned entries are detached from later writes and protected
against caller mutation. Separate calls may see different commits.
Resolver classification happens after the query and does not create a shared Room/filesystem
transaction or guarantee a stable external registry without the resolver's own policy.

### Pending leases and future cleanup

Reference tracking neither reads nor mutates the durable lease journal. A Room snapshot and a
lease snapshot can refer to different moments. Even fully resolved zero Room references can race
with a later database save; this read-only component does not serialize writers or close that race.

Future safe retention must coordinate ALL Room references, pending ownership, independently
verified managed identity, and concurrent imports/saves under an explicit recovery protocol.
Database query failure, unresolved mapping, corrupt/unavailable lease state, or unverifiable
ownership must block deletion. After an uncertain Room commit, stable request/image association
must be verified before any explicit lease release. Orphan cleanup, Room commit confirmation
and save/delete integration remain unimplemented.

The import-to-lease crash window and commit-before-acknowledgement windows from Phase 4B.2
remain. URI publication/registry design, backup exclusions, coordinated database/image/journal
restore, device transfer and recovery decisions remain pending. Backup configuration is unchanged.

### Phase 4B.3 verification

JVM tests use deterministic source fakes plus one isolated synthetic image/lease preservation
test. Android tests use isolated in-memory or uniquely named file-backed Room databases,
synthetic URI strings and generated PNG pixels. They cover exact counts, corrupt/unknown input,
all scan categories, terminal food/detached retention, deletion/clearing, reopen, query failures,
single-statement snapshots during transactional writes, and unchanged image/lease bytes.

Phase 4B.3 validation on November 30, 2026 used the unchanged Gradle configuration and
process-local JAVA_HOME=F:\android studio\jbr:

- .\gradlew.bat :app:assembleDebug — passed.
- .\gradlew.bat :app:testDebugUnitTest — passed, including all 29 new reference-tracking tests
  and existing regressions.
- .\gradlew.bat :app:assembleDebugAndroidTest — passed; 15 new Room/image-reference tests
  compiled and packaged alongside the existing Android tests. Runtime instrumentation was NOT RUN.
- .\gradlew.bat :app:lint — passed: zero errors and 34 nonfatal warnings. No findings reference
  the new tracker files or changed DAO; no lint baseline or suppression was added.
- Final combined run: BUILD SUCCESSFUL in 35s (85 tasks; 21 executed, 64 up-to-date).
- git diff --check — passed. New untracked files were also inspected for trailing whitespace
  and extra blank lines at EOF.

JVM results verify conservative mapping, exact count semantics through source fakes, failure and
cancellation handling, immutable snapshots, and unchanged synthetic image/source/lease bytes.
Real Room SQL, large cursor windows, transaction concurrency, retention and disk-database reopen
have compiled instrumentation coverage; they still require execution during final device testing.
Android test APK compilation is not runtime Room verification. No instrumented test, emulator,
real photograph access or disk cleanup was performed by this stage.

## Phase 4B.4 — Safe cleanup planning and recovery inspection

### Scope and architecture

This phase starts from clean HEAD 5510512 on feature/database-reminders. It adds only new,
independently callable image-layer components and tests. There is no production wiring,
automatic startup inspection, periodic job, cleanup executor, finalized-image deletion,
temporary-file deletion, journal repair, Room mutation or automatic lease release.

- ScanImageRetention defines targets, decisions, immutable observation reports, recovery
  findings and safe action recommendations.
- ScanImageRetentionCoordinator combines existing ScanImageStore.verify, a full
  ScanImageReferences.snapshot, PendingScanImageLeases.pending and filesystem observations.
- InternalScanImageRecoverySource inspects reserved directory entries without opening them as
  image content or recreating missing directories. Its factory resolves application filesDir on IO.
- ScanImageCoordinationBoundary / InProcessScanImageCoordinationBoundary define an opt-in,
  cancellable outer boundary for future shared writer coordination. Existing writers do NOT use it.

The coordinator captures one Room snapshot, one pending-lease snapshot and one inventory per
inspection, then verifies each requested managed image. Recovery additionally discovers managed
metadata from mapped Room rows and pending leases. Explicit unmanaged targets remain protected
and are never passed to the image store. Requests, URI strings, filenames and directory names
are never used as image ownership proof.

### Decision rules

Each decision retains its complete reason set, ownership result, nullable Room counts and nullable
pending ownership. A null count/lease list means the check failed; it is never substituted with zero.

| Classification | Meaning |
| --- | --- |
| Retain | Known Room references or pending leases protect the image, with no other blocking check. |
| Blocked | Mapping, ownership, filesystem, journal or database evidence is unsafe, incomplete or failed. Known positive references remain visible too. |
| Missing | The existing store reports missing managed bytes. Retain all surviving records/leases and investigate; other blocking reasons can coexist. |
| Unmanaged | Borrowed/external/unknown source is outside cleanup ownership and is never adopted or opened. |
| VerifiedCandidateForReview | The store verified owned bytes, Room has no matching/unresolved references, the valid journal has no protecting lease, and inventory has no blocking artifacts. This is consideration only, NOT evidence of abandonment. |

Every plan has deletionAuthorized=false with no setter or execution method. It remains false
even for VerifiedCandidateForReview, a forged/copied plan, or a successful reinspection.
Candidates explicitly carry InsufficientRecoveryEvidence and ProductionCoordinationRequired.
No Room zero, lease absence, timestamp, UUID, filename, URI scheme or candidate label authorizes
deletion. No age-based expiry or cleanup policy exists.

Room matching covers every scan category through the unchanged Phase 4B.3 snapshot: standalone
Before Buying, After Buying, rescans, Used/Discarded food, detached history and shared references.
Complete ManagedScanImage metadata must match. Conflicting metadata for the same UUID blocks
cleanup; pending leases for that UUID protect it even if their metadata conflicts.

Unknown/blank/legacy URI mappings block candidates. Zero known matches with unresolved rows
is labelled NoKnownRoomReference, never an absence finding. The default resolver is still unresolved.
Invalid snapshots, duplicate groups, inconsistent totals or invalid lease identities fail closed.
A missing, unreadable or corrupt journal is not an empty pending set. A valid journal with a
temporary cleanup warning is still ownership evidence, but its warning blocks candidates.

### Read-only filesystem evidence

The inventory observes filesDir/scan_images_v1, filesDir/scan_image_leases_v1 and direct sibling
.scan-image-leases-init-* entries. It does not descend into image subdirectories, journal staging
directories or unrelated application data. It lists names and observed sizes, not decoded images.

- .import-*.part is possible interrupted/active import evidence, including a possible leftover
  hard link to an already finalized image. It is never assumed abandoned or safe to remove.
- Ordinary image-directory entries are names only. Without trusted caller/Room/lease metadata,
  they produce UnidentifiedImageEntry findings rather than reconstructed ManagedScanImage values.
- .write-*.part and unpublished initialization directories produce interrupted-journal findings.
  They are never replayed, parsed as committed ownership, repaired or deleted.
- Unexpected entries, unknown image names, symlinks and unsafe paths block consideration.

Canonical containment and NOFOLLOW_LINKS metadata reject redirected roots/entries and traversal.
The application-supplied filesDir is the trusted root; callers cannot provide arbitrary inventory
destinations through the public factory. Unrelated direct app entries are only enumerated to find
initialization names, not opened or traversed. Original camera/gallery sources are never touched.

The inventory examines at most 10,000 directory entries across its direct scans by default.
Exceeding the limit returns failure rather than a partial successful inventory. Only an explicit
NoSuchFileException means absent; permission and IO errors never masquerade as empty directories.
All filesystem work runs on IO with interruptible calls and cancellation checks.

### Recovery findings and actions

recover(knownImages) is an inspection, not an automatic repair routine. It returns the full
plan, retained evidence and explicit recommendations to preserve, investigate or retry safely.

| Evidence | Finding and safe action |
| --- | --- |
| Temporary import entry | PossibleInterruptedImport; preserve it and establish writer quiescence before any later recovery. |
| Filename without trusted managed metadata | UnidentifiedImageEntry; preserve it and obtain identity evidence before store verification. |
| Pending leases after manager recreation | PendingOwnershipRecorded; retain every lease, regardless of age. |
| Pending lease referencing missing bytes | PendingImageMissing; keep ownership metadata and investigate/report the unavailable image. |
| Mapped Room reference with missing bytes | ReferencedImageMissing; keep scan history and report missing media. |
| Journal fragments/unpublished initialization | InterruptedJournalUpdate; preserve staging evidence and inspect the authoritative journal later under coordination. |
| Room/journal/filesystem failure | Explicit failed-check finding; preserve evidence, retry read-only access, never assume zero ownership. |
| Unknown URI mapping with no discoverable image | UnresolvedReferences; mapping must be resolved before image availability or absence can be assessed. |
| Room references plus pending requests | PossibleCommitBeforeLeaseRelease and RoomCommitOutcomeUnknown; verify EACH exact request/image association before a future explicit release. |
| Verified finalized image with no Room match and no known pending lease | PossibleImportToLeaseGap / InsufficientRecoveryEvidence; preserve it rather than assume abandonment. |
| Journal unavailable around a finalized import | Pending status is unknown; the possible import-to-lease window remains a finding, not proof that a lease never existed. |

A shared image count does not prove that a particular pending request committed. No exact
request-level commit confirmation adapter is implemented here. A completed image absent from
both Room and pending ownership can represent an interrupted import, unfinished submission,
uncertain save, restored data or other incomplete recovery state. Inspection cannot decide which.

Original managed metadata is not recoverable merely by hashing a file or parsing its name.
No durable image catalogue, operation-intent log or automatic abandoned-import recovery was added.

### Concurrency and stale plans

The default local boundary serializes only inspectors sharing that coordinator. Supplying the
same InProcessScanImageCoordinationBoundary to several coordinators serializes their participating
calls. It is single-process, object-scoped and non-reentrant; it is not a cross-process lock.

Existing imports, lease operations, repository saves, scan deletion and history clearing DO NOT
participate. They can change state before, between or after any read or verification. Room, lease
journal and directory observations are separate snapshots; there is no joint atomic view.
A plan timestamp and inspection UUID are audit labels, not a validity period or permission token.

reinspect(previous) rereads all boundaries and returns a new inspection ID linked by revalidationOf.
It does not trust previous counts or upgrade a plan into an execution capability. A new reference
or lease can appear immediately after that reinspection too. Cancellation propagates through IO,
Room/lease reads, verification and mutex waits without an acknowledged successful plan.
Read failures remain visible, and no partial failure is interpreted as permission to delete.

### Future destructive cleanup prerequisites (not implemented)

Before any destructive cleanup may be enabled, the next design must establish and test:

1. One shared coordination protocol used by imports, lease acquire/release, Room save/commit
   confirmation, scan deletion, history clearing, recovery inspection AND cleanup execution.
   Cover all app entry points and processes; a private coordinator mutex alone is insufficient.
2. A consistent lock order: outer shared boundary before Room transactions/lease-manager locks.
   Avoid nested coordinator calls or acquiring the outer boundary while holding an inner lock.
3. Durable request/image operation evidence and restart reconciliation, including import-to-lease,
   uncertain Room commit, commit-before-lease-release and interrupted cleanup windows.
4. An agreed URI publisher/identity registry, authoritative mapping and verified managed ownership.
   Resolve legacy/unknown references conservatively; default unresolved mapping must block cleanup.
5. Fresh full Room references, all pending ownership and byte/path verification under the same
   writer exclusion immediately before any future action; stale plans must never be executable.
6. Non-destructive failure handling, exact-request commit proof before lease release, preservation
   of shared/detached/terminal scan images, and coordinated backup/restore recovery policy.

None of these requirements is claimed complete by this phase. There is deliberately no deletion
port hidden behind a feature flag, no temporary cleanup action, and no implicit lease repair.

### Future repository and Member 2 handoff

Repository integration must eventually participate in the shared protocol, preserve scan-history
retention and confirm the intended stable request/image association after Room commit. It must
not infer that a save failed solely from cancellation or a missing acknowledgement. Failed lease
release after a real commit should remain conservative protection until exact reconciliation.

Member 2 must supply real, readable source access while valid, preserve requestId/mode/rescanFoodId
and actual scan timestamps, and coordinate immutable import, pending acquisition, inference and
accepted submission handoff. Do not rewrite accepted imageUri values, fabricate production results,
or treat scanner samples as real data. Camera/gallery/inference and UI integration remain untouched.

URI publication, FileProvider authority, backup exclusions and coordinated transfer/restore of
Room, managed images and lease metadata remain pending. This phase changes none of those policies.

### Phase 4B.4 verification

JVM tests cover typed retention decisions, shared references/leases, invalid evidence, failure,
cancellation, stale plans and participating/nonparticipating concurrency. Real isolated filesystem
tests use synthetic JPEG bytes and a fake Android decoder to exercise inventory faults, bounded
listing, cancellation, journal recreation/corruption, hard-link staging evidence, missing images
and byte-for-byte preservation. Symlink-attribute rejection is fault-tested on JVM.

Android tests use isolated Room databases, generated PNG images, native symlinks and synthetic
URI mapping. They define coverage for all scan categories, Used/Discarded and detached history,
pending requests, stale plans, missing images, unresolved mapping, corrupt journal/staging and
preservation of database records, images, originals and lease state.

Phase 4B.4 validation on November 30, 2026 used the unchanged Gradle configuration and
process-local JAVA_HOME=F:\android studio\jbr:

- .\gradlew.bat :app:assembleDebug — passed.
- .\gradlew.bat :app:testDebugUnitTest — passed, including all 46 new JVM tests (32 coordinator
  tests and 14 filesystem/recovery tests) and existing regressions. No new test is ignored.
- .\gradlew.bat :app:assembleDebugAndroidTest — passed; seven new Android tests compiled and
  packaged alongside existing instrumentation. They were NOT executed.
- .\gradlew.bat :app:lint — passed: zero errors and 34 nonfatal warnings. No findings reference
  the new retention/recovery files; no lint baseline or suppression was added.
- Final combined run: BUILD SUCCESSFUL in 33s (85 tasks; 20 executed, 65 up-to-date).
- git diff --check — passed; new untracked sources/tests were also inspected for whitespace.

Android instrumentation is NOT RUN; APK compilation is not device/runtime verification.
Native Android symlinks/codecs and Room retention/concurrency still require final device testing.
No emulator was started, no real photograph was accessed, and no disk cleanup was performed.

## Phase 4B.5 — Durable identity, private URI publication and production resolution

### Public entry points and lifecycle

PersistentScanImagePublication.create(applicationContext) implements both ScanImageUriPublisher
and ScanImageReferenceResolver. Construction is lazy: filesDir access and all registry/store IO
occur on Dispatchers.IO. No startup job, scanner callback, Room mutation or lease operation is added.

- publish(image) first verifies owned bytes with ScanImageStore.verify, then durably registers
  the exact metadata and returns content://<applicationId>.scanimages/v1/<image-id>.
- resolve(reference) accepts only an exact canonical reference backed by its committed record.
  It returns Managed with the original ID, format, byteCount and SHA-256. It never reconstructs
  metadata from the URI or filename, probes external providers, or returns External.
- Unknown, legacy, malformed, differently encoded, queried, fragmented, alternate-authority and
  unregistered references remain Unresolved. Existing Room URI text is never rewritten.
- Corrupt/unreadable/unsupported records throw a mapping error through the existing Room adapter,
  rather than producing a successful empty reference count. Cancellation propagates.
- Resolution is metadata association, not proof of current bytes. A missing or changed image
  retains its authoritative association, protecting history; publication and provider reads fail.
- RoomScanImageReferences.create(context, scanRecordDao) explicitly selects this production
  resolver. The context-free constructor keeps its conservative unresolved default.
  No existing app flow is silently switched to a new resolver.

The provider reloads registry state on each access; URI readability does not depend on an
Activity, ViewModel, singleton map or persisted external URI grant. Recreating graph/provider
objects simulates restart in instrumentation; actual OS process-kill/reboot testing remains
a separate device-validation task.

### Append-only identity registry

ScanImageIdentityRegistry reserves filesDir/scan_image_identities_v1. Each image ID has one
immutable <id>.identity record containing magic, format version, exact URI and all ManagedScanImage
metadata, followed by a SHA-256 checksum. Reads are bounded to 2048 bytes, reject trailing data,
invalid metadata, mismatched URI/ID/authority and unsupported versions. The checksum detects
accidental corruption; it is not authentication against malicious code already running as the app.

Registration writes a unique .register-*.part, syncs and closes it, then publishes a bounded synced
sibling copy using the Phase 5C.1 locked atomic-move protocol. The original stage remains.
Duplicate exact publications reuse the original URI without writing. Conflicting metadata for an
existing ID is rejected without overwrite; a losing writer accepts only an exact existing match.

All staging metadata is intentionally preserved, including successful and interrupted attempts.
This phase deletes no registry record or staging file. Staging is never parsed as a registration,
replayed, repaired or used to infer ownership. A retry after pre-commit failure may publish from
a fresh staging entry. A retry after an uncertain commit reloads and confirms the exact record.
Failure/cancellation can leave registered metadata without acknowledgement; it does not authorize
discarding the image or releasing its lease. Staging/record growth needs a later coordinated policy.

The root and selected child paths reject symlinks and canonical escapes; only an explicit
NoSuchFileException means absent. Unreadable storage is not an empty registry. Publication
serialization additionally uses the Phase 5C.1 OS publication lock, not a shared cleanup lock.
Unsupported locking/atomic move fails without an unsafe fallback. File sync plus publication covers ordinary process
termination, not every sudden power failure or storage/backup inconsistency.

### Private provider and renderer compatibility

ManagedScanImageProvider is declared under <applicationId>.scanimages with exported=false and
grantUriPermissions=false. There are no grant patterns, custom sharing permissions, exposed
filesystem paths, directory listings or broad FileProvider roots. Every implemented entry point
checks the Binder caller UID; this provider is strictly same-UID, not an external sharing API.
Insert/update/delete and every open mode except exactly r are rejected.

Opening requires an authoritative record and successful current store verification. The provider
streams through a reliable read-only pipe using ScanImageStore.read, which verifies again.
At most two pipes are active; excess opens fail for retry rather than accumulating unbounded
descriptors. Cancellation signals and closed readers stop copying. Stream failures are reported
through the reliable pipe. Metadata queries expose only generated display name and recorded size;
they are not availability assertions.

ProduceImage already opens content URIs and downsamples on IO, so its UI/code remains unchanged.
Its two decode passes reopen and verify independently. Missing/corrupt media retains the existing
illustration fallback. Concurrent mutation by trusted same-UID code is outside an immutable store's
guarantee; future deletion/repair must join a shared coordination protocol before being enabled.

### Compatibility, backup and team handoff

No Room schema/version change, migration, dependency, existing-row rewrite, external-source
permission change, image deletion, lease release or cleanup executor is introduced.
ScanImageRetentionPlan.deletionAuthorized remains false. The Phase 4B.4 inspector does not
enumerate this new identity directory, and a valid identity does not prove a Room commit or abandonment.

Backup/extraction configuration is unchanged. Identity records and retained staging under filesDir
may be eligible under existing backup rules, alongside images and Room data. Restore may omit,
truncate or restore different generations of these resources; package/authority changes can also
leave old references unresolved. Missing records remain unresolved; corrupt records fail closed;
missing bytes retain metadata but cannot be read. Do not reconstruct, delete or silently republish
legacy identities after restore. Coordinated backup quotas/exclusions, restore reconciliation,
power-loss durability and staging compaction remain future work.

Member 2 must import real readable bytes, acquire ownership separately, publish the final display
URI before submitting the immutable accepted analysis, and preserve requestId/mode/rescanFoodId
and actual event time. This phase does not connect capture, gallery, EXIF normalization or inference.
Member 1's creation form and result navigation remain separate. Room commit confirmation,
import-to-lease recovery, commit-before-release reconciliation and shared writer exclusion remain
required before any automatic cleanup can be considered.

### Phase 4B.5 validation

Validation on November 30, 2026 used process-local JAVA_HOME=F:\android studio\jbr and
the unchanged Gradle/dependency configuration:

- :app:assembleDebug — passed.
- :app:testDebugUnitTest — passed, including 24 new publication/registry tests and the existing
  221-test JVM suite. Coverage includes exact metadata, recreation, duplicates and competing
  writers, conflicting identity, unknown/legacy/aliased references, missing/changed bytes,
  corrupt/truncated/oversized/versioned records, path rejection, read/permission/quota/write/link
  failures, interrupted writes, canceled resolution and uncertain post-commit reconciliation.
- :app:assembleDebugAndroidTest — passed compilation and packaging of 11 new Android tests.
  These cover generated PNG provider reads and decoding, recreated publication/provider objects,
  the unchanged ProduceImage renderer, missing/changed bytes, unknown/corrupt registrations,
  write/alias/traversal denial, native root/record symlinks, manifest privacy, cancellation, and
  real isolated Room duplicate counts plus unresolved legacy references.
- :app:lintDebug — passed with zero errors and 34 nonfatal warnings; no finding references
  the new publication/registry/provider/test files. No baseline or suppression was added.
- The complete implementation run passed in 56 seconds (85 tasks, 23 executed). After adding
  native-path and visible-renderer assertions, the final combined run also passed; unchanged
  application/JVM outputs were up-to-date while the Android tests and lint were rebuilt.
- git diff --check — passed. New untracked Kotlin files were separately inspected for trailing
  whitespace and conflict markers.

Android instrumentation runtime execution is NOT RUN. No emulator was started, no disk cleanup
was performed, and no real photograph or production database was used by tests. Object recreation
is not proof of OS process-kill/reboot behavior; codecs, native publication, provider transport,
renderer and Room behavior still need device execution. No actual external-app access test was
run; manifest privacy, same-UID enforcement and disabled grants define the boundary.

## Phase 4B.6A — Managed image and accepted Room persistence coordination

### Explicit backend API and prerequisites

ManagedScanPersistenceCoordinator.create(context, owner, database) creates an isolated backend
adapter. The database MUST be the same instance backing owner's RoomFreshCheckRepository.
Construction adds no startup job, UI callback, scanner/demo wiring, image import or inference.

save(ManagedScanSave(submission, image, lease, newFood)) takes already imported bytes, an existing
durable pending lease and an already published URI in the EXACT previously accepted submission.
newFood is supplied only for new After Buying creation. No request ID, mode, rescanFoodId, actual
scannedAt, imageUri, result or user food detail is generated, changed or inferred by coordination.
Call the existing owner's onScanRequest/acceptAnalysis flow first. This coordinator never accepts
analysis on the caller's behalf.

The public factory's mutation adapter calls ONLY FreshCheckViewModel.saveScan or
createFoodFromScan. Their current accepted-payload equality, stale/closed/consumed request checks,
loading state, validation, serialized commands, Room transactions and existing reminder
reconciliation remain intact. There is no public callback that can substitute a direct repository
write and bypass acceptance.

Supported paths:
- standalone Before Buying -> existing saveScan transaction, no food row;
- existing-food rescan -> existing addScanToFood path, preserving its stable food ID;
- new After Buying -> existing atomic food plus initial scan path with explicit FoodCreationDetails.

### Verification, confirmation and release

1. Reject demo/invalid input, missing/future/out-of-range actual event times, a mismatched lease
   request or image, and the wrong new-food input shape before any mutation.
2. Read the authoritative registry and require the exact ManagedScanImage metadata for the
   supplied URI. Verify current owned bytes. Inspect the exact lease token and all identity fields;
   it must be Pending. Missing, corrupt or warning-bearing evidence blocks a save.
3. Inspect Room by its unique requestId. Existing, conflicting or unavailable evidence blocks
   mutation replay. Repeated attempted requests are blocked within this coordinator instance.
4. Idempotently confirm publication using the existing publisher; the returned URI must equal
   the accepted submission's original URI. Never silently replace it.
5. Invoke the existing accepted-analysis ViewModel persistence path once.
6. Require its confirmed transaction acknowledgement AND fresh exact Room evidence, verified
   bytes, authoritative URI mapping and the same pending lease. For new-food creation, also
   require that returned IDs match the read-back IDs.
7. Only then call the existing lease release operation, which updates retained ownership metadata,
   not image data. Re-read the exact Released record before returning normal success.

Results:
- Confirmed(receipt): acknowledged persistence, exact Room record observed, release succeeded
  and the durable Released state was re-read.
- Rejected(message): this invocation attempted neither database mutation nor lease release.
- ReconciliationRequired(message, databaseAcknowledged, inspection): some boundary is uncertain,
  conflicting or already attempted. This is not normal save completion and never triggers retry.
  databaseAcknowledged reports only the ViewModel response, not independent durable release.
- Cancellation propagates. After entering the mutation boundary, ManagedScanSaveCancelled adds
  request identity/reconciliation context; a canceled parent Job may expose its own cancellation
  cause instead. No canceled invocation reports normal success or initiates compensation.

A failed or canceled release may already have durably marked the lease Released. Do not claim
that every failed acknowledgement guarantees Pending state; use read-only inspection. No code
deletes or reacquires a lease, image, identity, staging artifact, scan, food or external source.

### Exact Room inspection and read-only recovery

ScanRecordDao.findByRequestId adds one parameterized SELECT using the existing unique request
index. RoomScanCommitInspector reads the scan and linked food in one read-only Room transaction.
No Room schema/version change, migration, extra table, upsert or replacement is introduced.

Confirmation compares ALL persisted scan snapshot fields, not just a request ID, image URI,
reference count or active-inventory projection. It preserves the original submitted timestamp
and compares only at the existing database's epoch-millisecond precision. Display-only timestamp
labels are not persisted and cannot be reconstructed as evidence.

For a new After Buying operation, the current linked food must also match the supplied explicit
details. Missing/detached food, edited details or conflicting associations are not silently accepted.
Used/Discarded status alone does not erase an otherwise exact retained record; no active-food
filter is used for commit discovery.

coordinator.inspect(input) is read-only: it checks registry, bytes, lease and exact Room evidence.
It never republishes, saves, retries, releases, repairs or deletes. It is safe to call on a recreated
coordinator after a lost response. Existing exact rows remain observations, not authority to
replay a mutation or automatically release a pending lease.

### Scope and unresolved crash windows

This is NOT one atomic filesystem/Room transaction and NOT the future global cleanup protocol.
The local coordinator mutex serializes only its own invocations. Existing imports, publication,
other coordinators, lease callers, direct repository writes and history/deletion paths do not all
share it. A Room confirmation is a point-in-time read, not writer exclusion through lease release.
Concurrent later history changes remain possible; cleanup is still disabled and image bytes remain.
Registry, image, lease and Room checks are separate observations, not one jointly atomic snapshot.

The in-memory attempted-request set is deliberately NOT described as durable intent logging.
It prevents automatic replay within one instance after an uncertain mutation, even if its current
Room row is absent. Across process death, version 1 has no accepted-submission/operation ledger.
A missing row can mean never committed, deleted/cleared history, restored data or another
incomplete state. The pending lease records requestId/image only, not the full accepted payload,
food details or mode. Those inputs cannot be recovered or invented from a lease alone.

Import-to-lease, uncertain Room acknowledgement, commit-before-release and release-before-response
windows remain. If full intended input is unavailable after restart, or current food/history was
edited/deleted, reconciliation may be unresolvable under these contracts: retain evidence and
report the gap. Never infer rollback or abandonment from NotFound, timestamps or reference counts.
No automatic restart release, mutation retry, image deletion or orphan sweep is implemented.
ScanImageRetentionPlan.deletionAuthorized remains false; backup/restore settings are unchanged.

Member 2 still owns real acquisition, inference, event timing and the original immutable request/
submission handoff. Member 1 still owns creation-form input and result navigation. Neither branch,
UI, CameraX, LiteRT nor reminder scheduling is changed by this phase.

### Phase 4B.6A validation

Validation on November 30, 2026:

- :app:assembleDebug — passed.
- :app:testDebugUnitTest — passed: 290 tests, zero failures, zero skipped (245 existing + 45 new).
  New coverage includes 31 coordinator tests, eight exact Room-inspection tests using synthetic
  read ports, and six tests through the REAL accepted-analysis ViewModel with an isolated fake
  repository. Cases cover all three save paths, payload/identity/lease mismatch, demo rejection,
  invalid timestamps/details, duplicates, canceled preparation/mutation/release, stale or absent
  acceptance, loading, publication/verification failures, Room errors/conflicts, lost acknowledgements,
  release failures/warnings, uncertain durable release, and read-only recovery.
- :app:assembleDebugAndroidTest — passed compilation/packaging of 11 new instrumented tests.
  They use generated PNGs, isolated filesDir/in-memory Room and the real ViewModel/repository:
  standalone, rescan, creation, unaccepted/mismatched inputs, commit-then-lost-response, failed
  release, canceled acknowledgement after real commit, missing images, closed Room and duplicates.
  Recovery assertions check byte-for-byte preservation of synthetic files.
- :app:lintDebug — passed: zero errors and 34 nonfatal warnings; no lint finding references
  the new coordination/inspection/model/fixture/test files. No suppression or baseline was added.
- git diff --check — passed; new untracked files were also inspected for whitespace/conflict markers.

The initial JVM run had one test assertion failure: cancellation of a Deferred can expose its
parent JobCancellationException rather than the inner context wrapper. The assertion was corrected
to require CancellationException and verify no release/replay. The corrected full suite passed.
One shell-tool response timed out; no shell session remained active. Final validation through
Android Studio's Gradle tool completed successfully with all four requested tasks, and the
generated JVM report independently records 290 passed, zero skipped and zero failed.

Android instrumentation runtime execution is NOT RUN. Compilation is not proof of native Room,
filesystem, provider, process-kill or reboot behavior. No emulator was started, no disk cleanup
was performed, and tests used no real photograph or production database. Room v1 schema and
backup/restore configuration remain unchanged.

## Phase 4B.6B — Crash/restart evidence and duplicate prevention

### Verified baseline and boundary

Implementation began on clean, committed feature/database-reminders HEAD 22903fc, matching its
tracked origin branch (zero ahead/behind). No Phase 4B.6A or unrelated uncommitted changes existed.

The Phase 4B.6A attempted-request set was local memory: recreation lost it, and a missing Room
row could not distinguish no write from cleared/deleted/restored history. It is now removed.
The existing ViewModel accepted-analysis checks, Room unique requestId index, exact read-back,
ordinary acknowledged-save release path and reminder behavior remain unchanged.

### Fresh-request enrollment closes the legacy-adoption gap

ScanImageLeaseManager.create installs a durable enrollment hook. It runs only when the retained
lease snapshot has NO record for that requestId, including Released records. After verifying the
image and allocating a token, it publishes exact requestId/token/image enrollment BEFORE committing
the pending lease. Both acknowledgements must succeed before a fresh acquire returns success.

Existing Pending leases are returned idempotently without retroactive enrollment or repair.
A new token for an already known request is not enrolled. Old Phase 4B.6A leases therefore remain
inspectable but cannot enter the new coordinator save path merely because a Room row is absent.
No legacy image, lease, row or registry value is rewritten to manufacture eligibility.

An interrupted enrollment or lease commit can conservatively strand a request. The existing lease
API never repairs enrollment on a duplicate acquire. A conflicting token, incomplete enrollment
or recorded attempt prevents new enrollment; preserve evidence and report the gap.
Internal fault-test constructors can omit the hook, representing legacy/nonparticipating callers.
Their leases are ineligible for coordinator saves unless genuine enrollment already exists.

### Append-only durable journal and full-input fingerprint

DurableScanAttemptJournal reserves filesDir/scan_save_attempts_v1. Each request is routed to a
SHA-256 key of its validated ASCII requestId; the directory name is routing, not ownership proof.
Decoded records must contain the exact original requestId and consistent lease identity.

The layout is:
- <request-key>/lease.record: exact requestId, lease token and ManagedScanImage metadata.
- <request-key>/attempt/: atomic, exclusive reservation before any accepted ViewModel mutation.
- <request-key>/attempt/intent.record: original ScanRequest, exact event seconds/nanoseconds,
  full lease/image identity, exact imageUri, creation-path flag and full proposed-input fingerprint.
- .lease-*.part / .intent-*.part: preserved staging metadata; never replayed or swept.

Records include magic, version, record kind and SHA-256 checksum. They are bounded to 64 KiB;
strings are bounded to 16,384 UTF-16 code units; fingerprint input is bounded to 128 KiB; each
selected directory traversal is bounded to 64 entries. Total retained request storage is not
automatically pruned or globally capped; actual storage errors block further mutation.

The fingerprint covers every current ScanRequest, ScanSubmission/AnalysisResult, guidance,
ManagedScanImage, lease and explicit FoodCreationDetails field, including nullable values, enum
names, floating-point bits, display labels and sub-millisecond event time. UTF-16 code-unit encoding
preserves unpaired surrogate distinctions rather than silently replacing invalid UTF-8 input.
Only the fingerprint and identity descriptor are retained: real analysis, guidance and user food
details cannot be reconstructed from this evidence. A future input-format change needs an explicit
codec version decision, not silent reinterpretation.

Publishing writes a fresh bounded part, syncs/closes it, then uses the Phase 5C.1 retained-copy
publication protocol. All original parts remain. If a committed record exists, every surviving
part must contain exactly its bytes (legacy hard-link aliases also pass); contradictory,
partial or unreadable staging blocks use. Unknown files, unsafe paths,
symlinks, malformed/truncated/oversized records, unsupported versions, contradictory identity or
invalid checksums fail closed. Missing enrolled/attempt records are Incomplete, not empty success.
No record, reservation, staging file or existing evidence is overwritten, deleted or repaired.

### Exclusive attempt before mutation

After existing validation, exact image/URI/lease checks, fresh Room inspection and idempotent
URI publication, the coordinator requires matching Ready enrollment. It then atomically creates
the request's attempt directory. Only the creator that durably publishes and re-reads its matching
intent receives a Granted claim and may call the EXISTING ViewModel save method once.

Every other coordinator instance sees Recorded/Incomplete/conflicting/unavailable evidence and
returns ReconciliationRequired without replay. Equal intent is not permission to retry. A failed,
unacknowledged or canceled write permanently retains the reservation, even if Room is currently
empty. A crash between reservation and actual mutation can therefore block a request that never
wrote anything; this is intentional conservative duplicate prevention, not a recovery failure to hide.

Atomic directory creation coordinates participating claimers sharing the same retained filesystem
namespace across objects/processes. It is NOT global writer exclusion. The existing lease journal
still supports one process; other repository callers, imports, history edits and direct lease
operations do not all join this protocol. Nonparticipating/legacy writes are not retroactively
protected by the new journal.

The descriptor is proposed-input evidence, NOT proof of ViewModel acceptance, mutation execution,
Room commit, rollback, abandonment or safe lease release. It is never used to call acceptAnalysis.
Normal success still requires the unchanged accepted-analysis ViewModel acknowledgement, exact
Room evidence, verified ownership and a durably re-read release. No mutation or uncertain release
is retried or completed automatically after restart.

### Read-only restart inspection

inspect(fullOriginalInput) now includes requestId and durable attempt evidence, detects a conflicting
full fingerprint, and keeps existing exact Room comparison. Recorded intent plus NotFound is
explicitly uncertain, never rollback.

reconcile(requestId) requires no fabricated AnalysisResult or FoodCreationDetails. It reports:
- NotEnrolled, Ready, Recorded, Incomplete, Corrupt or Unavailable attempt evidence;
- the current raw Room scan and linked food from one read-only transaction, or explicit absence/failure;
- available exact lease identity and Pending/Released state;
- current managed byte verification;
- authoritative URI resolution when a complete intent supplies the actual registered URI;
- explicit missing original input, missing linked food, known identity/mode/time/URI/association
  contradictions, unavailable stores and released-without-attempt inconsistencies.

No URI is guessed from a lease or filename. Partial evidence leaves unavailable fields null with
reasons. Raw Room rows alone are observations, not exact full-input commit confirmation.
Registry, image, lease, journal and Room observations are independent, not one atomic snapshot.
These helpers do not initialize journals, publish, accept, retry, release, repair or delete.

### Interruption windows

| Interruption | Retained evidence and safe behavior |
| --- | --- |
| Image import before lease acquisition | Image/staging may exist without request enrollment; no abandoned-image inference or cleanup. |
| Enrollment before pending lease commit | Ready or incomplete enrollment may exist without a durable lease; lease inspection blocks save, and a contradictory token cannot adopt it. |
| Lease before URI publication | Ready enrollment plus Pending ownership can be inspected; no final URI or analysis is invented. |
| URI publication before accepted analysis | Publication is independent; the ViewModel still rejects unaccepted input. No acceptance is reconstructed. |
| Accepted analysis before attempt reservation | Acceptance remains volatile; original result/details must be supplied through the existing owner flow, never regenerated from a lease. |
| Reservation/intent before Room mutation | Incomplete or Recorded intent blocks every subsequent save, even if no Room write occurred. |
| Room commit before acknowledgement | Intent persists; exact Room evidence may exist with Pending ownership. No replay or automatic release. |
| Room commit before lease release | Same retained intent/Room evidence; normal live release requires the original acknowledged path. Restart helper is read-only. |
| Lease release before acknowledgement | Intent persists; lease may already be Released. Report actual durable state; do not reacquire or repeat release. |
| Process termination/recreation | Recreated objects reload evidence; request-only inspection never reconstructs full analysis, and a recorded/reserved attempt cannot be replayed while evidence survives. |

### Durability and unresolved limits

The guarantee covers ordinary process death/recreation with retained, readable evidence and supported
filesystem primitives. File sync and exclusive publication are not a claim of survival through
every power loss, filesystem failure, malicious same-UID mutation or externally rolled-back data.
No filesystem operation and Room transaction form one atomic commit.

Missing enrollment blocks legacy adoption. An incomplete surviving reservation blocks retry.
However, externally removing an entire attempt directory or restoring an older consistent-looking
Ready state cannot be distinguished from never having claimed it. Coordinated backup/restore and
external rollback detection remain unresolved. Existing backup rules are unchanged; attempt files,
identity/image data, lease snapshots and Room data may restore different generations or exceed quotas.
Do not claim safety across arbitrary loss/rollback of all relevant evidence.

Full accepted analysis and user food details are not durably recoverable from the fingerprint.
Edited/detached/deleted history can make exact reconciliation impossible. There is no automatic
migration/adoption, attempt reset, recovery executor, ownership expiry or cleanup. Retention
deletionAuthorized remains false. Persistent evidence grows and can exhaust storage; failure
must remain explicit rather than causing pruning.

Member 2 must use the production lease factory for a NEW request, publish the final URI, and retain/
supply the original request, result and event time through accepted-analysis validation. Member 1
must provide explicit new-food details for creation. No UI, camera/gallery, AI, demo wiring,
reminder scheduling, Room v1 schema or backup configuration changes are introduced.

### Phase 4B.6B validation

Final verification on November 30, 2026 used Android Studio's Gradle tool with:
:app:assembleDebug :app:testDebugUnitTest :app:assembleDebugAndroidTest :app:lintDebug

- :app:assembleDebug — passed.
- :app:testDebugUnitTest — 338 passed, zero skipped, zero failed. The 290-test baseline remains;
  48 new tests cover 29 real-file journal/codec cases, 15 recreated-coordinator/recovery cases,
  and four production enrollment-hook cases using isolated lease/attempt journals.
- :app:assembleDebugAndroidTest — passed compilation and packaging. Six new cases extend the
  coordination suite to 17 tests; 106 instrumentation test methods compile across the project.
  New cases cover factory enrollment/recreation, non-adoption of legacy leases, absent Room after
  an uncertain attempt, concurrent coordinators, cancellation after reservation and native symlinks.
- :app:lintDebug — zero errors, 31 warnings and three notes (34 pre-existing nonfatal findings).
  No finding references the changed/new journal, coordinator, lease manager, inspector or tests.
  The initial run exposed a real indentation error in the enrollment hook; it was fixed directly.
  No suppression, lint baseline, dependency, schema or configuration change was used.
- git diff --check — passed. New untracked source/test files were separately inspected for
  trailing whitespace and conflict markers.

All final requested Gradle tasks completed successfully. Tests use synthetic results/metadata,
generated PNGs and isolated test-owned directories/Room databases only. Failure tests inject
quota/IO/cancellation errors rather than exhausting storage or modifying production data.

Android instrumentation execution is NOT RUN. Compilation is not native Android runtime,
process-kill, reboot, power-loss or backup/restore verification. JVM tests recreate independent
journal/coordinator instances and exercise real private filesystem reservations; they do not
claim an actual Android OS process was killed. No emulator was started or disk cleanup performed.
Existing Room version 1 schema, registry/lease formats and backup rules remain unchanged.

## Phase 4B.7 — Database, managed image and recovery integration verification

### Baseline and coverage audit

Work started on clean feature/database-reminders HEAD b1d89a6, matching its tracked origin
(zero ahead/behind). The Phase 4B.6B baseline contains 338 JVM tests and 106 instrumentation
methods; historical APK compilation is not treated as native runtime verification.

| Area | Existing coverage retained | Phase 4B.7 gap filled |
| --- | --- | --- |
| Before Buying, creation and rescan | 17 combined coordinator instrumentation cases already exercise all three routes, accepted input, duplicates, uncertainty, legacy leases and recreation. | Strengthen the existing three success cases with independent assertions for requestId, mode, food/original association, event time at Room precision, URI, condition and confidence. |
| Room unique index / atomic creation | FoodCreationDatabaseTest and FreshCheckDatabaseTest already cover unique requests, rollback, foreign keys and history/outcome retention with real Room fixtures. | Check uniqueness after a full managed save and trigger initial-scan rollback through the full accepted creation/coordinator path, retaining image/intent/lease evidence. |
| Lease release ordering | Coordinator JVM ports and Android final-state assertions exist. | Intercept actual release and require acknowledged repository creation plus exact real Room read-back while the real lease is still Pending. |
| Metadata failures | Store/lease/publication/attempt tests separately cover codecs, corruption, partial writes and cancellation; coordinator tests use synthetic ports. | Combine real private storage, identity/lease/attempt journals and ViewModel coordination on JVM; add corresponding native Room/decoder graph failure assertions. |
| Retention compatibility | Existing native retention tests use synthetic URI-to-image mappings and test Used/Discarded/detached history. | Use the production registered-URI resolver after coordinated creation, persisted reminder definition and Used outcome; verify referenced and unsaved-pending assets are retained and deletion remains unauthorized. |

No existing component, permission, database schema, dependency, test infrastructure, reminder policy
or backup configuration was changed. No production bug was exposed by the executed JVM checks;
no production fix was introduced speculatively. Existing focused cases were retained rather than
copying their whole matrices into another suite.

### Added JVM integration cases

ManagedImageFilesIntegrationTest adds six executable JVM cases:

- acceptedSaveCrossesAllRealFileComponentsAndSurvivesTheirRecreation;
- realLeaseJournalCorruptionBlocksTheWriterAndPreservesAllFailureEvidence;
- realIdentityCorruptionDoesNotBecomeUnknownOwnershipOrASave;
- realPartialIntentWriteStrandsTheRequestWithoutTouchingOtherAssets;
- lostResponseWithRealJournalsCannotReplayThroughAFreshAcceptedOwner;
- anotherValidPublishedImageCannotReplaceTheAcceptedLeaseIdentity.

These use the real InternalScanImageStore, ScanImageLeaseManager, PersistentScanImagePublication,
identity/lease/attempt journal files, ManagedScanPersistenceCoordinator and ViewModel acceptance
adapter. File sources and hash verification are real, and each test has an isolated temporary root.

JVM limitations are explicit: the JPEG bytes are synthetic structural containers with a fake Android
decode validator. The repository and commit-read boundary are synthetic because native Room/SQLite
and BitmapFactory are not available in ordinary JVM tests. The fake commit boundary is not described
as proof of a real Room transaction. Failure scenarios inject exceptions rather than filling disk.

### Added native integration assertions

ManagedScanPersistenceAndroidTest reuses its generated-PNG, isolated filesDir and in-memory Room
fixture, actual ViewModel and repository. Ten new cases are compiled:

- realReleaseRunsOnlyAfterAcknowledgedAtomicCreationAndExactReadBack;
- atomicScanInsertRollbackPreservesManagedAssetsIntentAndPendingOwnership;
- nativeRoomUniqueConstraintStillRejectsDirectDuplicateAfterCoordinatedSave;
- changedAcceptedEventTimeIsRejectedWithoutSavingOrReleasing;
- anotherAuthoritativePublishedUriCannotSaveAgainstTheWrongImageLease;
- corruptIdentityRecordBlocksRoomAndPreservesCorruptionForInspection;
- corruptLeaseSnapshotCannotBecomeAnEmptyOwnershipSuccessOrRoomSave;
- corruptIntentAfterLostAtomicCreationAcknowledgementCannotReplayOrRelease;
- partialIntentIoFailureLeavesRealRoomEmptyAndStagingEvidenceUntouched;
- productionResolverRetentionAndTerminalFoodRemainCompatibleWithRoomV1.

The rollback trigger exists only in each test-owned in-memory database. It demonstrates why
a retained intent is not commit proof: the food insert rolls back with the failed scan, while the
pending lease and reserved attempt remain. The lost creation response case retains both committed
Room records and Pending ownership; later intent corruption cannot cause replay or automatic release.

Preservation assertions compare pre-existing file paths and exact bytes, including borrowed
synthetic originals, managed images and metadata staging. Only an acknowledged successful release
may change the expected lease snapshot. Failed scenarios and read-only recovery must not remove,
repair or rewrite existing evidence. Tests deliberately alter only their own synthetic records to
simulate corruption and use scoped teardown for their unique test directories.

The compatibility case asserts schema version 1, retained history, distinct Used/Discarded streams,
the existing reminder-definition disable behavior, production URI reference counting and
non-destructive retention for both a referenced terminal-food image and an unsaved pending image.
It schedules no WorkManager notification and makes no notification-delivery claim.

### Validation and supported guarantees

Validation ran through Android Studio's Gradle tooling with the requested tasks:

- :app:assembleDebug — passed.
- :app:testDebugUnitTest — 344 passed, zero failures and zero skipped (338 baseline plus six new
  real-file integration cases). The generated HTML report independently confirms these totals.
- :app:assembleDebugAndroidTest — passed compilation and APK packaging. There are 116 instrumentation
  test methods overall, including 27 in ManagedScanPersistenceAndroidTest (17 baseline plus ten new).
  The three existing success cases also gained exact identity assertions.
- :app:lintDebug — passed with zero errors, 31 warnings and three notes. No finding targets the
  new or expanded integration test files; the 34 nonfatal findings match the prior phase totals.
- git diff --check — passed; no staged changes, production edits or Room migration were introduced.

All four Gradle tasks also passed after the final native lost-creation-acknowledgement assertions
were strengthened. Android instrumentation was NOT executed on a device. No emulator was started,
no user data was deleted and no disk cleanup was performed. Native runtime guarantees remain
unverified until physical-device execution; compilation alone does not verify Room/decoder behavior.

These assertions do not establish one atomic transaction across Room and filesystem, global
writer exclusion, safe orphan deletion, complete recovery of original analysis, power-loss
durability or coordinated backup/restore. Recreated component objects are not an OS process-kill
test. Legacy/nonparticipating leases remain non-adoptable; absent Room data never establishes
rollback, and no test enables uncertain mutation replay, automatic release or cleanup.

Member 1's form/navigation and Member 2's acquisition/inference handoff remain independent.
They must continue supplying explicit details and exact original accepted request/result/event
identity. Native Room, decoder/provider, process termination, reboot and restore behavior still
need a physical-device/host-controlled verification phase. No emulator is started by this phase.

## Phase 4B.8 — Final audit and team handoff

Baseline: clean feature/database-reminders, HEAD e8165dc, zero ahead/behind tracked origin.
Source review covered Room entities/DAOs/transactions/validation, immutable image import and
private provider/registry boundaries, lease snapshot/enrollment/attempt journal, accepted save
coordination/reconciliation, retention, reminders, wiring, tests and historical documentation.
The database/exported schema history remains at the original v1 foundation; no migration was added.

The canonical [Member 3 handoff](MEMBER3_BACKEND_HANDOFF.md) contains architecture, exact APIs,
all three save routes, an issue register with source evidence/severity/impact/owners, Member 1/2
inputs, an isolated synthetic API illustration and an unexecuted physical-device checklist.
Verdict: **READY WITH BLOCKERS for team integration**, not device-validated release readiness.

No high-confidence production bug was established that warranted a corrective code change.
No new test duplicates were added. The existing tests were revalidated:
:app:assembleDebug, :app:testDebugUnitTest, :app:assembleDebugAndroidTest and :app:lintDebug all
passed. A forced :app:testDebugUnitTest --rerun-tasks run reported **344 passed, zero failed,
zero skipped**, confirmed independently in the HTML report. Lint remains zero errors, 31 warnings
and three notes. All 116 Android methods compile (27 coordinator methods); none were run on Android.
The provider suite requires API 29+ and a same-process wrapped provider is not an external-UID test.
Final diff/status verification is recorded in the handoff. No emulator or device test was started.

Important clarified boundaries:

- Normal acknowledged live saves can release the exact lease after fresh Room proof. Restart
  helpers never automatically complete an uncertain release or replay a mutation.
- Existing FreshCheckIntegration.saveScan calls the owner directly; it does not route through
  managed coordination. The explicit future adapter must carry image, lease and optional new-food
  details and pass the same database backing the owner. It must not invoke both save paths.
- Room exact reads have millisecond precision; the durable proposed-input fingerprint retains
  original nanoseconds. Neither raw Room evidence nor the fingerprint reconstructs accepted analysis.
- Retention deletionAuthorized is structurally always false. The recovery inventory covers image
  and lease namespaces, not a complete registry/attempt inventory. Nothing is cleanup authority.
- Existing import/lease primitives may remove their own transient staging during the operation;
  registry/attempt staging remains retained. This audit changes no lifecycle behavior and runs no sweep.
- Single-process lease locking is not cross-process/global writer exclusion. Supported native
  hard-link/atomic-move behavior, actual OS kill/reboot, full input recovery, mixed-generation
  restore and power-loss durability remain unverified or unresolved.
- Backup stays enabled with unchanged default rules. Private files can be backup eligible;
  Room/images/leases/attempts may restore different generations. Do not claim deduplication after
  arbitrary rollback/loss of all reservation evidence.
- Persistent metadata grows (including Released lease history; 10,000-record/4 MiB snapshot bounds).
  No pruning, repair, legacy adoption, ownership expiry or automatic orphan deletion is supplied.
- Reminder claiming favors avoiding duplicate attempts and can miss delivery after interruption;
  Posted means submitted to Android, not visible. Reminder behavior/settings remain unchanged.

## References

- https://developer.android.com/training/data-storage/app-specific
- https://developer.android.com/reference/java/nio/file/Files
- https://developer.android.com/reference/android/graphics/BitmapFactory.Options
- https://developer.android.com/reference/android/content/ContentResolver
- https://developer.android.com/reference/androidx/room/Transaction
- https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/run-interruptible.html
