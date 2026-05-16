package com.example.mapapp

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.BitmapFactory
import com.example.mapapp.PdfReader
import java.io.File
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*

class MapViewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
        private const val KEY_IS_RECORDING = "is_recording"
        private const val KEY_IS_WALK_MODE = "is_walk_mode"
    }

    private lateinit var mapView:     MapOverlayView
    private lateinit var tvCoords:    TextView
    private lateinit var tvAccuracy:  TextView
    private lateinit var tvCalibInfo: TextView
    private lateinit var btnAddPoint: Button
    private lateinit var btnRecord:   Button
    private lateinit var btnWalk:     Button

    private lateinit var session: MapSession

    // ── Walk mode ─────────────────────────────────────────────────────────────
    private var isWalkMode = false

    // ── Navigation target (survives config changes) ───────────────────────────
    private var savedTargetLat: Double? = null
    private var savedTargetLon: Double? = null

    // ── Own GPS (used when not recording) ─────────────────────────────────────
    private lateinit var fusedClient: FusedLocationProviderClient
    private var ownGpsRunning = false

    private val locationRequest = LocationRequest.Builder(
        Priority.PRIORITY_HIGH_ACCURACY, 1500
    ).setMinUpdateIntervalMillis(750).build()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            val bearing = if (loc.hasSpeed() && loc.speed > 0.5f) loc.bearing else Float.NaN
            mapView.updateGpsPosition(loc.latitude, loc.longitude, bearing)
            tvCoords.text   = "%.6f°N   %.6f°E".format(loc.latitude, loc.longitude)
            tvAccuracy.text = "±%.0f m".format(loc.accuracy)
        }
    }

    // ── Track recording service ───────────────────────────────────────────────
    private var recordingService: TrackRecordingService? = null
    private var isRecording = false
    // Set to true in doStartRecording() so onServiceReady() knows
    // to call beginRecording() when the service is ready.
    private var pendingBeginRecording = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            recordingService = (binder as TrackRecordingService.LocalBinder).getService()
            android.util.Log.d("MapView", "Service connected")

            // Immediately begin recording since we're already connected and bound
            // This ensures the gate opens even if the callback timing is off
            android.util.Log.d("MapView", ">>> Immediate beginRecording() from onServiceConnected <<<")
            recordingService!!.beginRecording()
            pendingBeginRecording = false  // Clear the flag

            // Register callback for when the service is fully ready
            recordingService!!.onServiceReady = {
                android.util.Log.d("MapView", ">>> SERVICE READY CALLBACK INVOKED <<< pendingBeginRecording = $pendingBeginRecording")
                // Only begin recording on fresh start, not on re-bind
                if (pendingBeginRecording) {
                    android.util.Log.d("MapView", ">>> Calling beginRecording() <<<")
                    recordingService!!.beginRecording()
                    pendingBeginRecording = false
                } else {
                    android.util.Log.d("MapView", ">>> pendingBeginRecording is false, skipping beginRecording() <<<")
                }
            }
            recordingService!!.locationListener = { lat, lon, bearing ->
                mapView.updateGpsPosition(lat, lon, bearing)
                tvCoords.text = "%.6f°N   %.6f°E".format(lat, lon)
                val currentTrackSize = recordingService?.getTrack()?.size ?: 0
                if (isRecording) {
                    android.util.Log.d("MapView", "Live GPS: $lat, $lon, bearing=$bearing, track=$currentTrackSize pts")
                }
                mapView.setLiveTrack(recordingService!!.getTrack())
            }
            // Restore any already-recorded points (re-bind after config change)
            mapView.setLiveTrack(recordingService!!.getTrack())
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            android.util.Log.d("MapView", "Service disconnected")
            recordingService?.locationListener = null
            recordingService = null
        }
    }

    // ── Notification permission (Android 13+) ─────────────────────────────────
    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            doStartRecording()
        }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Restore state that must survive config changes not caught by
        // android:configChanges (e.g. language change, unexpected recreate).
        if (savedInstanceState != null) {
            isRecording = savedInstanceState.getBoolean(KEY_IS_RECORDING, false)
            isWalkMode  = savedInstanceState.getBoolean(KEY_IS_WALK_MODE,  false)
        }

        setContentView(R.layout.activity_map_view)
        bindViews()

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: run {
            finish(); return
        }
        if (!loadSession(sessionId)) return

        btnAddPoint.setOnClickListener {
            startActivity(Intent(this, CalibrationActivity::class.java).apply {
                putExtra(CalibrationActivity.EXTRA_SESSION_ID, session.id)
                putExtra(CalibrationActivity.EXTRA_MATRIX_VALUES, mapView.getMatrixValues())
            })
        }
        btnRecord.setOnClickListener { toggleRecording() }
        btnWalk.setOnClickListener   { toggleWalkMode()  }

        // Restore button visual state after recreate
        updateRecordButton()
        updateWalkButton()

        fusedClient = LocationServices.getFusedLocationProviderClient(this)

        if (isRecording) {
            // Re-bind to the still-running service (don't start a new one)
            val serviceIntent = Intent(this, TrackRecordingService::class.java)
            bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        } else {
            startOwnGps()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_IS_RECORDING, isRecording)
        outState.putBoolean(KEY_IS_WALK_MODE,  isWalkMode)
    }

    /**
     * Called instead of destroy+recreate when a listed configChange occurs
     * (fold/unfold, rotation, density change).
     *
     * We just re-inflate the layout and re-bind the views — all state variables
     * (isRecording, isWalkMode, service connection) remain intact in memory.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        savedTargetLat = mapView.getTargetCoords()?.first
        savedTargetLon = mapView.getTargetCoords()?.second
        setContentView(R.layout.activity_map_view)
        bindViews()

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: return
        loadSession(sessionId)

        // Restore button visuals
        updateRecordButton()
        updateWalkButton()

        // Re-attach walk mode and navigation target to the new mapView instance
        mapView.walkMode = isWalkMode
        val tLat = savedTargetLat; val tLon = savedTargetLon
        if (tLat != null && tLon != null) mapView.setTargetCoords(tLat, tLon)

        // Re-wire click listeners to new button instances
        btnAddPoint.setOnClickListener {
            startActivity(Intent(this, CalibrationActivity::class.java).apply {
                putExtra(CalibrationActivity.EXTRA_SESSION_ID, session.id)
                putExtra(CalibrationActivity.EXTRA_MATRIX_VALUES, mapView.getMatrixValues())
            })
        }
        btnRecord.setOnClickListener { toggleRecording() }
        btnWalk.setOnClickListener   { toggleWalkMode()  }

        // Re-wire service listener to new mapView instance
        recordingService?.locationListener = { lat, lon, bearing ->
            mapView.updateGpsPosition(lat, lon, bearing)
            tvCoords.text = "%.6f°N   %.6f°E".format(lat, lon)
            mapView.setLiveTrack(recordingService!!.getTrack())
        }
        // Show any already-recorded track points
        recordingService?.let { mapView.setLiveTrack(it.getTrack()) }
    }

    override fun onResume() {
        super.onResume()
        val id = intent.getStringExtra(EXTRA_SESSION_ID) ?: return
        loadSession(id)
        if (!isRecording && !ownGpsRunning) startOwnGps()
    }

    override fun onPause() {
        super.onPause()
        if (isRecording) stopOwnGps()
    }

    override fun onStart() {
        super.onStart()
        // Rebind if we were recording and got unbound (e.g. app was backgrounded)
        if (isRecording && recordingService == null) {
            val serviceIntent = Intent(this, TrackRecordingService::class.java)
            bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        super.onStop()
        // Intentionally do NOT unbind here — we want to keep the connection
        // across config changes and backgrounding while recording.
    }

    override fun onDestroy() {
        super.onDestroy()
        stopOwnGps()
        // Only truly detach on a real destroy (not a config-change recreate).
        // isChangingConfigurations() returns true during fold/rotate.
        if (!isChangingConfigurations()) {
            recordingService?.locationListener = null
            try { unbindService(serviceConnection) } catch (_: Exception) {}
        }
    }

    // ── Session ───────────────────────────────────────────────────────────────

    private fun loadSession(id: String): Boolean {
        val loaded = SessionRepository.load(this, id) ?: run {
            Toast.makeText(this, "Map session not found", Toast.LENGTH_LONG).show()
            finish(); return false
        }
        session = loaded

        if (!session.isCalibrated()) {
            Toast.makeText(this, "Add at least 2 calibration points first.", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, CalibrationActivity::class.java).apply {
                putExtra(CalibrationActivity.EXTRA_SESSION_ID, session.id)
            })
            finish(); return false
        }

        val photoFile = File(session.photoPath)
        val bitmap = if (session.isPdf) {
            PdfReader.readFirstPage(photoFile, maxWidth = 4096, maxHeight = 4096)
        } else {
            BitmapFactory.decodeFile(session.photoPath)
        } ?: run {
            Toast.makeText(this, "Map image not found", Toast.LENGTH_LONG).show()
            finish(); return false
        }

        val transform = session.buildTransform()
        mapView.setMap(bitmap, transform)
        mapView.setSavedTracks(session.tracks)

        val n = session.calibrationPoints.size
        tvCalibInfo.text = if (n == 2) "$n pts"
                           else "$n pts · ±%.1f m".format(transform.residualMeters)
        title = session.name
        return true
    }

    // ── Walk mode ─────────────────────────────────────────────────────────────

    private fun toggleWalkMode() {
        isWalkMode = !isWalkMode
        mapView.walkMode = isWalkMode
        updateWalkButton()
    }

    private fun updateWalkButton() {
        if (isWalkMode) {
            btnWalk.text = "🧭  Walk  ON"
            btnWalk.backgroundTintList = ColorStateList.valueOf(0xFF6A1B9A.toInt())
        } else {
            btnWalk.text = "🧭  Walk Mode"
            btnWalk.backgroundTintList = ColorStateList.valueOf(0xFF37474F.toInt())
        }
    }

    // ── Track recording ───────────────────────────────────────────────────────

    private fun toggleRecording() {
        if (isRecording) stopRecording()
        else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                doStartRecording()
            }
        }
    }

    private fun doStartRecording() {
        android.util.Log.d("MapView", "doStartRecording called - isRecording=$isRecording")
        android.util.Log.d("MapView", "Android version: ${Build.VERSION.SDK_INT}")
        android.util.Log.d("MapView", "Location permission check: ${ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION)}")
        android.util.Log.d("MapView", "Notification permission check: ${ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)}")

        isRecording = true
        stopOwnGps()

        val serviceIntent = Intent(this, TrackRecordingService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)

        // Call beginRecording() directly as a fallback - this ensures the gate
        // opens even if the service is slow or onServiceReady() never fires.
        // The service will call it again in onServiceReady(), but that's fine.
        recordingService?.beginRecording()

        updateRecordButton()
        Toast.makeText(this, "Recording — continues when screen is off.", Toast.LENGTH_SHORT).show()
    }

    private fun stopRecording() {
        android.util.Log.d("MapView", "stopRecording called - finishedTrack size = ${recordingService?.getTrack()?.size ?: 0}")
        isRecording = false

        val finishedTrack = recordingService?.endRecording() ?: emptyList()
        android.util.Log.d("MapView", "EndRecording returned ${finishedTrack.size} points")
        if (finishedTrack.size >= 2) {
            session.tracks.add(finishedTrack.toMutableList())
            SessionRepository.save(this, session)
            mapView.setSavedTracks(session.tracks)
        }
        mapView.setLiveTrack(emptyList())

        recordingService?.locationListener = null
        try { unbindService(serviceConnection) } catch (_: Exception) {}
        recordingService = null
        stopService(Intent(this, TrackRecordingService::class.java))

        startOwnGps()
        updateRecordButton()
        Toast.makeText(this, "Track saved (${finishedTrack.size} points).", Toast.LENGTH_SHORT).show()
    }

    private fun updateRecordButton() {
        if (isRecording) {
            btnRecord.text = "⏹  Stop Recording"
            btnRecord.backgroundTintList = ColorStateList.valueOf(0xFFFF5722.toInt())
        } else {
            btnRecord.text = "⏺  Record Track"
            btnRecord.backgroundTintList = ColorStateList.valueOf(0xFF2E7D32.toInt())
        }
    }

    // ── Own GPS ───────────────────────────────────────────────────────────────

    @SuppressWarnings("MissingPermission")
    private fun startOwnGps() {
        if (ownGpsRunning) return
        try {
            fusedClient.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
            ownGpsRunning = true
        } catch (e: SecurityException) {
            Toast.makeText(this, "Location error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopOwnGps() {
        if (!ownGpsRunning) return
        fusedClient.removeLocationUpdates(locationCallback)
        ownGpsRunning = false
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun bindViews() {
        mapView      = findViewById(R.id.mapOverlayView)
        tvCoords     = findViewById(R.id.tvCoords)
        tvAccuracy   = findViewById(R.id.tvAccuracy)
        tvCalibInfo  = findViewById(R.id.tvCalibInfo)
        btnAddPoint  = findViewById(R.id.btnAddPoint)
        btnRecord    = findViewById(R.id.btnRecord)
        btnWalk      = findViewById(R.id.btnWalk)
    }
}
