package com.example.mapapp

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException

/**
 * PDF reader utility that extracts the first page as a Bitmap.
 * Uses Android's built-in PdfRenderer for rendering.
 */
object PdfReader {
    /**
     * Extract the first page of a PDF as a Bitmap.
     * @param pdfFile The PDF file to read
     * @param maxWidth  Maximum width of output bitmap (height scales proportionally)
     * @param maxHeight Maximum height of output bitmap (width scales proportionally)
     * @return Bitmap of the first page, or null if PDF is invalid
     */
    fun readFirstPage(
        pdfFile: File,
        maxWidth: Int = 8192,
        maxHeight: Int = 8192
    ): Bitmap? {
        val safeWidth = maxWidth.coerceAtLeast(1)
        val safeHeight = maxHeight.coerceAtLeast(1)

        var fd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        var page: PdfRenderer.Page? = null
        return try {
            fd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(fd)
            page = renderer.openPage(0)

            // Calculate scale based on both constraints
            val scaleWidth = safeWidth.toFloat() / page.width
            val scaleHeight = safeHeight.toFloat() / page.height
            val scale = minOf(scaleWidth, scaleHeight).coerceAtMost(10f) // Max 10x scale for safety

            val bitmapWidth = (page.width * scale).toInt().coerceAtLeast(1)
            val bitmapHeight = (page.height * scale).toInt().coerceAtLeast(1)

            val bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)

            // Fill with white background (PDFs are often transparent)
            val canvas = Canvas(bitmap)
            canvas.drawColor(android.graphics.Color.WHITE)

            // Render the page onto the bitmap with scaling
            val matrix = Matrix()
            matrix.postScale(scale, scale)
            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

            bitmap
        } catch (e: Exception) {
            Diag.e("Pdf", "render failed: ${pdfFile.name}", e)
            null
        } finally {
            // Close in reverse order of opening; each close is guarded so a throw from one
            // never leaks the others (the old code closed only on the success path).
            try { page?.close() } catch (_: Throwable) {}
            try { renderer?.close() } catch (_: Throwable) {}
            try { fd?.close() } catch (_: Throwable) {}
        }
    }
}
