package com.example.mapapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * JVM unit tests for [GeoTransform].
 *
 * Every expectation in this file comes from an *explicit synthetic ground truth*, never from
 * [GeoTransform]'s own output: a map photo is modelled as a uniformly scaled, optionally rotated
 * plane, and pixel -> (lat, lon) is derived with the standard equirectangular approximation
 *
 *     east  = M * cos(lat0) * (lon - lon0)
 *     north = M *             (lat - lat0)          M = 111_320.0
 *
 * so a distance of `metresPerPixel * d` pixels on the photo corresponds to the same ground
 * distance in metres.  A correct transform must reproduce the model; a transform that mixes
 * degrees of latitude and degrees of longitude (as the pre-fix 2-point similarity fit does)
 * only reproduces it at the equator, where `cos(lat0) == 1`.
 *
 * All tests are deterministic: no wall clock, no network, no randomness.
 */
class GeoTransformTest {

    /**
     * Synthetic ground truth: an equirectangular map at [referenceLat]/[referenceLon] with a
     * uniform ground scale of [metresPerPixel] and an optional in-plane rotation.
     *
     * Pixel axes: +x is to the right, +y is *down* the photo (hence "north" uses `-dv`), which is
     * exactly the reflection the production fit has to model.
     */
    private class SyntheticMap(
        val referenceLat: Double,
        val referenceLon: Double,
        val metresPerPixel: Double,
        val rotationDegrees: Double = 0.0,
        val originPixelX: Double = 1000.0,
        val originPixelY: Double = 1000.0
    ) {
        private val k = cos(Math.toRadians(referenceLat))
        private val theta = Math.toRadians(rotationDegrees)

        fun latitudeAt(px: Double, py: Double): Double {
            val du = px - originPixelX
            val dv = py - originPixelY
            val north = metresPerPixel * (du * sin(theta) - dv * cos(theta))
            return referenceLat + north / M
        }

        fun longitudeAt(px: Double, py: Double): Double {
            val du = px - originPixelX
            val dv = py - originPixelY
            val east = metresPerPixel * (du * cos(theta) + dv * sin(theta))
            return referenceLon + east / (M * k)
        }

        fun pointAt(px: Double, py: Double, timestamp: Long = 0L) = CalibrationPoint(
            px.toFloat(), py.toFloat(), latitudeAt(px, py), longitudeAt(px, py), timestamp
        )

        /** Ground distance (metres) between the transform's answer and the model at (px, py). */
        fun errorMeters(transform: GeoTransform, px: Double, py: Double): Double {
            val (lat, lon) = transform.pixelToGps(px.toFloat(), py.toFloat())
            val dNorth = (lat - latitudeAt(px, py)) * M
            val dEast = (lon - longitudeAt(px, py)) * M * k
            return hypot(dNorth, dEast)
        }
    }

    // ── 1. The fit must pass through its own two calibration points ─────────────────────────

    @Test
    fun twoPointFitPassesThroughBothPoints() {
        val map = SyntheticMap(referenceLat = 60.0, referenceLon = 10.0, metresPerPixel = 2.0)
        val transform = GeoTransform(
            listOf(map.pointAt(1000.0, 1000.0), map.pointAt(1800.0, 1400.0))
        )

        assertEquals("one residual per calibration point", 2, transform.perPointResiduals.size)
        transform.perPointResiduals.forEachIndexed { index, residual ->
            assertTrue(
                String.format(Locale.US, "point %d residual %.9f m must be <= 1e-6 m", index, residual),
                residual <= 1e-6
            )
        }
        assertTrue(
            String.format(Locale.US, "RMS residual %.9f m must be <= 1e-6 m", transform.residualMeters),
            transform.residualMeters <= 1e-6
        )
    }

    // ── 2. The equator is the case the pre-fix code got right: keep it green ────────────────

