package com.cryonum.captusbprint

import com.cryonum.captusbprint.core.DocumentContinuation
import com.cryonum.captusbprint.core.JobSpecification
import com.cryonum.captusbprint.document.PreparedCaptPage
import com.cryonum.captusbprint.core.CaptFrame
import com.cryonum.captusbprint.core.CaptJobProtocol as P
import com.cryonum.captusbprint.core.CaptTestPage
import com.cryonum.captusbprint.document.PreparedPdfCaptPageBuilder
import com.cryonum.captusbprint.usb.CaptDocumentPrintEngine
import com.cryonum.captusbprint.usb.CaptSheetPhase
import com.cryonum.captusbprint.usb.CaptPdfBatchPrintEngine
import com.cryonum.captusbprint.usb.CaptTestPrintResult
import com.cryonum.captusbprint.usb.PdfBatchSession
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

private typealias Printer = VirtualCaptPrinter

class PdfBatchEngineTest {
    private val sheet by lazy {
        PreparedPdfCaptPageBuilder.prepare(
            produceBands = { accept ->
                var y = 0
                while (y < CaptTestPage.HEIGHT) {
                    val lines = minOf(64, CaptTestPage.HEIGHT - y)
                    accept(y, ByteArray(620 * lines))
                    y += lines
                }
            },
            encode = { _, _, _, _ -> byteArrayOf(17) }
        )
    }

    private fun run(printer: Printer, pages: Int = 3,
                    cancelled: () -> Boolean = { false },
                    progress: (String) -> Unit = {},
                    checkpoint: (CaptTestPrintResult) -> Unit = {}): CaptTestPrintResult {
        var millis = 0L
        return CaptDocumentPrintEngine.runPrepared(List(pages) { sheet }, cancelled,
            progress, checkpoint, { printer }, { millis }, { millis += it })
    }

    @Test fun waitingBeginsBeforeCounterAcknowledgementAndResetsBetweenSheets() {
        var clock = 0L
        val printer = Printer()
        val events = mutableListOf<String>()
        val result = CaptDocumentPrintEngine.runPrepared(listOf(sheet, sheet), { false },
            checkpoint = { events.add("ACK_" + it.printerConfirmedPages) },
            openSession = { printer }, now = { clock }, pause = { clock += it },
            onSheetPhase = {
                if (it == CaptSheetPhase.WAITING_CONFIRMATION) assertTrue(printer.starts.isNotEmpty())
                events.add(it.name)
            })
        assertEquals("printer_counter_confirmed", result.outcome)
        assertEquals(listOf("TRANSMITTING", "WAITING_CONFIRMATION", "ACK_1",
            "TRANSMITTING", "WAITING_CONFIRMATION", "ACK_2"), events)
    }

    @Test fun generalOneAndTenSheetJobsKeepExactCountsAndOneReservation() {
        for (pages in listOf(1, 10)) {
            val printer = Printer()
            val result = run(printer, pages)
            assertEquals(result.trace.joinToString("\n"), "printer_counter_confirmed", result.outcome)
            assertEquals(pages, result.printerConfirmedPages)
            assertEquals((1..pages).toList(), printer.starts)
            assertEquals(if (pages == 1) listOf(1,6) else listOf(1,2,6), printer.flags)
            assertEquals(1, printer.commands.count { it == P.RESERVE_UNIT })
        }
    }

    @Test fun syntheticLargeJobsPreserveAllSheetNumbersAcrossTheEightBitBoundary() {
        for (pages in listOf(151, 500)) {
            val printer = Printer()
            val checkpoints = ArrayList<Int?>()
            val result = run(printer, pages, checkpoint = { checkpoints.add(it.printerConfirmedPages) })
            assertEquals(result.trace.joinToString("\n"), "printer_counter_confirmed", result.outcome)
            assertEquals(pages, result.printerConfirmedPages)
            assertEquals((1..pages).toList(), printer.starts)
            assertEquals((1..pages).toList(), checkpoints)
            assertEquals(listOf(1, 2, 6), printer.flags)
            assertEquals(1, printer.commands.count { it == P.RESERVE_UNIT })
            assertEquals(1, printer.commands.count { it == P.RELEASE_UNIT })
        }
    }

