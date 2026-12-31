package com.cryonum.captusbprint.document

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import com.cryonum.captusbprint.core.Orientation
import com.cryonum.captusbprint.core.CaptTestPage
import com.cryonum.captusbprint.core.JobSpecification
import com.cryonum.captusbprint.core.DocumentLayout
import java.util.concurrent.CancellationException
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.math.ceil
import kotlin.math.floor

data class PreviewDimensions(val width: Int, val height: Int)

/** Legacy standalone sizing helper retained for its existing pure tests. */
object PreviewGeometry {
    fun fit(width: Int, height: Int, maxWidth: Int, maxHeight: Int): PreviewDimensions {
        require(width > 0 && height > 0 && maxWidth in 1..1600 && maxHeight in 1..2200)
        val bounded = PreviewSizing.fit(width, height)
        val scale = minOf(1.0, maxWidth.toDouble() / width,
            maxHeight.toDouble() / height,
            bounded.first.toDouble() / width, bounded.second.toDouble() / height)
        return PreviewDimensions(
            (width * scale).toInt().coerceAtLeast(1),
            (height * scale).toInt().coerceAtLeast(1)
        )
    }
}

/**
 * One validated private local source. UI owns and closes this on replacement
 * or Activity destruction. Display previews use the shared A4 placement; only
 * the requested PDF page or a sampled image is ever decoded.
 *
 * This does NOT yet produce CAPT bands or guarantee a measured printable area.
 */
