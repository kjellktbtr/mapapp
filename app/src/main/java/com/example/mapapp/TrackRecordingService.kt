package com.example.mapapp

import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.os.*
import android.util.Log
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
 *   beginRecording()  — opens the gate (isRecording() == true), clears any old points
 *   endRecording()    — closes the gate, returns the finished track
 *   isRecording()     — lets the Activity tell "just started" from "re-bound to a live
 *                       recording" (a re-bind must NOT call beginRecording(): it clears data)
 *
 * The session being recorded is carried in the service's start Intent and mirrored process-wide
 * in [activeSessionId], which is how a NEWLY created activity (a notification tap, reopening the
 * map from the main screen) discovers that a recording is already running.
 *
 * Logging policy: a GPS fix arrives every ~0.75-1.5 s, so anything logged per fix is spam in
 * `adb logcat` and costs battery (string building + logd round trip even when the buffer is
 * filtered). Per-fix logging is therefore either deleted or gated behind
 * [Log.isLoggable] with the DEBUG level — which is off in normal running and can be turned on
 * for a debugging session with `adb shell setprop log.tag.TrackRecSvc DEBUG`. Genuine problems
 * stay at [Log.w]/[Log.e] and are always logged. `BuildConfig` is deliberately not used: the
 * build-features block for it is off in this project.
 *
 * The persistent diagnostics log ([Diag]) follows the same rule: events only (start/stop with
 * the [RecordingStats] summary of accepted/rejected fixes), never one record per fix.
 */
class TrackRecordingService : Service() {

    companion object {
        private const val TAG = "TrackRecSvc"

        private const val CHANNEL_ID      = "track_recording"
        private const val NOTIFICATION_ID = 1001

        /**
         * The session id this process's recording service is recording for, or null.
         *
         * Process-wide on purpose: [MapViewActivity] is destroyed and recreated (notification
         * tap, reopening from the main screen, process restore), and the fresh instance's
         * `isRecording` is false. Reading this tells it a recording is already running so it
         * re-binds instead of starting a new one — which would call `beginRecording()` and
         * clear the in-progress track.
         */
        @Volatile
        var activeSessionId: String? = null
            private set

        /** How many stored points between two [onTrackProgress] callbacks. */
        const val PROGRESS_EVERY_POINTS = 20

        /** True when per-fix debug logging has been enabled for this tag (off by default). */
        private fun debug(): Boolean = Log.isLoggable(TAG, Log.DEBUG)
    }

    // ── Binder ────────────────────────────────────────────────────────────────
    inner class LocalBinder : Binder() {
        fun getService(): TrackRecordingService = this@TrackRecordingService
    }
    private val binder = LocalBinder()

    // ── State ─────────────────────────────────────────────────────────────────
    // ← the gate: only true between beginRecording() and endRecording().
    // Named `recordingGate` rather than `isRecording` because a Boolean property called
    // `isRecording` already owns the JVM signature isRecording() used by isRecording().
    private var recordingGate = false
    private val trackPoints = mutableListOf<TrackPoint>()
    private var lastAccepted: Location? = null
    private var sessionId: String? = null
    private val stats = RecordingStats()

    var latestBearing: Float = Float.NaN
        private set
    var latestSpeed: Float = Float.NaN
        private set

    /** Callback for every GPS fix (forwarded to Activity for live dot). */
    var locationListener: ((lat: Double, lon: Double, bearing: Float, speed: Float, accuracy: Float) -> Unit)? = null

    /**
     * Callback every [PROGRESS_EVERY_POINTS] stored points, with a snapshot of the track so far.
     *
     * This is what makes a recording survive a process kill / battery death: without it the
     * points live only in this service's heap until the user presses "Stop", and everything
     * recorded since the last session write is gone. Invoked on the main thread (the fused
     * location callback runs on the main looper), so the Activity may touch its views and its
     * (main-thread-owned) session lists from it.
     */
    var onTrackProgress: ((List<TrackPoint>) -> Unit)? = null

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

            // No per-fix logging here: this runs every ~1 s. Only the fix COUNT is ever
            // logged (never the point list, which would stringify the whole track).
            if (debug()) Log.d(TAG, "fix acc=${loc.accuracy}m gate=$recordingGate stored=${trackPoints.size}")

            // Always forward to Activity for live dot / walk mode
            locationListener?.invoke(
                loc.latitude, loc.longitude, latestBearing, latestSpeed, loc.accuracy)

            // Quality filter: accuracy, plus the implied speed against the last good fix.
            val prev = lastAccepted
            val dtSeconds = if (prev != null) (loc.time - prev.time) / 1000.0 else 0.0
            val distance  = if (prev != null) prev.distanceTo(loc).toDouble() else 0.0
            val verdict = FixFilter.verdict(loc.accuracy, dtSeconds, distance, prev != null)
            if (verdict == FixVerdict.ACCEPT) lastAccepted = loc   // ← MUST be assigned, or MAX_SPEED_MS never works

