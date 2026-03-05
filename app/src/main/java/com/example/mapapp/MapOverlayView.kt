package com.example.mapapp

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.min

/**
 * Custom View that draws the map bitmap with a live GPS dot.
 * Supports pinch-to-zoom and drag-to-pan.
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

    private val matrix = Matrix()
    private var scaleFactor = 1f
    private var translateX  = 0f
    private var translateY  = 0f

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val newScale = (scaleFactor * detector.scaleFactor).coerceIn(0.3f, 12f)
                translateX = detector.focusX - (detector.focusX - translateX) * (newScale / scaleFactor)
                translateY = detector.focusY - (detector.focusY - translateY) * (newScale / scaleFactor)
                scaleFactor = newScale
                invalidate()
                return true
            }
        })

    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                translateX -= dx; translateY -= dy; invalidate(); return true
            }
        })

    fun setMap(bitmap: Bitmap, transform: GeoTransform) {
        mapBitmap = bitmap; geoTransform = transform
        fitBitmapToView(); invalidate()
    }

    fun updateGpsPosition(latitude: Double, longitude: Double) {
        val (px, py) = (geoTransform ?: return).gpsToPixel(latitude, longitude)
        gpsDotPixelX = px; gpsDotPixelY = py; invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = mapBitmap ?: return
        matrix.reset()
        matrix.postScale(scaleFactor, scaleFactor)
        matrix.postTranslate(translateX, translateY)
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); fitBitmapToView() }

    private fun fitBitmapToView() {
        val bmp = mapBitmap ?: return
        if (width == 0 || height == 0) return
        scaleFactor = min(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        translateX = (width - bmp.width * scaleFactor) / 2f
        translateY = (height - bmp.height * scaleFactor) / 2f
    }
}