class DocumentSession internal constructor(
    private val source: File,
    val overview: DocumentOverview,
    val preparedPdfLayout: PreparedPdfLayout? = null
) : Closeable {
    @Volatile private var closed = false

    init {
        require(preparedPdfLayout == null || (overview.format == DocumentFormat.PDF &&
            preparedPdfLayout.orientations.size == overview.pageCount))
    }

    internal fun validatePlan(plan: JobSpecification) {
        check(!closed)
        if (preparedPdfLayout == null) {
            require(plan.layout != DocumentLayout.PREPARED_PDF)
            require(plan.pageOrientations.isEmpty() || (overview.format == DocumentFormat.PDF &&
                plan.layout == DocumentLayout.APP_FIT && plan.pagesPerSheet == 1 &&
                plan.pageOrientations.keys == plan.pageIndices.toSet()))
        }
        else {
            require(plan.layout == DocumentLayout.PREPARED_PDF && plan.contentRotationDegrees == 0)
            require(plan.pageOrientations.keys == plan.pageIndices.toSet())
            require(plan.pageIndices.all { it in preparedPdfLayout.orientations.indices &&
                plan.orientationForPage(it) == preparedPdfLayout.orientations[it] })
        }
    }

    /** Read actual PDF page dimensions on the intake worker, never on UI. */
    internal fun readPageOrientations(cancelled: () -> Boolean): List<Orientation> {
        check(!closed)
        if (overview.format != DocumentFormat.PDF)
            return listOf(PageOrientationChoice.AUTO.resolve(overview.width, overview.height))
        val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try { PdfRenderer(descriptor) } catch (error: Throwable) {
            descriptor.close(); throw error
        }
        return renderer.use { pdf ->
            check(pdf.pageCount == overview.pageCount)
            (0 until pdf.pageCount).map { index ->
                if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
                pdf.openPage(index).use { PageOrientationChoice.AUTO.resolve(it.width, it.height) }
            }
        }
    }

    fun renderPreview(
        pageIndex: Int,
        maxWidth: Int,
        maxHeight: Int,
        orientation: Orientation = Orientation.PORTRAIT,
        contentRotationDegrees: Int = 0
    ): Bitmap {
        check(!closed) { "Document preview source already closed" }
        require(preparedPdfLayout == null) { "Use the final PRINT-mode PDF preview" }
        require(pageIndex in 0 until overview.pageCount)
        require(maxWidth in 1..1600 && maxHeight in 1..2200)
        require(contentRotationDegrees == 0 || contentRotationDegrees == 90)
        return when (overview.format) {
            DocumentFormat.PDF -> renderPdf(pageIndex, maxWidth, maxHeight, orientation, contentRotationDegrees)
            DocumentFormat.JPEG, DocumentFormat.PNG -> renderImage(maxWidth, maxHeight, orientation, contentRotationDegrees)
        }
    }

    private fun renderPdf(index: Int, width: Int, height: Int,
                          orientation: Orientation, rotation: Int): Bitmap {
        val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(descriptor)
        } catch (error: Exception) {
            descriptor.close()
            throw error
        }
        return renderer.use { pdf ->
            require(index < pdf.pageCount) { "PDF page index out of range" }
            pdf.openPage(index).use { page ->
                val layout = A4PageGeometry.fit(page.width, page.height, orientation, rotation)
                    .preview(width, height)
                val bitmap = Bitmap.createBitmap(layout.width, layout.height,
                    Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.WHITE)
                    val target = layout.content.asRectF()
                    val transform = sourceToDestination(page.width, page.height, target, rotation)
                    val clip = Rect(
                        floor(target.left).toInt().coerceAtLeast(0),
                        floor(target.top).toInt().coerceAtLeast(0),
                        ceil(target.right).toInt().coerceAtMost(layout.width),
                        ceil(target.bottom).toInt().coerceAtMost(layout.height)
                    )
                    page.render(bitmap, clip, transform, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                } catch (error: Exception) {
                    bitmap.recycle()
                    throw error
                }
            }
        }
    }

    private fun renderImage(maxWidth: Int, maxHeight: Int,
                            orientation: Orientation, rotation: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        require(bounds.outWidth in 1..50000 && bounds.outHeight in 1..50000) {
            "Invalid preview image bounds"
        }
        // Cap both axes and total decoded pixels; never materialize full photos.
        val sample = PreviewSizing.sampleSize(bounds.outWidth, bounds.outHeight)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(source.absolutePath, options)
            ?: throw IOException("Image decoder returned no preview")
        val oriented = try {
            applyExifOrientation(decoded)
        } catch (error: Exception) {
            decoded.recycle()
            throw error
        }
        if (oriented !== decoded) decoded.recycle()
        try {
            // Fit the decoded, EXIF-corrected image into the same physical A4
            // coordinates later used by the print rasterizer. White paper also
            // correctly composites PNG transparency.
            val layout = A4PageGeometry.fit(overview.width, overview.height, orientation, rotation)
                .preview(maxWidth, maxHeight)
            val paper = Bitmap.createBitmap(layout.width, layout.height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(paper)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(oriented,
                    sourceToDestination(oriented.width, oriented.height,
                        layout.content.asRectF(), rotation), Paint(Paint.FILTER_BITMAP_FLAG))
                return paper
            } catch (error: Exception) {
                paper.recycle()
                throw error
            }
        } finally {
            oriented.recycle()
        }
    }


    /**
     * Offline Stage C PDF prototype: one PRINT-mode PDF page, 64 rows at a
     * time, delivered as MSB-first 1bpp A4 portrait bands. No USB/HISCOA and
     * never retains a full 600-dpi ARGB page. Consumer must not retain or
     * mutate a shared bitmap (only a fresh packed ByteArray is delivered).
     * Physical landscape-to-CAPT mapping remains intentionally unavailable.
     */
    fun forEachPortraitPdfBand(
        pageIndex: Int,
        rotation: Int = 0,
        cancelled: () -> Boolean = { false },
        consumer: (startLine: Int, packedBand: ByteArray) -> Unit
    ) {
        check(!closed) { "Document source closed" }
        require(preparedPdfLayout == null) { "Prepared PDF cannot use the legacy FIT pilot" }
        require(overview.format == DocumentFormat.PDF) { "Only PDF is supported by this offline band prototype" }
        require(pageIndex in 0 until overview.pageCount && (rotation == 0 || rotation == 90))
        val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(descriptor)
        } catch (error: Exception) {
            descriptor.close()
            throw error
        }
        renderer.use { pdf ->
            pdf.openPage(pageIndex).use { page ->
                val placement = A4PageGeometry.fit(page.width, page.height,
                    Orientation.PORTRAIT, rotation)
                val width = CaptTestPage.WIDTH
                val height = CaptTestPage.HEIGHT
                val band = Bitmap.createBitmap(width, CaptTestPage.BAND_LINES, Bitmap.Config.ARGB_8888)
                val pixels = IntArray(width * CaptTestPage.BAND_LINES)
                try {
                    var y = 0
                    while (y < height) {
                        if (cancelled() || Thread.currentThread().isInterrupted) {
                            throw CancellationException("Offline PDF preparation cancelled")
                        }
                        val lines = minOf(CaptTestPage.BAND_LINES, height - y)
                        band.eraseColor(Color.WHITE)
                        val target = RectF(
                            placement.content.left.toFloat(),
                            (placement.content.top - y).toFloat(),
                            placement.content.right.toFloat(),
                            (placement.content.bottom - y).toFloat()
                        )
                        val transform = sourceToDestination(page.width, page.height, target, rotation)
                        page.render(band, Rect(0, 0, width, lines), transform,
                            PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        band.getPixels(pixels, 0, width, 0, 0, width, lines)
                        val currentPixels = if (lines == CaptTestPage.BAND_LINES) pixels
                                            else pixels.copyOf(width * lines)
                        consumer(y, MonochromeBands.packArgb(currentPixels, width, y, lines))
                        y += lines
                    }
                } finally {
                    band.recycle()
                }
            }
        }
    }

    /** Queue owns a separate private source; closing the preview cannot delete it. */
    fun copyForPrint(directory: File, reserve: (Long) -> Unit): DocumentSession {
        check(!closed)
        val copy = File(directory, "source.bin")
        try {
            source.inputStream().use { input -> copy.outputStream().use { output ->
                val bytes = ByteArray(65536)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw CancellationException()
                    val n = input.read(bytes)
                    if (n < 0) break
                    if (n == 0) throw IOException("Source stopped producing data")
                    reserve(n.toLong())
                    output.write(bytes, 0, n)
                }
            } }
            check(copy.length() == overview.copiedBytes)
            return DocumentSession(copy, overview, preparedPdfLayout)
        } catch (error: Throwable) { copy.delete(); throw error }
    }

    /** Same private filesystem, same immutable inode, independent directory entry.
     * No byte copy and no destructive rename of the only recoverable source.
     * If hard links are unavailable, fail closed and keep the original document. */
    internal fun linkForRecovery(directory: File): DocumentSession {
        check(!closed && overview.format == DocumentFormat.PDF)
        val link = File(directory, "source.bin")
        check(!link.exists())
        try {
            android.system.Os.link(source.absolutePath, link.absolutePath)
            check(link.length() == overview.copiedBytes)
            return DocumentSession(link, overview, preparedPdfLayout)
        } catch (error: Throwable) {
            link.delete()
            throw IllegalStateException("RECOVERY_LINK_FAILED", error)
        }
    }

    /** General PDF/JPEG/PNG path. Bounded PDF render tiles, unchanged 64-row CAPT strips. */
    fun forEachPrintBand(pageIndex: Int, orientation: Orientation, rotation: Int,
        cancelled: () -> Boolean, consumer: (Int, ByteArray) -> Unit) =
        forEachPrintBand(pageIndex, orientation, rotation, cancelled, consumer, false)

    fun forEachPrintBand(pageIndex: Int, orientation: Orientation, rotation: Int,
        cancelled: () -> Boolean, consumer: (Int, ByteArray) -> Unit,
        preservePdfLayout: Boolean,
        pdfTileRows: Int = if (Runtime.getRuntime().maxMemory() >= 64L * 1024 * 1024) 256 else 64,
        scalePercent: Int = 0, tonerSaver: Boolean = false, contrastPercent: Int = 100,
        margins: com.cryonum.captusbprint.core.PrintMargins? = null,
        includeNominalForBlankCheck: Boolean = false) {
        check(!closed)
        require(pageIndex in 0 until overview.pageCount)
        val preserve = preservePdfLayout || preparedPdfLayout != null
        require(!preserve || (overview.format == DocumentFormat.PDF && rotation == 0 && margins == null))
        require(scalePercent == 0 || (!preserve && overview.format == DocumentFormat.PDF && scalePercent in 25..200))
        if (preparedPdfLayout != null) require(orientation == preparedPdfLayout.orientations[pageIndex])
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
        require(pdfTileRows == 64 || pdfTileRows == 256)
        // Four CAPT strips per PDF render on devices with adequate heap.
        // Images and low-memory devices retain the original one-strip path.
        val tileRows = if (overview.format == DocumentFormat.PDF) pdfTileRows else 64
        fun emit(width: Int, height: Int, draw: (Bitmap, Rect, Matrix) -> Unit) {
            val bitmap = Bitmap.createBitmap(4960, tileRows, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(4960 * 64)
            try {
                var y = 0
                while (y < 7016) {
                    if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
                    val tileLines = minOf(tileRows, 7016 - y)
                    bitmap.eraseColor(Color.WHITE)
                    val matrix = Matrix().apply {
                        setValues(if (preserve) SystemPdfGeometry.matrix(width, height, orientation, y)
                            else PrintRasterGeometry.matrix(width, height, orientation, rotation, y, scalePercent, margins))
                    }
                    val clip = if (scalePercent == 0 && margins == null) Rect(0, 0, 4960, tileLines) else {
                        val p = A4PageGeometry.physicalPrintableBox(orientation, margins)
                        Rect(p.left.toInt(), maxOf(0, p.top.toInt()-y), p.right.toInt(), minOf(tileLines, p.bottom.toInt()-y))
                    }
                    if (!clip.isEmpty) draw(bitmap, clip, matrix)
                    var offset = 0
                    while (offset < tileLines) {
                        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
                        val lines = minOf(64, tileLines - offset)
                        bitmap.getPixels(pixels, 0, 4960, 0, offset, 4960, lines)
                        consumer(y + offset, MonochromeBands.packArgb(
                            if (lines == 64) pixels else pixels.copyOf(4960 * lines), 4960, y + offset, lines,
                            tonerSaver = tonerSaver, contrastPercent = contrastPercent,
                            includeNominalForBlankCheck = includeNominalForBlankCheck))
                        offset += lines
                    }
                    y += tileLines
                }
            } finally { bitmap.recycle() }
        }
        if (overview.format == DocumentFormat.PDF) {
            val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = try { PdfRenderer(descriptor) } catch (error: Throwable) {
                descriptor.close(); throw error
            }
            renderer.use { pdf -> pdf.openPage(pageIndex).use { page ->
                emit(page.width, page.height) { bitmap, clip, matrix ->
                    page.render(bitmap, clip, matrix, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                }
            } }
        } else {
            require(pageIndex == 0)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(source.absolutePath, bounds)
            val options = BitmapFactory.Options().apply {
                inSampleSize = PrintRasterGeometry.sampleSize(bounds.outWidth, bounds.outHeight)
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }
            val decoded = BitmapFactory.decodeFile(source.absolutePath, options)
                ?: throw IOException("Image cannot be decoded")
            val oriented = try {
                check(decoded.width.toLong() * decoded.height <= PrintRasterGeometry.MAX_IMAGE_PIXELS)
                applyExifOrientation(decoded)
            } catch (error: Throwable) { decoded.recycle(); throw error }
            if (oriented !== decoded) decoded.recycle()
            try {
                emit(oriented.width, oriented.height) { bitmap, clip, matrix ->
                    val canvas = Canvas(bitmap)
                    canvas.clipRect(clip)
                    canvas.drawBitmap(oriented, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
                }
            } finally { oriented.recycle() }
        }
    }

    /** Stop on the first mark in either the selected or nominal raster.
     * The two checks share one PDF render, including its clip and margins. */
    internal fun isBlankPrintPage(pageIndex: Int, plan: JobSpecification, cancelled: () -> Boolean): Boolean {
        require(overview.format == DocumentFormat.PDF && plan.pagesPerSheet == 1 && !plan.manualDuplex)
        class NonBlank : RuntimeException()
        return try {
            forEachPrintBand(pageIndex, plan.orientationForPage(pageIndex), plan.contentRotationDegrees,
                cancelled, { _, band -> if (band.any { it != 0.toByte() }) throw NonBlank() },
                preservePdfLayout = plan.layout != com.cryonum.captusbprint.core.DocumentLayout.APP_FIT,
                pdfTileRows = 64, scalePercent = plan.scalePercent, margins = plan.margins,
                tonerSaver = plan.tonerSaver, contrastPercent = plan.contrastPercent,
                includeNominalForBlankCheck = true)
            true
        } catch (_: NonBlank) { false }
    }

    /** Compose a portrait A4 sheet directly at 600 dpi, in bounded tiles.
     * Each source page stays within its own cell; the incomplete last group is blank.
     * No full ARGB sheet or intermediate PDF is allocated. */
    fun forEachNUpBand(group: List<Int>, pagesPerSheet: Int, cancelled: () -> Boolean,
                      consumer: (Int, ByteArray) -> Unit,
                      pdfTileRows: Int = RasterMemoryPolicy.pdfRows(false, Runtime.getRuntime().maxMemory()),
                      tonerSaver: Boolean = false, contrastPercent: Int = 100,
                      margins: com.cryonum.captusbprint.core.PrintMargins? = null) {
        check(!closed && overview.format == DocumentFormat.PDF && preparedPdfLayout == null)
        require(pagesPerSheet in setOf(2, 4, 8) && group.size in 1..pagesPerSheet &&
            group.distinct().size == group.size && group.all { it in 0 until overview.pageCount })
        val columns = if (pagesPerSheet == 2) 1 else 2
        val rows = pagesPerSheet / columns
        require(pdfTileRows in setOf(64, 256))
        val tileRows = pdfTileRows
        val printable = A4PageGeometry.printableBox(Orientation.PORTRAIT, margins)
        val width = CaptTestPage.WIDTH
        val height = CaptTestPage.HEIGHT
        val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try { PdfRenderer(descriptor) } catch (error: Throwable) {
            descriptor.close(); throw error
        }
        renderer.use { pdf ->
            val tile = Bitmap.createBitmap(width, tileRows, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(width * 64)
            try {
                for (y in 0 until height step tileRows) {
                    if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
                    val lines = minOf(tileRows, height - y)
                    tile.eraseColor(Color.WHITE)
                    group.forEachIndexed { index, sourceIndex ->
                        val column = index % columns
                        val row = index / columns
                        val left = (printable.left + printable.width * column / columns).toInt() + 24
                        val right = (printable.left + printable.width * (column + 1) / columns).toInt() - 24
                        val top = (printable.top + printable.height * row / rows).toInt() + 24
                        val bottom = (printable.top + printable.height * (row + 1) / rows).toInt() - 24
                        if (bottom <= y || top >= y + lines) return@forEachIndexed
                        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
                        pdf.openPage(sourceIndex).use { page ->
                            val factor = minOf((right-left).toFloat() / page.width, (bottom-top).toFloat() / page.height)
                            val w = page.width * factor
                            val h = page.height * factor
                            val x = (left + right - w) / 2f
                            val t = (top + bottom - h) / 2f - y
                            val matrix = sourceToDestination(page.width, page.height, RectF(x, t, x+w, t+h), 0)
                            page.render(tile, Rect(left, maxOf(0, top-y), right, minOf(lines, bottom-y)),
                                matrix, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        }
                    }
                    for (offset in 0 until lines step 64) {
                        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
                        val bandLines = minOf(64, lines-offset)
                        tile.getPixels(pixels, 0, width, 0, offset, width, bandLines)
                        consumer(y+offset, MonochromeBands.packArgb(
                            if (bandLines == 64) pixels else pixels.copyOf(width*bandLines),
                            width, y+offset, bandLines, tonerSaver = tonerSaver, contrastPercent = contrastPercent))
                    }
                }
            } finally { tile.recycle() }
        }
    }

    /** Preview samples the actual PRINT-mode monochrome raster, including paper rotation. */
    fun renderPrintPreview(pageIndex: Int, orientation: Orientation, rotation: Int,
        cancelled: () -> Boolean): Bitmap =
        renderLayoutPreview(pageIndex, orientation, rotation, listOf(pageIndex), 1, 0, cancelled = cancelled)

    fun renderLayoutPreview(pageIndex: Int, orientation: Orientation, rotation: Int,
        group: List<Int>, pagesPerSheet: Int, scalePercent: Int,
        lowMemory: Boolean = false, tonerSaver: Boolean = false, contrastPercent: Int = 100,
        margins: com.cryonum.captusbprint.core.PrintMargins? = null, cancelled: () -> Boolean): Bitmap {
        val tileRows = RasterMemoryPolicy.pdfRows(lowMemory, Runtime.getRuntime().maxMemory())
        val raw = ByteArray(620 * 7016)
        val accept: (Int, ByteArray) -> Unit = { y, band -> band.copyInto(raw, y * 620) }
        if (pagesPerSheet > 1) forEachNUpBand(group, pagesPerSheet, cancelled, accept, pdfTileRows = tileRows, tonerSaver = tonerSaver, contrastPercent = contrastPercent, margins = margins)
        else forEachPrintBand(pageIndex, orientation, rotation, cancelled, accept,
            preservePdfLayout = preparedPdfLayout != null, pdfTileRows = tileRows, scalePercent = scalePercent, tonerSaver = tonerSaver, contrastPercent = contrastPercent, margins = margins)
        val landscape = orientation == Orientation.LANDSCAPE
        val logicalWidth = if (landscape) 7016 else 4960
        val logicalHeight = if (landscape) 4960 else 7016
        val size = PreviewSizing.fit(logicalWidth, logicalHeight)
        // API 29 devices may have only a 16 MiB managed heap. Keep the
        // packed print raster and one scanline, not a second full ARGB image.
        val row = IntArray(size.first)
        val preview = Bitmap.createBitmap(size.first, size.second, Bitmap.Config.ARGB_8888)
        try {
            for (y in 0 until size.second) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
                val ly = (y.toLong() * logicalHeight / size.second).toInt()
                for (x in 0 until size.first) {
                    val lx = (x.toLong() * logicalWidth / size.first).toInt()
                    val px = if (landscape) 4959 - ly else lx
                    val py = if (landscape) lx else ly
                    row[x] = if ((raw[py * 620 + px / 8].toInt() and
                            (0x80 ushr (px and 7))) != 0) Color.BLACK else Color.WHITE
                }
                preview.setPixels(row, 0, size.first, 0, y, size.first, 1)
            }
            return preview
        } catch (error: Throwable) {
            preview.recycle()
            throw error
        }
    }

    fun renderPreparedPrintPreview(pageIndex: Int, cancelled: () -> Boolean): Bitmap =
        renderPreparedPrintPreview(pageIndex, false, 100, cancelled)
    fun renderPreparedPrintPreview(pageIndex: Int, tonerSaver: Boolean, contrastPercent: Int = 100, cancelled: () -> Boolean): Bitmap =
        renderLayoutPreview(pageIndex, requireNotNull(preparedPdfLayout).orientations[pageIndex], 0,
            listOf(pageIndex), 1, 0, tonerSaver = tonerSaver, contrastPercent = contrastPercent, cancelled = cancelled)

    /** Affine source-to-A4 mapping, identical for PDF and decoded image content.
     * 90 degrees clockwise: (x,y) -> (H-y,x), then FIT into target.
     */
    private fun sourceToDestination(sourceWidth: Int, sourceHeight: Int,
                                    target: RectF, rotation: Int): Matrix {
        require(sourceWidth > 0 && sourceHeight > 0)
        val values = if (rotation == 90) {
            floatArrayOf(0f, -target.width() / sourceHeight, target.right,
                target.height() / sourceWidth, 0f, target.top, 0f, 0f, 1f)
        } else {
            require(rotation == 0)
            floatArrayOf(target.width() / sourceWidth, 0f, target.left,
                0f, target.height() / sourceHeight, target.top, 0f, 0f, 1f)
        }
        return Matrix().apply { setValues(values) }
    }

    private fun PageBox.asRectF() = RectF(
        left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()
    )

    private fun applyExifOrientation(bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            ExifInterface(source).getAttributeInt(ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val transform = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> transform.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                transform.setRotate(90f)
                transform.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> transform.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                transform.setRotate(270f)
                transform.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> transform.setRotate(270f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height,
            transform, true)
    }

    override fun close() {
        closed = true
        source.delete()
    }
}


/** Lower tile height preserves 600 dpi and bit ordering. */
internal object RasterMemoryPolicy {
    fun pdfRows(forceLow: Boolean, heapBytes: Long): Int = if (forceLow || heapBytes < 64L * 1024 * 1024) 64 else 256
}
