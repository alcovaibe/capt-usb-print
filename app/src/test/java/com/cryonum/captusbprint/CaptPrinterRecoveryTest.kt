package com.cryonum.captusbprint

import com.cryonum.captusbprint.core.*
import com.cryonum.captusbprint.core.CaptJobProtocol as P
import org.junit.Assert.*
import org.junit.Test
import com.cryonum.captusbprint.usb.CaptPrinterMaintenance

/** Synthetic transport faults/command sequences. These are not hardware acceptance. */
class CaptPrinterRecoveryTest {
    private fun status(basic: Int = 1, cnt: Int = 0, pap: Int = 0x80, engine: Int = 0,
                       completed: Int = 0, decoding: Int = completed): ByteArray {
        val body = ByteArray(52)
        body[0] = basic.toByte(); body[1] = 0x88.toByte(); body[4] = 15
        body[9] = cnt.toByte(); body[10] = pap.toByte()
        body[12] = engine.toByte(); body[13] = (engine ushr 8).toByte()
        for (offset in listOf(14, 34)) body[offset] = decoding.toByte()
        for (offset in listOf(16, 18, 20)) body[offset] = completed.toByte()
        return CaptFrame.encode(P.GET_EXTENDED_STATUS, body)
    }
    private class Device(val state: (Boolean, Boolean) -> ByteArray) {
        val commands = ArrayList<Int>()
        var offline = false
        var reset = false
        var reject: Int? = null
        var refuseReserve = false
        var paperInput = 0xc0
        var releasedId: Int? = null
        fun query(command: Int, payload: ByteArray): ByteArray {
            commands += command
            if (command == reject) return CaptFrame.encode(command, byteArrayOf(0x88.toByte(), 0))
            when (command) {
                P.GET_EXTENDED_STATUS -> return state(offline, reset)
                P.GO_OFFLINE -> offline = true
                P.GO_ONLINE -> { offline = false; reset = true }
                P.RESERVE_UNIT -> return CaptFrame.encode(command,
                    if (refuseReserve) byteArrayOf(0x8c.toByte(), 0, 0, 0)
                    else byteArrayOf(0, 0, 1, 0x80.toByte()))
                P.RELEASE_UNIT -> releasedId = (payload[0].toInt() and 255) or ((payload[1].toInt() and 255) shl 8)
                P.GET_INPUT_STATUS -> return CaptFrame.encode(command, ByteArray(18).also { it[2] = paperInput.toByte() })
                P.DISCARD_DATA, P.CLEAR_MIS_PRINT, P.CLEAR_ERROR -> Unit
                else -> error("Clear must not send printing command $command")
            }
            return CaptFrame.encode(command, byteArrayOf(0, 0))
        }
    }
    private fun normal() = Device { offline, reset -> status(if (offline) 0x11 else 1, completed = if (reset) 0 else 2) }
    private fun clear(device: Device): CaptPrinterRecovery.Cleared {
        var ms = 0L
        return CaptPrinterRecovery.clearAndVerify(device::query, { ms }, { ms += it })
    }
    @Test fun clearUsesPinnedErrorClearOrderAndProvesANewReservationCanBeReleasedWithoutPrinting() {
        val device = normal()
        assertTrue(clear(device).paperReady)
        assertEquals(listOf(P.GET_EXTENDED_STATUS, P.GO_OFFLINE, P.GET_EXTENDED_STATUS,
            P.DISCARD_DATA, P.GET_EXTENDED_STATUS, P.CLEAR_MIS_PRINT, P.GET_EXTENDED_STATUS,
            P.CLEAR_ERROR, P.GET_EXTENDED_STATUS, P.GO_ONLINE,
            P.GET_EXTENDED_STATUS, P.RESERVE_UNIT, P.GET_EXTENDED_STATUS, P.RELEASE_UNIT,
            P.GET_INPUT_STATUS, P.GET_EXTENDED_STATUS), device.commands)
        assertEquals(0x8001, device.releasedId)
    }
    // Exact initial ExtendedStatus from the 2026-12-01 incident; later replies
    // are simulated, not evidence of physical recovery.
    private fun incidentStatus(): ByteArray =
        ("A8 A0 38 00 31 8A 00 00 0F 00 00 00 00 00 80 00 00 00 00 00 00 00 00 00 00 00 " +
            "56 00 00 00 00 00 00 00 00 01 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00")
            .split(" ").map { it.toInt(16).toByte() }.toByteArray()

