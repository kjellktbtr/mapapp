package com.example.mapapp

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.IdentityHashMap
import java.util.Locale

/**
 * Pure-JVM formatting rules for the on-device diagnostics log.
 *
 * Deliberately free of `android.*` imports (and of `org.json`) so every rule here — the record
 * layout, the one-line escaping, the rotation/pruning decisions — is testable in a plain JVM
 * unit test (`DiagTest`) without Robolectric. [Diag] is the Android-facing writer that uses it.
 *
 * Record layout, one record per line, fields separated by a single TAB:
 *
 *     <iso timestamp>\t<level>\t<tag>\t<message>[\t<stack>]
 *
 * The optional fifth field is the flattened stack trace (real tabs/newlines inside it are
 * escaped by [oneLine] / [stackOf], so a record is always exactly one line and an `awk -F'\t'`
 * split always yields 4 or 5 fields).
 */
object DiagFormat {

    const val LEVEL_INFO  = "I"
    const val LEVEL_WARN  = "W"
    const val LEVEL_ERROR = "E"

    /**
     * `2026-11-18T09:12:33.123+0100` — ISO-8601 local time with milliseconds and the UTC offset.
     *
     * A NEW [SimpleDateFormat] per call on purpose: the formatter is not thread-safe and the
     * log is written from the main thread, the service callback and the crash handler.
     */
    fun isoTime(timestampMs: Long, locale: Locale = Locale.US): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZZ", locale).format(Date(timestampMs))

    /** `diag-2026-11-18.log` — the file one day's records go into. */
    fun dayFileName(timestampMs: Long): String =
        "diag-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(timestampMs)) + ".log"

    /**
     * Flattens any text into a single line: carriage returns are dropped, tabs become a space
     * and newlines become the two characters `\` `n`. A multi-line exception message must not
     * split a record in two, or the format would no longer be one record per line.
     */
    fun oneLine(s: String): String =
        s.replace("\r", "")
         .replace("\t", " ")
         .replace("\n", "\\n")

    /**
     * `toString()` + full stack trace of [t] and its causes (`Caused by: …`), flattened by
     * [oneLine]. The cause walk is capped at 8 levels and remembers visited throwables, so a
     * self-referencing `cause` chain cannot loop forever.
     */
    fun stackOf(t: Throwable): String {
        val sb    = StringBuilder()
        val seen  = IdentityHashMap<Throwable, Boolean>()
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 8 && !seen.containsKey(cur)) {
            seen[cur] = true
            if (depth > 0) sb.append("\nCaused by: ")
            sb.append(cur.toString())
            cur.stackTrace.forEach { el -> sb.append("\n\tat ").append(el.toString()) }
            cur = cur.cause
            depth++
        }
        return oneLine(sb.toString())
    }

    /** One record: 4 TAB-separated fields, plus a 5th when [stack] is present. */
    fun record(
        timestampMs: Long,
        level: String,
        tag: String,
        message: String,
        stack: String? = null
    ): String {
        val base = "${isoTime(timestampMs)}\t$level\t$tag\t${oneLine(message)}"
        return if (stack == null) base else "$base\t${oneLine(stack)}"
    }

    /**
     * The files to DELETE so that at most [keepNewest] of [files] remain, keeping the ones with
     * the newest NAME (the names start with `diag-yyyy-MM-dd`, so name order is date order).
     * No-op — nothing to delete — when [keepNewest] is not positive.
     */
    fun filesToPrune(files: List<File>, keepNewest: Int): List<File> {
        if (keepNewest <= 0 || files.size <= keepNewest) return emptyList()
        val sorted = files.sortedBy { it.name }          // oldest first
        return sorted.subList(0, sorted.size - keepNewest)
    }
}
