package com.cryonum.captusbprint

import com.cryonum.captusbprint.printservice.*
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

    @Test fun aDelayedPermissionForTheSameAddressCannotAdoptAnotherAttachment() {
        val selected = SystemUsbSelection(14, "usb")
        assertTrue(selected.matches(14, "usb"))
        assertFalse(selected.matches(15, "usb"))
        assertFalse(selected.matches(14, "other"))
        assertFalse(selected.matches(14, null))
        assertFalse(SystemUsbSelection(14, null).matches(14, "usb"))
    }

    @Test fun callbackFromOldBindingCannotPublishAfterReconnect() {
        data class Handle(val id: Int)
        val submitted = Handle(1)
        assertTrue(acceptsIntakeCallback(true, submitted, submitted))
        assertFalse(acceptsIntakeCallback(false, submitted, submitted))
        assertFalse(acceptsIntakeCallback(true, submitted.copy(), submitted))
        assertFalse(acceptsIntakeCallback(true, null, submitted))
    }

    @Test fun tagCannotReconcileOrCancelAnUnrelatedLocalJob() {
        val records = listOf(job, QueueRecord(12L, "PDF", 1))
        assertEquals(job, taggedSystemRecord("capt-queue:11", records))
        for (invalid in listOf(null, "11", "capt-queue:+11", "capt-queue:011", "capt-queue:12",
                "capt-queue:0", "capt-queue:", "capt-intake", "capt-queue:111111111111111111111111")) {
            assertNull(taggedSystemRecord(invalid, records))
        }
    }

    @Test fun startAndBlockRetriesAreBoundedButObserveLateFrameworkSuccess() {
        val attempts = StatusAttempts()
        var calls = 0
        repeat(5) { index ->
            val result = attempts.tryChange({ false }, { calls++; false })
            assertEquals(if (index < 2) StatusSync.RETRY else StatusSync.EXHAUSTED, result)
        }
        assertEquals(3, calls)
        var applied = true
        assertEquals(StatusSync.DONE, attempts.tryChange({ applied }, { error("already active") }))
        applied = false
        assertEquals(StatusSync.DONE, attempts.tryChange({ applied }, { applied = true; false }))
    }

    @Test fun failedStateReadsDoNotAuthorizeIntakeAndThrowingTransitionsAreRechecked() {
        val attempts = StatusAttempts()
        var calls = 0
        repeat(5) {
            attempts.tryChange({ error("read failed") }, { calls++; true })
        }
        assertTrue(attempts.exhausted)
        assertEquals(0, calls)
        assertEquals(StatusSync.DONE, attempts.tryChange({ true }, { false }))
        var applied = false
        assertEquals(StatusSync.DONE, attempts.tryChange({ applied }, {
            applied = true
            error("reply lost")
        }))
        assertFalse(attempts.exhausted)
    }

    @Test fun lostLastReplyStillChecksAndroidBeforeDeclaringExhaustion() {
        var state = FrameworkState.ACTIVE
        assertEquals(StatusSync.DONE, synchronizeTerminal(FrameworkState.COMPLETED, 3, { state }) {
            state = FrameworkState.COMPLETED
            error("reply lost")
        })
    }
}
