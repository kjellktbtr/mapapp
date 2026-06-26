package com.example.mapapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.*
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import com.example.mapapp.PdfReader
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
        const val EXTRA_MATRIX_VALUES = "matrix_values"
        const val EXTRA_IS_PDF        = "is_pdf"

        private const val KEY_STEP              = "step"
        private const val KEY_PENDING_LAT       = "pending_lat"
        private const val KEY_PENDING_LON       = "pending_lon"
        private const val KEY_PENDING_PIX_X     = "pending_pix_x"
        private const val KEY_PENDING_PIX_Y     = "pending_pix_y"
        private const val KEY_PENDING_TS        = "pending_ts"
        private const val KEY_HAS_PENDING       = "has_pending"
        private const val KEY_MATRIX            = "view_matrix"
    }

    // ── Views ─────────────────────────────────────────────────────────────────
    private lateinit var imageView:      ImageView
    private lateinit var tvInstruction:  TextView
    private lateinit var tvGpsStatus:    TextView
    private lateinit var tvAccuracy:     TextView
    private lateinit var btnConfirm:     Button
    private lateinit var btnRemovePoint: Button

    // ── Map state ─────────────────────────────────────────────────────────────
    private var originalBitmap: Bitmap? = null
    private var session:       MapSession? = null
    private var isImproveMode  = false
    private var step           = 1
    private var pendingPoint1: CalibrationPoint? = null
    private var tapPoint:      PointF?           = null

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
            redrawMarkers()
        }
    }

    // ── View transform ────────────────────────────────────────────────────────
    private val viewMatrix    = Matrix()
    private val inverseMatrix = Matrix()
    private var touchStartX   = 0f
    private var touchStartY   = 0f
    private var touchMoved    = false
    private var lastAngle     = 0f
    private var pointerCount  = 0
    private lateinit var scaleDetector: ScaleGestureDetector

    // ─────────────────────────────────────────────────────────────────────────
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_calibration)
        bindViews()

        fusedClient = LocationServices.getFusedLocationProviderClient(this)

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        val isPdfFromIntent = intent.getBooleanExtra(EXTRA_IS_PDF, false)
        
        imageView.post {
            if (sessionId != null) {
                isImproveMode = true
                session = SessionRepository.load(this, sessionId) ?: run {
                    Toast.makeText(this, "Session not found", Toast.LENGTH_LONG).show()
                    finish(); return@post
                }
                val isPdf = session!!.isPdf || session!!.photoPath.lowercase().endsWith(".pdf")
                if (isPdf) {
                    originalBitmap = PdfReader.readFirstPage(
                        File(session!!.photoPath),
                        maxWidth = imageView.width * 2,
                        maxHeight = imageView.height * 2
                    ) ?: run {
                        Toast.makeText(this, "Invalid PDF file", Toast.LENGTH_LONG).show()
                        finish(); return@post
                    }
                } else {
                    originalBitmap = BitmapFactory.decodeFile(session!!.photoPath) ?: run {
                        Toast.makeText(this, "Invalid image file", Toast.LENGTH_LONG).show()
                        finish(); return@post
                    }
                }
            } else {
                if (isPdfFromIntent) {
                    originalBitmap = PdfReader.readFirstPage(
                        File(intent.getStringExtra(EXTRA_IMAGE_PATH) ?: run { finish(); return@post }),
                        maxWidth = imageView.width * 2,
                        maxHeight = imageView.height * 2
                    ) ?: run { finish(); return@post }
                } else {
                    val path = intent.getStringExtra(EXTRA_IMAGE_PATH) ?: run { finish(); return@post }
                    originalBitmap = BitmapFactory.decodeFile(path) ?: run {
                        Toast.makeText(this, "Invalid image file", Toast.LENGTH_LONG).show()
                        finish(); return@post
                    }
                }
            }

            // Move the logic that depends on originalBitmap here
            setupGestures()
            imageView.scaleType = ImageView.ScaleType.MATRIX
            imageView.setOnTouchListener { _, event ->
                scaleDetector.onTouchEvent(event)
                handleTouch(event); true
            }
            showStep(step)
            redrawMarkers()
        }

        // Restore state after config change / process recreation
        if (savedInstanceState != null) {
            step = savedInstanceState.getInt(KEY_STEP, if (isImproveMode) 3 else 1)
            if (savedInstanceState.getBoolean(KEY_HAS_PENDING, false)) {
                pendingPoint1 = CalibrationPoint(
                    pixelX    = savedInstanceState.getFloat(KEY_PENDING_PIX_X),
                    pixelY    = savedInstanceState.getFloat(KEY_PENDING_PIX_Y),
                    latitude  = savedInstanceState.getDouble(KEY_PENDING_LAT),
                    longitude = savedInstanceState.getDouble(KEY_PENDING_LON),
                    timestamp = savedInstanceState.getLong(KEY_PENDING_TS, System.currentTimeMillis())
                )
            }
            savedInstanceState.getFloatArray(KEY_MATRIX)?.let { viewMatrix.setValues(it) }
        }

        btnConfirm.setOnClickListener     { confirmPoint() }
        btnConfirm.isEnabled = false
        btnRemovePoint.setOnClickListener { showRemovePointDialog() }

        if (hasLocationPermission()) startGps()
        else {
            tvGpsStatus.text = "Location permission not granted"
            tvAccuracy.text  = "Go back and allow location"
            tvAccuracy.setTextColor(0xFFEF5350.toInt())
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_STEP, step)
        pendingPoint1?.let {
            outState.putBoolean(KEY_HAS_PENDING,   true)
            outState.putFloat(KEY_PENDING_PIX_X,   it.pixelX)
            outState.putFloat(KEY_PENDING_PIX_Y,   it.pixelY)
            outState.putDouble(KEY_PENDING_LAT,    it.latitude)
            outState.putDouble(KEY_PENDING_LON,    it.longitude)
            outState.putLong(KEY_PENDING_TS,       it.timestamp)
        } ?: outState.putBoolean(KEY_HAS_PENDING, false)
        outState.putFloatArray(KEY_MATRIX, FloatArray(9).also { viewMatrix.getValues(it) })
    }

    /**
     * Called instead of destroy+recreate for listed config changes (fold/rotate).
     * State variables survive in memory; we just re-inflate and rebind views.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        setContentView(R.layout.activity_calibration)
        bindViews()
        setupGestures()
        imageView.scaleType = ImageView.ScaleType.MATRIX
        imageView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            handleTouch(event); true
        }
        btnConfirm.setOnClickListener     { confirmPoint() }
        btnRemovePoint.setOnClickListener { showRemovePointDialog() }
        showStep(step)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || imageView.width == 0) return
        val passed = intent.getFloatArrayExtra(EXTRA_MATRIX_VALUES)
        when {
            !viewMatrix.isIdentity -> applyMatrix()    // already set (config change or saved state)
            passed != null -> { viewMatrix.setValues(passed); applyMatrix() }
            else -> fitImageToView()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::fusedClient.isInitialized && hasLocationPermission()) {
            fusedClient.removeLocationUpdates(locationCallback)
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Gestures
    // ─────────────────────────────────────────────────────────────────────────
    private fun setupGestures() {
        scaleDetector = ScaleGestureDetector(this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    touchMoved = true
                    viewMatrix.postScale(detector.scaleFactor, detector.scaleFactor,
                        detector.focusX, detector.focusY)
                    applyMatrix(); return true
                }
            })
    }

    private fun handleTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchStartX = event.x; touchStartY = event.y
                touchMoved = false; pointerCount = 1
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                pointerCount = event.pointerCount
                if (event.pointerCount >= 2) lastAngle = fingerAngle(event)
            }
            MotionEvent.ACTION_MOVE -> {
                when {
                    event.pointerCount >= 2 -> {
                        // Rotation — runs simultaneously with scale, not blocked by it
                        touchMoved = true
                        val newAngle = fingerAngle(event)
                        val delta   = newAngle - lastAngle
                        if (abs(delta) < 45f) {
                            val cx = (event.getX(0) + event.getX(1)) / 2f
                            val cy = (event.getY(0) + event.getY(1)) / 2f
                            viewMatrix.postRotate(delta, cx, cy)
                            applyMatrix()
                        }
                        lastAngle = newAngle
                    }
                    event.pointerCount == 1 -> {
                        // Pan
                        val dx = event.x - touchStartX; val dy = event.y - touchStartY
                        if (abs(dx) > 5 || abs(dy) > 5) touchMoved = true
                        viewMatrix.postTranslate(dx, dy)
                        touchStartX = event.x; touchStartY = event.y
                        applyMatrix()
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
    //  Tap
    // ─────────────────────────────────────────────────────────────────────────
    private fun handleTap(screenX: Float, screenY: Float) {
        val bmp = originalBitmap ?: return
        val pts = floatArrayOf(screenX, screenY)
        inverseMatrix.mapPoints(pts)
        tapPoint = PointF(
            pts[0].coerceIn(0f, bmp.width  - 1f),
            pts[1].coerceIn(0f, bmp.height - 1f)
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
            1 -> "STEG 1 av 2\n\nStå på et sted du kan identifisere på kartet.\n" +
                 "Klyp for å zoome inn for presisjon, trykk på stedet og bekreft."
            2 -> "STEG 2 av 2\n\nGå til et ANNET identifiserbart sted (lengre unna = mer nøyaktig).\n" +
                 "Zoom inn, trykk og bekreft."
            else -> {
                val n = session?.calibrationPoints?.size ?: 0
                "LEGG TIL PUNKT  ($n lagret)\n\n" +
                "Stå på et gjenkjennelig sted. Den blå prikken viser estimert posisjon.\n" +
                "Zoom inn, trykk nøyaktig og bekreft."
            }
        }
        redrawMarkers()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Confirm
    // ─────────────────────────────────────────────────────────────────────────
    private fun confirmPoint() {
        val tap = tapPoint
            ?: return Toast.makeText(this, "Trykk på kartet først", Toast.LENGTH_SHORT).show()
        val gps = currentGps
            ?: return Toast.makeText(this, "Venter på GPS…", Toast.LENGTH_SHORT).show()
        val cp = CalibrationPoint(tap.x, tap.y, gps.first, gps.second, System.currentTimeMillis())

        when {
            isImproveMode -> {
                session!!.calibrationPoints.add(cp)
                SessionRepository.save(this, session!!)
                val n = session!!.calibrationPoints.size
                Toast.makeText(this, "Punkt $n lagret!", Toast.LENGTH_LONG).show()
                // Just go back to the existing MapViewActivity — don't create a new one.
                // MapViewActivity.onResume() will reload the session automatically.
                finish()
            }
            step == 1 -> {
                pendingPoint1 = cp
                btnRemovePoint.isEnabled = true
                Toast.makeText(this, "Punkt 1 lagret! Gå til et nytt sted.", Toast.LENGTH_LONG).show()
                showStep(2)
            }
            step == 2 -> {
                val p1 = pendingPoint1 ?: return
                val dx = cp.pixelX - p1.pixelX; val dy = cp.pixelY - p1.pixelY
                if (sqrt((dx * dx + dy * dy).toDouble()) < 50) {
                    Toast.makeText(this,
                        "Punktene er for nærme hverandre — velg steder lengre fra hverandre.",
                        Toast.LENGTH_LONG).show()
                    return
                }
                askForNameAndSave(listOf(p1, cp))
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Remove
    // ─────────────────────────────────────────────────────────────────────────
    private fun showRemovePointDialog() {
        val all = buildPointList(); if (all.isEmpty()) return

        val residuals: List<Double>? = if (all.size >= GeoTransform.MIN_POINTS)
            runCatching { GeoTransform(all).perPointResiduals }.getOrNull()
        else null

        val labels = all.mapIndexed { i, p ->
            val residualStr = residuals?.getOrNull(i)?.let { err ->
                val flag = when { err > 20.0 -> "  ⚠ HØY"; err > 5.0 -> "  !"; else -> "" }
                "  feil: %.1f m%s".format(err, flag)
            } ?: ""
            "Punkt ${i+1}$residualStr\n  GPS %.5f, %.5f".format(p.latitude, p.longitude)
        }.toTypedArray()

        val title = residuals?.let {
            "Fjern punkt  (samlet ±%.1f m)".format(sqrt(it.sumOf { e -> e*e } / it.size))
        } ?: "Fjern kalibreringspunkt"

        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels) { _, index -> removePoint(index) }
            .setNegativeButton("Avbryt", null)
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
            // It was pendingPoint1
            pendingPoint1 = null
            step = 1
        }
        tapPoint = null; btnConfirm.isEnabled = false
        btnRemovePoint.isEnabled = buildPointList().isNotEmpty()
        showStep(if (isImproveMode) 3 else step)
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Name dialog + session creation (new map only)
    // ─────────────────────────────────────────────────────────────────────────
    private fun askForNameAndSave(points: List<CalibrationPoint>) {
        val dateStr = android.text.format.DateFormat.getDateFormat(this).format(java.util.Date())
        val editText = android.widget.EditText(this).apply {
            setText("Kart $dateStr"); selectAll(); setPadding(48, 24, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Gi kartet et navn")
            .setMessage("Du kan endre det fra hovedskjermen.")
            .setView(editText)
            .setCancelable(false)
            .setPositiveButton("Lagre") { _, _ ->
                val name = editText.text.toString().ifBlank { "Kart $dateStr" }
                createAndOpenSession(points, name)
            }
            .show()
    }

    private fun createAndOpenSession(points: List<CalibrationPoint>, name: String) {
        val id         = SessionRepository.newId()
        val isPdf      = intent.getBooleanExtra(EXTRA_IS_PDF, false)
        val sourceFile = File(intent.getStringExtra(EXTRA_IMAGE_PATH)!!)
        val photoPath  = SessionRepository.copyPhotoIntoStorage(this, sourceFile, id)
        val newSession = MapSession(
            id = id, name = name, photoPath = photoPath, isPdf = isPdf,
            calibrationPoints = points.toMutableList()
        )
        SessionRepository.save(this, newSession)
        // Start MapViewActivity and remove CalibrationActivity from the back stack
        startActivity(Intent(this, MapViewActivity::class.java).apply {
            putExtra(MapViewActivity.EXTRA_SESSION_ID, id)
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP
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
        } catch (e: SecurityException) { tvGpsStatus.text = "GPS-feil: ${e.message}" }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Drawing
    // ─────────────────────────────────────────────────────────────────────────
    private fun currentViewScale(): Float {
        val v = FloatArray(9); viewMatrix.getValues(v)
        return sqrt(v[Matrix.MSCALE_X].toDouble().pow(2) +
                    v[Matrix.MSKEW_Y] .toDouble().pow(2)).toFloat().coerceAtLeast(0.01f)
    }

    private fun redrawMarkers() {
        val baseBmp = originalBitmap ?: return
        val bmp    = baseBmp.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(bmp)
        val paint  = Paint(Paint.ANTI_ALIAS_FLAG)
        val scale  = currentViewScale()
        val markerR = 44f / scale
        val labelSz = 26f / scale

        // Ghost dot — estimated current GPS position
        val transform = if (isImproveMode && session != null && session!!.isCalibrated())
            runCatching { session!!.buildTransform() }.getOrNull() else null
        val gps = currentGps
        if (transform != null && gps != null) {
            val (estPx, estPy) = transform.gpsToPixel(gps.first, gps.second)
            paint.color = 0x402979FF; paint.style = Paint.Style.FILL
            canvas.drawCircle(estPx, estPy, markerR * 1.5f, paint)
            paint.color = Color.WHITE; paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f / scale
            canvas.drawCircle(estPx, estPy, markerR * 0.8f, paint)
            paint.color = 0xFF2979FF.toInt(); paint.style = Paint.Style.FILL
            canvas.drawCircle(estPx, estPy, markerR * 0.65f, paint)
        }

        buildPointList().forEachIndexed { i, p ->
            drawMarker(canvas, paint, p.pixelX, p.pixelY, Color.GREEN, "${i+1}", markerR, labelSz)
        }
        tapPoint?.let {
            drawMarker(canvas, paint, it.x, it.y, Color.RED,
                "${buildPointList().size + 1}?", markerR, labelSz)
        }
        imageView.setImageBitmap(bmp)
        imageView.imageMatrix = viewMatrix
    }

    private fun drawMarker(canvas: Canvas, paint: Paint, x: Float, y: Float,
                           color: Int, label: String, radius: Float, labelSize: Float) {
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE; canvas.drawCircle(x, y, radius, paint)
        paint.color = color;       canvas.drawCircle(x, y, radius * 0.82f, paint)
        paint.color = Color.WHITE; paint.textSize = labelSize
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(label, x, y + labelSize * 0.35f, paint)
    }

    private fun fitImageToView() {
        val bmp = originalBitmap ?: return
        if (imageView.width == 0) return
        val s = minOf(imageView.width.toFloat()  / bmp.width,
                      imageView.height.toFloat() / bmp.height)
        viewMatrix.reset()
        viewMatrix.postScale(s, s)
        viewMatrix.postTranslate(
            (imageView.width  - bmp.width  * s) / 2f,
            (imageView.height - bmp.height * s) / 2f)
        applyMatrix()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Helpers
    // ─────────────────────────────────────────────────────────────────────────
    private fun bindViews() {
        imageView      = findViewById(R.id.imageView)
        tvInstruction  = findViewById(R.id.tvInstruction)
        tvGpsStatus    = findViewById(R.id.tvGpsStatus)
        tvAccuracy     = findViewById(R.id.tvAccuracy)
        btnConfirm     = findViewById(R.id.btnConfirm)
        btnRemovePoint = findViewById(R.id.btnRemovePoint)
    }
}
