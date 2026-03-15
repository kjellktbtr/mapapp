package com.example.mapapp

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*

class MapViewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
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

    // ── GPS (used when NOT recording — service provides GPS during recording) ─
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

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            recordingService = (binder as TrackRecordingService.LocalBinder).getService()
            // Open the recording gate — points only accumulate from this moment,
            // not from whenever the service happened to start.
            recordingService!!.beginRecording()
            // Wire up GPS callback: service → mapView + UI
            recordingService!!.locationListener = { lat, lon, bearing ->
                mapView.updateGpsPosition(lat, lon, bearing)
                tvCoords.text   = "%.6f°N   %.6f°E".format(lat, lon)
                mapView.setLiveTrack(recordingService!!.getTrack())
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            recordingService?.locationListener = null
            recordingService = null
        }
    }

    // ── Notification permission (Android 13+) ─────────────────────────────────
    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Whether granted or not, proceed with starting the service.
            // On Android 13+ without permission the notification just won't show,
            // but the service will still run.
            doStartRecording()
        }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_map_view)

        mapView      = findViewById(R.id.mapOverlayView)
        tvCoords     = findViewById(R.id.tvCoords)
        tvAccuracy   = findViewById(R.id.tvAccuracy)
        tvCalibInfo  = findViewById(R.id.tvCalibInfo)
        btnAddPoint  = findViewById(R.id.btnAddPoint)
        btnRecord    = findViewById(R.id.btnRecord)
        btnWalk      = findViewById(R.id.btnWalk)

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: run {
            finish(); return
        }
        if (!loadSession(sessionId)) return

        btnAddPoint.setOnClickListener {
            // Pass current zoom matrix so CalibrationActivity can restore it
            val matrixValues = mapView.getMatrixValues()
            startActivity(Intent(this, CalibrationActivity::class.java).apply {
                putExtra(CalibrationActivity.EXTRA_SESSION_ID, session.id)
                putExtra(CalibrationActivity.EXTRA_MATRIX_VALUES, matrixValues)
            })
        }
        btnRecord.setOnClickListener { toggleRecording() }
        btnWalk.setOnClickListener   { toggleWalkMode()  }

        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        startOwnGps()
    }

    override fun onResume() {
        super.onResume()
        val id = intent.getStringExtra(EXTRA_SESSION_ID) ?: return
        loadSession(id)
        // Make sure GPS is running (could have been stopped on a previous pause)
        if (!isRecording && !ownGpsRunning) startOwnGps()
    }

    override fun onPause() {
        super.onPause()
        // When screen goes off / user switches apps while recording, the service
        // keeps GPS running. We stop the activity's own GPS to avoid duplication.
        if (isRecording) stopOwnGps()
    }

    override fun onStop() {
        super.onStop()
        // Don't unbind the service — we'll rebind in onStart if still recording.
    }

    override fun onStart() {
        super.onStart()
        // Rebind to service if a recording is in progress
        if (isRecording) {
            val intent = Intent(this, TrackRecordingService::class.java)
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopOwnGps()
        if (isRecording) {
            // Detach listener but leave service running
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

        val bitmap = BitmapFactory.decodeFile(session.photoPath) ?: run {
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
        if (isRecording) {
            stopRecording()
        } else {
            // On Android 13+ we need notification permission for the foreground
            // service notification. Request it if not yet granted.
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
        isRecording = true

        // Stop own GPS — the service will be the GPS source from now
        stopOwnGps()

        // Start the foreground service
        val serviceIntent = Intent(this, TrackRecordingService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)

        btnRecord.text = "⏹  Stop Recording"
        btnRecord.backgroundTintList = ColorStateList.valueOf(0xFFFF5722.toInt())
        Toast.makeText(this, "Recording — continues when screen is off.", Toast.LENGTH_SHORT).show()
    }

    private fun stopRecording() {
        isRecording = false

        // Close the recording gate and retrieve the finished track
        val finishedTrack = recordingService?.endRecording() ?: emptyList()
        if (finishedTrack.size >= 2) {
            session.tracks.add(finishedTrack.toMutableList())
            SessionRepository.save(this, session)
            mapView.setSavedTracks(session.tracks)
        }
        mapView.setLiveTrack(emptyList())

        // Disconnect and stop service
        recordingService?.locationListener = null
        try { unbindService(serviceConnection) } catch (_: Exception) {}
        recordingService = null
        stopService(Intent(this, TrackRecordingService::class.java))

        // Resume activity's own GPS for the position dot
        startOwnGps()

        btnRecord.text = "⏺  Record Track"
        btnRecord.backgroundTintList = ColorStateList.valueOf(0xFF2E7D32.toInt())
        Toast.makeText(this, "Track saved (${finishedTrack.size} points).", Toast.LENGTH_SHORT).show()
    }

    // ── Own GPS (position dot when not recording) ─────────────────────────────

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
}
