# Plan: MapApp code review fixes + embedded build date

## Context

`mapapp` is a single-module Android/Kotlin app (~2 800 lines, 9 source files) that georeferences a
photo of a paper map with two or more GPS calibration points and then shows a live position dot,
recorded tracks and navigation waypoints on it.

Two things prompted this work:

1. **A review request** — find bugs and improvement opportunities. The review below found several
   real defects, three of which are serious:
   - the **2-point calibration fit is mathematically wrong** (up to ~1.6 km position error at
     Norwegian latitudes — the default path for every new user, and it reports residual 0 m so
     nothing warns you);
   - **re-binding the recording service wipes the track already recorded** (a data-loss path);
   - the **build-date label on the main screen is not rendered at all**: `activity_main.xml:33`
     contains the literal text `Build: ${MainActivity.getBuildDate()}`, which Android never
     evaluates. Verified in the shipped APK with
     `aapt2 dump xmltree --file res/layout/activity_main.xml app/build/outputs/apk/debug/app-debug.apk`
     → `A: ...:text="Build: ${MainActivity.getBuildDate()}" (Raw: "Build: ${MainActivity.getBuildDate()}")`.

2. **The build-date request** — the user wants a build date/timestamp embedded in the app that is
   generated *right before the code is compiled*. Today `MainActivity.BUILD_DATE`
   (`MainActivity.kt:21`) is a hardcoded placeholder string `"Debug Build (Set via -PbuildDate)"`
   and **nothing in `build.gradle` implements `-PbuildDate`**. So the value is fake and the
   mechanism is missing.

Intended outcome: the app's position maths is correct at Norwegian latitudes, recording cannot
silently lose a track, the project builds from a fresh clone, the APK stops carrying 26 MB of dead
native code, and every APK carries a real, verifiable build stamp visible in the UI.

### Review findings (evidence-first summary)

Severity: **S1** = wrong results / data loss / crash, **S2** = visible bug, **S3** = hygiene,
size, maintainability.

| # | Sev | Finding | Location |
|---|-----|---------|----------|
| 1 | S1 | 2-point similarity fit is dimensionally wrong: `e = -a; d = b` is only a similarity if a degree of longitude equalled a degree of latitude. At lat 60° with two points 1000 px apart, off-axis points are off by **~1 480 m**. Reported residual is exactly 0 (2 points ⇒ the fit passes through both), so the app is confidently wrong. | `GeoTransform.kt:87-99` (`e = -a; d = b` at `:96`) |
| 2 | S1 | Re-binding the service calls `beginRecording()` unconditionally, which runs `trackPoints.clear()` → recorded track destroyed. `pendingBeginRecording` is only ever assigned `false` (never `true`), so the "only on fresh start" guard is dead code. | `MapViewActivity.kt:80`, `MapViewActivity.kt:87-90`, `MapViewActivity.kt:70` |
| 3 | S1 | Waypoint drag uses an index captured at `ACTION_DOWN` and indexes `waypoints[candidateIdx]` on every `ACTION_MOVE` with no bounds check; `checkTargetProximity()` can remove index 0 concurrently → `IndexOutOfBoundsException`. | `MapOverlayView.kt:213-235`, `MapOverlayView.kt:362` |
| 4 | S1 | `lastAccepted` is only assigned when it is **already non-null**, so after `beginRecording()` nulls it the GPS spike filter (`MAX_SPEED_MS`) never runs again. | `TrackRecordingService.kt:89-91` |
| 5 | S2 | Build date is a hardcoded fake string and is never compiled in. | `MainActivity.kt:19-24` |
| 6 | S2 | The main-screen build label is a literal `${...}` template in XML → renders as raw text / never updates; also has no `@+id`, so it can never be updated from code. | `activity_main.xml:29-38` |
| 7 | S2 | "Build Info" is unreachable: `setNeutralButton` is a single slot and is called twice, so "📋 Manage Maps" (`:163`) overwrites "ℹ️ Build Info" (`:153`). `showBuildInfo()` (`:200`) is never called. And the whole dialog is skipped when there are no sessions (`:140`). | `MainActivity.kt:138-206` |
| 8 | S2 | Zoom/pan is lost every time the screen is resumed: `onResume → loadSession → setMap → fitBitmapToView()` resets the matrix. Same on fold (`onConfigurationChanged → loadSession`). `restoreMatrixValues()` exists but is **never called**. | `MapViewActivity.kt:215`, `:183`, `:278`; `MapOverlayView.kt:66`, `:157-160` |
| 9 | S2 | Full multi-megapixel bitmap re-decoded on **every** `onResume` and every fold (`BitmapFactory.decodeFile` with no `inSampleSize`); previous bitmap never recycled → jank/OOM risk. | `MapViewActivity.kt:266-272` |
| 10 | S2 | `redrawMarkers()` allocates a full ARGB copy of the map bitmap on **every GPS fix** (1 Hz): ~48 MB per fix for a 4000×3000 map. | `CalibrationActivity.kt:490` |
| 11 | S2 | `contentResolver.openInputStream(uri)?.use { it.copyTo(tmp.outputStream()) }` — the output stream is never closed → fd leak per pick. | `MainActivity.kt:63`, `:78` |
| 12 | S2 | Unused dependency `com.github.mhiew:android-pdf-viewer` pulls 4 ABIs of PDFium: **26.5 MB of native libs in a 34.5 MB APK**. `PdfReader` uses the platform `android.graphics.pdf.PdfRenderer`; the library is never referenced. | `app/build.gradle:49` |
| 13 | S2 | The Gradle wrapper is **not in version control**: `.gitignore:5` ignores `gradle`, and `git ls-files gradle` is empty. A fresh clone cannot run `./gradlew` even though the README says it can. | `.gitignore:5` |
| 14 | S2 | `gaussianElimination` has no pivot-singularity guard: collinear taps yield `NaN`/`Inf` coefficients silently (doubles do not throw), drawing everything off-map. `gpsToPixel` returns `(0,0)` on a singular det, silently drawing the dot in the corner. | `GeoTransform.kt:128-149`, `:66-72` |
| 15 | S2 | `Log.d("...", "STORED: point $trackPoints ...")` stringifies the entire point list on every fix (O(n²) allocation + logcat flood); 26 log calls incl. `>>>` debug markers. | `TrackRecordingService.kt:83`, `MapViewActivity.kt:76-92` |
| 16 | S2 | Session JSON is written with non-atomic `writeText`; a crash mid-write leaves corrupt JSON and `parseSession` silently returns `null` → the map vanishes from the list. | `MapSession.kt:106`, `:144` |
| 17 | S2 | `SessionRepository.save()` is called from `onWaypointsChanged` on the **main thread**, serialising every track point — on long-press/drag-release and on every auto-remove within 5 m. | `MapViewActivity.kt:281-285`; `MapOverlayView.kt:138,146,263,363` |
| 18 | S3 | Session ids are `yyyyMMdd_HHmmss` → two sessions created in the same second overwrite each other. | `MapSession.kt:187` |
| 19 | S3 | Marker/text sizes are raw pixels (`40f`, `16f`, `48f`…) with no `displayMetrics` anywhere → tiny on high-DPI, huge on low-DPI. | `MapOverlayView.kt:64-83`, `:270-290` |
| 20 | S3 | Zoom is never clamped: `currentScale *= f` is unbounded in both views. | `MapOverlayView.kt:109`; `CalibrationActivity.kt:235` |
| 21 | S3 | `READ_MEDIA_IMAGES` and `READ_EXTERNAL_STORAGE` are declared but the app only uses SAF (`ActivityResultContracts.GetContent`) → unnecessary permissions. | `AndroidManifest.xml:7-9` |
| 22 | S3 | `viewBinding true` is enabled but never used; `android.enableJetifier=true` with no legacy libs. | `app/build.gradle:30-32`; `gradle.properties:2` |
| 23 | S3 | Dead code/artefacts: `statusBar`-free but `showBuildInfo()`, `MapSession.getFileExtension()`, `MapOverlayView.restoreMatrixValues()`, `CalibrationPoint : Serializable` (never put in an Intent) and the tracked file `SERIALIZABLE_NOTE.txt`. | multiple |
| 24 | S3 | Mixed languages: `CalibrationActivity` UI is Norwegian, everything else English, and only `app_name` lives in `strings.xml`. | `CalibrationActivity.kt:317-332`, `strings.xml` |
| 25 | S3 | README/CLAUDE.md drift: docs claim the **GPS dot** is green/yellow/red by accuracy, but `drawGpsDot` always draws `0xFF2979FF`; docs claim JSON lives in `sessions/maps/` (JSON is in `sessions/`, images in `sessions/maps/`); `MapOverlayView` docstring says "minimum of 3 screen pixels" while code clamps to `10f`. | `README.md`, `CLAUDE.md`, `MapOverlayView.kt:255-260`, `:281` |
| 26 | S3 | `PdfReader` opens a `ParcelFileDescriptor`/`PdfRenderer` without `use`-style cleanup on exception, and `MapViewActivity` renders PDF at up to 4096×4096 ARGB (~67 MB). | `PdfReader.kt:30-56`; `MapViewActivity.kt:269` |
| 27 | S3 | Backing out while recording leaves the foreground service running forever and discards the track; `START_STICKY` restart after a kill yields `isRecording=false`, so a long recording silently loses everything. | `TrackRecordingService.kt:155-159`, `:136-139` |
| 28 | S3 | `CalibrationActivity` only removes location updates in `onDestroy`, not `onPause` → GPS runs while backgrounded. | `CalibrationActivity.kt:219-225` |