    @Test fun incidentInputStatusIsServicedBeforeOneIdleReservationWithoutDiscard() {
        var pending = true
        val device = Device { _, _ -> incidentStatus().also { if (!pending) it[5] = 0x88.toByte() } }
        var ms = 0L
        val result = CaptPrinterRecovery.clearAndVerify({ command, payload ->
            if (command == P.GET_INPUT_STATUS) pending = false
            device.query(command, payload)
        }, { ms }, { ms += it })
        assertTrue(result.paperReady)
        assertEquals("IDLE_RESERVE_RELEASE", result.verification)
        assertEquals(listOf(P.GET_EXTENDED_STATUS, P.GET_INPUT_STATUS, P.GET_EXTENDED_STATUS,
            P.RESERVE_UNIT, P.GET_EXTENDED_STATUS, P.RELEASE_UNIT, P.GET_INPUT_STATUS, P.GET_EXTENDED_STATUS), device.commands)
        assertEquals(0x8001, device.releasedId)
    }

    @Test fun pendingInputThatNeverSettlesDoesNotSendAnyControlCommand() {
        val device = Device { _, _ -> incidentStatus() }
        val error = assertThrows(CaptRecoveryFailure::class.java) { clear(device) }
        assertEquals("CAPT_INPUT_STATUS_TIMEOUT", error.code)
        assertTrue(device.commands.all { it == P.GET_EXTENDED_STATUS || it == P.GET_INPUT_STATUS })
        assertTrue(device.commands.size <= 41)
    }

    @Test fun rejectedIdleProbeIsNotRetriedOrFollowedByDiscard() {
        val device = Device { _, _ -> incidentStatus().also { it[5] = 0x88.toByte() } }
        device.refuseReserve = true
        assertThrows(IllegalArgumentException::class.java) { clear(device) }
        assertEquals(listOf(P.GET_EXTENDED_STATUS, P.RESERVE_UNIT), device.commands)
        assertNull(device.releasedId)
    }

    @Test fun freshInputAfterProbeOverridesEarlierReadyInput() {
        var statusReads = 0
        var inputReads = 0
        val device = Device { _, _ ->
            status(0x31).also { if (++statusReads == 2) it[5] = 0x8a.toByte() }
        }
        var ms = 0L
        val error = assertThrows(CaptRecoveryFailure::class.java) {
            CaptPrinterRecovery.clearAndVerify({ command, payload ->
                if (command == P.GET_INPUT_STATUS && ++inputReads == 2) device.paperInput = 0x80
                device.query(command, payload)
            }, { ms }, { ms += it })
        }
        assertEquals("CAPT_IDLE_VERIFY_FAILED", error.code)
        assertEquals(2, inputReads)
        assertEquals(1, device.commands.count { it == P.RESERVE_UNIT })
        assertEquals(1, device.commands.count { it == P.RELEASE_UNIT })
        assertFalse(device.commands.contains(P.DISCARD_DATA))
    }

    @Test fun changedCountersAfterIdleProbePreventClearSuccess() {
        var samples = 0
        val device = Device { _, _ -> if (samples++ < 2) status(0x31) else status(0x31, completed = 1) }
        val error = assertThrows(CaptRecoveryFailure::class.java) { clear(device) }
        assertEquals("CAPT_IDLE_VERIFY_FAILED", error.code)
        assertEquals(1, device.commands.count { it == P.RESERVE_UNIT })
        assertEquals(1, device.commands.count { it == P.RELEASE_UNIT })
        assertFalse(device.commands.contains(P.DISCARD_DATA))
    }

    @Test fun nonemptyOfflinePrinterStillUsesGlobalClearAndRejectsNonzeroDiscardAck() {
        val device = Device { offline, reset -> status(if (offline || !reset) 0x31 else 1,
            completed = if (reset) 0 else 2) }
        device.reject = P.DISCARD_DATA
        val error = assertThrows(CaptCommandAckFailure::class.java) { clear(device) }
        assertEquals(P.DISCARD_DATA, error.command)
        assertEquals(0x88, error.resultByte)
        assertEquals(listOf(P.GET_EXTENDED_STATUS, P.DISCARD_DATA), device.commands)
    }

