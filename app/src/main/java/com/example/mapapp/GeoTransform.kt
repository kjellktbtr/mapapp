package com.example.mapapp

import kotlin.math.*

data class CalibrationPoint(
    val pixelX:    Float,
    val pixelY:    Float,
    val latitude:  Double,
    val longitude: Double,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * Converts between map-image pixels and GPS coordinates.
 *
 * Transform model:
 *   longitude = a·px + b·py + c
 *   latitude  = d·px + e·py + f
 *
 * 2 points  → similarity (rotation + Y-axis reflection) fit, computed in a
 *   local metric frame, NOT in degrees.
 *
 *   Why a metric frame: a pixel step of 1 is worth the same number of metres in
 *   every direction on the photo, but one degree of longitude only covers
 *   `111320 * cos(latitude)` metres while one degree of latitude covers 111320 m.
 *   Fitting the rotation/scale directly on (lat, lon) therefore mixes two
 *   different length units and is only correct at the equator, where
 *   cos(lat) == 1.  At 60° the naive fit "e = -a, d = b" is wrong by hundreds of
 *   metres a few hundred pixels off the calibration line.
 *
 *   Correct approach (see fitSimilarity): convert the pixel delta and the
 *   lat/lon delta into metres east/north using
 *   `k = cos(lat0)`, `lat0 = (lat1 + lat2) / 2`, rotate/scale there, then
 *   convert the metric coefficients back into degrees per pixel.  This still
 *   passes exactly through both calibration points, and it degenerates to
 *   `e = -a, d = b` at the equator.
 *
 * 3+ points → full affine least-squares over all points.
 */
class GeoTransform(val points: List<CalibrationPoint>) {

    private var a = 0.0; private var b = 0.0; private var c = 0.0
    private var d = 0.0; private var e = 0.0; private var f = 0.0

    /**
     * True when the calibration data could not support the requested fit and a
     * fallback was used instead:
     *
     *  - 3+ (nearly) collinear points → the affine least-squares system is
     *    singular, so a 2-point similarity fit over the first two points is used;
     *  - [gpsToPixel] hit a singular transform, which returns `(0, 0)`.
     *
     * This flag is the signal callers should show a warning for; the numeric
     * output stays finite and plausible rather than NaN/Infinity.
     */
    var degenerate: Boolean = false
        private set

    /** RMS fit error across all calibration points (metres). */
    var residualMeters: Double = 0.0
        private set

    /**
     * Per-point fit error in metres, same order as [points].
     *
     * This tells you how well each individual calibration point agrees with
     * the transform fitted from all points combined.  A bad point (wrongly
     * tapped, or recorded with poor GPS accuracy) will show a much higher
     * error than the others and is the right candidate to delete.
     *
     * Note: with exactly 2 points the similarity fit passes through both
     * points exactly, so both residuals are 0.  Meaningful errors only appear
     * with 3 or more points (affine LS), where any misfit shows up.
     */
    var perPointResiduals: List<Double> = emptyList()
        private set

    companion object {
        const val MIN_POINTS = 2

        /** Metres per degree of latitude (and per degree of longitude at the equator). */
        private const val METRES_PER_DEGREE = 111_320.0

        /**
         * Relative pivot threshold below which the least-squares system is treated as
         * singular (collinear calibration taps).  See [gaussianElimination].
         */
        private const val SINGULAR_PIVOT = 1e-12
    }

    init {
        require(points.size >= MIN_POINTS) { "Need at least $MIN_POINTS calibration points" }
        if (points.size == 2) fitSimilarity() else fitAffineLeastSquares()
        computeResidual()
    }

    // ── Coordinate conversion ─────────────────────────────────────────────────

    fun pixelToGps(px: Float, py: Float): Pair<Double, Double> =
        Pair(d * px + e * py + f,   // latitude
             a * px + b * py + c)   // longitude

    /**
     * Inverse of [pixelToGps].
     *
     * Returns `(0, 0)` when the transform is singular, and sets [degenerate]:
     * a zero result is not a position, it is the documented "no answer" value.
     */
    fun gpsToPixel(lat: Double, lon: Double): Pair<Float, Float> {
        val det = a * e - b * d
        if (det == 0.0) {
            degenerate = true
            return Pair(0f, 0f)
        }
        val dx = lon - c; val dy = lat - f
        return Pair((( e * dx - b * dy) / det).toFloat(),
                    ((-d * dx + a * dy) / det).toFloat())
    }

    /**
     * Returns the approximate ground distance (metres) represented by one
     * bitmap pixel at the given latitude.
     */
    fun metersPerPixel(lat: Double): Double {
        val m      = 111_320.0
        val cosLat = cos(Math.toRadians(lat))
        val mppX   = sqrt((a * cosLat * m).pow(2) + (d * m).pow(2))
        val mppY   = sqrt((b * cosLat * m).pow(2) + (e * m).pow(2))
        return (mppX + mppY) / 2.0
    }

    // ── 2-point similarity fit ────────────────────────────────────────────────
    private fun fitSimilarity() {
        val p1 = points[0]; val p2 = points[1]
        val x1 = p1.pixelX.toDouble(); val y1 = p1.pixelY.toDouble()

        // Fit in metres (east/north) so that a pixel step means the same distance in
        // every direction; degrees are only used again at the very end.
        val lat0 = (p1.latitude + p2.latitude) / 2.0
        val k    = cos(Math.toRadians(lat0))          // metres per degree of longitude / M
        val dpx  = (p2.pixelX - p1.pixelX).toDouble()
        val dpy  = (p2.pixelY - p1.pixelY).toDouble()
        val dX   = (p2.longitude - p1.longitude) * METRES_PER_DEGREE * k   // metres east
        val dY   = (p2.latitude  - p1.latitude)  * METRES_PER_DEGREE       // metres north
        val den  = dpx * dpx + dpy * dpy

        if (den <= 0.0) {
            // Both calibration taps landed on the same pixel: nothing to fit.  Report a
            // "no scale" transform instead of dividing by zero (would give NaN/Infinity).
            degenerate = true
            a = 0.0; b = 0.0; c = p1.longitude
            d = 0.0; e = 0.0; f = p1.latitude
            return
        }

        val alpha = (dX * dpx - dY * dpy) / den   // scale term along the pixel direction
        val beta  = (dY * dpx + dX * dpy) / den   // rotation term

        // Back to degrees per pixel: longitude needs the cos(lat0) factor, latitude not.
        a = alpha / (METRES_PER_DEGREE * k)
        b = beta  / (METRES_PER_DEGREE * k)
        d = beta  /  METRES_PER_DEGREE
        e = -alpha / METRES_PER_DEGREE
        c = p1.longitude - a * x1 - b * y1
        f = p1.latitude  - d * x1 - e * y1
    }

    // ── N-point affine least-squares ──────────────────────────────────────────
    private fun fitAffineLeastSquares() {
        var sumPx2 = 0.0; var sumPy2 = 0.0; var sumPxPy = 0.0
        var sumPx  = 0.0; var sumPy  = 0.0
        val n = points.size.toDouble()
        var sumPxLon = 0.0; var sumPyLon = 0.0; var sumLon = 0.0
        var sumPxLat = 0.0; var sumPyLat = 0.0; var sumLat = 0.0
        for (p in points) {
            val px = p.pixelX.toDouble(); val py = p.pixelY.toDouble()
            sumPx2 += px*px; sumPy2 += py*py; sumPxPy += px*py
            sumPx  += px;    sumPy  += py
            sumPxLon += px*p.longitude; sumPyLon += py*p.longitude; sumLon += p.longitude
            sumPxLat += px*p.latitude;  sumPyLat += py*p.latitude;  sumLat += p.latitude
        }
        val ATA = arrayOf(
            doubleArrayOf(sumPx2, sumPxPy, sumPx),
            doubleArrayOf(sumPxPy, sumPy2, sumPy),
            doubleArrayOf(sumPx,  sumPy,   n    )
        )
        val solLon = gaussianElimination(ATA.map{it.clone()}.toTypedArray(),
            doubleArrayOf(sumPxLon, sumPyLon, sumLon))
        val solLat = gaussianElimination(ATA.map{it.clone()}.toTypedArray(),
            doubleArrayOf(sumPxLat, sumPyLat, sumLat))

        if (solLon == null || solLat == null) {
            // Singular system: the calibration taps carry no information in at least one
            // direction (e.g. all three points on one line).  Solving it would produce
            // NaN/Infinity or wild coefficients, so fall back to the 2-point similarity fit
            // over the first two points, which is well defined unless they coincide too.
            // (No android.util.Log here on purpose: this class stays plain-JVM so it can be
            // unit tested without Robolectric.  Callers read the `degenerate` flag instead.)
            degenerate = true
            fitSimilarity()
            return
        }

        a = solLon[0]; b = solLon[1]; c = solLon[2]
        d = solLat[0]; e = solLat[1]; f = solLat[2]
    }

    /**
     * Solves `M x = rhs` by Gaussian elimination with partial pivoting.
     *
     * Returns `null` when the system is (numerically) singular instead of dividing by a
     * near-zero pivot, which would hand back NaN/Infinity or absurd coefficients.  The
     * caller then reports [degenerate] and falls back to the 2-point similarity fit.
     *
     * The pivot test is relative to the largest entry of the matrix: the normal-equations
     * matrix entries scale with the square of the pixel coordinates, so an absolute
     * threshold alone would call a perfectly good fit singular for small images and miss a
     * badly conditioned one for large images.
     */
    private fun gaussianElimination(M: Array<DoubleArray>, rhs: DoubleArray): DoubleArray? {
        val n = rhs.size; val r = rhs.clone()

        var maxAbs = 0.0
        for (row in 0 until n) for (col in 0 until n) maxAbs = max(maxAbs, abs(M[row][col]))
        val pivotFloor = SINGULAR_PIVOT * max(1.0, maxAbs)

        for (col in 0 until n) {
            var maxRow = col
            for (row in col+1 until n)
                if (abs(M[row][col]) > abs(M[maxRow][col])) maxRow = row
            M[col] = M[maxRow].also { M[maxRow] = M[col] }
            r[col] = r[maxRow].also { r[maxRow] = r[col] }

            if (abs(M[col][col]) < pivotFloor) return null      // singular — do not divide

            for (row in col+1 until n) {
                val fac = M[row][col] / M[col][col]
                r[row] -= fac * r[col]
                for (k in col until n) M[row][k] -= fac * M[col][k]
            }
        }
        val x = DoubleArray(n)
        for (i in n-1 downTo 0) {
            x[i] = r[i]
            for (j in i+1 until n) x[i] -= M[i][j] * x[j]
            if (abs(M[i][i]) < pivotFloor) return null
            x[i] /= M[i][i]
        }
        return x
    }

    private fun computeResidual() {
        if (points.isEmpty()) return
        val m      = 111_320.0
        val avgLat = points.map { it.latitude }.average()
        val cosLat = cos(Math.toRadians(avgLat))

        val errors = points.map { p ->
            val (predLat, predLon) = pixelToGps(p.pixelX, p.pixelY)
            val dLat = (predLat - p.latitude)  * m
            val dLon = (predLon - p.longitude) * m * cosLat
            sqrt(dLat*dLat + dLon*dLon)          // metres for this point
        }

        perPointResiduals = errors
        residualMeters    = sqrt(errors.sumOf { it * it } / errors.size)
    }
}
