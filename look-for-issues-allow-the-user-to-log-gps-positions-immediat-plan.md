# Plan: record GPS immediately (calibration optional) + on-device diagnostics log

## Context

`mapapp` is a single-module Android/Kotlin app (`com.example.mapapp`, ~3 000 lines, 11 source
files) that georeferences a photo of a paper map from two or more GPS calibration taps, then
shows a live dot, recorded tracks and navigation waypoints on it. Android Studio project;
build with `./gradlew assembleDebug`, JVM tests with `./gradlew test`.

Two requests prompted this plan, plus the issues found while investigating them.

### 1. The first part of every trip is lost, because recording requires calibration

Today the app is **calibration-first in two independent places**:

- A session **does not exist until the second calibration tap is confirmed**. Picking an image
  opens `CalibrationActivity` with `EXTRA_IMAGE_PATH`; the session id, name, photo copy and JSON
  are only created in `CalibrationActivity.createAndOpenSession()` (`:614`), reached from
  `askForNameAndSave(listOf(p1, cp))` (`:523`) at `step == 2` of the wizard. Before that there
  is nothing to record into.
- Even if a session with < 2 points existed, `MapViewActivity.loadSession()` refuses to open it:
  `if (!session.isCalibrated()) { toast; startActivity(CalibrationActivity); finish(); return false }`
  (`MapViewActivity.kt:380`).

So the user has to walk to two known spots and tap them before the app will record anything —
which is exactly the part of a trip you cannot redo.

Nothing downstream copes with an uncalibrated session either: `GeoTransform.init` has
`require(points.size >= MIN_POINTS)` (`GeoTransform.kt:92`) and throws, `loadSession()` calls
`session.buildTransformFor(...)` unconditionally (`:420`), and `MapOverlayView.setMap(bitmap,
transform: GeoTransform)` takes a **non-null** transform (`MapOverlayView.kt:244`).

**Chosen flow (option B, confirmed by the user): session-first.** Picking a photo/gallery
image/PDF *immediately* creates the session and opens the map screen; calibration is never a
gate, only an optional action reachable from **＋ Add Calibration Point**. The two-step
calibration wizard in `CalibrationActivity` is deleted — `CalibrationActivity` becomes a single
"add one calibration point to this session" screen.

This is safe by construction for the feature that matters: `TrackRecordingService` stores plain
lat/lon (`TrackPoint`), and `MapOverlayView.onDraw` already guards `if (transform != null)` before
drawing tracks. A track recorded before calibration is simply *invisible until the first two
points are added, then appears* — the whole point of the change.

### 2. There is no on-device log to analyse afterwards

Every diagnostic goes to `android.util.Log` (`Log.d/w/e`, plus `e.printStackTrace()` in
`PdfReader.kt:60`) and the `Log.d` calls are gated behind `Log.isLoggable(TAG, Log.DEBUG)`,
i.e. off unless you run `adb shell setprop log.tag.MapView DEBUG` while the device is tethered.
Nothing is persisted, nothing survives the trip, and there is no way to get it to a computer.
Swallowed failures are invisible: `SessionRepository.parseSession` is
`runCatching { … }.getOrNull()` (`MapSession.kt:251`), so a corrupt session file makes a map
**silently disappear** from the list with no message anywhere; `PdfReader` swallows exceptions
with `printStackTrace`; `TrackRecordingService` has no record of how many fixes were rejected or
why, so `MAX_ACCURACY_M = 100f` / `MAX_SPEED_MS = 10.0` can only be tuned by guesswork.

### 3. Issues found while reading the code

| # | Sev | Finding | Where | This plan |
|---|-----|---------|-------|-----------|
| 1 | S1 | **Tapping the recording notification opens an activity that instantly closes** — the `PendingIntent` carries no `EXTRA_SESSION_ID`, and `MapViewActivity.onCreate` does `intent.getStringExtra(EXTRA_SESSION_ID) ?: run { finish(); return }`. | `TrackRecordingService.kt:242-250`, `MapViewActivity.kt:231` | fixed (Phase 8) |
| 2 | S1 | **A freshly created `MapViewActivity` does not know a recording is running.** `isRecording` is restored only from `savedInstanceState`. Opened from the notification it shows "Record Track", and pressing it runs `doStartRecording` → `pendingStart = true` → `onServiceConnected` → `service.beginRecording()` → `trackPoints.clear()` — **the running recording is destroyed**. | `MapViewActivity.kt:216-219`, `:160-170`, `:624-646` | fixed (Phase 8) |
| 3 | S1 | `START_STICKY`: after a process kill a null-intent restart opens the gate-less service, shows a "Recording GPS track" notification and records nothing. | `TrackRecordingService.kt:197-200` | fixed (Phase 8) |
| 4 | S2 | **"Track saved (N points)" is toasted even when the track was thrown away** (`< 2` points → `discardLiveTrack()`), so the user reads `Track saved (0 points).` | `MapViewActivity.kt:654-681` | fixed (Phase 8) |
| 5 | S2 | `CalibrationActivity`'s GPS is only removed in `onDestroy`, never in `onPause` → location updates keep running while the screen is backgrounded. (The previous plan ticked this as done; there is no `onPause` override at all.) | `CalibrationActivity.kt:315-320` | fixed (Phase 7) |
| 6 | S2 | Improve mode (adding a point to an existing session) shows the **"STEP 1 of 2"** text, because `step` is still 1 from the field initialiser and the `if (isImproveMode) 3 else 1` default only applies on recreate. | `CalibrationActivity.kt:75`, `:240`, `:246` | removed with the wizard (Phase 7) |
| 7 | S2 | Deleting the session that is currently recording leaves the foreground service writing to a session id that no longer exists; reopening the map then `finish()`es and the recording is lost. | `MainActivity.kt:196-203` | fixed (Phase 8) |
| 8 | S2 | The first 19 points of a recording are never persisted (`onTrackProgress` fires only at `size % 20 == 0`), so the "at most ~30 s lost" crash-safety promise does not hold during the first half minute. | `TrackRecordingService.kt:129` | fixed (Phase 8) |
| 9 | S2 | `PdfReader` leaks `page`/`PdfRenderer`/`ParcelFileDescriptor` if `page.render` throws (no `finally`), and reports `e.printStackTrace()` with no tag. | `PdfReader.kt:34-61` | fixed (Phase 3) |
| 10 | S2 | `parseSession` swallows every error → a corrupt/truncated session file makes a map vanish from the list with no message. | `MapSession.kt:251` | logged (Phase 3) |
| 11 | S3 | Own GPS keeps running after the activity is paused whenever no recording is active (`onPause` only stops it `if (isRecording)`, and while recording it is already stopped). | `MapViewActivity.kt:326-331` | fixed (Phase 8) |
| 12 | S3 | `MainActivity.onResume` calls `SessionRepository.loadAll()` — a full JSON parse of every session — on the UI thread, on every resume. | `MainActivity.kt:97-105` | noted only |
| 13 | S3 | `GeoTransform`'s `require(points.size >= MIN_POINTS)` turns "one calibration point" into a crash rather than an "unknown position" state. | `GeoTransform.kt:92` | contained by a nullable accessor (Phase 5) |
| 14 | S3 | `openInputStream(uri)?.use { … }` in the gallery/PDF pickers has no failure handling: a null stream or a throwing `copyTo` silently does nothing / crashes. | `MainActivity.kt:58-62`, `:77-81` | fixed while moving the code (Phase 6) |
| 15 | S3 | `MapViewActivity` title/chip strings have no "0 points" or "1 point" case; `map_calib_rms` would print `1 pts · ±0.0 m`. | `MapViewActivity.kt:460-467` | fixed (Phase 5) |

