# Phase 5C.1 — Safe durable publication and validation

Date: December 2, 2026. Branch: integration/camera-backend-phase5b.
Baseline and final HEAD: 559402cb171f6c49c2282bcff5f2455a5322b16a.
Verdict: **READY FOR REVIEW for the publication fix.**
A fresh real CameraX → LiteRT → Room end-to-end scan remains unverified.

## 1. Original confirmed failure

On the API 37 emulator with SELinux enforcing, CameraX capture and LiteRT inference completed.
Image import failed when Files.createLink attempted to publish its validated temporary file.
Retained Logcat evidence:

```text
1796186455: avc: denied { link }
name=".import-252457741847932615.part"
scontext=u:r:untrusted_app:s0:...
tcontext=u:object_r:app_data_file:s0:...
tclass=file permissive=0 app=com.freshcheck.app
```

The call path was scanner Save → RealScanPersistenceBridge → InternalScanImageStore.importImage
→ importBlocking → ScanImageFiles.publish → Files.createLink. It failed before lease acquisition,
URI registration, accepted analysis or coordinator/Room mutation. The original Java exception had
been discarded; the exact generic UI text mapped to ScanImageError.StorageFailure.

## 2. All affected production sites

| Site | Replacement |
| --- | --- |
| InternalScanImageStore / ScanImageFiles | Move the completed, synced import part under the shared OS publication lock. Never move the borrowed original. |
| ScanImageIdentityRegistry / IdentityRegistryFiles | Retain original staging, write/sync a bounded sibling copy, publish the copy under the same lock. |
| DurableScanAttemptJournal / ScanAttemptFiles | Retain original staging and use bounded synced-copy publication; compare retained parts by exact bytes during inspection. |

No Files.createLink remains in production. Test-only calls deliberately reproduce the denial
and verify compatibility with historical hard-link evidence.

## 3. Selected strategy

ScanFilePublication uses a permanent .scan-file-publication.lock in the trusted application-files
root. A canonical-path JVM ReentrantLock prevents overlapping same-process FileChannel locks;
an exclusive OS FileChannel lock serializes independent processes. The lock inode is never
removed, truncated, replaced, swept or treated as an ownership record.

All three writers share this protocol. With both locks held, publication reads NOFOLLOW_LINKS
destination attributes and treats ONLY NoSuchFileException as absence, then invokes
Files.move(ATOMIC_MOVE). Unsupported locking or atomic movement fails explicitly. There is no
copy-to-final, replacement or non-atomic fallback. No JNI or runtime dependency was added.

## 4. Atomicity and no-overwrite boundary

An atomic move alone is insufficient: an isolated API 37 test demonstrated that it replaces an
existing target. The protocol holds cross-process exclusion continuously over the absence check
and atomic rename. Participating concurrent writers cannot replace a winner; existing targets
raise FileAlreadyExistsException. Image UUID collisions retain the existing bounded retry behavior.
Readers see an absent final name or complete, already-synced bytes, without acquiring the lock.

The directories are reserved for these participating app writers. Advisory locking does not
protect against malicious same-UID code, external mutation/rollback or a mixed-version binary
that bypasses the protocol. Such writers must not be introduced. This publication lock does not
add cross-process read/modify/write support to the separate lease snapshot journal or coordinate
Room/history/cleanup.

## 5. Crash, interruption and recovery

Before image rename, interruption can leave an import part. After rename, it can leave a complete
unacknowledged image. The store removes only its own remaining import staging during ordinary
cleanup; it never deletes a finalized image or borrowed source.

Metadata publication preserves its original part. Its bounded sibling copy is fully written and
synced before rename; interrupted copies remain staging evidence. Attempt inspection requires every
surviving part to equal the committed record bytes, using bounded reads. Different, partial,
oversized, unsafe or unreadable staging fails closed. Historical hard-link aliases remain readable.
Record/checksum formats and versions are unchanged.

Atomic attempt-directory creation remains the exclusive reservation. A surviving incomplete or
recorded attempt still blocks every later claim; matching metadata is never a replay permit.
RequestId, scannedAt (including original precision), mode/rescanFoodId, hashes, pending ownership,
Room commit checks and acknowledged live lease-release ordering are unchanged.

OS locks release when a process exits; the permanent lock file remains. Actual test-owned JVM
and ART processes were terminated before/after publication and while holding the lock.
No automatic recovery, repair, lease release, pruning, attempt reset or uncertain save retry exists.
Directory fsync, arbitrary power loss and mixed-generation backup/restore are not verified or
guaranteed. File sync plus atomic visibility preserves the prior ordinary-process interruption scope.

## 6. Files changed

Paths below are relative to the repository root.

