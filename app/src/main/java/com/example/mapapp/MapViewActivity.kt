package com.example.mapapp

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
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

    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var session:     MapSession

    // ── Track recording ───────────────────────────────────────────────────────
    private var isRecording   = false
    private val currentTrack  = mutableListOf<TrackPoint>()

    // ── Walk mode ─────────────────────────────────────────────────────────────
    private var isWalkMode = false

    // ── GPS ───────────────────────────────────────────────────────────────────
    private val locationRequest = LocationRequest.Builder(
        Priority.PRIORITY_HIGH_ACCURACY, 1500
    ).setMinUpdateIntervalMillis(750).build()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return

            // Pass bearing to the view (NaN when speed too low to determine direction)
            val bearing = if (loc.hasSpeed() && loc.speed > 0.5f) loc.bearing else Float.NaN
            mapView.updateGpsPosition(loc.latitude, loc.longitude, bearing)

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
        btnWalk      = findViewById(R.id.btnWalk)

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: run {
            Toast.makeText(this, "No session ID", Toast.LENGTH_LONG).show()
            finish(); return
        }
        if (!loadSession(sessionId)) return

        btnAddPoint.setOnClickListener {
            startActivity(Intent(this, CalibrationActivity::class.java).apply {
                putExtra(CalibrationActivity.EXTRA_SESSION_ID, session.id)
            })
        }

        btnRecord.setOnClickListener { toggleRecording() }
        btnWalk.setOnClickListener   { toggleWalkMode()  }

        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        startGps()
    }

    override fun onResume() {
        super.onResume()
        val id = intent.getStringExtra(EXTRA_SESSION_ID) ?: return
        loadSession(id)
    }

    override fun onPause() {
        super.onPause()
        if (isRecording) saveCurrentTrack()
    }

    override fun onDestroy() {
        super.onDestroy()
        fusedClient.removeLocationUpdates(locationCallback)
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
        if (isRecording) mapView.setLiveTrack(currentTrack.toList())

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
            btnWalk.text = "🧭  Walk Mode  ON"
            btnWalk.backgroundTintList = ColorStateList.valueOf(0xFF6A1B9A.toInt())
            Toast.makeText(this,
                "Walk mode on — map follows your direction of travel.\nPinch to zoom.",
                Toast.LENGTH_SHORT).show()
        } else {
            btnWalk.text = "🧭  Walk Mode"
            btnWalk.backgroundTintList = ColorStateList.valueOf(0xFF37474F.toInt())
        }
    }

    // ── Track recording ───────────────────────────────────────────────────────

    private fun toggleRecording() {
        if (isRecording) {
            saveCurrentTrack()
            isRecording = false
            currentTrack.clear()
            mapView.setLiveTrack(emptyList())
            btnRecord.text = "⏺  Start Recording Track"
            btnRecord.backgroundTintList = ColorStateList.valueOf(0xFF2E7D32.toInt())
            Toast.makeText(this, "Track saved.", Toast.LENGTH_SHORT).show()
        } else {
            isRecording = true
            currentTrack.clear()
            btnRecord.text = "⏹  Stop Recording"
            btnRecord.backgroundTintList = ColorStateList.valueOf(0xFFFF5722.toInt())
            Toast.makeText(this, "Track recording started.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveCurrentTrack() {
        if (currentTrack.size < 2) return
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
            Toast.makeText(this, "Location error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
