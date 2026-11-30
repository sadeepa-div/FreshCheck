# Image persistence — Phases 4B.1 and 4B.2

## Scope

This is an isolated Member 3 storage foundation on feature/database-reminders, based on
Phase 4A commit 2ada08c. It is not connected to the scanner, repository, Room, UI, startup,
WorkManager, or any save/delete action. No existing production behavior is changed.
Phase 4B.1 is the committed image foundation (252955b). Phase 4B.2 now adds an independently
callable durable lease manager and private journal, described below. Neither component is wired
to production flows. There is no orphan sweep, finalized-image deletion, or FileProvider.
Manifest, permissions, schema, DAOs, ViewModel acceptance, navigation, CameraX and LiteRT are unchanged.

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
as ScanSubmission.result.imageUri. ScanImageUriPublisher is an unimplemented publication port.

Proposed later contract: a private provider with an agreed authority such as
com.freshcheck.app.scanimages and a narrowly scoped managed-image path. Member 2/3 must agree
that namespace and obtain approval before changing the manifest/provider configuration.
A future publisher must verify the reference and return a renderer-supported URI.
No final ContentResolver/ProduceImage compatibility is implemented or tested by this stage.
Android tests exercise borrowed content:// SOURCES via a test-only wrapped provider, not a
managed output provider and not real gallery permission persistence.

## Import algorithm

1. Validate provenance and a syntactically valid content:// or absolute local file:// source.
   HTTP, data, relative files, remote file authorities, and decoded dot-segment traversal fail.
2. Create a unique .import-*.part in the reserved persistent directory.
3. Copy using an 8 KiB buffer, counting actual bytes instead of trusting source size metadata.
   Compute SHA-256 while copying. Do not load the whole source into memory.
4. Flush/sync and close output, and close the borrowed input.
5. Check the encoded container and validate it with Android's decoder.
6. Publish a new directory entry only for the completed bytes, never replacing an existing file.
7. Unlink the temporary name. Return the reference, or an explicit failure/warning.

Finalization uses Files.createLink inside the same directory, followed by unlinking the temporary
name. This prevents overwriting on a collision and avoids exposing an incomplete destination.
The link is a hard link, not a symbolic link. Existing names cause bounded retries with a fresh
UUID; no existing image is replaced. Filesystems that do not support this optional operation
return StorageFailure; there is no unsafe copy/replace fallback. Actual supported-device behavior
still requires instrumentation. File sync is not a promise of survival through every power failure.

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
- Reference-aware retention across ALL scan history, including detached and terminal food.
- Repository save/delete coordination; Room and files cannot share one atomic transaction.
- Stable URI publisher/provider authority and manifest approval.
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

## References

- https://developer.android.com/training/data-storage/app-specific
- https://developer.android.com/reference/java/nio/file/Files
- https://developer.android.com/reference/android/graphics/BitmapFactory.Options
- https://developer.android.com/reference/android/content/ContentResolver
- https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/run-interruptible.html
