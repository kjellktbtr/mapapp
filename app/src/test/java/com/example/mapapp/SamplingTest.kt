package com.example.mapapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the pixel-frame maths behind the memory work of Phase 5.
 *
 * [BitmapLoader] itself needs `android.graphics.BitmapFactory`, but the *decision* it makes —
 * the inSampleSize — is pure integer arithmetic ([BitmapLoader.inSampleSizeFor]), and that is
 * where every bug class lives (a 0 sample crashes the decoder, an odd sample is rejected, an
 * upscaling sample wastes memory).  It is tested directly here.
 *
 * [MapSession.buildTransformFor] is plain Kotlin + [GeoTransform] and fully testable offline:
 * it is what keeps the GPS dot on the right spot when the navigation screen displays the map at
 * a different resolution than the calibration screen.
 *
 * No Android classes are touched, so this runs as a plain JVM unit test.
 */
class SamplingTest {

    // ── inSampleSize ──────────────────────────────────────────────────────────

    @Test
    fun inSampleSizeIsNeverZeroOrNegative() {
        // Degenerate inputs must fall back to "no subsampling" instead of 0, which the decoder
        // can crash on (0 has meant "ignore" on some versions and is rejected by others).
        assertEquals(1, BitmapLoader.inSampleSizeFor(0, 0, 0, 0))
        assertEquals(1, BitmapLoader.inSampleSizeFor(-5, 3000, 1080, 1920))
        assertEquals(1, BitmapLoader.inSampleSizeFor(4000, 3000, 0, 0))
        assertEquals(1, BitmapLoader.inSampleSizeFor(4000, 3000, -1, 1920))
        assertTrue(BitmapLoader.inSampleSizeFor(1, 1, 1, 1) >= 1)
    }

    @Test
    fun inSampleSizeNeverUpscales() {
        // Source already smaller than the target: must decode at full size, never "subsample"
        // by a fraction (impossible) and never return something < 1.
        assertEquals(1, BitmapLoader.inSampleSizeFor(800, 600, 1080, 1920))
        assertEquals(1, BitmapLoader.inSampleSizeFor(1, 1, 4000, 4000))
        // Exactly at the target: still 1, the image is already the right size.
        assertEquals(1, BitmapLoader.inSampleSizeFor(1080, 1920, 1080, 1920))
    }

    @Test
    fun inSampleSizeIsAlwaysAPowerOfTwo() {
        val sources = listOf(4000 to 3000, 4096 to 4096, 12345 to 6789, 1024 to 768)
        val targets = listOf(1080 to 1920, 720 to 1280, 2048 to 2048, 100 to 100, 1 to 1)
        for ((sw, sh) in sources) for ((tw, th) in targets) {
            val s = BitmapLoader.inSampleSizeFor(sw, sh, tw, th)
            assertTrue("sample $s for ${sw}x$sh -> ${tw}x$th is not a power of two",
                s >= 1 && (s and (s - 1)) == 0)
        }
    }

    private data class FitCase(
        val sw: Int, val sh: Int, val tw: Int, val th: Int,
        val fit: Double, val invFit: Double, val expected: Int
    )