    @Test
    fun twoPointFitIsExactAtEquator() {
        // cos(0) == 1, so degree-space and metre-space agree and a degree-space similarity fit
        // is mathematically exact here.  This test must stay green before and after the fix.
        val map = SyntheticMap(
            referenceLat = 0.0, referenceLon = 10.0, metresPerPixel = 2.0, rotationDegrees = 15.0
        )
        val transform = GeoTransform(
            listOf(map.pointAt(300.0, 700.0), map.pointAt(1900.0, 1500.0))
        )

        for ((px, py) in listOf(300.0 to 1500.0, 1900.0 to 700.0, 1100.0 to 1100.0)) {
            val error = map.errorMeters(transform, px, py)
            assertTrue(
                String.format(
                    Locale.US, "equator probe (%.0f,%.0f) is %.6f m off, limit 1e-3 m", px, py, error
                ),
                error <= 1e-3
            )
        }
    }

    // ── 3. THE regression test: 2-point calibration off the calibration line ────────────────

    @Test
    fun twoPointFitIsAccurateOffAxisAtLat60() {
        // Default path for a new user in Norway: two taps on a 2 m/px map at latitude 60.
        // The probes are ~400 px perpendicular to the calibration line, where the pre-fix
        // "e = -a, d = b" similarity is wrong by hundreds of metres (plan: up to ~1.5 km).
        val map = SyntheticMap(referenceLat = 60.0, referenceLon = 10.0, metresPerPixel = 2.0)
        val transform = GeoTransform(
            listOf(map.pointAt(1000.0, 1000.0), map.pointAt(1800.0, 1400.0))
        )

        for ((px, py) in listOf(1000.0 to 1400.0, 1800.0 to 1000.0)) {
            val error = map.errorMeters(transform, px, py)
            assertTrue(
                String.format(
                    Locale.US,
                    "off-axis probe (%.0f,%.0f) is %.1f m from ground truth at lat 60 / 2 m-per-px, limit 5.0 m",
                    px, py, error
                ),
                error < 5.0
            )
        }
    }

    // ── 4. 3+ points: the affine least-squares path must recover an exact affine ────────────

    @Test
    fun threePointAffineReproducesExactAffine() {
        // An exact affine truth in degree space (no equirectangular approximation involved),
        // roughly a 2 m/px map at lat 60 with a small rotation.
        val latAt = { px: Double, py: Double -> 60.0 + LAT_PER_PX * px + LAT_PER_PY * py }
        val lonAt = { px: Double, py: Double -> 10.0 + LON_PER_PX * px + LON_PER_PY * py }

        val calibration = listOf(
            1000.0 to 1000.0,
            1800.0 to 1400.0,
            1400.0 to 2000.0
        ).map { (px, py) ->
            CalibrationPoint(px.toFloat(), py.toFloat(), latAt(px, py), lonAt(px, py), 0L)
        }
        val transform = GeoTransform(calibration)

        val cosLat = cos(Math.toRadians(60.0))
        for ((px, py) in listOf(1200.0 to 1300.0, 1600.0 to 1700.0, 900.0 to 2100.0, 2500.0 to 900.0)) {
            val (lat, lon) = transform.pixelToGps(px.toFloat(), py.toFloat())
            val error = hypot((lat - latAt(px, py)) * M, (lon - lonAt(px, py)) * M * cosLat)
            assertTrue(
                String.format(
                    Locale.US, "affine probe (%.0f,%.0f) is %.6f m off, limit 0.01 m", px, py, error
                ),
                error < 0.01
            )
        }
    }

    // ── 5. Degenerate calibration must not silently produce nonsense ────────────────────────