    @Test fun thousandPageDocumentHasExactOrderAcrossAdaptiveBatches() {
        val plan = JobSpecification.create(1000,"",1)
        for (limit in listOf(1,4,8,16)) {
            var base=0
            var batches=0
            val visited=ArrayList<Int>()
            while(base<1000) {
                val order=DocumentContinuation.segment(plan,base,true,limit)
                assertTrue(order.size in 1..limit)
                // Use the real CAPT sequence against the deterministic simulator.
                val printer=Printer()
                val result=run(printer,order.size)
                assertEquals(result.trace.joinToString("\n"),"printer_counter_confirmed",result.outcome)
                assertEquals((1..order.size).toList(),printer.starts)
                assertEquals(1,printer.commands.count { it==P.RESERVE_UNIT })
                assertEquals(1,printer.commands.count { it==P.RELEASE_UNIT })
                assertEquals(true,result.protocolDiagnostics["releaseAcknowledged"])
                visited.addAll(order)
                base=DocumentContinuation.totalConfirmed(base,result.printerConfirmedPages,1000)
                batches++
            }
            assertEquals((0..999).toList(),visited)
            assertEquals((1000+limit-1)/limit,batches)
        }
    }

    @Test fun threeSheetsUseOneJobAndOneContinuationIncludingTheThirdCounter() {
        val printer = Printer()
        val saved = ArrayList<Int?>()
        val result = run(printer, checkpoint = { saved.add(it.printerConfirmedPages) })
        assertEquals(result.trace.joinToString("\n"), "printer_counter_confirmed", result.outcome)
        assertEquals(3, result.printerConfirmedPages)
        assertEquals(listOf(1, 2, 3), printer.starts)
        assertEquals(listOf(1, 2, 6), printer.flags)
        assertEquals(listOf(1, 2, 3), saved)
        assertEquals(3, printer.descriptors)
        assertEquals(1, printer.commands.count { it == P.RESERVE_UNIT })
        assertEquals(1, printer.commands.count { it == P.RELEASE_UNIT })
        assertTrue(printer.closed)
    }

    @Test fun twoCopiesReuseOnePreparedPageButProduceExactlyTwoSheets() {
        val printer = Printer()
        val result = run(printer, pages = 2)
        assertEquals(result.trace.joinToString("\n"), "printer_counter_confirmed", result.outcome)
        assertEquals(listOf(1, 2), printer.starts)
        assertEquals(listOf(1, 2, 6), printer.flags)
        assertEquals(2, printer.descriptors)
    }

    @Test fun boundedBufferDrainStartsEachSheetOnlyOnce() {
        val printer = Printer().apply { bufferSlots = 0; drainOnStart = true }
        val result = run(printer)
        assertEquals(result.trace.joinToString("\n"), "printer_counter_confirmed", result.outcome)
        assertEquals(listOf(1, 2, 3), printer.starts)
        assertEquals(listOf(1, 2, 6), printer.flags)
        assertTrue(result.trace.any { it.contains("during bounded buffer drain") })
        assertTrue(printer.closed)
    }

