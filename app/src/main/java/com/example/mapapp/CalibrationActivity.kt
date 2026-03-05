package com.example.mapapp

import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import com.google.android.gms.location.*
import java.io.File

/**
 * CALIBRATION SCREEN
 *
 * Two modes, controlled by the intent:
 *
 *  MODE A — New map (EXTRA_IMAGE_PATH is set):
 *    Step 1 and Step 2 collect the first two calibration points,
 *    then the session is created and we open MapViewActivity.
 *
 *  MODE B — Improve existing map (EXTRA_SESSION_ID is set):
 *    User adds one more calibration point to an existing session.
 *    The updated session is saved and we return to MapViewActivity.
 *
 * Workflow for each point:
 *   1. Tap the corresponding location on the map image.
 *   2. Stand at that real-world location (GPS is captured automatically).
 *   3. Press Confirm.
 */
class CalibrationActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_PATH = "image_path"  // new map mode
        const val EXTRA_SESSION_ID = "session_id"  // improve mode
    }

    // ── Views ─────────────────────────────────────────────────────────────────

    private lateinit var imageView: ImageView
    private lateinit var tvInstruction: TextView
    private lateinit var tvGpsStatus: TextView
    private lateinit var tvAccuracy: TextView
    private lateinit var btnConfirm: Button

    // ── State ─────────────────────────────────────────────────────────────────

    private lateinit var originalBitmap: Bitmap
    private var session: MapSession? = null       // non-null in improve mode
    private var isImproveMode = false

    private var step = 1
    private var tapPoint: PointF? = null
    private var currentGps: Triple<Double, Double, Float>? = null  // lat, lon, accuracy

    // Collected in new-map mode before session exists
    private var pendingPoint1: CalibrationPoint? = null

    // ── GPS ───────────────────────────────────────────────────────────────────

    private lateinit var fusedClient: FusedLocationProviderClient
    private val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 2000).build()
    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            currentGps = Triple(loc.latitude, loc.longitude, loc.accuracy)
            tvGpsStatus.text = "GPS  %.6f, %.6f".format(loc.latitude, loc.longitude)
            tvAccuracy.text  = "±%.0f m".format(loc.accuracy)
            tvAccuracy.setTextColor(
                if (loc.accuracy < 10) 0xFF66BB6A.toInt()  // green = good
                else if (loc.accuracy < 30) 0xFFFFCA28.toInt()  // amber = ok
                else 0xFFEF5350.toInt()  // red = poor
            )
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_calibration)

        imageView     = findViewById(R.id.imageView)
        tvInstruction = findViewById(R.id.tvInstruction)
        tvGpsStatus   = findViewById(R.id.tvGpsStatus)
        tvAccuracy    = findViewById(R.id.tvAccuracy)
        btnConfirm    = findViewById(R.id.btnConfirm)

        // Decide which mode we're in
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        if (sessionId != null) {
            // IMPROVE MODE — load existing session
            isImproveMode = true
            session = SessionRepository.load(this, sessionId) ?: run {
                Toast.makeText(this, "Session not found", Toast.LENGTH_LONG).show()
                finish(); return
            }
            originalBitmap = android.graphics.BitmapFactory.decodeFile(session!!.photoPath)
        } else {
            // NEW MAP MODE — load from file path
            val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH) ?: run {
                finish(); return
            }
            originalBitmap = android.graphics.BitmapFactory.decodeFile(imagePath)
        }

        imageView.setImageBitmap(originalBitmap.copy(Bitmap.Config.ARGB_8888, true))

        imageView.setOnTouchListener { _, event ->
            if (event.action == android.view.MotionEvent.ACTION_UP) handleImageTap(event.x, event.y)
            true
        }
        btnConfirm.setOnClickListener { confirmPoint() }
        btnConfirm.isEnabled = false

        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        startGps()

        showStep(if (isImproveMode) 3 else 1)
    }

    override fun onDestroy() {
        super.onDestroy()
        fusedClient.removeLocationUpdates(locationCallback)
    }

    // ── Step UI ───────────────────────────────────────────────────────────────

    private fun showStep(s: Int) {
        step = s; tapPoint = null; btnConfirm.isEnabled = false
        tvInstruction.text = when (s) {
            1 -> "STEP 1 of 2  —  First calibration point\n\n" +
                 "Stand at a spot you can identify on the map.\n" +
                 "Tap that exact spot on the image, then press Confirm."
            2 -> "STEP 2 of 2  —  Second calibration point\n\n" +
                 "Walk to a DIFFERENT identifiable location.\n" +
                 "The further from point 1, the more accurate.\n" +
                 "Tap that spot, then press Confirm."
            3 -> {
                val n = (session?.calibrationPoints?.size ?: 0)
                "ADD CALIBRATION POINT  (currently $n point${if(n==1)"" else "s"})\n\n" +
                "Stand at a spot you can see on the map.\n" +
                "Tap that spot on the image, then press Confirm.\n\n" +
                "More points = better accuracy, especially at the edges."
            }
            else -> ""
        }
        redrawMarkers()
    }

    // ── Tap handling ──────────────────────────────────────────────────────────

    private fun handleImageTap(screenX: Float, screenY: Float) {
        val bmp = originalBitmap
        val viewW = imageView.width.toFloat()
        val viewH = imageView.height.toFloat()
        val scale = minOf(viewW / bmp.width, viewH / bmp.height)
        val offsetX = (viewW - bmp.width * scale) / 2f
        val offsetY = (viewH - bmp.height * scale) / 2f
        val bitmapX = ((screenX - offsetX) / scale).coerceIn(0f, bmp.width - 1f)
        val bitmapY = ((screenY - offsetY) / scale).coerceIn(0f, bmp.height - 1f)
        tapPoint = PointF(bitmapX, bitmapY)
        redrawMarkers()
        btnConfirm.isEnabled = true
    }

    // ── Confirm ───────────────────────────────────────────────────────────────

    private fun confirmPoint() {
        val tap = tapPoint ?: return Toast.makeText(this, "Tap the map first", Toast.LENGTH_SHORT).show()
        val gps = currentGps ?: return Toast.makeText(this, "Waiting for GPS…", Toast.LENGTH_SHORT).show()
        val cp = CalibrationPoint(tap.x, tap.y, gps.first, gps.second)

        when {
            isImproveMode -> {
                // Add to existing session and re-save
                session!!.calibrationPoints.add(cp)
                SessionRepository.save(this, session!!)
                val n = session!!.calibrationPoints.size
                Toast.makeText(this, "Point $n saved! Transform improved.", Toast.LENGTH_LONG).show()
                // Return to MapViewActivity
                val intent = Intent(this, MapViewActivity::class.java).apply {
                    putExtra(MapViewActivity.EXTRA_SESSION_ID, session!!.id)
                }
                startActivity(intent)
                finish()
            }

            step == 1 -> {
                pendingPoint1 = cp
                Toast.makeText(this, "Point 1 saved! Walk to a second location.", Toast.LENGTH_LONG).show()
                showStep(2)
            }

            step == 2 -> {
                val p1 = pendingPoint1 ?: return
                // Sanity check — points must be far apart on the image
                val dx = cp.pixelX - p1.pixelX; val dy = cp.pixelY - p1.pixelY
                if (Math.sqrt((dx*dx + dy*dy).toDouble()) < 50) {
                    Toast.makeText(this, "Points too close together on the map. Choose spots further apart.", Toast.LENGTH_LONG).show()
                    showStep(1); return
                }
                createAndOpenSession(listOf(p1, cp))
            }
        }
    }

    // ── Session creation ──────────────────────────────────────────────────────

    private fun createAndOpenSession(points: List<CalibrationPoint>) {
        val id = SessionRepository.newId()

        // Copy the source image into app-private permanent storage
        val sourceFile = File(intent.getStringExtra(EXTRA_IMAGE_PATH)!!)
        val savedPhotoPath = SessionRepository.copyPhotoIntoStorage(this, sourceFile, id)

        // Give the session a default name using the current date
        val dateStr = android.text.format.DateFormat.getDateFormat(this).format(java.util.Date())
        val newSession = MapSession(
            id                = id,
            name              = "Map $dateStr",
            photoPath         = savedPhotoPath,
            calibrationPoints = points.toMutableList()
        )
        SessionRepository.save(this, newSession)

        Toast.makeText(this, "Map saved! You can add more points anytime.", Toast.LENGTH_LONG).show()

        val intent = Intent(this, MapViewActivity::class.java).apply {
            putExtra(MapViewActivity.EXTRA_SESSION_ID, id)
        }
        startActivity(intent)
        finish()
    }

    // ── GPS ───────────────────────────────────────────────────────────────────

    @SuppressWarnings("MissingPermission")
    private fun startGps() {
        fusedClient.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
    }

    // ── Marker drawing ────────────────────────────────────────────────────────

    private fun redrawMarkers() {
        val bmp = originalBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // Draw existing calibration points (from session, in improve mode)
        session?.calibrationPoints?.forEachIndexed { i, p ->
            drawMarker(canvas, paint, p.pixelX, p.pixelY, Color.GREEN, "${i + 1}")
        }
        // Draw pending point 1 in new-map mode
        pendingPoint1?.let { drawMarker(canvas, paint, it.pixelX, it.pixelY, Color.GREEN, "1") }
        // Draw current tap
        tapPoint?.let {
            val label = when {
                isImproveMode -> "${(session?.calibrationPoints?.size ?: 0) + 1}?"
                step == 1 -> "1?"; else -> "2?"
            }
            drawMarker(canvas, paint, it.x, it.y, Color.RED, label)
        }
        imageView.setImageBitmap(bmp)
    }

    private fun drawMarker(canvas: Canvas, paint: Paint, x: Float, y: Float, color: Int, label: String) {
        paint.color = Color.WHITE; paint.style = Paint.Style.FILL
        canvas.drawCircle(x, y, 22f, paint)
        paint.color = color
        canvas.drawCircle(x, y, 18f, paint)
        paint.color = Color.WHITE; paint.textSize = 22f; paint.textAlign = Paint.Align.CENTER
        canvas.drawText(label, x, y + 8f, paint)
    }
}