    @Test
    fun collinearPointsDoNotProduceNaN() {
        // Three taps along one line carry no information about the direction perpendicular to
        // that line: the 3-point least-squares system is singular.  Doubles do not throw, so the
        // failure mode is a garbage (or NaN/Inf) transform that draws everything off-map while
        // the reported residual stays ~0.  Desired behaviour: usable coefficients (finite, sane
        // values, or a documented fallback to the 2-point fit), never NaN/Inf.
        val map = SyntheticMap(referenceLat = 60.0, referenceLon = 10.0, metresPerPixel = 2.0)
        val transform = GeoTransform(
            listOf(
                map.pointAt(1000.0, 1000.0),
                map.pointAt(1500.0, 1200.0),
                map.pointAt(2000.0, 1400.0)
            )
        )

        // (a) No NaN / infinity may reach the caller.
        for ((px, py) in listOf(1000.0 to 1000.0, 1500.0 to 1200.0, 1100.0 to 1000.0, 0.0 to 0.0)) {
            val (lat, lon) = transform.pixelToGps(px.toFloat(), py.toFloat())
            assertTrue(
                "pixelToGps(" + px + "," + py + ") latitude must be finite and in range, was " + lat,
                lat.isFinite() && abs(lat) <= 90.0
            )
            assertTrue(
                "pixelToGps(" + px + "," + py + ") longitude must be finite and in range, was " + lon,
                lon.isFinite() && abs(lon) <= 180.0
            )
        }

        // (b) Points on the calibration line are still reproduced.
        for ((px, py) in listOf(1000.0 to 1000.0, 1500.0 to 1200.0, 2000.0 to 1400.0)) {
            val error = map.errorMeters(transform, px, py)
            assertTrue(
                String.format(
                    Locale.US, "on-line probe (%.0f,%.0f) is %.3f m off, limit 1.0 m", px, py, error
                ),
                error < 1.0
            )
        }

        // (c) The scale along the line must stay near the true 2 m/px: 100 px along +x covers
        //     200 m of ground.  A singular fit destroys this badly (measured: ~46 000 m).
        val (latA, lonA) = transform.pixelToGps(1000f, 1000f)
        val (latB, lonB) = transform.pixelToGps(1100f, 1000f)
        val scale = hypot((latB - latA) * M, (lonB - lonA) * M * cos(Math.toRadians(60.0)))
        assertTrue(
            String.format(
                Locale.US, "100 px along +x spans %.1f m of ground, expected 200 m (+-25%%)", scale
            ),
            scale in 150.0..250.0
        )
    }

    // ── 6. gpsToPixel must invert pixelToGps ────────────────────────────────────────────────

    @Test
    fun pixelToGpsRoundTripsThroughGpsToPixel() {
        val map = SyntheticMap(
            referenceLat = 60.0, referenceLon = 10.0, metresPerPixel = 2.0, rotationDegrees = 20.0
        )
        val transform = GeoTransform(
            listOf(map.pointAt(1000.0, 1000.0), map.pointAt(1800.0, 1400.0))
        )

        for ((px, py) in listOf(0.0 to 0.0, 1000.0 to 1000.0, 2500.0 to 1800.0, 4000.0 to 3000.0)) {
            val (lat, lon) = transform.pixelToGps(px.toFloat(), py.toFloat())
            val (backX, backY) = transform.gpsToPixel(lat, lon)
            val errorPx = hypot((backX - px).toDouble(), (backY - py).toDouble())
            assertTrue(
                String.format(
                    Locale.US, "pixel round-trip (%.0f,%.0f) drifted %.6f px, limit 1 px", px, py, errorPx
                ),
                errorPx < 1.0
            )
        }
    }

    // ── 7. The reported ground scale must match the true one at Norwegian latitudes ─────────

    @Test
    fun metersPerPixelMatchesSyntheticScale() {
        val map = SyntheticMap(referenceLat = 60.0, referenceLon = 10.0, metresPerPixel = 2.0)
        val transform = GeoTransform(
            listOf(map.pointAt(1000.0, 1000.0), map.pointAt(1800.0, 1400.0))
        )

        val reported = transform.metersPerPixel(60.0)
        assertTrue(
            String.format(Locale.US, "metersPerPixel(60) = %.4f, expected 2.0 +- 0.05", reported),
            abs(reported - 2.0) <= 0.05
        )
    }

    // ── 8. Pin the documented trap: with 2 points the residual is always ~0 ─────────────────

