package com.example.mapapp

import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import kotlin.math.*

/**
 * Foreground service that keeps GPS running when the screen is off.
 *
 * IMPORTANT DESIGN: the service is responsible for GPS only.
 * It does NOT record anything until the Activity explicitly calls beginRecording().
 * This prevents silent accumulation between the service starting and the user
 * actually pressing the record button.
 *
 * State machine:
 *   Service running + isRecording=false  → live GPS dot only, no track points stored
 *   Service running + isRecording=true   → GPS dot + track points accumulated
 *
 * The Activity calls:
 *   beginRecording()  — sets isRecording=true, clears any old points
 *   endRecording()    — sets isRecording=false, returns the finished track
 */
class TrackRecordingService : Service() {

    companion object {
        private const val CHANNEL_ID      = "track_recording"
        private const val NOTIFICATION_ID = 1001

        // Relaxed thresholds for better indoor/weak signal recording
        const val MAX_ACCURACY_M  = 100f  // Accept fixes up to 100m accurate
        const val MAX_SPEED_MS    = 10.0  // Allow speeds up to 10 m/s (~36 km/h)
    }

    // ── Binder ────────────────────────────────────────────────────────────────
    inner class LocalBinder : Binder() {
        fun getService(): TrackRecordingService = this@TrackRecordingService
    }
    private val binder = LocalBinder()

    // ── State ─────────────────────────────────────────────────────────────────
    private var isRecording = false          // ← the gate: only true when user started recording
    private val trackPoints = mutableListOf<TrackPoint>()
    private var lastAccepted: Location? = null

    var latestBearing: Float = Float.NaN
        private set
    var latestSpeed: Float = Float.NaN
        private set

    /** Callback for every GPS fix (forwarded to Activity for live dot). */
    var locationListener: ((lat: Double, lon: Double, bearing: Float, speed: Float) -> Unit)? = null

    // ── GPS ───────────────────────────────────────────────────────────────────
    private lateinit var fusedClient: FusedLocationProviderClient

    private val locationRequest = LocationRequest.Builder(
        Priority.PRIORITY_HIGH_ACCURACY, 1500
    ).setMinUpdateIntervalMillis(750).build()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            latestBearing = if (loc.hasSpeed() && loc.speed > 0.5f) loc.bearing else Float.NaN
            latestSpeed   = if (loc.hasSpeed()) loc.speed else Float.NaN

            android.util.Log.d("TrackRecSvc", "LOCATION UPDATE: lat=$loc.latitude, lon=$loc.longitude, acc=${loc.accuracy}m, speed=${loc.speed} m/s, bearing=${loc.bearing}")
            android.util.Log.d("TrackRecSvc", "  isRecording=$isRecording, shouldAccept=${shouldAccept(loc)}, lastAccepted=$lastAccepted")

            // Always forward to Activity for live dot / walk mode
            locationListener?.invoke(loc.latitude, loc.longitude, latestBearing, latestSpeed)

            // Only store a track point if the user has explicitly started recording
            // AND the fix passes the quality filter
            val shouldStore = isRecording && shouldAccept(loc)
            if (shouldStore) {
                trackPoints.add(TrackPoint(loc.latitude, loc.longitude))
                android.util.Log.d("TrackRecSvc", "  STORED: point $trackPoints (total=${trackPoints.size})")
            } else if (!isRecording) {
                android.util.Log.w("TrackRecSvc", "  GATE CLOSED: ignoring (acc=${loc.accuracy}m, speed=${loc.speed} m/s)")
            } else {
                android.util.Log.w("TrackRecSvc", "  REJECTED: acc=${loc.accuracy}m (max=${MAX_ACCURACY_M}), speed=${loc.speed} m/s (max=${MAX_SPEED_MS})")
            }
            if (lastAccepted != null) {
                lastAccepted = loc
            }
        }
    }

    // ── Quality filter ────────────────────────────────────────────────────────

    private fun shouldAccept(loc: Location): Boolean {
        if (loc.accuracy > MAX_ACCURACY_M) return false
        val prev = lastAccepted
        if (prev != null) {
            val dtSeconds = (loc.time - prev.time) / 1000.0
            if (dtSeconds > 0) {
                val impliedSpeed = prev.distanceTo(loc).toDouble() / dtSeconds
                if (impliedSpeed > MAX_SPEED_MS) return false
            }
        }
        return true
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Callback called when the service is fully initialized (GPS started).
     * The Activity will call beginRecording() here or directly.
     */
    var onServiceReady: (() -> Unit)? = null

    /**
     * Call this (after binding) when the user presses Start Recording.
     * Clears any previously accumulated points and opens the gate.
     */
    fun beginRecording() {
        android.util.Log.d("TrackRecSvc", "beginRecording() called, current points=${trackPoints.size}")
        trackPoints.clear()
        lastAccepted = null
        isRecording  = true
    }

    /**
     * Call this when the user presses Stop Recording.
     * Closes the gate and returns the finished track.
     */
    fun endRecording(): List<TrackPoint> {
        android.util.Log.d("TrackRecSvc", "endRecording() called, returning ${trackPoints.size} points")
        isRecording = false
        return trackPoints.toList()
    }

    fun getTrack(): List<TrackPoint> = trackPoints.toList()

    // ── Service lifecycle ─────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        startGps()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        super.onDestroy()
        fusedClient.removeLocationUpdates(locationCallback)
    }

    // ── GPS ───────────────────────────────────────────────────────────────────

    private fun startGps() {
        android.util.Log.d("TrackRecSvc", "startGps() called")
        val permissionGranted = ContextCompat.checkSelfPermission(this,
                android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
        android.util.Log.d("TrackRecSvc", "  Permission granted: $permissionGranted")
        if (!permissionGranted) {
            android.util.Log.e("TrackRecSvc", "GPS permission denied, cannot start location updates")
            return
        }
        try {
            fusedClient.requestLocationUpdates(
                locationRequest, locationCallback, Looper.getMainLooper()
            )
            android.util.Log.d("TrackRecSvc", "GPS updates registered with FusedClient")
            // Immediately invoke callback - this fires when service is fully ready
            onServiceReady?.invoke()
        } catch (e: SecurityException) {
            android.util.Log.e("TrackRecSvc", "Failed to request GPS: ${e.message}")
        } catch (e: Exception) {
            android.util.Log.e("TrackRecSvc", "GPS error: ${e.message}")
        }
    }

    // ── Notification ──────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, "Track Recording", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Shown while a GPS track is being recorded" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MapViewActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Recording GPS track")
            .setContentText("Tap to return to the map")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }
}
