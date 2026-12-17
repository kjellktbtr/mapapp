package com.example.mapapp

import kotlin.math.roundToInt

/** What the fix quality filter decided about one GPS fix. */
enum class FixVerdict {
    /** Good enough to store as a track point. */
    ACCEPT,
    /** Rejected: the reported accuracy is worse than [FixFilter.MAX_ACCURACY_M]. */
    REJECT_ACCURACY,
    /** Rejected: the implied speed since the last accepted fix exceeds [FixFilter.MAX_SPEED_MS]. */
    REJECT_SPEED
}

/**
 * The recording quality filter, as pure logic — no `android.location.Location`, so it runs in
 * a plain JVM unit test ([FixFilterTest]) and the thresholds are testable at their boundaries.
 *
 * Rules, in order (matching what the service always did):
 *  1. accuracy worse than [MAX_ACCURACY_M] → [FixVerdict.REJECT_ACCURACY];
 *  2. with a previous accepted fix and a positive time delta, an implied speed above
 *     [MAX_SPEED_MS] → [FixVerdict.REJECT_SPEED];
 *  3. otherwise → [FixVerdict.ACCEPT].
 *
 * Order matters: an inaccurate fix is reported as rejected for accuracy even if it also jumps.
 */
object FixFilter {
    /** Relaxed thresholds for better indoor/weak signal recording. */
    const val MAX_ACCURACY_M = 100f
    const val MAX_SPEED_MS   = 10.0

    fun verdict(
        accuracyMeters: Float,
        dtSeconds: Double,
        distanceMeters: Double,
        hasPrevious: Boolean
    ): FixVerdict {
        if (accuracyMeters > MAX_ACCURACY_M) return FixVerdict.REJECT_ACCURACY
        if (hasPrevious && dtSeconds > 0) {
            if (distanceMeters / dtSeconds > MAX_SPEED_MS) return FixVerdict.REJECT_SPEED
        }
        return FixVerdict.ACCEPT
    }
}

/**
 * Counters for one recording, summarised into ONE log line when it stops.
 *
 * The log is deliberately written per EVENT, not per fix: this is how the per-fix filter
 * behaviour reaches the diagnostics file without a record a second.
 */
class RecordingStats {
    var accepted         = 0
    var rejectedAccuracy = 0
    var rejectedSpeed    = 0
    private var accuracySum = 0.0
    private var accuracyCount = 0
    var minAccuracy      = Float.MAX_VALUE
    var maxAccuracy      = Float.MIN_VALUE
    var startedAtMs      = 0L
    var stoppedAtMs      = 0L

    /**
     * Feeds one fix into the counters. The accuracy figures (mean/min/max) cover EVERY fix
     * noted while the gate was open — including the rejected ones, because the distribution of
     * what was thrown away is exactly what tells you whether MAX_ACCURACY_M is tuned right.
     */
    fun note(v: FixVerdict, accuracy: Float, nowMs: Long) {
        if (startedAtMs == 0L) startedAtMs = nowMs
        stoppedAtMs = nowMs
        if (!accuracy.isNaN() && accuracy >= 0f) {
            accuracySum += accuracy
            accuracyCount++
            if (accuracy < minAccuracy) minAccuracy = accuracy
            if (accuracy > maxAccuracy) maxAccuracy = accuracy
        }
        when (v) {
            FixVerdict.ACCEPT         -> accepted++
            FixVerdict.REJECT_ACCURACY -> rejectedAccuracy++
            FixVerdict.REJECT_SPEED    -> rejectedSpeed++
        }
    }

    /** `4.0m`, or `n/a` (no unit) when no accuracy figure was ever noted. */
    private fun fmtMetres(v: Float): String =
        if (v.isNaN() || v == Float.MAX_VALUE || v == Float.MIN_VALUE) "n/a"
        else String.format(java.util.Locale.US, "%.1fm", v)

    /**
     * One tab-free line, fixed field order:
     * `session=… points=… accepted=… rej_acc=… rej_speed=… mean_acc=…m min_acc=…m max_acc=…m duration=…s`
     */
    fun summary(sessionId: String?, pointCount: Int): String {
        val mean = if (accuracyCount > 0) (accuracySum / accuracyCount).toFloat() else Float.NaN
        val durSec = if (stoppedAtMs > startedAtMs) (stoppedAtMs - startedAtMs) / 1000.0 else 0.0
        return "session=${sessionId ?: "none"} points=$pointCount accepted=$accepted " +
               "rej_acc=$rejectedAccuracy rej_speed=$rejectedSpeed " +
               "mean_acc=${fmtMetres(mean)} min_acc=${fmtMetres(minAccuracy)} max_acc=${fmtMetres(maxAccuracy)} " +
               "duration=${String.format(java.util.Locale.US, "%.1f", durSec)}s"
    }
}