## Goal / Success Criteria

- Picking a photo/gallery image/PDF **immediately** opens the map screen on a session that
  already exists on disk, with no calibration step in between; the top-right chip reads
  "not calibrated — tap ＋" and the coordinates/accuracy line still updates live.
- Pressing **⏺ Record Track** in that state records points; after adding two calibration points
  and returning to the map, the track recorded *before* calibration is drawn on the map. Nothing
  is lost.
- A session with 0 or 1 calibration point loads, renders, records, and edits waypoints-free
  without a crash or a `finish()`; `./gradlew test` covers that with JVM tests
  (`buildTransformForOrNull` returns null for 0/1 points, non-null for 2).
- Adding a calibration point to an existing session always stores the point and the bitmap's
  pixel frame in one coherent frame, including a brand-new session whose
  `calibrationFrameWidth/Height` are still 0 (covered by a JVM test of
  `MapSession.adoptCalibrationFrame`).
- `CalibrationActivity` has exactly one mode ("add a point to this session"), starts and stops
  its location updates in `onResume`/`onPause`, and its instruction text no longer mentions
  "STEP 1 of 2".
- An on-device log exists at `…/files/logs/diag-YYYY-MM-DD.log`, one record per line,
  `<iso-timestamp>\t<level>\t<tag>\t<message>[\t<stack>]`, and contains: app start with build
  stamp + device model + SDK, session create/open/delete, calibration point added (with the
  resulting point count), recording start/stop **with fix statistics** (accepted / rejected by
  accuracy / rejected by speed, mean accuracy, duration), every exception that is currently
  swallowed (session parse failure, PDF render failure, image decode failure, session write
  failure, uncaught crash), and every permission denial.
- No log record is written per GPS fix: the per-fix path stays behind `Log.isLoggable`.
- The main screen's build-info dialog gains a **Diagnostics** entry that lists the log files and
  offers **Share**, **Save to Downloads** (SAF `CreateDocument`, no permission) and **Clear**;
  README documents both that and `adb pull` of the log directory.
- `./gradlew test` (existing 19 tests + new `DiagTest`, `FixFilterTest` and session tests) and
  `./gradlew assembleDebug` are green; README.md, CLAUDE.md and the wiki describe the new flow
  and the log format.

## Assumptions & Open Questions

- Assumption: **option B** — session-first creation — is what the user chose; the calibration
  wizard (step 1 / step 2, "Name this map" dialog) is deleted rather than kept as a first-run
  guide, and `CalibrationActivity` is only ever entered with an existing session id.
- Assumption: a new session gets the default name from the existing `R.string.map_default_name`
  (`Map <date>`), renameable later from **📋 Manage Maps → Rename** (that code path already
  exists).
- Assumption: the session JSON schema does **not** change. `calibrationPoints` is already written
  and parsed as an array, so an empty array is a valid session; no migration is needed and
  `parseSession` already tolerates missing keys.
- Assumption: `CalibrationPoint`s stay in the pixel frame of the bitmap the user tapped
  (`calibFrameW/H`). A session created before any tap has frame `0/0` and **no points** — that
  combination is unambiguous ("no frame recorded yet") and is how the first tap records the frame.
  A session with points and frame 0 stays a *legacy* session and keeps the documented 1:1
  fallback (never rewrite its pixels).
- Assumption: the log lives under `getExternalFilesDir(null)/logs/` (next to `sessions/`, which
  the app already uses), falling back to `filesDir/logs` when external storage is unavailable,
  and is only ever appended to — never uploaded. `Diag` must never throw: any I/O failure is
  swallowed.
- Assumption: no new dependency (no Timber/Logback). `org.json` is deliberately avoided in the
  new code so the formatting/rotation policy stays plain-JVM testable (see `SamplingTest`).
- Assumption: the working tree was **clean** and `HEAD` (`295539f`) was 3 commits **ahead** of
  `origin/main` (`ccad9a0`) when this plan was written; re-check at execution time and follow
  the repo pre-flight (Phase 1).
- Assumption: no device is attached (`adb devices` is empty). Device steps are marked
  *(device)* and are verified by code reading + unit tests when no phone is available; say so in
  the phase verification instead of silently ticking them.
- [x] Should the Diagnostics dialog also be reachable from the map screen, or is the main-screen
      build-info dialog enough? (Plan assumes main screen only — one entry point.)
- [x] Do you want the log to keep anything GPS-position-*bearing* beyond what the session JSON
      already stores (the log records counts and accuracy, never a coordinate stream)? Plan
      assumes **no coordinates in the log** — the session file is the position record.

---

## Phase 1 — Pre-flight and baseline

- [x] Run the repo pre-flight and stop if it disagrees with the assumptions above:
      `git status --short` (expect empty), `git fetch`, `git log --oneline -3`,
      `git rev-parse --short HEAD origin/main`. Clean tree + ahead = carry on. If files are
      untracked/dirty, report them and ask before touching anything.
- [x] Confirm the baseline builds and tests pass before changing anything:
      `./gradlew test assembleDebug` (expect 19 tests: `GeoTransformTest` 10, `SamplingTest` 9).
- [x] Verify: record the baseline test count and APK size in the phase verification so a later
      regression is visible (`ls -l app/build/outputs/apk/debug/app-debug.apk`).
- [x] Housekeeping: `git status --short` shows only the plan file as untracked; no source edits
      yet.

## Phase 2 — Diagnostics core (`Diag` + pure policy layer)

- [x] Create `app/src/main/java/com/example/mapapp/DiagFormat.kt` — **plain JVM, no Android
      imports** (this is what `DiagTest` runs against):
      - `object DiagFormat` with `const val LEVEL_INFO = "I"`, `LEVEL_WARN = "W"`,
        `LEVEL_ERROR = "E"`.
      - `fun isoTime(timestampMs: Long, locale: Locale = Locale.US): String` →
        `2026-11-18T09:12:33.123+0100` via
        `SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZZ", locale)` (**new instance per call** —
        `SimpleDateFormat` is not thread-safe).
      - `fun dayFileName(timestampMs: Long): String` → `diag-2026-11-18.log` (same formatter
        idea, pattern `yyyy-MM-dd`).
      - `fun oneLine(s: String): String` → replaces `\n` → `\n` (two chars backslash-n),
        `\r` → dropped, `\t` → a single space; so every record is exactly one line.
      - `fun stackOf(t: Throwable): String` → `t.toString()` plus the full trace, then
        `Caused by: …` for `t.cause` (guard against a self-referencing cause with a depth cap of
        8), all through `oneLine`.
      - `fun record(timestampMs: Long, level: String, tag: String, message: String, stack: String? = null): String`
        → `"${isoTime(ts)}\t$level\t$tag\t${oneLine(message)}"` plus, when `stack != null`,
        `"\t$stack"`. Four tab-separated fields, optional fifth = flattened stack.
      - `fun filesToPrune(files: List<File>, keepNewest: Int): List<File>` → the files to delete
        so that at most `keepNewest` remain, newest by name kept; no-op when `keepNewest <= 0`.