| File | Change |
| --- | --- |
| app/src/main/java/com/freshcheck/app/data/image/ScanFilePublication.kt | New shared JVM/OS lock and atomic publication protocol; bounded retained-copy publication. |
| app/src/main/java/com/freshcheck/app/data/image/ScanFileDiagnostics.kt | Original exceptions/cause chains logged only in debuggable builds. |
| app/src/main/java/com/freshcheck/app/data/image/InternalScanImageStore.kt | Replace hard-link publication; log import/read/cleanup failures while preserving typed results. |
| app/src/main/java/com/freshcheck/app/data/image/ScanImageIdentityRegistry.kt | Retained-stage publication through the common protocol; existing exact identity conflict handling remains. |
| app/src/main/java/com/freshcheck/app/data/image/DurableScanAttemptJournal.kt | Safe publication, bounded staging-content comparison, and debug diagnostics; reservation/no-replay behavior retained. |
| app/src/main/java/com/freshcheck/app/data/image/PersistentScanImagePublication.kt | Wire debug exception diagnostics at URI publication failure. |
| app/src/main/java/com/freshcheck/app/integration/RealScanPersistenceBridge.kt | Retain typed image error in owner state; do not promise that a disposed temporary source still exists. |
| app/src/test/java/com/freshcheck/app/data/image/ScanFilePublicationTest.kt | Ten real-filesystem/process regression cases and a test-only child JVM helper. |
| app/src/test/java/com/freshcheck/app/data/image/InternalScanImageStoreTest.kt | Typed SELinux-style denial/cause/privacy regression; adapt fault ports and consumed-part cleanup assertion. |
| app/src/test/java/com/freshcheck/app/data/image/DurableScanAttemptJournalTest.kt | Independent-copy/legacy-alias compatibility and equal-staging no-replay regressions; adapt fault ports. |
| app/src/test/java/com/freshcheck/app/data/image/PersistentScanImagePublicationTest.kt | Adapt existing publication fault ports to the shared lock-root argument. |
| app/src/test/java/com/freshcheck/app/integration/RealScanPersistenceBridgeTest.kt | Typed failure, temporary-source wording/disposal and consumed-request no-retry regression. |
| app/src/androidTest/java/com/freshcheck/app/data/image/ScanFilePublicationAndroidTest.kt | Eight native filesystem/process, JPEG/PNG, identity and durable-attempt regressions; test-only ART helper. |
| app/src/androidTest/java/com/freshcheck/app/data/image/InternalScanImageStoreAndroidTest.kt | Explicit Unit return fixes a pre-existing JUnit non-void method that prevented suite execution. |
| app/src/androidTest/java/com/freshcheck/app/data/image/ManagedScanImagePublicationAndroidTest.kt | Explicit Unit return fixes the renderer test's pre-existing JUnit non-void method. |
| gradle/libs.versions.toml | Existing test-only Espresso 3.5.1 → 3.7.0 to fix its removed InputManager.getInstance call on API 37. |
| docs/IMAGE_PERSISTENCE.md | Current publication, recovery, diagnostic and compatibility contracts; older hard-link descriptions superseded. |
| docs/PHASE_5C1_VALIDATION.md | This review record, executed checks and limits. |

No AI/model/class mapping, Room v1 schema, reminder policy, backup configuration, production
manifest, application package or runtime dependency changed.

## 7. Regression coverage

Fourteen new JVM tests cover complete-byte publication, count/SHA-256 integrity, atomic visibility,
same-process and real OS-process collisions, preservation of an existing destination/losing part,
retained metadata, oversized-copy failure evidence, killed-lock-holder release, process death
before/after rename, invalid locks, typed denial/original cause/privacy, legacy staging compatibility,
equal-staging no-replay, and bridge source disposal/no-retry semantics.

Eight new native cases verify:
- SELinux denial of the old hard-link operation and successful real JPEG/PNG decode/import.
- The emulator's unguarded atomic-move replacement behavior and guarded collision refusal.
- Independent ART-process destination collisions.
- OS lock release after killing only the test-owned helper.
- Test-owned process death before/after rename.
- Absent-or-complete visibility to concurrent readers.
- Identity recreation, retained staging and immutable conflict handling.
- Durable enrollment/intent, concurrent single claim, recreation/no-replay and conflicting staging.

Existing cancellation, cleanup-failure, decoder/limit, provider, Room, duplicate-save,
lost-acknowledgement, ownership and coordinator tests remain in use.

## 8. JVM results

:app:testDebugUnitTest executed successfully: **560 passed, 0 failures, 0 skipped**.
The generated report is app/build/reports/tests/testDebugUnitTest/index.html.
Later checks reused the successful task output when JVM sources were unchanged.

