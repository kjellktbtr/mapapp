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
        const val EXTRA_IMAGE_PATH    = "image_path"
        const val EXTRA_SESSION_ID    = "session_id"
        /** FloatArray(9) — pass the MapViewActivity matrix so we restore zoom. */
        const val EXTRA_MATRIX_VALUES = "matrix_values"
    }

    // ── Views ─────────────────────────────────────────────────────────────────
    private lateinit var imageView:      ImageView
    private lateinit var tvInstruction:  TextView
    private lateinit var tvGpsStatus:    TextView
    private lateinit var tvAccuracy:     TextView
    private lateinit var btnConfirm:     Button
    private lateinit var btnRemovePoint: Button

    // ── Map state ─────────────────────────────────────────────────────────────
    private lateinit var originalBitmap: Bitmap
    private var session:      MapSession? = null
    private var isImproveMode = false
    private var step          = 1
    private var pendingPoint1: CalibrationPoint? = null

    // ── GPS ───────────────────────────────────────────────────────────────────
    private var currentGps: Triple<Double, Double, Float>? = null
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
            redrawMarkers()   // refresh estimated-position dot as GPS improves
        }
    }

    // ── View transform (pan + zoom + rotate) ──────────────────────────────────
    private val viewMatrix    = Matrix()
    private val inverseMatrix = Matrix()
    private var touchStartX   = 0f
    private var touchStartY   = 0f
    private var touchMoved    = false
    private var lastAngle     = 0f
    private var pointerCount  = 0

    private lateinit var scaleDetector: ScaleGestureDetector

    // ── Tap result ────────────────────────────────────────────────────────────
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
            originalBitmap = BitmapFactory.decodeFile(
                intent.getStringExtra(EXTRA_IMAGE_PATH) ?: run { finish(); return }
            )
        }

        imageView.scaleType = ImageView.ScaleType.MATRIX

        scaleDetector = ScaleGestureDetector(this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    touchMoved = true
                    viewMatrix.postScale(detector.scaleFactor, detector.scaleFactor,
                        detector.focusX, detector.focusY)
                    applyMatrix(); return true
                }
            })

        imageView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            handleTouch(event); true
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

    // Restore matrix after the ImageView has been laid out and has a size
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || imageView.width == 0) return

        val passedMatrix = intent.getFloatArrayExtra(EXTRA_MATRIX_VALUES)
        if (passedMatrix != null) {
            // Restore the zoom/pan the user had in MapViewActivity
            viewMatrix.setValues(passedMatrix)
            applyMatrix()
        } else if (viewMatrix.isIdentity) {
            fitImageToView()
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Touch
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
                        val dx = event.x - touchStartX; val dy = event.y - touchStartY
                        if (abs(dx) > 5 || abs(dy) > 5) touchMoved = true
                        viewMatrix.postTranslate(dx, dy)
                        touchStartX = event.x; touchStartY = event.y
                        applyMatrix()
                    } else if (event.pointerCount == 2) {
                        touchMoved = true
                        val newAngle = fingerAngle(event)
                        val delta   = newAngle - lastAngle
                        if (abs(delta) < 45f) {
                            viewMatrix.postRotate(delta,
                                (event.getX(0) + event.getX(1)) / 2f,
                                (event.getY(0) + event.getY(1)) / 2f)
                            applyMatrix()
                        }
                        lastAngle = newAngle
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                pointerCount = event.pointerCount - 1
                val remaining = if (event.actionIndex == 0) 1 else 0
                touchStartX = event.getX(remaining); touchStartY = event.getY(remaining)
                touchMoved = true
            }
            MotionEvent.ACTION_UP -> {
                if (!touchMoved && pointerCount == 1) handleTap(event.x, event.y)
            }
        }
    }

    private fun fingerAngle(event: MotionEvent): Float {
        val dx = event.getX(1) - event.getX(0); val dy = event.getY(1) - event.getY(0)
        return Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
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
        val pts = floatArrayOf(screenX, screenY)
        inverseMatrix.mapPoints(pts)
        tapPoint = PointF(
            pts[0].coerceIn(0f, originalBitmap.width  - 1f),
            pts[1].coerceIn(0f, originalBitmap.height - 1f)
        )
        redrawMarkers()
        btnConfirm.isEnabled = true
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Step UI
    // ─────────────────────────────────────────────────────────────────────────
    private fun showStep(s: Int) {
        step = s; tapPoint = null; btnConfirm.isEnabled = false
        btnRemovePoint.isEnabled = buildPointList().isNotEmpty()
        tvInstruction.text = when (s) {
            1 -> "STEP 1 of 2\n\nStand at a spot you can identify on the map.\n" +
                 "Pinch to zoom in for precision, then tap that spot and press Confirm."
            2 -> "STEP 2 of 2\n\nWalk to a DIFFERENT identifiable location (further = more accurate).\n" +
                 "Zoom in for precision, then tap and Confirm."
            3 -> {
                val n = session?.calibrationPoints?.size ?: 0
                "ADD POINT  ($n saved)\n\n" +
                "Stand at a recognisable spot. The blue ghost dot shows your estimated position.\n" +
                "Zoom in, tap the exact spot, then press Confirm."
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
                    Toast.makeText(this, "Points too close — choose spots further apart.", Toast.LENGTH_LONG).show()
                    return
                }
                askForNameAndSave(listOf(p1, cp))
            }
        }
    }

    private fun showRemovePointDialog() {
        val all = buildPointList(); if (all.isEmpty()) return

        // Compute per-point residuals if we have enough points for a transform.
        // With only 2 points the similarity fit is exact (both residuals = 0),
        // so residuals are only meaningful and shown for 3+ points.
        val residuals: List<Double>? = if (all.size >= GeoTransform.MIN_POINTS) {
            runCatching { GeoTransform(all).perPointResiduals }.getOrNull()
        } else null

        val labels = all.mapIndexed { i, p ->
            val residualStr = residuals?.getOrNull(i)?.let { err ->
                // Flag suspiciously high errors clearly
                val flag = when {
                    err > 20.0 -> "  ⚠ HIGH"
                    err > 5.0  -> "  !"
                    else       -> ""
                }
                "  error: %.1f m%s".format(err, flag)
            } ?: ""
            "Point ${i+1}$residualStr\n  GPS %.5f, %.5f".format(p.latitude, p.longitude)
        }.toTypedArray()

        val title = if (residuals != null)
            "Remove point  (overall ±%.1f m)".format(residuals.let {
                sqrt(it.sumOf { e -> e*e } / it.size)
            })
        else
            "Remove a calibration point"

        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels) { _, index -> removePoint(index) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun buildPointList(): List<CalibrationPoint> {
        val list = mutableListOf<CalibrationPoint>()
        session?.calibrationPoints?.let { list.addAll(it) }
        pendingPoint1?.let { list.add(it) }
        return list
    }

    private fun removePoint(index: Int) {
        val sessionPts  = session?.calibrationPoints
        val sessionSize = sessionPts?.size ?: 0
        if (index < sessionSize) {
            sessionPts!!.removeAt(index)
            if (isImproveMode) SessionRepository.save(this, session!!)
        } else {
            pendingPoint1 = null; step = 1
        }
        tapPoint = null; btnConfirm.isEnabled = false
        btnRemovePoint.isEnabled = buildPointList().isNotEmpty()
        showStep(if (isImproveMode) 3 else step)
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Name dialog + session creation
    // ─────────────────────────────────────────────────────────────────────────
    private fun askForNameAndSave(points: List<CalibrationPoint>) {
        val dateStr = android.text.format.DateFormat.getDateFormat(this).format(java.util.Date())
        val editText = android.widget.EditText(this).apply {
            setText("Map $dateStr")
            selectAll()
            setPadding(48, 24, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Name this map")
            .setMessage("You can rename it later from the main screen.")
            .setView(editText)
            .setCancelable(false)
            .setPositiveButton("Save") { _, _ ->
                val name = editText.text.toString().ifBlank { "Map $dateStr" }
                createAndOpenSession(points, name)
            }
            .show()
    }

    private fun createAndOpenSession(points: List<CalibrationPoint>, name: String) {
        val id         = SessionRepository.newId()
        val sourceFile = File(intent.getStringExtra(EXTRA_IMAGE_PATH)!!)
        val photoPath  = SessionRepository.copyPhotoIntoStorage(this, sourceFile, id)
        val newSession = MapSession(
            id = id, name = name, photoPath = photoPath,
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
        } catch (e: SecurityException) { tvGpsStatus.text = "GPS error: ${e.message}" }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Drawing
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Current zoom scale from viewMatrix, used to keep marker sizes constant.
     * A marker drawn with bitmapRadius = TARGET_PX / scale appears as TARGET_PX on screen.
     */
    private fun currentViewScale(): Float {
        val v = FloatArray(9); viewMatrix.getValues(v)
        return sqrt(v[Matrix.MSCALE_X].toDouble().pow(2) +
                    v[Matrix.MSKEW_Y] .toDouble().pow(2)).toFloat().coerceAtLeast(0.01f)
    }

    private fun redrawMarkers() {
        val bmp    = originalBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(bmp)
        val paint  = Paint(Paint.ANTI_ALIAS_FLAG)
        val scale  = currentViewScale()

        // Target marker size: 44 screen-pixels radius regardless of zoom
        val markerR = 44f / scale
        val labelSz = 26f / scale

        // ── Ghost dot: estimated current position using existing transform ───
        val transform = if (isImproveMode && session != null &&
                            session!!.isCalibrated()) session!!.buildTransform() else null
        val gps = currentGps
        if (transform != null && gps != null) {
            val (estPx, estPy) = transform.gpsToPixel(gps.first, gps.second)
            // Halo
            paint.color = 0x402979FF; paint.style = Paint.Style.FILL
            canvas.drawCircle(estPx, estPy, markerR * 1.5f, paint)
            // Ring
            paint.color = Color.WHITE; paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f / scale
            canvas.drawCircle(estPx, estPy, markerR * 0.8f, paint)
            // Fill
            paint.color = 0xFF2979FF.toInt(); paint.style = Paint.Style.FILL
            canvas.drawCircle(estPx, estPy, markerR * 0.65f, paint)
        }

        // ── Confirmed calibration points ─────────────────────────────────────
        buildPointList().forEachIndexed { i, p ->
            drawMarker(canvas, paint, p.pixelX, p.pixelY, Color.GREEN, "${i+1}", markerR, labelSz)
        }

        // ── Current un-confirmed tap ─────────────────────────────────────────
        tapPoint?.let {
            val label = "${buildPointList().size + 1}?"
            drawMarker(canvas, paint, it.x, it.y, Color.RED, label, markerR, labelSz)
        }

        imageView.setImageBitmap(bmp)
        imageView.imageMatrix = viewMatrix
    }

    private fun drawMarker(canvas: Canvas, paint: Paint,
                           x: Float, y: Float, color: Int, label: String,
                           radius: Float, labelSize: Float) {
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawCircle(x, y, radius, paint)
        paint.color = color
        canvas.drawCircle(x, y, radius * 0.82f, paint)
        paint.color = Color.WHITE; paint.textSize = labelSize
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(label, x, y + labelSize * 0.35f, paint)
    }

    private fun fitImageToView() {
        val vw = imageView.width.toFloat();  if (vw == 0f) return
        val vh = imageView.height.toFloat()
        val bw = originalBitmap.width.toFloat()
        val bh = originalBitmap.height.toFloat()
        val s  = minOf(vw / bw, vh / bh)
        viewMatrix.reset()
        viewMatrix.postScale(s, s)
        viewMatrix.postTranslate((vw - bw * s) / 2f, (vh - bh * s) / 2f)
        applyMatrix()
    }
}
