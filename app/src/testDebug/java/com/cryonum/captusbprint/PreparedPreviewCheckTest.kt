package com.cryonum.captusbprint

import com.cryonum.captusbprint.document.PreviewRaster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PreparedPreviewCheckTest {
    private fun fixture(landscape: Boolean): ByteArray {
        val raw = ByteArray(620 * 7016)
        fun mark(x: Int, y: Int) {
            val n = y * 620 + x / 8
            raw[n] = (raw[n].toInt() or (0x80 ushr (x % 8))).toByte()
        }
        // The PDF rectangle's bottom edge at (38,133) covers the first 5 of 20 dots.
        // A separate dot in (1,0) misses the upper-left sample entirely.
        if (landscape) {
            for (y in 166..170) mark(4376, y)
            mark(4957, 6)
        } else {
            for (x in 166..170) mark(x, 583)
            mark(6, 2)
        }
        return raw
    }

    @Test fun exactEdgeAndSingleDotShadesSurviveBothOrientations() {
        for (landscape in listOf(false, true)) {
            val raw = fixture(landscape)
            val preview = PreviewRaster(raw, landscape)
            PreparedPreviewCheck.verify(raw, landscape, preview.width, preview.height) { y, row ->
                preview.row(y, row)
                if (y == 0) assertEquals(0xffefefef.toInt(), row[1])
                if (y == 133) assertEquals(0xffbfbfbf.toInt(), row[38])
            }
        }
    }

    @Test fun evenOneWrongChannelOrASkippedDotFailsTheSmokeCheck() {
        val raw = fixture(false)
        val preview = PreviewRaster(raw, false)
        for (wrong in intArrayOf(0xffefefee.toInt(), 0xffffffff.toInt(), 0xff000000.toInt())) {
            val error = assertThrows(PreparedPreviewCheck.Mismatch::class.java) {
                PreparedPreviewCheck.verify(raw, false, preview.width, preview.height) { y, row ->
                    preview.row(y, row)
                    if (y == 0) row[1] = wrong
                }
            }
            assertEquals("pixel=(1,0) expected=ffefefef actual=${wrong.toUInt().toString(16)}", error.message)
        }
    }
}
