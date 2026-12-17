package com.example.mapapp

import android.content.Context
import android.util.Log
import java.io.File

/**
 * On-device diagnostics log.
 *
 * The app runs for hours on a walk with no adb attached, so anything only `Log.d`/`Log.e` says
 * is gone the moment the buffer rolls over — and `Log.d` is in any case off unless someone ran
 * `adb shell setprop log.tag.<TAG> DEBUG`. This object persists what is worth analysing
 * afterwards: app start (build stamp, device, SDK), session create/open/delete, calibration
 * points, recording start/stop with fix statistics, swallowed exceptions and uncaught crashes.
 *
 * **Never one record per GPS fix.** Fixes arrive every ~1 s; the per-fix view of the filter is
 * a counter summarised when the recording stops (see [FixFilter] / [RecordingStats]), so the
 * file stays small and the battery cost of logging is per EVENT, not per fix.
 *
 * Files live in `getExternalFilesDir(null)/logs/` (falling back to `filesDir/logs`), named
 * `diag-YYYY-MM-DD.log`, one record per line, TAB-separated (see [DiagFormat]). Old files are
 * pruned to [KEEP_DAYS]; a file is rotated to `.1` at [MAX_BYTES]. [combinedText] concatenates
 * what is there for the in-app Diagnostics dialog (Share / Save to Downloads).
 *
 * No dependency: no Timber, no org.json. Every I/O call is wrapped — logging must NEVER throw.
 */
object Diag {

    /** Rotate a log file to `.1` once it reaches 512 KiB. */
    const val MAX_BYTES = 512 * 1024

    /** Number of daily files to keep. */
    const val KEEP_DAYS = 7

    @Volatile
    private var dir: File? = null

    /**
     * Chooses the log directory and creates it, pruning files older than [KEEP_DAYS].
     * Safe to call more than once (MainActivity may call it again if needed).
     */
    fun init(context: Context) {
        try {
            val appCtx = context.applicationContext ?: context
            val base = appCtx.getExternalFilesDir(null) ?: appCtx.filesDir
            val d = File(base, "logs")
            d.mkdirs()
            dir = d
            pruneOldFiles(d)
        } catch (_: Throwable) {
            // leave dir unset -> records still reach logcat via mirroring
        }
    }

    private fun pruneOldFiles(d: File) {
        try {
            val logs = d.listFiles { f -> f.isFile && f.name.startsWith("diag-") }
                ?.sortedBy { it.name } ?: return
            val cutoffMs = System.currentTimeMillis() - KEEP_DAYS * 24L * 60 * 60 * 1000
            for (f in logs) {
                if (f.lastModified() < cutoffMs) f.delete()
            }
        } catch (_: Throwable) {}
    }

    fun i(tag: String, message: String) = write(DiagFormat.LEVEL_INFO, tag, message, null)
    fun w(tag: String, message: String, t: Throwable? = null) =
        write(DiagFormat.LEVEL_WARN, tag, message, t)
    fun e(tag: String, message: String, t: Throwable? = null) =
        write(DiagFormat.LEVEL_ERROR, tag, message, t)

    @Synchronized
    private fun write(level: String, tag: String, message: String, t: Throwable?) {
        try {
            // Mirror to logcat so a tethered session still sees it in real time.
            when (level) {
                DiagFormat.LEVEL_ERROR -> if (t != null) Log.e(tag, message, t) else Log.e(tag, message)
                DiagFormat.LEVEL_WARN  -> if (t != null) Log.w(tag, message, t) else Log.w(tag, message)
                else                   -> if (t != null) Log.i(tag, message, t) else Log.i(tag, message)
            }
            val d = dir ?: return       // init() not called: logcat only
            val now = System.currentTimeMillis()
            val file = File(d, DiagFormat.dayFileName(now))
            val stack = t?.let { DiagFormat.stackOf(it) }
            DiagFiles.append(file, DiagFormat.record(now, level, tag, message, stack), MAX_BYTES)
        } catch (_: Throwable) {
            // logging must never crash the app
        }
    }

    /** The retained log files, newest first. */
    fun logFiles(): List<File> {
        return try {
            val d = dir ?: return emptyList()
            d.listFiles { f -> f.isFile && f.name.startsWith("diag-") }
                ?.sortedByDescending { it.name }
                ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** All retained records, oldest file first, with a `# <name>` header per file. */
    fun combinedText(): String {
        return try {
            val files = logFiles().sortedBy { it.name }   // oldest -> newest
            DiagFiles.combinedText(files)
        } catch (_: Throwable) {
            ""
        }
    }

    /** Deletes all retained log files (used by the Diagnostics dialog's Clear action). */
    fun clear() {
        try {
            logFiles().forEach { it.delete() }
        } catch (_: Throwable) {}
    }
}
