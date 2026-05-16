package com.example.mapapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : AppCompatActivity() {

    companion object {
        // Build date displayed in app - set via Gradle: ./gradlew assembleDebug -PbuildDate=2026-04-12
        private const val BUILD_DATE = "Debug Build (Set via -PbuildDate)"

        fun getBuildDate(): String = BUILD_DATE
    }

    private var photoFile: File? = null

    private val requestCameraAndLocation =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
                if (grants[Manifest.permission.CAMERA] == true) launchCamera()
                else Toast.makeText(this, "Camera permission required", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Location permission required", Toast.LENGTH_LONG).show()
            }
        }

    private val requestLocationForGallery =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) pickImage.launch("image/*")
            else Toast.makeText(this, "Location permission required", Toast.LENGTH_LONG).show()
        }

    private val takePicture =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
            if (success) openCalibration(photoFile ?: return@registerForActivityResult)
            else Toast.makeText(this, "Photo cancelled", Toast.LENGTH_SHORT).show()
        }

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            // Detect the actual MIME type so we preserve PNG/JPEG/etc.
            // Fallback to "jpg" if the type is unknown.
            val mimeType = contentResolver.getType(uri) ?: "image/jpeg"
            val ext = when (mimeType.lowercase()) {
                "image/png"  -> "png"
                "image/webp" -> "webp"
                "image/gif"  -> "gif"
                else         -> "jpg"
            }
            val tmp = File(externalCacheDir, "gallery_map_${System.currentTimeMillis()}.$ext")
            contentResolver.openInputStream(uri)?.use { it.copyTo(tmp.outputStream()) }
            openCalibration(tmp)
        }

    private val requestLocationForPdf =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) pickPdf.launch("application/pdf")
            else Toast.makeText(this, "Location permission required", Toast.LENGTH_LONG).show()
        }

    private val pickPdf =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            val mimeType = contentResolver.getType(uri) ?: "application/pdf"
            val tmp = File(externalCacheDir, "pdf_map_${System.currentTimeMillis()}.pdf")
            contentResolver.openInputStream(uri)?.use { it.copyTo(tmp.outputStream()) }
            openCalibrationPdf(tmp)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<Button>(R.id.btnCamera).setOnClickListener  { checkPermissionsAndLaunchCamera() }
        findViewById<Button>(R.id.btnGallery).setOnClickListener { checkLocationThenGallery() }
        findViewById<Button>(R.id.btnPdf).setOnClickListener    { checkLocationThenPdf() }
        findViewById<Button>(R.id.btnLoadSession).setOnClickListener { showSessionPicker() }
    }

    override fun onResume() {
        super.onResume()
        val count = SessionRepository.loadAll(this).size
        val btn = findViewById<Button>(R.id.btnLoadSession)
        btn.text      = if (count == 0) "📂  No Saved Maps" else "📂  Load Saved Map  ($count)"
        btn.isEnabled = count > 0
    }

    private fun checkPermissionsAndLaunchCamera() {
        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION)
        if (needed.all { hasPermission(it) }) launchCamera()
        else requestCameraAndLocation.launch(needed)
    }

    private fun launchCamera() {
        val f = File(externalCacheDir,
            "MAP_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.jpg")
            .also { photoFile = it }
        takePicture.launch(FileProvider.getUriForFile(this, "com.example.mapapp.fileprovider", f))
    }

    private fun checkLocationThenGallery() {
        if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) pickImage.launch("image/*")
        else requestLocationForGallery.launch(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    private fun checkLocationThenPdf() {
        if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) pickPdf.launch("application/pdf")
        else requestLocationForPdf.launch(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    private fun openCalibration(imageFile: File) {
        startActivity(Intent(this, CalibrationActivity::class.java).apply {
            putExtra(CalibrationActivity.EXTRA_IMAGE_PATH, imageFile.absolutePath)
        })
    }

    // New PDF calibration entry point
    private fun openCalibrationPdf(imageFile: File) {
        startActivity(Intent(this, CalibrationActivity::class.java).apply {
            putExtra(CalibrationActivity.EXTRA_IMAGE_PATH, imageFile.absolutePath)
            putExtra(CalibrationActivity.EXTRA_IS_PDF, true)
        })
    }

    // ── Session picker ────────────────────────────────────────────────────────

    private fun showSessionPicker() {
        val sessions = SessionRepository.loadAll(this)
        if (sessions.isEmpty()) return
        val items = sessions.map { s ->
            "${s.name}\n${SessionRepository.formatDate(s.createdAt)} · ${s.calibrationPoints.size} pts"
        }.toTypedArray()

        // First button group: session actions
        val sessionBuilder = AlertDialog.Builder(this)
            .setTitle("Load Saved Map")
            .setItems(items) { _, i -> openSession(sessions[i]) }
            .setNegativeButton("Cancel", null)

        // Second button: Build Info
        sessionBuilder
            .setNeutralButton("ℹ️ Build Info") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("App Build")
                    .setMessage("Build date: ${getBuildDate()}\n\nNote: This will show the real build date when set via Gradle with -PbuildDate flag.")
                    .setPositiveButton("OK", null)
                    .show()
            }

        // Third button: Manage all maps
        sessionBuilder
            .setNeutralButton("📋 Manage Maps") { _, _ -> showManageAllMaps(sessions) }

        sessionBuilder.show()
    }

    private fun openSession(session: MapSession) {
        startActivity(Intent(this, MapViewActivity::class.java).apply {
            putExtra(MapViewActivity.EXTRA_SESSION_ID, session.id)
        })
    }

    private fun showManageAllMaps(sessions: List<MapSession>) {
        val names = sessions.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Manage Maps")
            .setItems(names) { _, i -> showMapOptions(sessions[i]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showMapOptions(session: MapSession) {
        val options = arrayOf("📂  Open", "✏️  Rename", "🗑️  Delete")
        AlertDialog.Builder(this)
            .setTitle(session.name)
            .setItems(options) { _, i ->
                when (i) {
                    0 -> openSession(session)
                    1 -> showRenameDialog(session)
                    2 -> {
                        SessionRepository.delete(this, session.id)
                        Toast.makeText(this, "Deleted: ${session.name}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun showBuildInfo() {
        AlertDialog.Builder(this)
            .setTitle("App Build")
            .setMessage("Build date: ${getBuildDate()}")
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showRenameDialog(session: MapSession) {
        val editText = android.widget.EditText(this).apply {
            setText(session.name); selectAll()
            setPadding(48, 24, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Rename Map")
            .setView(editText)
            .setPositiveButton("Rename") { _, _ ->
                val newName = editText.text.toString().ifBlank { session.name }
                val updated = session.copy(name = newName)
                SessionRepository.save(this, updated)
                Toast.makeText(this, "Renamed to \"$newName\"", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
}