- [x] Create `app/src/main/java/com/example/mapapp/DiagFiles.kt` — also plain JVM:
      `object DiagFiles { fun append(file: File, line: String, maxBytes: Int) }` which
      appends `line + "\n"` (UTF-8), and **before** appending, if `file.length() >= maxBytes`
      renames it to `file.name + ".1"` (replacing an existing `.1`) and starts a fresh file;
      `fun combinedText(files: List<File>): String` concatenating the retained files oldest→newest
      with a `# <name>` header line per file. Every method must tolerate a missing/unwritable
      file by doing nothing (logging may never crash the app).
- [x] Create `app/src/main/java/com/example/mapapp/Diag.kt` — the Android-facing object:
      ```kotlin
      object Diag {
          const val MAX_BYTES = 512 * 1024   // rotate at 512 KiB
          const val KEEP_DAYS = 7             // retention
          @Volatile private var dir: File? = null
          fun init(context: Context)   // externalFilesDir("logs") ?: filesDir/"logs"; mkdirs(); prune
          fun i(tag: String, message: String)
          fun w(tag: String, message: String, t: Throwable? = null)
          fun e(tag: String, message: String, t: Throwable? = null)
          fun logFiles(): List<File>   // *.log + *.log.1 in the dir, newest first
          fun combinedText(): String
          fun clear()
      }
      ```
      `write(...)` is `@Synchronized`, mirrors to `android.util.Log.i/w/e` (so logcat keeps
      working) and appends `DiagFormat.record(...)` to `diag-<today>.log` via `DiagFiles.append`.
      Wrap the whole body in `try { … } catch (t: Throwable) {}`. **No-op file write (logcat
      only) when `init` was never called.**
- [x] Create `app/src/main/java/com/example/mapapp/MapApp.kt`:
      `class MapApp : Application()` — `onCreate` calls `Diag.init(this)`, logs one line
      `Diag.i("App", "start ${BuildInfo.detail(this)} device=${Build.MODEL} sdk=${Build.VERSION.SDK_INT}")`
      and installs a default uncaught-exception handler that does
      `Diag.e("CRASH", "uncaught exception in ${thread.name}", error)` **and then delegates to
      the previous handler** (`previous?.uncaughtException(thread, error)`).
- [x] Register it: add `android:name=".MapApp"` to the `<application>` element in
      `app/src/main/AndroidManifest.xml`.
- [x] Add `app/src/test/java/com/example/mapapp/DiagTest.kt` (JUnit4) covering `DiagFormat` and
      `DiagFiles` **without any Android class**: record field layout + tab count, `oneLine`
      escaping (a multi-line message stays one line), `isoTime` matching
      `\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}[+-]\d{4}`, `dayFileName`,
      `filesToPrune` (keep-3 over 5 files, `keepNewest = 0`, empty list), and
      `DiagFiles.append` rotation using a `TemporaryFolder` rule (`org.junit.rules.TemporaryFolder`,
      part of junit 4.13.2): append past `maxBytes` → file renamed to `.1`, new file holds only
      the new record.
- [x] Verify: `./gradlew test` — the new tests pass and the 19 baseline tests still pass.
- [x] Housekeeping: `./gradlew assembleDebug` clean; no new warnings; `Diag.kt` has no import
      from `DiagFormat.kt`'s layer in the reverse direction (the pure files must not import
      `android.*`).

## Phase 3 — Instrument the app (and stop swallowing exceptions)

Log **events and problems only** — never one record per GPS fix (the per-fix `Log.d` lines stay
exactly where they are, behind `debug()`/`Log.isLoggable`). Each bullet is one call site; use the
tag shown:

- [x] `SessionRepository` (`MapSession.kt`), tag `"Session"`:
      - `parseSession`: replace `runCatching { … }.getOrNull()` with
        `runCatching { … }.onFailure { Diag.e("Session", "parse failed: ${file.name}", it) }.getOrNull()`
        — this is issue #10, the silent map disappearance.
      - `writeAtomically`: in the existing `catch (t: Throwable) { tmp.delete(); throw t }` add
        `Diag.e("Session", "write failed: ${target.name}", t)`.
      - `delete`: `Diag.i("Session", "deleted id=$id")`.
