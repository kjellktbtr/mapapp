package com.example.mapapp

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.*

class MapOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        private const val SPEED_THRESHOLD = 0.5f  // m/s — hide ETA below this

        /** Zoom ceiling, as a multiple of the fit-to-view scale (= 1:1 bitmap pixels at 40x). */
        private const val MAX_ZOOM_FACTOR = 40f

        /** Dot colour before an accuracy figure has been reported. */
        private const val DOT_COLOR_UNKNOWN = 0xFF2979FF.toInt()
    }

    // ── Data ──────────────────────────────────────────────────────────────────
    private var mapBitmap:    Bitmap?       = null
    private var geoTransform: GeoTransform? = null
    private var gpsBmpX:      Float?        = null
    private var gpsBmpY:      Float?        = null
    private var gpsLat:       Double?       = null
    private var gpsLon:       Double?       = null
    private var gpsSpeed:     Float?        = null

    private var savedTracks:  List<List<TrackPoint>> = emptyList()
    private var liveTrack:    List<TrackPoint>       = emptyList()

    // ── Navigation waypoints ──────────────────────────────────────────────────
    private val waypoints = mutableListOf<WaypointPoint>()
    var onWaypointsChanged: ((List<WaypointPoint>) -> Unit)? = null

    fun getWaypoints(): List<WaypointPoint> = waypoints.toList()
    fun setWaypoints(list: List<WaypointPoint>) {
        waypoints.clear(); waypoints.addAll(list)
        // The list was replaced wholesale — any index/identity we held is stale.
        endDrag()
        invalidate()
    }

    // ── Drag state ────────────────────────────────────────────────────────────
    private val touchSlop        = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    // The dragged waypoint is remembered by VALUE (its timestamp) as well as index: the list
    // can shrink underneath us (GPS auto-remove inside 5 m, tap-to-delete, setWaypoints),
    // and an index alone would then point at a different waypoint or out of bounds.
    private var dragCandidateIdx: Int?    = null
    private var dragCandidateTs:  Long?   = null
    private var dragActive:       Boolean = false
    private var dragDownX         = 0f
    private var dragDownY         = 0f

    // ── Walk mode ─────────────────────────────────────────────────────────────
    var walkMode: Boolean = false
        set(value) { field = value; if (value) rebuildWalkMatrix() else invalidate() }

    private var currentScale       = 1f
    /**
     * Fit-to-view scale, i.e. the smallest scale the map may be shown at — the value
     * [fitBitmapToView] installs. Zoom is clamped to [minScale, minScale * MAX_ZOOM_FACTOR] so
     * neither pinching out to absurd magnifications (a 40 MP scan at 1000x) nor pinching in
     * below the fitted size (the map disappears into a dot) is possible.
     */
    private var minScale           = 0f
    private var smoothedBearingSin = 0f
    private var smoothedBearingCos = 1f
    private val bearingAlpha       = 0.35f  // higher = faster heading response

    // ── Matrix ────────────────────────────────────────────────────────────────
    private val matrix = Matrix()
    /** Scratch matrix for touch -> bitmap coordinate mapping (avoids a per-event alloc). */
    private val inv = Matrix()
    /** Matrix parked by [restoreMatrixValues] while the view is still 0x0; see [onSizeChanged]. */
    private var pendingMatrix: FloatArray? = null

    /** Returns the current matrix values (9 floats) so callers can persist zoom. */
    fun getMatrixValues(): FloatArray = FloatArray(9).also { matrix.getValues(it) }

    /**
     * Restore a matrix previously obtained from [getMatrixValues].
     *
     * When the view has not been laid out yet (fold/unfold re-inflates it, so the size is
     * still 0x0 at the moment the activity restores), the values are parked and applied by
     * [onSizeChanged] instead of being overwritten by the fit-to-view — otherwise the fold
     * would silently reset the zoom.
     */
    fun restoreMatrixValues(values: FloatArray) {
        // A matrix captured while the view had a different size (fold/unfold, rotation) can hold
        // a scale today's range no longer allows; clamp it, so a restore cannot smuggle in a
        // zoom the user could not have reached. The linear part is scaled about the origin and
        // the translation is kept, which is all that is needed to re-enter the legal range.
        val restored = values.copyOf()
        val scale    = extractScale(restored)
        val clamped  = clampScale(scale)
        if (scale > 0f && clamped != scale) {
            val k = clamped / scale
            restored[Matrix.MSCALE_X] *= k
            restored[Matrix.MSKEW_X]  *= k
            restored[Matrix.MSCALE_Y] *= k
            restored[Matrix.MSKEW_Y]  *= k
        }
        matrix.setValues(restored)
        currentScale = extractScale(restored)
        pendingMatrix = if (width == 0 || height == 0) values.copyOf() else null
        invalidate()
    }

    // ── Density ───────────────────────────────────────────────────────────────
    /**
     * Device density, captured once: every UI size below is written in dp and multiplied by
     * this, so the GPS dot, the waypoint markers and the labels keep the SAME PHYSICAL size on
     * a 1x emulator and on a 2.75x phone. Before this, all of them were raw pixels: a 40 px
     * halo was comfortable on a 1x device and nearly invisible on a modern phone.
     *
     * Only sizes are converted. Anything measured in bitmap pixels (the map's own coordinate
     * frame) or in metres on the ground is left alone — see drawTrack(), where the stroke is
     * computed from metres-per-pixel and only its screen-space FLOOR becomes dp.
     */
    private val density: Float = context.resources.displayMetrics.density

    /** Converts a dp value to pixels. Float in, float out: radii survive sub-pixel scaling. */
    private fun dp(v: Float): Float = v * density

    // ── Paints ────────────────────────────────────────────────────────────────
    private val bitmapPaint      = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dotFillPaint     = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = DOT_COLOR_UNKNOWN; style = Paint.Style.FILL }
    private val dotRingPaint     = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(4f) }
    private val dotHaloPaint     = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x402979FF; style = Paint.Style.FILL }
    private val headingPaint     = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFF5722.toInt(); style = Paint.Style.FILL }

    // Navigation target paints
    private val targetLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE
        strokeWidth = dp(4f); pathEffect = DashPathEffect(floatArrayOf(dp(20f), dp(12f)), 0f) }
    private val targetMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF6F00.toInt(); style = Paint.Style.FILL }
    private val targetMarkerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(3f) }
    private val targetLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = dp(48f); typeface = Typeface.DEFAULT_BOLD }
    private val targetLabelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC000000.toInt(); style = Paint.Style.FILL }

    // Track paints — stroke width is set dynamically in drawTrack()
    private val savedTrackPaint  = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xC055FFFF.toInt(); style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val liveTrackPaint   = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xC0FFFF55.toInt(); style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    // ── Gestures ──────────────────────────────────────────────────────────────
    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                // Clamp the RESULTING scale, not the pinch factor: the factor is reduced to
                // whatever is still allowed (1f = no-op at a limit), so neither pinching out
                // past minScale * MAX_ZOOM_FACTOR nor in below minScale is possible, however
                // fast the gesture is.
                val f = clampScale(currentScale * detector.scaleFactor) /
                        currentScale.coerceAtLeast(1e-6f)
                if (f == 0f || f == 1f) return true
                currentScale *= f
                if (walkMode) rebuildWalkMatrix()
                else { matrix.postScale(f, f, detector.focusX, detector.focusY); invalidate() }
                return true
            }
        })

    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent,
                                  dx: Float, dy: Float): Boolean {
                if (dragActive) return true
                if (!walkMode && activePointers == 1) {
                    matrix.postTranslate(-dx, -dy); invalidate()
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (dragActive) return
                val transform = geoTransform ?: return
                val inv = Matrix()
                if (!matrix.invert(inv)) return
                val pt = floatArrayOf(e.x, e.y)
                inv.mapPoints(pt)
                val (lat, lon) = transform.pixelToGps(pt[0], pt[1])
                val idx = bestInsertIndex(lat, lon)
                waypoints.add(idx, WaypointPoint(lat, lon))
                clearDragCandidate()          // indices shifted
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onWaypointsChanged?.invoke(waypoints.toList())
                invalidate()
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (dragActive) return false
                val idx = hitTestWaypoint(e.x, e.y) ?: return false
                if (idx !in waypoints.indices) { clearDragCandidate(); return false }
                waypoints.removeAt(idx)
                clearDragCandidate()          // indices shifted
                onWaypointsChanged?.invoke(waypoints.toList())
                invalidate()
                return true
            }
        })

    private var activePointers = 0
    private var lastRotAngle   = 0f

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Installs a new map bitmap. **The view takes ownership of it.**
     *
     * Loading a session used to decode a 4000x3000 photo (~48 MB as ARGB_8888) and simply drop
     * the previous one on the floor: the old bitmap stayed alive until the next GC happened to
     * collect it, so for a while two full-size maps were resident and opening a second session
     * could push the app over its heap limit.  The previous bitmap is therefore recycled here.
     *
     * Two guards, both load-bearing:
     *  - `previous !== bitmap`: reloading the SAME session (onResume, fold/unfold) may hand back
     *    the very bitmap already installed; recycling it would leave the view drawing a
     *    recycled bitmap (a hard crash in native code).
     *  - `!previous.isRecycled`: never touch an already dead bitmap.
     * Nothing else holds a reference: MapViewActivity only passes the bitmap here and keeps no
     * copy, so the view is the single owner.
     *
     * [transform] is **null** for a session that is not calibrated yet (fewer than two
     * calibration points). That is a normal state: the map is drawn, tracks are drawn in GPS
     * space, and only the GPS dot needs the transform — so it simply does not appear until the
     * second point is added (see [updateGpsPosition]).
     */
    fun setMap(bitmap: Bitmap, transform: GeoTransform?) {
        val previous = mapBitmap
        mapBitmap = bitmap; geoTransform = transform
        if (previous != null && previous !== bitmap && !previous.isRecycled) {
            previous.recycle()
        }
        fitBitmapToView(); invalidate()
    }

    /**
     * Colours the GPS dot by fix accuracy, per the thresholds documented in README.md:
     * green under 10 m, amber under 30 m, red at 30 m or worse, and the neutral blue
     * before any accuracy figure has been reported.
     */
    fun setGpsAccuracy(accuracyMeters: Float) {
        val color = when {
            accuracyMeters.isNaN() || accuracyMeters < 0f -> DOT_COLOR_UNKNOWN
            accuracyMeters < 10f -> 0xFF66BB6A.toInt()   // green
            accuracyMeters < 30f -> 0xFFFFCA28.toInt()   // amber
            else                 -> 0xFFEF5350.toInt()   // red
        }
        if (dotFillPaint.color != color) {
            dotFillPaint.color = color
            invalidate()
        }
    }

    fun updateGpsPosition(
        lat: Double, lon: Double, bearing: Float, speed: Float = Float.NaN,
        accuracy: Float = Float.NaN
    ) {
        if (!accuracy.isNaN()) setGpsAccuracy(accuracy)
        // Record the position even when there is no transform yet: a session created
        // session-first (zero calibration points) still navigates — the waypoint distance /
        // ETA labels work from lat/lon alone, and only the dot needs a pixel position.
        gpsLat = lat; gpsLon = lon
        gpsSpeed = if (!speed.isNaN()) speed else null
        if (!bearing.isNaN()) {
            val rad = Math.toRadians(bearing.toDouble())
            smoothedBearingSin = lerp(smoothedBearingSin, sin(rad).toFloat(), bearingAlpha)
            smoothedBearingCos = lerp(smoothedBearingCos, cos(rad).toFloat(), bearingAlpha)
        }
        // No transform => not calibrated yet: gpsBmpX/gpsBmpY stay null, so drawGpsDot()
        // returns early and no dot is drawn. That is the intended "position unknown" state.
        val t = geoTransform ?: return
        val (px, py) = t.gpsToPixel(lat, lon)
        gpsBmpX = px; gpsBmpY = py
        checkTargetProximity()
        if (walkMode) rebuildWalkMatrix() else invalidate()
    }

    fun setSavedTracks(tracks: List<List<TrackPoint>>) { savedTracks = tracks; invalidate() }
    fun setLiveTrack(track: List<TrackPoint>)          { liveTrack   = track;  invalidate() }

    // ── Walk-mode matrix ──────────────────────────────────────────────────────
    private fun rebuildWalkMatrix() {
        val px = gpsBmpX ?: return
        val py = gpsBmpY ?: return
        if (width == 0 || height == 0) return
        val bearingDeg = Math.toDegrees(
            atan2(smoothedBearingSin.toDouble(), smoothedBearingCos.toDouble())
        ).toFloat()
        matrix.reset()
        matrix.postTranslate(-px, -py)
        matrix.postScale(currentScale, currentScale)
        matrix.postRotate(-bearingDeg)
        matrix.postTranslate(width / 2f, height / 2f)
        invalidate()
    }

    // ── Touch ─────────────────────────────────────────────────────────────────
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointers = 1
                dragDownX = event.x; dragDownY = event.y
                dragCandidateIdx = hitTestWaypoint(event.x, event.y)
                dragCandidateTs  = dragCandidateIdx?.let { waypoints.getOrNull(it)?.timestamp }
                // Always forward DOWN so detectors can start tracking (needed for single-tap)
                scaleDetector.onTouchEvent(event)
                gestureDetector.onTouchEvent(event)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                activePointers = event.pointerCount
                if (!walkMode && event.pointerCount >= 2) lastRotAngle = fingerAngle(event)
                scaleDetector.onTouchEvent(event)
                gestureDetector.onTouchEvent(event)
            }
            MotionEvent.ACTION_MOVE -> {
                val candidateIdx = dragCandidateIdx
                if (candidateIdx != null && !dragActive) {
                    val moved = hypot(event.x - dragDownX, event.y - dragDownY)
                    if (moved > touchSlop) {
                        dragActive = true
                        // Cancel gesture detector to stop long-press timer and suppress onScroll
                        val cancel = MotionEvent.obtain(event).also { it.action = MotionEvent.ACTION_CANCEL }
                        gestureDetector.onTouchEvent(cancel)
                        cancel.recycle()
                    }
                }
                if (dragActive) {
                    val transform = geoTransform
                    if (transform != null) {
                        // The list may have shrunk since ACTION_DOWN (GPS auto-remove inside
                        // 5 m, tap-delete, setWaypoints).  Re-resolve the dragged waypoint by
                        // its timestamp and bounds-check the index before EVERY access.
                        val idx = resolveDragIndex()
                        if (idx == null) {
                            // The dragged waypoint disappeared; keep the gesture swallowed.
                            clearDragCandidate()
                        } else if (matrix.invert(inv)) {
                            val pt = floatArrayOf(event.x, event.y)
                            inv.mapPoints(pt)
                            val (newLat, newLon) = transform.pixelToGps(pt[0], pt[1])
                            val oldTs = waypoints[idx].timestamp
                            waypoints[idx] = WaypointPoint(newLat, newLon, oldTs)
                            invalidate()
                        }
                    }
                    // Do not forward to detectors while dragging
                } else {
                    scaleDetector.onTouchEvent(event)
                    gestureDetector.onTouchEvent(event)
                    if (!walkMode && event.pointerCount >= 2) {
                        val newAngle = fingerAngle(event)
                        val delta    = newAngle - lastRotAngle
                        if (abs(delta) < 30f) {
                            val cx = (event.getX(0) + event.getX(1)) / 2f
                            val cy = (event.getY(0) + event.getY(1)) / 2f
                            matrix.postRotate(delta, cx, cy)
                            invalidate()
                        }
                        lastRotAngle = newAngle
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                activePointers = event.pointerCount - 1
                scaleDetector.onTouchEvent(event)
                gestureDetector.onTouchEvent(event)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointers = 0
                val wasDragging = dragActive
                if (wasDragging) {
                    // Persist the moved waypoint; do NOT forward to detectors (would trigger delete)
                    onWaypointsChanged?.invoke(waypoints.toList())
                }
                endDrag()
                if (!wasDragging) {
                    scaleDetector.onTouchEvent(event)
                    gestureDetector.onTouchEvent(event)
                }
            }
        }
        return true
    }

    /**
     * Forgets *which* waypoint is being dragged, without ending the gesture.
     *
     * The ACTION_MOVE branch then simply stops moving anything while ACTION_UP still takes
     * the drag path (persist, no forwarding to the tap detectors) — so an abandoned drag can
     * neither crash nor turn into an accidental "tap to delete" of another waypoint.
     */
    private fun clearDragCandidate() {
        dragCandidateIdx = null
        dragCandidateTs  = null
    }

    /** Forgets the dragged waypoint and ends the drag gesture. */
    private fun endDrag() {
        clearDragCandidate()
        dragActive = false
    }

    /**
     * Re-resolves the waypoint being dragged, preferring identity (timestamp) over the index
     * captured at ACTION_DOWN, and validates the result against the current list.
     *
     * Returns null (and the caller abandons the drag) when the waypoint no longer exists.
     */
    private fun resolveDragIndex(): Int? {
        val ts = dragCandidateTs
        if (ts != null) {
            val byValue = waypoints.indexOfFirst { it.timestamp == ts }
            if (byValue >= 0) {
                dragCandidateIdx = byValue
                return byValue
            }
            return null                       // the waypoint we were dragging is gone
        }
        val idx = dragCandidateIdx ?: return null
        if (idx !in waypoints.indices) return null
        return idx
    }

    private fun fingerAngle(event: MotionEvent): Float {
        val dx = event.getX(1) - event.getX(0)
        val dy = event.getY(1) - event.getY(0)
        return Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
    }

    // ── Drawing ───────────────────────────────────────────────────────────────
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = mapBitmap ?: return
        canvas.drawBitmap(bmp, matrix, bitmapPaint)

        val transform = geoTransform
        if (transform != null) {
            val refLat = gpsBmpY?.let { transform.pixelToGps(gpsBmpX ?: 0f, it).first }
                ?: transform.points.firstOrNull()?.latitude ?: 0.0

            for (track in savedTracks) drawTrack(canvas, track, transform, refLat, savedTrackPaint)
            if (liveTrack.isNotEmpty())  drawTrack(canvas, liveTrack, transform, refLat, liveTrackPaint)
        }

        drawGpsDot(canvas)
        drawWaypoints(canvas)
    }

    /**
     * Draws a track with scale-aware stroke width.
     *
     * Target: 1.0 m wide on the ground.
     * The stroke is drawn in screen-pixel space (after mapPoints), so:
     *   bitmapPxPerMetre = 1 / transform.metersPerPixel(lat)
     *   screenPxPerBitmapPx = currentScale  (approx — ignores rotation, close enough)
     *   strokePx = 1.0 * bitmapPxPerMetre * screenPxPerBitmapPx
     * Clamped to a minimum of 10 dp so tracks stay visible when zoomed out. That floor is the
     * only SCREEN size here, so it is the only value converted to dp — the computed part is
     * derived from the map's own metres-per-pixel and must stay in screen pixels.
     */
    private fun drawTrack(canvas: Canvas, track: List<TrackPoint>,
                          transform: GeoTransform, refLat: Double, paint: Paint) {
        if (track.size < 2) return

        val mpp = transform.metersPerPixel(refLat)
        if (mpp > 0) {
            val bitmapPxPerMetre = 1.0 / mpp
            val strokePx = (1.0 * bitmapPxPerMetre * currentScale).toFloat()
            paint.strokeWidth = maxOf(dp(10f), strokePx)
        } else {
            paint.strokeWidth = dp(10f)
        }

        val path = Path()
        track.forEachIndexed { i, pt ->
            val (bmpX, bmpY) = transform.gpsToPixel(pt.latitude, pt.longitude)
            val s = floatArrayOf(bmpX, bmpY)
            matrix.mapPoints(s)
            if (i == 0) path.moveTo(s[0], s[1]) else path.lineTo(s[0], s[1])
        }
        canvas.drawPath(path, paint)
    }

    private fun drawGpsDot(canvas: Canvas) {
        val px = gpsBmpX ?: return
        val py = gpsBmpY ?: return
        val s = floatArrayOf(px, py); matrix.mapPoints(s)
        val sx = s[0]; val sy = s[1]
        canvas.drawCircle(sx, sy, dp(40f), dotHaloPaint)
        canvas.drawCircle(sx, sy, dp(16f), dotRingPaint)
        canvas.drawCircle(sx, sy, dp(14f), dotFillPaint)
        if (walkMode) {
            val path = Path().apply {
                moveTo(sx,             sy - dp(32f))
                lineTo(sx - dp(14f),   sy - dp(14f))
                lineTo(sx,             sy - dp(20f))
                lineTo(sx + dp(14f),   sy - dp(14f))
                close()
            }
            canvas.drawPath(path, headingPaint)
        }
    }

    // ── Navigation waypoints ──────────────────────────────────────────────────

    private fun checkTargetProximity() {
        if (waypoints.isEmpty()) return
        val lat = gpsLat ?: return
        val lon = gpsLon ?: return
        val wp  = waypoints[0]
        if (distMeters(lat, lon, wp.latitude, wp.longitude) < 5.0) {
            waypoints.removeAt(0)
            // Everything after index 0 shifted down by one: a drag in progress would now
            // point at the next waypoint (and, after the last removal, out of bounds).
            // resolveDragIndex() re-finds the dragged point by value, so clearing the cached
            // index/identity keeps the drag correct rather than silently moving the wrong pin.
            clearDragCandidate()
            onWaypointsChanged?.invoke(waypoints.toList())
            invalidate()
        }
    }

    private fun fmtDist(metres: Double): String =
        if (metres >= 1000) context.getString(R.string.map_dist_km, metres / 1000.0)
        else                context.getString(R.string.map_dist_m, metres)

    private fun fmtEta(metres: Double): String? {
        val s = gpsSpeed ?: return null
        if (s < SPEED_THRESHOLD) return null
        val secs = (metres / s).toInt()
        return if (secs >= 3600)
            context.getString(R.string.map_eta_hms, secs / 3600, (secs % 3600) / 60, secs % 60)
        else
            context.getString(R.string.map_eta_ms, secs / 60, secs % 60)
    }

    private fun distMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val m      = 111_320.0
        val cosLat = cos(Math.toRadians(lat1))
        val dLat   = (lat2 - lat1) * m
        val dLon   = (lon2 - lon1) * m * cosLat
        return sqrt(dLat * dLat + dLon * dLon)
    }

    private fun hitTestWaypoint(sx: Float, sy: Float): Int? {
        val transform = geoTransform ?: return null
        waypoints.forEachIndexed { i, wp ->
            val (bmpX, bmpY) = transform.gpsToPixel(wp.latitude, wp.longitude)
            val s = floatArrayOf(bmpX, bmpY)
            matrix.mapPoints(s)
            val dx = sx - s[0]; val dy = sy - s[1]
            val hitR = dp(50f)                // comfortable thumb target, in dp not bitmap px
            if (dx * dx + dy * dy < hitR * hitR) return i
        }
        return null
    }

    private fun bestInsertIndex(lat: Double, lon: Double): Int {
        if (waypoints.isEmpty()) return 0
        val gLat = gpsLat; val gLon = gpsLon
        var bestIdx  = 0
        var bestCost = Double.MAX_VALUE
        val n = waypoints.size
        for (i in 0..n) {
            val prevLat: Double; val prevLon: Double
            if (i == 0 && gLat != null && gLon != null) {
                prevLat = gLat; prevLon = gLon
            } else if (i == 0) {
                prevLat = waypoints[0].latitude; prevLon = waypoints[0].longitude
            } else {
                prevLat = waypoints[i - 1].latitude; prevLon = waypoints[i - 1].longitude
            }
            val cost = if (i < n) {
                val nextWp = waypoints[i]
                distMeters(prevLat, prevLon, lat, lon) +
                distMeters(lat, lon, nextWp.latitude, nextWp.longitude) -
                distMeters(prevLat, prevLon, nextWp.latitude, nextWp.longitude)
            } else {
                distMeters(prevLat, prevLon, lat, lon)
            }
            if (cost < bestCost) { bestCost = cost; bestIdx = i }
        }
        return bestIdx
    }

    private fun drawWaypoints(canvas: Canvas) {
        if (waypoints.isEmpty()) return
        val lat       = gpsLat       ?: return
        val lon       = gpsLon       ?: return
        val transform = geoTransform ?: return

        val gpsSrc = floatArrayOf(gpsBmpX ?: return, gpsBmpY ?: return)
        matrix.mapPoints(gpsSrc)

        // Map each waypoint to screen coords
        val screenCoords = waypoints.map { wp ->
            val (bmpX, bmpY) = transform.gpsToPixel(wp.latitude, wp.longitude)
            floatArrayOf(bmpX, bmpY).also { matrix.mapPoints(it) }
        }

        // Draw dashed polyline GPS → wp[0] → wp[1] → …
        val path = Path()
        path.moveTo(gpsSrc[0], gpsSrc[1])
        for (scr in screenCoords) path.lineTo(scr[0], scr[1])
        canvas.drawPath(path, targetLinePaint)

        // Draw markers at every waypoint
        for (scr in screenCoords) {
            canvas.drawCircle(scr[0], scr[1], dp(18f), targetMarkerPaint)
            canvas.drawCircle(scr[0], scr[1], dp(18f), targetMarkerRingPaint)
        }

        // Distances
        val nextDist  = distMeters(lat, lon, waypoints[0].latitude, waypoints[0].longitude)
        var totalDist = nextDist
        for (i in 0 until waypoints.size - 1) {
            totalDist += distMeters(waypoints[i].latitude, waypoints[i].longitude,
                                    waypoints[i+1].latitude, waypoints[i+1].longitude)
        }

        // Label position: 80 dp along the line from GPS toward waypoints[0]
        val scr0     = screenCoords[0]
        val ldx      = scr0[0] - gpsSrc[0]
        val ldy      = scr0[1] - gpsSrc[1]
        val lineDist = sqrt(ldx * ldx + ldy * ldy)
        val offset   = dp(80f)
        val lx: Float; val ly: Float
        if (lineDist > 0.001f) {
            lx = gpsSrc[0] + ldx / lineDist * offset
            ly = gpsSrc[1] + ldy / lineDist * offset
        } else {
            lx = gpsSrc[0]; ly = gpsSrc[1] - offset
        }

        val pad = dp(12f)
        if (waypoints.size == 1) {
            val eta   = fmtEta(nextDist)
            val label = if (eta != null) context.getString(R.string.map_label_eta, fmtDist(nextDist), eta)
                        else fmtDist(nextDist)
            val bounds = Rect()
            targetLabelPaint.getTextBounds(label, 0, label.length, bounds)
            canvas.drawRoundRect(
                lx - bounds.width() / 2f - pad, ly - bounds.height() - pad,
                lx + bounds.width() / 2f + pad, ly + pad,
                dp(8f), dp(8f), targetLabelBgPaint
            )
            canvas.drawText(label, lx - bounds.width() / 2f, ly, targetLabelPaint)
        } else {
            val etaNext  = fmtEta(nextDist)
            val etaTotal = fmtEta(totalDist)
            val line1 = if (etaNext != null)
                context.getString(R.string.map_label_next_eta, fmtDist(nextDist), etaNext)
            else
                context.getString(R.string.map_label_next, fmtDist(nextDist))
            val line2 = if (etaTotal != null)
                context.getString(R.string.map_label_total_eta, fmtDist(totalDist), etaTotal)
            else
                context.getString(R.string.map_label_total, fmtDist(totalDist))
            val b1 = Rect(); val b2 = Rect()
            targetLabelPaint.getTextBounds(line1, 0, line1.length, b1)
            targetLabelPaint.getTextBounds(line2, 0, line2.length, b2)
            val lineH    = b1.height().toFloat()
            val spacing  = dp(6f)
            val boxW     = maxOf(b1.width(), b2.width()).toFloat()
            val boxH     = lineH * 2 + spacing + pad * 2
            canvas.drawRoundRect(
                lx - boxW / 2f - pad, ly - boxH,
                lx + boxW / 2f + pad, ly + pad,
                dp(8f), dp(8f), targetLabelBgPaint
            )
            canvas.drawText(line1, lx - b1.width() / 2f, ly - lineH - spacing, targetLabelPaint)
            canvas.drawText(line2, lx - b2.width() / 2f, ly,                   targetLabelPaint)
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val pending = pendingMatrix
        if (pending != null) {
            // A restored zoom/pan must survive the (re)layout: keep the scale, and shift so
            // whatever was at the centre of the old view stays at the centre of the new one.
            pendingMatrix = null
            matrix.setValues(pending)
            if (oldw > 0 && oldh > 0) {
                matrix.postTranslate((w - oldw) / 2f, (h - oldh) / 2f)
            }
            currentScale = extractScale(pending)
            invalidate()
        } else {
            fitBitmapToView()
        }
    }

    private fun fitBitmapToView() {
        val bmp = mapBitmap ?: return
        if (width == 0 || height == 0) return
        // The fit-to-view scale IS the minimum zoom: showing the map smaller than the screen it
        // was fitted to is never useful. Everything else (pinch, restore) clamps to [minScale,
        // minScale * MAX_ZOOM_FACTOR]. Stored before the matrix is built, because
        // clampScale()/the gesture handler read it.
        minScale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        currentScale = minScale
        matrix.reset()
        matrix.postScale(currentScale, currentScale)
        matrix.postTranslate((width  - bmp.width  * currentScale) / 2f,
                             (height - bmp.height * currentScale) / 2f)
    }

    /**
     * Fit-to-view scale for the current view size, computed once if it is not known yet.
     *
     * The view can be asked to clamp (pinch, [restoreMatrixValues]) BEFORE the first layout, and
     * before the restored matrix has been re-applied by [onSizeChanged] — without this, an
     * out-of-range zoom would slip through unclamped in that window.
     */
    private fun minAllowedScale(): Float {
        if (minScale <= 0f) {
            val bmp = mapBitmap
            if (bmp != null && bmp.width > 0 && bmp.height > 0 && width > 0 && height > 0) {
                minScale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
            }
        }
        return minScale
    }

    /** Clamps [scale] into [minScale, minScale * MAX_ZOOM_FACTOR]; no-op if not computable. */
    private fun clampScale(scale: Float): Float {
        val min = minAllowedScale()
        if (min <= 0f) return scale
        return scale.coerceIn(min, min * MAX_ZOOM_FACTOR)
    }

    private fun extractScale(values: FloatArray): Float =
        sqrt(values[Matrix.MSCALE_X].toDouble().pow(2) +
             values[Matrix.MSKEW_Y] .toDouble().pow(2)).toFloat()

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
}
