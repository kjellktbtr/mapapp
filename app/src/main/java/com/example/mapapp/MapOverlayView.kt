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
        waypoints.clear(); waypoints.addAll(list); invalidate()
    }

    // ── Drag state ────────────────────────────────────────────────────────────
    private val touchSlop        = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var dragCandidateIdx: Int?    = null
    private var dragActive:       Boolean = false
    private var dragDownX         = 0f
    private var dragDownY         = 0f

    // ── Walk mode ─────────────────────────────────────────────────────────────
    var walkMode: Boolean = false
        set(value) { field = value; if (value) rebuildWalkMatrix() else invalidate() }

    private var currentScale       = 1f
    private var smoothedBearingSin = 0f
    private var smoothedBearingCos = 1f
    private val bearingAlpha       = 0.35f  // higher = faster heading response

    // ── Matrix ────────────────────────────────────────────────────────────────
    private val matrix = Matrix()

    /** Returns the current matrix values (9 floats) so callers can persist zoom. */
    fun getMatrixValues(): FloatArray = FloatArray(9).also { matrix.getValues(it) }

    /** Restore a matrix previously obtained from getMatrixValues(). */
    fun restoreMatrixValues(values: FloatArray) {
        matrix.setValues(values)
        currentScale = extractScale(values)
        invalidate()
    }

    // ── Paints ────────────────────────────────────────────────────────────────
    private val bitmapPaint      = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dotFillPaint     = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2979FF.toInt(); style = Paint.Style.FILL }
    private val dotRingPaint     = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 4f }
    private val dotHaloPaint     = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x402979FF; style = Paint.Style.FILL }
    private val headingPaint     = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFF5722.toInt(); style = Paint.Style.FILL }

    // Navigation target paints
    private val targetLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE
        strokeWidth = 4f; pathEffect = DashPathEffect(floatArrayOf(20f, 12f), 0f) }
    private val targetMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF6F00.toInt(); style = Paint.Style.FILL }
    private val targetMarkerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 3f }
    private val targetLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 48f; typeface = Typeface.DEFAULT_BOLD }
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
                val f = detector.scaleFactor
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
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onWaypointsChanged?.invoke(waypoints.toList())
                invalidate()
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (dragActive) return false
                val idx = hitTestWaypoint(e.x, e.y) ?: return false
                waypoints.removeAt(idx)
                onWaypointsChanged?.invoke(waypoints.toList())
                invalidate()
                return true
            }
        })

    private var activePointers = 0
    private var lastRotAngle   = 0f

    // ── Public API ────────────────────────────────────────────────────────────

    fun setMap(bitmap: Bitmap, transform: GeoTransform) {
        mapBitmap = bitmap; geoTransform = transform
        fitBitmapToView(); invalidate()
    }

    fun updateGpsPosition(lat: Double, lon: Double, bearing: Float, speed: Float = Float.NaN) {
        val (px, py) = (geoTransform ?: return).gpsToPixel(lat, lon)
        gpsBmpX = px; gpsBmpY = py
        gpsLat = lat; gpsLon = lon
        gpsSpeed = if (!speed.isNaN()) speed else null
        if (!bearing.isNaN()) {
            val rad = Math.toRadians(bearing.toDouble())
            smoothedBearingSin = lerp(smoothedBearingSin, sin(rad).toFloat(), bearingAlpha)
            smoothedBearingCos = lerp(smoothedBearingCos, cos(rad).toFloat(), bearingAlpha)
        }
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
                    if (transform != null && candidateIdx != null) {
                        val inv = Matrix()
                        if (matrix.invert(inv)) {
                            val pt = floatArrayOf(event.x, event.y)
                            inv.mapPoints(pt)
                            val (newLat, newLon) = transform.pixelToGps(pt[0], pt[1])
                            val oldTs = waypoints[candidateIdx].timestamp
                            waypoints[candidateIdx] = WaypointPoint(newLat, newLon, oldTs)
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
                if (dragActive) {
                    // Persist the moved waypoint; do NOT forward to detectors (would trigger delete)
                    onWaypointsChanged?.invoke(waypoints.toList())
                    dragActive        = false
                    dragCandidateIdx  = null
                } else {
                    dragCandidateIdx = null
                    scaleDetector.onTouchEvent(event)
                    gestureDetector.onTouchEvent(event)
                }
            }
        }
        return true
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
     * Clamped to a minimum of 3 screen pixels so tracks stay visible when zoomed out.
     */
    private fun drawTrack(canvas: Canvas, track: List<TrackPoint>,
                          transform: GeoTransform, refLat: Double, paint: Paint) {
        if (track.size < 2) return

        val mpp = transform.metersPerPixel(refLat)
        if (mpp > 0) {
            val bitmapPxPerMetre = 1.0 / mpp
            val strokePx = (1.0 * bitmapPxPerMetre * currentScale).toFloat()
            paint.strokeWidth = maxOf(10.0f, strokePx)
        } else {
            paint.strokeWidth = 10.0f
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
        canvas.drawCircle(sx, sy, 40f, dotHaloPaint)
        canvas.drawCircle(sx, sy, 16f, dotRingPaint)
        canvas.drawCircle(sx, sy, 14f, dotFillPaint)
        if (walkMode) {
            val path = Path().apply {
                moveTo(sx,       sy - 32f)
                lineTo(sx - 14f, sy - 14f)
                lineTo(sx,       sy - 20f)
                lineTo(sx + 14f, sy - 14f)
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
            onWaypointsChanged?.invoke(waypoints.toList())
            invalidate()
        }
    }

    private fun fmtDist(metres: Double) =
        if (metres >= 1000) "%.2f km".format(metres / 1000.0) else "%.0f m".format(metres)

    private fun fmtEta(metres: Double): String? {
        val s = gpsSpeed ?: return null
        if (s < SPEED_THRESHOLD) return null
        val secs = (metres / s).toInt()
        return if (secs >= 3600) "%d:%02d:%02d".format(secs / 3600, (secs % 3600) / 60, secs % 60)
               else              "%02d:%02d".format(secs / 60, secs % 60)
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
            if (dx * dx + dy * dy < 50f * 50f) return i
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
            canvas.drawCircle(scr[0], scr[1], 18f, targetMarkerPaint)
            canvas.drawCircle(scr[0], scr[1], 18f, targetMarkerRingPaint)
        }

        // Distances
        val nextDist  = distMeters(lat, lon, waypoints[0].latitude, waypoints[0].longitude)
        var totalDist = nextDist
        for (i in 0 until waypoints.size - 1) {
            totalDist += distMeters(waypoints[i].latitude, waypoints[i].longitude,
                                    waypoints[i+1].latitude, waypoints[i+1].longitude)
        }

        // Label position: 80 px along line from GPS toward waypoints[0]
        val scr0     = screenCoords[0]
        val ldx      = scr0[0] - gpsSrc[0]
        val ldy      = scr0[1] - gpsSrc[1]
        val lineDist = sqrt(ldx * ldx + ldy * ldy)
        val offset   = 80f
        val lx: Float; val ly: Float
        if (lineDist > 0.001f) {
            lx = gpsSrc[0] + ldx / lineDist * offset
            ly = gpsSrc[1] + ldy / lineDist * offset
        } else {
            lx = gpsSrc[0]; ly = gpsSrc[1] - offset
        }

        val pad = 12f
        if (waypoints.size == 1) {
            val eta   = fmtEta(nextDist)
            val label = if (eta != null) "${fmtDist(nextDist)} · $eta" else fmtDist(nextDist)
            val bounds = Rect()
            targetLabelPaint.getTextBounds(label, 0, label.length, bounds)
            canvas.drawRoundRect(
                lx - bounds.width() / 2f - pad, ly - bounds.height() - pad,
                lx + bounds.width() / 2f + pad, ly + pad,
                8f, 8f, targetLabelBgPaint
            )
            canvas.drawText(label, lx - bounds.width() / 2f, ly, targetLabelPaint)
        } else {
            val etaNext  = fmtEta(nextDist)
            val etaTotal = fmtEta(totalDist)
            val line1 = "→ ${fmtDist(nextDist)}" + if (etaNext  != null) " · $etaNext"  else ""
            val line2 = "∑ ${fmtDist(totalDist)}" + if (etaTotal != null) " · $etaTotal" else ""
            val b1 = Rect(); val b2 = Rect()
            targetLabelPaint.getTextBounds(line1, 0, line1.length, b1)
            targetLabelPaint.getTextBounds(line2, 0, line2.length, b2)
            val lineH    = b1.height().toFloat()
            val spacing  = 6f
            val boxW     = maxOf(b1.width(), b2.width()).toFloat()
            val boxH     = lineH * 2 + spacing + pad * 2
            canvas.drawRoundRect(
                lx - boxW / 2f - pad, ly - boxH,
                lx + boxW / 2f + pad, ly + pad,
                8f, 8f, targetLabelBgPaint
            )
            canvas.drawText(line1, lx - b1.width() / 2f, ly - lineH - spacing, targetLabelPaint)
            canvas.drawText(line2, lx - b2.width() / 2f, ly,                   targetLabelPaint)
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh); fitBitmapToView()
    }

    private fun fitBitmapToView() {
        val bmp = mapBitmap ?: return
        if (width == 0 || height == 0) return
        currentScale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        matrix.reset()
        matrix.postScale(currentScale, currentScale)
        matrix.postTranslate((width  - bmp.width  * currentScale) / 2f,
                             (height - bmp.height * currentScale) / 2f)
    }

    private fun extractScale(values: FloatArray): Float =
        sqrt(values[Matrix.MSCALE_X].toDouble().pow(2) +
             values[Matrix.MSKEW_Y] .toDouble().pow(2)).toFloat()

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
}