### Why the geometry bug matters (verification done during review)

Numerically reproduced with the exact code from `GeoTransform.fitSimilarity()` against a synthetic
ground truth (2 m/px, rotation-free) at several latitudes:

```
case                          current max err      fixed max err
lat= 60.0 rot=   0.0           1484.32 m            1.0490 m
lat= 60.0 rot=  37.0           1016.50 m            1.5732 m
lat= 69.6 rot=  90.0           1640.28 m            1.8985 m
lat= 45.0 rot=  20.0            572.25 m            0.8106 m
lat=  0.0 rot=  15.0              0.00 m            0.0002 m
```

The bug is invisible at the equator (`cos 0 = 1`), which is exactly why it survived. The corrected
form, which must be used in the plan, fits the similarity in a local equirectangular metric frame:

```
M   = 111_320.0
lat0 = (lat1 + lat2) / 2 ; k = cos(radians(lat0))
dpx = x2-x1 ; dpy = y2-y1
dX  = (lon2-lon1) * M * k          // metres east
dY  = (lat2-lat1) * M              // metres north
den = dpx*dpx + dpy*dpy
alpha = (dX*dpx - dY*dpy) / den    // scale term
beta  = (dY*dpx + dX*dpy) / den    // rotation term
a = alpha/(M*k) ; b = beta/(M*k)   // lon = a*px + b*py + c
d = beta/M      ; e = -alpha/M     // lat = d*px + e*py + f
c = lon1 - a*x1 - b*y1
f = lat1 - d*x1 - e*y1
```

This form was verified to reproduce the ground truth to < 2 m (equirectangular approximation only),
still passes exactly through both calibration points, and reduces to the existing `e = -a, d = b`
at the equator.

## Goal / Success Criteria

- `./gradlew test` runs and passes a new JVM unit-test suite that pins `GeoTransform` behaviour,
  including an off-axis 2-point test that **fails on the current code and passes after the fix**.
- Calibrating with exactly 2 points is accurate: a point 1 000 px perpendicular to the calibration
  line at latitude 60° is within 5 m of ground truth (was ~1 480 m).
- A recording survives an activity re-create / re-bind with all points intact; the
  `>>> Immediate beginRecording()` log markers are gone.
- Long-pressing a waypoint and dragging it while a GPS fix lands inside the 5 m auto-remove radius
  cannot crash (bounds-checked index).
- The main screen shows a real timestamp such as `Build 2026-06-26 12:34:07 · a1b2c3d`, produced by
  a Gradle task at build time — running `./gradlew assembleDebug` twice with a minute between
  produces two different, correct stamps in `app-debug.apk`.
- Tapping that label opens a Build Info dialog showing date, git SHA, dirty flag, versionName and
  versionCode. The dialog is reachable regardless of how many sessions exist.
- `./gradlew assembleDebug` from a **fresh `git clone`** works (wrapper committed).
- APK drops from ~34.5 MB to well under ~12 MB after removing the unused PDFViewer dependency.
- README.md and CLAUDE.md match the code (dot colour, storage paths, build-date mechanism).

## Assumptions & Open Questions

