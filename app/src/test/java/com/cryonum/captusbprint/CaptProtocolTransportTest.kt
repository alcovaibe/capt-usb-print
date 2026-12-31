package com.cryonum.captusbprint

import com.cryonum.captusbprint.core.*
import com.cryonum.captusbprint.core.CaptJobProtocol as P
import org.junit.Assert.*
import com.cryonum.captusbprint.usb.CaptStatusProbe
import org.junit.Test

class CaptProtocolTransportTest {
    private fun hex(value: String) = value.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private val short = hex("A0 E0 06 00 88 00")
    private val extended = hex("A8 A0 38 00 01 88 00 00 0F 00 00 00 00 00 80 00 00 00 02 00 02 00 02 00 02 00 00 00 57 00 00 00 01 00 00 00 00 05 02 00 00 00 00 00 00 00 00 00 01 00 00 00 00 00 00 00")

    private class Channel(private val bytes: ByteArray, private val chunks: List<Int> = emptyList()) : BulkChannel {
        val requests = mutableListOf<Int>()
        var consumed = 0
        var writes = 0
        override fun write(data: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
            writes++
            return length
        }
        override fun read(data: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
            val index = requests.size
            requests += length
            val count = chunks.getOrNull(index) ?: minOf(length, bytes.size - consumed)
            if (count > 0) {
                require(count <= length)
                bytes.copyInto(data, offset, consumed, consumed + count)
                consumed += count
            }
            return count
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun events(trace: CaptProtocolTrace) = trace.snapshot()["events"] as List<Map<String, Any?>>

    @Test fun observedShortFrameStaysRawWithoutBecomingAControlAckOrAFullStatus() {
        val channel = Channel(short)
        val trace = CaptProtocolTrace()
        val raw = CaptReplyReader(channel, trace, { 0 }, { false }).read(P.GET_BASIC_STATUS)
        assertArrayEquals(short, raw)
        assertEquals(listOf(6), channel.requests)
        val parsed = CaptBasicStatusParser.parse(raw)
        assertEquals("SHORT_UNVERIFIED", parsed.responseForm)
        assertEquals(0x88, parsed.statusByte)
        assertEquals(0, parsed.secondaryByte)
        assertNull(parsed.bufferLowByte)
        CaptResponseContract(trace).accept(P.GET_BASIC_STATUS, raw) // Status bytes are not a control-command ACK.
        assertEquals(false, trace.snapshot()["releaseAcknowledged"])
    }

    @Test fun littleEndian56IsNotTruncatedAtBcd38AndFragmentedReadsArePreserved() {
        for (chunks in listOf(emptyList(), listOf(2, 1, 3, 8, 42))) {
            val channel = Channel(extended, chunks)
            val trace = CaptProtocolTrace()
            val actual = CaptReplyReader(channel, trace, { 0 }, { false }).read(P.GET_EXTENDED_STATUS)
            assertArrayEquals(extended, actual)
            assertEquals(56, actual.size)
            val records = events(trace).filter { it["event"] == "USB_TRANSFER" }
            assertEquals(56, records.sumOf { it["transferReturnCode"] as Int })
            assertEquals(0, channel.writes)
        }
    }

    @Test fun wrongOrLateOpcodeStopsWithoutFlushingOrTryingToFindTheNextReply() {
        val channel = Channel(short + extended)
        val failure = assertThrows(CaptReplyReadFailure::class.java) {
            CaptReplyReader(channel, CaptProtocolTrace(), { 0 }, { false }).read(P.GET_EXTENDED_STATUS)
        }
        assertArrayEquals(short, failure.partialFrame)
        assertEquals(6, channel.consumed)
        assertEquals(listOf(6), channel.requests)
        assertEquals(0, channel.writes)
    }

    @Test fun partialContinuationIsRetainedWithReturnCodeAndDeclaredLength() {
        val channel = Channel(extended, listOf(6, 7, -1))
        val trace = CaptProtocolTrace()
        val failure = assertThrows(CaptReplyReadFailure::class.java) {
            CaptReplyReader(channel, trace, { 0 }, { false }).read(P.GET_EXTENDED_STATUS)
        }
        assertEquals(56, failure.expectedBytes)
        assertArrayEquals(extended.copyOf(13), failure.partialFrame)
        assertEquals("A8 A0 38 00 01 88 00 00 0F 00 00 00 00", events(trace).last()["partialFrameHex"])
        assertTrue(events(trace).any { it["transferReturnCode"] == -1 && it["requestedBytes"] == 43 })
    }

    @Test fun cancellationDeadlineAndBadLengthStopBeforeFurtherTraffic() {
        val cancelledChannel = Channel(short)
        assertThrows(CaptReplyReadFailure::class.java) {
            CaptReplyReader(cancelledChannel, CaptProtocolTrace(), { 0 }, { true }).read(P.GET_BASIC_STATUS)
        }
        assertTrue(cancelledChannel.requests.isEmpty())
        var clock = 0L
        val timedChannel = Channel(short)
        assertThrows(CaptReplyReadFailure::class.java) {
            CaptReplyReader(timedChannel, CaptProtocolTrace(), { clock += 6000; clock }, { false }).read(P.GET_BASIC_STATUS)
        }
        assertTrue(timedChannel.requests.isEmpty())
        val badLength = Channel(hex("A0 E0 FF FF 88 00"))
        assertThrows(CaptReplyReadFailure::class.java) {
            CaptReplyReader(badLength, CaptProtocolTrace(), { 0 }, { false }).read(P.GET_BASIC_STATUS)
        }
        assertEquals(listOf(6), badLength.requests)
    }

    @Test fun controlErrorByteIsCheckedWithoutAssigningMeaningToOpaqueSecondByte() {
        val commands = listOf(P.SET_JOB_INFO2, P.GO_OFFLINE, P.GO_ONLINE,
            P.DISCARD_DATA, P.CLEAR_MIS_PRINT, P.CLEAR_ERROR, P.START_PRINT, P.RELEASE_UNIT)
        for (command in commands) {
            CaptCommandAcks.requireAccepted(command, CaptFrame.encode(command, byteArrayOf(0, 0x7f)))
            val failure = assertThrows(CaptCommandAckFailure::class.java) {
                CaptCommandAcks.requireAccepted(command, CaptFrame.encode(command, byteArrayOf(0x88.toByte(), 0)))
            }
            assertEquals(command, failure.command)
            assertEquals(0x88, failure.resultByte)
        }
        // Reserve has a separate JobID/error contract, never the generic ACK decoder.
        CaptCommandAcks.requireAccepted(P.RESERVE_UNIT, hex("A0 A2 08 00 8C 00 00 00"))
        assertThrows(IllegalArgumentException::class.java) {
            P.parseReservedJob(hex("A0 A2 08 00 8C 00 00 00"))
        }
    }

    @Test fun reserveRequiresAZeroErrorByteEvenIfTheReplyContainsAJobId() {
        assertEquals(42, P.parseReservedJob(hex("A0 A2 08 00 00 7F 2A 00")))
        for (error in listOf(1, 4, 0x80, 0x87, 0x8c)) {
            val frame = hex("A0 A2 08 00 00 00 2A 00").also { it[4] = error.toByte() }
            val failure = assertThrows(IllegalArgumentException::class.java) { P.parseReservedJob(frame) }
            assertTrue(failure.message!!.contains("ReserveUnit signaled an error"))
        }
    }

    @Test fun capturedPowerDownReplyIsPreservedWithoutClaimingPrintAcceptance() {
        val trace = CaptProtocolTrace()
        val contract = CaptResponseContract(trace)
        contract.accept(P.RESERVE_UNIT, hex("A0 A2 08 00 00 00 01 00"))
        contract.accept(P.SET_POWER_DOWN, hex("BA E0 06 00 80 00"))
        val snapshot = trace.snapshot()
        assertEquals(0x80, snapshot["powerDownResponseWord"])
        assertEquals(false, snapshot["endAcknowledged"])
        assertEquals(false, snapshot["releaseAcknowledged"])
        assertNull(snapshot["printerConfirmedPages"])
        assertEquals(false, events(trace).last()["printAcceptance"])
        assertEquals(true, events(trace).last()["requiresExtendedStateCheck"])
        assertThrows(IllegalArgumentException::class.java) {
            contract.accept(P.SET_POWER_DOWN, hex("BA E0 06 00 80"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            contract.accept(P.SET_POWER_DOWN, hex("BA E0 08 00 80 00 00 00"))
        }
    }

    @Test fun negativeReleaseDoesNotErasePageConfirmationOrClaimReleased() {
        var phase = "RESERVING"
        val trace = CaptProtocolTrace(phase = { phase })
        val contract = CaptResponseContract(trace)
        contract.accept(P.RESERVE_UNIT, hex("A0 A2 08 00 00 00 2A 00"))
        trace.pagesConfirmed(3)
        phase = "FINALIZING"
        contract.accept(P.SET_JOB_INFO2, CaptFrame.encode(P.SET_JOB_INFO2, byteArrayOf(0, 0)),
            P.jobInfo(42, P.END_FLAG))
        assertThrows(CaptCommandAckFailure::class.java) {
            contract.accept(P.RELEASE_UNIT, hex("A9 E0 06 00 88 00"))
        }
        val snapshot = trace.snapshot()
        assertEquals(3, snapshot["printerConfirmedPages"])
        assertEquals(true, snapshot["endAcknowledged"])
        assertEquals(false, snapshot["releaseAcknowledged"])
        assertTrue(events(trace).any { it["rawFrameHex"] == "A9 E0 06 00 88 00" && it["phase"] == "FINALIZING" })
    }

    @Test fun boundedTraceRetainsSetupAndFinalFailureAndNeverCopiesOutPayload() {
        val trace = CaptProtocolTrace()
        trace.event("SETUP")
        repeat(1000) {
            trace.transfer("OUT", 0xc0a0, 0, 13, 13, "SECRET_RASTER".toByteArray())
        }
        trace.event("FINAL_FAILURE")
        val snapshot = trace.snapshot()
        assertEquals(CaptProtocolTrace.HEAD_EVENTS + CaptProtocolTrace.TAIL_EVENTS, events(trace).size)
        assertEquals("SETUP", events(trace).first()["event"])
        assertEquals("FINAL_FAILURE", events(trace).last()["event"])
        assertEquals(1002L - events(trace).size, snapshot["omittedEvents"])
        assertFalse(DiagnosticJson.stringify(snapshot).contains("SECRET_RASTER"))
        assertFalse(events(trace).any { it["direction"] == "OUT" && it.containsKey("rawHex") })
    }
    @Test fun directVideoWriteHasItsOwnExchangeAndScalarJobFlagsAreVisible() {
        val trace = CaptProtocolTrace()
        trace.begin(P.GET_BASIC_STATUS)
        CaptResponseContract(trace).accept(P.GET_BASIC_STATUS, short)
        trace.beginWrite(0xc0a0, 100)
        trace.transfer("OUT", 0xc0a0, 0, 100, 100)
        val records = events(trace)
        assertEquals(1L, records.first()["exchange"])
        assertEquals(2L, records.last()["exchange"])
        val contract = CaptResponseContract(trace)
        contract.accept(P.RESERVE_UNIT, hex("A0 A2 08 00 00 00 2A 00"))
        trace.begin(P.SET_JOB_INFO2)
        contract.accept(P.SET_JOB_INFO2, CaptFrame.encode(P.SET_JOB_INFO2, byteArrayOf(0, 0)),
            P.jobInfo(42, P.END_FLAG))
        assertEquals(6, events(trace).last()["jobFlag"])
        assertEquals(42, events(trace).last()["jobId"])
        assertFalse(events(trace).last().containsKey("requestPayload"))
    }


    @Test fun diagnosticAndPrintReadersAgreeOnIdenticalFragmentationOrTruncation() {
        for (chunks in listOf(emptyList(), listOf(2, 1, 3, 8, 42))) {
            val channel = Channel(extended, chunks)
            assertArrayEquals(extended, CaptStatusProbe.readDiagnosticFrame(channel, P.GET_EXTENDED_STATUS) { 0L })
            assertEquals(0, channel.writes)
            assertEquals(56, channel.consumed)
        }
        for (chunks in listOf(listOf(2, -1), listOf(2, 1, 3, 8, -1))) {
            val print = assertThrows(CaptReplyReadFailure::class.java) {
                CaptReplyReader(Channel(extended, chunks), CaptProtocolTrace(), { 0L }, { false })
                    .read(P.GET_EXTENDED_STATUS)
            }
            val diagnostic = assertThrows(CaptDiagnosticException::class.java) {
                CaptStatusProbe.readDiagnosticFrame(Channel(extended, chunks), P.GET_EXTENDED_STATUS) { 0L }
            }
            assertEquals(print.stage, diagnostic.stage)
            assertEquals(print.message, diagnostic.transport["reason"])
            assertEquals(CaptProtocolTrace.hex(print.partialFrame), diagnostic.rawFrameHex)
            assertEquals(print.expectedBytes, diagnostic.transport["expectedBytes"])
        }
    }

    @Test fun statusPollsCollapseWithoutLosingFirstFaultOrLastConsistentCounters() {
        var phase = "PAGE_1_DESCRIPTOR"
        val trace = CaptProtocolTrace(phase = { phase })
        val contract = CaptResponseContract(trace)
        trace.event("PAGE_ANNOUNCED", mapOf("page" to 1))
        phase = "PAGE_1_WAITING_CONFIRMATION"
        repeat(1500) {
            trace.begin(P.GET_EXTENDED_STATUS)
            trace.transfer("IN", P.GET_EXTENDED_STATUS, 0, 6, 6, extended.copyOf(6))
            contract.accept(P.GET_EXTENDED_STATUS, extended)
        }
        assertEquals(1499L, trace.snapshot()["collapsedPolls"])
        assertEquals(1499, events(trace).last()["repeatCount"])
        trace.consistent(CaptExtendedStatusParser.parse(extended))
        repeat(120) { trace.event("OTHER") }
        trace.event("PAPER_OUT_OBSERVED")
        trace.event("STATUS_CONFLICT", mapOf("failureCode" to "LATE_PAGE_COUNTER_CHANGE"))
        trace.event("CLEANUP_STARTED")
        repeat(120) { trace.event("OTHER") }
        trace.event("CLEANUP_FAILED", mapOf("failureCode" to "CAPT_TRANSPORT_INVALID"))
        phase = "STOPPING"
        trace.event("PRINT_STOPPED")
        val kept = trace.snapshot()["milestones"] as List<*>
        assertTrue(kept.size + events(trace).size <= 96)
        val names = kept.map { (it as Map<*, *>)["event"] }
        assertTrue(names.containsAll(listOf("PAGE_ANNOUNCED", "LAST_CONSISTENT_STATUS", "PAPER_OUT_OBSERVED", "STATUS_CONFLICT",
            "CLEANUP_STARTED", "CLEANUP_FAILED", "PRINT_STOPPED")))
        assertTrue(DiagnosticJson.stringify(kept).contains("LATE_PAGE_COUNTER_CHANGE"))
    }

    @Test fun completeFrameReturnedAfterDeadlineIsStillAReadFailure() {
        for (delayAt in listOf(6, 56)) {
            val channel = Channel(extended)
            val error = assertThrows(CaptReplyReadFailure::class.java) {
                CaptReplyReader(channel, CaptProtocolTrace(),
                    { if (channel.consumed >= delayAt) 7_000L else 0L }, { false }).read(P.GET_EXTENDED_STATUS)
            }
            assertEquals(delayAt, error.partialFrame.size)
            assertEquals(delayAt, channel.consumed)
            assertEquals("Timed out reading CAPT reply", error.message)
        }
    }
}