    @Test fun offlineAckAndNonzeroReserveFailureStopWithoutFurtherCommandsOrBorrowedIds() {
        for (reject in listOf(P.GO_OFFLINE, P.RELEASE_UNIT)) {
            val device = normal().apply { this.reject = reject }
            assertThrows(CaptCommandAckFailure::class.java) { clear(device) }
            assertEquals(reject, device.commands.last())
        }
        val device = normal().apply { refuseReserve = true }
        assertThrows(IllegalArgumentException::class.java) { clear(device) }
        assertEquals(1, device.commands.count { it == P.RESERVE_UNIT })
        assertNull(device.releasedId)
    }
    @Test fun hardwareFaultOrUnresetCountersCannotBecomeClearSuccess() {
        val fault = Device { _, _ -> status(engine = 0x100) }
        assertThrows(IllegalStateException::class.java) { clear(fault) }
        assertEquals(listOf(P.GET_EXTENDED_STATUS), fault.commands)
        val stale = Device { offline, _ -> status(if (offline) 0x11 else 1, completed = 2) }
        assertThrows(IllegalStateException::class.java) { clear(stale) }
        assertFalse(stale.commands.contains(P.RESERVE_UNIT))
        assertEquals(List(42) { P.GET_EXTENDED_STATUS },
            stale.commands.drop(stale.commands.indexOf(P.GO_ONLINE) + 1))
    }
    @Test fun inputNotReadyDoesNotPermitPaperContinuation() {
        val device = normal().apply { paperInput = 0x80 }
        assertFalse(clear(device).paperReady)
    }
    @Test fun onlyConfirmedPaperSignatureAndUnacceptedCurrentSheetProvideAResumeBoundary() {
        val paper = CaptExtendedStatusParser.parse(status(0x16, 0x40, 0, completed = 1, decoding = 2))
        assertTrue(CaptPrinterRecovery.isPaperOut(paper))
        assertTrue(CaptPrinterRecovery.canResumeAfter(paper, 1))
        assertFalse(CaptPrinterRecovery.canResumeAfter(paper, 0))
        assertFalse(CaptPrinterRecovery.canResumeAfter(paper.copy(pagePrinting = 2), 1))
        assertFalse(CaptPrinterRecovery.canResumeAfter(paper.copy(pageReceived = null), 1))
        assertFalse(CaptPrinterRecovery.isPaperOut(paper.copy(engineFlags = 0x100)))
        assertFalse(CaptPrinterRecovery.isPaperOut(paper.copy(engineCommunicationByte = 0x41)))
        assertFalse(CaptPrinterRecovery.isPaperOut(paper.copy(paperAvailabilityByte = 0x80)))
    }
    @Test fun capturedDecember17PaperOutDoesNotProveTheFourthSheetWasNotDelivered() {
        val frame = ("A8 A0 38 00 12 8A 00 00 0F 00 00 00 84 40 00 00 00 00 " +
            "04 00 03 00 03 00 03 00 00 00 57 00 00 00 04 00 00 00 00 03 04 00 " +
            "00 00 00 00 00 00 00 00 01 00 00 00 00 00 00 00")
            .split(" ").map { it.toInt(16).toByte() }.toByteArray()
        val state = CaptExtendedStatusParser.parse(frame)
        assertTrue(CaptPrinterRecovery.isPaperOut(state))
        assertEquals(0x84, state.auxiliaryByte)
        assertEquals(3, state.pageCompleted)
        assertEquals(3, state.pageOut)
        assertFalse(CaptPrinterRecovery.canResumeAfter(state, 3))
    }
    @Test fun cancelBeforeJobInfoStartReleasesOnlyItsOwnValidReservation() {
        val commands = ArrayList<Int>()
        val responses = CaptResponseContract()
        responses.accept(P.RESERVE_UNIT, CaptFrame.encode(P.RESERVE_UNIT, byteArrayOf(0, 0, 0x34, 0x12)))
        assertThrows(IllegalArgumentException::class.java) {
            CaptPrinterRecovery.cancelOwned({ _, _ -> error("Foreign JobID") }, 0x1235, true, responses)
        }
        CaptPrinterRecovery.cancelOwned({ cmd, bytes ->
            commands += cmd
            assertArrayEquals(byteArrayOf(0x34, 0x12), bytes)
            CaptFrame.encode(cmd, byteArrayOf(0, 0))
        }, 0x1234, false, responses)
        assertEquals(listOf(P.RELEASE_UNIT), commands)
        assertThrows(IllegalArgumentException::class.java) {
            CaptPrinterRecovery.cancelOwned({ _, _ -> error("Reused JobID") }, 0x1234, false, responses)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CaptPrinterRecovery.cancelOwned({ _, _ -> error("No USB") }, 0, true, responses)
        }
    }

