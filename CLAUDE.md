# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Architecture Overview

This is an Android app that georefences a photo of a paper map using GPS calibration points, then shows a live position dot and recorded tracks on the map.

### Core Data Flow

```
MainActivity ── pick photo/gallery/PDF ──→ creates MapSession ──→ MapViewActivity
                                                                       ↑ ↓
                                                        CalibrationActivity (optional side trip)
                                                                       ↓
                                                               MapOverlayView
                                                                       ↓
                                                            TrackRecordingService
```

### Key Components

| Component | Responsibility |
|-----------|----------------|
| **MainActivity** | Entry point, **creates the session immediately** on photo/gallery/PDF pick (`createSessionAndOpen`), session picker, Build Info + **Diagnostics** dialog (share/save/clear log) |
| **CalibrationActivity** | Adds **one** calibration point to an existing session: tap + zoom/pan/rotate; there is no wizard/step mode and no session creation here |
| **MapViewActivity** | Main navigation screen, track recording toggle, walk mode, owns GPS updates; loads uncalibrated sessions too; adopts an already-running recording (`activeSessionId`) |
| **MapOverlayView** | Custom View drawing map, GPS dot, tracks; nullable `GeoTransform` (no dot until calibrated); gestures (zoom, pan, rotate) |
| **TrackRecordingService** | Foreground service for GPS when screen is off; recording gate prevents accumulation, progress callback persists a live track, `RecordingStats` summary logged on stop |
| **GeoTransform** | Pixel ↔ GPS coordinate conversion; metric-frame similarity (2 pts) and affine least squares (3+ pts) |
| **BitmapLoader** | Bounded (`inSampleSize`) and full decode of map images; keeps calibration pixels in the full-resolution frame |
| **BuildInfo** | Reads the build stamp `generateBuildInfo` writes into the generated string resources |
| **MapSession** | Session model (calibration points, waypoints, tracks, calibration pixel frame) + `SessionRepository` JSON persistence, photo copying, `buildTransformForOrNull`, `adoptCalibrationFrame` |
| **Diag / DiagFormat / DiagFiles** | On-device diagnostics log: daily `logs/diag-YYYY-MM-DD.log`, TAB-separated records, rotation at 512 KiB, 7-day retention; `DiagFormat`/`DiagFiles` are plain-JVM |
| **MapApp** | `Application`: `Diag.init(this)`, logs app start, installs an uncaught-crash handler that logs then delegates |
| **FixFilter / FixVerdict / RecordingStats** | Pure-JVM quality filter (accuracy/speed thresholds) and per-recording counters summarised when a recording stops |

### Critical Design Patterns

#### 1. Config Change Handling (Samsung Fold)

Both activities handle `configChanges` manually to survive fold/unfold:

```kotlin
android:configChanges="orientation|screenSize|smallestScreenSize|screenLayout|density|keyboardHidden|uiMode"
```

**Pattern**: Call `setContentView()` + re-bind views in `onConfigurationChanged()` instead of letting Android destroy/recreate. State lives in member variables.

#### 2. Recording Gate (TrackRecordingService)

Prevents silent accumulation between service start and actual recording:

```
Service running + isRecording=false  → live GPS dot only, no track points stored
Service running + isRecording=true   → GPS dot + track points accumulated
```

The Activity calls:
- `beginRecording()` — opens the gate, clears old points
- `endRecording()` — closes the gate, returns finished track
- `isRecording()` - tells "just started" from "re-bound to a live recording"

**`pendingStart`**: `doStartRecording()` sets it *before* `bindService()`, because
`recordingService` is still null then. `onServiceConnected()` opens the gate only when
`pendingStart` is set (or when the activity was recreated before the callback ran: `isRecording &&
!service.isRecording() && service.getTrack().isEmpty()`). A re-bind - fold/unfold, returning from
calibration - must never call `beginRecording()`, which would clear the recorded points.

**Crash safety**: the service invokes `onTrackProgress(points)` on the **first** stored point and
then every `PROGRESS_EVERY_POINTS` (20) points, i.e. roughly every 30-60 s of walking after that.
`MapViewActivity` copies the snapshot into the live track *inside* the session, so every write
path (progress, debounced waypoint save, final save) persists it; a killed process or flat
battery therefore costs at most ~half a minute of track, not the whole recording, and the very
first point is already on disk.