    @Test fun capturedStartupAndPowerDownReplyReachJobStartWithoutInventingAReadyBasicReply() {
        val printer = Printer().apply {
            capturedStartup = true; decoded = 0; completed = 0; powerDownResult = 0x80
        }
        // Only the prefix through SetPowerDown is hardware-captured. Status and
        // page confirmation AFTER that point are synthetic continuation fixtures.
        val result = run(printer, pages = 1)
        assertEquals(result.trace.joinToString("\n"), "printer_counter_confirmed", result.outcome)
        assertEquals(listOf(P.GET_PRINTER_INFO, P.GET_EXTENDED_STATUS, P.RESERVE_UNIT,
            P.SET_POWER_DOWN, P.GET_EXTENDED_STATUS, P.SET_JOB_INFO2), printer.commands.take(6))
        assertFalse(printer.commands.contains(P.GET_BASIC_STATUS))
        assertEquals(1, printer.commands.count { it == P.RESERVE_UNIT })
        assertEquals(1, printer.commands.count { it == P.SET_POWER_DOWN })
        assertEquals(1, result.protocolDiagnostics["reservedJobId"])
        assertEquals(0x80, result.protocolDiagnostics["powerDownResponseWord"])
        assertEquals(listOf(1, 6), printer.flags)
        assertEquals(listOf(1), printer.starts)
        assertTrue(printer.closed)
    }

    @Test fun extendedHardwareErrorStillStopsBeforeReservationAndRaster() {
        val printer = Printer().apply { preflightFault = true }
        val result = run(printer)
        assertEquals("failed_before_print_commands", result.outcome)
        assertEquals("PRINTER_STATUS", result.failureCode)
        assertFalse(printer.commands.contains(P.RESERVE_UNIT))
        assertEquals(0L, result.sentPrintDataBytes)
        assertEquals(0, printer.descriptors)
        assertTrue(printer.closed)
    }

    @Test fun powerDownResponseCannotOverrideAnEngineFaultDuringSetup() {
        val printer = Printer().apply { powerDownResult = 0x80; setupFault = true }
        val result = run(printer)
        assertEquals("unknown_after_print_command", result.outcome)
        assertEquals("PRINTER_STATUS", result.failureCode)
        assertEquals("CONFIGURING_JOB", result.stage)
        assertFalse(printer.commands.contains(P.SET_JOB_INFO2))
        assertFalse(printer.commands.contains(P.RELEASE_UNIT))
        assertEquals(P.GET_EXTENDED_STATUS, printer.commands.last())
        assertEquals(0L, result.sentPrintDataBytes)
        assertEquals(0, printer.descriptors)
        assertEquals(false, result.protocolDiagnostics["releaseAcknowledged"])
    }

    @Test fun inputStatusIsSettledBeforeExactlyOneReservation() {
        val printer = Printer().apply { inputPending = true }
        val result = run(printer, pages = 1)
        assertEquals(result.trace.joinToString("\n"), "printer_counter_confirmed", result.outcome)
        assertTrue(printer.commands.indexOf(P.GET_INPUT_STATUS) < printer.commands.indexOf(P.RESERVE_UNIT))
        val reserveIndex = printer.commands.indexOf(P.RESERVE_UNIT)
        assertEquals(2, printer.commands.take(reserveIndex).count { it == P.GET_EXTENDED_STATUS })
        assertFalse(printer.commands.contains(P.GET_BASIC_STATUS))
        assertEquals(1, printer.commands.count { it == P.RESERVE_UNIT })
        assertEquals(listOf(1), printer.starts)
    }

    @Test fun cancellationDuringReadOnlyReconciliationNeverReserves() {
        var stop = false
        val printer = Printer().apply { onExtended = { stop = true } }
        val result = run(printer, cancelled = { stop })
        assertEquals("cancelled", result.outcome)
        assertFalse(printer.commands.contains(P.RESERVE_UNIT))
        assertEquals(0, printer.descriptors)
        assertTrue(printer.closed)
    }

    @Test fun capturedReserveFailureIsUncertainAndNeverReplayedOrReleased() {
        val printer = Printer().apply { refuseReserve = true }
        val result = run(printer)
        assertEquals(result.trace.joinToString("\n"), "unknown_after_print_command", result.outcome)
        assertEquals("A0 A2 08 00 8C 00 00 00", result.lastStatusFrameHex)
        assertEquals(1, printer.commands.count { it == P.RESERVE_UNIT })
        assertEquals(P.RESERVE_UNIT, printer.commands.last())
        assertEquals(0, printer.descriptors)
        assertTrue(printer.closed)
    }