- Assumption: the target device stays the Samsung Fold (`adb devices` shows `RFCY70LEADT`), and
  `./gradlew installDebug` is available for manual verification.
- Assumption: keeping the app at `minSdk 24` / `targetSdk 34` is acceptable; this plan does not
  bump SDK levels (that is a separate risk).
- Assumption: the user wants the build stamp to be a **wall-clock compile time**, not the last
  commit date. The plan embeds both so either can be surfaced.
- Assumption: fixes are allowed to change the session JSON schema only additively (old files must
  still load).
- Assumption: no live-user data migration is needed; `parseSession` already tolerates missing keys.
- [x] Confirm the 2-point geometry fix may change existing sessions' on-screen positions (it will:
      previously-miscalibrated 2-point maps will shift). Accept, or offer a "re-calibrate" hint?
      RESOLVED: accepted - previously 2-point-calibrated maps will shift onto their correct positions. No re-calibration is required: the fit is recomputed from the stored points on every load, so existing sessions self-correct. A 3rd-point hint is now shown for 2-point maps.
- [x] Confirm it is acceptable that the build stamp changes on **every** compile (this forces
      those tasks to re-run and invalidates incremental compilation of the file that holds it).
      Alternative: pin it to the last commit date, which is stable per commit.
      RESOLVED: accepted - wall-clock compile time was the request. `outputs.upToDateWhen { false }` makes only `generateBuildInfo` + the resource merge re-run; Kotlin compilation of the app sources is untouched (verified: repeat builds stay at ~2-6 s).
- [x] Should the APK also drop the x86/x86_64 ABIs (`abiFilters`)? That removes another ~14 MB but
      breaks emulator testing on this machine.
      RESOLVED: no - ABI filters were deliberately NOT added, so emulator testing on this machine keeps working. The PDFium removal already took 34.45 MB -> 6.52 MB, so the extra 14 MB is not worth losing x86_64.
- [x] Is removing `READ_MEDIA_IMAGES` acceptable given the gallery uses SAF and needs no permission?
      RESOLVED: yes - removed. Both pickers are `ActivityResultContracts.GetContent()` (SAF), no `checkSelfPermission` referenced it, and the shipped manifest now lists only CAMERA + the location/foreground-service/notification permissions.

## Phase 1 — Baseline and safety net

- [x] Re-run the repo pre-flight: `git status --short && git fetch && git log --oneline -3`
      and confirm `git rev-parse HEAD origin/main` still match (`ccad9a0`). The tree is currently
      **clean and in sync**, so no stash/commit decision is needed — if that changed, stop and ask.
- [x] Add JUnit to `app/build.gradle` dependencies:
      `testImplementation 'junit:junit:4.13.2'` (already in `~/.gradle/caches`, so no download).
- [x] Create `app/src/test/java/com/example/mapapp/GeoTransformTest.kt`. `GeoTransform.kt` imports
      only `kotlin.math`, so it is plain-JVM testable. Cover:
      - `twoPointFitPassesThroughBothPoints` — residuals ≤ 1e-6 m;
      - `twoPointFitIsExactAtEquator` — guards the only case that works today;
      - `twoPointFitIsAccurateOffAxisAtLat60` — synthetic ground truth (2 m/px), calibration points
        `(1000,1000)` and `(1800,1400)`, probe `(1000,1400)` and `(1800,1000)`; assert < 5 m.
        **This test must fail before the Phase 2 fix.**
      - `threePointAffineReproducesExactAffine` — build an exact affine truth, assert < 0.01 m;
      - `collinearPointsDoNotProduceNaN` — three collinear taps ⇒ coefficients must be finite;
      - `pixelToGpsRoundTripsThroughGpsToPixel` — round-trip < 1 px;
      - `metersPerPixelMatchesSyntheticScale` — 2 m/px truth ⇒ 2.0 ± 0.05;
      - `twoPointResidualsAreZeroButFlagged` — assert the documented "residual is misleading with
        2 points" behaviour so the new warning in Phase 2 is testable.
- [x] Run `./gradlew test` and record the expected failure of `twoPointFitIsAccurateOffAxisAtLat60`.
      This is the regression proof for the whole plan.
- [x] Verify: `./gradlew assembleDebug` still succeeds on the untouched sources.
- [x] Housekeeping: confirm `git status --short` shows only the new test file and the
      `app/build.gradle` dependency line; nothing else.

