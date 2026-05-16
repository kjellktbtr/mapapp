# MapApp

An Android app for navigating with a photo of a paper map. Take a picture of any map, calibrate it against a couple of GPS points, and the app will show your live position, record your tracks, and guide you to a target location.

## How It Works

### 1. Create a session

On launch you see a list of saved map sessions. Tap **New** to create one. You can:

- **Take a photo** of a paper map with the camera
- **Pick an image** from the gallery
- **Import a PDF** (first page is used)

### 2. Calibrate the map

Before navigation works, the app needs to know which GPS coordinates correspond to which pixels in your map image.

**Tap at least two known locations** on the map image, entering the GPS coordinates for each point. Two points use a similarity transform (rotation + scale); three or more switch to a full affine least-squares fit, and the calibration screen shows the RMS residual error in metres so you can see how well the points agree.

The map image can be panned, zoomed, and rotated during calibration to make precise tapping easier.

### 3. Navigate

Once calibrated, open the session to enter the map view. Your **live GPS position** appears as a blue dot. The dot colour reflects fix accuracy:

| Colour | Accuracy |
|--------|----------|
| Green  | < 10 m   |
| Yellow | < 30 m   |
| Red    | ≥ 30 m   |

**Pan, zoom, and rotate** the map freely with one and two fingers.

#### Walk mode

Tap **Walk Mode** to lock the map so it always faces the direction of travel — your position stays centred and the map rotates around you as you move. Tap again to return to free-pan mode.

#### Track recording

Tap **Record Track** to start recording your path. Recording continues even when the screen is off (via a foreground service). Tap **Stop Recording** to save the track; it is drawn on the map in all future sessions.

#### Navigation target

**Long-press** anywhere on the map to drop a target marker (amber dot). A dashed white line is drawn from your current position to the target, with the distance shown near your position. The line updates in real time as you move and works in both normal and walk mode.

- **Replace target**: long-press a new location
- **Remove target**: tap the amber marker
- **Auto-remove**: the target clears automatically when you come within 5 m

### Data storage

Sessions are stored as JSON files in the app's external files directory (`Android/data/com.example.mapapp/files/sessions/maps/`). The map image is referenced by path and is not copied.

---

## Building

### Requirements

- Android Studio (Hedgehog or newer) **or** a JDK 17+ with the Android SDK installed
- A connected Android device or emulator running Android 7.0+ (API 24+)
- The `ANDROID_HOME` environment variable pointing to your SDK, if building from the command line

### Build from the command line

```bash
# Clone the repo
git clone <repo-url>
cd mapapp

# Build a debug APK
./gradlew assembleDebug

# Build and install directly on a connected device
./gradlew installDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

### Build from Android Studio

1. Open the project root in Android Studio.
2. Let Gradle sync finish.
3. Select **Run › Run 'app'** (Shift+F10) to build and deploy to a connected device or emulator.

### Permissions required at runtime

| Permission | Purpose |
|------------|---------|
| `ACCESS_FINE_LOCATION` | GPS position |
| `FOREGROUND_SERVICE_LOCATION` | Keep GPS alive when screen is off |
| `POST_NOTIFICATIONS` (Android 13+) | Foreground service notification |
| `CAMERA` | Take map photos |
| `READ_MEDIA_IMAGES` | Pick images from gallery |

The app requests these at the appropriate moment; no manual setup is needed.