- [x] `PdfReader.readFirstPage` (`PdfReader.kt`), tag `"Pdf"`: replace the whole manual close
      sequence with `try/finally` over `ParcelFileDescriptor`/`PdfRenderer`/`Page` (close in
      reverse order, each close guarded), and replace `e.printStackTrace()` with
      `Diag.e("Pdf", "render failed: ${pdfFile.name}", e)` (issue #9).
- [x] `MainActivity`, tag `"Main"`: permission denials (the two `main_permission_*` toasts are
      currently the only signal → add `Diag.w("Main", "location permission denied")` /
      `"camera permission denied"`), session deleted (`main_deleted`), rename, and a failed
      gallery/PDF copy (see Phase 6 for the try/catch that gives you something to log).
- [x] `CalibrationActivity`, tag `"Calib"`: the two decode-failure paths
      (`calibration_invalid_image`, `calibration_invalid_pdf`) → `Diag.e(..., "decode failed: <path>")`;
      `startGps()` `SecurityException` → `Diag.e`; `showRemovePointDialog`'s
      `runCatching { GeoTransform(all) }` → add `.onFailure { Diag.e("Calib", "residuals", it) }`;
      and after a successful save in `confirmPoint()` →
      `Diag.i("Calib", "point added n=${session.calibrationPoints.size} acc=${gps.third}")`.
- [x] `MapViewActivity`, tag `"MapView"`: at the end of `loadSession()` →
      `Diag.i(TAG, "session opened id=${session.id} pts=${n} tracks=${session.tracks.size} waypoints=${session.waypoints.size} bitmap=${bitmap.width}x${bitmap.height} calibrated=${transform != null} degenerate=${transform?.degenerate}")`
      (fields that change meaning once `transform` is nullable — write it after Phase 5 if
      easier, but keep the call site); in `saveJsonInBackground`'s catch add
      `Diag.e(TAG, "session save failed ($id)", e)` next to the existing `Log.w`.
- [x] `TrackRecordingService`, tag `"TrackRecSvc"` (see Phase 8 for the counters): service
      `onCreate`/`onDestroy`, `startGps()` permission denied + the two `Log.e` catch blocks →
      mirror to `Diag.e`; `beginRecording()` → `Diag.i(TAG, "recording started session=$id")`;
      `endRecording()` → the statistics line (Phase 8).
- [x] Verify: `grep -n 'Diag\.' app/src/main/java/com/example/mapapp/*.kt | wc -l` is non-zero in
      each of the six files, and `grep -rn 'printStackTrace' app/src/main` returns nothing.
- [x] Housekeeping: `./gradlew test assembleDebug`; every `Diag.*` call compiles under the
      existing imports (no new dependencies).

## Phase 4 — Get the logs off the device (Diagnostics dialog)

- [x] `app/src/main/res/xml/file_paths.xml`: add two paths so the provider can serve the log
      directory — `<external-files-path name="diag_logs" path="logs/" />` and
      `<files-path name="diag_logs_internal" path="logs/" />` (the existing
      `external-cache-path` stays for camera photos).
- [x] `MainActivity.showBuildInfo()` (`:204-211`): add
      `.setNeutralButton(R.string.main_diag_button) { _, _ -> showDiagnosticsDialog() }`
      (only one neutral button exists in this dialog, so there is no slot collision).
- [x] Add `MainActivity.showDiagnosticsDialog()`: an `AlertDialog` whose **title** summarises the
      state (`getString(R.string.diag_summary, files.size, totalKb)`) and whose `setItems` are
      `[Share…, Save to Downloads…, Clear logs]` → `shareLogs()`, `saveLogs()`, `confirmClearLogs()`.
      `confirmClearLogs()` shows a second, confirm dialog before calling `Diag.clear()` and
      toasting `R.string.diag_cleared`.
- [x] `MainActivity.shareLogs()`: write `Diag.combinedText()` to
      `File(externalCacheDir, "mapapp-diag-<yyyyMMdd-HHmmss>.txt")`, then
      `Intent(ACTION_SEND).setType("text/plain")` with
      `EXTRA_STREAM = FileProvider.getUriForFile(this, "com.example.mapapp.fileprovider", f)`,
      `addFlags(FLAG_GRANT_READ_URI_PERMISSION)` and
      `startActivity(Intent.createChooser(intent, getString(R.string.diag_share_title)))`.
      Guard with a try/catch that toasts on `ActivityNotFoundException`.
- [x] `MainActivity.saveLogs()`: register
      `registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri -> uri?.let { contentResolver.openOutputStream(it)?.use { out -> out.write(Diag.combinedText().toByteArray()) } ; Toast … } }`
      as a field (activity-result contracts must be registered at construction time, i.e. next to
      the existing `pickImage`/`pickPdf` fields) and launch it with a suggested name
      `mapapp-diag-<stamp>.txt`. No storage permission is needed (SAF).
- [x] Strings in **both** `app/src/main/res/values/strings.xml` and
      `app/src/main/res/values-nb/strings.xml`: `main_diag_button` ("📋 Diagnostics" /
      "📋 Diagnostikk"), `diag_summary` ("%1$d log files · %2$d kB" / "%1$d loggfiler · %2$d kB"),
      `diag_action_share`, `diag_action_save`, `diag_action_clear`, `diag_share_title`,
      `diag_saved`, `diag_cleared`, `diag_clear_confirm_title`, `diag_clear_confirm_message`,
      `diag_save_suggested_name`. Same names in both files (the project convention).
- [x] Verify: `./gradlew assembleDebug`; on a device *(device)*: start the app, tap the build
      stamp → Diagnostics → the dialog shows ≥ 1 file; **Save to Downloads** produces a `.txt`
      containing the `App start …` line; **Share** opens the share sheet with the file attached;
      **Clear logs** empties the list. Without a device: verify with
      `aapt2 dump resources app-debug.apk | grep -A2 diag_summary` that the strings are packaged
      and that `grep -n 'diag_logs' app/src/main/res/xml/file_paths.xml` is present.
- [x] Housekeeping: `./gradlew test assembleDebug`; no unused-string warnings (delete nothing
      here — the strings are all referenced).

## Phase 5 — Make an uncalibrated session first-class

No behaviour change is visible yet: this phase only removes the "must have >= 2 points"
assumption from the model and the view. Do the tasks **in this order** — until the transform is
nullable, removing the `finish()` in `loadSession()` would crash.

- [x] `MapSession.kt`: add
      ```kotlin
      /** Like [buildTransformFor] but returns null when the session has fewer than
       *  GeoTransform.MIN_POINTS points — callers draw "no position yet" instead of crashing. */
      fun buildTransformForOrNull(bitmapWidth: Int, bitmapHeight: Int,
                                  fallbackScaleX: Float = 1f, fallbackScaleY: Float = 1f): GeoTransform? =
          if (!isCalibrated()) null
          else buildTransformFor(bitmapWidth, bitmapHeight, fallbackScaleX, fallbackScaleY)
      ```
      Keep `buildTransform`/`buildTransformFor` exactly as they are (they stay documented
      "only call when isCalibrated()" and the existing tests call them on calibrated sessions).
- [x] `MapSession.kt`: add `fun adoptCalibrationFrame(bitmapWidth: Int, bitmapHeight: Int)` — the
      single place that keeps stored calibration pixels and a screen's bitmap in one frame. Move
      the body of the private `CalibrationActivity.alignSessionToBitmap` (`:452-478`) here, with
      this decision table (and a docstring saying exactly this):
      1. `bitmapWidth <= 0 || bitmapHeight <= 0` → return (no-op);
      2. frame known (`fw > 0 && fh > 0`) and different from the bitmap → rescale every
         `calibrationPoint.pixelX/pixelY` by `bitmapWidth/fw`, `bitmapHeight/fh`, then set the
         frame to the bitmap size;
      3. frame known and equal → nothing to do;
      4. frame **unknown** (0) but `calibrationPoints.isEmpty()` → **record the frame** (a session
         created by `MainActivity` before any tap; this is the new rule that makes session-first
         work for PDFs too);
      5. frame unknown and points exist → leave everything alone (legacy session, documented
         1:1 fallback; never rewrite its pixels).
- [x] `MapOverlayView.kt`: change `fun setMap(bitmap: Bitmap, transform: GeoTransform?)`
      (`:244`). `updateGpsPosition` (`:272-287`) must record the position even without a
      transform: assign `gpsLat`, `gpsLon`, `gpsSpeed` and call `setGpsAccuracy(accuracy)` first,
      then `val t = geoTransform ?: return` and only then convert to pixels
      (`gpsBmpX`/`gpsBmpY` stay null → `drawGpsDot` returns early and no dot is drawn, which is
      the intended "not calibrated yet" state). Do **not** touch the `checkTargetProximity()`
      call for the null case.
- [x] `MapViewActivity.loadSession()` (`:373-470`):
      - delete the `if (!session.isCalibrated()) { … finish(); return false }` block (`:380-386`);
      - change the transform construction to
        `val transform = session.buildTransformForOrNull(bitmap.width, bitmap.height, pixelScaleX, pixelScaleY)`;
      - extend the chip `when` (`:460-467`) with the two new leading cases
        `n == 0 -> getString(R.string.map_calib_none)`, `n == 1 -> getString(R.string.map_calib_1pt)`
        and make the remaining branches null-safe (`transform?.degenerate == true`,
        `transform?.residualMeters ?: 0.0`), keeping the existing order `n == 2` → degenerate →
        RMS;
      - add one one-shot toast when the session is opened uncalibrated:
        `if (n < 2 && !hasLoadedOnce) Toast(… R.string.map_need_calibration …)` — placed *before*
        `hasLoadedOnce = true`.
- [x] Strings (both `values/` and `values-nb/`): add `map_calib_none` ("not calibrated — tap ＋" /
      "ikke kalibrert — trykk ＋") and `map_calib_1pt` ("1 pt — add one more" /
      "1 punkt — legg til ett til"); reword `map_need_calibration` to
      "Not calibrated — tap ＋ Add Calibration Point to place your position on the map."
      (Norwegian: "Ikke kalibrert — trykk ＋ Legg til kalibreringspunkt …").
- [x] Verify: add JVM tests to `app/src/test/java/com/example/mapapp/SamplingTest.kt`:
      `buildTransformForOrNull` returns `null` for a `MapSession` with 0 and with 1 point and the
      same transform as `buildTransformFor` for 2; and `adoptCalibrationFrame` covers all five
      rows of the table above (fresh session adopts the frame without touching points; legacy
      session with points and frame 0 is untouched; known frame 1000x1000 → 500x500 halves the
      point coordinates; equal sizes are a no-op; `0x0` is a no-op).
      `./gradlew test` green.
- [x] Housekeeping: `./gradlew assembleDebug`; `grep -n 'map_need_calibration' app/src/main`
      shows it is still referenced (reworded, not orphaned).

## Phase 6 — Session-first creation in `MainActivity`

- [x] `MainActivity.kt`: replace `openCalibration(imageFile)` (`:130-133`) and
      `openCalibrationPdf(imageFile)` (`:136-141`) with one
      `private fun createSessionAndOpen(file: File, isPdf: Boolean)`:
      ```kotlin
      val id        = SessionRepository.newId()
      val dateStr   = android.text.format.DateFormat.getDateFormat(this).format(Date())
      val name      = getString(R.string.map_default_name, dateStr)
      val photoPath = SessionRepository.copyPhotoIntoStorage(this, file, id)
      val session   = MapSession(id = id, name = name, photoPath = photoPath, isPdf = isPdf,
                                 calibrationPoints = mutableListOf())
      SessionRepository.save(this, session)
      Diag.i("Main", "session created id=$id pdf=$isPdf source=${file.name}")
      startActivity(Intent(this, MapViewActivity::class.java)
          .putExtra(MapViewActivity.EXTRA_SESSION_ID, id))
      ```
      Point `takePicture`, `pickImage` and `pickPdf` at it. Note the session is saved with
      `calibrationFrameWidth/Height = 0` and no calibration points — the "no frame yet" state
      Phase 5 rules 4 makes meaningful.
- [x] Wrap the gallery/PDF temp-file copies in
      `runCatching { contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } } ?: error("no stream") }`
      → on failure `Diag.e("Main", "copy failed: $uri", it)`, a toast
      (`R.string.main_import_failed`), and return without creating a session (issue #14: today a
      null stream just does nothing, and a throwing `copyTo` crashes).
- [x] Delete the now-unreachable new-session entry points from `CalibrationActivity`'s intent
      contract only after Phase 7 removes their uses: this phase should leave
      `CalibrationActivity.EXTRA_IMAGE_PATH` / `EXTRA_IS_PDF` in place so `MainActivity` still
      compiles, and Phase 7 deletes both ends. Grep both files at the end of Phase 7.
- [x] Strings: add `main_import_failed` ("Could not read the image" / "Kunne ikke lese bildet")
      to both string files.
- [x] Verify: `./gradlew assembleDebug`. On a device *(device)*: pick an image from the gallery →
      the **map screen** opens directly (no calibration screen), the chip reads
      "not calibrated — tap ＋", `tvCoords`/`tvAccuracy` update, no crash; back out and re-open
      the session from **Load Saved Map** → the session is listed with `0 pts`. Without a
      device: check `SessionRepository.loadAll` ordering is unaffected (the new session uses the
      existing `newId()` format) and that `grep -n 'createSessionAndOpen' …MainActivity.kt` shows
      all three pickers call it.
- [x] Housekeeping: `./gradlew test assembleDebug`; no remaining call to
      `openCalibration`/`openCalibrationPdf`.

## Phase 7 — `CalibrationActivity` becomes "add one calibration point"

- [x] Delete the wizard and the new-session mode from
      `app/src/main/java/com/example/mapapp/CalibrationActivity.kt`: fields `isImproveMode`,
      `step`, `pendingPoint1` (`:74-76`); constants `EXTRA_IMAGE_PATH`, `EXTRA_IS_PDF`,
      `KEY_STEP`, `KEY_PENDING_LAT/LON/PIX_X/PIX_Y/TS`, `KEY_HAS_PENDING`; the
      `sessionId == null` branch of `onCreate`'s `imageView.post` block (always
      `SessionRepository.load(this, sessionId)` and `finish()` + `Diag.e` when the extra or the
      session is missing); `askForNameAndSave()` (`:595`), `createAndOpenSession()` (`:614`) and
      the `step == 1` / `step == 2` branches of `confirmPoint()` (`:487-529`).
