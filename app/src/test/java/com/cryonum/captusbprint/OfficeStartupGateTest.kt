package com.cryonum.captusbprint

import com.cryonum.captusbprint.office.OfficeFailure
import com.cryonum.captusbprint.office.OfficeStartupGate
import org.junit.Assert.*
import org.junit.Test

class OfficeStartupGateTest {
    @Test fun failedCleanupBlocksUntilRetryAndNeverSweepsLivePreviews() {
        val gate = OfficeStartupGate()
        var attempts = 0
        fun admit() = gate.check({ false }) { ++attempts == 2 }
        assertEquals(OfficeFailure.STARTUP_CLEANUP_FAILED, admit())
        assertFalse(gate.ready)
        assertNull(admit())
        assertTrue(gate.ready)
        assertNull(admit())
        assertEquals(2, attempts)
    }

    @Test fun unknownOrRunningWorkerPreventsCleanup() {
        val gate = OfficeStartupGate()
        fun probe(running: Boolean?) = gate.check({ running }) { error("Cleanup before confirmed exit") }
        assertEquals(OfficeFailure.STARTUP_UNKNOWN, probe(null))
        assertEquals(OfficeFailure.STARTUP_WORKER_ACTIVE, probe(true))
        assertFalse(gate.ready)
    }
}
