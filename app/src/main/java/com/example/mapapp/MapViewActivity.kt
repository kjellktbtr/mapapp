package com.example.mapapp

import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.gms.location.*

/**
 * Live map screen.
 *
 * Loads a MapSession, shows the calibrated map with a live GPS dot,
 * draws all saved tracks, and lets the user record a new track.
 *
 * Crash fix: if the session has fewer than 2 calibration points we redirect
 * back to CalibrationActivity instead of crashing in buildTransform().
 */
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

    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var session:     MapSession

    // ── Track recording state ─────────────────────────────────────────────────
    private var isRecording = false
    private val currentTrack = mutableListOf<TrackPoint>()

    // ── GPS ───────────────────────────────────────────────────────────────────
    private val locationRequest = LocationRequest.Builder(
        Priority.PRIORITY_HIGH_ACCURACY, 2000
    ).setMinUpdateIntervalMillis(1000).build()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return

            mapView.updateGpsPosition(loc.latitude, loc.longitude)

            tvCoords.text   = "%.6f°N   %.6f°E".format(loc.latitude, loc.longitude)
            tvAccuracy.text = "±%.0f m".format(loc.accuracy)

            if (isRecording) {
                currentTrack.add(TrackPoint(loc.latitude, loc.longitude))
                mapView.setLiveTrack(currentTrack.toList())
            }
        }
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

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: run {
            Toast.makeText(this, "No session ID", Toast.LENGTH_LONG).show()
            finish(); return
        }

        if (!loadSession(sessionId)) return   // loadSession handles finish() on error

        btnAddPoint.setOnClickListener {
            startActivity(Intent(this, CalibrationActivity::class.java).apply {
                putExtra(CalibrationActivity.EXTRA_SESSION_ID, session.id)
            })
        }

        btnRecord.setOnClickListener { toggleRecording() }

        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        startGps()
    }

    override fun onResume() {
        super.onResume()
        // Reload in case calibration points were added/removed
        val id = intent.getStringExtra(EXTRA_SESSION_ID) ?: return
        loadSession(id)
    }

    override fun onPause() {
        super.onPause()
        // Auto-save the current track so it isn't lost if the user leaves the app
        if (isRecording) saveCurrentTrack()
    }

    override fun onDestroy() {
        super.onDestroy()
        fusedClient.removeLocationUpdates(locationCallback)
    }

    // ── Session loading ───────────────────────────────────────────────────────

    /**
     * Loads the session and sets up the map view.
     * Returns false if something went wrong (caller should return).
     */
    private fun loadSession(id: String): Boolean {
        val loaded = SessionRepository.load(this, id) ?: run {
            Toast.makeText(this, "Map session not found", Toast.LENGTH_LONG).show()
            finish(); return false
        }
        session = loaded

        // ── CRASH FIX: guard against < 2 calibration points ─────────────────
        if (!session.isCalibrated()) {
            Toast.makeText(this,
                "Not enough calibration points yet — please add at least 2.",
                Toast.LENGTH_LONG).show()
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
        // If we were already recording, keep the live track visible
        if (isRecording) mapView.setLiveTrack(currentTrack.toList())

        val n        = session.calibrationPoints.size
        val residual = transform.residualMeters
        tvCalibInfo.text = if (n == 2) "$n pts" else "$n pts · ±%.1f m".format(residual)
        title = session.name

        return true
    }

    // ── Track recording ───────────────────────────────────────────────────────

    private fun toggleRecording() {
        if (isRecording) {
            // Stop recording
            saveCurrentTrack()
            isRecording = false
            currentTrack.clear()
            mapView.setLiveTrack(emptyList())
            btnRecord.text = "⏺  Start Recording Track"
            btnRecord.backgroundTintList =
                android.content.res.ColorStateList.valueOf(0xFF2E7D32.toInt())
            Toast.makeText(this, "Track saved.", Toast.LENGTH_SHORT).show()
        } else {
            // Start recording
            isRecording = true
            currentTrack.clear()
            btnRecord.text = "⏹  Stop Recording"
            btnRecord.backgroundTintList =
                android.content.res.ColorStateList.valueOf(0xFFFF5722.toInt())
            Toast.makeText(this, "Recording started — GPS track is being saved.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveCurrentTrack() {
        if (currentTrack.size < 2) return   // no point saving a single point
        session.tracks.add(currentTrack.toMutableList())
        SessionRepository.save(this, session)
        mapView.setSavedTracks(session.tracks)
    }

    // ── GPS ───────────────────────────────────────────────────────────────────

    @SuppressWarnings("MissingPermission")
    private fun startGps() {
        try {
            fusedClient.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
        } catch (e: SecurityException) {
            Toast.makeText(this, "Location permission error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
