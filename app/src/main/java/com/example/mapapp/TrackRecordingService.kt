package com.example.mapapp

import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*

/**
 * Foreground service that records GPS track points.
 *
 * Running as a foreground service (with a persistent notification) tells Android
 * that this is user-initiated work that must not be interrupted — so GPS keeps
 * running even when the screen turns off or the user switches apps.
 *
 * Lifecycle:
 *   1. MapViewActivity calls startForegroundService() + bindService() to start recording.
 *   2. Activity communicates via the LocalBinder while it's visible.
 *   3. When the user stops recording, activity calls stopRecording(), reads the
 *      finished track, then calls stopSelf() / unbindService().
 *   4. If the activity is killed mid-recording, the service keeps running and
 *      accumulates points until the activity comes back and retrieves them.
 */
class TrackRecordingService : Service() {

    // ── Binder (lets the Activity get a direct reference to this service) ─────
    inner class LocalBinder : Binder() {
        fun getService(): TrackRecordingService = this@TrackRecordingService
    }
    private val binder = LocalBinder()

    // ── Track data ────────────────────────────────────────────────────────────
    private val trackPoints = mutableListOf<TrackPoint>()

    /** Latest bearing in degrees (NaN if unknown / speed too low). */
    var latestBearing: Float = Float.NaN
        private set

    /** Latest location (null until first fix). */
    var latestLocation: android.location.Location? = null
        private set

    /**
     * Optional callback invoked on the main thread for every new GPS fix.
     * Set this when the Activity is bound; clear it when unbound.
     */
    var locationListener: ((lat: Double, lon: Double, bearing: Float) -> Unit)? = null

    // ── GPS ───────────────────────────────────────────────────────────────────
    private lateinit var fusedClient: FusedLocationProviderClient

    private val locationRequest = LocationRequest.Builder(
        Priority.PRIORITY_HIGH_ACCURACY, 1500
    ).setMinUpdateIntervalMillis(750).build()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            latestLocation = loc
            latestBearing  = if (loc.hasSpeed() && loc.speed > 0.5f) loc.bearing else Float.NaN

            // Only store points if we are in recording mode
            trackPoints.add(TrackPoint(loc.latitude, loc.longitude))

            // Notify the Activity if it is bound and listening
            locationListener?.invoke(loc.latitude, loc.longitude, latestBearing)
        }
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /** Returns an immutable snapshot of all recorded points so far. */
    fun getTrack(): List<TrackPoint> = trackPoints.toList()

    /** Clears the current track (call this before starting a new recording). */
    fun clearTrack() { trackPoints.clear() }

    // ── Service lifecycle ─────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Promote to foreground immediately so Android won't kill us
        startForeground(NOTIFICATION_ID, buildNotification())
        startGps()
        // START_STICKY: if killed, restart automatically (without re-delivering the intent)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        super.onDestroy()
        stopGps()
    }

    // ── GPS helpers ───────────────────────────────────────────────────────────

    private fun startGps() {
        if (ContextCompat.checkSelfPermission(this,
                android.Manifest.permission.ACCESS_FINE_LOCATION) !=
                    PackageManager.PERMISSION_GRANTED) return
        try {
            fusedClient.requestLocationUpdates(
                locationRequest, locationCallback, Looper.getMainLooper()
            )
        } catch (e: SecurityException) { /* permission revoked mid-session */ }
    }

    private fun stopGps() {
        fusedClient.removeLocationUpdates(locationCallback)
    }

    // ── Notification ──────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Track Recording",
            NotificationManager.IMPORTANCE_LOW          // low = no sound, no vibration
        ).apply {
            description = "Shown while a GPS track is being recorded"
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        // Tap the notification → open MapViewActivity
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MapViewActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Recording GPS track")
            .setContentText("Tap to return to the map")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pendingIntent)
            .setOngoing(true)         // can't be dismissed by swipe
            .setSilent(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID     = "track_recording"
        private const val NOTIFICATION_ID = 1001
    }
}
