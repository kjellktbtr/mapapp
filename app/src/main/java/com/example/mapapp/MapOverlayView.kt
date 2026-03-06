package com.example.mapapp

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.*

/**
 * Full-screen map view.
 *
 * FREE mode  (default)
 *   • Pinch to zoom
 *   • Two-finger rotate
 *   • Single-finger pan
 *
 * WALK mode
 *   • Pinch to zoom only — pan and rotation are driven by GPS
 *   • Map is rotated so the current travel direction points up
 *   • Current position is always centred on screen
 */
class MapOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    // ── Data ──────────────────────────────────────────────────────────────────
    private var mapBitmap:    Bitmap?       = null
    private var geoTransform: GeoTransform? = null

    // GPS position in bitmap-pixel space
    private var gpsBmpX: Float? = null
    private var gpsBmpY: Float? = null

    // Smoothed heading (degrees, 0 = north, clockwise)
    private var smoothedBearingSin = 0f
    private var smoothedBearingCos = 1f   // start pointing north
    private val bearingAlpha       = 0.15f // smoothing factor (lower = smoother)

    private var savedTracks: List<List<TrackPoint>> = emptyList()
    private var liveTrack:   List<TrackPoint>       = emptyList()

    // ── Walk mode ─────────────────────────────────────────────────────────────
    var walkMode: Boolean = false
        set(value) {
            field = value
            if (value) rebuildWalkMatrix()
            else       invalidate()
        }

    // Zoom level preserved and shared between modes
    private var currentScale: Float = 1f

    // ── View matrix (free mode) ───────────────────────────────────────────────
    // In walk mode this is rebuilt every GPS update; in free mode the user controls it.
    private val matrix = Matrix()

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
    private val savedTrackPaint  = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xBBBBBBBB.toInt(); style = Paint.Style.STROKE
        strokeWidth = 6f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val liveTrackPaint   = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF5722.toInt(); style = Paint.Style.STROKE
        strokeWidth = 7f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    // ── Scale gesture (used in both modes) ───────────────────────────────────
    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                currentScale *= factor
                if (walkMode) {
                    // Zoom around screen centre in walk mode
                    rebuildWalkMatrix()
                } else {
                    matrix.postScale(factor, factor, detector.focusX, detector.focusY)
                    extractScaleFromMatrix()
                }
                invalidate(); return true
            }
        })

    // ── Pan + rotate (free mode only) ────────────────────────────────────────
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

    /**
     * Called on every GPS update.
     * @param bearing  degrees clockwise from north (0–360), or NaN if unknown.
     */
    fun updateGpsPosition(lat: Double, lon: Double, bearing: Float) {
        val (px, py) = (geoTransform ?: return).gpsToPixel(lat, lon)
        gpsBmpX = px; gpsBmpY = py

        // Smooth the bearing using sin/cos components to avoid wrap artefacts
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

    /**
     * Rebuilds the view matrix for walk mode:
     *   1. Translate so the GPS bitmap pixel is at the origin.
     *   2. Scale by currentScale.
     *   3. Rotate so the travel direction points up  (angle = -bearing).
     *   4. Translate to screen centre.
     */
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

        if (!walkMode) {
            // Free mode: handle two-finger rotation
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN         -> activePointers = 1
                MotionEvent.ACTION_POINTER_DOWN -> {
                    activePointers = event.pointerCount
                    if (event.pointerCount >= 2) lastRotAngle = fingerAngle(event)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount >= 2) {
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
        } else {
            // Walk mode: track pointer count so scaleDetector still works
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN         -> activePointers = 1
                MotionEvent.ACTION_POINTER_DOWN -> activePointers = event.pointerCount
                MotionEvent.ACTION_POINTER_UP   -> activePointers = event.pointerCount - 1
                MotionEvent.ACTION_UP           -> activePointers = 0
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
            for (track in savedTracks) drawTrack(canvas, track, transform, savedTrackPaint)
            if (liveTrack.isNotEmpty())  drawTrack(canvas, liveTrack, transform, liveTrackPaint)
        }

        drawGpsDot(canvas)
    }

    private fun drawGpsDot(canvas: Canvas) {
        val px = gpsBmpX ?: return
        val py = gpsBmpY ?: return
        val screen = floatArrayOf(px, py)
        matrix.mapPoints(screen)
        val sx = screen[0]; val sy = screen[1]

        canvas.drawCircle(sx, sy, 40f, dotHaloPaint)
        canvas.drawCircle(sx, sy, 16f, dotRingPaint)
        canvas.drawCircle(sx, sy, 14f, dotFillPaint)

        // In walk mode draw a heading chevron above the dot
        if (walkMode) {
            val chevronPath = Path().apply {
                moveTo(sx,        sy - 32f)   // tip
                lineTo(sx - 14f,  sy - 14f)   // left base
                lineTo(sx,        sy - 20f)   // inner notch
                lineTo(sx + 14f,  sy - 14f)   // right base
                close()
            }
            canvas.drawPath(chevronPath, headingPaint)
        }
    }

    private fun drawTrack(canvas: Canvas, track: List<TrackPoint>,
                          transform: GeoTransform, paint: Paint) {
        if (track.size < 2) return
        val path = Path()
        track.forEachIndexed { i, pt ->
            val screen = floatArrayOf(*transform.gpsToPixel(pt.latitude, pt.longitude)
                .let { (x, y) -> floatArrayOf(x, y) })
            matrix.mapPoints(screen)
            if (i == 0) path.moveTo(screen[0], screen[1])
            else        path.lineTo(screen[0], screen[1])
        }
        canvas.drawPath(path, paint)
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fitBitmapToView()
    }

    /**
     * Initial fit: scale the bitmap to fill the view, store currentScale.
     * Also sets a sensible starting zoom for walk mode.
     */
    private fun fitBitmapToView() {
        val bmp = mapBitmap ?: return
        if (width == 0 || height == 0) return
        currentScale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        matrix.reset()
        matrix.postScale(currentScale, currentScale)
        matrix.postTranslate((width  - bmp.width  * currentScale) / 2f,
                             (height - bmp.height * currentScale) / 2f)
    }

    /**
     * After a free-mode pinch we read back the current scale from the matrix
     * so walk mode can resume at the same zoom level.
     */
    private fun extractScaleFromMatrix() {
        val values = FloatArray(9)
        matrix.getValues(values)
        // values[Matrix.MSCALE_X] holds the x-scale (ignoring rotation)
        currentScale = sqrt((values[Matrix.MSCALE_X].toDouble().pow(2) +
                             values[Matrix.MSKEW_Y] .toDouble().pow(2))).toFloat()
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
}
