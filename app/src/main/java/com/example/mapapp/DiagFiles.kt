package com.example.mapapp

import java.io.File
import java.io.FileOutputStream

/**
 * Plain-JVM file operations behind the diagnostics log.
 *
 * No `android.*` imports so the rotation and concatenation rules are unit-testable in a plain
 * JVM test. Every method tolerates a missing directory, an unwritable file or a failed rename:
 * **logging must never crash the app**, so I/O failures are swallowed.
 */
object DiagFiles {

    /**
     * Appends `line + "\n"` (UTF-8) to [file], rotating FIRST when the file has already reached
     * [maxBytes]: the full file is renamed to `<name>.1` (replacing an older `.1`) and a fresh
     * file is started with just this record. That bounds the log on a walk that runs for days
     * without deleting history outright — the previous chunk stays readable next to it.
     *
     * `maxBytes <= 0` disables rotation.
     */
    fun append(file: File, line: String, maxBytes: Int) {
        try {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            if (maxBytes > 0 && file.exists() && file.length() >= maxBytes) {
                val rotated = File(file.parentFile, file.name + ".1")
                rotated.delete()                    // replace an older chunk
                if (!file.renameTo(rotated)) {
                    // Cannot rotate: rather than growing without bound, truncate in place.
                    file.delete()
                }
            }
            FileOutputStream(file, true).use { out ->
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (_: Throwable) {
            // logging must never take the app down
        }
    }

    /**
     * Concatenates [files] (oldest first, as given) into one text, with a `# <name>` header
     * line before each file's content. Missing/unreadable files are skipped silently.
     */
    fun combinedText(files: List<File>): String {
        val sb = StringBuilder()
        for (f in files) {
            try {
                if (!f.isFile) continue
                sb.append("# ").append(f.name).append('\n')
                sb.append(f.readText(Charsets.UTF_8))
                if (sb.isNotEmpty() && sb[sb.length - 1] != '\n') sb.append('\n')
            } catch (_: Throwable) {
                // skip unreadable file
            }
        }
        return sb.toString()
    }
}
