package com.example.mapapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.os.Bundle
import android.os.Looper
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import java.io.File
import kotlin.math.*

class CalibrationActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_PATH = "image_path"
        const val EXTRA_SESSION_ID = "session_id"
    }

    // ── Views ─────────────────────────────────────────────────────────────────
    private lateinit var imageView: ImageView
    private lateinit var tvInstruction: TextView
    private lateinit var tvGpsStatus: TextView
    private lateinit var tvAccuracy: TextView
    private lateinit var btnConfirm: Button
    private lateinit var btnRemovePoint: Button

    // ── Map state ─────────────────────────────────────────────────────────────
    private lateinit var originalBitmap: Bitmap
    private var session: MapSession? = null
    private var isImproveMode = false
    private var step = 1
    private var pendingPoint1: CalibrationPoint? = null

    // ── GPS ───────────────────────────────────────────────────────────────────
    private var currentGps: Triple<Double, Double, Float>? = null   // lat, lon, accuracy
    private lateinit var fusedClient: FusedLocationProviderClient
    private val locationRequest = LocationRequest.Builder(
        Priority.PRIORITY_HIGH_ACCURACY, 1000
    ).setMinUpdateIntervalMillis(500).build()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            currentGps = Triple(loc.latitude, loc.longitude, loc.accuracy)
            tvGpsStatus.text = "GPS  %.6f,  %.6f".format(loc.latitude, loc.longitude)
            tvAccuracy.text  = "±%.0f m".format(loc.accuracy)
            tvAccuracy.setTextColor(when {
                loc.accuracy < 10 -> 0xFF66BB6A.toInt()
                loc.accuracy < 30 -> 0xFFFFCA28.toInt()
                else              -> 0xFFEF5350.toInt()
            })
        }
    }

    // ── View transform (pan + zoom + rotate) ──────────────────────────────────
    // We maintain a Matrix that maps bitmap pixels → ImageView screen pixels.
    // Inverting it lets us convert any screen tap → bitmap pixel.
    private val viewMatrix    = Matrix()
    private val inverseMatrix = Matrix()

    // For detecting a tap vs. a pan/zoom gesture
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var touchMoved  = false

    // For two-finger rotation
    private var lastAngle = 0f      // angle (degrees) between finger 0 and finger 1
    private var pointerCount = 0

    private lateinit var scaleDetector: ScaleGestureDetector

    // ── Tap result ────────────────────────────────────────────────────────────
    // The bitmap-space coordinate of the last confirmed tap (null = none yet)
    private var tapPoint: PointF? = null

    // ─────────────────────────────────────────────────────────────────────────
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_calibration)

        imageView      = findViewById(R.id.imageView)
        tvInstruction  = findViewById(R.id.tvInstruction)
        tvGpsStatus    = findViewById(R.id.tvGpsStatus)
        tvAccuracy     = findViewById(R.id.tvAccuracy)
        btnConfirm     = findViewById(R.id.btnConfirm)
        btnRemovePoint = findViewById(R.id.btnRemovePoint)

        // ── Load image ───────────────────────────────────────────────────────
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        if (sessionId != null) {
            isImproveMode = true
            session = SessionRepository.load(this, sessionId) ?: run {
                Toast.makeText(this, "Session not found", Toast.LENGTH_LONG).show()
                finish(); return
            }
            originalBitmap = BitmapFactory.decodeFile(session!!.photoPath)
        } else {
            val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH) ?: run { finish(); return }
            originalBitmap = BitmapFactory.decodeFile(imagePath)
        }

        // Use matrix scale type so we control the transform ourselves
        imageView.scaleType = ImageView.ScaleType.MATRIX

        // ── Scale gesture detector ───────────────────────────────────────────
        scaleDetector = ScaleGestureDetector(this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    applyScaleAround(detector.scaleFactor, detector.focusX, detector.focusY)
                    return true
                }
            })

        // ── Touch handler ─────────────────────────────────────────────────────
        imageView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            handleTouch(event)
            true
        }

        btnConfirm.setOnClickListener     { confirmPoint() }
        btnConfirm.isEnabled = false

        btnRemovePoint.setOnClickListener { showRemovePointDialog() }
        btnRemovePoint.isEnabled = false

        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        if (hasLocationPermission()) startGps()
        else {
            tvGpsStatus.text = "Location permission not granted"
            tvAccuracy.text  = "Go back and allow location"
            tvAccuracy.setTextColor(0xFFEF5350.toInt())
        }

        showStep(if (isImproveMode) 3 else 1)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (hasLocationPermission()) fusedClient.removeLocationUpdates(locationCallback)
    }

    // ── Called once we know the ImageView size ────────────────────────────────
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && viewMatrix.isIdentity) fitImageToView()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Touch handling
    // ─────────────────────────────────────────────────────────────────────────

    private fun handleTouch(event: MotionEvent) {
        when (event.actionMasked) {

            MotionEvent.ACTION_DOWN -> {
                touchStartX = event.x; touchStartY = event.y
                touchMoved = false; pointerCount = 1
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                pointerCount = event.pointerCount
                if (event.pointerCount == 2) lastAngle = fingerAngle(event)
            }

            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress) {
                    if (event.pointerCount == 1) {
                        // Pan
                        val dx = event.x - touchStartX
                        val dy = event.y - touchStartY
                        if (abs(dx) > 5 || abs(dy) > 5) touchMoved = true
                        viewMatrix.postTranslate(dx, dy)
                        touchStartX = event.x; touchStartY = event.y
                        applyMatrix()
                    } else if (event.pointerCount == 2) {
                        // Rotate around the midpoint of the two fingers
                        touchMoved = true
                        val newAngle = fingerAngle(event)
                        val delta = newAngle - lastAngle
                        // Ignore huge jumps (finger lift artefacts)
                        if (abs(delta) < 45f) {
                            val cx = (event.getX(0) + event.getX(1)) / 2f
                            val cy = (event.getY(0) + event.getY(1)) / 2f
                            viewMatrix.postRotate(delta, cx, cy)
                            applyMatrix()
                        }
                        lastAngle = newAngle
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                pointerCount = event.pointerCount - 1
                // Reset pan origin to remaining finger so there's no jump
                val remaining = if (event.actionIndex == 0) 1 else 0
                touchStartX = event.getX(remaining); touchStartY = event.getY(remaining)
                touchMoved = true   // don't register as tap after lifting second finger
            }

            MotionEvent.ACTION_UP -> {
                if (!touchMoved && pointerCount == 1) {
                    handleTap(event.x, event.y)
                }
            }
        }
    }

    /** Returns the angle (degrees) of the vector from pointer 0 to pointer 1. */
    private fun fingerAngle(event: MotionEvent): Float {
        val dx = event.getX(1) - event.getX(0)
        val dy = event.getY(1) - event.getY(0)
        return Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
    }

    /** Apply zoom around a screen point. */
    private fun applyScaleAround(factor: Float, focusX: Float, focusY: Float) {
        touchMoved = true
        viewMatrix.postScale(factor, factor, focusX, focusY)
        applyMatrix()
    }

    private fun applyMatrix() {
        imageView.imageMatrix = viewMatrix
        viewMatrix.invert(inverseMatrix)
        redrawMarkers()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Tap → bitmap pixel
    // ─────────────────────────────────────────────────────────────────────────

    private fun handleTap(screenX: Float, screenY: Float) {
        // Convert screen tap → bitmap pixel using the inverted view matrix
        val pts = floatArrayOf(screenX, screenY)
        inverseMatrix.mapPoints(pts)
        val bitmapX = pts[0].coerceIn(0f, originalBitmap.width - 1f)
        val bitmapY = pts[1].coerceIn(0f, originalBitmap.height - 1f)

        tapPoint = PointF(bitmapX, bitmapY)
        redrawMarkers()
        btnConfirm.isEnabled = true
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Step UI
    // ─────────────────────────────────────────────────────────────────────────

    private fun showStep(s: Int) {
        step = s; tapPoint = null; btnConfirm.isEnabled = false
        val hasPoints = (session?.calibrationPoints?.size ?: 0) > 0 || pendingPoint1 != null
        btnRemovePoint.isEnabled = hasPoints
        tvInstruction.text = when (s) {
            1 -> "STEP 1 of 2\n\nStand at a spot you can identify on the map.\n" +
                 "Pinch/rotate to zoom in for precision, then tap that spot and press Confirm."
            2 -> "STEP 2 of 2\n\nWalk to a DIFFERENT identifiable location (further = more accurate).\n" +
                 "Zoom in for precision, then tap that spot and press Confirm."
            3 -> {
                val n = session?.calibrationPoints?.size ?: 0
                "ADD POINT  ($n saved so far)\n\n" +
                "Stand at a spot you can see on the map.\n" +
                "Zoom/rotate for precision, then tap and Confirm."
            }
            else -> ""
        }
        redrawMarkers()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Confirm / Remove
    // ─────────────────────────────────────────────────────────────────────────

    private fun confirmPoint() {
        val tap = tapPoint ?: return Toast.makeText(this, "Tap the map first", Toast.LENGTH_SHORT).show()
        val gps = currentGps ?: return Toast.makeText(this, "Waiting for GPS…", Toast.LENGTH_SHORT).show()
        val cp  = CalibrationPoint(tap.x, tap.y, gps.first, gps.second)

        when {
            isImproveMode -> {
                session!!.calibrationPoints.add(cp)
                SessionRepository.save(this, session!!)
                Toast.makeText(this, "Point ${session!!.calibrationPoints.size} saved!", Toast.LENGTH_LONG).show()
                startActivity(Intent(this, MapViewActivity::class.java).apply {
                    putExtra(MapViewActivity.EXTRA_SESSION_ID, session!!.id)
                })
                finish()
            }
            step == 1 -> {
                pendingPoint1 = cp
                btnRemovePoint.isEnabled = true
                Toast.makeText(this, "Point 1 saved! Walk to a second location.", Toast.LENGTH_LONG).show()
                showStep(2)
            }
            step == 2 -> {
                val p1 = pendingPoint1 ?: return
                val dx = cp.pixelX - p1.pixelX; val dy = cp.pixelY - p1.pixelY
                if (sqrt((dx * dx + dy * dy).toDouble()) < 50) {
                    Toast.makeText(this, "Points too close together — choose spots further apart.", Toast.LENGTH_LONG).show()
                    return
                }
                createAndOpenSession(listOf(p1, cp))
            }
        }
    }

    private fun showRemovePointDialog() {
        val allPoints = buildPointList()
        if (allPoints.isEmpty()) return

        val labels = allPoints.mapIndexed { i, p ->
            "Point ${i + 1}  —  pixel (${p.pixelX.toInt()}, ${p.pixelY.toInt()})" +
            "\n  GPS %.5f, %.5f".format(p.latitude, p.longitude)
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Remove a calibration point")
            .setItems(labels) { _, index -> removePoint(index) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Returns all points in order: saved session points, then pendingPoint1,
     * matching the numbered labels shown in the UI.
     */
    private fun buildPointList(): List<CalibrationPoint> {
        val list = mutableListOf<CalibrationPoint>()
        session?.calibrationPoints?.let { list.addAll(it) }
        pendingPoint1?.let { list.add(it) }
        return list
    }

    private fun removePoint(index: Int) {
        val sessionPts = session?.calibrationPoints
        val sessionSize = sessionPts?.size ?: 0

        if (index < sessionSize) {
            // Remove from saved session
            sessionPts!!.removeAt(index)
            if (isImproveMode) {
                SessionRepository.save(this, session!!)
                Toast.makeText(this, "Point removed and saved.", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Point removed.", Toast.LENGTH_SHORT).show()
            }
        } else {
            // It's pendingPoint1
            pendingPoint1 = null
            step = 1
            Toast.makeText(this, "Point 1 removed.", Toast.LENGTH_SHORT).show()
        }

        tapPoint = null
        btnConfirm.isEnabled = false
        btnRemovePoint.isEnabled = buildPointList().isNotEmpty()
        showStep(if (isImproveMode) 3 else step)
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Session creation
    // ─────────────────────────────────────────────────────────────────────────

    private fun createAndOpenSession(points: List<CalibrationPoint>) {
        val id = SessionRepository.newId()
        val sourceFile = File(intent.getStringExtra(EXTRA_IMAGE_PATH)!!)
        val savedPhotoPath = SessionRepository.copyPhotoIntoStorage(this, sourceFile, id)
        val dateStr = android.text.format.DateFormat.getDateFormat(this).format(java.util.Date())
        val newSession = MapSession(
            id = id, name = "Map $dateStr", photoPath = savedPhotoPath,
            calibrationPoints = points.toMutableList()
        )
        SessionRepository.save(this, newSession)
        startActivity(Intent(this, MapViewActivity::class.java).apply {
            putExtra(MapViewActivity.EXTRA_SESSION_ID, id)
        })
        finish()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  GPS
    // ─────────────────────────────────────────────────────────────────────────

    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

    private fun startGps() {
        try {
            fusedClient.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
            tvGpsStatus.text = "GPS: searching…"
        } catch (e: SecurityException) {
            tvGpsStatus.text = "GPS error: ${e.message}"
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Drawing
    // ─────────────────────────────────────────────────────────────────────────

    private fun redrawMarkers() {
        val bmp = originalBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // All confirmed points
        buildPointList().forEachIndexed { i, p ->
            drawMarker(canvas, paint, p.pixelX, p.pixelY, Color.GREEN, "${i + 1}")
        }
        // Current un-confirmed tap
        tapPoint?.let {
            val nextLabel = "${buildPointList().size + 1}?"
            drawMarker(canvas, paint, it.x, it.y, Color.RED, nextLabel)
        }
        imageView.setImageBitmap(bmp)
        imageView.imageMatrix = viewMatrix
    }

    private fun drawMarker(canvas: Canvas, paint: Paint, x: Float, y: Float, color: Int, label: String) {
        paint.color = Color.WHITE; paint.style = Paint.Style.FILL
        canvas.drawCircle(x, y, 22f, paint)
        paint.color = color
        canvas.drawCircle(x, y, 18f, paint)
        paint.color = Color.WHITE; paint.textSize = 22f; paint.textAlign = Paint.Align.CENTER
        canvas.drawText(label, x, y + 8f, paint)
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Initial fit-to-view
    // ─────────────────────────────────────────────────────────────────────────

    private fun fitImageToView() {
        val vw = imageView.width.toFloat();  if (vw == 0f) return
        val vh = imageView.height.toFloat()
        val bw = originalBitmap.width.toFloat()
        val bh = originalBitmap.height.toFloat()
        val scale = minOf(vw / bw, vh / bh)
        val dx = (vw - bw * scale) / 2f
        val dy = (vh - bh * scale) / 2f
        viewMatrix.reset()
        viewMatrix.postScale(scale, scale)
        viewMatrix.postTranslate(dx, dy)
        applyMatrix()
    }
}