    @Test fun capturedReserve87AlsoStopsWithoutBorrowingAJobOrSendingPowerConfiguration() {
        val printer = Printer().apply { refuseReserve = true; reserveErrorByte = 0x87 }
        val result = run(printer)
        assertEquals("unknown_after_print_command", result.outcome)
        assertEquals("A0 A2 08 00 87 00 00 00", result.lastStatusFrameHex)
        assertEquals(1, printer.commands.count { it == P.RESERVE_UNIT })
        assertEquals(P.RESERVE_UNIT, printer.commands.last())
        assertNull(result.protocolDiagnostics["reservedJobId"])
        assertEquals(0, printer.descriptors)
    }

    @Test fun cancellationAfterFirstConfirmationAbortsAndReleasesTheKnownLiveJob() {
        val printer = Printer()
        var stop = false
        val result = run(printer, cancelled = { stop }, checkpoint = { stop = true })
        assertEquals(result.trace.joinToString("\n"), "cancelled", result.outcome)
        assertEquals(1, result.printerConfirmedPages)
        assertEquals(1, printer.descriptors)
        assertEquals(listOf(1), printer.starts)
        assertEquals(listOf(1, 4), printer.flags)
        assertEquals(listOf(P.SET_LED_STATUS, P.SET_JOB_INFO2, P.RELEASE_UNIT, P.GET_EXTENDED_STATUS),
            printer.commands.takeLast(4))
        assertEquals(true, result.protocolDiagnostics["abortAcknowledged"])
        assertEquals(true, result.protocolDiagnostics["releaseAcknowledged"])
        assertTrue(printer.closed)
    }

    @Test fun cancellationAfterLastConfirmationUsesNormalEndAndRelease() {
        val printer = Printer(); var stop = false
        val result = run(printer, pages = 1, cancelled = { stop }, checkpoint = { stop = true })
        assertEquals("cancelled", result.outcome)
        assertEquals(listOf(1, 6), printer.flags)
        assertEquals(true, result.protocolDiagnostics["releaseAcknowledged"])
        assertEquals(false, result.protocolDiagnostics["abortAcknowledged"])
    }

    @Test fun cancellationAfterAnAcknowledgedEndDoesNotSendTheEndCommandTwice() {
        var stop = false
        val printer = Printer().apply { onJobFlag = { if (it == 6) stop = true } }
        val result = run(printer, pages = 1, cancelled = { stop })
        assertEquals("cancelled", result.outcome)
        assertEquals(listOf(1, 6), printer.flags)
        assertEquals(1, printer.commands.count { it == P.RELEASE_UNIT })
        assertEquals(true, result.protocolDiagnostics["releaseAcknowledged"])
    }

    @Test fun rejectedCancellationDoesNotPretendThePrinterIsClearedOrGuessARelease() {
        for (command in listOf(P.SET_LED_STATUS, P.SET_JOB_INFO2, P.RELEASE_UNIT)) {
            val printer = Printer(); var stop = false
            val result = run(printer, cancelled = { stop }, checkpoint = {
                printer.rejectAck = command; stop = true
            })
            assertEquals("unknown_after_print_command", result.outcome)
            assertEquals("PRINTER_CLEAR_REQUIRED", result.failureCode)
            assertEquals(false, result.protocolDiagnostics["releaseAcknowledged"])
            assertEquals(command, printer.commands.last())
            assertEquals(1, printer.commands.count { it == P.RESERVE_UNIT })
        }
    }

