package com.cryonum.captusbprint.document

import com.cryonum.captusbprint.core.CaptTestPage

/**
 * Read-only view of the one-bit print raster. Integer bin boundaries partition every dot
 * exactly once. Density is computed before display scaling, with one scanline of scratch.
 */
internal class PreviewRaster(
    private val raw: ByteArray,
    private val landscape: Boolean,
    focus: Pair<Float, Float>? = null,
    private val firstRow: Int = 0
) {
    private val pageWidth = if (landscape) CaptTestPage.HEIGHT else CaptTestPage.WIDTH
    private val pageHeight = if (landscape) CaptTestPage.WIDTH else CaptTestPage.HEIGHT
    private val size = if (focus == null) PreviewSizing.fit(pageWidth, pageHeight) else DETAIL to DETAIL
    val width = size.first
    val height = size.second
    private val left = start(focus?.first, pageWidth)
    private val top = start(focus?.second, pageHeight)
    private val spanX = if (focus == null) pageWidth else DETAIL
    private val spanY = if (focus == null) pageHeight else DETAIL

    init {
        require((firstRow == 0 && raw.size == CaptTestPage.LINE_BYTES * CaptTestPage.HEIGHT) ||
            (focus != null && firstRow == (if (landscape) left else top) &&
                raw.size == CaptTestPage.LINE_BYTES * DETAIL))
    }

    fun row(y: Int, output: IntArray) {
        require(y in 0 until height && output.size == width)
        val y0 = top + y * spanY / height
        val y1 = top + (y + 1) * spanY / height
        var x0 = left
        for (x in 0 until width) {
            val x1 = left + (x + 1) * spanX / width
            var black = 0
            for (ly in y0 until y1) for (lx in x0 until x1) {
                val px = if (landscape) CaptTestPage.WIDTH - 1 - ly else lx
                val py = if (landscape) lx else ly
                val bits = raw[(py - firstRow) * CaptTestPage.LINE_BYTES + px / 8].toInt()
                black += (bits ushr (7 - (px and 7))) and 1
            }
            val dots = (x1 - x0) * (y1 - y0)
            val tone = 255 - (255 * black + dots / 2) / dots
            output[x] = 0xff000000.toInt() or (tone * 0x010101)
            x0 = x1
        }
    }

    /** A detail crop needs just 256 physical rows. Retain the full packed row
     * so bit offsets stay identical to the printer, even across a band boundary. */
    class Input(private val landscape: Boolean, private val focus: Pair<Float, Float>?) {
        private val top = start(if (landscape) focus?.first else focus?.second, CaptTestPage.HEIGHT)
        private val rows = if (focus == null) CaptTestPage.HEIGHT else DETAIL
        private val bytes = ByteArray(CaptTestPage.LINE_BYTES * rows)

        fun accept(y: Int, band: ByteArray) {
            val offset = (y - top) * CaptTestPage.LINE_BYTES
            val begin = maxOf(0, -offset)
            val end = minOf(band.size, bytes.size - offset)
            if (begin < end) band.copyInto(bytes, offset + begin, begin, end)
        }

        fun raster() = PreviewRaster(bytes, landscape, focus, top)
    }

    companion object {
        const val DETAIL = 256
        private fun start(fraction: Float?, extent: Int): Int {
            if (fraction == null) return 0
            require(fraction in 0f..1f)
            return ((fraction * extent).toInt() - DETAIL / 2).coerceIn(0, extent - DETAIL)
        }
    }
}