    @Test
    fun inSampleSizeMatchesHandDerivedFitScale() {
        // Expected values derived by hand from  sample <= 1 / min(tw/sw, th/sh),  rounded DOWN
        // to a power of two. No value here comes from running the code under test.
        val cases = listOf(
            FitCase(4000, 3000, 1080, 1920, 0.2700,  3.70, 2),  // 1/fit=3.70 -> 2
            FitCase(4000, 3000, 1920, 1080, 0.3600,  2.78, 2),  // 1/fit=2.78 -> 2
            FitCase(8000, 6000, 1080, 1920, 0.1350,  7.41, 4),  // 1/fit=7.41 -> 4
            FitCase(1080, 1920,  540,  960, 0.5000,  2.00, 2),  // exactly 2 -> 2
            FitCase(1080, 1920,  539,  960, 0.4990,  2.00, 2),  // 1/fit=2.004 -> 2
            FitCase( 800,  600, 1080, 1920, 1.3500,  0.74, 1),  // fits already -> never upscale
            FitCase(1080, 1920, 1080, 1920, 1.0000,  1.00, 1),  // exactly 1:1 -> 1
            FitCase(4096, 4096, 4000, 4000, 0.9766,  1.02, 1),  // 1/fit=1.02 -> 1
            FitCase(16384, 16384, 1080, 1920, 0.0659, 15.17, 8) // 1/fit=15.17 -> 8, not 16
        )
        for (c in cases) {
            val label = "${c.sw}x${c.sh} into ${c.tw}x${c.th}"
            // Guard the hand arithmetic itself (independent of BitmapLoader).
            val handFit = minOf(c.tw.toDouble() / c.sw, c.th.toDouble() / c.sh)
            assertEquals("hand fit for $label", c.fit, handFit, 1e-4)
            // 0.01 absolute: the table records 1/fit to 4 significant figures.
            assertEquals("hand 1/fit for $label", c.invFit, 1.0 / handFit, 0.01)

            val got = BitmapLoader.inSampleSizeFor(c.sw, c.sh, c.tw, c.th)
            assertEquals(label, c.expected, got)
            assertTrue("sample $got is not a power of two", got >= 1 && (got and (got - 1)) == 0)
            // A source larger than the view is drawn fit-to-view at source*fit screen pixels;
            // the decoded bitmap (source/got) must still hold at least that many, i.e. the
            // subsample must never make the map blurry. (When the source is already smaller
            // than the view there is nothing to subsample — the upscale is unavoidable.)
            if (handFit < 1.0) {
                assertTrue(
                    "$label subsampled by $got would be upscaled when drawn fit-to-view",
                    c.sw / got >= c.sw * handFit - 1e-6 && c.sh / got >= c.sh * handFit - 1e-6
                )
            } else {
                assertEquals("$label already fits; must not subsample", 1, got)
            }
        }
    }

    @Test
    fun sampledSizeAgreesWithTheSampleFactor() {
        assertEquals(Pair(2000, 1500), BitmapLoader.sampledSize(4000, 3000, 1080, 1920))
        assertEquals(Pair(800, 600),   BitmapLoader.sampledSize(800, 600, 1080, 1920))
        assertEquals(Pair(4096, 4096), BitmapLoader.sampledSize(4096, 4096, 4000, 4000))
        // Degenerate input never yields a zero-sized bitmap.
        val (w, h) = BitmapLoader.sampledSize(3, 3, 100, 100)
        assertTrue(w >= 1 && h >= 1)
    }

    // ── Pixel-frame rescaling ────────────────────────────────────────────────

    /**
     * A photo calibrated at full resolution (4000x3000) and displayed at half size (2000x1500).
     *
     * Ground truth is a plain synthetic map: pixels and metres are related by a known scale, so
     * the expected GPS position of an arbitrary pixel can be computed by hand.
     */
    private fun fullResSession() = MapSession(
        id = "s", name = "n", photoPath = "/tmp/none.jpg",
        calibrationPoints = mutableListOf(
            // (0,0) at 10.0 N / 10.0 E ; (1000,0) one 1000 px east ...
            CalibrationPoint(0f, 0f, 10.0, 10.0),
            CalibrationPoint(1000f, 0f, 10.0, 10.01),
            CalibrationPoint(0f, 1000f, 10.01, 10.0)
        ),
        calibrationFrameWidth = 4000, calibrationFrameHeight = 3000
    )

    @Test
    fun buildTransformForKeepsGpsFixedWhenBitmapIsDownsampled() {
        val session = fullResSession()
        // Reference: the transform in the stored (full-resolution) frame.
        val full = session.buildTransform()
        val (wantLat, wantLon) = full.pixelToGps(1000f, 500f)

        // Same session shown at exactly half resolution.
        val half = session.buildTransformFor(2000, 1500)
        // The corresponding pixel in the half-size bitmap is (500, 250).
        val (gotLat, gotLon) = half.pixelToGps(500f, 250f)

        assertEquals(wantLat, gotLat, 1e-12)
        assertEquals(wantLon, gotLon, 1e-12)
        // And it must fit all three calibration points just as well (no residual introduced).
        assertEquals(full.residualMeters, half.residualMeters, 1e-6)
    }

    @Test
    fun buildTransformForIsIdentityWhenSizesMatch() {
        val session = fullResSession()
        val same = session.buildTransformFor(4000, 3000)
        val full = session.buildTransform()
        for ((x, y) in listOf(0f to 0f, 1234f to 567f, 3999f to 2999f)) {
            assertEquals(full.pixelToGps(x, y).first,  same.pixelToGps(x, y).first,  1e-12)
            assertEquals(full.pixelToGps(x, y).second, same.pixelToGps(x, y).second, 1e-12)
        }
    }

