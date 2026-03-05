package com.example.mapapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

/**
 * MapSession holds everything needed to resume a calibrated map later:
 *  - the path to the saved map image (copied into app-private storage)
 *  - all calibration points
 *  - a display name and creation date
 */
data class MapSession(
    val id: String,                              // unique identifier (timestamp)
    val name: String,                            // human-friendly name
    val photoPath: String,                       // absolute path to the saved map image
    val calibrationPoints: MutableList<CalibrationPoint>,
    val createdAt: Long = System.currentTimeMillis()
) {
    /** Build a GeoTransform from the current calibration points. */
    fun buildTransform(): GeoTransform = GeoTransform(calibrationPoints)

    /** True if we have enough points to navigate. */
    fun isCalibrated() = calibrationPoints.size >= GeoTransform.MIN_POINTS
}

// ──────────────────────────────────────────────────────────────────────────────
//  SessionRepository
//  Saves and loads MapSessions as JSON files in the app's private files directory.
//  No external storage permissions needed — this folder is private to the app.
//
//  File layout:
//    <filesDir>/sessions/<id>.json        ← session metadata + calibration points
//    <filesDir>/sessions/maps/<id>.jpg    ← copy of the map photo
// ──────────────────────────────────────────────────────────────────────────────
object SessionRepository {

    private fun sessionsDir(context: Context): File =
        File(context.filesDir, "sessions").also { it.mkdirs() }

    private fun mapsDir(context: Context): File =
        File(sessionsDir(context), "maps").also { it.mkdirs() }

    /**
     * Save (or update) a session.
     * Call this whenever calibration points change.
     */
    fun save(context: Context, session: MapSession) {
        val json = JSONObject().apply {
            put("id",        session.id)
            put("name",      session.name)
            put("photoPath", session.photoPath)
            put("createdAt", session.createdAt)
            put("calibrationPoints", JSONArray().also { arr ->
                session.calibrationPoints.forEach { p ->
                    arr.put(JSONObject().apply {
                        put("pixelX",    p.pixelX)
                        put("pixelY",    p.pixelY)
                        put("latitude",  p.latitude)
                        put("longitude", p.longitude)
                    })
                }
            })
        }
        File(sessionsDir(context), "${session.id}.json").writeText(json.toString(2))
    }

    /**
     * Copy the source photo into app-private storage and return the new path.
     * Call this once when creating a new session.
     */
    fun copyPhotoIntoStorage(context: Context, sourceFile: File, sessionId: String): String {
        val dest = File(mapsDir(context), "$sessionId.jpg")
        sourceFile.copyTo(dest, overwrite = true)
        return dest.absolutePath
    }

    /** Load all saved sessions, sorted newest-first. */
    fun loadAll(context: Context): List<MapSession> {
        val dir = sessionsDir(context)
        return dir.listFiles { f -> f.extension == "json" }
            ?.mapNotNull { parseSession(it) }
            ?.sortedByDescending { it.createdAt }
            ?: emptyList()
    }

    /** Load a single session by id. Returns null if not found. */
    fun load(context: Context, id: String): MapSession? {
        val file = File(sessionsDir(context), "$id.json")
        return if (file.exists()) parseSession(file) else null
    }

    /** Delete a session and its map photo. */
    fun delete(context: Context, id: String) {
        File(sessionsDir(context), "$id.json").delete()
        File(mapsDir(context), "$id.jpg").delete()
    }

    // ── JSON parsing ────────────────────────────────────────────────────────

    private fun parseSession(file: File): MapSession? = runCatching {
        val json = JSONObject(file.readText())
        val pts  = json.getJSONArray("calibrationPoints")
        val points = (0 until pts.length()).map { i ->
            val p = pts.getJSONObject(i)
            CalibrationPoint(
                pixelX    = p.getDouble("pixelX").toFloat(),
                pixelY    = p.getDouble("pixelY").toFloat(),
                latitude  = p.getDouble("latitude"),
                longitude = p.getDouble("longitude")
            )
        }
        MapSession(
            id                 = json.getString("id"),
            name               = json.getString("name"),
            photoPath          = json.getString("photoPath"),
            calibrationPoints  = points.toMutableList(),
            createdAt          = json.getLong("createdAt")
        )
    }.getOrNull()

    /** Generate a unique session id. */
    fun newId(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /** Format a timestamp for display. */
    fun formatDate(timestamp: Long): String =
        SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()).format(Date(timestamp))
}