JVM byte-store fixtures use structural synthetic containers and a fake Android decoder.
Native JPEG/PNG tests provide actual BitmapFactory validation. Host process tests are real child
JVMs, not a claim about Android process termination.

## 9. Android instrumentation results

Final execution on emulator-5554, Android API 37, SELinux Enforcing:

| Selected class | Passed |
| --- | ---: |
| ScanFilePublicationAndroidTest | 8 |
| InternalScanImageStoreAndroidTest | 8 |
| ManagedScanImagePublicationAndroidTest | 11 |
| ManagedScanPersistenceAndroidTest | 27 |
| RealScannerPersistenceAndroidTest | 9 |
| Total | **63** |

Final runner output: **OK (63 tests)**, 45.779 seconds. All selected cases passed.
The full Android suite was not run. The selected suites use generated bytes, unique test-owned
directories, isolated wrapped providers and in-memory Room. FreshCheckTestRunner suppresses
FreshCheckApplication's production startup in instrumented runs. Child ART helpers create no
Application and read/write only their fixture directories.

Executed runner command:

```text
adb -s emulator-5554 shell am instrument -w -r -e class com.freshcheck.app.data.image.ScanFilePublicationAndroidTest,com.freshcheck.app.data.image.InternalScanImageStoreAndroidTest,com.freshcheck.app.data.image.ManagedScanImagePublicationAndroidTest,com.freshcheck.app.data.image.ManagedScanPersistenceAndroidTest,com.freshcheck.app.integration.RealScannerPersistenceAndroidTest com.freshcheck.app.test/com.freshcheck.app.FreshCheckTestRunner
```

Earlier executed runs, retained rather than hidden:
- 8 tests: 7 passed, 1 test setup failed because an app cannot read selinuxfs/enforce. The fixture
  now uses the host-recorded getenforce result plus the actual denied syscall/app-domain check.
- 46 reported cases: 44 passed, 2 class initialization errors exposed the non-void JUnit methods.
- 63 tests: 52 passed, 11 failed in the old Espresso input-injection setup before their test bodies.
  The existing test-only dependency update resolved the incompatibility. No tests were disabled.

Google documents the getSystemService replacement for reflective InputManager.getInstance in
[Espresso 3.7.0 release notes](https://developer.android.com/jetpack/androidx/releases/test#espresso-3.7.0).

## 10. Build and lint

All requested tasks passed with the final source and test-only dependency configuration:

```text
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:assembleDebugAndroidTest :app:lintDebug
BUILD SUCCESSFUL
```

The last four-task run completed in 53 seconds. Lint has no errors; nonfatal project findings remain.
Reports are app/build/reports/lint-results-debug.html and lint-results-debug.sarif.
The Android compilation also reports two existing WorkerFactory parameter-name warnings in
ReminderAndroidTest; that file was not changed.

## 11. Emulator preservation and limits

APKs were update-installed with adb install -r -t --no-incremental; never uninstalled or cleared.
No Wipe Data, database reset, production save replay, image/journal deletion, durable-attempt reset,
or production Room write was requested by the tests.

Before/after production database hashes match:
- freshcheck.db: b5f413081830c3a83edcc99b47fbeddb12b5ccf7e2c3983674d94f2f3dd0db0e
- freshcheck.db-wal: d265435cb0d464559e12cb65c4b2f01ce00ac003939bae2ef5374f3bb3755165

The original camera cache and managed image directory were already empty and remain empty.
Production lease, attempt and identity directories were absent and remain absent. No original
photo bytes were reconstructed or claimed retained. SQLite shared-memory bookkeeping and the
profile-install marker changed during update/runtime startup; preservation is not a claim that
every runtime bookkeeping byte or code cache remained identical.

The tests do not establish a fresh real camera/inference/save flow, model accuracy, food safety,
arbitrary power-loss durability, coordinated backup/restore, cross-process lease updates or safe
cleanup authority. Unsupported device filesystem primitives still fail closed.

## 12. Git safety

Branch and HEAD remain the baseline values above. All code/document changes are uncommitted.
There are 13 modified tracked files and 5 intentional new files, plus the pre-existing untracked
.idea/deviceManager.xml, which was never edited by this work. Its before/after SHA-256 matches:
8EA74DB7F42F70164D36A8E85BB74904906DED162E75FF4F9739934A9B67B999. The index is empty.
No git add, commit, push, merge, reset, branch switch or unrelated deletion was performed.
Tracked diff whitespace checks pass. The final status is also reported in the task response.

## 13. Verdict

**READY FOR REVIEW** for the SELinux-compatible publication fix and its isolated persistence
regressions. Do not describe the real CameraX → LiteRT → Room workflow as fixed until a separately
authorized fresh end-to-end scan confirms it. No previous uncertain request should be replayed.
