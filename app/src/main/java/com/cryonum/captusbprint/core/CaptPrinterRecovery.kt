package com.cryonum.captusbprint.core

/** Explicit cancellation/maintenance only. Never called to retry a print job. */
object CaptPrinterRecovery {
    fun isPaperOut(s: CaptExtendedStatus): Boolean = s.engineFlags == 0 &&
        s.paperAvailabilityByte == 0 && s.engineCommunicationByte == 0x40 &&
        (s.basicStatusByte and 0x92) == 0x12

    /** Valid only on the same aligned session that returned this reservation. */
    fun cancelOwned(query: (Int, ByteArray) -> ByteArray, jobId: Int, jobStarted: Boolean,
                    responses: CaptResponseContract = CaptResponseContract()) {
        require(jobId in 1..65535)
        fun call(command: Int, body: ByteArray) {
            responses.accept(command, query(command, body), body)
        }
        if (jobStarted) {
            call(CaptJobProtocol.SET_LED_STATUS, ByteArray(12))
            call(CaptJobProtocol.SET_JOB_INFO2, CaptJobProtocol.jobInfo(jobId, CaptJobProtocol.ABORT_FLAG))
        }
        call(CaptJobProtocol.RELEASE_UNIT, CaptJobProtocol.pageNumber(jobId))
    }

    /** A rejected sheet can resume only before the engine accepted it. No guessed delivery boundary. */
    fun canResumeAfter(s: CaptExtendedStatus, confirmed: Int): Boolean =
        rejectedCounters(s, confirmed) && (s.auxiliaryByte and 0x04) == 0 && (s.secondaryByte and 2) == 0

    /** A candidate only. Delivery, input requests and final cleanup still have to settle. */
    internal fun rejectedCounters(s: CaptExtendedStatus, confirmed: Int): Boolean = isPaperOut(s) &&
        s.pageOut == confirmed && s.pageCompleted == confirmed && s.pagePrinting == confirmed &&
        (s.pageDecoding ?: -1) in confirmed..confirmed + 1 && (s.pageReceived ?: -1) in confirmed..confirmed + 1

    internal fun sameCounters(a: CaptExtendedStatus, b: CaptExtendedStatus) =
        a.pageReceived != null && a.pageReceived == b.pageReceived && a.pageDecoding == b.pageDecoding &&
            a.pagePrinting == b.pagePrinting && a.pageOut == b.pageOut && a.pageCompleted == b.pageCompleted

    data class Cleared(val paperReady: Boolean, val verification: String = "GLOBAL_CLEAR")

