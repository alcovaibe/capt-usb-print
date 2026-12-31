package com.cryonum.captusbprint.core

/** Bounded Stage C counters; the accepted two-sheet Stage B helpers stay unchanged. */
internal object DocumentPageProgress {
    private fun target(initial: Int, page: Int): Int {
        require(page in 1..JobSpecification.MAX_OUTPUT_PAGES) { "Invalid document sheet count" }
        require(initial in 0..0xffff - page) { "Unverified CAPT counter rollover" }
        return initial + page
    }

    /** This engine submits one side at a time, starting from a verified zero
     * baseline. No stage can advance beyond this descriptor or move backwards.
     * Physical output before StartPrint would belong to a different attempt. */
    fun observe(previous: CaptPageCounters, status: CaptExtendedStatus, page: Int,
                started: Boolean): CaptPageCounters {
        if (status.pageReceived == null) throw CaptRecoveryFailure("PRINTER_STATUS")
        val current = CaptPageCounterProgress.snapshot(status)
        val physicalLimit = if (started) page else page - 1
        val received = current.received
        if (received == null || previous.received == null || received !in previous.received..page ||
            current.decoding !in previous.decoding..page ||
            current.printing !in previous.printing..physicalLimit ||
            current.out !in previous.out..physicalLimit ||
            current.completed !in previous.completed..physicalLimit ||
            (!started && (status.auxiliaryByte and 4) != 0 && !CaptPrinterRecovery.isPaperOut(status)))
            throw CaptRecoveryFailure("PRINTER_STATUS")
        return current
    }

    fun decoded(initial: CaptPageCounters, current: CaptExtendedStatus, page: Int): Boolean =
        CaptPageCounterProgress.snapshot(current).decoding == target(initial.decoding, page)

    fun completed(initial: CaptPageCounters, current: CaptExtendedStatus, page: Int): Boolean {
        val expectedOut = target(initial.out, page)
        val expectedCompleted = target(initial.completed, page)
        val now = CaptPageCounterProgress.snapshot(current)
        return now.out == expectedOut && now.completed == expectedCompleted &&
            CaptPageCounterProgress.hasNoOutstandingPage(current)
    }
}
