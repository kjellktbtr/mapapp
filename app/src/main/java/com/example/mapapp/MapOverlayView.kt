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
 *   - Pinch to zoom
 *   - Two-finger rotate
 *   - Single-finger pan
 *   - Live GPS dot
 */
class MapOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private var mapBitmap: Bitmap? = null
    private var geoTransform: GeoTransform? = null
    private var gpsDotPixelX: Float? = null
    private var gpsDotPixelY: Float? = null

    private val bitmapPaint  = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dotFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2979FF.toInt(); style = Paint.Style.FILL }
    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 4f }
    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x402979FF; style = Paint.Style.FILL }

    // Single matrix for all transforms: scale + rotation + translation
    private val matrix = Matrix()

    // ── Scale gesture ────────────────────────────────────────────────────────
    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                matrix.postScale(detector.scaleFactor, detector.scaleFactor,
                    detector.focusX, detector.focusY)
                invalidate(); return true
            }
        })

    // ── Pan gesture ──────────────────────────────────────────────────────────
    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent,
                                  dx: Float, dy: Float): Boolean {
                if (activePointers == 1) {   // only pan with one finger
                    matrix.postTranslate(-dx, -dy)
                    invalidate()
                }
                return true
            }
        })

    // ── Rotation tracking ────────────────────────────────────────────────────
    private var lastRotationAngle = 0f
    private var activePointers = 0

    // ─────────────────────────────────────────────────────────────────────────
    //  Public API
    // ─────────────────────────────────────────────────────────────────────────

    fun setMap(bitmap: Bitmap, transform: GeoTransform) {
        mapBitmap = bitmap; geoTransform = transform
        fitBitmapToView(); invalidate()
    }

    fun updateGpsPosition(latitude: Double, longitude: Double) {
        val (px, py) = (geoTransform ?: return).gpsToPixel(latitude, longitude)
        gpsDotPixelX = px; gpsDotPixelY = py; invalidate()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Touch
    // ─────────────────────────────────────────────────────────────────────────

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN         -> activePointers = 1
            MotionEvent.ACTION_POINTER_DOWN -> {
                activePointers = event.pointerCount
                if (event.pointerCount == 2) lastRotationAngle = fingerAngle(event)
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 2 && !scaleDetector.isInProgress) {
                    val newAngle = fingerAngle(event)
                    val delta = newAngle - lastRotationAngle
                    if (abs(delta) < 45f) {     // ignore artefacts from finger lift
                        val cx = (event.getX(0) + event.getX(1)) / 2f
                        val cy = (event.getY(0) + event.getY(1)) / 2f
                        matrix.postRotate(delta, cx, cy)
                        invalidate()
                    }
                    lastRotationAngle = newAngle
                }
            }
            MotionEvent.ACTION_POINTER_UP   -> activePointers = event.pointerCount - 1
            MotionEvent.ACTION_UP           -> activePointers = 0
        }
        return true
    }

    private fun fingerAngle(event: MotionEvent): Float {
        val dx = event.getX(1) - event.getX(0)
        val dy = event.getY(1) - event.getY(0)
        return Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Drawing
    // ─────────────────────────────────────────────────────────────────────────

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = mapBitmap ?: return
        canvas.drawBitmap(bmp, matrix, bitmapPaint)

        val dotPx = gpsDotPixelX ?: return
        val dotPy = gpsDotPixelY ?: return
        val screenPt = floatArrayOf(dotPx, dotPy)
        matrix.mapPoints(screenPt)
        val sx = screenPt[0]; val sy = screenPt[1]

        canvas.drawCircle(sx, sy, 40f, dotHaloPaint)
        canvas.drawCircle(sx, sy, 16f, dotRingPaint)
        canvas.drawCircle(sx, sy, 14f, dotFillPaint)
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Helpers
    // ─────────────────────────────────────────────────────────────────────────

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fitBitmapToView()
    }

    private fun fitBitmapToView() {
        val bmp = mapBitmap ?: return
        if (width == 0 || height == 0) return
        val scale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        val dx = (width  - bmp.width  * scale) / 2f
        val dy = (height - bmp.height * scale) / 2f
        matrix.reset()
        matrix.postScale(scale, scale)
        matrix.postTranslate(dx, dy)
    }
}
