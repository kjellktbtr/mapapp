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

    private var photoFile: File? = null

    private val requestCameraAndLocation =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
                if (grants[Manifest.permission.CAMERA] == true) launchCamera()
                else Toast.makeText(this, R.string.main_permission_camera,
                                    Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, R.string.main_permission_location,
                               Toast.LENGTH_LONG).show()
            }
        }

    private val requestLocationForGallery =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) pickImage.launch("image/*")
            else Toast.makeText(this, R.string.main_permission_location,
                                Toast.LENGTH_LONG).show()
        }

    private val takePicture =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
            if (success) openCalibration(photoFile ?: return@registerForActivityResult)
            else Toast.makeText(this, R.string.main_photo_cancelled, Toast.LENGTH_SHORT).show()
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
            // Close BOTH streams: `it.copyTo(tmp.outputStream())` leaked the output stream's
            // file descriptor on every pick (and each leak holds the file open until the GC).
            contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            openCalibration(tmp)
        }

    private val requestLocationForPdf =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) pickPdf.launch("application/pdf")
            else Toast.makeText(this, R.string.main_permission_location,
                                Toast.LENGTH_LONG).show()
        }

    private val pickPdf =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            val mimeType = contentResolver.getType(uri) ?: "application/pdf"
            val tmp = File(externalCacheDir, "pdf_map_${System.currentTimeMillis()}.pdf")
            contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            openCalibrationPdf(tmp)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<Button>(R.id.btnCamera).setOnClickListener  { checkPermissionsAndLaunchCamera() }
        findViewById<Button>(R.id.btnGallery).setOnClickListener { checkLocationThenGallery() }
        findViewById<Button>(R.id.btnPdf).setOnClickListener    { checkLocationThenPdf() }
        findViewById<Button>(R.id.btnLoadSession).setOnClickListener { showSessionPicker() }
        // Build Info is reachable even with zero sessions: it is the label itself,
        // not a button of the (session-dependent) picker dialog.
        findViewById<TextView>(R.id.tvBuildInfo).setOnClickListener { showBuildInfo() }
    }

    override fun onResume() {
        super.onResume()
        val count = SessionRepository.loadAll(this).size
        val btn = findViewById<Button>(R.id.btnLoadSession)
        btn.text      = if (count == 0) getString(R.string.main_btn_no_sessions)
                        else getString(R.string.main_btn_load_session_count, count)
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
            getString(R.string.main_session_picker_item, s.name,
                      SessionRepository.formatDate(s.createdAt), s.calibrationPoints.size)
        }.toTypedArray()

        // First button group: session actions
        val sessionBuilder = AlertDialog.Builder(this)
            .setTitle(R.string.main_session_picker_title)
            .setItems(items) { _, i -> openSession(sessions[i]) }
            .setNegativeButton(R.string.action_cancel, null)

        // The single neutral button: Manage Maps. Build Info used to fight for this slot
        // (only one neutral button can ever exist), so it now lives on the main-screen
        // label and is reachable with zero sessions as well.
        sessionBuilder
            .setNeutralButton(R.string.main_manage_maps_button) { _, _ -> showManageAllMaps(sessions) }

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
            .setTitle(R.string.main_manage_maps_title)
            .setItems(names) { _, i -> showMapOptions(sessions[i]) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showMapOptions(session: MapSession) {
        val options = arrayOf(
            getString(R.string.main_map_option_open),
            getString(R.string.main_map_option_rename),
            getString(R.string.main_map_option_delete))
        AlertDialog.Builder(this)
            .setTitle(session.name)
            .setItems(options) { _, i ->
                when (i) {
                    0 -> openSession(session)
                    1 -> showRenameDialog(session)
                    2 -> {
                        SessionRepository.delete(this, session.id)
                        Toast.makeText(this, getString(R.string.main_deleted, session.name),
                                       Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun showBuildInfo() {
        AlertDialog.Builder(this)
            .setTitle(R.string.main_build_info_title)
            .setMessage(BuildInfo.detail(this))
            .setPositiveButton(R.string.action_ok, null)
            .show()
    }

    private fun showRenameDialog(session: MapSession) {
        val editText = android.widget.EditText(this).apply {
            setText(session.name); selectAll()
            setPadding(48, 24, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.main_rename_title)
            .setView(editText)
            .setPositiveButton(R.string.main_rename_action) { _, _ ->
                val newName = editText.text.toString().ifBlank { session.name }
                val updated = session.copy(name = newName)
                SessionRepository.save(this, updated)
                Toast.makeText(this, getString(R.string.main_renamed, newName),
                               Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
}
