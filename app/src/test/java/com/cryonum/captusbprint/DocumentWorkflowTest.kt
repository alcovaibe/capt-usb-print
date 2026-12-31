package com.cryonum.captusbprint

import com.cryonum.captusbprint.core.JobSpecification
import com.cryonum.captusbprint.core.Orientation
import com.cryonum.captusbprint.core.PageParity
import com.cryonum.captusbprint.document.HeldHandoff
import com.cryonum.captusbprint.document.MonochromeBands
import com.cryonum.captusbprint.document.PreviewGroup
import com.cryonum.captusbprint.office.OfficeFailure
import com.cryonum.captusbprint.office.OfficeReview
import com.cryonum.captusbprint.office.OfficeStartupGate
import com.cryonum.captusbprint.office.queueFailure
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class DocumentWorkflowTest {
    @Test fun onlyOriginalVisibleOwnerMayActivateHeldCopies() {
        assertEquals(HeldHandoff.CONTINUE, HeldHandoff.decide(true, true, true, true))
        assertEquals(HeldHandoff.CANCEL_AND_UNLOCK, HeldHandoff.decide(true, true, false, false))
        // Home, then return before the delayed worker response.
        assertEquals(HeldHandoff.CANCEL_AND_UNLOCK, HeldHandoff.decide(true, true, true, false))
        assertEquals(HeldHandoff.DISCARD_STALE, HeldHandoff.decide(false, true, false, false))
        assertEquals(HeldHandoff.DISCARD_STALE, HeldHandoff.decide(true, false, true, true))
    }

    @Test fun oldProcessMustExitBeforeCleanupAndNewOwnersAreNeverSwept() {
        val gate = OfficeStartupGate()
        var sweeps = 0
        fun attempt(running: Boolean?, success: Boolean) = gate.check({ running }, { sweeps++; success })
        assertEquals(OfficeFailure.STARTUP_UNKNOWN, attempt(null, true))
        assertEquals(OfficeFailure.STARTUP_WORKER_ACTIVE, attempt(true, true))
        assertEquals(0, sweeps)
        assertFalse(gate.ready)
        assertEquals(OfficeFailure.STARTUP_CLEANUP_FAILED, attempt(false, false))
        assertFalse(gate.ready)
        assertNull(attempt(false, true))
        assertTrue(gate.ready)
        assertNull(gate.check({ error("checked after admission") }, { error("cleaned live previews") }))
        assertEquals(2, sweeps)
    }

    @Test fun blankScanConservativelyCombinesSelectedAndNominalDots() {
        // Eight pixels wide so each row is byte-aligned. Two adjacent Bayer cells.
        for (gray in listOf(0, 120, 237, 247, 248, 250, 254, 255)) {
            val pixels = IntArray(32) { (0xff shl 24) or (gray * 0x010101) }
            val nominal = MonochromeBands.packArgb(pixels, 8, 64, 4)
            for (contrast in listOf(50, 100, 200)) for (toner in listOf(false, true)) {
                val selected = MonochromeBands.packArgb(pixels, 8, 64, 4,
                    tonerSaver = toner, contrastPercent = contrast)
                val checked = MonochromeBands.packArgb(pixels, 8, 64, 4,
                    tonerSaver = toner, contrastPercent = contrast, includeNominalForBlankCheck = true)
                val expected = ByteArray(4) { (nominal[it].toInt() or selected[it].toInt()).toByte() }
                assertArrayEquals(expected, checked)
                if (gray == 250 && contrast == 50 && !toner) {
                    assertArrayEquals(ByteArray(4), nominal)
                    assertEquals(8, checked.sumOf { (it.toInt() and 255).countOneBits() })
                }
                if (gray == 255) assertArrayEquals(ByteArray(4), checked)
                if (gray == 247 && contrast == 200) {
                    assertArrayEquals(ByteArray(4), selected)
                    assertTrue(checked.any { it != 0.toByte() })
                }
            }
        }
    }

    @Test fun previewArrowsUseSpoolKeysEvenForIncompleteOrReversedSheets() {
        for ((pages, n) in listOf(4 to 2, 5 to 4, 9 to 8)) for (reverse in listOf(false, true)) {
            val plan = JobSpecification.create(pages, "", 2, reverse = reverse, pagesPerSheet = n)
            val first = PreviewGroup.forPage(plan, plan.outputPageOrder.first())
            assertEquals(2, first.total)
            assertNull(first.previous)
            assertEquals(plan.sheetGroups.first(), first.pages)
            val second = PreviewGroup.forPage(plan, requireNotNull(first.next))
            assertEquals(1, second.position)
            assertNull(second.next)
            assertEquals(plan.sheetGroups.last(), second.pages)
            assertEquals(first, PreviewGroup.forPage(plan, requireNotNull(second.previous)))
            assertEquals(first, PreviewGroup.forPage(plan, first.pages.last()))
            assertEquals(plan.pageIndices, first.pages + second.pages)
        }
    }

    @Test fun sheetLabelsNeverImplyThatFilteredPagesArePresent() {
        val plan = JobSpecification.create(9, "2-8", 1, parity = PageParity.ODD,
            reverse = true, pagesPerSheet = 2)
        val first = PreviewGroup.forPage(plan, 0)
        assertEquals("7, 5", first.pageNumbers)
        assertEquals("3", PreviewGroup.forPage(plan, requireNotNull(first.next)).pageNumbers)
        assertEquals("1–2", PreviewGroup.forPage(JobSpecification.create(2, "", 1, pagesPerSheet = 2), 0).pageNumbers)
    }

    @Test fun officeReviewHasSeparateRecoveryActionsAndPreservesThePlan() {
        val plan = JobSpecification.preparedPdf(List(6) { Orientation.PORTRAIT }, "3-5", 2, reverse = true)
        val first = plan.outputPageOrder.first()
        assertEquals(4, first)
        assertEquals(OfficeReview.SHOW_FIRST, OfficeReview.state(false, true, false, true, first, 5, true))
        assertEquals(OfficeReview.ACKNOWLEDGE, OfficeReview.state(false, true, false, true, first, first, false))
        assertEquals(OfficeReview.READY, OfficeReview.state(false, true, false, true, first, first, true))
        assertEquals(OfficeReview.RETRY_RENDER, OfficeReview.state(false, true, true, false, first, first, true))
        assertEquals(OfficeReview.RETRY_CONVERSION, OfficeReview.state(false, false, false, false, null, first, false))
        assertEquals(OfficeReview.WAIT, OfficeReview.state(true, true, false, true, first, first, true))
        assertEquals(OfficeReview.INVALID_PLAN, OfficeReview.state(false, true, false, true, null, first, true))
    }

    @Test fun queueRefusalCodesAreNeverReportedAsConversionFailures() {
        assertEquals(OfficeFailure.QUEUE_DUPLICATE, queueFailure(IllegalStateException("DUPLICATE_PRINT_INTENT")))
        assertEquals(OfficeFailure.QUEUE_DUPLICATE, queueFailure(IllegalStateException("DUPLICATE_SUBMISSION")))
        assertEquals(OfficeFailure.QUEUE_FULL, queueFailure(IllegalStateException("Queue full")))
        assertEquals(OfficeFailure.QUEUE_STORAGE_LIMIT, queueFailure(IllegalStateException("QUEUE_STORAGE_LIMIT")))
        assertEquals(OfficeFailure.CANCELLED, queueFailure(CancellationException()))
        assertEquals(OfficeFailure.QUEUE_FAILED, queueFailure(IllegalStateException("private random detail")))
    }
}
