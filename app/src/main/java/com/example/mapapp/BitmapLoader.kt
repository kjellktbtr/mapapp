package com.example.mapapp

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * Bounded decoding of map images.
 *
 * A phone photo of a paper map is typically 4000x3000 — 48 MB once decoded as ARGB_8888 —
 * while the view that displays it is roughly 1000x2000 px.  Decoding such a file at full
 * resolution therefore spends 20-40 MB on pixels that can never be shown (and on a mid-range
 * device that is the difference between a smooth map and the low-memory killer).
 * [decodeSampled] asks [BitmapFactory] for a power-of-two subsample instead, which the decoder
 * applies while reading the file, so the full-size allocation never happens.
 *
 * IMPORTANT — pixel frames.  A session stores [CalibrationPoint.pixelX]/[pixelY] in the
 * FULL-resolution frame of the source image, and a [GeoTransform] built from those points
 * speaks that same frame; MapOverlayView draws tracks, waypoints and the GPS dot by feeding
 * [GeoTransform.gpsToPixel] results through its view matrix, so the transform's pixel frame
 * must be the pixel frame of the bitmap that is displayed.  A bitmap from [decodeSampled] may
 * be smaller than the source, so any caller that builds a transform for such a bitmap must
 * first map the calibration pixels into that bitmap's frame with [Sampled.scaleX] /
 * [Sampled.scaleY] (see [MapSession.buildTransform]).  [Sampled] carries the source size for
 * exactly that reason.
 */
object BitmapLoader {

    /**
     * Full-resolution decode — the frame calibration coordinates are stored in.
     *
     * Used by [CalibrationActivity], where a tap is turned into a map pixel that is persisted
     * in the session and later reused as the transform's pixel frame: subsampling there would
     * change the stored pixel coordinates, coarsen every tap by the sample factor, and put the
     * calibration screen in a different pixel frame from the one the saved sessions use.
     */
    fun decodeFull(path: String): Bitmap? = BitmapFactory.decodeFile(path)

    /** Source image size read from the file header, without decoding any pixels. */
    fun decodeBounds(path: String): Pair<Int, Int>? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        val w = opts.outWidth
        val h = opts.outHeight
        return if (w > 0 && h > 0) Pair(w, h) else null
    }

    /** A bitmap plus the size of the source image it was decoded from. */
    class Sampled(val bitmap: Bitmap, val sourceWidth: Int, val sourceHeight: Int) {
        /** Multiply a full-resolution source pixel by this to get a pixel in [bitmap]. */
        val scaleX: Float get() = bitmap.width.toFloat()  / sourceWidth
        val scaleY: Float get() = bitmap.height.toFloat() / sourceHeight
    }

    /**
     * Decodes [path] no larger than needed for a [targetW] x [targetH] view.
     *
     * Returns null when the file cannot be decoded (same contract as BitmapFactory).
     */
    fun decodeSampled(path: String, targetW: Int, targetH: Int): Sampled? {
        val bounds = decodeBounds(path) ?: return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = inSampleSizeFor(bounds.first, bounds.second, targetW, targetH)
        }
        val bmp = BitmapFactory.decodeFile(path, opts) ?: return null
        return Sampled(bmp, bounds.first, bounds.second)
    }

    /**
     * Largest power of two that still leaves at least one bitmap pixel per screen pixel.
     *
     * The map is shown fit-to-view ([MapOverlayView.fitBitmapToView] scales it down to fit), so a
     * source of `sw x sh` displayed in a `tw x th` view is drawn at
     * `fit = min(tw/sw, th/sh)` and covers `sw*fit x sh*fit` screen pixels. Decoding at
     * `source/2^k` is therefore lossless as long as `2^k <= 1/fit`: the sampled bitmap still
     * holds at least as many pixels as the screen shows, i.e. it is never upscaled.
     *
     * The rules, all load-bearing:
     *  - never 0 or negative — 0 has meant "no subsampling" on some decoder versions and is
     *    rejected by others, so [BitmapFactory] must never be handed one;
     *  - never upscales — a source that already fits the view returns 1, because sampling
     *    "by a fraction" is not a thing and would only lose detail;
     *  - the result is a power of two (BitmapFactory silently rounds anything else);
     *  - the decoded size is floored to at least 1 px per side.
     *
     * Examples (fit scale -> answer):
     *   4000x3000 into 1080x1920 -> fit 0.27, 1/fit 3.7 -> 2  (2000x1500, drawn 1080x810)
     *   1080x1920 into  540x960  -> fit 0.50, 1/fit 2.0 -> 2  (540x960, exactly the view)
     *   800x600   into 1080x1920 -> fits already          -> 1  (no upscaling)
     */
    fun inSampleSizeFor(sourceW: Int, sourceH: Int, targetW: Int, targetH: Int): Int {
        if (sourceW <= 0 || sourceH <= 0 || targetW <= 0 || targetH <= 0) return 1
        val fit = minOf(targetW.toDouble() / sourceW, targetH.toDouble() / sourceH)
        if (fit >= 1.0) return 1                    // already fits: subsampling could only hurt
        val maxSample = 1.0 / fit                   // largest useful (fractional) sample factor
        var sample = 1
        while (sample * 2 <= maxSample &&
               sourceW / (sample * 2) >= 1 && sourceH / (sample * 2) >= 1) {
            sample *= 2
        }
        return sample
    }

    /** Convenience: the decoded pixel size [decodeSampled] will produce for these arguments. */
    fun sampledSize(sourceW: Int, sourceH: Int, targetW: Int, targetH: Int): Pair<Int, Int> {
        val s = inSampleSizeFor(sourceW, sourceH, targetW, targetH)
        return Pair((sourceW / s).coerceAtLeast(1), (sourceH / s).coerceAtLeast(1))
    }
}
