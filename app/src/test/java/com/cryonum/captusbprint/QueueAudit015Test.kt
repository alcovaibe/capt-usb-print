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
    @Test fun cancellingWhilePromotingInterruptsTheWriterAndShortensTheWait() {
        val entered = CountDownLatch(1)
        val exit = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val writer = Thread {
            entered.countDown()
            try { exit.await() } catch (_: InterruptedException) {
                interrupted.countDown()
                exit.await() // simulate a writer that cannot leave native code yet
            }
        }.apply { start() }
        var polls = 0
        var stops = 0
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val before = System.nanoTime()
            assertFalse(waitForWriter(writer, 15_000, 30,
                stopping = { ++polls >= 2 }, onStop = { stops++; writer.interrupt() }))
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before) < 5_000)
            assertTrue(interrupted.await(2, TimeUnit.SECONDS))
            assertEquals(1, stops)
            assertTrue(writer.isAlive)
        } finally {
            exit.countDown()
            writer.join(2_000)
        }
        assertFalse(writer.isAlive)
    }

    @Test fun confirmOnlyTheDisplayedOrderAndSamePendingAndroidDocuments() {
        val waiting = listOf(QueueRecord(12, "PDF", 3), QueueRecord(10, "SYSTEM_PDF", 1))
        val ids = linkedSetOf(12L, 10L)
        val pending = setOf("android-a")
        assertTrue(sameResumeSelection(waiting, ids, pending, pending, null))
        assertFalse(sameResumeSelection(waiting.reversed(), ids, pending, pending, null))
        assertFalse(sameResumeSelection(waiting, ids, setOf("android-b"), pending, null))
        assertFalse(sameResumeSelection(waiting, ids, pending, emptySet<String>(), null))
        assertFalse(sameResumeSelection(waiting, ids, pending, pending, 12L))
    }

    @Test fun repeatPauseOrServiceStartFailureRevokesBackPassPermission() {
        val plan = JobSpecification.create(6, "", 1, manualDuplex = true)
        val q = DocumentQueue(isBackPass = { plan.isBackPass(it.confirmed) })
        q.add(QueueRecord(1,"PDF",6, manualDuplex = true))
        q.add(QueueRecord(2,"PDF",1))
        q.next()
        for (count in 3..4) {
            q.update(1, QueuePhase.WAITING_PRINTER)
            q.update(1, QueuePhase.TRANSMITTING, usbStarted = true)
            q.update(1, QueuePhase.WAITING_CONFIRMATION, confirmed = count)
            q.pauseForPrinter()
            val row = q.parkSegment(1, count, paperTurn = count == 3)
            assertTrue(row.duplexAwaitingTurn)
            assertEquals(if (count == 3) 5 else 3, plan.plannedSide(count).frontPage)
            q.resumeAfterInspection(turned = true)
            q.pauseForPrinter() // failure after acceptance but before service startup
            assertThrows(IllegalStateException::class.java) { q.resumeAfterInspection() }
            assertNull(q.next())
            q.resumeAfterInspection(turned = true)
            assertEquals(1L, q.next()!!.id)
        }
        q.cancel(1)
        q.update(1, QueuePhase.CANCELLED)
        assertTrue(q.paused)
        assertNull(q.next())
    }

    @Test fun suffixReprintAndRestoredBackSideCannotBypassStackCheck() {
        val plan = JobSpecification.create(6, "", 1, manualDuplex = true).remainingAfterManualCheck(4)
        for (restore in listOf(false, true)) {
            val q = DocumentQueue(isBackPass = { plan.isBackPass(it.confirmed) })
            val row = QueueRecord(21, "PDF", 2, manualDuplex = true, reprintOfId = 12)
            if (restore) q.restore(listOf(row), publishedQueued = setOf(21L))
            else { q.add(row.copy(ready = false)); q.activate(21) }
            assertTrue(q.paused && q.snapshot().single().duplexAwaitingTurn)
            assertThrows(IllegalStateException::class.java) { q.resumeAfterInspection() }
            assertThrows(IllegalStateException::class.java) { plan.checkResumePlan(row.copy(manualDuplex = false)) }
            q.resumeAfterInspection(turned = true)
            assertEquals(21L, q.next()!!.id)
        }
    }

    @Test fun restoredRasterCannotBorrowUnusedPagesOrCrossTheTurn() {
        val plan = JobSpecification.create(6, "", 1, manualDuplex = true)
        plan.checkRasterKeys(setOf(0, 2, 4), 2, true, 8)
        plan.checkRasterKeys(setOf(5, 3, 1), 4, true, 8)
        assertThrows(IllegalStateException::class.java) { plan.checkRasterKeys(setOf(4, 5, 3, 1), 4, true, 8) }
        assertThrows(IllegalStateException::class.java) { plan.checkRasterKeys(setOf(5, 1), 4, true, 8) }
        val grouped = JobSpecification.create(8, "", 1, pagesPerSheet = 2).remainingAfterManualCheck(1)
        grouped.checkRasterKeys(setOf(2, 4, 6), 0, true, 4)
        assertThrows(IllegalStateException::class.java) { grouped.checkRasterKeys(setOf(1, 2, 4, 6), 0, true, 4) }
    }

    @Test fun deviceGuardChecksTheSelectedJobEvenIfAnotherRestoredJobIsFirst() {
        val q = DocumentQueue()
        val first = QueueRecord(1, "PDF", 2)
        val second = QueueRecord(2, "PDF", 1, manualDuplex = true, duplexAwaitingTurn = true)
        q.restore(listOf(first, second), publishedQueued = setOf(1L,2L))
        q.resumeAfterInspection(turned = true, only = 2L)
        assertEquals(2L, q.candidate()!!.id)
        q.finish(2)
        assertTrue(q.paused)
        assertNull(q.next())
    }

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
        val copied = OperationHistory(200, "abc", "0.1.5", "second", 1388)
        assertEquals(listOf("OTHER_BUILD"), copied.relation(300, 180, "abc", "0.1.5", "second", 1389))
    }

    @Test fun failedLatestCopyCannotMakeAnOldMaintenanceReportCurrent() {
        val actual = QueueRecord(10, "PDF", 2, QueuePhase.ERROR, usbStarted = true, completedAtMillis = 250)
        val rows = listOf(actual, actual.copy(id = 9, completedAtMillis = 130),
            actual.copy(id = 11, completedAtMillis = 350), actual.copy(id = 12, usbStarted = false, completedAtMillis = 270))
        val live = lastUsbCheckpoint(rows, 300)
        assertEquals(actual, live)
        val clear = OperationHistory(220, "abc", "0.1.5", "first")
        assertEquals(listOf("BEFORE_INCIDENT"), clear.relation(300, live?.completedAtMillis, "abc", "0.1.5", "first"))
    }
}
