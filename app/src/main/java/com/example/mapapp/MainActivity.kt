package com.example.mapapp

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
                else {
                    Diag.w("Main", "camera permission denied")
                    Toast.makeText(this, R.string.main_permission_camera,
                                    Toast.LENGTH_LONG).show()
                }
            } else {
                Diag.w("Main", "location permission denied (camera flow)")
                Toast.makeText(this, R.string.main_permission_location,
                               Toast.LENGTH_LONG).show()
            }
        }

    private val requestLocationForGallery =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) pickImage.launch("image/*")
            else {
                Diag.w("Main", "location permission denied (gallery flow)")
                Toast.makeText(this, R.string.main_permission_location,
                                Toast.LENGTH_LONG).show()
            }
        }

    private val takePicture =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
            if (success) createSessionAndOpen(photoFile ?: return@registerForActivityResult,
                                             isPdf = false)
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
            if (!copyUriInto(uri, tmp)) return@registerForActivityResult
            createSessionAndOpen(tmp, isPdf = false)
        }

    private val requestLocationForPdf =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) pickPdf.launch("application/pdf")
            else {
                Diag.w("Main", "location permission denied (pdf flow)")
                Toast.makeText(this, R.string.main_permission_location,
                                Toast.LENGTH_LONG).show()
            }
        }

    private val pickPdf =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            val mimeType = contentResolver.getType(uri) ?: "application/pdf"
            val tmp = File(externalCacheDir, "pdf_map_${System.currentTimeMillis()}.pdf")
            if (!copyUriInto(uri, tmp)) return@registerForActivityResult
            createSessionAndOpen(tmp, isPdf = true)
        }

    /**
     * SAF "create document" target for Save to Downloads. Registered at construction time as
     * ActivityResultContracts requires; no storage permission is needed.
     */
    private val saveLogsLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri == null) return@registerForActivityResult
            val ok = runCatching {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(Diag.combinedText().toByteArray(Charsets.UTF_8))
                } ?: error("no output stream")
            }.isSuccess
            if (ok) Toast.makeText(this, R.string.diag_saved, Toast.LENGTH_SHORT).show()
            else {
                Diag.e("Main", "save logs failed: $uri")
                Toast.makeText(this, R.string.diag_save_failed, Toast.LENGTH_LONG).show()
            }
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

    /**
     * Copies a picked `content://` URI into [dest]; false (with a toast and a log record)
     * when the stream cannot be opened or the copy throws.
     */
    private fun copyUriInto(uri: Uri, dest: File): Boolean {
        val result = runCatching {
            val input = contentResolver.openInputStream(uri) ?: error("no stream for $uri")
            input.use { src ->
                dest.outputStream().use { dst -> src.copyTo(dst) }
            }
        }
        result.onFailure {
            Diag.e("Main", "copy failed: $uri -> ${dest.name}", it)
            Toast.makeText(this, R.string.main_import_failed, Toast.LENGTH_LONG).show()
        }
        return result.isSuccess
    }

    /**
     * Session-first creation: a picked photo/gallery image/PDF **immediately** becomes a
     * session on disk and opens the map screen — no calibration step in between, so a track
     * can be recorded from the very first moment of a trip. Calibration is an optional action
     * on the map screen (＋ Add Calibration Point); until two points exist the position dot is
     * not drawn, but recorded tracks are stored in GPS coordinates and appear once calibrated.
     */
    private fun createSessionAndOpen(file: File, isPdf: Boolean) {
        val id      = SessionRepository.newId()
        val dateStr = android.text.format.DateFormat.getDateFormat(this).format(Date())
        val name    = getString(R.string.map_default_name, dateStr)
        val photoPath = SessionRepository.copyPhotoIntoStorage(this, file, id)
        // No calibration points yet, and therefore no calibration frame (0/0): that
        // combination is the documented "brand-new session" state that the first tap in
        // CalibrationActivity turns into a real frame.
        val session = MapSession(
            id = id, name = name, photoPath = photoPath, isPdf = isPdf,
            calibrationPoints = mutableListOf()
        )
        SessionRepository.save(this, session)
        Diag.i("Main", "session created id=$id pdf=$isPdf source=${file.name}")
        startActivity(Intent(this, MapViewActivity::class.java)
            .putExtra(MapViewActivity.EXTRA_SESSION_ID, id))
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
                        // Deleting the session being recorded would leave the foreground
                        // service writing to a file nobody shows anymore.
                        if (TrackRecordingService.activeSessionId == session.id) {
                            Toast.makeText(this, R.string.main_delete_while_recording,
                                           Toast.LENGTH_LONG).show()
                        } else {
                            Diag.i("Main", "session delete requested id=${session.id}")
                            SessionRepository.delete(this, session.id)
                            Toast.makeText(this, getString(R.string.main_deleted, session.name),
                                           Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .show()
    }

    private fun showBuildInfo() {
        AlertDialog.Builder(this)
            .setTitle(R.string.main_build_info_title)
            .setMessage(BuildInfo.detail(this))
            .setNeutralButton(R.string.main_diag_button) { _, _ -> showDiagnosticsDialog() }
            .setPositiveButton(R.string.action_ok, null)
            .show()
    }

    // ── Diagnostics ──────────────────────────────────────────────────────────

    private fun showDiagnosticsDialog() {
        val files = Diag.logFiles()
        val totalBytes = files.sumOf { it.length() }
        val totalKb = (totalBytes / 1024L).toInt()
        val actions = arrayOf(
            getString(R.string.diag_action_share),
            getString(R.string.diag_action_save),
            getString(R.string.diag_action_clear)
        )
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.diag_summary, files.size, totalKb))
            .setItems(actions) { _, i ->
                when (i) {
                    0 -> shareLogs()
                    1 -> saveLogs()
                    2 -> confirmClearLogs()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun confirmClearLogs() {
        AlertDialog.Builder(this)
            .setTitle(R.string.diag_clear_confirm_title)
            .setMessage(R.string.diag_clear_confirm_message)
            .setPositiveButton(R.string.diag_action_clear) { _, _ ->
                Diag.clear()
                Toast.makeText(this, R.string.diag_cleared, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun exportFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "mapapp-diag-$stamp.txt"
    }

    private fun shareLogs() {
        try {
            val f = File(externalCacheDir, exportFileName())
            f.writeText(Diag.combinedText(), Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(
                this, "com.example.mapapp.fileprovider", f)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.diag_share_title)))
        } catch (e: ActivityNotFoundException) {
            Diag.e("Main", "share logs: no activity", e)
            Toast.makeText(this, R.string.diag_share_failed, Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Diag.e("Main", "share logs failed", e)
            Toast.makeText(this, R.string.diag_share_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun saveLogs() {
        try {
            saveLogsLauncher.launch(exportFileName())
        } catch (e: Exception) {
            Diag.e("Main", "save logs launch failed", e)
            Toast.makeText(this, R.string.diag_save_failed, Toast.LENGTH_LONG).show()
        }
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
                Diag.i("Main", "session renamed id=${session.id} name=$newName")
                Toast.makeText(this, getString(R.string.main_renamed, newName),
                               Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
}
