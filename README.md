# MapApp

An Android app for navigating with a photo of a paper map. Take a picture of any map, calibrate it against a couple of GPS points, and the app will show your live position, record your tracks, and guide you to a target location.

## How It Works

### 1. Create a session

On launch you get the main screen with three ways to create a session, plus **Load Saved Map (N)** for the sessions already on the device (with **Manage Maps** to open, rename or delete them):

- **Take a photo** of a paper map with the camera
- **Pick an image** from the gallery
- **Import a PDF** (first page is used)

### 2. Calibrate the map

Before navigation works, the app needs to know which GPS coordinates correspond to which pixels in your map image.

**Tap at least two known locations** on the map image, entering the GPS coordinates for each point. Two points use a similarity fit (rotation + scale) computed in a local metric frame: the pixel delta and the lat/lon delta are both converted to metres around the midpoint latitude (`k = cos(lat0)` on the longitude axis) before the rotation and scale are solved, so the result is as correct at 60 degrees north as it is on the equator. Three or more points switch to a full affine least-squares fit.

The calibration screen tells you a 2-point fit can only be as good as the two taps ("2-point fit — add a 3rd point for accuracy"); with three or more points the **Remove Point** dialog lists each point's own error (marked `HIGH` above 20 m and `!` above 5 m), and the map screen shows the overall RMS residual in metres. If the taps are (nearly) collinear the affine system is singular: the app falls back to the 2-point similarity fit over the first two points and says so ("collinear points — add a point off the line") instead of showing a meaningless residual.

The map image can be panned, zoomed, and rotated during calibration to make precise tapping easier.

### 3. Navigate

Once calibrated, open the session to enter the map view. Your **live GPS position** appears as a dot that is coloured by fix accuracy. Until the first accuracy figure arrives it is drawn in the neutral blue `#2979FF`:

| Colour | Accuracy |
|--------|----------|
| Green  | < 10 m   |
| Amber  | < 30 m   |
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

Each session is one JSON file plus a **copy** of its map image, both in the app's external files directory:

```
Android/data/com.example.mapapp/files/sessions/<id>.json        session: calibration points, waypoints, tracks
Android/data/com.example.mapapp/files/sessions/maps/<id>.<ext>  map image copy (.jpg/.png/.webp/.gif, or .pdf)
```

The photo, gallery pick or PDF is copied into `sessions/maps/` when the session is created (`SessionRepository.copyPhotoIntoStorage()` keeps the source extension), so the session keeps working after the original is deleted or the gallery entry is removed; deleting a session deletes both files. Writes are atomic (temp file, `fsync`, rename), and a running recording is written back roughly every 20 stored GPS points, so a process kill or a flat battery costs at most about half a minute of track.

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

### Build stamp

Every build embeds the moment and revision it was built from. The `generateBuildInfo` Gradle task writes `app/build/generated/buildinfo/res/values/build_info.xml` at **execution** time - not at configuration time, where the configuration cache would freeze the first date forever - and every resource merge (and `preBuild`) depends on it. The stamp therefore changes on every build by design, even when only the clock moved.

The one-line stamp (`Build <yyyy-MM-dd HH:mm> · <sha>`) is shown on the main screen; tapping it opens the **App Build** dialog with the full date, the git SHA plus a `clean`/`dirty` flag, and `versionName (versionCode)`. The map screen repeats the short stamp in its title.

### Permissions required at runtime

| Permission | Purpose |
|------------|---------|
| `ACCESS_FINE_LOCATION` | GPS position |
| `FOREGROUND_SERVICE_LOCATION` | Keep GPS alive when screen is off |
| `POST_NOTIFICATIONS` (Android 13+) | Foreground service notification |
| `CAMERA` | Take map photos |

The app requests these at the appropriate moment; no manual setup is needed. Picking an image or a PDF from storage needs **no** permission: the gallery and PDF buttons use the Storage Access Framework (`ActivityResultContracts.GetContent()`), which hands the app a one-shot content URI.