    private fun verify(device: Device): CaptPrinterRecovery.Cleared {
        var clock = 0L
        return CaptPrinterRecovery.clearAndVerify(device::query, { clock }, { clock += it }, verifyOnly = true)
    }

    @Test fun readinessCheckNeverTurnsIntoGlobalClearAfterRejectedOffline() {
        val device = normal().apply { reject = P.GO_OFFLINE }
        assertEquals(0x88, assertThrows(CaptCommandAckFailure::class.java) { clear(device) }.resultByte)
        assertEquals("CAPT_IDLE_VERIFY_FAILED", assertThrows(CaptRecoveryFailure::class.java) { verify(device) }.code)
        assertEquals(listOf(P.GET_EXTENDED_STATUS, P.GO_OFFLINE, P.GET_EXTENDED_STATUS), device.commands)

        val idle = Device { _, _ -> status() }
        assertTrue(verify(idle).paperReady)
        assertEquals(listOf(P.GET_EXTENDED_STATUS, P.GET_INPUT_STATUS, P.GET_EXTENDED_STATUS,
            P.RESERVE_UNIT, P.GET_EXTENDED_STATUS, P.RELEASE_UNIT, P.GET_INPUT_STATUS, P.GET_EXTENDED_STATUS), idle.commands)
        assertFalse(idle.commands.contains(P.DISCARD_DATA))
    }

    @Test fun inputHintDoesNotOverridePaperOutOrContradictoryExtendedStatus() {
        val input = byteArrayOf(0, 0x10, 0xc0.toByte())
        val ready = CaptExtendedStatusParser.parse(status())
        val out = CaptExtendedStatusParser.parse(status(0x12, 0x40, 0))
        assertEquals(Lbp2900Status.Paper.VERIFIED, Lbp2900Status.paper(input, ready))
        assertEquals(Lbp2900Status.Paper.OUT, Lbp2900Status.paper(input, out))
        for (invalid in listOf(ready.copy(basicStatusByte = 0x81), ready.copy(secondaryByte = 0x8a),
            ready.copy(auxiliaryByte = 4), out.copy(engineFlags = 0x100))) {
            assertEquals(Lbp2900Status.Paper.UNCONFIRMED, Lbp2900Status.paper(input, invalid))
        }
        for (invalid in listOf(null, input.copyOf(2), byteArrayOf(0, 0, 0), byteArrayOf(1, 0, 0x40))) {
            assertEquals(Lbp2900Status.Paper.UNCONFIRMED, Lbp2900Status.paper(invalid, ready))
        }
        val empty = Device { _, _ -> status(0x12, 0x40, 0) }
        assertEquals("PAPER_OUT", assertThrows(CaptRecoveryFailure::class.java) { verify(empty) }.code)
        assertEquals(listOf(P.GET_EXTENDED_STATUS), empty.commands)
        val conflict = Device { _, _ -> status() }.apply { paperInput = 0x80 }
        assertThrows(CaptRecoveryFailure::class.java) { verify(conflict) }
        assertFalse(conflict.commands.contains(P.RESERVE_UNIT))
    }

    @Test fun maintenanceCopyFailureKeepsTheDurableSuccessOrFailureAndWarns() {
        for (result in listOf(CaptPrinterMaintenance.Result(true, true, null, "IDLE_RESERVE_RELEASE"),
            CaptPrinterMaintenance.Result(false, false, "CAPT_COMMAND_REJECTED"))) {
            assertEquals(result.copy(reportWarning = true), CaptPrinterMaintenance.withDiagnosticCopy(result) {
                throw java.io.IOException("No space for optional report")
            })
            assertEquals(result, CaptPrinterMaintenance.withDiagnosticCopy(result) {})
        }
    }