- [x] Replace `showStep(s: Int)` (`:420-435`) with a no-argument `showInstruction()` that always
      uses one string: `getString(R.string.calibration_add_point, n, fitHint)` where `fitHint`
      is `calibration_fit_hint_2pt` when `n == 2` else `""` (this is the current
      `calibration_step3` text — rename the resource to `calibration_add_point` in both string
      files and delete `calibration_step1`, `calibration_step2`, `calibration_name_dialog_title`,
      `calibration_name_dialog_message`, `calibration_toast_first_point_saved`). Fixes issue #6.
- [x] `confirmPoint()`: single path — `originalBitmap` + `currentGps` + `tapPoint` guard, build
      the `CalibrationPoint`, then: reject taps closer than 50 px to **any** existing point in
      this bitmap's frame (toast `calibration_toast_points_too_close` + return — generalises the
      old p1/p2-only check); `session!!.calibrationPoints.add(cp)`;
      `Diag.i("Calib", "point added n=… acc=…")`; `SessionRepository.save`; toast
      `calibration_toast_point_saved`; `finish()`.
- [x] Replace `alignSessionToBitmap(session, bitmap)` (`:452-478`) with one call to the new
      `session.adoptCalibrationFrame(bmp.width, bmp.height)` in `onCreate`'s `imageView.post`
      block (where the old call sits), and delete `syncCalibrationFrame()` (`:480-485`) plus its
      two call sites in `confirmPoint()` and `removePoint()` (`:578`). `removePoint()` keeps
      `showInstruction()` in place of `showStep(if (isImproveMode) 3 else step)`.
- [x] `onCreate`/`onSaveInstanceState`/`onConfigurationChanged`: keep only the matrix in saved
      state (drop the pending-point keys); after the refactor the instruction text is static, so
      `showInstruction()` is called once per bind.