    @Test fun confirmedRejectedPaperSheetPausesWithoutThirdPageAndKeepsTheFirstCheckpoint() {
        val printer = Printer().apply { rejectedPaperOnPage = 2 }
        val result = run(printer)
        assertEquals(result.trace.joinToString("\n"), "waiting_for_paper", result.outcome)
        assertEquals("PAPER_OUT", result.failureCode)
        assertEquals(1, result.printerConfirmedPages)
        assertEquals(listOf(1), printer.starts)
        assertEquals(2, printer.descriptors)
        assertEquals(listOf(1, 2, 4), printer.flags)
        assertEquals(true, result.protocolDiagnostics["releaseAcknowledged"])
    }

    @Test fun incidentFourthSheetWithActiveDeliveryNeverSendsAbortOrReleaseWhileUnsettled() {
        val printer = Printer().apply { paperAfterStartOnPage = 4; paperDeliveryActive = true }
        val result = run(printer, pages = 151)
        assertEquals("unknown_after_print_command", result.outcome)
        assertEquals("PRINTER_CLEAR_REQUIRED", result.failureCode)
        assertEquals(3, result.printerConfirmedPages)
        assertEquals(listOf(1, 2, 3, 4), printer.starts)
        assertEquals(listOf(1, 2), printer.flags)
        assertFalse(printer.commands.contains(P.RELEASE_UNIT))
        assertEquals(P.GET_EXTENDED_STATUS, printer.commands.last())
        assertTrue(result.trace.any { it.contains("PAPER_DELIVERY_UNSETTLED") })
        assertTrue(printer.closed)
    }
    @Test fun knownPaperBoundaryWithAbortAckAndLostReleaseKeepsManualContinuationOnly() {
        val printer = Printer().apply { rejectedPaperOnPage = 4; failReleaseRead = true }
        val result = run(printer, pages = 151)
        assertEquals("waiting_for_paper", result.outcome)
        assertEquals("PRINTER_CLEAR_REQUIRED", result.failureCode)
        assertEquals(3, result.printerConfirmedPages)
        assertEquals(listOf(1, 2, 3), printer.starts)
        assertEquals(listOf(1, 2, 4), printer.flags)
        assertEquals(1, printer.commands.count { it == P.RELEASE_UNIT })
        assertEquals(P.RELEASE_UNIT, printer.commands.last())
        assertEquals(true, result.protocolDiagnostics["abortAcknowledged"])
        assertEquals(false, result.protocolDiagnostics["releaseAcknowledged"])
        assertTrue(printer.closed)
    }
    @Test fun softCancelBetweenWholeVideoFramesCleansButAPartialWriteNeverAddsCommands() {
        var stop = false
        val clean = Printer()
        val result = run(clean, cancelled = { stop }, progress = {
            if (it.contains("sent strip 1/110")) stop = true
        })
        assertEquals("cancelled", result.outcome)
        assertTrue(result.sentPrintDataBytes > 0)
        assertTrue(clean.starts.isEmpty())
        assertEquals(listOf(1, 4), clean.flags)
        assertEquals(true, result.protocolDiagnostics["releaseAcknowledged"])
        stop = false
        val partial = Printer().apply { disconnectOnPage = 1; onVideo = { stop = true } }
        val unsafe = run(partial, cancelled = { stop })
        assertEquals("unknown_after_print_command", unsafe.outcome)
        assertEquals(listOf(1), partial.flags)
        assertFalse(partial.commands.contains(P.RELEASE_UNIT))
    }

    @Test fun cancellationWaitsForPhysicalDeliveryBeforeAllowingAnotherJob() {
        val printer = Printer().apply { deliveryAfterRelease = 3 }
        var stop = false
        val result = run(printer, cancelled = { stop }, checkpoint = { stop = true })
        assertEquals("cancelled", result.outcome)
        val release = printer.commands.indexOf(P.RELEASE_UNIT)
        assertEquals(List(4) { P.GET_EXTENDED_STATUS }, printer.commands.drop(release + 1))
    }

