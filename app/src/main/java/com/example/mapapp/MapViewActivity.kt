package com.example.mapapp

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.util.Log
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import com.example.mapapp.PdfReader
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import android.os.Build
import android.os.Bundle
import android.os.Handler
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

        private const val TAG = "MapView"

        /**
         * True when debug logging for [TAG] has been enabled — in a debugging session with
         * `adb shell setprop log.tag.MapView DEBUG`, off in normal running.
         *
         * `BuildConfig.DEBUG` is deliberately NOT used: the build-features flag for it is off in
         * this project, and enabling it is out of scope. Every log in this file that is not a
         * genuine warning/error goes through here; `Log.w`/`Log.e` stay unconditional.
         */
        private fun debug(): Boolean = Log.isLoggable(TAG, Log.DEBUG)

        /** Debounce for waypoint edits (ms): long enough to merge a drag, short enough to feel saved. */
        private const val WAYPOINT_SAVE_DELAY_MS = 500L

        /**
         * Fallback decode/render target for the very first layout pass, when the view still
         * measures 0x0 and there is no size to sample against. 2048 is a sensible "large phone"
         * size: sharp enough to be usable if the reload below never happens, and still 4x
         * cheaper than the old fixed 4096x4096 render.
         */
        private const val DEFAULT_RENDER_TARGET = 2048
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
            val speed   = if (loc.hasSpeed()) loc.speed else Float.NaN
            mapView.updateGpsPosition(loc.latitude, loc.longitude, bearing, speed, loc.accuracy)
            tvCoords.text   = getString(R.string.map_coords, loc.latitude, loc.longitude)
            tvAccuracy.text = getString(R.string.accuracy_format, loc.accuracy)
        }
    }

    // ── Track recording service ───────────────────────────────────────────────
    private var recordingService: TrackRecordingService? = null
    private var isRecording = false
    /** Set in doStartRecording() *before* bindService(), consumed in onServiceConnected(). */
    private var pendingStart = false

    /**
     * The track being recorded right now: the element of [MapSession.tracks] that the
     * 20-point progress save keeps up to date (null while not recording).
     *
     * Keeping it *inside* the session — rather than off to the side — means every write path
     * (progress save, debounced waypoint save, final save on stop) persists it without any
     * special-casing, and the finished track replaces it in place, so one recording stays
     * exactly one track.
     */
    private var liveTrack: MutableList<TrackPoint>? = null

    // ── Deferred session writes (waypoint edits) ──────────────────────────────
    /**
     * Dragging a waypoint fires [MapOverlayView.onWaypointsChanged] on every ACTION_UP, and a
     * multi-pin route can be re-ordered several times in a few seconds.  Each call used to
     * serialise the whole session (every calibration point and every recorded track point) and
     * write it to flash synchronously **on the main thread**, so the map froze for the duration
     * of the write.  Now the write is debounced by [WAYPOINT_SAVE_DELAY_MS] and executed on a
     * single background thread, so a burst of edits collapses into one write of the latest state.
     */
    private val saveHandler = Handler(Looper.getMainLooper())

    /** True while a debounced waypoint write is queued. (Handler.hasCallbacks() is API 29+.) */
    private var waypointSavePending = false

    /** Single background thread for session writes; created in onCreate, shut down in onDestroy. */
    private var saveExecutor: ExecutorService? = null

    private val waypointSaveRunnable = Runnable {
        waypointSavePending = false
        if (!::session.isInitialized) return@Runnable
        // Serialise on the main thread at the moment the debounce expires (see
        // saveSessionInBackground) and queue the write on the one writer thread.
        saveSessionInBackground()
    }

    // ── Session / view state that must survive a reload ───────────────────────
    private var loadedSessionId: String?  = null
    private var hasLoadedOnce:  Boolean   = false
    /** Matrix captured before a reload so zoom/pan is not lost on resume/fold. */
    private var savedMatrix: FloatArray?  = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as TrackRecordingService.LocalBinder).getService()
            recordingService = service
            if (debug()) Log.d(TAG, "Service connected: service.isRecording=${service.isRecording()}, " +
                "pendingStart=$pendingStart, points=${service.getTrack().size}")

            // Open the gate ONLY for a recording the user just started.  Re-binding to an
            // already-recording service (fold/unfold, returning from another activity,
            // coming back from the background) must never call beginRecording(): that
            // clears trackPoints and the recorded track would be lost.
            //
            // The second clause is the "started, but the activity was recreated before this
            // callback ran" case (pendingStart died with the old activity instance).  It is
            // safe by construction: beginRecording() clears trackPoints, and we only take
            // this branch when the service has no points yet, so nothing can be lost.
            val missedStart = isRecording && !service.isRecording() && service.getTrack().isEmpty()
            if (pendingStart || missedStart) {
                if (debug()) Log.d(TAG,
                    "Opening the gate (pendingStart=$pendingStart, missedStart=$missedStart)")
                service.beginRecording()
                pendingStart = false
            } else {
                if (debug()) Log.d(TAG,
                    "Re-bind — keeping ${service.getTrack().size} recorded points " +
                    "(service.isRecording=${service.isRecording()})")
            }

            // Every ~20 stored points: persist the in-progress track so a process kill cannot
            // silently take the recording with it.
            service.onTrackProgress = { points -> onServiceTrackProgress(points) }

            service.locationListener = { lat, lon, bearing, speed, accuracy ->
                mapView.updateGpsPosition(lat, lon, bearing, speed, accuracy)
                tvCoords.text = getString(R.string.map_coords, lat, lon)
                mapView.setLiveTrack(service.getTrack())
            }
            // Restore any already-recorded points (re-bind after config change).
            // When this activity was freshly created and adopted a recording that was already
            // running, also re-attach `liveTrack` to the session element that holds the
            // persisted copy, so completedTracks() stops drawing that partial copy as a
            // finished track alongside the live one.
            if (isRecording && liveTrack == null) {
                val svcPoints = service.getTrack()
                if (svcPoints.isNotEmpty()) {
                    liveTrack = adoptLiveTrack(svcPoints)
                    mapView.setSavedTracks(completedTracks())
                    mapView.setLiveTrack(liveTrack ?: svcPoints)
                } else {
                    mapView.setLiveTrack(svcPoints)
                }
            } else {
                mapView.setLiveTrack(service.getTrack())
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            if (debug()) Log.d(TAG, "Service disconnected")
            recordingService?.locationListener = null
            recordingService?.onTrackProgress  = null
            recordingService = null
        }
    }

    // ── Exit while recording ──────────────────────────────────────────────────
    /**
     * Takes over the system back gesture while a recording is running, so a track cannot be
     * silently abandoned: the user chooses between stopping (and saving) or keeping the
     * recording alive in the foreground service. Disabled when nothing is being recorded, which
     * leaves back navigation exactly as it was.
     */
    private val exitWhileRecordingCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = promptLeaveWhileRecording()
    }

    /** Guards against stacking a second exit dialog on top of the first one. */
    private var exitPromptShowing = false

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

        // One writer thread per activity instance; see saveJsonInBackground().
        saveExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "session-writer").apply { isDaemon = true }
        }

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: run {
            finish(); return
        }
        if (!loadSession(sessionId)) return
        // A freshly created activity does not know a recording is running (isRecording is
        // only restored from savedInstanceState). Ask the service before deciding what the
        // Record button means — otherwise pressing it would call beginRecording() and clear
        // the track that is already being recorded.
        adoptRunningRecording()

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
            bindRecordingService()
        } else {
            startOwnGps()
        }

        // Back press while recording asks before it throws the track away (see the callback).
        onBackPressedDispatcher.addCallback(this, exitWhileRecordingCallback)
        updateBackCallback()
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
        // Capture zoom/pan from the OLD view before it is replaced, so the fold does not
        // reset the map to fit-to-view (loadSession re-applies it to the new view).
        if (::mapView.isInitialized) savedMatrix = mapView.getMatrixValues()
        setContentView(R.layout.activity_map_view)
        bindViews()

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: return
        loadSession(sessionId)

        // Restore button visuals
        updateRecordButton()
        updateWalkButton()

        // Re-attach walk mode; waypoints are restored from session by loadSession()
        mapView.walkMode = isWalkMode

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
        recordingService?.locationListener = { lat, lon, bearing, speed, accuracy ->
            mapView.updateGpsPosition(lat, lon, bearing, speed, accuracy)
            tvCoords.text = getString(R.string.map_coords, lat, lon)
            mapView.setLiveTrack(recordingService!!.getTrack())
        }
        recordingService?.onTrackProgress = { points -> onServiceTrackProgress(points) }
        // Show any already-recorded track points
        recordingService?.let { mapView.setLiveTrack(it.getTrack()) }
    }

    override fun onResume() {
        super.onResume()
        val id = intent.getStringExtra(EXTRA_SESSION_ID) ?: return
        // Coming back from CalibrationActivity / another activity: keep the current zoom/pan
        if (::mapView.isInitialized) savedMatrix = mapView.getMatrixValues()
        loadSession(id)
        updateBackCallback()
        if (!isRecording && !ownGpsRunning) startOwnGps()
    }

    override fun onPause() {
        super.onPause()
        // Don't lose a waypoint edit the user made in the last 500 ms before leaving.
        flushPendingSave()
        // Always stop our own location updates while paused: onResume restarts them. (This used
        // to run only `if (isRecording)`, but own GPS is only running when NOT recording, so it
        // was never stopped and kept draining the battery in the background.)
        stopOwnGps()
    }

    /**
     * A notification tap arrives here when this activity is already on top and the manifest
     * gives it `launchMode="singleTop"` — re-use the live instance instead of stacking a
     * second one (two instances bound to the same service would fight over the service's
     * single `locationListener`).
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val id = intent.getStringExtra(EXTRA_SESSION_ID) ?: return
        if (loadSession(id)) {
            adoptRunningRecording()
            updateRecordButton()
            updateBackCallback()
        }
    }

    override fun onStart() {
        super.onStart()
        // The service may be recording for this session even if this instance never knew it
        // (notification tap, or the user re-opened the map from the main screen mid-recording).
        adoptRunningRecording()
        // Rebind if we were recording and got unbound (e.g. app was backgrounded)
        if (isRecording && recordingService == null) {
            bindRecordingService()
        }
    }

    override fun onStop() {
        super.onStop()
        // Intentionally do NOT unbind here — we want to keep the connection
        // across config changes and backgrounding while recording.
    }

    override fun onDestroy() {
        super.onDestroy()
        // Flush the debounced write, then let the queued writes finish before the activity
        // (and with it the executor) goes away. Skipped for a config-change recreate only in
        // the sense that state is already in memory — flushing there is harmless and cheap.
        flushPendingSave()
        // One last snapshot of the running recording before the writer thread is drained
        // (shutdownSaveExecutor waits for the queue): after "keep recording" or a background
        // kill at most the points since the last progress save live only in the service.
        if (isRecording && ::session.isInitialized) saveSessionInBackground()
        shutdownSaveExecutor()
        stopOwnGps()
        // Only truly detach on a real destroy (not a config-change recreate).
        // isChangingConfigurations() returns true during fold/rotate.
        if (!isChangingConfigurations()) {
            // Drop both callbacks: the service outlives this activity ("keep recording"), and a
            // live callback would otherwise keep the destroyed activity and its session alive.
            recordingService?.locationListener = null
            recordingService?.onTrackProgress  = null
            try { unbindService(serviceConnection) } catch (_: Exception) {}
        }
    }

    // ── Session ───────────────────────────────────────────────────────────────

    private fun loadSession(id: String): Boolean {
        val loaded = SessionRepository.load(this, id) ?: run {
            Toast.makeText(this, R.string.map_session_not_found, Toast.LENGTH_LONG).show()
            finish(); return false
        }
        session = loaded

        // A session with fewer than two calibration points is a normal session now: it loads
        // and records immediately, and the GPS dot appears once the second point is added.
        val photoFile = File(session.photoPath)
        val (targetW, targetH) = mapRenderTarget()
        // The transform must speak the pixel frame of the bitmap we are about to display:
        // calibration pixels are stored in the full-resolution frame, the sampled one may be
        // smaller (scale == 1f when no subsampling was needed).
        // Scale from the stored (full-resolution) calibration frame into the bitmap we display.
        // 1f/1f means "the bitmap is the full-resolution image", as for PDF renders.
        var pixelScaleX = 1f
        var pixelScaleY = 1f
        val bitmap = if (session.isPdf) {
            // (Phase 5e) Render the page at the screen size, not at a fixed 4096x4096:
            // a full A4 page at 4096 px is 32 MB, and the view can never show more than
            // the display has pixels.  CalibrationActivity already renders at view*2.
            PdfReader.readFirstPage(photoFile, maxWidth = targetW, maxHeight = targetH)
        } else {
            // (Phase 5c) Decode at most what the view can show (inSampleSize), instead of
            // pulling a 48 MB ARGB_8888 bitmap in for a 1080x2000 screen.
            BitmapLoader.decodeSampled(session.photoPath, targetW, targetH)?.let {
                pixelScaleX = it.scaleX
                pixelScaleY = it.scaleY
                it.bitmap
            }
        } ?: run {
            Toast.makeText(this, R.string.map_image_not_found, Toast.LENGTH_LONG).show()
            finish(); return false
        }

        // The transform must speak the pixel frame of the bitmap we are about to display: the
        // calibration pixels were tapped on a bitmap of calibFrameW x calibFrameH (the full
        // photo, or the PDF page as rendered by CalibrationActivity) and this screen may show a
        // differently sized one. buildTransformFor rescales, and falls back to the decode ratio
        // for sessions saved before the frame was recorded.
        val transform = session.buildTransformForOrNull(
            bitmap.width, bitmap.height, pixelScaleX, pixelScaleY)

        // Preserve zoom/pan across onResume()/onConfigurationChanged(): the matrix is only
        // restored when we are reloading the SAME session and this is not the first load.
        // A different (or first) session still fits the map to the screen.
        val firstLoad = !hasLoadedOnce
        val restoreMatrix = if (!firstLoad && loadedSessionId == id) {
            savedMatrix ?: mapView.getMatrixValues()
        } else null

        mapView.setMap(bitmap, transform)
        if (restoreMatrix != null) mapView.restoreMatrixValues(restoreMatrix)
        savedMatrix = null
        loadedSessionId = id
        hasLoadedOnce = true
        // While a recording is running, re-attach the in-progress track to THIS session object:
        // loadSession() re-reads the file on onResume/fold, and a progress save has already
        // persisted a copy of it there. Adopting that copy (instead of adding a second one on
        // the next progress tick) keeps exactly one track per recording.
        if (isRecording) {
            val svcPoints = recordingService?.getTrack() ?: emptyList()
            // Only when there is something to adopt: with no live track and no service points
            // (a recording that was just started, or the activity restored after a process
            // kill) there is nothing of OURS on disk, and picking "the last track" blindly
            // would overwrite a previously saved recording.
            if (liveTrack != null || svcPoints.isNotEmpty()) {
                liveTrack = adoptLiveTrack(svcPoints)
            }
        }
        // The in-progress track is drawn as the LIVE layer; drawing it from session.tracks as
        // well would paint the same polyline twice per frame in two different colours.
        mapView.setSavedTracks(completedTracks())
        mapView.setWaypoints(session.waypoints.toList())
        mapView.onWaypointsChanged = { list ->
            session.waypoints.clear()
            session.waypoints.addAll(list)
            scheduleWaypointSave()
        }

        val n = session.calibrationPoints.size
        tvCalibInfo.text = when {
            n == 0 -> getString(R.string.map_calib_none)
            n == 1 -> getString(R.string.map_calib_1pt)
            // A 2-point fit passes through both points exactly, so the ± value would be a
            // meaningless 0.0 m — warn about the missing 3rd point instead.
            n == 2      -> getString(R.string.map_calib_2pt, n)
            transform?.degenerate == true -> getString(R.string.map_calib_collinear, n)
            else        -> getString(R.string.map_calib_rms, n, transform?.residualMeters ?: 0.0)
        }
        title = getString(R.string.map_title, session.name, BuildInfo.short(this))
        // One-shot hint on the first load of an uncalibrated session (every later reload of the
        // same activity must not re-toast it on each onResume / fold).
        if (n < 2 && firstLoad) {
            Toast.makeText(this, R.string.map_need_calibration, Toast.LENGTH_LONG).show()
        }
        Diag.i(TAG, "session opened id=${session.id} pts=$n tracks=${session.tracks.size} " +
            "waypoints=${session.waypoints.size} bitmap=${bitmap.width}x${bitmap.height} " +
            "calibrated=${transform != null} degenerate=${transform?.degenerate}")
        return true
    }

    /**
     * Pixel size to decode/render the map at: the map view's own size.
     *
     * Decoding or rendering more than the view can display is pure waste (4096x4096 ARGB is
     * 67 MB). During the first layout pass the view still measures 0x0, so fall back to
     * [DEFAULT_RENDER_TARGET]; onResume() reloads the session once the size is known.
     */
    private fun mapRenderTarget(): Pair<Int, Int> {
        val w = mapView.width
        val h = mapView.height
        return if (w > 0 && h > 0) Pair(w, h) else Pair(DEFAULT_RENDER_TARGET, DEFAULT_RENDER_TARGET)
    }

    // ── Session writing (background) ───────────────────────────────────────────

    /**
     * Coalesces a burst of waypoint edits into ONE write [WAYPOINT_SAVE_DELAY_MS] from now.
     * Every call resets the timer, so dragging a pin around produces a single write when the
     * user stops, not one per ACTION_UP.
     */
    private fun scheduleWaypointSave() {
        if (!::session.isInitialized) return
        saveHandler.removeCallbacks(waypointSaveRunnable)
        waypointSavePending = true
        saveHandler.postDelayed(waypointSaveRunnable, WAYPOINT_SAVE_DELAY_MS)
    }

    /** Runs a pending debounced save immediately (used before the activity goes away). */
    private fun flushPendingSave() {
        if (!waypointSavePending) return
        saveHandler.removeCallbacks(waypointSaveRunnable)
        waypointSaveRunnable.run()
    }

    /**
     * Serialises the current session and queues the write on the writer thread.
     *
     * **Every** session write in this activity goes through here — the debounced waypoint save,
     * the ~20-point track progress save, the last snapshot in onDestroy and the final save on
     * Stop. That uniformity is what makes them safe: the JSON is built on the main thread (the
     * only thread that mutates the session's ArrayLists) and the writes are queued on ONE
     * single-thread executor, so they execute one at a time and in submission order.
     *
     * Serialising them matters: [SessionRepository.writeAtomically] uses a single fixed
     * "<id>.json.tmp" name per session, so two writers running concurrently would truncate each
     * other's temp file and could publish a truncated or mixed session. With one executor they
     * can only queue up behind each other.
     */
    private fun saveSessionInBackground() {
        if (!::session.isInitialized) return
        val json = SessionRepository.sessionToJson(session)
        saveJsonInBackground(session.id, json)
    }

    /**
     * Queues the final write and waits (briefly) for the writer thread to reach it.
     *
     * Stop Recording wants the track on disk before the user leaves the screen, but it must not
     * bypass the executor: a progress write queued a moment earlier carries the OLD (partial)
     * track and would otherwise be able to land after the final one, silently truncating the
     * saved recording. Queuing the final write on the same single thread and waiting for a
     * follow-up marker guarantees it is written last. Falls back to writing inline if the
     * executor is already gone (activity tearing down).
     */
    private fun saveAndWait() {
        saveSessionInBackground()
        val executor = saveExecutor ?: run {
            SessionRepository.save(this, session)
            return
        }
        val done = CountDownLatch(1)
        try {
            executor.execute { done.countDown() }
        } catch (_: Exception) {
            SessionRepository.save(this, session)
            return
        }
        try {
            done.await(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Queues one write on the session-writer thread.
     *
     * [json] is already serialised (see [waypointSaveRunnable]); the application context is used
     * so a write that is still in flight when the activity is destroyed cannot leak it. The
     * executor is a single thread, so writes land in submission order and never interleave —
     * which matters now that [SessionRepository.writeAtomically] uses one fixed ".tmp" name per
     * session: two concurrent writers would fight over the same temp file.
     */
    private fun saveJsonInBackground(id: String, json: String) {
        val ctx = applicationContext
        val executor = saveExecutor ?: return
        executor.execute {
            try {
                SessionRepository.saveJson(ctx, id, json)
            } catch (e: Exception) {
                Log.w(TAG, "Session save failed ($id)", e)
                Diag.e(TAG, "session save failed ($id)", e)
            }
        }
    }

    /** Stops accepting new writes and waits (briefly) for the queued ones to finish. */
    private fun shutdownSaveExecutor() {
        val executor = saveExecutor ?: return
        saveExecutor = null
        executor.shutdown()
        try {
            // The queue is short (the debounce already collapsed the edits); a write that is
            // still running is normally done in milliseconds, so a couple of seconds is ample
            // and this is the last chance to keep the user's waypoints.
            executor.awaitTermination(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // ── Walk mode ─────────────────────────────────────────────────────────────

    private fun toggleWalkMode() {
        isWalkMode = !isWalkMode
        mapView.walkMode = isWalkMode
        updateWalkButton()
    }

    private fun updateWalkButton() {
        if (isWalkMode) {
            btnWalk.text = getString(R.string.map_btn_walk_on)
            btnWalk.backgroundTintList = ColorStateList.valueOf(0xFF6A1B9A.toInt())
        } else {
            btnWalk.text = getString(R.string.map_btn_walk)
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

    /**
     * Re-attach to a recording this session already has running (a notification tap, or the
     * user re-opened the map from the main screen while recording).
     *
     * MUST NOT call beginRecording(): that clears the recorded points. The service's
     * process-wide [TrackRecordingService.activeSessionId] is the handshake — a freshly
     * created activity is handed a fresh `isRecording == false`, and without this the
     * Record button would read "Record Track" and press its way into wiping the track.
     */
    private fun adoptRunningRecording() {
        if (isRecording || !::session.isInitialized) return
        if (TrackRecordingService.activeSessionId == session.id) {
            isRecording = true
            pendingStart = false
            // Own GPS must not keep running alongside the service's location updates.
            if (::fusedClient.isInitialized) stopOwnGps()
            if (::btnRecord.isInitialized) updateRecordButton()
            updateBackCallback()
            Diag.i(TAG, "adopting the running recording for session ${session.id}")
        }
    }

    /** Binds to the (possibly still running) recording service for this session. */
    private fun bindRecordingService() {
        if (!::session.isInitialized) return
        val serviceIntent = Intent(this, TrackRecordingService::class.java)
            .putExtra(EXTRA_SESSION_ID, session.id)
        try {
            bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            Diag.e(TAG, "bind to recording service failed", e)
        }
    }

    private fun doStartRecording() {
        if (debug()) Log.d(TAG, "doStartRecording (sdk=${Build.VERSION.SDK_INT})")

        isRecording = true
        // Every recording is exactly one track: the progress save fills this list in place.
        liveTrack = mutableListOf()
        updateBackCallback()
        stopOwnGps()

        // Set the intent flag BEFORE binding: onServiceConnected() reads it to decide
        // whether this is a fresh recording (open the gate) or a re-bind (keep the track).
        pendingStart = true

        val serviceIntent = Intent(this, TrackRecordingService::class.java)
            .putExtra(EXTRA_SESSION_ID, session.id)
        ContextCompat.startForegroundService(this, serviceIntent)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)

        // beginRecording() is called from onServiceConnected() only — never here, where
        // recordingService is still null (or would be a re-bind that must not clear data).

        updateRecordButton()
        Toast.makeText(this, R.string.map_recording_started, Toast.LENGTH_SHORT).show()
    }

    private fun stopRecording() {
        if (debug()) Log.d(TAG, "stopRecording (${recordingService?.getTrack()?.size ?: 0} points)")
        isRecording = false
        updateBackCallback()

        val finishedTrack = recordingService?.endRecording() ?: emptyList()
        val keptTrack = finishedTrack.size >= 2
        if (keptTrack) {
            // The final track REPLACES the in-progress copy that the progress saves put into
            // session.tracks — appending here would leave a duplicate of the same recording.
            completeLiveTrack(finishedTrack)
            // Deliberately still synchronous: the track must be on disk before the user leaves
            // this screen. A pending debounced waypoint write is dropped, not written later —
            // this save already contains the very same (live) waypoint and track state, so
            // running it afterwards would only duplicate the write.
            saveHandler.removeCallbacks(waypointSaveRunnable)
            waypointSavePending = false
            saveAndWait()
        } else {
            discardLiveTrack()
        }
        liveTrack = null
        mapView.setSavedTracks(completedTracks())   // the finished track joins the history
        mapView.setLiveTrack(emptyList())

        // Keep the ~20-point progress save out of the shutdown path below.
        recordingService?.onTrackProgress  = null
        recordingService?.locationListener = null
        try { unbindService(serviceConnection) } catch (_: Exception) {}
        recordingService = null
        stopService(Intent(this, TrackRecordingService::class.java))

        startOwnGps()
        updateRecordButton()
        // Say what actually happened: a track with fewer than two points is thrown away, and
        // "Track saved (0 points)" for that was a lie.
        val msg = if (keptTrack) getString(R.string.map_track_saved, finishedTrack.size)
                  else          getString(R.string.map_track_discarded)
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // ── In-progress track persistence ─────────────────────────────────────────

    /**
     * The service has ~20 more points: put them into the session and persist it.
     *
     * Runs on the main thread (the service's fused-location callback delivers there), so it can
     * touch the session lists and the views directly; the actual file write is handed to the
     * writer thread by [saveSessionInBackground].
     */
    private fun onServiceTrackProgress(points: List<TrackPoint>) {
        if (!::session.isInitialized) return
        val track = liveTrack ?: mutableListOf<TrackPoint>().also { liveTrack = it }
        track.clear()
        track.addAll(points)
        upsertLiveTrackInSession(track)
        // A pending waypoint write contains the same (now older) track state; let the progress
        // save be the one write, so the newest points cannot be overwritten by a stale JSON.
        saveHandler.removeCallbacks(waypointSaveRunnable)
        waypointSavePending = false
        saveSessionInBackground()
        mapView.setSavedTracks(completedTracks())
        mapView.setLiveTrack(points)
    }

    /** The tracks to draw as completed history: everything except the one being recorded. */
    private fun completedTracks(): List<List<TrackPoint>> =
        if (liveTrack == null) session.tracks else session.tracks.filter { it !== liveTrack }

    /**
     * Returns the track element of [session.tracks] that belongs to the running recording.
     *
     * [points] is the service's live track, which is authoritative for the geometry; the
     * session element (found by identity, or as the last track when the session was re-read
     * from disk in between) supplies the ordering/timestamp and — crucially — is REUSED rather
     * than duplicated, so the persisted copy is updated in place.
     */
    private fun adoptLiveTrack(points: List<TrackPoint>): MutableList<TrackPoint> {
        val track = ownedLiveTrack(points)
            ?: mutableListOf<TrackPoint>().also { session.tracks.add(it) }
        track.clear()
        track.addAll(points)
        return track
    }

    /**
     * Finds the session track that belongs to the running recording.
     *
     * 1. The live track still in this session object (normal case, and every config change) —
     *    found by identity.
     * 2. Otherwise the session was re-read from disk ([loadSession] runs on every onResume and
     *    fold, and unpersisted objects do not survive that). The progress save wrote a copy of
     *    our track, and since the service only ever APPENDS, that copy starts with exactly the
     *    same first point — which identifies it, whereas "the last track" could be a previous,
     *    completed recording that must not be touched.
     */
    private fun ownedLiveTrack(points: List<TrackPoint>): MutableList<TrackPoint>? {
        liveTrack?.let { current -> if (session.tracks.any { it === current }) return current }
        if (points.isEmpty()) return null
        return session.tracks.lastOrNull { it.isNotEmpty() && it.first() == points.first() }
    }

    /** Copies [points] into the session's live track element (adding it on first use). */
    private fun upsertLiveTrackInSession(points: List<TrackPoint>) {
        val current = liveTrack ?: return
        if (session.tracks.none { it === current }) session.tracks.add(current)
        current.clear()
        current.addAll(points)
    }

    /** Replaces the persisted in-progress track with the finished one. */
    private fun completeLiveTrack(finished: List<TrackPoint>) {
        val target = ownedLiveTrack(finished)
            ?: mutableListOf<TrackPoint>().also { session.tracks.add(it) }
        target.clear()
        target.addAll(finished)
        liveTrack = target
    }

    /** Drops a too-short (< 2 points) in-progress track again, e.g. an accidental tap on Record. */
    private fun discardLiveTrack() {
        val current = liveTrack ?: return
        session.tracks.removeAll { it === current }
        liveTrack = null
    }

    /** Enables the exit prompt exactly while a recording is running. */
    private fun updateBackCallback() {
        exitWhileRecordingCallback.isEnabled = isRecording
    }

    /**
     * Back was pressed while recording: ask what to do with the track.
     *
     * "Stop & save" finishes the recording (which writes the track to the session file
     * synchronously, see [stopRecording]) and only then leaves the screen. "Keep recording"
     * closes the dialog: the foreground service keeps collecting points, the progress hook
     * keeps saving them, and the activity may be re-opened from the notification.
     */
    private fun promptLeaveWhileRecording() {
        if (exitPromptShowing || isFinishing) return
        exitPromptShowing = true
        AlertDialog.Builder(this)
            .setTitle(R.string.map_exit_title)
            .setMessage(R.string.map_exit_message)
            .setPositiveButton(R.string.map_exit_stop_and_save) { _, _ ->
                exitPromptShowing = false
                stopRecording()
                // Our callback is disabled again by stopRecording(); this reaches the default
                // back handling and closes only this activity (MainActivity stays below us).
                saveHandler.post { onBackPressedDispatcher.onBackPressed() }
            }
            .setNegativeButton(R.string.map_exit_keep_recording) { _, _ ->
                exitPromptShowing = false
            }
            .setOnCancelListener { exitPromptShowing = false }
            .show()
    }

    private fun updateRecordButton() {
        if (isRecording) {
            btnRecord.text = getString(R.string.map_btn_record_stop)
            btnRecord.backgroundTintList = ColorStateList.valueOf(0xFFFF5722.toInt())
        } else {
            btnRecord.text = getString(R.string.map_btn_record)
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
            Toast.makeText(this, getString(R.string.map_location_error, e.message ?: ""),
                           Toast.LENGTH_LONG).show()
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
