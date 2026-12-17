package com.example.mapapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.*
import kotlin.random.Random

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
    val createdAt:          Long = System.currentTimeMillis(),
    /**
     * Pixel size of the bitmap the [calibrationPoints] were tapped on.
     *
     * Calibration is a tap on a DRAWN copy of the map, so a stored `pixelX/pixelY` only means
     * something together with the size of the image that was displayed. For a photo that size
     * is always the file's full resolution, but for a PDF the page is rendered at a size chosen
     * per screen (CalibrationActivity: ImageView * 2) — without this, the navigation screen
     * would apply the transform in one pixel frame and draw the result in another, putting the
     * GPS dot tens of metres off. 0 means "unknown" (session written before this field existed):
     * callers then keep the historical 1:1 assumption.
     */
    var calibrationFrameWidth:  Int = 0,
    var calibrationFrameHeight: Int = 0
) {
    /** Returns true when we have enough calibration data to navigate. */
    fun isCalibrated() = calibrationPoints.size >= GeoTransform.MIN_POINTS

    /**
     * Build a GeoTransform from current calibration points. Only call when isCalibrated().
     *
     * Calibration points are stored in the pixel frame of the image the user tapped on, which
     * for a photo is its FULL resolution ([BitmapLoader.decodeFull]). A screen that displays a
     * subsampled bitmap ([BitmapLoader.decodeSampled]) therefore has to move the points into
     * that bitmap's frame first — the transform it builds is used to draw the GPS dot, tracks
     * and waypoints on that very bitmap, so the two must share one pixel frame.
     * Defaults are 1f/1f: the identity, i.e. "the bitmap is the full-resolution image".
     */
    fun buildTransform(pixelScaleX: Float = 1f, pixelScaleY: Float = 1f): GeoTransform =
        if (pixelScaleX == 1f && pixelScaleY == 1f) GeoTransform(calibrationPoints)
        else GeoTransform(calibrationPoints.map {
            it.copy(pixelX = it.pixelX * pixelScaleX, pixelY = it.pixelY * pixelScaleY)
        })

    /**
     * Transform for drawing on a bitmap of [bitmapWidth] x [bitmapHeight] pixels.
     *
     * Uses the recorded [calibrationFrameWidth]/[calibrationFrameHeight] to rescale the stored
     * calibration pixels into that bitmap's frame — the only correct way to keep the GPS dot on
     * the right spot when the navigation screen renders the map at a different resolution than
     * the calibration screen did (which is exactly what a PDF does).
     *
     * [fallbackScaleX]/[fallbackScaleY] are used when the frame is unknown (0), i.e. for
     * sessions written before the frame was recorded; a photo session then still gets the
     * right scale from its decode ratio.
     */
    fun buildTransformFor(
        bitmapWidth: Int, bitmapHeight: Int,
        fallbackScaleX: Float = 1f, fallbackScaleY: Float = 1f
    ): GeoTransform {
        val fw = calibrationFrameWidth
        val fh = calibrationFrameHeight
        return if (fw > 0 && fh > 0) {
            buildTransform(bitmapWidth.toFloat() / fw, bitmapHeight.toFloat() / fh)
        } else {
            buildTransform(fallbackScaleX, fallbackScaleY)
        }
    }

    /**
     * Like [buildTransformFor] but returns **null** when the session has fewer than
     * [GeoTransform.MIN_POINTS] points.
     *
     * A session created before any calibration tap is a normal, first-class session: it
     * records tracks immediately, and `GeoTransform`'s constructor `require(...)` must not be
     * reached with 0 or 1 points (it throws). Callers use a null transform to mean "no position
     * on the map yet" — the GPS dot is simply not drawn until the second point is added.
     */
    fun buildTransformForOrNull(
        bitmapWidth: Int, bitmapHeight: Int,
        fallbackScaleX: Float = 1f, fallbackScaleY: Float = 1f
    ): GeoTransform? =
        if (!isCalibrated()) null
        else buildTransformFor(bitmapWidth, bitmapHeight, fallbackScaleX, fallbackScaleY)

    /**
     * Keeps the stored calibration pixels and the bitmap being shown in ONE pixel frame.
     *
     * Call before drawing or tapping on a bitmap of [bitmapWidth] x [bitmapHeight]. The
     * decision table, in order:
     *
     *  1. degenerate bitmap size (<= 0)                     → nothing to do;
     *  2. frame known and different from the bitmap          → rescale every stored point by
     *     `bitmapWidth/frameWidth`, `bitmapHeight/frameHeight`, then record the new frame;
     *  3. frame known and equal                              → nothing to do;
     *  4. frame UNKNOWN (0/0) and no calibration points yet  → record the frame (a session
     *     created session-first before any tap; this is what lets a PDF's first tap be in the
     *     right frame without inventing a scale factor);
     *  5. frame unknown but points EXIST                     → leave everything alone: a
     *     legacy session written before the frame was recorded keeps its historical 1:1
     *     fallback, and we must never rewrite its pixels from an unknown source frame.
     */
    fun adoptCalibrationFrame(bitmapWidth: Int, bitmapHeight: Int) {
        if (bitmapWidth <= 0 || bitmapHeight <= 0) return
        val fw = calibrationFrameWidth
        val fh = calibrationFrameHeight
        val frameKnown = fw > 0 && fh > 0
        when {
            frameKnown && (fw != bitmapWidth || fh != bitmapHeight) -> {
                val sx = bitmapWidth.toFloat()  / fw
                val sy = bitmapHeight.toFloat() / fh
                if (sx != 1f || sy != 1f) {
                    val rescaled = calibrationPoints.map {
                        it.copy(pixelX = it.pixelX * sx, pixelY = it.pixelY * sy)
                    }
                    calibrationPoints.clear()
                    calibrationPoints.addAll(rescaled)
                }
                calibrationFrameWidth  = bitmapWidth
                calibrationFrameHeight = bitmapHeight
            }
            frameKnown -> Unit                     // same frame
            calibrationPoints.isEmpty() -> {       // brand-new session: adopt this frame
                calibrationFrameWidth  = bitmapWidth
                calibrationFrameHeight = bitmapHeight
            }
            else -> Unit                           // legacy session with points: leave alone
        }
    }
}

