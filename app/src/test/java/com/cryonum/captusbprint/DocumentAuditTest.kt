package com.cryonum.captusbprint

import com.cryonum.captusbprint.core.CaptTestPage
import com.cryonum.captusbprint.core.JobSpecification
import com.cryonum.captusbprint.core.Orientation
import com.cryonum.captusbprint.core.PageParity
import com.cryonum.captusbprint.document.ImportHandoff
import com.cryonum.captusbprint.document.PdfRequestSequence
import com.cryonum.captusbprint.document.PdfTileShape
import com.cryonum.captusbprint.document.PreviewRaster
import com.cryonum.captusbprint.office.OfficeReview
import com.cryonum.captusbprint.office.PreviewTileBudget
import org.junit.Assert.*
import org.junit.Test

class DocumentAuditTest {
    private val raw = ByteArray(CaptTestPage.LINE_BYTES * CaptTestPage.HEIGHT)

    @Test fun rotatedImportHasExactlyOneOwnerEvenWhenCompletionPrecedesRestart() {
        val discarded = mutableListOf<Int>()
        val delivered = mutableListOf<Int>()
        val handoff = ImportHandoff<Int> { discarded.add(it) }
        handoff.attach { fail("old screen received completion") }
        handoff.detach()
        handoff.complete(1)
        assertTrue(delivered.isEmpty())
        handoff.attach { delivered.add(it) }
        handoff.attach { fail("repeated delivery") }
        handoff.cancel()
        assertEquals(listOf(1), delivered)
        assertTrue(discarded.isEmpty())
    }

    @Test fun closingAnImportDiscardsBothWaitingAndLateSnapshotsExactlyOnce() {
        val discarded = mutableListOf<Int>()
        val waiting = ImportHandoff<Int> { discarded.add(it) }
        waiting.complete(1)
        waiting.cancel()
        waiting.cancel()
        waiting.attach { fail("consumed a cancelled import") }
        val running = ImportHandoff<Int> { discarded.add(it) }
        running.attach { fail("delivered after cancellation") }
        running.cancel()
        assertTrue(running.cancelled)
        running.complete(2)
        assertEquals(listOf(1, 2), discarded)
    }

    @Test fun pdfMappingRequiresMatchingStrideAndRejectsOversizeOrOverflow() {
        val tall = PdfTileShape(64, 128)
        val wide = PdfTileShape(128, 64)
        assertNotEquals(wide, tall)
        assertEquals(wide.byteCount, tall.byteCount)
        assertEquals(4960 * 256 * 4, PdfTileShape(4960, 256).byteCount)
        for ((width, height) in listOf(0 to 1, 1 to 0, -1 to 8, 4960 to 2200,
            1 to 2201, 4961 to 1, Int.MAX_VALUE to Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { PdfTileShape(width, height) }
        }
    }

    @Test fun delayedBinderReplyCannotMatchANewerTileOfTheSameCommand() {
        val requests = PdfRequestSequence()
        val commands = listOf(1, 2, 3, 3, 3, 5, 2, 3)
        val tickets = commands.map(requests::next)
        assertEquals(commands, tickets.map { PdfRequestSequence.command(it) })
        assertEquals(commands.size, tickets.toSet().size)
        assertThrows(IllegalArgumentException::class.java) { requests.next(16) }
    }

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

    @Test fun croppedStripStorageMatchesFullRasterAcrossUnalignedBandsAndLastPartialStrip() {
        java.util.Random(1).nextBytes(raw)
        for (landscape in listOf(false, true)) {
            for (focus in listOf(0f to 0f, .35f to .71f, 1f to 1f)) {
                val reference = PreviewRaster(raw, landscape, focus)
                val input = PreviewRaster.Input(landscape, focus)
                for (y in 0 until CaptTestPage.HEIGHT step 64) {
                    val band = raw.copyOfRange(y * CaptTestPage.LINE_BYTES,
                        minOf(y + 64, CaptTestPage.HEIGHT) * CaptTestPage.LINE_BYTES)
                    input.accept(y, band)
                }
                val result = input.raster()
                val a = IntArray(reference.width)
                val b = IntArray(result.width)
                repeat(reference.height) { y ->
                    reference.row(y, a)
                    result.row(y, b)
                    assertArrayEquals(a, b)
                }
            }
        }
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