    @Test
    fun buildTransformForUsesFallbackForLegacySessionsWithoutFrame() {
        // A session written before calibrationFrameWidth existed: frame is 0/0, so the decode
        // ratio has to carry the scale (the pre-existing photo behaviour).
        val legacy = MapSession(
            id = "s", name = "n", photoPath = "/tmp/none.jpg",
            calibrationPoints = mutableListOf(
                CalibrationPoint(0f, 0f, 10.0, 10.0),
                CalibrationPoint(1000f, 0f, 10.0, 10.01),
                CalibrationPoint(0f, 1000f, 10.01, 10.0)
            )
        )
        assertEquals(0, legacy.calibrationFrameWidth)

        val full = legacy.buildTransform()
        val viaFallback = legacy.buildTransformFor(2000, 1500, 0.5f, 0.5f)
        val (wantLat, wantLon) = full.pixelToGps(1000f, 500f)
        val (gotLat, gotLon)   = viaFallback.pixelToGps(500f, 250f)
        assertEquals(wantLat, gotLat, 1e-12)
        assertEquals(wantLon, gotLon, 1e-12)

        // Without a frame and without a fallback scale it must behave as it always did: 1:1.
        val asIs = legacy.buildTransformFor(2000, 1500)
        assertEquals(wantLat, asIs.pixelToGps(1000f, 500f).first, 1e-12)
    }

    @Test
    fun pdfFrameRescaleKeepsTransformInDisplayFrame() {
        // A PDF page calibrated as rendered at 2000x2800 (ImageView * 2), then displayed in the
        // navigation screen at 1080x1512. Without the rescale the dot would be ~2x off.
        val pdfSession = MapSession(
            id = "p", name = "p", photoPath = "/tmp/none.pdf", isPdf = true,
            calibrationPoints = mutableListOf(
                CalibrationPoint(0f, 0f, 10.0, 10.0),
                CalibrationPoint(1000f, 0f, 10.0, 10.01),
                CalibrationPoint(0f, 1000f, 10.01, 10.0)
            ),
            calibrationFrameWidth = 2000, calibrationFrameHeight = 2800
        )
        val atCalibration = pdfSession.buildTransform()
        val (wantLat, wantLon) = atCalibration.pixelToGps(1000f, 500f)

        // Displayed at 1080/2000 of that frame: same physical point is (540, 270).
        val displayed = pdfSession.buildTransformFor(1080, 1512)
        val (gotLat, gotLon) = displayed.pixelToGps(540f, 270f)
        assertEquals(wantLat, gotLat, 1e-12)
        assertEquals(wantLon, gotLon, 1e-12)

        // Ignoring the frame (the old, broken behaviour) would put the point somewhere else.
        val naive = pdfSession.buildTransform()
        val (badLat, _) = naive.pixelToGps(540f, 270f)
        assertTrue("the naive frame must actually differ, otherwise the test proves nothing",
            kotlin.math.abs(badLat - wantLat) > 1e-6)
    }

    // ── Uncalibrated sessions (session-first recording) ─────────────────────

    /**
     * A session created session-first has zero calibration points until the user taps the
     * first spot. `GeoTransform`'s constructor requires >= 2 points (`require`), so the
     * nullable accessor is the one the map screen uses: null for 0 or 1 points, the same
     * transform as [MapSession.buildTransformFor] from 2 points on.
     */
    @Test
    fun buildTransformForOrNullIsNullBelowTwoPoints() {
        val zero = MapSession(
            id = "z", name = "z", photoPath = "/tmp/none.jpg",
            calibrationPoints = mutableListOf()
        )
        assertTrue(zero.buildTransformForOrNull(1080, 1920) == null)

        val one = MapSession(
            id = "o", name = "o", photoPath = "/tmp/none.jpg",
            calibrationPoints = mutableListOf(CalibrationPoint(10f, 20f, 60.0, 10.0))
        )
        assertTrue(one.buildTransformForOrNull(1080, 1920) == null)
    }

