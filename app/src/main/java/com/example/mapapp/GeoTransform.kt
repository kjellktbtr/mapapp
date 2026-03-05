package com.example.mapapp

import kotlin.math.sqrt

/**
 * One calibration point: a pixel on the map image paired with a real GPS location.
 * Implements Serializable so it can be stored in JSON and passed between Activities.
 */
data class CalibrationPoint(
    val pixelX: Float,
    val pixelY: Float,
    val latitude: Double,
    val longitude: Double
) : java.io.Serializable

// ──────────────────────────────────────────────────────────────────────────────
//  GeoTransform
//  Converts between map-image pixels and real-world GPS coordinates.
//
//  HOW THE MATH WORKS
//  ──────────────────
//  We model the map as an "affine transform":
//
//     longitude = a·px + b·py + c
//     latitude  = d·px + e·py + f
//
//  Six unknowns (a,b,c,d,e,f).  With exactly 2 points we use a restricted
//  "similarity" form (rotation + uniform scale + translation) — analytically
//  exact.  With 3 or more points we solve the full affine system using ordinary
//  least squares, minimising the total GPS error across ALL points at once.
//
//  Least squares in one line:  solve  (AᵀA) x = Aᵀb  via Gaussian elimination.
// ──────────────────────────────────────────────────────────────────────────────
class GeoTransform(val points: List<CalibrationPoint>) {

    // The six affine coefficients (computed in init)
    private var a = 0.0; private var b = 0.0; private var c = 0.0  // longitude row
    private var d = 0.0; private var e = 0.0; private var f = 0.0  // latitude  row

    /** Average GPS error in metres across all calibration points. */
    var residualMeters: Double = 0.0
        private set

    companion object {
        const val MIN_POINTS = 2
    }

    init {
        require(points.size >= MIN_POINTS) { "Need at least $MIN_POINTS calibration points" }
        if (points.size == 2) fitSimilarity() else fitAffineLeastSquares()
        computeResidual()
    }

    // ── Public API ──────────────────────────────────────────────────────────

    /** Map-image pixel → GPS.  Returns (latitude, longitude). */
    fun pixelToGps(px: Float, py: Float): Pair<Double, Double> {
        val lon = a * px + b * py + c
        val lat = d * px + e * py + f
        return Pair(lat, lon)
    }

    /** GPS → map-image pixel.  Returns (pixelX, pixelY). */
    fun gpsToPixel(lat: Double, lon: Double): Pair<Float, Float> {
        val det = a * e - b * d
        if (det == 0.0) return Pair(0f, 0f)
        val dx = lon - c
        val dy = lat - f
        val px = ( e * dx - b * dy) / det
        val py = (-d * dx + a * dy) / det
        return Pair(px.toFloat(), py.toFloat())
    }

    // ── 2-point exact similarity fit ────────────────────────────────────────

    private fun fitSimilarity() {
        val p1 = points[0]; val p2 = points[1]
        val dpx = (p2.pixelX - p1.pixelX).toDouble()
        val dpy = (p2.pixelY - p1.pixelY).toDouble()
        val dlon = p2.longitude - p1.longitude
        val dlat = p2.latitude  - p1.latitude
        val denom = dpx * dpx + dpy * dpy
        a = (dpx * dlon + dpy * dlat) / denom
        b = -(dpx * dlat - dpy * dlon) / denom
        e = a; d = -b
        c = p1.longitude - a * p1.pixelX - b * p1.pixelY
        f = p1.latitude  - d * p1.pixelX - e * p1.pixelY
    }

    // ── N-point affine least squares ────────────────────────────────────────

    private fun fitAffineLeastSquares() {
        var sumPx2 = 0.0; var sumPy2 = 0.0; var sumPxPy = 0.0
        var sumPx  = 0.0; var sumPy  = 0.0
        val n = points.size.toDouble()
        var sumPxLon = 0.0; var sumPyLon = 0.0; var sumLon = 0.0
        var sumPxLat = 0.0; var sumPyLat = 0.0; var sumLat = 0.0

        for (p in points) {
            val px = p.pixelX.toDouble(); val py = p.pixelY.toDouble()
            sumPx2  += px * px;  sumPy2  += py * py;  sumPxPy += px * py
            sumPx   += px;       sumPy   += py
            sumPxLon += px * p.longitude; sumPyLon += py * p.longitude; sumLon += p.longitude
            sumPxLat += px * p.latitude;  sumPyLat += py * p.latitude;  sumLat += p.latitude
        }

        val ATA = arrayOf(
            doubleArrayOf(sumPx2, sumPxPy, sumPx),
            doubleArrayOf(sumPxPy, sumPy2, sumPy),
            doubleArrayOf(sumPx,  sumPy,   n    )
        )
        val solLon = gaussianElimination(ATA.map { it.clone() }.toTypedArray(), doubleArrayOf(sumPxLon, sumPyLon, sumLon))
        val solLat = gaussianElimination(ATA.map { it.clone() }.toTypedArray(), doubleArrayOf(sumPxLat, sumPyLat, sumLat))
        a = solLon[0]; b = solLon[1]; c = solLon[2]
        d = solLat[0]; e = solLat[1]; f = solLat[2]
    }

    private fun gaussianElimination(M: Array<DoubleArray>, rhs: DoubleArray): DoubleArray {
        val n = rhs.size
        val r = rhs.clone()
        for (col in 0 until n) {
            var maxRow = col
            for (row in col + 1 until n) {
                if (kotlin.math.abs(M[row][col]) > kotlin.math.abs(M[maxRow][col])) maxRow = row
            }
            M[col] = M[maxRow].also { M[maxRow] = M[col] }
            r[col] = r[maxRow].also { r[maxRow] = r[col] }
            for (row in col + 1 until n) {
                val factor = M[row][col] / M[col][col]
                r[row] -= factor * r[col]
                for (k in col until n) M[row][k] -= factor * M[col][k]
            }
        }
        val x = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            x[i] = r[i]
            for (j in i + 1 until n) x[i] -= M[i][j] * x[j]
            x[i] /= M[i][i]
        }
        return x
    }

    private fun computeResidual() {
        if (points.isEmpty()) return
        var sumSq = 0.0
        val metersPerDegLat = 111_320.0
        val avgLat = points.map { it.latitude }.average()
        val metersPerDegLon = metersPerDegLat * kotlin.math.cos(Math.toRadians(avgLat))
        for (p in points) {
            val (predLat, predLon) = pixelToGps(p.pixelX, p.pixelY)
            val dLat = (predLat - p.latitude) * metersPerDegLat
            val dLon = (predLon - p.longitude) * metersPerDegLon
            sumSq += dLat * dLat + dLon * dLon
        }
        residualMeters = sqrt(sumSq / points.size)
    }
}