    @Test fun protocolWithoutRecorderStillRejectsBadRepliesAndTracksAbortAndRelease() {
        val contract = CaptResponseContract()
        contract.accept(P.RESERVE_UNIT, CaptFrame.encode(P.RESERVE_UNIT, byteArrayOf(0, 0, 42, 0)))
        val request = P.jobInfo(42, P.ABORT_FLAG)
        val bad = CaptFrame.encode(P.SET_JOB_INFO2, byteArrayOf(0x88.toByte(), 0))
        assertThrows(CaptCommandAckFailure::class.java) { contract.accept(P.SET_JOB_INFO2, bad, request) }
        assertFalse(contract.abortAcknowledged)
        contract.accept(P.SET_JOB_INFO2, CaptFrame.encode(P.SET_JOB_INFO2, byteArrayOf(0, 0)), request)
        assertTrue(contract.abortAcknowledged)
        assertFalse(contract.endAcknowledged)
        assertFalse(contract.releaseAcknowledged)
        contract.accept(P.RELEASE_UNIT, CaptFrame.encode(P.RELEASE_UNIT, byteArrayOf(0, 0)), P.pageNumber(42))
        assertTrue(contract.releaseAcknowledged)
    }

    @Test fun clearStopsIfDeliveryOrBasicErrorAppearsBetweenMutations() {
        for (command in listOf(P.DISCARD_DATA, P.CLEAR_MIS_PRINT, P.CLEAR_ERROR)) {
            for (fault in listOf(4, 0x80)) {
                lateinit var device: Device
                device = Device { offline, _ ->
                    status(if (offline) 0x11 else 1, completed = 2).also {
                        if (command in device.commands) {
                            if (fault == 4) it[12] = 4 else it[4] = 0x91.toByte()
                        }
                    }
                }
                assertEquals("PRINTER_STATUS", assertThrows(CaptRecoveryFailure::class.java) { clear(device) }.code)
                assertEquals(listOf(command, P.GET_EXTENDED_STATUS), device.commands.takeLast(2))
                assertNull(device.releasedId)
            }
        }
    }

    @Test fun verifyStopsOnLostReadOrNewDeliveryAfterReserveEvenWithAnOwnedId() {
        for (lostRead in listOf(false, true)) {
            lateinit var device: Device
            device = Device { _, _ ->
                status().also {
                    if (P.RESERVE_UNIT in device.commands) {
                        if (lostRead) throw CaptReplyReadFailure("Incomplete CAPT reply", byteArrayOf(), 56)
                        it[12] = 4
                    }
                }
            }
            val error = assertThrows(IllegalStateException::class.java) { verify(device) }
            assertEquals(lostRead, error is CaptReplyReadFailure)
            assertEquals(listOf(P.RESERVE_UNIT, P.GET_EXTENDED_STATUS), device.commands.takeLast(2))
            assertNull(device.releasedId)
            assertFalse(P.DISCARD_DATA in device.commands)
        }
    }

    @Test fun anAckForAnotherJobCannotRecordEndOrRelease() {
        val contract = CaptResponseContract()
        contract.accept(P.RESERVE_UNIT, CaptFrame.encode(P.RESERVE_UNIT, byteArrayOf(0, 0, 42, 0)))
        for ((cmd, request) in listOf(P.SET_JOB_INFO2 to P.jobInfo(43, P.END_FLAG),
            P.RELEASE_UNIT to P.pageNumber(43))) {
            assertThrows(IllegalArgumentException::class.java) {
                contract.accept(cmd, CaptFrame.encode(cmd, byteArrayOf(0, 0)), request)
            }
        }
        assertFalse(contract.endAcknowledged)
        assertFalse(contract.releaseAcknowledged)
    }

    @Test fun failedFinalVerificationReadIsNotSuccessfulEvenAfterRelease() {
        lateinit var device: Device
        device = Device { _, _ ->
            if (device.releasedId != null) throw CaptReplyReadFailure("Incomplete CAPT reply", byteArrayOf(1), 56)
            status()
        }
        assertThrows(CaptReplyReadFailure::class.java) { verify(device) }
        assertEquals(1, device.commands.count { it == P.RESERVE_UNIT })
        assertEquals(listOf(P.RELEASE_UNIT, P.GET_INPUT_STATUS, P.GET_EXTENDED_STATUS), device.commands.takeLast(3))
        assertFalse(P.DISCARD_DATA in device.commands)
    }
}