    @Test
    fun buildTransformForOrNullMatchesBuildTransformForAtTwoPoints() {
        val two = MapSession(
            id = "t", name = "t", photoPath = "/tmp/none.jpg",
            calibrationPoints = mutableListOf(
                CalibrationPoint(0f, 0f, 60.0, 10.0),
                CalibrationPoint(1000f, 0f, 60.0, 10.01)
            ),
            calibrationFrameWidth = 4000, calibrationFrameHeight = 3000
        )
        val a = two.buildTransformFor(2000, 1500)!!
        val b = two.buildTransformForOrNull(2000, 1500)!!
        val (latA, lonA) = a.pixelToGps(500f, 250f)
        val (latB, lonB) = b.pixelToGps(500f, 250f)
        assertEquals(latA, latB, 1e-12)
        assertEquals(lonA, lonB, 1e-12)
    }

    // ── adoptCalibrationFrame (the five-row decision table) ─────────────────

    @Test
    fun adoptCalibrationFrameRecordsFrameForFreshSessionWithoutPoints() {
        // Row 4: brand-new session (frame 0/0, no points) adopts the bitmap's frame.
        val fresh = MapSession(
            id = "f", name = "f", photoPath = "/tmp/none.pdf", isPdf = true,
            calibrationPoints = mutableListOf()
        )
        assertEquals(0, fresh.calibrationFrameWidth)
        fresh.adoptCalibrationFrame(1080, 1512)
        assertEquals(1080, fresh.calibrationFrameWidth)
        assertEquals(1512, fresh.calibrationFrameHeight)
        assertTrue(fresh.calibrationPoints.isEmpty())
    }

    @Test
    fun adoptCalibrationFrameLeavesLegacySessionWithPointsUntouched() {
        // Row 5: frame unknown but points exist — legacy session keeps the 1:1 fallback.
        val pts = mutableListOf(CalibrationPoint(123f, 456f, 60.0, 10.0))
        val legacy = MapSession(
            id = "l", name = "l", photoPath = "/tmp/none.jpg",
            calibrationPoints = pts
        )
        legacy.adoptCalibrationFrame(2000, 1500)
        assertEquals(0, legacy.calibrationFrameWidth)
        assertEquals(0, legacy.calibrationFrameHeight)
        assertEquals(123f, legacy.calibrationPoints[0].pixelX, 0f)
        assertEquals(456f, legacy.calibrationPoints[0].pixelY, 0f)
    }

    @Test
    fun adoptCalibrationFrameRescalesPointsWhenBitmapSizeChanges() {
        // Row 2: known frame 1000x1000 -> bitmap 500x500 halves the stored coordinates.
        val s = MapSession(
            id = "r", name = "r", photoPath = "/tmp/none.jpg",
            calibrationPoints = mutableListOf(
                CalibrationPoint(200f, 400f, 60.0, 10.0),
                CalibrationPoint(800f, 1000f, 60.01, 10.0)
            ),
            calibrationFrameWidth = 1000, calibrationFrameHeight = 1000
        )
        s.adoptCalibrationFrame(500, 500)
        assertEquals(500, s.calibrationFrameWidth)
        assertEquals(500, s.calibrationFrameHeight)
        assertEquals(100f, s.calibrationPoints[0].pixelX, 1e-3f)
        assertEquals(200f, s.calibrationPoints[0].pixelY, 1e-3f)
        assertEquals(400f, s.calibrationPoints[1].pixelX, 1e-3f)
        assertEquals(500f, s.calibrationPoints[1].pixelY, 1e-3f)
    }

    @Test
    fun adoptCalibrationFrameIsNoOpWhenSizesMatchOrBitmapDegenerate() {
        // Row 3 (equal sizes) and row 1 (<= 0 bitmap).
        val s = MapSession(
            id = "e", name = "e", photoPath = "/tmp/none.jpg",
            calibrationPoints = mutableListOf(CalibrationPoint(100f, 200f, 60.0, 10.0)),
            calibrationFrameWidth = 1000, calibrationFrameHeight = 1000
        )
        s.adoptCalibrationFrame(1000, 1000)
        assertEquals(100f, s.calibrationPoints[0].pixelX, 0f)
        assertEquals(1000, s.calibrationFrameWidth)

        s.adoptCalibrationFrame(0, 0)
        assertEquals(1000, s.calibrationFrameWidth)
        assertEquals(100f, s.calibrationPoints[0].pixelX, 0f)

        s.adoptCalibrationFrame(-5, 300)
        assertEquals(100f, s.calibrationPoints[0].pixelX, 0f)
    }
}
