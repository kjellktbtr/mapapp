# MapApp — Physical Map GPS

Android app (Kotlin) that georefences a photo of a paper map using GPS calibration points,
then shows a live position dot on the map.

## Key files
- GeoTransform.kt — coordinate math (pixel ↔ GPS, least squares)
- CalibrationActivity.kt — tap-to-calibrate with zoom/pan
- MapViewActivity.kt — live map + track recording (binds to TrackRecordingService)
- MapOverlayView.kt — custom View, draws map + GPS dot + tracks

## Build
Open in Android Studio and run on device. minSdk 24, targetSdk 34.
