# Phase 5C.2 — Saved image orientation validation

Date: 2026-12-02

Verdict: **READY FOR REVIEW**

## Scope and baseline

- Branch remained `integration/camera-backend-phase5b`.
- HEAD remained `559402cb171f6c49c2282bcff5f2455a5322b16a`.
- All 18 pre-existing Phase 5C.1 modified/new files and the untracked `.idea/deviceManager.xml` were checked with `git hash-object` before and after this task: all 19 hashes unchanged.
- No branch switch, staging, commit, push, reset, merge, app uninstall, data clear, emulator wipe, scan retry, or production scan deletion.
- No changes to acquisition, AI preprocessing/inference/assets, Room/schema/migrations, request identity/time/mode, managed image publication, leases, journal, or replay behavior.
- This report supersedes the historical open EXIF-display limitation in the unchanged Phase 5C.1 report.

## Confirmed root cause

The saved encoded JPEG retains CameraX EXIF orientation. The analysis screen already renders an upright prepared bitmap, while saved History images previously decoded the encoded raster without applying EXIF.

Source trace:

1. `ui/scan/CameraPreview.kt` writes CameraX JPEG output with capture rotation; `CameraCaptureState.kt` retains ownership of that original file.
2. `ui/scan/AndroidImagePreparation.kt` reads EXIF and transforms the decoded bitmap with `exifTransform` for analysis. `ScannerAnalysis.kt` uses this preparation; `ScannerImages.kt` supplies its upright bitmap to the local analysis preview.
3. `ui/scan/ScannerFlow.kt` passes that preview to `AnalysisResultScreen.kt`, bypassing saved-image decoding for the local result.
4. `data/image/InternalScanImageStore.kt` copies and verifies original encoded bytes. `ManagedScanImageProvider.kt` exposes those bytes read-only through pipes after identity/integrity validation.
5. Both History thumbnail and detail in `ui/history/HistoryFlow.kt` use `ui/components/ProduceImage.kt`. Its previous `BitmapFactory` decoder performed bounds/downsampling and raster decoding but never read or applied EXIF.

Read-only examination of the existing saved JPEG found EXIF orientation **6 (90 degrees clockwise)**. This matches the observed sideways raw raster and upright analysis preview. The diagnosis is supported by source and runtime evidence, rather than assuming all CameraX images need a fixed 90-degree rotation.

## Files changed in Phase 5C.2

| File | Change |
| --- | --- |
| `app/src/main/java/com/freshcheck/app/ui/components/ProduceImage.kt` | Calls the display decoder on the existing IO boundary; keys image state by URI and resolver so an old cancelled decode cannot replace a new image. |
| `app/src/main/java/com/freshcheck/app/ui/components/ProduceImageDecoder.kt` | New bounded, cancellable, read-only EXIF-aware display decoder. |
| `app/src/androidTest/java/com/freshcheck/app/ProduceOrientationFixture.kt` | Synthetic JPEG/PNG tiles, isolated managed provider/store, and in-memory Room fixture. |
| `app/src/androidTest/java/com/freshcheck/app/ProduceImageDecoderAndroidTest.kt` | 14 decoder regression tests. |
| `app/src/androidTest/java/com/freshcheck/app/ProduceImageHistoryAndroidTest.kt` | 6 rendering, History, recreation, and lifetime tests. |
| `docs/PHASE_5C2_VALIDATION.md` | This evidence and validation report. |

The five new files are untracked for review; `ProduceImage.kt` is the only pre-existing file changed by Phase 5C.2. Phase 5C.1 files remain untouched.

## Display transformation and ownership

- Read bounds, then EXIF, then sampled pixels using separately closed streams. Reopening is necessary because the managed provider's reliable pipes need not support seeking/reset.
- Reuse existing `imageSampleSize`, `ImageLimits`, and tested `exifTransform` geometry without modifying scanner preparation.
- Support normal, horizontal mirror, 180-degree rotation, vertical mirror, transpose, 90-degree rotation, transverse, and 270-degree rotation (EXIF 1–8). Missing/undefined orientation displays the original raster; invalid orientation keeps the labelled fallback.
- Apply the matrix to an in-memory display bitmap only. No stored image is written, recompressed, imported, renamed, or registered by rendering.
- Keep decoding and transformation inside `Dispatchers.IO`. Check cancellation between stages; propagate cancellation rather than swallowing it as an image failure.
- Bound source dimensions/pixels and downsample to at most 1024 pixels per edge, 1,048,576 decoded pixels, and 4 MiB decoded ARGB allocation. Axis swaps preserve the limits. Rotation can temporarily hold both source and output bitmaps.
- Recycle only unpublished intermediate bitmaps. Never recycle a bitmap returned to Compose, including during cancellation/disposal; Android/GC owns its eventual reclamation.
- Preserve `ContentScale.Fit`, semantics, the labelled missing/corrupt illustration, and existing light/dark styling.

## Tests added and isolation

`ProduceImageDecoderAndroidTest` (14):