    @Test fun unconfirmedSecondPageTimesOutWithoutThirdPageOrResend() {
        val printer = Printer().apply { stalledPage = 2 }
        val result = run(printer)
        assertEquals("USB_TIMEOUT", result.failureCode)
        assertTrue((result.protocolDiagnostics["events"] as List<*>).any {
            (it as? Map<*, *>)?.get("primaryFailureCode") == "USB_TIMEOUT"
        })
        assertEquals(result.trace.joinToString("\n"), "unknown_after_print_command", result.outcome)
        assertEquals("PAGE_2_WAITING_CONFIRMATION", result.stage)
        assertEquals(1, result.printerConfirmedPages)
        assertEquals(listOf(1, 2), printer.starts)
        assertEquals(2, printer.descriptors)
        assertTrue(printer.closed)
    }

    @Test fun partialWriteAndPaperLossPreserveFirstSheetAndDoNotReplay() {
        for (paperLoss in listOf(false, true)) {
            val printer = Printer().apply {
                if (paperLoss) noPaperOnPage = 2 else disconnectOnPage = 2
            }
            val result = run(printer)
            assertEquals(result.trace.joinToString("\n"), "unknown_after_print_command", result.outcome)
            assertEquals(1, result.printerConfirmedPages)
            assertEquals(2, printer.descriptors)
            assertEquals(listOf(1), printer.starts)
            assertTrue(printer.closed)
        }
    }

    @Test fun detachAtControlExchangeNeverRetriesOrAdvancesPastUnknownBoundary() {
        for (command in listOf(P.GET_PRINTER_INFO,P.RESERVE_UNIT,P.SET_POWER_DOWN,
            P.SET_JOB_INFO2,P.START_PRINT,P.RELEASE_UNIT)) {
            val printer = Printer().apply { disconnectOnCommand = command }
            val result = run(printer)
            assertNotEquals("printer_counter_confirmed",result.outcome)
            assertEquals(1,printer.commands.count { it == command })
            assertTrue(printer.commands.count { it == P.RESERVE_UNIT } <= 1)
            assertEquals(printer.starts.distinct(),printer.starts)
            assertTrue(printer.closed)
            assertEquals(false,result.protocolDiagnostics["releaseAcknowledged"])
            when (command) {
                P.GET_PRINTER_INFO -> {
                    assertEquals("failed_before_print_commands",result.outcome)
                    assertTrue(printer.starts.isEmpty())
                }
                P.RELEASE_UNIT -> assertEquals(3,result.printerConfirmedPages)
                else -> assertTrue((result.printerConfirmedPages ?: 0) <= 1)
            }
        }
        // Open failure itself must not issue even one CAPT command.
        var opens = 0
        val result = CaptDocumentPrintEngine.runPrepared(listOf(sheet), { false },
            openSession = { opens++; throw IOException("Injected detach before open") },
            now = { 0L },pause = {})
        assertEquals(1,opens)
        assertEquals("failed_before_print_commands",result.outcome)
    }

    @Test fun failedCheckpointStopsBeforeAnyNextCommand() {
        val printer = Printer()
        val result = run(printer, checkpoint = { throw IOException("Disk full") })
        assertEquals(result.trace.joinToString("\n"), "unknown_after_print_command", result.outcome)
        assertEquals(1, result.printerConfirmedPages)
        assertEquals(1, printer.descriptors)
        assertEquals(listOf(1), printer.flags)
        assertTrue(printer.closed)
    }

    @Test fun failedFinalizationDoesNotClaimWholeJobSuccess() {
        val printer = Printer().apply { rejectEnd = true }
        val result = run(printer)
        assertEquals(result.trace.joinToString("\n"), "unknown_after_print_command", result.outcome)
        assertEquals(3, result.printerConfirmedPages)
        assertFalse(printer.commands.contains(P.RELEASE_UNIT))
        assertTrue(printer.closed)
    }

