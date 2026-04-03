package com.example.mapapp

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.*

class MapOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    // ── Data ──────────────────────────────────────────────────────────────────
    private var mapBitmap:    Bitmap?       = null
    private var geoTransform: GeoTransform? = null
    private var gpsBmpX:      Float?        = null
    private var gpsBmpY:      Float?        = null

    private var savedTracks:  List<List<TrackPoint>> = emptyList()
    private var liveTrack:    List<TrackPoint>       = emptyList()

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
                if (!walkMode && activePointers == 1) {
                    matrix.postTranslate(-dx, -dy); invalidate()
                }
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

    fun updateGpsPosition(lat: Double, lon: Double, bearing: Float) {
        val (px, py) = (geoTransform ?: return).gpsToPixel(lat, lon)
        gpsBmpX = px; gpsBmpY = py
        if (!bearing.isNaN()) {
            val rad = Math.toRadians(bearing.toDouble())
            smoothedBearingSin = lerp(smoothedBearingSin, sin(rad).toFloat(), bearingAlpha)
            smoothedBearingCos = lerp(smoothedBearingCos, cos(rad).toFloat(), bearingAlpha)
        }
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
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN         -> activePointers = 1
            MotionEvent.ACTION_POINTER_DOWN -> {
                activePointers = event.pointerCount
                if (!walkMode && event.pointerCount >= 2) lastRotAngle = fingerAngle(event)
            }
            MotionEvent.ACTION_MOVE -> {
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
            MotionEvent.ACTION_POINTER_UP -> activePointers = event.pointerCount - 1
            MotionEvent.ACTION_UP         -> activePointers = 0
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
