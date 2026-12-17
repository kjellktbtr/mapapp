package com.example.mapapp

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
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

/**
 * Adds ONE calibration point to an EXISTING session.
 *
 * Sessions are created session-first (picking an image creates the session and opens the map),
 * so this screen has a single mode: pan/zoom/rotate the map, tap the spot you are standing on,
 * confirm — the point is stored in the session's pixel frame and the screen finishes, returning
 * to the map, which picks the new point up in its `onResume` reload.
 *
 * There is no "new map" wizard here any more: name, photo copy and JSON creation all happen
 * when the image is picked (MainActivity.createSessionAndOpen). Nor is there a step 1/step 2
 * distinction — the instruction text is the same every time.
 */
class CalibrationActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SESSION_ID    = "session_id"
        const val EXTRA_MATRIX_VALUES = "matrix_values"

        private const val KEY_MATRIX = "view_matrix"

        /** Render size used while the ImageView has not been laid out yet (measures 0x0). */
        private const val DEFAULT_RENDER_TARGET = 2048

        /**
         * Zoom ceiling as a multiple of the fit-to-view scale.
         *
         * Calibration taps are what the whole GPS transform is built from, so zooming in is
         * the point of this screen — but beyond 1:1-ish bitmap pixels a pinch only magnifies
         * interpolation blur, and at very high factors the marker redraw (44f / scale) becomes
         * sub-pixel and the touch→pixel inverse starts losing precision.
         */
        private const val MAX_ZOOM_FACTOR = 40f

        /** Minimum distance between two calibration taps, in bitmap pixels. */
        private const val MIN_TAP_DISTANCE_PX = 50f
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

    // ── Marker overlay reuse (see workingBitmapFor) ───────────────────────────
    /** Reusable ARGB_8888 copy of [originalBitmap] that markers are drawn into. */
    private var workingBitmap:       Bitmap? = null
    /** The bitmap [workingBitmap] was copied from — re-copy only when this changes. */
    private var workingBitmapSource: Bitmap? = null
    /** Canvas bound to [workingBitmap] (reused with it). */
    private var workingCanvas:       Canvas? = null
    private val markerPaint   = Paint(Paint.ANTI_ALIAS_FLAG)
    private val baseBlitPaint = Paint()
    private var session:       MapSession? = null
    private var tapPoint:      PointF?     = null

    // ── Density ───────────────────────────────────────────────────────────────
    /**
     * Device density, captured once. The marker radius and its label were raw pixels divided by
     * the view scale (44f / scale, 26f / scale), so they shrank to nothing on a high-dpi phone.
     * They are dp now: the numbers below keep the values that looked right at 1x, and are simply
     * multiplied by the device density, so a marker is the same physical size everywhere.
     *
     * Note what is NOT converted: the `/ scale` divisor is the map bitmap's own zoom, not a UI
     * size — a marker must cover the same bit of MAP whatever the zoom, and that arithmetic
     * stays in bitmap pixels.
     */
    private val density: Float by lazy { resources.displayMetrics.density }

    /** Converts a dp value to pixels (float in, float out). */
    private fun dp(v: Float): Float = v * density

    // ── GPS ───────────────────────────────────────────────────────────────────
    private var currentGps: Triple<Double, Double, Float>? = null
    private var gpsUpdatesRunning = false
    private lateinit var fusedClient: FusedLocationProviderClient
    private val locationRequest = LocationRequest.Builder(
        Priority.PRIORITY_HIGH_ACCURACY, 1000
    ).setMinUpdateIntervalMillis(500).build()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            currentGps = Triple(loc.latitude, loc.longitude, loc.accuracy)
            tvGpsStatus.text = getString(R.string.calibration_gps_status,
                                         loc.latitude, loc.longitude)
            tvAccuracy.text  = getString(R.string.accuracy_format, loc.accuracy)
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

    /**
     * Fit-to-view scale: the minimum zoom, set by [fitImageToView] (and computed on demand by
     * [minAllowedScale] when the matrix was restored from MapViewActivity instead of fitted).
     */
    private var minScale = 0f

    // ─────────────────────────────────────────────────────────────────────────
    //  Map bitmap loading
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Pixel size to render a PDF page at: twice the ImageView, as the PDF path always did.
     *
     * The `* 2` keeps a margin for pinch-zoom without going to the old fixed 4096. While the
     * view is still 0x0 (first layout pass) it falls back to a sane phone-sized default instead
     * of rendering a 1x1 page — `imageView.width * 2` was 0 there, and PdfReader clamps that
     * to a single pixel.
     */
    private fun pdfRenderTarget(): Pair<Int, Int> {
        val w = imageView.width
        val h = imageView.height
        return if (w > 0 && h > 0) Pair(w * 2, h * 2)
               else Pair(DEFAULT_RENDER_TARGET, DEFAULT_RENDER_TARGET)
    }

    /**
     * Decodes a map PHOTO at full resolution — deliberately NOT [BitmapLoader.decodeSampled].
     *
     * Calibration is the one screen where the bitmap's pixel coordinates are *persisted*:
     * [handleTap] inverts the view matrix to get a pixel in this bitmap, and that pixel is
     * stored in [CalibrationPoint.pixelX]/[pixelY] and later reused as the pixel frame of the
     * [GeoTransform]. MapViewActivity may display a subsampled bitmap, and it maps the stored
     * coordinates into that bitmap's frame (`MapSession.adoptCalibrationFrame` /
     * `buildTransformFor`) — a uniform scale about the origin, which is exact for this
     * full-resolution frame but would NOT be exact if the frame itself changed per device.
     *
     * Subsampling here would (1) change what a stored pixelX means, breaking every existing
     * session file, and (2) quantise every tap by the sample factor: at inSampleSize 2 a tap is
     * only accurate to 2 source pixels, and the "points too close together" check plus the
     * per-point residuals are computed in that coarser frame.  Accuracy beats the few MB saved.
     */
    private fun decodeMapPhoto(path: String): Bitmap? = BitmapLoader.decodeFull(path)

    // ─────────────────────────────────────────────────────────────────────────
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_calibration)
        bindViews()

        fusedClient = LocationServices.getFusedLocationProviderClient(this)

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: run {
            Diag.e("Calib", "opened without EXTRA_SESSION_ID")
            finish(); return
        }

        imageView.post {
            session = SessionRepository.load(this, sessionId) ?: run {
                Diag.e("Calib", "session not found: $sessionId")
                Toast.makeText(this, R.string.calibration_session_not_found,
                               Toast.LENGTH_LONG).show()
                finish(); return@post
            }
            val s = session!!
            val isPdf = s.isPdf || s.photoPath.lowercase().endsWith(".pdf")
            if (isPdf) {
                val (pdfW, pdfH) = pdfRenderTarget()
                originalBitmap = PdfReader.readFirstPage(
                    File(s.photoPath), maxWidth = pdfW, maxHeight = pdfH
                ) ?: run {
                    Diag.e("Calib", "decode failed: ${s.photoPath}")
                    Toast.makeText(this, R.string.calibration_invalid_pdf,
                                   Toast.LENGTH_LONG).show()
                    finish(); return@post
                }
            } else {
                originalBitmap = decodeMapPhoto(s.photoPath) ?: run {
                    Diag.e("Calib", "decode failed: ${s.photoPath}")
                    Toast.makeText(this, R.string.calibration_invalid_image,
                                   Toast.LENGTH_LONG).show()
                    finish(); return@post
                }
            }

            // Keep stored calibration pixels and this screen's bitmap in the same frame
            // BEFORE any tap can be added in the (possibly different) current frame.
            // (Brand-new session with no points: records this bitmap as the frame.)
            session?.adoptCalibrationFrame(originalBitmap!!.width, originalBitmap!!.height)

            setupGestures()
            imageView.scaleType = ImageView.ScaleType.MATRIX
            imageView.setOnTouchListener { _, event ->
                scaleDetector.onTouchEvent(event)
                handleTouch(event); true
            }
            showInstruction()
            redrawMarkers()
        }

        if (savedInstanceState != null) {
            savedInstanceState.getFloatArray(KEY_MATRIX)?.let { viewMatrix.setValues(it) }
        }

        btnConfirm.setOnClickListener     { confirmPoint() }
        btnConfirm.isEnabled = false
        btnRemovePoint.setOnClickListener { showRemovePointDialog() }

        if (!hasLocationPermission()) {
            tvGpsStatus.text = getString(R.string.calibration_permission_missing)
            tvAccuracy.text  = getString(R.string.calibration_permission_hint)
            tvAccuracy.setTextColor(0xFFEF5350.toInt())
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasLocationPermission()) startGps()
    }

    override fun onPause() {
        super.onPause()
        // Stop location updates while this screen is not in front: they used to run until
        // onDestroy, so backgrounding the app kept GPS running for nothing.
        stopGps()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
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
        showInstruction()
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
        stopGps()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Gestures
    // ─────────────────────────────────────────────────────────────────────────
    private fun setupGestures() {
        scaleDetector = ScaleGestureDetector(this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    touchMoved = true
                    // Clamp the RESULTING scale, not the pinch factor: at the limits the factor
                    // collapses to 1 (no-op), so neither pinching below fit-to-view nor past
                    // MAX_ZOOM_FACTOR is possible, however fast the gesture is.
                    val current = currentViewScale()
                    val factor  = clampScale(current * detector.scaleFactor) / current
                    if (factor != 0f) {
                        viewMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                        applyMatrix()
                    }
                    return true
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
    //  Instruction text
    // ─────────────────────────────────────────────────────────────────────────
    private fun showInstruction() {
        tapPoint = null
        btnConfirm.isEnabled = false
        val all = buildPointList()
        btnRemovePoint.isEnabled = all.isNotEmpty()
        val n = all.size
        val fitHint = when {
            n == 2 -> getString(R.string.calibration_fit_hint_2pt)
            else   -> ""
        }
        tvInstruction.text = getString(R.string.calibration_add_point, n, fitHint)
        redrawMarkers()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Confirm
    // ─────────────────────────────────────────────────────────────────────────
    private fun confirmPoint() {
        val s = session ?: return
        val tap = tapPoint
            ?: return Toast.makeText(this, R.string.calibration_toast_tap_first,
                                     Toast.LENGTH_SHORT).show()
        val gps = currentGps
            ?: return Toast.makeText(this, R.string.calibration_toast_waiting_gps,
                                     Toast.LENGTH_SHORT).show()
        val cp = CalibrationPoint(tap.x, tap.y, gps.first, gps.second, System.currentTimeMillis())

        // Reject a tap that lands on top of an existing point (any of them, not just the
        // first two as the old step-2 check did): two coincident taps carry no direction
        // information and the 2-point fit becomes singular.
        val tooClose = s.calibrationPoints.any { p ->
            val dx = cp.pixelX - p.pixelX; val dy = cp.pixelY - p.pixelY
            sqrt((dx * dx + dy * dy).toDouble()) < MIN_TAP_DISTANCE_PX
        }
        if (tooClose) {
            Toast.makeText(this, R.string.calibration_toast_points_too_close,
                           Toast.LENGTH_LONG).show()
            return
        }

        s.calibrationPoints.add(cp)
        // Points and bitmap are already in one frame (adoptCalibrationFrame ran in onCreate),
        // so the frame needs no further sync here.
        SessionRepository.save(this, s)
        Diag.i("Calib", "point added n=${s.calibrationPoints.size} acc=${gps.third}")
        Toast.makeText(this, getString(R.string.calibration_toast_point_saved,
                                       s.calibrationPoints.size),
                       Toast.LENGTH_LONG).show()
        // Back to MapViewActivity — onResume() reloads the session.
        finish()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Remove
    // ─────────────────────────────────────────────────────────────────────────
    private fun showRemovePointDialog() {
        val all = buildPointList(); if (all.isEmpty()) return

        val residuals: List<Double>? = if (all.size >= GeoTransform.MIN_POINTS)
            runCatching { GeoTransform(all).perPointResiduals }
                .onFailure { Diag.e("Calib", "residuals", it) }
                .getOrNull()
        else null

        val labels = all.mapIndexed { i, p ->
            val residualStr = residuals?.getOrNull(i)?.let { err ->
                val flag = when {
                    err > 20.0 -> getString(R.string.calibration_residual_flag_high)
                    err > 5.0  -> getString(R.string.calibration_residual_flag_warn)
                    else       -> ""
                }
                getString(R.string.calibration_residual, err, flag)
            } ?: ""
            getString(R.string.calibration_point_item,
                      i + 1, residualStr, p.latitude, p.longitude)
        }.toTypedArray()

        val title = when {
            // A 2-point fit passes through both taps exactly, so "±0.0 m" would be a lie.
            all.size == 2 -> getString(R.string.calibration_remove_title_2pt)
            residuals != null -> getString(R.string.calibration_remove_title_rms,
                    sqrt(residuals.sumOf { e -> e*e } / residuals.size))
            else -> getString(R.string.calibration_remove_title)
        }

        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels) { _, index -> removePoint(index) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun buildPointList(): List<CalibrationPoint> =
        session?.calibrationPoints?.toList() ?: emptyList()

    private fun removePoint(index: Int) {
        val s = session ?: return
        if (index !in s.calibrationPoints.indices) return
        s.calibrationPoints.removeAt(index)
        SessionRepository.save(this, s)
        Diag.i("Calib", "point removed n=${s.calibrationPoints.size}")
        showInstruction()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  GPS
    // ─────────────────────────────────────────────────────────────────────────
    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

    private fun startGps() {
        if (gpsUpdatesRunning) return
        try {
            fusedClient.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
            gpsUpdatesRunning = true
        } catch (e: SecurityException) {
            Diag.e("Calib", "requestLocationUpdates denied", e)
            tvGpsStatus.text = getString(R.string.calibration_gps_error, e.message ?: "")
        } catch (e: Exception) {
            Diag.e("Calib", "requestLocationUpdates failed", e)
            tvGpsStatus.text = getString(R.string.calibration_gps_error, e.message ?: "")
        }
    }

    private fun stopGps() {
        if (!gpsUpdatesRunning || !::fusedClient.isInitialized) return
        try { fusedClient.removeLocationUpdates(locationCallback) } catch (_: Exception) {}
        gpsUpdatesRunning = false
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Drawing
    // ─────────────────────────────────────────────────────────────────────────
    /** Fit-to-view scale, computed once if the matrix was restored rather than fitted. */
    private fun minAllowedScale(): Float {
        if (minScale <= 0f) {
            val bmp = originalBitmap
            if (bmp != null && imageView.width > 0 && imageView.height > 0) {
                minScale = minOf(imageView.width.toFloat()  / bmp.width,
                                 imageView.height.toFloat() / bmp.height)
            }
        }
        return minScale
    }

    /** Clamps a zoom scale into [minScale, minScale * MAX_ZOOM_FACTOR]; no-op if unknown. */
    private fun clampScale(scale: Float): Float {
        val min = minAllowedScale()
        if (min <= 0f) return scale
        return scale.coerceIn(min, min * MAX_ZOOM_FACTOR)
    }

    private fun currentViewScale(): Float {
        val v = FloatArray(9); viewMatrix.getValues(v)
        return sqrt(v[Matrix.MSCALE_X].toDouble().pow(2) +
                    v[Matrix.MSKEW_Y] .toDouble().pow(2)).toFloat().coerceAtLeast(0.01f)
    }

    private fun redrawMarkers() {
        val baseBmp = originalBitmap ?: return
        val bmp     = workingBitmapFor(baseBmp)      // reset to the pristine map, reusable
        val canvas  = workingCanvas ?: return
        val paint   = markerPaint
        val scale   = currentViewScale()
        val markerR = dp(44f) / scale
        val labelSz = dp(26f) / scale

        // Ghost dot — estimated current GPS position
        val transform = if (session != null && session!!.isCalibrated())
            runCatching { session!!.buildTransform() }.getOrNull() else null
        val gps = currentGps
        if (transform != null && gps != null) {
            val (estPx, estPy) = transform.gpsToPixel(gps.first, gps.second)
            paint.color = 0x402979FF; paint.style = Paint.Style.FILL
            canvas.drawCircle(estPx, estPy, markerR * 1.5f, paint)
            paint.color = Color.WHITE; paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(3f) / scale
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
        imageView.invalidate()
    }

    /**
     * Returns the reusable marker bitmap for [baseBmp], recreating it ONLY when the source
     * map bitmap changes.
     *
     * Markers are drawn at `44f / scale` from the current view scale, so their pixel size
     * follows every pinch and the pixels themselves cannot be cached across zoom levels.
     * What is cached is the expensive, size-independent part: the full-size ARGB_8888 copy
     * of the map.  The old code called `originalBitmap.copy(...)` on every GPS fix and every
     * pan/zoom step — for a 4096x4096 scan that is a 67 MB allocation several times a
     * second, which is what made the calibration screen stutter and GC-thrash.
     *
     * Now one working bitmap is allocated per loaded map and reused: the pristine source map
     * is blitted back over it and the markers are drawn on top. Visual output is identical —
     * the same source pixels with the same markers over them — but there is no allocation per
     * frame.
     */
    private fun workingBitmapFor(baseBmp: Bitmap): Bitmap {
        var work = workingBitmap
        if (work == null || workingBitmapSource !== baseBmp ||
            work.width != baseBmp.width || work.height != baseBmp.height) {
            work = baseBmp.copy(Bitmap.Config.ARGB_8888, true)
            workingBitmap       = work
            workingBitmapSource = baseBmp
            workingCanvas       = Canvas(work)
        }
        val canvas = workingCanvas ?: Canvas(work).also { workingCanvas = it }
        canvas.drawBitmap(baseBmp, 0f, 0f, baseBlitPaint)   // overwrite last frame's markers
        return work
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
        minScale = s            // the fit-to-view scale is the smallest legal zoom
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