    @Test fun syntacticallyValidRejectedInitializationAckStopsBeforeRasterWithoutReplay() {
        val printer = Printer().apply { rejectAck = P.SET_JOB_INFO2 }
        val result = run(printer)
        assertEquals("unknown_after_print_command", result.outcome)
        assertEquals("CAPT_COMMAND_REJECTED", result.failureCode)
        assertEquals(0L, result.sentPrintDataBytes)
        assertEquals(0, printer.descriptors)
        assertEquals(1, printer.commands.count { it == P.RESERVE_UNIT })
        assertEquals(1, printer.commands.count { it == P.SET_JOB_INFO2 })
        assertEquals(P.SET_JOB_INFO2, printer.commands.last())
        assertEquals(false, result.protocolDiagnostics["releaseAcknowledged"])
        assertTrue(printer.closed)
    }

    @Test fun rejectedEndOrReleasePreservesConfirmedSheetsWithoutClaimingJobSuccess() {
        for (command in listOf(P.SET_JOB_INFO2, P.RELEASE_UNIT)) {
            val printer = Printer()
            // Set rejection only once all pages have been confirmed.
            val result = run(printer, checkpoint = {
                if (it.printerConfirmedPages == 3) printer.rejectAck = command
            })
            assertEquals("unknown_after_print_command", result.outcome)
            assertEquals(3, result.printerConfirmedPages)
            assertEquals("CAPT_COMMAND_REJECTED", result.failureCode)
            assertEquals(false, result.protocolDiagnostics["releaseAcknowledged"])
            assertEquals(command == P.RELEASE_UNIT, result.protocolDiagnostics["endAcknowledged"])
            assertEquals(1, printer.commands.count { it == P.RESERVE_UNIT })
            assertEquals(if (command == P.RELEASE_UNIT) 1 else 0, printer.commands.count { it == P.RELEASE_UNIT })
            assertTrue(printer.closed)
        }
    }

    @Test fun cancelBeforeOpenDoesNotClaimUsbOrSendAnything() {
        val printer = Printer()
        assertEquals("cancelled", run(printer, cancelled = { true }).outcome)
        assertTrue(printer.commands.isEmpty())
        assertFalse(printer.closed) // never opened
    }
    @Test fun manualPaperContinuationPreservesRangesAndCopiesButRestartsLocalCaptPageNumbering() {
        val plan = JobSpecification.create(11, "2,5,9", 2)
        fun sheets(order: List<Int>, observed: MutableList<Int>) = order.map { source ->
            object : PreparedCaptPage by sheet {
                override fun descriptorFrame(): ByteArray {
                    observed += source + 1
                    return sheet.descriptorFrame()
                }
            }
        }
        fun segment(printer: Printer, order: List<Int>, seen: MutableList<Int>): CaptTestPrintResult {
            var ms = 0L
            return CaptDocumentPrintEngine.runPrepared(sheets(order, seen), { false },
                openSession = { printer }, now = { ms }, pause = { ms += it })
        }
        val seen = ArrayList<Int>()
        val first = segment(Printer().apply { rejectedPaperOnPage = 2 },
            DocumentContinuation.remaining(plan, 0), seen)
        assertEquals("waiting_for_paper", first.outcome)
        assertEquals(1, first.printerConfirmedPages)
        assertEquals(listOf(2, 5), seen) // Sheet 5 was announced but rejected, never StartPrint'd.
        seen.clear()
        val next = Printer()
        val second = segment(next, DocumentContinuation.remaining(plan, first.printerConfirmedPages!!), seen)
        assertEquals(second.trace.joinToString("\n"), "printer_counter_confirmed", second.outcome)
        assertEquals(listOf(5, 9, 2, 5, 9), seen)
        assertEquals(listOf(1, 2, 3, 4, 5), next.starts)
        assertEquals(6, DocumentContinuation.totalConfirmed(1, second.printerConfirmedPages, 6))
        assertThrows(IllegalArgumentException::class.java) { DocumentContinuation.remaining(plan, 6) }
        assertThrows(IllegalArgumentException::class.java) { DocumentContinuation.totalConfirmed(1, 6, 6) }
    }
}
