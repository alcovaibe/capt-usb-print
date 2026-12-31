package com.cryonum.captusbprint.core

/**
 * LBP2900 only. Input byte 2 bit 6 is an observed admission hint, not a sensor
 * for an empty tray or a jam. It can veto a probe, never overrule Extended.
 */
internal object Lbp2900Status {
    enum class Paper { VERIFIED, UNCONFIRMED, OUT }

    fun inputHint(input: ByteArray?): Boolean = input != null && input.size >= 3 &&
        input[0].toInt() == 0 && (input[2].toInt() and 0x40) != 0

    fun paper(input: ByteArray?, status: CaptExtendedStatus): Paper = when {
        CaptPrinterRecovery.isPaperOut(status) -> Paper.OUT
        !inputHint(input) -> Paper.UNCONFIRMED
        status.paperAvailabilityByte != 0x80 || status.engineFlags != 0 ||
            status.engineCommunicationByte != 0 || (status.secondaryByte and 2) != 0 ||
            (status.basicStatusByte and 0x8e) != 0 || (status.auxiliaryByte and 6) != 0 -> Paper.UNCONFIRMED
        else -> Paper.VERIFIED
    }

    /** Active jobs may be busy. NOT_READY is tolerated only during the explicit
     * offline/online transition, never at the decode or completion barrier. */
    fun checkActive(s: CaptExtendedStatus, changingMode: Boolean, allowOffline: Boolean) {
        if (CaptPrinterRecovery.isPaperOut(s)) throw CaptPaperOut(s)
        val blocked = if (changingMode) 0x80 else if (allowOffline) 0x82 else 0x92
        if (s.engineFlags != 0 || s.engineCommunicationByte != 0 || s.paperAvailabilityByte != 0x80 ||
            (s.basicStatusByte and blocked) != 0 || (s.secondaryByte and 2) != 0 || s.pageReceived == null)
            throw CaptRecoveryFailure("PRINTER_STATUS")
    }

    /** A bounded Input/Extended refresh. A paper-out in the print loop is handed
     * to the stop path immediately, never interpreted as an accepted page. */
    fun settle(
        readExtended: () -> CaptExtendedStatus,
        readInput: () -> Unit,
        now: () -> Long,
        pause: (Long) -> Unit,
        stopOnPaperOut: Boolean = false,
        observe: (CaptExtendedStatus) -> Unit = {}
    ): CaptExtendedStatus {
        val deadline = now() + 5_000L
        repeat(21) { index ->
            val s = readExtended()
            if (now() > deadline) throw CaptRecoveryFailure("CAPT_INPUT_STATUS_TIMEOUT")
            observe(s)
            if (stopOnPaperOut && CaptPrinterRecovery.isPaperOut(s)) return s
            if ((s.secondaryByte and 2) == 0) return s
            if (s.engineFlags != 0 || s.pageReceived == null ||
                (s.engineCommunicationByte != 0 && !CaptPrinterRecovery.isPaperOut(s)) ||
                (s.basicStatusByte and 0x80) != 0) throw CaptRecoveryFailure("PRINTER_STATUS")
            if (index == 20 || now() >= deadline) throw CaptRecoveryFailure("CAPT_INPUT_STATUS_TIMEOUT")
            readInput()
            if (now() > deadline) throw CaptRecoveryFailure("CAPT_INPUT_STATUS_TIMEOUT")
            pause(minOf(250L, (deadline - now()).coerceAtLeast(0L)))
        }
        error("Unreachable status budget")
    }
}
