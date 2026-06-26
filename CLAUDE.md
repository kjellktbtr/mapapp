# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Architecture Overview

This is an Android app that georefences a photo of a paper map using GPS calibration points, then shows a live position dot and recorded tracks on the map.

### Core Data Flow

```
MainActivity ──→ CalibrationActivity ──→ MapViewActivity
                              ↓
                        MapOverlayView
                              ↓
                        TrackRecordingService
```

### Key Components

| Component | Responsibility |
|-----------|----------------|
| **MainActivity** | Entry point, session picker, camera/gallery capture |
| **CalibrationActivity** | Tap-to-calibrate with zoom/pan/rotate, handles 2-point similarity or N-point least-squares fitting |
| **MapViewActivity** | Main navigation screen, track recording toggle, walk mode, owns GPS updates |
| **MapOverlayView** | Custom View drawing map, GPS dot, tracks; handles gestures (zoom, pan, rotate) |
| **TrackRecordingService** | Foreground service for GPS when screen is off; recording gate prevents accumulation |
| **GeoTransform** | Pixel ↔ GPS coordinate conversion; least-squares fitting |
| **MapSession** | Session data model (calibration points + tracks) |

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

#### 3. Matrix State Persistence

`MapOverlayView.getMatrixValues()` returns 9 floats representing the current transform. This is saved/restored to preserve zoom/pan/rotate across config changes.

---

## Build Commands

### Gradle Wrapper Location
The project uses `gradlew` (Unix) and `gradlew.bat` (Windows) in the root.

### Common Commands

```bash
# Build debug APK
./gradlew assembleDebug

# Run all tests (none present in this project)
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

**2-point fit**: Similarity transform (rotation + Y-axis reflection)
- Reflection required because pixel-Y goes DOWN while latitude goes UP
- Form: `e = -a, d = b`

**3+ points**: Full affine least-squares via Gaussian elimination

**Residual calculation**: RMS error in meters using 111,320 m/degree for latitude and longitude*cos(lat) for longitude.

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
Clamped to minimum 10 screen pixels for visibility.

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
| `MainActivity.kt` | Entry point, session browser |

---

## Development Notes

### GPS Accuracy Color Coding
- < 10m: Green (0xFF66BB6A)
- < 30m: Yellow (0xFFFFCA28)
- ≥ 30m: Red (0xFFEF5350)

### Permission Requirements
- `ACCESS_FINE_LOCATION` — Essential for GPS
- `FOREGROUND_SERVICE_LOCATION` — Keep GPS alive when screen off
- `POST_NOTIFICATIONS` (Android 13+) — Service notification
- `CAMERA` / `READ_MEDIA_IMAGES` — Photo capture

### Data Storage
Sessions stored in: `getExternalFilesDir(null)/sessions/maps/` as JSON files
