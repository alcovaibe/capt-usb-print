package com.cryonum.captusbprint

import com.cryonum.captusbprint.core.JobSpecification
import com.cryonum.captusbprint.printservice.*
import com.cryonum.captusbprint.queue.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class QueueAudit015Test {
    private fun DocumentQueue.finish(id: Long, count: Int = 1) {
        assertEquals(id, next()!!.id)
        update(id, QueuePhase.WAITING_PRINTER)
        update(id, QueuePhase.TRANSMITTING, usbStarted = true)
        update(id, QueuePhase.WAITING_CONFIRMATION, confirmed = count)
        update(id, QueuePhase.COUNTER_CONFIRMED)
    }

    @Test fun oneApprovalDoesNotStartLaterJobsEvenWithValidUsb() {
        for (format in listOf("PDF", "SYSTEM_PDF")) for (restored in listOf(false, true)) {
            val parent = QueueRecord(10, "PDF", 2, QueuePhase.OUTCOME_UNKNOWN, usbStarted = true)
            val later = QueueRecord(11, format, 1)
            val q = DocumentQueue()
            if (restored) q.restore(listOf(parent, later), true, publishedQueued = setOf(11L))
            else { q.add(parent); q.add(later) }
            q.addRecovery(10, QueueRecord(12, "PDF", 1, recoveredFromId = 10))
            q.resumeAfterInspection(reviewed = setOf(10L), only = 12L)
            q.finish(12)
            assertTrue(q.paused)
            assertNull(q.next())
            assertEquals(later, q.snapshot().single { it.id == 11L })
            q.resumeAfterInspection()
            q.finish(11)
        }
    }

    @Test fun paperAndStackApprovalsStopAtTheDocumentBoundary() {
        for (turn in listOf(false, true)) {
            val q = DocumentQueue()
            q.add(QueueRecord(10, "PDF", 2, manualDuplex = turn))
            q.add(QueueRecord(11, "PDF", 1))
            q.next()
            if (turn) {
                q.update(10, QueuePhase.WAITING_PRINTER)
                q.update(10, QueuePhase.TRANSMITTING, usbStarted = true)
                q.update(10, QueuePhase.WAITING_CONFIRMATION, 1)
                q.pauseForPrinter()
                q.parkSegment(10, 1, true)
                assertThrows(IllegalStateException::class.java) { q.resumeAfterInspection() }
                q.resumeAfterInspection(turned = true)
            } else {
                q.update(10, QueuePhase.WAITING_PAPER, failure = PAPER_PREFLIGHT)
                q.resumePaper(10)
            }
            q.finish(10, 2)
            assertTrue(q.paused)
            assertNull(q.next())
        }
    }

    @Test fun sideAndCopySurviveNUpReverseAndRepeatedRecovery() {
        assertEquals(listOf(6), JobSpecification.create(7, "6", 1).plannedSide(0).pages)
        val reversed = JobSpecification.create(7, "3-5", 2, reverse = true)
        assertEquals(listOf(5, 4, 3, 5, 4, 3), reversed.outputPageOrder.indices.map { reversed.plannedSide(it).pages.single() })
        val plan = JobSpecification.create(8, "", 2, pagesPerSheet = 4)
        val tail = plan.remainingAfterManualCheck(1).remainingAfterManualCheck(1)
        assertEquals(PlannedSide(listOf(1,2,3,4), 2, null), tail.plannedSide(0))
        assertEquals(plan.plannedSide(3), tail.plannedSide(1))
    }

    @Test fun secondPassIdentifiesItsPhysicalFrontAfterRestart() {
        val plan = JobSpecification.create(6, "", 1, manualDuplex = true)
        assertEquals(listOf(1,3,5,6,4,2), plan.outputPageOrder.map { it + 1 })
        assertNull(plan.remainingAfterManualCheck(2).plannedSide(0).frontPage)
        assertEquals(1, plan.remainingAfterManualCheck(2).paperTurnAt)
        assertEquals(PlannedSide(listOf(6),1,5), plan.remainingAfterManualCheck(3).plannedSide(0))
        assertEquals(PlannedSide(listOf(4),1,3), plan.remainingAfterManualCheck(4).plannedSide(0))
        val q = DocumentQueue()
        q.restore(listOf(QueueRecord(20, "PDF", 2, manualDuplex = true)), publishedQueued = setOf(20L))
        q.requireStackCheck(20)
        assertThrows(IllegalStateException::class.java) { q.resumeAfterInspection() }
        q.resumeAfterInspection(turned = true)
        assertFalse(q.next()!!.duplexAwaitingTurn)
    }

    @Test fun failedCopyCannotUndoConfirmationButFailedCheckpointStopsAdmission() {
        val q = DocumentQueue()
        q.add(QueueRecord(1,"PDF",1))
        q.add(QueueRecord(2,"PNG",1))
        q.finish(1)
        var warning = false
        diagnosticCopy({ warning = true }) { throw IOException("disk full") }
        assertTrue(warning)
        assertEquals(QueuePhase.COUNTER_CONFIRMED, q.snapshot().first().phase)
        assertEquals(1, q.snapshot().first().confirmed)
        q.persistenceFailed(1)
        assertEquals(QueuePhase.OUTCOME_UNKNOWN, q.snapshot().first().phase)
        assertTrue(q.paused)
        assertNull(q.next())
        val early = DocumentQueue()
        early.add(QueueRecord(3,"PDF",1))
        early.next()
        early.persistenceFailed(3)
        assertFalse(early.snapshot().single().usbStarted)
        assertTrue(early.paused)
    }

    @Test fun failedManifestPublicationRetainsPreviousFileAndSource() {
        val dir = Files.createTempDirectory("retention").toFile()
        try {
            val source = File(dir, "source.bin").apply { writeText("original") }
            val metadata = File(dir, "manual-recovery.json").apply { writeText("old") }
            val raster = File(dir, "page-1.bin").apply { writeText("tmp") }
            assertThrows(IOException::class.java) { retainSourceFiles(dir) {
                File(dir, "manual-recovery.json.new").writeText("incomplete")
                throw IOException("no space")
            } }
            assertEquals("old", metadata.readText())
            assertTrue(raster.exists())
            retainSourceFiles(dir) {
                assertTrue(raster.exists())
                metadata.writeText("committed")
            }
            assertEquals("original", source.readText())
            assertEquals("committed", metadata.readText())
            assertFalse(raster.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun protectedHistoryIsNeverEvictedByExecutionOrder() {
        val q = DocumentQueue { it == 80L }
        repeat(49) { q.add(QueueRecord(it + 1L, "PDF", 1, QueuePhase.COUNTER_CONFIRMED,
            confirmed = 1, completedAtMillis = 100L - it)) }
        q.addPriority(QueueRecord(80, "PDF", 1))
        q.next()
        q.update(80, QueuePhase.ERROR, failure = "CAPT_RESERVE_REJECTED")
        q.add(QueueRecord(81, "PDF", 1))
        assertTrue(q.snapshot().any { it.id == 80L })
        assertFalse(q.snapshot().any { it.id == 49L })
        val full = DocumentQueue { true }
        full.restore(q.snapshot())
        val before = full.snapshot()
        assertThrows(IllegalStateException::class.java) { full.add(QueueRecord(99, "PDF", 1)) }
        assertEquals(before, full.snapshot())
    }

    @Test fun boundedJoinDoesNotReleaseALiveWritersFiles() {
        val leases = QueueFileLeases()
        leases.acquire(1)
        val gate = CountDownLatch(1)
        val writer = Thread { gate.await(10, TimeUnit.SECONDS) }.apply { start() }
        try {
            assertFalse(waitForWriter(writer, 20))
            assertFalse(leases.requestDelete(1))
            assertTrue(leases.held(1))
        } finally { gate.countDown() }
        assertTrue(waitForWriter(writer, 5000))
        assertTrue(leases.release(1))
    }

    @Test fun androidRefusalRechecksStateAndNeverRetriesTheDocument() {
        var transitions = 0
        var state = FrameworkState.ACTIVE
        fun sync(attempt: Int) = synchronizeTerminal(FrameworkState.COMPLETED, attempt, { state }) {
            transitions++
            false
        }
        assertEquals(StatusSync.RETRY, sync(1))
        state = FrameworkState.COMPLETED
        assertEquals(StatusSync.DONE, sync(2))
        assertEquals(1, transitions)
        state = FrameworkState.CANCELLED
        assertEquals(StatusSync.CONFLICT, sync(2))
        assertEquals(1, transitions)
        state = FrameworkState.ACTIVE
        assertEquals(StatusSync.EXHAUSTED, sync(3))
        assertEquals(StatusSync.DONE, synchronizeTerminal(FrameworkState.COMPLETED, 1, { state }) {
            state = FrameworkState.COMPLETED
            false
        })
    }

    @Test fun archiveCannotExplainCurrentReadiness() {
        fun relation(at: Long, rev: String, session: String?) =
            OperationHistory(at, rev, "0.1.4", session).relation(300, 180, "abc", "0.1.4", "second")
        assertEquals(listOf("BEFORE_INCIDENT","OTHER_BUILD","CONNECTION_UNKNOWN"), relation(100,"old", null))
        assertEquals(listOf("OTHER_CONNECTION"), relation(200, "abc", "first"))
        assertTrue(relation(200, "abc", "second").isEmpty())
    }
}
