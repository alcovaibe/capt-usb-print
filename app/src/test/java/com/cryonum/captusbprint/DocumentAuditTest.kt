package com.cryonum.captusbprint

import com.cryonum.captusbprint.core.CaptTestPage
import com.cryonum.captusbprint.core.JobSpecification
import com.cryonum.captusbprint.core.Orientation
import com.cryonum.captusbprint.core.PageParity
import com.cryonum.captusbprint.document.PreviewRaster
import com.cryonum.captusbprint.office.OfficeReview
import com.cryonum.captusbprint.office.PreviewTileBudget
import org.junit.Assert.*
import org.junit.Test

class DocumentAuditTest {
    private val raw = ByteArray(CaptTestPage.LINE_BYTES * CaptTestPage.HEIGHT)

    private fun mark(x: Int, y: Int) {
        val n = y * CaptTestPage.LINE_BYTES + x / 8
        raw[n] = (raw[n].toInt() or (0x80 ushr (x % 8))).toByte()
    }

    @Test fun linesBetweenSamplesSurviveInBothOrientationsAndLeaveTheRasterUnchanged() {
        // Old sampling skipped physical rows 1000..1003. A one-dot minus sign
        // and a one-dot table border must both affect the reduced preview.
        for (x in 900..1200) mark(x, 1000)
        for (y in 700..1200) mark(950, y)
        val before = raw.clone()
        for (landscape in listOf(false, true)) {
            val view = PreviewRaster(raw, landscape)
            val row = IntArray(view.width)
            var shaded = 0
            for (y in 0 until view.height) {
                view.row(y, row)
                shaded += row.count { it and 255 in 1..254 }
            }
            assertTrue("lost thin marks on rotation", shaded >= 150)
        }
        assertArrayEquals(before, raw)
    }

    @Test fun oneToOneDetailPreservesEdgesBitOrderAndPaperRotation() {
        mark(0, 0)
        mark(7, 0)
        mark(4959, 0)
        mark(4959, 7015)
        fun row(landscape: Boolean, focus: Float, y: Int): IntArray {
            val crop = PreviewRaster(raw, landscape, focus to focus)
            assertEquals(256, crop.width)
            assertEquals(256, crop.height)
            return IntArray(crop.width).also { crop.row(y, it) }
        }
        val start = row(false, 0f, 0)
        assertEquals(0xff000000.toInt(), start[0])
        assertEquals(-1, start[1])
        assertEquals(0xff000000.toInt(), start[7])
        assertEquals(0xff000000.toInt(), row(false, 1f, 255)[255])
        assertEquals(0xff000000.toInt(), row(true, 0f, 0)[0])
        assertEquals(-1, row(true, 0f, 1)[0])
    }

    @Test fun officePressureShrinksOnceAndNeverRetriesCancellationOrWorkerFailure() {
        val passes = mutableListOf<Boolean>()
        var pressure = false
        fun preview(force: Boolean) = PreviewTileBudget.render(force, { pressure }) { small, check ->
            passes += small
            pressure = true
            check()
            small
        }
        assertTrue(preview(true))
        assertEquals(listOf(true), passes)
        passes.clear()
        pressure = false
        assertTrue(preview(false))
        assertEquals(listOf(false, true), passes)
        for (error in listOf(java.io.IOException(), java.util.concurrent.CancellationException())) {
            passes.clear()
            val failure = runCatching {
                PreviewTileBudget.render<Unit>(false, { false }) { small, _ ->
                    passes += small
                    throw error
                }
            }.exceptionOrNull()
            assertSame(error, failure)
            assertEquals(listOf(false), passes)
        }
    }

    @Test fun officeDialogUsesActualOrderAndRevalidatesAgainstTheNewConversion() {
        val pages = List(8) { Orientation.PORTRAIT }
        val reverse = JobSpecification.preparedPdf(pages, "3-5", 2, reverse = true)
        assertEquals("5–3", OfficeReview.selectedPages(reverse.pageIndices))
        assertEquals(6, reverse.outputPageOrder.size)
        val odd = JobSpecification.preparedPdf(pages, "3-7", 1, parity = PageParity.ODD)
        assertEquals("3, 5, 7", OfficeReview.selectedPages(odd.pageIndices))
        assertThrows(IllegalArgumentException::class.java) {
            JobSpecification.preparedPdf(pages.take(4), "3-5", 2)
        }
    }
}