**Process-wide handshake**: `TrackRecordingService.activeSessionId` (companion `@Volatile`)
names the session being recorded. A freshly created `MapViewActivity` has `isRecording = false`
(that flag only survives via `savedInstanceState`), so `adoptRunningRecording()` checks
`activeSessionId == session.id` and sets `isRecording = true` *before* deciding whether to bind
or start; otherwise pressing Record would call `beginRecording()` and clear the in-progress
track. The service's start Intent carries `EXTRA_SESSION_ID`, and the notification's
`PendingIntent` uses `FLAG_UPDATE_CURRENT` (extras are ignored in PendingIntent equality);
`MapViewActivity` is `launchMode="singleTop"` and reloads the session in `onNewIntent`.

**Exit prompt**: while recording, `exitWhileRecordingCallback` (an `OnBackPressedCallback`)
intercepts back and offers **Stop & save** / **Keep recording**; it is enabled only while
`isRecording`, so back navigation is untouched otherwise. The service keeps collecting either
way, and the notification re-opens the map.

#### 3. Matrix State Persistence

`MapOverlayView.getMatrixValues()` returns 9 floats representing the current transform. This is saved/restored to preserve zoom/pan/rotate across config changes.

#### 4. Session-first creation and uncalibrated sessions

A picked photo/gallery image/PDF becomes a `MapSession` immediately (`MainActivity.createSessionAndOpen`)
with **zero calibration points** and `calibrationFrameWidth/Height = 0`; the map screen opens
straight away. Calibration is an optional action reachable from **＋ Add Calibration Point**.

- `MapSession.buildTransformForOrNull(...)` returns `null` when `!isCalibrated()` (fewer than
  `GeoTransform.MIN_POINTS`); `GeoTransform`'s constructor `require`s 2 points, so the non-null
  `buildTransformFor` must not be called for 0/1 points.
- `MapOverlayView.setMap(bitmap, transform: GeoTransform?)` accepts null. `updateGpsPosition`
  records lat/lon/accuracy first and returns before pixel conversion when the transform is null,
  so `gpsBmpX/gpsBmpY` stay null and `drawGpsDot()` draws nothing — the documented "no position
  yet" state. Tracks are stored in GPS coordinates and are drawn (via `drawTrack`) as soon as a
  transform exists, i.e. after the second calibration point.
- `MapSession.adoptCalibrationFrame(bitmapWidth, bitmapHeight)` keeps stored calibration pixels
  and the displayed bitmap in one frame. Decision table: (1) bitmap <= 0 → no-op; (2) frame known
  and different → rescale every point by `bitmap/frame`, record the new frame; (3) frame known
  and equal → no-op; (4) frame unknown (0) and **no points** → record the frame (a brand-new
  session); (5) frame unknown but points exist → leave alone (legacy session, 1:1 fallback).
- `MapViewActivity.loadSession()` no longer `finish()`es on an uncalibrated session; the
  top-right chip shows `not calibrated — tap ＋` (0 pts) / `1 pt — add one more`.

---

## Build Commands

### Gradle Wrapper Location
The project uses `gradlew` (Unix) and `gradlew.bat` (Windows) in the root.

### Common Commands

```bash
# Build debug APK
./gradlew assembleDebug

# Run the JVM unit tests (GeoTransformTest, SamplingTest, DiagTest, FixFilterTest)
./gradlew test

# Clean and rebuild
./gradlew clean assembleDebug

# Install on device
./gradlew installDebug
```

### Android Studio Commands
- **Run**: Shift+F10 (uses connected device/emulator)
- **Rebuild Project**: Build → Rebuild Project
- **Sync**: File → Sync Project with Gradle Files

---

## Key Implementation Details

When changes are done, evalulate if it should be added to this section of the documentation.

### GeoTransform Math

**Model**: Converts between map-image pixels and GPS coordinates:
```
longitude = a·px + b·py + c
latitude  = d·px + e·py + f
```

`a`, `b` are degrees of longitude per pixel, `d`, `e` degrees of latitude per pixel, `c`, `f`
are degrees (the origin offset). This is the model `pixelToGps()` implements:
`Pair(d*px + e*py + f, a*px + b*py + c)`.

**2-point fit**: similarity transform (rotation + scale + Y-axis reflection), fitted in a
**local metric frame**, not in degrees:

