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
 * Full-screen map view with:
 *   • Pinch to zoom
 *   • Two-finger rotate  (runs simultaneously with pinch, not blocked by it)
 *   • Single-finger pan
 *   • Live GPS dot
 *   • Recorded track polylines
 */
class MapOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    // ── Data ──────────────────────────────────────────────────────────────────
    private var mapBitmap:    Bitmap?       = null
    private var geoTransform: GeoTransform? = null
    private var gpsDotPx:     Float?        = null
    private var gpsDotPy:     Float?        = null

    /** All saved tracks (from the session). Updated by MapViewActivity. */
    private var savedTracks: List<List<TrackPoint>> = emptyList()

    /** The track currently being recorded (may be empty). */
    private var liveTrack: List<TrackPoint> = emptyList()

    // ── Paints ────────────────────────────────────────────────────────────────
    private val bitmapPaint  = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2979FF.toInt(); style = Paint.Style.FILL }
    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 4f }
    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x402979FF; style = Paint.Style.FILL }

    // Saved tracks: semi-transparent grey
    private val savedTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xBBBBBBBB.toInt(); style = Paint.Style.STROKE
        strokeWidth = 6f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    // Live track: bright orange-red
    private val liveTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF5722.toInt(); style = Paint.Style.STROKE
        strokeWidth = 7f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    // ── View matrix ───────────────────────────────────────────────────────────
    private val matrix = Matrix()

    // ── Scale gesture ─────────────────────────────────────────────────────────
    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                matrix.postScale(detector.scaleFactor, detector.scaleFactor,
                    detector.focusX, detector.focusY)
                invalidate(); return true
            }
        })

    // ── Pan gesture ───────────────────────────────────────────────────────────
    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent,
                                  dx: Float, dy: Float): Boolean {
                if (currentPointers == 1) {
                    matrix.postTranslate(-dx, -dy); invalidate()
                }
                return true
            }
        })

    // ── Rotation tracking ─────────────────────────────────────────────────────
    // We track this ourselves, independently of ScaleGestureDetector,
    // so rotation and pinch-zoom work simultaneously.
    private var currentPointers = 0
    private var lastRotAngle    = 0f   // angle (deg) of vector finger0→finger1

    // ── Public API ────────────────────────────────────────────────────────────

    fun setMap(bitmap: Bitmap, transform: GeoTransform) {
        mapBitmap = bitmap; geoTransform = transform
        fitBitmapToView(); invalidate()
    }

    fun updateGpsPosition(lat: Double, lon: Double) {
        val (px, py) = (geoTransform ?: return).gpsToPixel(lat, lon)
        gpsDotPx = px; gpsDotPy = py; invalidate()
    }

    fun setSavedTracks(tracks: List<List<TrackPoint>>) {
        savedTracks = tracks; invalidate()
    }

    fun setLiveTrack(track: List<TrackPoint>) {
        liveTrack = track; invalidate()
    }

    // ── Touch ─────────────────────────────────────────────────────────────────

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Both detectors see every event
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> currentPointers = 1

            MotionEvent.ACTION_POINTER_DOWN -> {
                currentPointers = event.pointerCount
                // Snapshot the starting angle for rotation tracking
                if (event.pointerCount >= 2) lastRotAngle = fingerAngle(event)
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    // Rotation: compute delta from last snapshot.
                    // This runs simultaneously with ScaleGestureDetector.
                    val newAngle = fingerAngle(event)
                    val delta    = newAngle - lastRotAngle
                    // Ignore jumps > 30° (finger lift / touch-order swap artefacts)
                    if (abs(delta) < 30f) {
                        val cx = (event.getX(0) + event.getX(1)) / 2f
                        val cy = (event.getY(0) + event.getY(1)) / 2f
                        matrix.postRotate(delta, cx, cy)
                        invalidate()
                    }
                    lastRotAngle = newAngle
                }
            }

            MotionEvent.ACTION_POINTER_UP -> currentPointers = event.pointerCount - 1
            MotionEvent.ACTION_UP         -> currentPointers = 0
        }
        return true
    }

    /** Angle in degrees of the vector from pointer[0] to pointer[1]. */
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
            // Draw saved tracks underneath live track
            for (track in savedTracks) {
                drawTrack(canvas, track, transform, savedTrackPaint)
            }
            // Draw live track on top
            if (liveTrack.isNotEmpty()) {
                drawTrack(canvas, liveTrack, transform, liveTrackPaint)
            }
        }

        // GPS dot on top of everything
        val px = gpsDotPx ?: return
        val py = gpsDotPy ?: return
        val screen = floatArrayOf(px, py)
        matrix.mapPoints(screen)
        canvas.drawCircle(screen[0], screen[1], 40f, dotHaloPaint)
        canvas.drawCircle(screen[0], screen[1], 16f, dotRingPaint)
        canvas.drawCircle(screen[0], screen[1], 14f, dotFillPaint)
    }

    private fun drawTrack(canvas: Canvas, track: List<TrackPoint>,
                          transform: GeoTransform, paint: Paint) {
        if (track.size < 2) return
        val path = Path()
        track.forEachIndexed { i, pt ->
            val (bmpX, bmpY) = transform.gpsToPixel(pt.latitude, pt.longitude)
            val screen = floatArrayOf(bmpX, bmpY)
            matrix.mapPoints(screen)
            if (i == 0) path.moveTo(screen[0], screen[1])
            else        path.lineTo(screen[0], screen[1])
        }
        canvas.drawPath(path, paint)
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh); fitBitmapToView()
    }

    private fun fitBitmapToView() {
        val bmp = mapBitmap ?: return
        if (width == 0 || height == 0) return
        val scale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        matrix.reset()
        matrix.postScale(scale, scale)
        matrix.postTranslate((width  - bmp.width  * scale) / 2f,
                             (height - bmp.height * scale) / 2f)
    }
}
