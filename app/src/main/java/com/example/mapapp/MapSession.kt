package com.example.mapapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

/** A navigation waypoint stored in GPS coordinates. */
data class WaypointPoint(
    val latitude:  Double,
    val longitude: Double,
    val timestamp: Long = System.currentTimeMillis()
)

/** A single GPS fix recorded as part of a track. */
data class TrackPoint(
    val latitude:  Double,
    val longitude: Double,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * A named session: one map photo + calibration points + recorded tracks.
 *
 * `tracks` is a list of tracks; each track is a list of GPS points.
 * Recording creates a new track each time the user presses "Start Recording".
 * GPS positions are stored in GPS space so they can be re-projected whenever
 * calibration improves.
 */
data class MapSession(
    val id:                 String,
    val name:               String,
    val photoPath:          String,
    val isPdf:              Boolean = false,
    val calibrationPoints:  MutableList<CalibrationPoint>,
    val tracks:             MutableList<MutableList<TrackPoint>> = mutableListOf(),
    val waypoints:          MutableList<WaypointPoint> = mutableListOf(),
    val createdAt:          Long = System.currentTimeMillis()
) {
    /** Returns true when we have enough calibration data to navigate. */
    fun isCalibrated() = calibrationPoints.size >= GeoTransform.MIN_POINTS

    /** Build a GeoTransform from current calibration points. Only call when isCalibrated(). */
    fun buildTransform(): GeoTransform = GeoTransform(calibrationPoints)

    /** Returns the appropriate file extension for cleanup */
    fun getFileExtension(): String {
        val ext = photoPath.substringAfterLast('.')
        return if (isPdf) "pdf" else ext.ifEmpty { "jpg" }
    }
}

// ──────────────────────────────────────────────────────────────────────────────
object SessionRepository {

    // Internal Storage/Android/data/com.example.mapapp/files/sessions/
    private fun sessionsDir(context: Context) =
        File(context.getExternalFilesDir(null), "sessions").also { it.mkdirs() }

    private fun mapsDir(context: Context) =
        File(sessionsDir(context), "maps").also { it.mkdirs() }

    fun save(context: Context, session: MapSession) {
        val json = JSONObject().apply {
            put("id",        session.id)
            put("name",      session.name)
            put("photoPath", session.photoPath)
            put("isPdf",     session.isPdf)
            put("createdAt", session.createdAt)
            put("calibrationPoints", JSONArray().also { arr ->
                session.calibrationPoints.forEach { p ->
                    arr.put(JSONObject().apply {
                        put("pixelX",    p.pixelX)
                        put("pixelY",    p.pixelY)
                        put("latitude",  p.latitude)
                        put("longitude", p.longitude)
                        put("ts",        p.timestamp)
                    })
                }
            })
            put("waypoints", JSONArray().also { arr ->
                session.waypoints.forEach { w ->
                    arr.put(JSONObject().apply {
                        put("lat", w.latitude)
                        put("lon", w.longitude)
                        put("ts",  w.timestamp)
                    })
                }
            })
            put("tracks", JSONArray().also { tracksArr ->
                session.tracks.forEach { track ->
                    tracksArr.put(JSONArray().also { trackArr ->
                        track.forEach { pt ->
                            trackArr.put(JSONObject().apply {
                                    put("lat", pt.latitude)
                                    put("lon", pt.longitude)
                                    put("ts",  pt.timestamp)
                                })
                        }
                    })
                }
            })
        }
        File(sessionsDir(context), "${session.id}.json").writeText(json.toString(2))
    }

    /**
     * Copies the source photo into app-private storage, preserving the
     * original file extension so a PNG stays a PNG, not a renamed JPEG.
     */
    fun copyPhotoIntoStorage(context: Context, sourceFile: File, sessionId: String): String {
        // Determine extension based on file type
        val ext = when {
            sourceFile.name.lowercase().endsWith(".pdf") -> "pdf"
            else -> sourceFile.extension.lowercase().ifEmpty { "jpg" }
        }
        val dest = File(mapsDir(context), "$sessionId.$ext")
        sourceFile.copyTo(dest, overwrite = true)
        return dest.absolutePath
    }

    fun loadAll(context: Context): List<MapSession> =
        sessionsDir(context)
            .listFiles { f -> f.extension == "json" }
            ?.mapNotNull { parseSession(it) }
            ?.sortedByDescending { it.createdAt }
            ?: emptyList()

    fun load(context: Context, id: String): MapSession? {
        val file = File(sessionsDir(context), "$id.json")
        return if (file.exists()) parseSession(file) else null
    }

    fun delete(context: Context, id: String) {
        File(sessionsDir(context), "$id.json").delete()
        // Photo can be any extension (.jpg, .png, …) — delete whichever file exists
        mapsDir(context)
            .listFiles { f -> f.nameWithoutExtension == id }
            ?.forEach { it.delete() }
    }

    private fun parseSession(file: File): MapSession? = runCatching {
        val json  = JSONObject(file.readText())
        val pts   = json.getJSONArray("calibrationPoints")
        val points = (0 until pts.length()).map { i ->
            val p = pts.getJSONObject(i)
            CalibrationPoint(
                pixelX    = p.getDouble("pixelX").toFloat(),
                pixelY    = p.getDouble("pixelY").toFloat(),
                latitude  = p.getDouble("latitude"),
                longitude = p.getDouble("longitude"),
                timestamp = p.optLong("ts", 0L)
            )
        }
        val waypointsJson = json.optJSONArray("waypoints") ?: JSONArray()
        val waypoints = (0 until waypointsJson.length()).map { i ->
            val w = waypointsJson.getJSONObject(i)
            WaypointPoint(w.getDouble("lat"), w.getDouble("lon"), w.optLong("ts", 0L))
        }.toMutableList()
        val tracksJson = json.optJSONArray("tracks") ?: JSONArray()
        val tracks: MutableList<MutableList<TrackPoint>> = (0 until tracksJson.length()).map { i ->
            val trackJson = tracksJson.getJSONArray(i)
            (0 until trackJson.length()).map { j ->
                val pt = trackJson.getJSONObject(j)
                TrackPoint(
                    latitude  = pt.getDouble("lat"),
                    longitude = pt.getDouble("lon"),
                    timestamp = pt.optLong("ts", 0)
                )
            }.toMutableList()
        }.toMutableList()

        MapSession(
            id                = json.getString("id"),
            name              = json.getString("name"),
            photoPath         = json.getString("photoPath"),
            isPdf             = json.optBoolean("isPdf", false),
            calibrationPoints = points.toMutableList(),
            tracks            = tracks,
            waypoints         = waypoints,
            createdAt         = json.getLong("createdAt")
        )
    }.getOrNull()

    fun newId(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun formatDate(timestamp: Long): String =
        SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()).format(Date(timestamp))
}