```
M    = 111_320.0                                     // metres per degree of latitude
lat0 = (lat1 + lat2) / 2
k    = cos(lat0)                                     // metres per degree of longitude / M
dX   = (lon2 - lon1) * M * k                         // metres east
dY   = (lat2 - lat1) * M                             // metres north
den  = dpx*dpx + dpy*dpy                             // pixel delta, dpx = px2-px1, ...
alpha = (dX*dpx - dY*dpy) / den                      // scale term along the pixel direction
beta  = (dY*dpx + dX*dpy) / den                      // rotation term

a =  alpha / (M * k)      b = beta  / (M * k)        // degrees of longitude per pixel
d =  beta  /  M           e = -alpha / M             // degrees of latitude per pixel
c = lon1 - a*px1 - b*py1     f = lat1 - d*px1 - e*py1   // pin point 1
```

`e = -alpha/M` is where the Y reflection lives (pixel-Y goes DOWN, latitude goes UP).

**Why a metric frame**: a one-pixel step covers the same ground distance in every direction on
the photo, but one degree of longitude covers `M*cos(lat)` metres while one degree of latitude
covers `M` metres. Fitting the rotation/scale directly on `(lat, lon)` - the old
`e = -a, d = b` form - mixes those two length units, which is only a similarity transform where
`cos(lat) == 1`, i.e. **at the equator**. At 60 degrees those coefficients are wrong by hundreds
of metres a few hundred pixels off the calibration line. The metric-frame form degenerates to
`e = -a, d = b` at the equator (`k == 1`), still passes exactly through both taps, and its
residual is 0 for both points by construction - which is why the UI warns about the missing 3rd
point instead of showing "±0.0 m".

Two degenerate cases set `GeoTransform.degenerate`: coincident taps (`den <= 0`, no scale) and a
singular affine solve.

**3+ points**: full affine least-squares via Gaussian elimination with partial pivoting; the
pivot floor is relative (`SINGULAR_PIVOT = 1e-12` times the matrix's largest entry, because the
normal-equation entries scale with the square of the pixel coordinates). If the taps are
collinear the solve returns null: `degenerate = true` and the 2-point metric-frame fit over the
first two points is used instead. `gpsToPixel()` returns `(0, 0)` and sets `degenerate` rather
than producing NaN/Infinity.

**Residual calculation**: RMS error in metres using 111,320 m/degree for latitude and
`111,320*cos(lat)` for longitude; `perPointResiduals` keeps the per-point errors (flagged HIGH
above 20 m, `!` above 5 m in the Remove Point dialog).

### Walk Mode vs Normal Mode

**Normal mode**: Map displays upright; user pans/zooms to explore

**Walk mode**: Map rotates to face direction of travel
```kotlin
matrix.reset()
matrix.postTranslate(-px, -py)          // Move GPS to origin
matrix.postScale(currentScale, currentScale)
matrix.postRotate(-bearingDeg)          // Rotate against bearing
matrix.postTranslate(width/2, height/2) // Center on screen
```

### Track Rendering Scale

Stroke width targets ~1.0 m on ground:
```
bitmapPxPerMetre = 1 / transform.metersPerPixel(refLat)
screenPxPerBitmapPx = currentScale
strokePx = 1.0 * bitmapPxPerMetre * currentScale
```
Clamped to a minimum of `dp(10f)` (10 dp, i.e. the same physical minimum thickness on every
device) so tracks stay visible when zoomed out. That floor is the only screen size in
`drawTrack` and the only value converted to dp: the computed part is derived from the map's own
metres-per-pixel and must stay in screen pixels. Both `maxOf(dp(10f), strokePx)` and the
`mpp <= 0` branch use it.

---

## File Reference