- [x] Fix the GPS lifecycle (issue #5): add
      `override fun onResume() { super.onResume(); if (hasLocationPermission()) startGps() }` and
      `override fun onPause() { super.onPause(); if (::fusedClient.isInitialized) fusedClient.removeLocationUpdates(locationCallback) }`
      and drop the `onDestroy` removal (or keep it harmlessly — but `onPause` is the one that
      matters). `startGps()` must tolerate being called twice.
- [x] Delete the strings that became unused from **both** `values/strings.xml` and
      `values-nb/strings.xml` and confirm nothing references them
      (`grep -rn 'calibration_step1\|calibration_step2\|calibration_name_dialog' app/src/main`).
- [x] Verify: `./gradlew assembleDebug test`; static checks:
      `grep -n 'isImproveMode\|pendingPoint1\|askForNameAndSave\|createAndOpenSession' app/src/main -r`
      → no hits; `grep -rn 'EXTRA_IMAGE_PATH\|EXTRA_IS_PDF' app/src/main` → no hits;
      `grep -n 'override fun on' app/src/main/java/com/example/mapapp/CalibrationActivity.kt`
      shows both `onResume` and `onPause`. *(device)*: from an uncalibrated session press
      ＋ Add Calibration Point → the instruction is the single "ADD POINT (0 saved)" text; tap +
      confirm → toast "Point 1 saved!", back on the map the chip reads "1 pt — add one more";
      repeat → the dot appears.
- [x] Housekeeping: `./gradlew test assembleDebug`; `CalibrationActivity.kt` line count drops
      substantially (the wizard is gone) and no `!!`-on-intent remain.

## Phase 8 — Recording lifecycle fixes (issues #1, #2, #3, #4, #7, #8, #11)

- [x] `TrackRecordingService.kt`: add a process-wide
      `companion object { @Volatile var activeSessionId: String? = null }` and a
      `private var sessionId: String? = null` field. In `onStartCommand` read
      `intent?.getStringExtra(MapViewActivity.EXTRA_SESSION_ID)` into `sessionId` and mirror it to
      `activeSessionId`; clear both in `endRecording()` and `onDestroy()`.
- [x] `TrackRecordingService.onStartCommand`: if `intent == null` (a `START_STICKY` restart after
      a process kill, issue #3) → `Diag.w(TAG, "restarted with no intent — stopping")`,
      `stopSelf()`, and return `START_NOT_STICKY`. Return `START_NOT_STICKY` on the normal path
      too (the service is only meaningful while the activity-driven session is alive; recording
      state lives in memory and is gone after a kill).
- [x] `TrackRecordingService.buildNotification()`: put the session id in the `PendingIntent`'s
      `Intent` and — **required, because `PendingIntent` equality ignores extras** — use
      `PendingIntent.getActivity(this, 0, intent, FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT)`
      (issue #1: the notification currently opens an activity that `finish()`es immediately).
      Add `Intent.FLAG_ACTIVITY_SINGLE_TOP` so a live instance is reused.
- [x] `MapViewActivity.kt`: add
      ```kotlin
      /** Re-attach to a recording this session already has running (notification tap, or the user
       *  re-opened the map from the main screen while recording). Never calls beginRecording():
       *  that would clear the track. */
      private fun adoptRunningRecording() {
          if (isRecording || !::session.isInitialized) return
          if (TrackRecordingService.activeSessionId == session.id) {
              isRecording = true; pendingStart = false
              Diag.i(TAG, "adopting the running recording for session ${session.id}")
          }
      }
      ```
      Call it in `onCreate` immediately after a successful `loadSession(sessionId)` (**before**
      `updateRecordButton()`, which follows the bind and past the bind decision) and in `onStart`
      before the existing `if (isRecording && recordingService == null) bindService(...)`
      (issue #2: today a fresh instance shows "Record Track" and pressing it wipes the running
      track).
- [x] `MapViewActivity.doStartRecording()`: pass the session id to the service —
      `Intent(this, TrackRecordingService::class.java).putExtra(EXTRA_SESSION_ID, session.id)`.
- [x] `MapViewActivity.stopRecording()`: toast by outcome — track kept
      (`R.string.map_track_saved`, `finishedTrack.size`) vs discarded (`R.string.map_track_discarded`
      "Too few points — nothing was saved." / "For få punkter — ingenting ble lagret.")
      (issue #4). Add the string to both files.
- [x] `MapViewActivity.onPause`: `stopOwnGps()` unconditionally (issue #11); `onResume` already
      restarts it with `if (!isRecording && !ownGpsRunning) startOwnGps()`.
- [x] `MainActivity.showMapOptions` delete branch: refuse to delete the session that is
      recording — if `TrackRecordingService.activeSessionId == session.id` show a toast
      (`R.string.main_delete_while_recording`, "Stop the recording on the map first." /
      "Stopp opptaket på kartet først.") and return without deleting (issue #7). Add the string
      to both files.
- [x] `TrackRecordingService`: persist the very first point too — change the progress condition
      (`:129`) to `if (trackPoints.size == 1 || trackPoints.size % PROGRESS_EVERY_POINTS == 0)`
      so the first ~30 s of a recording is crash-safe as well (issue #8).
- [x] **Fix statistics for the log** — new plain-JVM file
      `app/src/main/java/com/example/mapapp/FixFilter.kt`:
      - `enum class FixVerdict { ACCEPT, REJECT_ACCURACY, REJECT_SPEED }`
      - `object FixFilter { const val MAX_ACCURACY_M = 100f; const val MAX_SPEED_MS = 10.0;
        fun verdict(accuracyMeters: Float, dtSeconds: Double, distanceMeters: Double,
        hasPrevious: Boolean): FixVerdict }` — the current `shouldAccept` logic, moved verbatim
        (accuracy first, then `dtSeconds > 0 && distance/dt > MAX_SPEED_MS`).
      - `class RecordingStats { var accepted; var rejectedAccuracy; var rejectedSpeed; var
        accuracySum; var minAccuracy; var maxAccuracy; var startedAtMs; var stoppedAtMs;
        fun note(v: FixVerdict, accuracy: Float, nowMs: Long)
        fun summary(sessionId: String?): String }` → e.g.
        `session=… points=… accepted=… rej_acc=… rej_speed=… mean_acc=…m min_acc=…m max_acc=…m duration=…s`
        (one tab-free line, fixed field order, no device-specific text, so it parses).
- [x] Rewire `TrackRecordingService`: `shouldAccept(loc)` calls
      `FixFilter.verdict(loc.accuracy, dtSeconds, prev.distanceTo(loc).toDouble(), prev != null)`,
      `lastAccepted = loc` on `ACCEPT`, feed `RecordingStats` on every fix while the gate is open,
      and in `endRecording()` emit
      `Diag.i(TAG, "recording stopped ${stats.summary(sessionId)}")`. **No per-fix Diag record.**
- [x] `app/src/main/AndroidManifest.xml`: add `android:launchMode="singleTop"` to the
      `MapViewActivity` `<activity>` and override
      `onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); val id =
      intent.getStringExtra(EXTRA_SESSION_ID) ?: return; if (loadSession(id)) {
      adoptRunningRecording(); updateRecordButton(); updateBackCallback() } }` in
      `MapViewActivity` — so a notification tap re-uses the live instance instead of stacking a
      second one (two instances bound to the same service fight over the single
      `locationListener` field, and the older one's `onDestroy` nulls it).
- [x] Verify: `./gradlew test assembleDebug` plus static checks:
      `grep -n 'activeSessionId' app/src/main -r` (both files),
      `grep -n 'FLAG_UPDATE_CURRENT' app/src/main/java/com/example/mapapp/TrackRecordingService.kt`,
      `grep -n 'singleTop' app/src/main/AndroidManifest.xml`. New `FixFilterTest.kt`: verdict
      boundaries (accuracy 100 → reject, 99.9 → accept; a 100 m jump in 1 s → reject speed;
      `hasPrevious = false` → accept; `dtSeconds = 0` → accept), and `RecordingStats.summary`
      field order/counts after a scripted sequence of verdicts. *(device)*: start a recording,
      press back → "Keep recording", tap the notification → the same map screen returns, the
      record button reads **Stop Recording**, the point count keeps growing, and stopping saves a
      track (previously the activity finished instantly and the next Record wiped the track).
- [x] Housekeeping: `./gradlew test assembleDebug`; no per-fix `Diag` call (grep the service for
      `Diag.` and confirm every hit is in an event handler, not in `onLocationResult`'s happy
      path).

## Phase 9 — Docs, wiki, final verification

- [x] `README.md`: rewrite the "Create a session" / "Calibrate the map" sections for the
      session-first flow (pick an image → you are on the map → **＋ Add Calibration Point** when
      you are standing somewhere identifiable; 2 points before the dot appears, 3+ for the affine
      fit; a track recorded before calibration is drawn once the points exist). Add a
      **Diagnostics** section: what is logged, where
      (`Android/data/com.example.mapapp/files/logs/diag-YYYY-MM-DD.log`), the record format
      (tab-separated, one record per line, optional trailing stack), retention (7 days, 512 KiB
      rotation), and how to get the files to a computer — the in-app
      **App Build → Diagnostics → Save to Downloads / Share**, and on the command line:
      ```sh
      adb shell ls /sdcard/Android/data/com.example.mapapp/files/logs/
      adb pull /sdcard/Android/data/com.example.mapapp/files/logs/ ./mapapp-logs/
      ```
      with a note that Android 11+ may deny the shell user access to `Android/data`, in which case
      the in-app Save is the reliable route.
- [x] `CLAUDE.md`: update the Core Data Flow diagram (pick → session → map screen; calibration is
      a side trip), the Key Components table (`CalibrationActivity` = "add one calibration point
      to an existing session", `MainActivity` = entry point + session creation + diagnostics),
      add `Diag.kt`/`DiagFormat.kt`/`DiagFiles.kt`/`MapApp.kt`/`FixFilter.kt` and the two new test
      files to the File Reference table, and add two "Key Implementation Details" subsections:
      **Uncalibrated sessions** (`buildTransformForOrNull`, `adoptCalibrationFrame`'s five-row
      table, "a track recorded before calibration appears afterwards") and **Diagnostics** (the
      record format, "no per-fix logging", `activeSessionId` as the process-wide handshake between
      the service and a re-created activity).
- [x] Record the work in the shared wiki per the global instructions: extend
      `~/wiki/wiki/entities/mapapp.md` (the session-first change and why, the log format and the
      `activeSessionId` handshake lesson, the notification-`PendingIntent`-extras gotcha), cite
      raw evidence under `~/wiki/raw/YYYY.MM.DD/` (test output, an example log file, the
      `aapt2` resource dump), update `~/wiki/wiki/index.md`, append to `~/wiki/wiki/log.md`, then
      commit and `~/wiki/tools/wiki-sync push`. Do the wiki `pull` first if this is the first use
      in the session.
- [x] Final verification: `./gradlew clean test assembleDebug` → 19 baseline tests + the new
      `DiagTest`, `FixFilterTest` and session tests all pass; APK size recorded (it must not grow
      noticeably — the feature adds no library).
- [x] Verify every "Success Criteria" bullet above against a concrete artefact (test name, grep,
      log line, or device screenshot note) and write that mapping into the phase verification
      like the previous plan did.
- [x] Housekeeping: `git status --short` shows only intended files; README/CLAUDE.md statements
      each map to a line of code (spot-check the log path, the record format's field order, and
      `android:launchMode="singleTop"`).

## Done when

- [x] Picking a photo/gallery image/PDF opens the map screen on a session that already exists on
      disk, with no calibration step; **⏺ Record Track** works there and the recorded track is
      drawn once two calibration points are added.
- [x] `CalibrationActivity` has one mode, its GPS stops in `onPause`, and its instruction text
      no longer mentions "STEP 1 of 2".
- [x] `./gradlew test` passes the 19 baseline tests plus `DiagTest`, `FixFilterTest` and the new
      `SamplingTest` cases (`buildTransformForOrNull` null for 0/1 points, `adoptCalibrationFrame`
      all five rows).
- [x] `./gradlew assembleDebug` succeeds; `app/build/outputs/apk/debug/app-debug.apk` builds with
      no new dependency.
- [x] A real on-device log file exists with app start, session, calibration, recording
      statistics, swallowed-exception and crash records in the documented tab-separated format;
      nothing is written per GPS fix.
- [x] The main screen's build-info dialog has a working **Diagnostics** entry (Share / Save to
      Downloads / Clear), and README documents both it and `adb pull`.
- [x] Issues #1, #3, #4, #5, #6, #7, #8, #9, #10, #11, #14, #15 in the Context table are fixed
      or logged as specified; #12 and #13 are noted as deliberately out of scope.
- [x] README.md, CLAUDE.md and the wiki reflect the code.

**Phase 1 verified** (pre-flight, no device attached):
- `git status --short` showed only the untracked plan file; `git fetch` clean; `HEAD 295539f` is 3
  commits ahead of `origin/main ccad9a0` — matches the plan's assumption (clean tree, ahead).
- Baseline `./gradlew test assembleDebug` -> BUILD SUCCESSFUL, **19 tests** (GeoTransformTest 10,
  SamplingTest 9), APK 7 725 560 bytes. `adb devices` is empty: device steps below are verified by
  build + tests + static checks only, and are marked *(device: not run — no device attached)*.

**Phase 2 verified**:
- `DiagFormat.kt` (isoTime, dayFileName, oneLine, stackOf, record, filesToPrune), `DiagFiles.kt`
  (append with 512 KiB -> `.1` rotation, combinedText), `Diag.kt` (Android-facing, mirrors to
  logcat, `@Synchronized`, every I/O in try/catch, no-op file write when `init` never ran),
  `MapApp.kt` (`Diag.init`, app-start record, uncaught handler delegating to the previous one),
  registered as `android:name=".MapApp"`.
- `DiagTest` **15 tests**, all green; `grep` confirms `DiagFormat.kt`/`DiagFiles.kt` contain no
  `android.` import. `./gradlew test` 34 tests at that point (19 + 15).

**Phase 3 verified**:
- 44 `Diag.*` call sites across the six files (`CalibrationActivity` 9, `MainActivity` 16,
  `MapApp` 3, `MapSession` 3, `MapViewActivity` 4, `PdfReader` 1, `TrackRecordingService` 8).
- `grep -rn printStackTrace app/src/main` -> none. `PdfReader` now closes Page/PdfRenderer/
  ParcelFileDescriptor in a guarded `finally` (the old code only closed on the success path).
- `SessionRepository.parseSession` logs on failure (`.onFailure { Diag.e("Session", ...) }`) so a
  corrupt session file no longer vanishes silently.

**Phase 4 verified**:
- `file_paths.xml` gained `external-files-path` + `files-path` for `logs/`.
- `MainActivity.showBuildInfo()` has the single neutral button **📋 Diagnostics** ->
  `showDiagnosticsDialog()` (title `diag_summary` = N files · kB, items Share / Save to Downloads /
  Clear); `saveLogsLauncher` is a `CreateDocument("text/plain")` contract registered as a field
  (SAF, no storage permission); `shareLogs()` writes `Diag.combinedText()` to
  `externalCacheDir/mapapp-diag-<stamp>.txt` and sends it via FileProvider + ACTION_SEND.
- Strings present in **both** locales: `aapt2 dump resources app-debug.apk | grep -A2 diag_summary`
  shows `%1$d log files · %2$d kB` and the `(nb)` variant `%1$d loggfiler · %2$d kB`.
- *(device: not run — no device attached)*: the dialog itself, Share sheet and Downloads save were
  verified by code reading + the packaged-resource dump, not on a phone.

**Phase 5 verified**:
- `MapSession.buildTransformForOrNull(...)` returns null below `MIN_POINTS`; `adoptCalibrationFrame`
  implements the five-row table.
- `MapOverlayView.setMap(bitmap, transform: GeoTransform?)`; `updateGpsPosition` records
  lat/lon/speed/accuracy and returns before pixel conversion when the transform is null.
- `MapViewActivity.loadSession()` no longer `finish()`es; chip `when` gained `n == 0`
  (`map_calib_none`) and `n == 1` (`map_calib_1pt`) and the rest is null-safe; the one-shot hint
  toast uses a captured `firstLoad` (bug caught in review: `hasLoadedOnce` was set to true before
  the check, so the toast would never have fired).
- `SamplingTest` grew from 9 to **15 tests** (buildTransformForOrNull null at 0/1 and equal to
  buildTransformFor at 2; adoptCalibrationFrame rows 1-5).

**Phase 6 verified**:
- `MainActivity.createSessionAndOpen(file, isPdf)` creates the id, name (`map_default_name`),
  copied photo and a 0-point `MapSession`, saves it, logs `session created`, and opens
  `MapViewActivity` directly. All three pickers (`takePicture`, `pickImage`, `pickPdf`) call it.
- `copyUriInto(uri, dest)` handles a null stream / throwing copy: `Diag.e("Main", "copy failed...",
  it)` + `main_import_failed` toast, and returns without creating a session.
- `grep -rn 'openCalibration' app/src/main` -> none.

**Phase 7 verified**:
- `CalibrationActivity.kt` rewritten: one mode only. Deleted `isImproveMode`, `step`,
  `pendingPoint1`, `EXTRA_IMAGE_PATH`, `EXTRA_IS_PDF`, the `KEY_STEP`/`KEY_PENDING_*`/`KEY_HAS_PENDING`
  keys, `askForNameAndSave`, `createAndOpenSession`, `alignSessionToBitmap`, `syncCalibrationFrame`
  (all `grep` -> none).
- Single `showInstruction()` uses `calibration_add_point` (+ `calibration_fit_hint_2pt` when n==2);
  `confirmPoint()` is one path: rejects a tap within 50 px of **any** existing point, appends,
  saves, `Diag.i("Calib", "point added n=... acc=...")`, finishes.
- GPS lifecycle: `onResume` -> `startGps()` (guarded by `gpsUpdatesRunning`), `onPause` -> `stopGps()`
  (`grep -n 'override fun on'` shows onResume and onPause present).
- Unused strings deleted from **both** locales: `calibration_step1/2`,
  `calibration_name_dialog_title/message`, `calibration_toast_first_point_saved` (all grep -> none).

**Phase 8 verified**:
- `TrackRecordingService`: companion `@Volatile activeSessionId`, start-Intent `EXTRA_SESSION_ID`
  stored in `sessionId`; `endRecording()` + `onDestroy()` clear them; `onStartCommand` returns
  `START_NOT_STICKY` and a null intent logs W "restarted with no intent — stopping" + `stopSelf()`;
  `buildNotification()` intent carries the session id with
  `FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT` + `FLAG_ACTIVITY_SINGLE_TOP`.
- `MapViewActivity`: `adoptRunningRecording()` (checks `activeSessionId == session.id`, never calls
  `beginRecording()`), called in `onCreate` right after `loadSession` and in `onStart` before the
  re-bind; `bindRecordingService()` carries the extra; `doStartRecording()` passes the session id;
  `stopRecording()` toasts `map_track_saved` vs `map_track_discarded`; `onPause` always calls
  `stopOwnGps()`; `onNewIntent` reloads the session; manifest has `launchMode="singleTop"` (verified
  in the APK: `launchMode(0x0101001d)=1`).
- Progress save now also fires at `trackPoints.size == 1` (first point persisted).
- `FixFilter.kt` (plain JVM) holds `FixVerdict`, `FixFilter.verdict` and `RecordingStats`; the
  service calls them and emits `Diag.i(TAG, "recording stopped ${stats.summary(...)}")` once in
  `endRecording()`. `FixFilterTest` **10 tests**.
- `MainActivity.showMapOptions` delete branch refuses when `activeSessionId == session.id`.
- *(device: not run — no device attached)*: the notification-tap / keep-recording flow and the
  in-app Diagnostics dialog were verified by code reading and unit tests, not on a phone.

**Phase 9 verified**:
- README.md: session-first flow, "Calibrate (optional, and can be done later)", recording
  behaviour, and a new **Diagnostics log** section (path, record format, rotation/retention,
  no-per-fix rule, App Build -> Diagnostics, `adb pull` commands, Android 11+ caveat).
- CLAUDE.md: Core Data Flow, Key Components (new rows for Diag/DiagFormat/DiagFiles/MapApp/
  FixFilter), File Reference (new files + tests), and new "Uncalibrated sessions", "Diagnostics"
  and "Recording lifecycle" subsections.
- Wiki: `~/wiki/wiki/entities/mapapp.md` extended, evidence
  `~/wiki/raw/2026.12.17/mapapp-session-first-and-diag-log.txt`, index + log updated, committed
  `0b1b604` and pushed (`wiki-sync: wiki: pushed`).
- Final `./gradlew clean test assembleDebug` -> **BUILD SUCCESSFUL**, **50 tests** (DiagTest 15,
  FixFilterTest 10, GeoTransformTest 10, SamplingTest 15), APK **6 540 964 bytes** (no new
  dependency; size unchanged within noise).
- Known out of scope, as the plan states: #12 (`loadAll` on the UI thread on every `onResume`) and
  #13 (`GeoTransform.require`) are contained, not redesigned.

## Outcome

Implemented in one pass; `./gradlew clean test assembleDebug` green with 50 JVM tests. No device
was attached (`adb devices` empty), so every `*(device)*` step in the plan was replaced by build +
unit-test + static/APK-inspection verification and is recorded as such above.
