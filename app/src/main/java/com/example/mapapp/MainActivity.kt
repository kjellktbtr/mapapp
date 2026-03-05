package com.example.mapapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

/**
 * HOME SCREEN
 *
 * Three entry points:
 *   1. Take a photo with the camera  → CalibrationActivity
 *   2. Pick an image from the gallery → CalibrationActivity
 *   3. Resume a previously saved session → MapViewActivity
 */
class MainActivity : AppCompatActivity() {

    private var photoUri: Uri? = null
    private var photoFile: File? = null

    // ── Permission launcher ──────────────────────────────────────────────────

    private val requestPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (grants.values.all { it }) launchCamera()
            else Toast.makeText(this, "Camera and Location permissions required", Toast.LENGTH_LONG).show()
        }

    // ── Camera launcher ──────────────────────────────────────────────────────

    private val takePicture =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
            if (success) openCalibration(photoFile ?: return@registerForActivityResult)
            else Toast.makeText(this, "Photo cancelled", Toast.LENGTH_SHORT).show()
        }

    // ── Gallery launcher ─────────────────────────────────────────────────────

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            // Copy the gallery image to a temp file so we have a real File path
            val tmp = File(externalCacheDir, "gallery_map_${System.currentTimeMillis()}.jpg")
            contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            openCalibration(tmp)
        }

    // ── Lifecycle ────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        findViewById<Button>(R.id.btnCamera).setOnClickListener {
            checkPermissionsAndLaunchCamera()
        }
        findViewById<Button>(R.id.btnGallery).setOnClickListener {
            pickImage.launch("image/*")
        }
        findViewById<Button>(R.id.btnLoadSession).setOnClickListener {
            showSessionPicker()
        }
    }

    override fun onResume() {
        super.onResume()
        // Refresh the "load session" button text with the count
        val count = SessionRepository.loadAll(this).size
        findViewById<Button>(R.id.btnLoadSession).text =
            if (count == 0) "📂  No Saved Maps" else "📂  Load Saved Map  ($count)"
        findViewById<Button>(R.id.btnLoadSession).isEnabled = count > 0
    }

    // ── Camera ───────────────────────────────────────────────────────────────

    private fun checkPermissionsAndLaunchCamera() {
        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION)
        if (needed.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED })
            launchCamera()
        else
            requestPermissions.launch(needed)
    }

    private fun launchCamera() {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(externalCacheDir, "MAP_$timestamp.jpg").also { photoFile = it }
        photoUri = FileProvider.getUriForFile(this, "com.example.mapapp.fileprovider", file)
        takePicture.launch(photoUri)
    }

    // ── Navigation ───────────────────────────────────────────────────────────

    private fun openCalibration(imageFile: File) {
        val intent = Intent(this, CalibrationActivity::class.java).apply {
            putExtra(CalibrationActivity.EXTRA_IMAGE_PATH, imageFile.absolutePath)
        }
        startActivity(intent)
    }

    // ── Session picker dialog ────────────────────────────────────────────────

    private fun showSessionPicker() {
        val sessions = SessionRepository.loadAll(this)
        if (sessions.isEmpty()) return

        // Build a simple list dialog
        val names = sessions.map { s ->
            "${s.name}\n${SessionRepository.formatDate(s.createdAt)} · ${s.calibrationPoints.size} pts"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Load Saved Map")
            .setItems(names) { _, index ->
                val session = sessions[index]
                val intent = Intent(this, MapViewActivity::class.java).apply {
                    putExtra(MapViewActivity.EXTRA_SESSION_ID, session.id)
                }
                startActivity(intent)
            }
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Manage") { _, _ -> showDeleteDialog(sessions) }
            .show()
    }

    private fun showDeleteDialog(sessions: List<MapSession>) {
        val names = sessions.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Delete a Map")
            .setItems(names) { _, index ->
                SessionRepository.delete(this, sessions[index].id)
                Toast.makeText(this, "Deleted: ${sessions[index].name}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