| File | Purpose |
|------|---------|
| `GeoTransform.kt` | Coordinate math, least-squares fitting |
| `CalibrationActivity.kt` | Tap-to-calibrate UI, zoom/pan gestures |
| `MapViewActivity.kt` | Main map screen, track recording, walk mode |
| `MapOverlayView.kt` | Custom drawing view, gesture handling |
| `TrackRecordingService.kt` | Foreground GPS service |
| `MapSession.kt` | Session model and JSON persistence |
| `MainActivity.kt` | Entry point, session browser, camera/gallery/PDF capture, Build Info dialog |
| `BitmapLoader.kt` | `decodeFull` (calibration frame), `decodeSampled` + `inSampleSizeFor` (bounded decode) |
| `BuildInfo.kt` | `short()`/`detail()` wrappers over the generated build-stamp strings |
| `PdfReader.kt` | First PDF page -> Bitmap via `PdfRenderer` |
| `app/src/test/java/com/example/mapapp/GeoTransformTest.kt` | JVM tests for the fits: exact 2-point at the equator, the off-axis lat-60 case, affine, collinear/coincident degeneracy |
| `app/src/test/java/com/example/mapapp/SamplingTest.kt` | JVM tests for `inSampleSizeFor`, `buildTransformFor` resampling, `buildTransformForOrNull`, `adoptCalibrationFrame` |
| `Diag.kt` | On-device diagnostics log writer (Android-facing): mirrors to logcat, appends to `logs/diag-YYYY-MM-DD.log`, never throws |
| `DiagFormat.kt` | Plain-JVM record formatting: one record per line `<iso>\t<level>\t<tag>\t<msg>[\t<stack>]`, `oneLine`, `stackOf`, `filesToPrune` |
| `DiagFiles.kt` | Plain-JVM file append with rotation at `maxBytes` and `combinedText` concatenation |
| `MapApp.kt` | `Application` subclass: `Diag.init`, app-start record, uncaught-exception handler |
| `FixFilter.kt` | Pure-JVM fix filter (`FixVerdict`, `FixFilter.verdict`) and `RecordingStats` summary counters |
| `app/src/test/java/com/example/mapapp/DiagTest.kt` | JVM tests for `DiagFormat` and `DiagFiles` (record layout, escaping, rotation, pruning) |
| `app/src/test/java/com/example/mapapp/FixFilterTest.kt` | JVM tests for filter boundaries and the `RecordingStats.summary` field order |

---

## Development Notes

### Build Stamp (`generateBuildInfo`)

`MainActivity` shows a one-line stamp (`Build yyyy-MM-dd HH:mm · <sha>`) that opens the **App
Build** dialog; `MapViewActivity` repeats it in the title. Both read
`R.string.build_info_short` / `build_info_full` via `BuildInfo`.

The strings do not exist in `src/main/res`: the `generateBuildInfo` task in
`app/build.gradle` writes `app/build/generated/buildinfo/res/values/build_info.xml`, and
`android.sourceSets.main.res.srcDir(infoResRoot)` adds that directory as a normal resource
source dir (`preBuild` and every `merge*Resources` depend on the task).

Three rules make it correct under `org.gradle.configuration-cache=true`:

1. **Stamp at execution time.** `def stamp = new Date()...` runs inside `doLast`. A
   configuration-time `new Date()` (or `buildConfigField`/`resValue`) is frozen by the
   configuration cache and would serve the first date forever.
2. **Everything the action needs is captured at configuration time as plain serialisable
   values** (`repoDir`, `infoValues`, `infoVersion`); touching `project`/`android` inside
   `doLast` breaks configuration-cache reuse.
3. **`outputs.upToDateWhen { false }`** - the task is never skipped, so every build re-stamps
   the real time even when nothing else changed. That is intended: the stamp differs on every
   build by design.

`BuildConfig` is not generated (`buildFeatures.buildConfig` is off) and is not used anywhere;
`TrackRecordingService` gates its per-fix debug logging on `Log.isLoggable(TAG, Log.DEBUG)`
instead.

### Density-Aware Drawing

`MapOverlayView` captures `displayMetrics.density` once and expresses every UI size in dp via
`dp(v) = v * density` - GPS dot radii, rings, halo, waypoint markers, hit radius, labels, dash
pattern, track stroke floor. Before this, all sizes were raw pixels: comfortable on a 1x
emulator, nearly invisible on a modern 2.75x phone. Sizes in bitmap pixels (the map frame) and in
metres on the ground stay unconverted.

### Zoom Clamping

`fitBitmapToView()` records the fit-to-view scale as `minScale`, so zoom is always within
`[minScale, minScale * MAX_ZOOM_FACTOR]` (`MAX_ZOOM_FACTOR = 40f`) in `MapOverlayView` and
`CalibrationActivity`. Pinch clamps the resulting scale (not the raw gesture factor), and
`restoreMatrixValues()` clamps a restored matrix rather than smuggling in an out-of-range zoom
from a differently sized screen.

### String Resources

All user-facing text lives in `values/strings.xml`, with a Norwegian translation in
`values-nb/strings.xml`. New strings go in both files (the build stamp strings are
`translatable="false"` and exist only in the generated file). Status text built in code uses
`getString(R.string...., args)`, never hardcoded English.

### GPS Accuracy Color Coding

`MapOverlayView.setGpsAccuracy()` recolours the dot fill; the ring stays white and the halo blue.
Before any accuracy figure arrives (or for NaN/negative) the fill is the neutral blue
`0xFF2979FF` (`DOT_COLOR_UNKNOWN`).

