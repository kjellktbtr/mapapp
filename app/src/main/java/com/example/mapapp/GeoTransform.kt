package com.example.mapapp

import kotlin.math.*

data class CalibrationPoint(
    val pixelX:    Float,
    val pixelY:    Float,
    val latitude:  Double,
    val longitude: Double,
    val timestamp: Long = System.currentTimeMillis()
) : java.io.Serializable

/**
 * Converts between map-image pixels and GPS coordinates.
 *
 * Transform model:
 *   longitude = a·px + b·py + c
 *   latitude  = d·px + e·py + f
 *
 * 2 points  → similarity (rotation + Y-axis reflection) fit.
 *   Reflection is required because pixel-Y goes DOWN while latitude goes UP.
 *   Correct form:  e = -a,  d = b
 *
 * 3+ points → full affine least-squares over all points.
 */
class GeoTransform(val points: List<CalibrationPoint>) {

    private var a = 0.0; private var b = 0.0; private var c = 0.0
    private var d = 0.0; private var e = 0.0; private var f = 0.0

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

    fun gpsToPixel(lat: Double, lon: Double): Pair<Float, Float> {
        val det = a * e - b * d
        if (det == 0.0) return Pair(0f, 0f)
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
        val dpx  = (p2.pixelX - p1.pixelX).toDouble()
        val dpy  = (p2.pixelY - p1.pixelY).toDouble()
        val dlon = p2.longitude - p1.longitude
        val dlat = p2.latitude  - p1.latitude
        val denom = dpx * dpx + dpy * dpy
        a = (dpx * dlon - dpy * dlat) / denom
        b = (dpx * dlat + dpy * dlon) / denom
        e = -a; d = b
        c = p1.longitude - a * p1.pixelX - b * p1.pixelY
        f = p1.latitude  - d * p1.pixelX - e * p1.pixelY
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
        a = solLon[0]; b = solLon[1]; c = solLon[2]
        d = solLat[0]; e = solLat[1]; f = solLat[2]
    }

    private fun gaussianElimination(M: Array<DoubleArray>, rhs: DoubleArray): DoubleArray {
        val n = rhs.size; val r = rhs.clone()
        for (col in 0 until n) {
            var maxRow = col
            for (row in col+1 until n)
                if (abs(M[row][col]) > abs(M[maxRow][col])) maxRow = row
            M[col] = M[maxRow].also { M[maxRow] = M[col] }
            r[col] = r[maxRow].also { r[maxRow] = r[col] }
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
