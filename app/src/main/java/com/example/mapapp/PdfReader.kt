package com.example.mapapp

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import java.io.File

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
        return try {
            // Use PdfRenderer for direct PDF rendering
            val fd = android.os.ParcelFileDescriptor.open(pdfFile, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            val pdfRenderer = android.graphics.pdf.PdfRenderer(fd)
            val page = pdfRenderer.openPage(0)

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
            val matrix = android.graphics.Matrix()
            matrix.postScale(scale, scale)
            page.render(bitmap, null, matrix, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

            // Clean up resources
            page.close()
            pdfRenderer.close()
            fd.close()

            bitmap
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}