- < 10m: Green (0xFF66BB6A)
- < 30m: Amber (0xFFFFCA28)
- ≥ 30m: Red (0xFFEF5350)

The service's `locationListener` carries `loc.accuracy` as its 5th argument, and
`updateGpsPosition(..., accuracy)` forwards it; `MapViewActivity`'s own GPS callback does the
same, so the colour also updates when no recording is running.

### Uncalibrated sessions (recording before calibration)

Session-first flow: picking a map creates the session and opens `MapViewActivity` with zero
calibration points. Recording works there — `TrackRecordingService` stores plain lat/lon
(`TrackPoint`) and `MapOverlayView.onDraw` guards `transform != null` — so nothing is lost if
calibration happens later; the track appears once two points exist.

A session with 0 or 1 points has `transform == null`: the map renders, the coordinate/accuracy
readout updates, but no dot is drawn. `GeoTransform`'s `require(points.size >= MIN_POINTS)`
must never be reached in that state, which is why `buildTransformForOrNull` exists.

### Diagnostics (`Diag`)

- Files: `getExternalFilesDir(null)/logs/diag-YYYY-MM-DD.log` (fallback `filesDir/logs`),
  one record per line, TAB-separated: `<iso timestamp>\t<level>\t<tag>\t<message>[\t<stack>]`.
  Levels `I`/`W`/`E`. Rotation at `MAX_BYTES = 512 * 1024` to `<name>.1`; `KEEP_DAYS = 7`.
- **No per-fix records**: the per-fix path is behind `Log.isLoggable(TAG, Log.DEBUG)` only; the
  filter outcome is counted in `RecordingStats` and emitted **once** when a recording stops
  (`Diag.i("TrackRecSvc", "recording stopped ${stats.summary(...)}")`).
- `DiagFormat`/`DiagFiles` are plain JVM (no Android imports) so `DiagTest` runs without Robolectric.
- `MapApp` (registered as `android:name=".MapApp"`) initialises `Diag` and logs the app start
  (`BuildInfo.detail` + device model + SDK) and uncaught crashes.
- Export from the app: main screen → build stamp → **App Build → 📋 Diagnostics** (Share…, Save
  to Downloads… via SAF `CreateDocument`, Clear logs). FileProvider paths for the log dirs are in
  `res/xml/file_paths.xml`.
- Swallowed exceptions now log to `Diag.e`: `SessionRepository.parseSession` (was silently
  dropping a corrupt session), `writeAtomically`, `PdfReader` (was `printStackTrace`).
  Permission denials log to `Diag.w`.

### Recording lifecycle

- `TrackRecordingService.onStartCommand` returns `START_NOT_STICKY`; a null-intent sticky
  restart logs and calls `stopSelf()` rather than showing a recording notification with no state.
- `endRecording()` clears `activeSessionId`/`sessionId` and logs the stats summary.
- `stopRecording()` toasts `map_track_saved` or `map_track_discarded` depending on whether the
  track had >= 2 points.
- `MapViewActivity.onPause` always calls `stopOwnGps()`; `onResume` restarts it when not recording.
- Deleting the session being recorded is refused in `MainActivity.showMapOptions` (toast).

### Permission Requirements
- `ACCESS_FINE_LOCATION` — Essential for GPS
- `FOREGROUND_SERVICE_LOCATION` — Keep GPS alive when screen off
- `POST_NOTIFICATIONS` (Android 13+) — Service notification
- `CAMERA` - Photo capture
- No storage/media permission: the gallery and PDF pickers use SAF (`ActivityResultContracts.GetContent()`), so `READ_MEDIA_IMAGES` is gone from the manifest

### Data Storage
- JSON per session: `getExternalFilesDir(null)/sessions/<id>.json`
  (`MapSession`, calibration points, waypoints, tracks, `calibFrameW/H`)
- Map image: `getExternalFilesDir(null)/sessions/maps/<id>.<ext>` - the photo, gallery pick or
  PDF is **copied** in by `SessionRepository.copyPhotoIntoStorage()` (source extension preserved),
  never merely referenced; `delete()` removes JSON and image together.
- Writes go through `writeAtomically()` (temp file + `fd.sync()` + rename), so a crash cannot
  publish a truncated session that `loadAll()` would silently drop.
- Diagnostics log: `getExternalFilesDir(null)/logs/diag-YYYY-MM-DD.log` (see Diagnostics above).
