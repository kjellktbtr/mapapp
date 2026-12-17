package com.example.mapapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * JVM tests for the pure-JVM layer of the diagnostics log: [DiagFormat] and [DiagFiles].
 * Neither class touches an Android API, so this runs without Robolectric.
 */
class DiagTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ── DiagFormat.record ───────────────────────────────────────────────────

    @Test
    fun recordIsFourTabSeparatedFieldsWithoutStack() {
        val rec = DiagFormat.record(0L, DiagFormat.LEVEL_INFO, "App", "hello")
        val parts = rec.split("\t")
        assertEquals(4, parts.size)
        assertEquals("I", parts[1])
        assertEquals("App", parts[2])
        assertEquals("hello", parts[3])
    }

    @Test
    fun recordGainsAFifthFieldWithStackTrace() {
        val t = IllegalStateException("boom")
        val rec = DiagFormat.record(0L, DiagFormat.LEVEL_ERROR, "X", "failed", DiagFormat.stackOf(t))
        val parts = rec.split("\t")
        assertEquals(5, parts.size)
        assertTrue(parts[4].contains("IllegalStateException"))
        assertTrue(parts[4].contains("boom"))
    }

    @Test
    fun recordHasNoRawNewlinesEvenForMultilineMessages() {
        val rec = DiagFormat.record(0L, DiagFormat.LEVEL_WARN, "T", "line1\nline2\r\nline3")
        assertFalse(rec.contains('\n'))
        assertFalse(rec.contains('\r'))
        // newlines became the two characters backslash + n
        assertTrue(rec.contains("line1\\nline2\\nline3"))
    }

    // ── DiagFormat.oneLine ──────────────────────────────────────────────────

    @Test
    fun oneLineEscapesNewlinesDropsCrAndFlattensTabs() {
        assertEquals("a\\nb", DiagFormat.oneLine("a\nb"))
        assertEquals("ab", DiagFormat.oneLine("a\rb"))
        assertEquals("a b", DiagFormat.oneLine("a\tb"))
        assertEquals("plain", DiagFormat.oneLine("plain"))
    }

    // ── DiagFormat.isoTime / dayFileName ────────────────────────────────────

    @Test
    fun isoTimeMatchesTheDocumentedPattern() {
        val iso = DiagFormat.isoTime(1_700_000_000_000L)
        assertTrue("was $iso", Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}[+-]\d{4}""").matches(iso))
    }

    @Test
    fun dayFileNameIsDiagDashDateDotLog() {
        val name = DiagFormat.dayFileName(1_700_000_000_000L)
        assertTrue("was $name", Regex("""diag-\d{4}-\d{2}-\d{2}\.log""").matches(name))
    }

    // ── DiagFormat.stackOf ──────────────────────────────────────────────────

    @Test
    fun stackOfIncludesCauseChainAndIsOneLine() {
        val root = IllegalArgumentException("root\ncause")
        val wrap = RuntimeException("outer", root)
        val s = DiagFormat.stackOf(wrap)
        assertFalse(s.contains('\n'))
        assertTrue(s.contains("RuntimeException"))
        assertTrue(s.contains("outer"))
        assertTrue(s.contains("Caused by: "))
        assertTrue(s.contains("IllegalArgumentException"))
        assertTrue(s.contains("root\\ncause"))
    }

    @Test
    fun stackOfSurvivesASelfReferencingCause() {
        val a = RuntimeException("a")
        // Cause pointing back to itself must not loop forever.
        try {
            val field = Throwable::class.java.getDeclaredField("cause")
            field.isAccessible = true
            field.set(a, a)
        } catch (_: Throwable) {
            return  // JDK refused: nothing to prove
        }
        val s = DiagFormat.stackOf(a)
        assertTrue(s.contains("RuntimeException"))
    }

    // ── DiagFormat.filesToPrune ─────────────────────────────────────────────

    @Test
    fun filesToPruneKeepsNewestByName() {
        val files = (1..5).map { File("/tmp/diag-2026-11-0$it.log") }
        val toDelete = DiagFormat.filesToPrune(files, 3)
        assertEquals(listOf("diag-2026-11-01.log", "diag-2026-11-02.log"),
                     toDelete.map { it.name })
    }

    @Test
    fun filesToPruneNoopWhenAtOrBelowLimit() {
        val files = (1..3).map { File("/tmp/diag-2026-11-0$it.log") }
        assertTrue(DiagFormat.filesToPrune(files, 3).isEmpty())
        assertTrue(DiagFormat.filesToPrune(files, 5).isEmpty())
        assertTrue(DiagFormat.filesToPrune(emptyList(), 3).isEmpty())
    }

    @Test
    fun filesToPruneZeroKeepsNothingDeleted() {
        // Non-positive keepNewest is documented as a no-op (rather than deleting everything).
        val files = (1..3).map { File("/tmp/diag-2026-11-0$it.log") }
        assertTrue(DiagFormat.filesToPrune(files, 0).isEmpty())
    }

    // ── DiagFiles.append / rotation ─────────────────────────────────────────

    @Test
    fun appendWritesLinesAndRotatesPastMaxBytes() {
        val folder = tempFolder.newFolder("logs")
        val file = File(folder, "diag-2026-11-18.log")

        // Each call writes "line-" + 100 chars. maxBytes generous: nothing rotates.
        val big = "x".repeat(100)
        DiagFiles.append(file, "first-$big", 1000)
        DiagFiles.append(file, "second-$big", 1000)
        assertTrue(file.exists())
        assertEquals(2, file.readLines().size)
        assertFalse(File(folder, "diag-2026-11-18.log.1").exists())

        // Now force rotation: current length (~212) is already >= a tiny maxBytes.
        DiagFiles.append(file, "rotating", 100)
        val rotated = File(folder, "diag-2026-11-18.log.1")
        assertTrue("previous content should have been rotated to .1", rotated.exists())
        assertEquals(2, rotated.readLines().size)
        // Fresh file holds only the record that triggered the rotation.
        assertEquals(listOf("rotating"), file.readLines())
    }

    @Test
    fun appendToleratesAMissingParentAndNeverThrows() {
        val folder = File(tempFolder.root, "nested/deeper")
        val file = File(folder, "diag-2026-11-18.log")
        DiagFiles.append(file, "hello", 1000)
        assertTrue(file.exists())
        assertEquals(listOf("hello"), file.readLines())
    }

    // ── DiagFiles.combinedText ──────────────────────────────────────────────

    @Test
    fun combinedTextConcatenatesOldestFirstWithHeaderPerFile() {
        val folder = tempFolder.newFolder("combined")
        val a = File(folder, "diag-2026-11-17.log").apply { writeText("one\n") }
        val b = File(folder, "diag-2026-11-18.log").apply { writeText("two\n") }
        val text = DiagFiles.combinedText(listOf(a, b))
        val lines = text.lines()
        assertEquals("# diag-2026-11-17.log", lines[0])
        assertEquals("one", lines[1])
        assertEquals("# diag-2026-11-18.log", lines[2])
        assertEquals("two", lines[3])
    }

    @Test
    fun combinedTextSkipsMissingFilesSilently() {
        val folder = tempFolder.newFolder("combined2")
        val a = File(folder, "diag-2026-11-18.log").apply { writeText("present\n") }
        val missing = File(folder, "diag-does-not-exist.log")
        val text = DiagFiles.combinedText(listOf(missing, a))
        assertTrue(text.contains("# diag-2026-11-18.log"))
        assertFalse(text.contains("diag-does-not-exist"))
        assertTrue(text.contains("present"))
    }
}
