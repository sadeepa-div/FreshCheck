# Phase 4B.1 — App-private scan image storage foundation

## Scope

This is an isolated Member 3 storage foundation on feature/database-reminders, based on
Phase 4A commit 2ada08c. It is not connected to the scanner, repository, Room, UI, startup,
WorkManager, or any save/delete action. No existing production behavior is changed.
There is no lease implementation, journal, orphan sweep, finalized-image deletion or FileProvider.
Manifest, permissions, schema, DAOs, navigation, CameraX and LiteRT are unchanged.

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

PendingScanImageLease / PendingScanImageLeases define future acquire/release contracts only.
No implementation is supplied, no lease is issued by import, and no durability/expiry protection
is claimed. Durable journaling and reference-aware retention belong to later phases.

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
Do not treat these limitations as implemented lease protection or crash-atomic Room integration.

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

- Durable lease journal and abandoned-import recovery.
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

Validation on November 30, 2026 used process-local JAVA_HOME=F:\android studio\jbr:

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

## References

- https://developer.android.com/training/data-storage/app-specific
- https://developer.android.com/reference/java/nio/file/Files
- https://developer.android.com/reference/android/graphics/BitmapFactory.Options
- https://developer.android.com/reference/android/content/ContentResolver
- https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/run-interruptible.html