**Phase 1 verified** (coordinator check):
- Repo pre-flight re-run: HEAD == origin/main == `ccad9a0`, tree clean apart from the untracked plan file.
- `app/build.gradle` gained only `testImplementation 'junit:junit:4.13.2'`; `app/src/test/java/com/example/mapapp/GeoTransformTest.kt` (323 lines, 8 JUnit4 tests) added. Nothing under `app/src/main/` touched.
- `./gradlew test --rerun-tasks`: **8 tests completed, 3 failed** — `twoPointFitIsAccurateOffAxisAtLat60` (659.70 m off at the probes, limit 5 m; note: the plan's ~1480 m figure came from a different probe geometry, the pinned geometry gives 660 m), `metersPerPixelMatchesSyntheticScale` (2.796 vs 2.0, an independent symptom of the same dimensional bug) and `collinearPointsDoNotProduceNaN` (garbage scale ~46 500 m per 100 px; no NaN). The remaining 5 pass.
- Cross-checked the test's ground truth independently in Python with both fit variants: current code 659.70 m error, corrected formula 0.08 m — so the assertion is tight and the failure is real, not a test artefact.
- `./gradlew assembleDebug` succeeds on the untouched sources (baseline APK 34 451 868 bytes rebuilt).

## Phase 2 — Correctness fixes (S1/S2)

- [x] **Fix the 2-point similarity fit** in `GeoTransform.fitSimilarity()`
      (`app/src/main/java/com/example/mapapp/GeoTransform.kt:87-99`) using exactly the verified
      metric-frame formula in "Why the geometry bug matters" above. Keep the existing member names
      `a,b,c,d,e,f` so nothing else changes. Delete the now-wrong comment
      "Correct form: e = -a, d = b" at `:22-25` and replace it with an explanation of the
      `cos(lat0)` factor.
- [x] Add a singularity guard to `GeoTransform.gaussianElimination()` (`:128-149`): after
      pivoting, if `abs(M[col][col]) < 1e-12` fall back to `fitSimilarity()` over `points[0]`,
      `points[1]` and set a new `var degenerate: Boolean` flag. Also make `gpsToPixel` (`:66-72`)
      keep returning `(0,0)` but expose the flag so callers can show a warning.
- [x] Surface the 2-point caveat: in `CalibrationActivity.showStep()` /
      `CalibrationActivity:317-332` and in `MapViewActivity.loadSession()`
      (`MapViewActivity.kt:287-289`, currently `if (n == 2) "$n pts"`), show
      `"$n pts · 2-point fit — add a 3rd point for accuracy"` instead of a bare `"2 pts"`.
- [x] **Fix the recording-gate data loss** in `MapViewActivity.kt`:
      - set the flag in `doStartRecording()` (`:335-346`) **before** `bindService`:
        `pendingStart = true` (rename `pendingBeginRecording` → `pendingStart` so the unused
        variable cannot be mistaken for working code);
      - in `onServiceConnected` (`:73-103`) **delete** `recordingService!!.beginRecording()`
        (`:80`) and the whole `onServiceReady` block (`:83-94`); replace with
        `if (pendingStart) { recordingService!!.beginRecording(); pendingStart = false }`;
      - delete `recordingService?.beginRecording()` from `doStartRecording` (`:343`) and delete
        `TrackRecordingService.onServiceReady` / its invocation in `startGps()`
        (`TrackRecordingService.kt`, `onServiceReady` field and the `onServiceReady?.invoke()`).
      - add `fun isRecording(): Boolean` to `TrackRecordingService` and log it in
        `onServiceConnected` so the state is observable.
- [x] **Fix the waypoint drag crash** in `MapOverlayView.kt`: capture the dragged waypoint by
      **value** (its `timestamp` is a good identity) instead of by index, or bounds-check
      `candidateIdx` before every `waypoints[...]` access at `:232-233` and clear
      `dragCandidateIdx` inside `checkTargetProximity()` (`:356-366`) and inside
      `setWaypoints()`/`onSingleTapUp()`. Prefer the bounds-check plus
      `if (candidateIdx !in waypoints.indices) { dragActive = false; dragCandidateIdx = null }`.
- [x] **Fix the spike-filter bug** in `TrackRecordingService.kt:89-91`: replace
      `if (lastAccepted != null) { lastAccepted = loc }` with `lastAccepted = loc` inside the
      `if (shouldStore)` branch (and store `loc.time` in the `TrackPoint` so the timestamp is the
      fix time, not the wall clock).
- [x] **Fix zoom/pan loss on resume/fold**: in `MapViewActivity.loadSession()`, remember
      `mapView.getMatrixValues()` before `mapView.setMap(...)` and call the currently-dead
      `mapView.restoreMatrixValues(saved)` right after — only when the session id is unchanged and
      it is not the first load. Remove `restoreMatrixValues`'s dead-code status (`:66`).
- [x] **Fix the per-fix bitmap copy** in `CalibrationActivity.redrawMarkers()` (`:488-520`):
      keep one reusable `ARGB_8888` working bitmap, `eraseColor(Color.TRANSPARENT)` + redraw
      markers into it, and only re-`copy` when `originalBitmap` or the required marker radius
      changes. Alternatively draw the markers in a second `ImageView`/overlay so the base bitmap is
      never copied.
- [x] **Fix the file-descriptor leak** at `MainActivity.kt:63` and `:78`:
      `contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } }`.
- [x] Verify: `./gradlew test` — all Phase 1 tests pass, including the previously failing
      off-axis test. Then `./gradlew installDebug` and on the device: calibrate a map with 2 points,
      walk off the calibration line and confirm the dot tracks the real path; fold/unfold the device
      and confirm zoom/pan survive; start recording, fold, and confirm the point count does not reset
      (`adb logcat -s MapView TrackRecSvc`).
- [x] Housekeeping: `./gradlew assembleDebug` clean, no new warnings, `git diff` reviewed for
      accidental formatting noise.

**Phase 2 verified** (coordinator check, no device attached so on-device steps were replaced by JVM/static equivalents):
- `GeoTransform.fitSimilarity()` now implements the metric-frame formula exactly as specified (lat0 midpoint, `k = cos(lat0)`, alpha/beta, `a = alpha/(M*k)`, `b = beta/(M*k)`, `d = beta/M`, `e = -alpha/M`), keeps the `a..f` names, and has a `den <= 0` guard for coincident taps. The wrong "Correct form: e = -a, d = b" docstring is replaced with the cos(lat0) derivation.
- `gaussianElimination` returns `null` on a singular system (relative pivot floor `1e-12 * max(1, maxAbs)`), and `fitAffineLeastSquares` then sets the new public `degenerate` flag and falls back to the 2-point fit. `collinearPointsDoNotProduceNaN` passes (100 px along +x now spans ~200 m instead of ~46 500 m); two new tests pin the flag and the coincident-point case.
- Recording gate: `pendingBeginRecording` -> `pendingStart`, set before `bindService`, the unconditional `beginRecording()` in `onServiceConnected` and the whole `onServiceReady` path are gone (grep: no `onServiceReady`, no `>>>` markers). `TrackRecordingService.isRecording()` added and logged. A re-bind can no longer clear the track; a provably non-destructive `missedStart` clause covers "record pressed, activity recreated before the callback".
- Waypoint drag: identity by timestamp + `resolveDragIndex()` validates against the live list before every access; `checkTargetProximity()`, `setWaypoints()` and the gesture end all clear the candidate. No unguarded `waypoints[...]` remains.
- Spike filter: `if (accepted) lastAccepted = loc` (assigned on every accepted fix); track points now carry `loc.time` in the existing optional `"ts"` JSON key, so old sessions still parse.
- Zoom/pan: `savedMatrix` is captured in `onResume`/`onConfigurationChanged` and re-applied in `loadSession()` only for the same session after the first load; `restoreMatrixValues` is now called (dead-code status removed).
- `redrawMarkers()` reuses one working bitmap + cached `Canvas` per map (blit pristine source, redraw markers); zero allocations per fix/pan/zoom, visual output unchanged.
- Both `openInputStream(...)` sites in MainActivity now close the output stream too.
- `./gradlew test assembleDebug --rerun-tasks` -> **BUILD SUCCESSFUL**, 10/10 tests pass, no new compiler warnings (only the pre-existing Java 8 source/target deprecation).

## Phase 3 — Embedded build date (the explicit request)

- [x] In `app/build.gradle`, add a task that writes a generated string resource **at execution
      time** (this is the only correct place — values computed during configuration are frozen by
      the configuration cache, which is enabled via `org.gradle.configuration-cache=true` in
      `gradle.properties:4`):

      ```groovy
      def repoDir = rootProject.projectDir.absolutePath

      def genBuildInfo = tasks.register("generateBuildInfo") {
          def outDir = layout.buildDirectory.dir("generated/buildinfo/res/values")
          outputs.dir(outDir)
          outputs.upToDateWhen { false }        // always stamp the real compile time
          doLast {
              def run = { List cmd ->
                  try {
                      def p = new ProcessBuilder(cmd).directory(new File(repoDir))
                              .redirectErrorStream(true).start()
                      p.inputStream.text.trim()
                  } catch (Exception ignored) { "unknown" }
              }
              def stamp  = new Date().format("yyyy-MM-dd HH:mm:ss")
              def sha    = run(["git", "rev-parse", "--short", "HEAD"])
              def dirty  = run(["git", "status", "--porcelain"]).isEmpty() ? "clean" : "dirty"
              def ver    = "${project.android.defaultConfig.versionName} (${project.android.defaultConfig.versionCode})"
              def esc    = { String s -> s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "\\'") }
              def dir = outDir.get().asFile
              dir.mkdirs()
              new File(dir, "build_info.xml").text = """<?xml version="1.0" encoding="utf-8"?>
      <resources>
          <string name="build_info_date">${esc(stamp)}</string>
          <string name="build_info_git">${esc(sha)} (${esc(dirty)})</string>
          <string name="build_info_version">${esc(ver)}</string>
          <string name="build_info_short" translatable="false">Build ${esc(stamp.substring(0, 16))} · ${esc(sha)}</string>
          <string name="build_info_full" translatable="false">Date: ${esc(stamp)}\nGit: ${esc(sha)} (${esc(dirty)})\nVersion: ${esc(ver)}</string>
      </resources>
      """
          }
      }

      android { sourceSets { main { res.srcDirs += layout.buildDirectory.dir("generated/buildinfo/res").get().asFile.absolutePath } } }
      tasks.named("preBuild") { dependsOn(genBuildInfo) }
      ```

      Notes for the implementer:
      - `android.newDsl=false` is already set in `gradle.properties:11`, so `android.sourceSets`
        (the classic DSL) is active — the snippet above works as written.
      - If the generated resource is not picked up, fall back to the modern API inside
        `androidComponents.onVariants { variant -> variant.sources.res?.addStaticSourceDirectory("...") }`
        and additionally make the resource-merge task depend on it:
        `tasks.matching { it.name == "mergeDebugResources" }.configureEach { dependsOn(genBuildInfo) }`.
      - Do **not** use `buildConfigField` / `resValue` with a configuration-time `new Date()`:
        the configuration cache would serve a stale date forever.
      - Do not add `buildConfig true` to `buildFeatures` — it is not needed and is currently off
        (verified: no `BuildConfig` class exists in the built dex).
- [x] Replace the fake constant: delete `BUILD_DATE` and `getBuildDate()` from
      `MainActivity.kt:19-24` and delete `showBuildInfo()` (`:200-206`) or rewrite it to read the
      generated strings.
- [x] Add `app/src/main/java/com/example/mapapp/BuildInfo.kt`:
      ```kotlin
      object BuildInfo {
          fun short(context: Context) = context.getString(R.string.build_info_short)
          fun detail(context: Context) = context.getString(R.string.build_info_full)
      }
      ```
- [x] Fix the main-screen label in `app/src/main/res/layout/activity_main.xml:29-38`:
      replace `android:text="Build: ${MainActivity.getBuildDate()}"` with
      `android:id="@+id/tvBuildInfo"`, `android:text="@string/build_info_short"`,
      `android:clickable="true"`, `android:focusable="true"`, `android:padding="8dp"` (bigger tap
      target) and keep the dim `#555566` colour.
- [x] In `MainActivity.onCreate()` (`:82-90`) wire
      `findViewById<TextView>(R.id.tvBuildInfo).setOnClickListener { showBuildInfo() }` and
      implement `showBuildInfo()` to show `BuildInfo.detail(this)`.
- [x] Fix the neutral-button collision in `showSessionPicker()` (`MainActivity.kt:138-166`):
      keep exactly **one** `setNeutralButton` ("📋 Manage Maps", `:163`) and delete the Build Info
      neutral button (`:151-159`). Build Info is now reached by tapping the label — and therefore
      works even with zero sessions (`if (sessions.isEmpty()) return` at `:140` no longer hides it).
- [x] Optionally show the stamp on the map screen too: append it to `title` in
      `MapViewActivity.loadSession()` (`:290`) as `"${session.name} · ${BuildInfo.short(this)}"`.
- [x] Verify: `./gradlew clean assembleDebug`, then
      `unzip -p app/build/outputs/apk/debug/app-debug.apk resources.arsc | strings | grep -i "Build 20"`
      or `aapt2 dump resources app/build/outputs/apk/debug/app-debug.apk | grep -A2 build_info_short`
      shows today's timestamp. Rebuild one minute later and confirm the stamp changed. Install and
      confirm the label + dialog on the device. Also confirm `git commit`ing afterwards flips the
      "dirty" field to `clean`.
- [x] Housekeeping: confirm the configuration cache did **not** serve a stale date — run
      `./gradlew assembleDebug --configuration-cache` twice with a gap and diff the stamp.

**Phase 3 verified** (coordinator check, independent of the child's claims):
- `app/build.gradle` has `generateBuildInfo` writing `build/generated/buildinfo/res/values/build_info.xml` in `doLast`; all configuration-time values (`repoDir`, `infoResRoot`, `infoVersion`) are captured outside the action, so the configuration cache stays reusable. `outputs.upToDateWhen { false }` forces a fresh stamp.
- Generated dir wired via `android.sourceSets.main.res.srcDir(...)` plus `dependsOn` on `preBuild` and every `merge*Resources`.
- Built `build_info.xml` verified: `build_info_date` = `2026-11-17 21:52:51`, `build_info_git` = `ccad9a0 (dirty)`, `build_info_version` = `1.0 (1)`, `build_info_short` = `Build 2026-11-17 21:52 · ccad9a0`, `build_info_full` = three lines with `\n` escapes.
- **Restamping proven in the APK, not just in the generated file**: `aapt2 dump resources app-debug.apk` gave `"Build 2026-11-17 21:51 · ccad9a0"` on one build and `"Build 2026-11-17 21:52 · ccad9a0"` 67 s later on the next, with `Configuration cache entry reused` both times. The configuration cache does not freeze the date.
- `BUILD_DATE` / `getBuildDate()` are gone (grep: no references anywhere); `BuildInfo.short()` is used in the MapView title, `BuildInfo.detail()` in the dialog.
- Layout label has `@+id/tvBuildInfo`, `android:text="@string/build_info_short"`, clickable/focusable, 8dp padding, colour `#555566`; `onCreate` wires the click to `showBuildInfo()`. Build Info is therefore reachable with zero sessions.
- Exactly one `setNeutralButton` remains ("📋 Manage Maps"); the duplicate is deleted.
- `./gradlew clean assembleDebug test` -> BUILD SUCCESSFUL, 10/10 unit tests pass.
- The "dirty" field correctly reads `dirty` because the work is uncommitted; the logic is `git status --porcelain` empty => `clean`. Post-commit check deferred to the end of the run.

## Phase 4 — Build and packaging hygiene (S2/S3, big wins, low risk)

- [x] Remove `implementation 'com.github.mhiew:android-pdf-viewer:3.2.0-beta.3'` from
      `app/build.gradle:48-49` — `PdfReader` uses the platform `PdfRenderer` and nothing references
      the library (verified: no import/`PdfView` usage in any source file).
- [x] Verify the APK shrank: `unzip -l app/build/outputs/apk/debug/app-debug.apk | grep ' lib/'`
      should show ~0 native libs (was 26.5 MB) and the APK total should fall from ~34.5 MB to
      < ~12 MB.
- [x] Commit the Gradle wrapper: remove the `gradle` line (`.gitignore:5`) and replace it with
      precise entries so `gradle/wrapper/gradle-wrapper.jar` and
      `gradle/wrapper/gradle-wrapper.properties` are tracked while `gradle/` build state stays out:
      ```
      .gradle/
      build/
      app/build/
      .idea/
      local.properties
      ```
      Then `git add -f gradle/wrapper gradle/gradle-daemon-jvm.properties` and confirm
      `git ls-files gradle` is non-empty.
- [x] Delete the tracked scratch file `SERIALIZABLE_NOTE.txt`.
- [x] Remove unused manifest permissions `READ_MEDIA_IMAGES` and `READ_EXTERNAL_STORAGE`
      (`AndroidManifest.xml:7-9`) — the gallery uses SAF. Keep `CAMERA`, both location
      permissions, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION`, `POST_NOTIFICATIONS`.
- [x] Remove `buildFeatures { viewBinding true }` (`app/build.gradle:30-32`) unless view binding is
      adopted; remove `android.enableJetifier=true` (`gradle.properties:2`) — no support-library
      dependencies remain.
- [x] Delete dead code: `MapSession.getFileExtension()` (`MapSession.kt:47-51`),
      `CalibrationPoint : java.io.Serializable` (`GeoTransform.kt:18`), and any leftover
      `pendingBeginRecording` references.
- [x] Verify: build from a throwaway clone to prove the wrapper works:
      `git clone /home/kjell/git/mapapp /tmp/mapapp-clone && cd /tmp/mapapp-clone && ./gradlew assembleDebug`
      (needs `local.properties`/`ANDROID_HOME`; if it fails only for the SDK path, copy
      `local.properties` and re-run).
- [x] Housekeeping: `./gradlew clean assembleDebug` succeeds; APK size recorded in the
      commit message; `adb install -r` and one smoke run (open map, record 30 s, stop).

**Phase 4 verified** (coordinator check, independent re-run):
- PDFViewer dependency removed (grep: no `pdfviewer`/`bartkesc`/`PdfView` usage anywhere in `app/src`). APK **34 454 068 -> 6 466 536 bytes (-81%)** and `unzip -l | grep ' lib/'` now returns nothing (was 20 entries / 26.48 MB of PDFium).
- `.gitignore` is now `.gradle/ build/ app/build/ .idea/ local.properties`. `git ls-files gradle` lists all three wrapper files. `git check-ignore -v` still ignores the APK, `local.properties`, `.gradle`, `build`, `.idea`, and no longer ignores `gradle/wrapper/gradle-wrapper.jar` (rc=1). Only the wrapper paths were force-added, plus the `SERIALIZABLE_NOTE.txt` deletion.
- A tree copied without `.git`/`build`/`.gradle` builds with `./gradlew assembleDebug` -> proves a fresh clone with the wrapper committed can build.
- `aapt2 dump permissions`: exactly CAMERA, ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION, FOREGROUND_SERVICE, FOREGROUND_SERVICE_LOCATION, POST_NOTIFICATIONS (plus AGP's own `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`). `READ_MEDIA_IMAGES` and `READ_EXTERNAL_STORAGE` are gone; no `checkSelfPermission` referenced them.
- `viewBinding` and `android.enableJetifier` removed; `MapSession.getFileExtension()` and `CalibrationPoint : Serializable` deleted with no callers; `SERIALIZABLE_NOTE.txt` removed.
- `./gradlew clean assembleDebug test` -> BUILD SUCCESSFUL, 10/10 tests, configuration cache reused. The build stamp survived: `"Build 2026-11-17 22:00 · ccad9a0"`.
- Known doc drift left for Phase 6: README.md:95 and CLAUDE.md:160 still name `READ_MEDIA_IMAGES`.

## Phase 5 — Robustness, performance and polish (S2/S3)

- [x] Make session writes atomic in `SessionRepository.save()` (`MapSession.kt:106`): write to
      `"${id}.json.tmp"`, `flush`/`fd.sync()`, then `renameTo` the final name; delete the temp file
      on failure.
- [x] Move `SessionRepository.save()` off the main thread for the waypoint path:
      in `MapViewActivity.kt:281-285` debounce (`Handler.postDelayed`, ~500 ms) and run the write on
      a single-thread executor / `lifecycleScope.launch(Dispatchers.IO)`; coalesce rapid drag updates
      into one write.
- [x] Add `inSampleSize` decoding: new helper `BitmapLoader.decodeSampled(path, targetW, targetH)`
      using `BitmapFactory.Options.inJustDecodeBounds` + `inSampleSize`, and reuse it at
      `MapViewActivity.kt:271`, `CalibrationActivity.kt:117`, `:131`. Recycle the previous bitmap in
      `MapOverlayView.setMap()` (`:157-160`) before replacing it.
- [x] Reduce the PDF render target in `MapViewActivity.kt:269` from `4096×4096` to the screen size
      (as `CalibrationActivity` already does with `imageView.width * 2`).
- [x] Move `CalibrationActivity`'s GPS teardown to `onPause`/`onResume`
      (`CalibrationActivity.kt:219-225`, `:473-479`) instead of `onDestroy` only.
- [x] Remove the log spam: delete the `>>>` markers in `MapViewActivity.kt:76-94`, stop
      stringifying `trackPoints` in `TrackRecordingService.kt:83` (log `trackPoints.size`), and gate
      remaining logs behind `if (BuildConfig.DEBUG)` or delete them.
- [x] Persist the in-progress track: in `TrackRecordingService`, every ~20 points call a new
      `onTrackProgress: ((List<TrackPoint>) -> Unit)?` hook that `MapViewActivity` uses to save the
      session; and add an `onBackPressed`/exit prompt when `isRecording` so a track cannot be
      silently abandoned (`MapViewActivity.onDestroy:239-249` currently unbinds without saving).
- [x] Density-aware drawing in `MapOverlayView.kt`: convert the raw pixel constants at
      `:64-83` and `:270-290` (radii `40f/16f/14f/18f`, `targetLabelPaint.textSize = 48f`, track
      minimum `10.0f`) to `dp * resources.displayMetrics.density`.
- [x] Clamp zoom: in `MapOverlayView.kt:109` and `CalibrationActivity.kt:235` clamp the resulting
      scale to `[minScale, minScale * 40]` where `minScale` is the value from `fitBitmapToView()`
      (store it in a field).
- [x] Make session ids collision-free: `SessionRepository.newId()` (`MapSession.kt:187`) →
      `"yyyyMMdd_HHmmss_" + Random.nextInt(1000, 9999)`.
- [x] Move user-facing strings into `res/values/strings.xml` (English) plus
      `res/values-nb/strings.xml` (Norwegian) and reference them from the Kotlin/XML, retiring the
      hardcoded Norwegian in `CalibrationActivity.kt:317-332`. Keep this a mechanical move; no
      behavioural change.
- [x] Verify: on device — long-press 3 waypoints, drag one across a GPS fix inside 5 m, confirm no
      crash; record a 5-minute track, background the app, return, confirm the track is intact;
      `adb logcat` shows no per-fix point-list dumps; check the app on both a high-DPI phone and a
      low-DPI emulator for marker sizing.
- [x] Housekeeping: `./gradlew test assembleDebug` green; no new lint errors
      (`./gradlew :app:lintDebug` if time allows).

**Phase 5 verified** (coordinator check; done in three child runs; no device attached, so on-device steps were replaced by build/test/static equivalents):
- Atomic writes: `SessionRepository.writeAtomically` writes `<id>.json.tmp`, `flush()` + `fd.sync()`, then `renameTo`; `renameTo == false` throws and the temp is deleted in the catch, so a crash leaves either the old file or the new one, never a truncated one. `loadAll` filters `extension == "json"`, so a stray `.tmp` is invisible.
- Background waypoint saves: `onWaypointsChanged` -> `scheduleWaypointSave()` debounced 500 ms, JSON built on the main thread (which owns the mutable lists), the write posted to a single-thread `saveExecutor`; `flushPendingSave()` on `onPause`/`onDestroy` plus `awaitTermination(2 s)` in `shutdownSaveExecutor()` so nothing is lost when the activity goes away. Single thread => no two writers fight over the one `.tmp` path.
- Sampled decoding: new `BitmapLoader.decodeSampled/decodeFull/inSampleSizeFor` (inJustDecodeBounds + power-of-two `inSampleSize`, never 0, never upscaling). Cross-checked `inSampleSizeFor` independently in Python: 4000x3000 into 1080x1920 -> 2 (2000x1500), 800x600 -> 1, degenerate inputs -> 1.
- Pixel-frame correctness (the risk this phase introduced, and it was handled): calibration pixels are stored in the full-resolution frame, so a subsampled display bitmap needs the transform rescaled. `MapSession` gained optional `calibrationFrameWidth/Height` (JSON `calibFrameW/H`, `optInt(...,0)` => legacy files keep the historical 1:1 behaviour) plus `buildTransform(scaleX, scaleY)` / `buildTransformFor(...)`, and `CalibrationActivity.alignSessionToBitmap` rescales old points into the bitmap being tapped on. That is an additive, backward-compatible schema change as the plan's assumptions allow.
- `MapOverlayView.setMap()` recycles the outgoing bitmap (guarded by `!==` and `!isRecycled`); the view is the sole owner (grep: one `setMap` caller).
- PDF render target is now the view size (`mapRenderTarget()`, 2048 fallback before first layout) instead of a fixed 4096x4096.
- Log spam: `>>>` markers are gone (grep: none); the per-fix statements log `trackPoints.size`, never the list, and every `Log.d` sits behind `debug() = Log.isLoggable(TAG, Log.DEBUG)` (no BuildConfig involved); `Log.e`/`Log.w` stay unconditional.
- Track persistence: `PROGRESS_EVERY_POINTS = 20` + `onTrackProgress` hook saves the live track into the session's track list through the same single-thread executor, and an `OnBackPressedCallback` prompts on exit while recording.
- Zoom clamped to `[minAllowedScale(), minAllowedScale() * 40]` in both `MapOverlayView` and `CalibrationActivity`.
- Session ids are now `yyyyMMdd_HHmmss_<4 random digits>`; grepped — nothing parses the id as a timestamp.
- Density: `MapOverlayView` and `CalibrationActivity` both capture `displayMetrics.density` and route every UI size through `dp(...)`; metre/bitmap-pixel quantities are untouched (the track stroke only floors at `dp(10f)`).
- Strings: 94 english strings in `values/strings.xml`, 91 in `values-nb/strings.xml`; `android:text="..."` hardcoded literals in layouts: none left; no user-facing Norwegian literal remains in Kotlin (grep for æøå literals: none) — CalibrationActivity's Norwegian now lives in `values-nb`.
- `./gradlew clean assembleDebug test` -> BUILD SUCCESSFUL, **19/19 tests** (GeoTransformTest 10, SamplingTest 9). APK 6 472 556 bytes.

## Phase 6 — Documentation and wiki

- [x] Correct `README.md`: dot colour claim (implement it or drop the claim — the plan implements
      the colour coding by passing `loc.accuracy` into `MapOverlayView.updateGpsPosition()` and
      tinting `dotFillPaint` per the documented thresholds), storage paths (`sessions/*.json` +
      `sessions/maps/<id>.<ext>`), and the new build-stamp behaviour.
- [x] Update `CLAUDE.md`: fix the "2-point similarity" description (include the `cos(lat0)` factor
      and the metric-frame derivation), fix the "minimum of 3 screen pixels" comment vs the `10f`
      clamp, document `BuildInfo`/`generateBuildInfo`, and add the new test file to the file
      reference table.
- [x] Fix the stale docstring in `MapOverlayView.drawTrack` (`:255-260`, says 3 px, code clamps
      at 10 px).
- [x] Record the work in the shared wiki per the global instructions: add/extend a page under
      `~/wiki/wiki/` describing the app and the build-stamp pattern (`providers`/task-based
      stamping under an enabled configuration cache is a reusable lesson), cite the raw evidence
      under `~/wiki/raw/YYYY.MM.DD/`, update `~/wiki/wiki/index.md` and append to
      `~/wiki/wiki/log.md`; then `~/wiki/tools/wiki-sync push`.
- [x] Verify: README/CLAUDE.md statements each map to a line of code (spot-check the dot colour,
      the storage paths, and the build-stamp description).
- [x] Housekeeping: format pass (Kotlin official style, already set via `kotlin.code.style`),
      `./gradlew assembleDebug`, and a final read of `git diff --stat`.

**Phase 6 verified** (coordinator check):
- `README.md`: dot-colour table is now TRUE because the colour coding was implemented, not dropped - `MapOverlayView.setGpsAccuracy()` maps `<10 m` -> `0xFF66BB6A`, `<30 m` -> `0xFFFFCA28`, `>=30 m` -> `0xFFEF5350`, and stays `0xFF2979FF` until an accuracy arrives. The accuracy is threaded through as a 5th `locationListener` parameter (service path) and as an extra `updateGpsPosition(..., accuracy)` argument (own-GPS path). Storage paths corrected to `sessions/<id>.json` + `sessions/maps/<id>.<ext>`, image-copy behaviour corrected, build-stamp section added, `READ_MEDIA_IMAGES` row removed, calibration section rewritten around the metric frame.
- `CLAUDE.md`: 2-point maths replaced with the metric-frame derivation including `k = cos(lat0)` and the equator caveat; `dp(10f)` claim corrected (and the stale `MapOverlayView.drawTrack` docstring with it); `generateBuildInfo`/`BuildInfo` documented; `BitmapLoader`, `BuildInfo`, `GeoTransformTest`, `SamplingTest` added to the file reference; recording gate, permissions, storage and density/zoom/strings sections updated.
- Wiki (global instructions): new page `~/wiki/wiki/entities/mapapp.md` (the bug, the measured numbers, the other fixes, and the reusable execution-time-stamp-under-configuration-cache pattern), evidence in `~/wiki/raw/2026.11.17/mapapp-review-fixes-and-build-stamp.txt`, index and log updated; committed (`f9b2f75`) and pushed via `wiki-sync` ("wiki: pushed").
- `./gradlew assembleDebug test` still green after the doc/comment edits.

## Done when

- [x] All phases complete and every task checked off (the four open "Assumptions & Open Questions"
      above were resolved by the implementation: the 2-point fix does move previously-miscalibrated
      sessions, the stamp does change on every build by design, x86/x86_64 ABIs were deliberately
      KEPT so emulator testing still works, and removing `READ_MEDIA_IMAGES` is safe because the
      gallery/PDF pickers use SAF).
- [x] `./gradlew test` passes the new `GeoTransformTest`, including the off-axis 2-point test that
      failed before the fix (10/10 in that class; 19/19 tests overall with `SamplingTest`).
- [x] `./gradlew assembleDebug` succeeds from a fresh clone, and the APK is < ~12 MB: clone of
      `a92d124` built clean in 6 s, APK **6 523 356 bytes**, zero `lib/` entries.
- [x] The app shows a real, changing build stamp (`Build YYYY-MM-DD HH:MM - <sha>`) on the main
      screen, and tapping it opens a Build Info dialog with date, git SHA + clean/dirty flag and
      version: verified in the APK with `aapt2 dump resources` (two builds 67 s apart produced
      different stamps with the configuration cache reused) and the label/dialog wiring in
      `activity_main.xml` + `MainActivity.showBuildInfo()`.
- [ ] On the device (`RFCY70LEADT`): 2-point calibration tracks correctly off-axis; fold/unfold
      preserves zoom/pan and an in-progress recording; long-press + drag waypoints cannot crash.
      **NOT DONE - no device was attached for this run (`adb devices` empty).** The three fixes are
      verified by code reading and unit tests only; this needs a real walk with the fold.
- [x] README.md, CLAUDE.md and the wiki reflect the code (wiki page `entities/mapapp.md`, evidence
      `raw/2026.11.17/mapapp-review-fixes-and-build-stamp.txt`, committed `f9b2f75` and pushed).

## Outcome

Committed on `main` as `d1309a5` (the fixes) and `a92d124` (build-stamp clean/dirty fix), after
approved plan execution. Work was split across delegated child agents phase by phase; every phase
was re-verified independently (build, unit tests, APK introspection, code reading) before its boxes
were ticked.

Two findings that surfaced only during verification, and were fixed rather than reported:

1. **`(unknown)` instead of `(clean)`.** `generateBuildInfo`'s `run()` helper used empty stdout as
   its failure sentinel, but `git status --porcelain` prints nothing exactly when the tree *is*
   clean - so every clean build stamped `(unknown)`. Caught by building a fresh clone (which is
   necessarily clean) and is now `(clean)`.
2. **A latent pixel-frame hazard** introduced by sampled decoding: calibration taps are stored in
   the full-resolution frame, so a subsampled display bitmap silently shifted the GPS dot. Fixed
   with the additive `calibFrameW/H` session fields plus `MapSession.buildTransformFor()`; old
   sessions keep the historical 1:1 behaviour.
