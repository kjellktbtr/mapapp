package com.example.mapapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the recording quality filter ([FixFilter]) and the per-recording summary
 * counters ([RecordingStats]). No Android classes: the filter was extracted to be testable
 * at its boundaries.
 */
class FixFilterTest {

    private fun v(acc: Float, dt: Double = 1.0, dist: Double = 1.0, prev: Boolean = true) =
        FixFilter.verdict(acc, dt, dist, prev)

    @Test
    fun accuracyAtExactlyTheMaximumIsAccepted() {
        assertEquals(FixVerdict.ACCEPT, v(100f))
        assertEquals(FixVerdict.ACCEPT, v(99.9f))
    }

    @Test
    fun accuracyJustAboveTheMaximumIsRejected() {
        assertEquals(FixVerdict.REJECT_ACCURACY, v(100.1f))
        assertEquals(FixVerdict.REJECT_ACCURACY, v(500f))
    }

    @Test
    fun speedAtExactlyTheMaximumIsAccepted() {
        // 10 m in 1 s = 10 m/s = MAX_SPEED_MS → accepted (strictly greater is rejected).
        assertEquals(FixVerdict.ACCEPT, v(5f, dt = 1.0, dist = 10.0))
    }

    @Test
    fun speedJustAboveTheMaximumIsRejected() {
        assertEquals(FixVerdict.REJECT_SPEED, v(5f, dt = 1.0, dist = 10.01))
        assertEquals(FixVerdict.REJECT_SPEED, v(5f, dt = 1.0, dist = 100.0))
    }

    @Test
    fun firstFixWithNoPreviousIsAcceptedRegardlessOfDistance() {
        assertEquals(FixVerdict.ACCEPT, v(5f, dt = 1.0, dist = 9999.0, prev = false))
    }

    @Test
    fun zeroOrNegativeTimeDeltaSkipsTheSpeedCheck() {
        assertEquals(FixVerdict.ACCEPT, v(5f, dt = 0.0, dist = 500.0))
        assertEquals(FixVerdict.ACCEPT, v(5f, dt = -1.0, dist = 500.0))
    }

    @Test
    fun accuracyIsCheckedBeforeSpeed() {
        // A fix that is both inaccurate and a speed spike is attributed to accuracy.
        assertEquals(FixVerdict.REJECT_ACCURACY, v(150f, dt = 1.0, dist = 500.0))
    }

    // ── RecordingStats ──────────────────────────────────────────────────────

    @Test
    fun statsSummaryHasTheDocumentedFieldOrderAndCounts() {
        val stats = RecordingStats()
        // Scripted: 3 accepted, 1 rejected for accuracy, 2 rejected for speed.
        stats.note(FixVerdict.ACCEPT, 4f, 1000L)
        stats.note(FixVerdict.ACCEPT, 6f, 2000L)
        stats.note(FixVerdict.ACCEPT, 8f, 3000L)
        stats.note(FixVerdict.REJECT_ACCURACY, 150f, 4000L)
        stats.note(FixVerdict.REJECT_SPEED, 5f, 5000L)
        stats.note(FixVerdict.REJECT_SPEED, 5f, 6000L)

        val s = stats.summary("abc123", 3)
        assertTrue("was: $s", s.startsWith("session=abc123 points=3 accepted=3 rej_acc=1 rej_speed=2 "))
        // Accuracy stats cover ALL six noted fixes (4+6+8+150+5+5 = 178 / 6 = 29.7 m),
        // including the rejected ones — the rejected distribution tunes the filter.
        assertTrue("was: $s", s.contains("mean_acc=29.7m"))
        assertTrue("was: $s", s.contains("min_acc=4.0m"))
        assertTrue("was: $s", s.contains("max_acc=150.0m"))
        assertTrue("was: $s", s.contains("duration=5.0s"))
    }

    @Test
    fun statsSummaryWithNoFixesIsWellFormed() {
        val s = RecordingStats().summary(null, 0)
        assertEquals("session=none points=0 accepted=0 rej_acc=0 rej_speed=0 " +
                     "mean_acc=n/a min_acc=n/a max_acc=n/a duration=0.0s", s)
    }

    @Test
    fun statsSummaryIsTabFreeOneLine() {
        val stats = RecordingStats()
        stats.note(FixVerdict.ACCEPT, 10f, 1000L)
        val s = stats.summary("id", 1)
        assertTrue(!s.contains('\t') && !s.contains('\n'))
    }
}