// ──────────────────────────────────────────────────────────────────────────────
object SessionRepository {

    // Internal Storage/Android/data/com.example.mapapp/files/sessions/
    private fun sessionsDir(context: Context) =
        File(context.getExternalFilesDir(null), "sessions").also { it.mkdirs() }

    private fun mapsDir(context: Context) =
        File(sessionsDir(context), "maps").also { it.mkdirs() }

    fun save(context: Context, session: MapSession) =
        saveJson(context, session.id, sessionToJson(session))

    /**
     * Serialises [session] to the JSON stored on disk.
     *
     * Split out from [save] so a caller can build the JSON on the thread that owns the
     * session's mutable lists (the main thread, which is where waypoints and track points are
     * edited) and hand the finished string to a background thread for the actual write — the
     * repository is then never reading a list while another thread mutates it.
     */
    fun sessionToJson(session: MapSession): String {
        val json = JSONObject().apply {
            put("id",        session.id)
            put("name",      session.name)
            put("photoPath", session.photoPath)
            put("isPdf",     session.isPdf)
            put("createdAt", session.createdAt)
            put("calibFrameW", session.calibrationFrameWidth)
            put("calibFrameH", session.calibrationFrameHeight)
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
        return json.toString(2)
    }

    /**
     * Writes an already-serialised session atomically. Safe to call from any thread: it touches
     * no shared state, only the file system.
     */
    fun saveJson(context: Context, id: String, json: String) =
        writeAtomically(File(sessionsDir(context), "$id.json"), json)

    /**
     * Writes [text] to [target] so that a reader (or a crash) only ever sees a complete file.
     *
     * A plain `writeText` truncates the real file and then streams the new content into it.
     * If the process is killed, the battery dies or the device reboots in that window, the
     * session file on disk is left half written — and [parseSession] turns a truncated JSON
     * into `null`, which [loadAll] silently drops: the user's calibration points, waypoints
     * and tracks are simply gone with no error.
     *
     * Instead:
     *  1. write to "<name>.tmp" in the SAME directory (same filesystem, so the final rename is
     *     an atomic inode swap rather than a copy);
     *  2. flush the stream and force the bytes to the storage device with `fd.sync()`, so the
     *     rename cannot be committed before the data it exposes;
     *  3. `renameTo()` the temp over the final name — the only visible state change.
     *
     * If anything fails, the temp file is deleted and the old session file is left untouched
     * (an exception propagates to the caller rather than leaving a corrupt file behind).
     * A leftover "*.json.tmp" is invisible to [loadAll], which filters on `extension == "json"`.
     */
    private fun writeAtomically(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()          // durability: do not let the rename outrun the data
            }
            if (!tmp.renameTo(target)) {
                // renameTo reports failure instead of throwing; treat it as such so the
                // caller is not told "saved" while the new content was thrown away.
                throw IOException("Could not rename ${tmp.name} to ${target.name}")
            }
        } catch (t: Throwable) {
            tmp.delete()               // never leave a half-written temp behind
            Diag.e("Session", "write failed: ${target.name}", t)
            throw t
        }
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
        Diag.i("Session", "deleted id=$id")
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
            createdAt         = json.getLong("createdAt"),
            // Absent in files written before the field existed -> 0 -> historical 1:1 behaviour.
            calibrationFrameWidth  = json.optInt("calibFrameW", 0),
            calibrationFrameHeight = json.optInt("calibFrameH", 0)
        )
    }.onFailure { Diag.e("Session", "parse failed: ${file.name}", it) }
     .getOrNull()

    /**
     * A new session id: `yyyyMMdd_HHmmss_NNNN` (4 random digits).
     *
     * The timestamp alone had one-second resolution: creating two maps within the same second
     * (a double tap on "Save", or scripting) produced the SAME id, so the second session
     * silently overwrote the first one's JSON and shared its photo file. The random suffix
     * makes that collision practically impossible while staying sortable by timestamp.
     *
     * The format is otherwise unchanged and nothing parses the id: it is used verbatim as the
     * JSON file name (`"$id.json"`), as the map image name (`"$id.$ext"`) and as the
     * `EXTRA_SESSION_ID` value, all of which treat it as an opaque string.
     */
    fun newId(): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "${stamp}_${Random.nextInt(1000, 10000)}"
    }

    fun formatDate(timestamp: Long): String =
        SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()).format(Date(timestamp))
}
