package com.cryonum.captusbprint

import com.cryonum.captusbprint.printservice.reconciliationError
import com.cryonum.captusbprint.queue.QueuePhase
import com.cryonum.captusbprint.queue.QueueRecord
import org.junit.Assert.*
import org.junit.Test

class SystemReconciliationTest {
    private val job = QueueRecord(11L, "SYSTEM_PDF", 1)

    @Test fun completedAndCancelledAreNotFailures() {
        assertNull(reconciliationError(job.copy(phase = QueuePhase.COUNTER_CONFIRMED, confirmed = 1), false))
        assertNull(reconciliationError(job.copy(phase = QueuePhase.CANCELLED), false))
        assertNull(reconciliationError(job, true))
    }

    @Test fun unknownAndMissingAreNotTheSame() {
        val unknown = job.copy(phase = QueuePhase.OUTCOME_UNKNOWN)
        assertEquals("OUTCOME_UNKNOWN", reconciliationError(unknown, false))
        assertEquals("USB_TIMEOUT", reconciliationError(unknown.copy(failure = "USB_TIMEOUT"), false))
        assertEquals("INTAKE_INTERRUPTED", reconciliationError(null, false))
        assertEquals("SERVICE_INTERRUPTED", reconciliationError(job, false))
        assertEquals("PAPER_OUT", reconciliationError(job.copy(phase = QueuePhase.WAITING_PAPER,
            failure = "PAPER_OUT"), true))
    }
}