    @Test
    fun twoPointResidualsAreZeroButFlagged() {
        // Documented behaviour: a 2-point similarity fit passes through both points by
        // construction, so residualMeters is ~0 even when the fit is badly wrong off-axis
        // (see twoPointFitIsAccurateOffAxisAtLat60).  The residual therefore says nothing about
        // 2-point calibration quality; the UI must warn about it instead (Phase 2).
        val map = SyntheticMap(referenceLat = 60.0, referenceLon = 10.0, metresPerPixel = 2.0)
        val transform = GeoTransform(
            listOf(map.pointAt(1000.0, 1000.0), map.pointAt(1800.0, 1400.0))
        )

        // (a) Both residuals are numerically zero - this is the misleading part.
        assertEquals("one residual per calibration point", 2, transform.perPointResiduals.size)
        transform.perPointResiduals.forEachIndexed { index, residual ->
            assertTrue(
                String.format(Locale.US, "residual %d is %.9f m, expected ~0", index, residual),
                residual <= 1e-6
            )
        }
        assertTrue(
            String.format(Locale.US, "residualMeters is %.9f m, expected ~0", transform.residualMeters),
            transform.residualMeters <= 1e-6
        )

        // (b) ...while the fit is exact on the calibration line: an interior point of that line
        //     is reproduced, even though off-axis points are far out (test 3 measures that).
        val midpointError = map.errorMeters(transform, 1400.0, 1200.0)
        assertTrue(
            String.format(
                Locale.US, "midpoint of the calibration line is %.3f m off, limit 1.0 m", midpointError
            ),
            midpointError < 1.0
        )
    }

    // ── 9. The degenerate flag is the documented signal for a unusable calibration ─────────

    @Test
    fun collinearPointsSetTheDegenerateFlag() {
        // The sibling test proves the *numbers* stay usable; this one pins the SIGNAL the UI
        // needs in order to warn the user that the fit is a fallback, not a real 3-point fit.
        val map = SyntheticMap(referenceLat = 60.0, referenceLon = 10.0, metresPerPixel = 2.0)
        val collinear = GeoTransform(
            listOf(
                map.pointAt(1000.0, 1000.0),
                map.pointAt(1500.0, 1200.0),
                map.pointAt(2000.0, 1400.0)
            )
        )
        assertTrue("collinear 3-point calibration must be reported as degenerate", collinear.degenerate)

        // A genuine 3-point fit must NOT be flagged, or the warning would be noise.
        val good = GeoTransform(
            listOf(
                map.pointAt(1000.0, 1000.0),
                map.pointAt(1800.0, 1400.0),
                map.pointAt(1400.0, 2000.0)
            )
        )
        assertTrue("a well-spread 3-point calibration must not be flagged", !good.degenerate)

        // 2 points are a similarity fit by definition, not a degenerate one.
        val two = GeoTransform(listOf(map.pointAt(1000.0, 1000.0), map.pointAt(1800.0, 1400.0)))
        assertTrue("a 2-point similarity fit must not be flagged as degenerate", !two.degenerate)
    }

    // ── 10. Coincident taps must not produce NaN/Infinity ─────────────────────────────────

    @Test
    fun coincidentCalibrationPointsStayFinite() {
        // Both taps on the same pixel: the similarity denominator is 0.  Desired behaviour is
        // a documented "no scale" transform that reports itself as degenerate, never NaN.
        val map = SyntheticMap(referenceLat = 60.0, referenceLon = 10.0, metresPerPixel = 2.0)
        val transform = GeoTransform(
            listOf(map.pointAt(1000.0, 1000.0), map.pointAt(1000.0, 1000.0))
        )
        assertTrue("coincident taps must be flagged degenerate", transform.degenerate)
        for ((px, py) in listOf(0.0 to 0.0, 1000.0 to 1000.0, 4000.0 to 3000.0)) {
            val (lat, lon) = transform.pixelToGps(px.toFloat(), py.toFloat())
            assertTrue("latitude must stay finite, was $lat", lat.isFinite())
            assertTrue("longitude must stay finite, was $lon", lon.isFinite())
        }
    }

    private companion object {
        /** Metres per degree of latitude used throughout (same constant as GeoTransform). */
        const val M = 111_320.0

        // Exact affine truth for the 3-point test: ~2 m/px around lat 60 with a small rotation,
        // written directly in degree space so no approximation enters the expectation.
        //   d(lat)/d(px) = LAT_PER_PX   d(lat)/d(py) = LAT_PER_PY
        //   d(lon)/d(px) = LON_PER_PX   d(lon)/d(py) = LON_PER_PY
        const val LAT_PER_PX = -1.80e-5
        const val LAT_PER_PY = 0.35e-5
        const val LON_PER_PX = 3.60e-5
        const val LON_PER_PY = 0.72e-5
    }
}