- Eight separate EXIF 1–8 cases, each exercised for both generated JPEG and PNG, with independent expected tile permutations and dimension/pixel assertions.
- Missing/undefined EXIF; bounded downsampling after axis swapping; cancellation and closure of borrowed streams; missing/corrupt/unsupported sources; invalid EXIF; provider/decoder recreation.
- Successful cases check original and managed bytes, byte count, verified SHA-256, identity bytes, the same registered URI, and exact unchanged Room row.

`ProduceImageHistoryAndroidTest` (6):

- Actual History thumbnail and detail render the expected pixels for EXIF 6 JPEG.
- Detail state restores with the same saved Room record and recreated provider (EXIF 7).
- Light/dark image rendering (EXIF 8).
- Missing/corrupt managed fixture fallback without repairing bytes or changing Room rows.
- Published bitmap remains valid through composition disposal/re-addition (EXIF 5).
- URI change and disposal during a blocked old decode cannot publish stale pixels; the cancelled stream closes.

All new fixtures use generated labelled images, a UUID-specific `test-produce-orientation-*` directory, a wrapped private provider, and an in-memory Room database. Cleanup removes only that fixture directory. No production managed image, database, lease, attempt, or registry is used as an instrumentation fixture. Test classes require API 29 for `ContentResolver.wrap`; all cases ran on API 37 with no skips. Existing JVM EXIF geometry tests are included in the complete JVM suite.

## Executed validation

Final Gradle invocation:

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:assembleDebugAndroidTest :app:lintDebug
```

| Check | Actual result |
| --- | --- |
| `:app:assembleDebug` | PASS |
| `:app:testDebugUnitTest` | PASS — 560 tests, 0 failures, 0 skipped (report duration 1m 17.12s; final invocation up-to-date) |
| `:app:assembleDebugAndroidTest` | PASS |
| `:app:lintDebug` | PASS |
| Final combined Gradle run | BUILD SUCCESSFUL in 35s |
| `git diff --check` | PASS |

An initial Android-test compilation exposed a fixture receiver-shadowing error. It was corrected before the successful builds and all device runs. No final test failure remains.

Focused device command on `emulator-5554`, Medium Phone API 37.0 / Android 17:

```text
adb -s emulator-5554 shell am instrument -w -r -e class com.freshcheck.app.ProduceImageDecoderAndroidTest,com.freshcheck.app.ProduceImageHistoryAndroidTest,com.freshcheck.app.data.image.ManagedScanImagePublicationAndroidTest com.freshcheck.app.test/com.freshcheck.app.FreshCheckTestRunner
```

Result: **31 tests, 31 passed, 0 failures, 0 skipped; 43.639s**. This includes 20 new orientation tests and 11 existing managed-publication tests. An earlier orientation-only run also passed all 20 tests in 22.772s. The full Android instrumentation suite was not run.

The debug app and test APKs were installed using update-install (`adb install -r -t --no-incremental`); no uninstall or clear-data command was used.

## Manual verification of the existing real saved image

The updated application was launched on the existing emulator. A transient emulator display problem resulted in black captures and, after a non-wiping reboot, a System UI not responding dialog. Choosing Wait restored normal display. This was not treated as proof of an app orientation failure.

After the reboot/relaunch, the existing real `Unidentified produce` record dated `2026-12-02 11:36:19.732`, mode Before Buying, remained available. Screenshots were visually inspected:

- History thumbnail: upright portrait scene, floor below and checkerboard screen upright on the right.
- Existing record detail: the same upright image at larger size, with the same date, mode, and uncertain result.

This is manual verification of the existing saved image in the updated application after restart. No new capture, save, replay, or Room write was invoked during this task. This does not claim a new scanner-to-Room end-to-end save was tested.

## Preservation evidence

Existing managed JPEG: **202,863 bytes**. SHA-256 before and after tests, update-install, reboot, and manual viewing:

```text
d5fabc42e33dfd119515688f0b94d0ade7836116b91bf4935207ac85d7cc0822
```

Read-only `run-as` SHA-256 snapshots also matched for every existing identity record (including retained temporary evidence), lease snapshot, durable attempt intent/lease record, retained journal temporary, and publication lock file. No such file was deleted. The Android profile-install marker changed after the application update; it is not scan evidence.

Database and WAL SHA-256 both remained identical:

```text
freshcheck.db      b5f413081830c3a83edcc99b47fbeddb12b5ccf7e2c3983674d94f2f3dd0db0e
freshcheck.db-wal  feecf8f2985b8b6bb039110ba0e9e224fc8baa6e3c8c18dc10f250b903ca1de5
```

These checks complement the isolated tests asserting exact Room-row and URI equality.

## Final Git state and limitations

HEAD/branch unchanged; index empty. Work remains uncommitted. Overall working tree contains 14 modified tracked files (13 pre-existing Phase 5C.1 plus `ProduceImage.kt`) and 11 untracked files (five Phase 5C.1, five Phase 5C.2, and the preserved `.idea/deviceManager.xml`).

Phase 5C.2 adds display decoding and tests only; no dependency was added. Device validation was on this API 37 emulator, not a physical handset or every supported API. Saved-state/provider recreation is covered by isolated tests; an actual app restart and non-wiping emulator reboot were also followed by manual viewing of the existing record. A fresh real scanner-to-Room save was deliberately not performed. The complete Android suite was not executed.
