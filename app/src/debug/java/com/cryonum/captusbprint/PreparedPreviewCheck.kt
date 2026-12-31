package com.cryonum.captusbprint

import kotlin.math.roundToInt

/** Independent reference for the synthetic A4 PRINT raster. No Android or preview code. */
internal object PreparedPreviewCheck {
    class Mismatch(x: Int, y: Int, expected: Int, actual: Int) : IllegalStateException(
        "pixel=($x,$y) expected=${expected.toUInt().toString(16)} actual=${actual.toUInt().toString(16)}"
    )

    fun verify(raw: ByteArray, landscape: Boolean, width: Int, height: Int,
               readRow: (Int, IntArray) -> Unit) {
        check(raw.size == 620 * 7016)
        check(width == (if (landscape) 1600 else 1131) && height == (if (landscape) 1131 else 1600))
        val dotsWide = if (landscape) 7016 else 4960
        val dotsHigh = if (landscape) 4960 else 7016

        // Scatter each source dot into its cell, independently of PreviewRaster's
        // destination rectangles. Invert floor(i * dots / pixels) at the right edge.
        val column = IntArray(dotsWide) { ((it + 1) * width - 1) / dotsWide }
        val ink = IntArray(width)
        val count = IntArray(width)
        val row = IntArray(width)
        var sourceY = 0
        var sawMixedCell = false
        for (y in 0 until height) {
            ink.fill(0)
            count.fill(0)
            while (sourceY < dotsHigh && ((sourceY + 1) * height - 1) / dotsHigh == y) {
                var bit = if (landscape) 4959 - sourceY else sourceY * 4960
                val step = if (landscape) 4960 else 1
                for (x in column) {
                    if (raw[bit / 8].toInt() and (0x80 ushr (bit % 8)) != 0) ink[x]++
                    count[x]++
                    bit += step
                }
                sourceY++
            }
            readRow(y, row)
            for (x in row.indices) {
                val gray = 255 - (255.0 * ink[x] / count[x]).roundToInt()
                val expected = (0xff shl 24) or (gray shl 16) or (gray shl 8) or gray
                if (row[x] != expected) throw Mismatch(x, y, expected, row[x])
                if (gray in 1..254) sawMixedCell = true
            }
        }
        check(sourceY == dotsHigh && sawMixedCell)
    }
}