            if (recordingGate) {
                // Counts only — summarised once at stopRecording, never written per fix.
                stats.note(verdict, loc.accuracy, loc.time)
            }

            // Only store a track point if the user has explicitly started recording
            // AND the fix passed the quality filter.
            // The fix time goes into the TrackPoint, so JSON timestamps are the real GPS times
            // (the "ts" key already exists and is optional on load → old sessions still parse).
            if (recordingGate && verdict == FixVerdict.ACCEPT) {
                trackPoints.add(TrackPoint(loc.latitude, loc.longitude, loc.time))
                // Persist the FIRST point too: the old size%20 rule left the first 19 points
                // unpersisted, so the first ~30 s were not crash-safe.
                if (trackPoints.size == 1 || trackPoints.size % PROGRESS_EVERY_POINTS == 0) {
                    onTrackProgress?.invoke(trackPoints.toList())
                }
            } else if (recordingGate && debug()) {
                // Rejections are expected and frequent outdoors; not worth a warning per fix.
                Log.d(TAG, "rejected acc=${loc.accuracy}m speed=${loc.speed} m/s " +
                           "(max acc=${FixFilter.MAX_ACCURACY_M}, max speed=${FixFilter.MAX_SPEED_MS})")
            }
        }
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Call this (after binding) when the user presses Start Recording.
     * Clears any previously accumulated points and opens the gate.
     */
    fun beginRecording() {
        if (debug()) Log.d(TAG, "beginRecording() (was ${trackPoints.size} points)")
        trackPoints.clear()
        lastAccepted = null
        recordingGate = true
        Diag.i(TAG, "recording started session=$sessionId")
    }

    /**
     * Call this when the user presses Stop Recording.
     * Closes the gate and returns the finished track.
     */
    fun endRecording(): List<TrackPoint> {
        if (debug()) Log.d(TAG, "endRecording() → ${trackPoints.size} points")
        recordingGate = false
        Diag.i(TAG, "recording stopped ${stats.summary(sessionId, trackPoints.size)}")
        // `activeSessionId` goes now (a freshly created activity must not adopt a finished
        // recording); `sessionId` stays until onDestroy() so the "service destroyed" record
        // can name the session — it used to print (session=null).
        activeSessionId = null
        return trackPoints.toList()
    }

    /**
     * True while the user has an open recording session.
     *
     * Callers use this to tell "we just started recording" from "we merely re-bound to a
     * service that is already recording": re-binding must never call beginRecording(),
     * because that clears the track.
     */
    fun isRecording(): Boolean = recordingGate

    fun getTrack(): List<TrackPoint> = trackPoints.toList()

    // ── Service lifecycle ─────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()
        Diag.i(TAG, "service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A START_STICKY restart after a process kill arrives with a null intent: the gate
        // state and the recorded points lived in the dead process, so there is nothing to
        // resume. Stop instead of showing "Recording GPS track" forever while recording
        // nothing.
        if (intent == null) {
            Diag.w(TAG, "restarted with no intent — stopping")
            stopSelf()
            return START_NOT_STICKY
        }

        val requested = intent.getStringExtra(MapViewActivity.EXTRA_SESSION_ID)
        if (requested != null) {
            sessionId = requested
            activeSessionId = requested
        }

        startForeground(NOTIFICATION_ID, buildNotification())
        startGps()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        super.onDestroy()
        Diag.i(TAG, "service destroyed (session=$sessionId points=${trackPoints.size})")
        try { fusedClient.removeLocationUpdates(locationCallback) } catch (_: Exception) {}
        if (activeSessionId == sessionId) { activeSessionId = null }
        sessionId = null
    }

    // ── GPS ───────────────────────────────────────────────────────────────────

    private fun startGps() {
        val permissionGranted = ContextCompat.checkSelfPermission(this,
                android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
        if (!permissionGranted) {
            Log.e(TAG, "GPS permission denied, cannot start location updates")
            Diag.e(TAG, "GPS permission denied, cannot start location updates")
            return
        }
        try {
            fusedClient.requestLocationUpdates(
                locationRequest, locationCallback, Looper.getMainLooper()
            )
            if (debug()) Log.d(TAG, "GPS updates registered")
        } catch (e: SecurityException) {
            Log.e(TAG, "Failed to request GPS: ${e.message}")
            Diag.e(TAG, "failed to request GPS", e)
        } catch (e: Exception) {
            Log.e(TAG, "GPS error: ${e.message}")
            Diag.e(TAG, "GPS error", e)
        }
    }

    // ── Notification ──────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = getString(R.string.notif_channel_description) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        // The intent MUST carry the session id: without it the opened activity calls finish()
        // immediately (no EXTRA_SESSION_ID). And because PendingIntent equality ignores
        // extras, FLAG_UPDATE_CURRENT is required for the extra to actually be delivered on
        // updates of an existing PendingIntent.
        val open = Intent(this, MapViewActivity::class.java).apply {
            putExtra(MapViewActivity.EXTRA_SESSION_ID, sessionId)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = PendingIntent.getActivity(
            this, 0,
            open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }
}
