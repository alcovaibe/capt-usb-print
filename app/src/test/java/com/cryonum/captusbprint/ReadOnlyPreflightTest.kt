package com.cryonum.captusbprint

import com.cryonum.captusbprint.core.*
import org.junit.Assert.*
import org.junit.Test

class ReadOnlyPreflightTest {
    @Test fun keepRawReplyWhenStatusIsRejected() {
        val trace = CaptProtocolTrace(now = { 0L })
        val error = runCatching {
            ReadOnlyPreflight.checkPrinter(trace, { byteArrayOf(1, 2, 3) }, {}, { 0L }, {})
        }.exceptionOrNull()
        assertTrue(error is CaptPreflightFailure)
        val snapshot = trace.snapshot()
        val events = snapshot["events"] as List<*>
        assertTrue(events.any { (it as? Map<*, *>)?.get("rawFrameHex") == "01 02 03" })
        assertFalse(events.any { (it as? Map<*, *>)?.get("event") == "PREFLIGHT_READY" })
        assertNull(snapshot["reservedJobId"])
    }

    @Test fun inputRefreshDoesNotStartPrinting() {
        val printer = VirtualCaptPrinter().apply { inputPending = true }
        var clock = 0L
        val trace = CaptProtocolTrace(now = { clock })
        ReadOnlyPreflight.checkPrinter(trace, { printer.query(it, byteArrayOf()) }, {},
            { clock }, { clock += it })
        assertEquals(listOf(CaptJobProtocol.GET_EXTENDED_STATUS, CaptJobProtocol.GET_INPUT_STATUS,
            CaptJobProtocol.GET_EXTENDED_STATUS), printer.commands)
        assertTrue(printer.starts.isEmpty())
        assertNull(trace.snapshot()["reservedJobId"])
    }
}