    /** User-requested global clear, using pinned Reserve-error clear order.
     * Verify with one new Reserve/Release pair; never release a remembered ID.
     * The probe creates no page, JobInfo START, raster or StartPrint command.
     */
    fun clearAndVerify(query: (Int, ByteArray) -> ByteArray,
                       now: () -> Long, pause: (Long) -> Unit, verifyOnly: Boolean = false,
                       responses: CaptResponseContract = CaptResponseContract()): Cleared {
        fun call(command: Int, body: ByteArray = byteArrayOf()): ByteArray =
            responses.accept(command, query(command, body), body)
        var latestInput: ByteArray? = null
        fun readInput() = CaptInputStatusParser.parse(call(CaptJobProtocol.GET_INPUT_STATUS))
            .also { latestInput = it }
        fun readState() = CaptExtendedStatusParser.parse(call(CaptJobProtocol.GET_EXTENDED_STATUS))
        fun state() = Lbp2900Status.settle(::readState, { readInput() }, now, pause)
        fun zeroCounters(s: CaptExtendedStatus) = CaptPageCounterProgress.snapshot(s).let {
            it.decoding == 0 && it.printing == 0 && it.out == 0 && it.completed == 0 && it.received == 0
        }
        // 0x31 offline/free with unknown 0x20 is observed on this model before a
        // normal successful reservation. Do not generalize it to other status bits.
        fun idleOffline(s: CaptExtendedStatus) = s.basicStatusByte in setOf(0x11, 0x31) &&
            s.secondaryByte == 0x88 && s.engineFlags == 0 && s.engineCommunicationByte == 0 &&
            s.paperAvailabilityByte == 0x80 && s.auxiliaryByte == 0 && zeroCounters(s)
        fun probe() {
            call(CaptJobProtocol.RESERVE_UNIT, CaptJobProtocol.reserveRequest())
            val id = checkNotNull(responses.reservedJobId)
            call(CaptJobProtocol.RELEASE_UNIT, CaptJobProtocol.pageNumber(id))
            readInput()
        }
        fun idleOnline(s: CaptExtendedStatus) = s.basicStatusByte == 0x01 && s.secondaryByte == 0x88 &&
            s.engineFlags == 0 && s.engineCommunicationByte == 0 &&
            s.paperAvailabilityByte == 0x80 && s.auxiliaryByte == 0 && zeroCounters(s)
        fun requireIdle(s: CaptExtendedStatus) {
            when (Lbp2900Status.paper(latestInput, s)) {
                Lbp2900Status.Paper.OUT -> throw CaptRecoveryFailure("PAPER_OUT")
                Lbp2900Status.Paper.UNCONFIRMED -> throw CaptRecoveryFailure("CAPT_IDLE_VERIFY_FAILED")
                Lbp2900Status.Paper.VERIFIED -> if (!idleOffline(s) && !idleOnline(s))
                    throw CaptRecoveryFailure("CAPT_IDLE_VERIFY_FAILED")
            }
        }
        var s = state()
        check(s.engineFlags == 0 && (s.engineCommunicationByte and 0xbf) == 0) {
            "Hardware/communication fault prevents printer clear"
        }
        // Pinned epilogue warns that clearing while Aux.PAPER_DELIVERY is set
        // can interrupt physical sheet delivery. A clear request is not a USB reset.
        val deliveryDeadline = now() + 15_000L
        var deliverySamples = 0
        while ((s.auxiliaryByte and 0x04) != 0 && now() < deliveryDeadline && deliverySamples++ < 126) {
            pause(120); s = state()
            check(s.engineFlags == 0 && (s.engineCommunicationByte and 0xbf) == 0) {
                "Hardware fault while awaiting paper delivery"
            }
        }
        if ((s.auxiliaryByte and 0x04) != 0) throw CaptRecoveryFailure("PAPER_DELIVERY_UNSETTLED")
        if (verifyOnly) {
            // The verification action cannot fall through to the global clear.
            // Historical nonzero counters are insufficient evidence of an idle printer.
            if (isPaperOut(s)) throw CaptRecoveryFailure("PAPER_OUT")
            if (!idleOffline(s) && !idleOnline(s)) throw CaptRecoveryFailure("CAPT_IDLE_VERIFY_FAILED")
            readInput()
            requireIdle(state())
        }
        if (verifyOnly || idleOffline(s)) {
            // Verify an already empty, free printer without destructive commands.
            // One newly owned reservation only; any rejection aborts this attempt.
            probe()
            s = state()
            requireIdle(s)
            return Cleared(true, "IDLE_RESERVE_RELEASE")
        }
        if ((s.basicStatusByte and 0x10) == 0) call(CaptJobProtocol.GO_OFFLINE, byteArrayOf(0, 0))
        val deadline = now() + 5_000L
        var samples = 0
        while ((s.basicStatusByte and 0x10) == 0 && now() < deadline && samples++ < 42) {
            pause(120)
            s = state()
            check(s.engineFlags == 0) { "Engine fault during printer clear" }
        }
        check((s.basicStatusByte and 0x10) != 0) { "Printer did not confirm offline; clear stopped" }
        if (s.engineFlags != 0 || (s.engineCommunicationByte and 0xbf) != 0 ||
            (s.auxiliaryByte and 0x04) != 0)
            throw CaptRecoveryFailure("PRINTER_STATUS")
        call(CaptJobProtocol.DISCARD_DATA)
        call(CaptJobProtocol.CLEAR_MIS_PRINT)
        call(CaptJobProtocol.CLEAR_ERROR)
        call(CaptJobProtocol.GO_ONLINE, CaptJobProtocol.goOnlineSettings())
        var online: CaptExtendedStatus? = null
        val onlineDeadline = now() + 5_000L
        repeat(42) {
            if (online == null && now() <= onlineDeadline) {
                s = state()
                check(s.engineFlags == 0 && (s.engineCommunicationByte and 0xbf) == 0) {
                    "Hardware/communication fault during printer clear"
                }
                if (s.engineCommunicationByte == 0 && (s.basicStatusByte and 0x9e) == 0 &&
                    zeroCounters(s) && (s.auxiliaryByte and 0x06) == 0) online = s
                else if (now() < onlineDeadline) pause(120)
            }
        }
        check(online != null) { "Printer clear was not confirmed by online status/zero counters" }
        probe()
        s = state()
        check(s.engineFlags == 0 && s.engineCommunicationByte == 0 &&
            (s.basicStatusByte and 0x9e) == 0 && zeroCounters(s) && (s.auxiliaryByte and 0x06) == 0) {
            "Printer changed state after release; clear not confirmed"
        }
        // Engine/input readiness is not a physical paper-tray presence sensor.
        return Cleared(Lbp2900Status.paper(latestInput, s) == Lbp2900Status.Paper.VERIFIED)
    }
}

class CaptRecoveryFailure(val code: String) : IllegalStateException(code)

class CaptPaperOut(val status: CaptExtendedStatus) : IllegalStateException("Printer reports paper-out; user continuation required")
class CaptPrintCancelled : IllegalStateException("Print cancellation requested")
