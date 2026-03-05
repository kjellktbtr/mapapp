package com.example.mapapp

import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.gms.location.*

/**
 * LIVE MAP SCREEN
 *
 * Loads a MapSession by ID, shows the calibrated map with a live blue GPS dot.
 * Updates every 2 seconds.
 *
 * Buttons:
 *   "Add Calibration Point" → opens CalibrationActivity in improve mode
 *   "Rename" → lets user rename the session
 */
class MapViewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
    }

    private lateinit var mapView: MapOverlayView
    private lateinit var tvCoords: TextView
    private lateinit var tvAccuracy: TextView
    private lateinit var tvCalibInfo: TextView
    private lateinit var btnAddPoint: Button

    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var session: MapSession
    private lateinit var transform: GeoTransform

    private val locationRequest = LocationRequest.Builder(
        Priority.PRIORITY_HIGH_ACCURACY, 2000
    ).setMinUpdateIntervalMillis(1000).build()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            mapView.updateGpsPosition(loc.latitude, loc.longitude)
            tvCoords.text = "%.6f°N   %.6f°E".format(loc.latitude, loc.longitude)
            tvAccuracy.text = "±%.0f m".format(loc.accuracy)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_map_view)

        mapView      = findViewById(R.id.mapOverlayView)
        tvCoords     = findViewById(R.id.tvCoords)
        tvAccuracy   = findViewById(R.id.tvAccuracy)
        tvCalibInfo  = findViewById(R.id.tvCalibInfo)
        btnAddPoint  = findViewById(R.id.btnAddPoint)

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: run {
            Toast.makeText(this, "No session ID", Toast.LENGTH_LONG).show()
            finish(); return
        }

        loadSession(sessionId)

        btnAddPoint.setOnClickListener {
            // Open CalibrationActivity in "improve" mode
            val intent = Intent(this, CalibrationActivity::class.java).apply {
                putExtra(CalibrationActivity.EXTRA_SESSION_ID, session.id)
            }
            startActivity(intent)
        }

        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        startGps()
    }

    override fun onResume() {
        super.onResume()
        // Reload session in case calibration points were added
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: return
        loadSession(sessionId)
    }

    override fun onDestroy() {
        super.onDestroy()
        fusedClient.removeLocationUpdates(locationCallback)
    }

    // ── Session loading ───────────────────────────────────────────────────────

    private fun loadSession(id: String) {
        session = SessionRepository.load(this, id) ?: run {
            Toast.makeText(this, "Session not found", Toast.LENGTH_LONG).show()
            finish(); return
        }

        val bitmap = BitmapFactory.decodeFile(session.photoPath) ?: run {
            Toast.makeText(this, "Map image not found", Toast.LENGTH_LONG).show()
            finish(); return
        }

        transform = session.buildTransform()
        mapView.setMap(bitmap, transform)

        // Show calibration quality info
        val n = session.calibrationPoints.size
        val residual = transform.residualMeters
        tvCalibInfo.text = if (n == 2)
            "$n pts (similarity fit)"
        else
            "$n pts · fit error ±%.1f m".format(residual)

        title = session.name
    }

    // ── GPS ───────────────────────────────────────────────────────────────────

    @SuppressWarnings("MissingPermission")
    private fun startGps() {
        fusedClient.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
    }
}
