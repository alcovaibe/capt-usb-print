package com.cryonum.captusbprint

import com.cryonum.captusbprint.core.DocumentContinuation
import com.cryonum.captusbprint.core.JobSpecification
import com.cryonum.captusbprint.queue.*
import com.cryonum.captusbprint.usb.CaptUsbOwnership
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class QueueReliabilityTest {
    @Test fun enablingEmptyQueueNeverReplaysTheHistory() {
        val q = DocumentQueue()
        val finished = QueueRecord(10, "PDF", 2, QueuePhase.COUNTER_CONFIRMED, confirmed = 2)
        q.restore(listOf(finished), wasPaused = true)
        assertTrue(q.paused)
        q.resumeAfterInspection()
        assertFalse(q.paused)
        assertNull(q.next())
        q.add(QueueRecord(11, "PDF", 1))
        assertEquals(11L, q.next()!!.id)
        assertNull(q.next())
        assertEquals(finished, q.snapshot().first())
    }

    @Test fun reviewPersistsForOnlyTheIncidentThatWasInspected() {
        val incident = QueueRecord(10, "PDF", 4, QueuePhase.OUTCOME_UNKNOWN, confirmed = 2, usbStarted = true)
        val q = DocumentQueue()
        q.restore(listOf(incident))
        assertTrue(q.paused)
        q.resumeAfterInspection(reviewed = setOf(10L))
        assertEquals(incident.copy(outcomeReviewed = true), q.snapshot().single())
        var rows = q.snapshot()
        repeat(2) {
            val restored = DocumentQueue()
            restored.restore(rows)
            assertFalse(restored.paused)
            assertNull(restored.next())
            rows = restored.snapshot()
        }
        val fresh = DocumentQueue()
        fresh.restore(rows + incident.copy(id = 11L))
        assertTrue(fresh.paused)
        assertEquals(setOf(11L), fresh.unreviewed())
        val interrupted = DocumentQueue()
        interrupted.restore(rows + QueueRecord(12, "PDF", 2, QueuePhase.PREPARING))
        assertTrue(interrupted.paused)
    }

    @Test fun activeReservationIsRecognizedOnlyUntilItsActualOwnerCloses() {
        CaptUsbOwnership.acquire(documentSession = "a").use {
            assertTrue(CaptUsbOwnership.ownsDocument("a"))
            assertFalse(CaptUsbOwnership.ownsDocument("b"))
            assertThrows(IllegalStateException::class.java) { CaptUsbOwnership.acquire(testPage = true) }
        }
        assertFalse(CaptUsbOwnership.ownsDocument("a"))
        var released = 0
        val test = CaptUsbOwnership.acquire(testPage = true, onClose = { released++ })
        try {
            assertTrue(CaptUsbOwnership.isTest())
            assertTrue(CaptUsbOwnership.isAuxiliary())
            assertFalse(CaptUsbOwnership.ownsDocument("a"))
        } finally {
            test.close()
            test.close()
        }
        assertEquals(1, released)
        assertFalse(CaptUsbOwnership.isTest())
        CaptUsbOwnership.acquire(auxiliaryProbe = true).use {
            assertTrue(CaptUsbOwnership.isAuxiliary())
            assertFalse(CaptUsbOwnership.isTest())
        }
        assertFalse(CaptUsbOwnership.isAuxiliary())
    }

    @Test fun cancelBeforeRecoveryPublicationRetainsParentAndPublishesNothing() {
        val parent = QueueRecord(10, "PDF", 4, QueuePhase.OUTCOME_UNKNOWN, confirmed = 2, usbStarted = true)
        val q = DocumentQueue()
        q.restore(listOf(parent))
        val generation = AtomicLong(18)
        val ticket = RecoveryTicket(parent.id, generation.get())
        val copied = CountDownLatch(1)
        val publish = CountDownLatch(1)
        val result = AtomicReference<Throwable?>()
        val child = QueueRecord(11, "PDF", 2, recoveredFromId = 10L)
        val worker = Thread {
            try {
                ticket.checkCurrent(parent.id, generation.get())
                copied.countDown()
                check(publish.await(5, TimeUnit.SECONDS))
                synchronized(q) {
                    ticket.checkCurrent(parent.id, generation.get())
                    q.addRecovery(parent.id, child)
                }
            } catch (error: Throwable) { result.set(error) }
        }
        worker.start()
        try {
            assertTrue(copied.await(5, TimeUnit.SECONDS))
            synchronized(q) { generation.incrementAndGet() }
        } finally {
            publish.countDown()
            worker.join(5000)
        }
        assertFalse(worker.isAlive)
        assertTrue(result.get() is CancellationException)
        assertEquals(listOf(parent), q.snapshot())
        assertFalse(q.hasRunnableWork())
        q.addRecovery(parent.id, child)
        q.cancel(child.id)
        assertFalse(q.hasRunnableWork())
        assertThrows(IllegalStateException::class.java) { q.addRecovery(parent.id, child.copy(id = 12L)) }
    }

    @Test fun wrongFirstDeviceAndSameAddressAfterReplugAreBothRefused() {
        val guard = QueueConnectionGuard("a", 9L)
        assertThrows(IllegalStateException::class.java) { guard.observe("b", 9L) }
        assertThrows(IllegalStateException::class.java) { guard.observe("a", 10L) }
        assertEquals("a", guard.observe("a", 9L))
        assertThrows(IllegalStateException::class.java) { QueueConnectionGuard("").observe("a") }
    }

    @Test fun failedIntentRollsBackBeforeServiceCanStart() {
        var busy = true
        var sent = false
        val error = assertThrows(IllegalStateException::class.java) {
            persistMaintenanceIntent(write = { throw IOException("SIMULATED_FULL_DISK") },
                rollback = { busy = false })
            sent = true
        }
        assertEquals("QUEUE_PERSIST_FAILED", error.message)
        assertTrue(error.cause is IOException)
        assertFalse(busy || sent)
        persistMaintenanceIntent(write = { busy = true }, rollback = { fail("unexpected rollback") })
        assertTrue(busy)
    }

    @Test fun preflightPaperWaitIsExplicitAndFifoForImagesAndPdf() {
        for (format in listOf("PDF", "JPEG", "PNG", "SYSTEM_PDF")) {
            val q = DocumentQueue()
            q.add(QueueRecord(10, format, 1))
            q.add(QueueRecord(11, "PDF", 1))
            q.next()
            assertThrows(IllegalStateException::class.java) { q.update(10, QueuePhase.WAITING_PAPER) }
            val waiting = q.update(10, QueuePhase.WAITING_PAPER, failure = PAPER_PREFLIGHT)
            assertFalse(waiting.usbStarted)
            assertEquals(0, waiting.confirmed)
            assertNull(q.next())
            val restored = DocumentQueue()
            restored.restore(q.snapshot(), resumable = setOf(10L), publishedQueued = setOf(11L))
            assertNull(restored.next())
            restored.resumePaper(10)
            assertEquals(10L, restored.next()!!.id)
            assertEquals(0, restored.snapshot().first().confirmed)
        }
    }

    @Test fun emptyTrayBeforeSecondBatchPreservesTheConfirmedBoundary() {
        val q = DocumentQueue()
        q.add(QueueRecord(10, "PDF", 5))
        q.next()
        q.update(10, QueuePhase.WAITING_PRINTER)
        q.update(10, QueuePhase.TRANSMITTING, usbStarted = true)
        q.update(10, QueuePhase.WAITING_CONFIRMATION, confirmed = 4)
        q.nextSegment(10, 4)
        q.update(10, QueuePhase.WAITING_PAPER, failure = PAPER_PREFLIGHT)
        assertTrue(q.paused)
        q.resumePaper(10)
        assertEquals(4, q.next()!!.confirmed)
        q.cancel(10)
        assertThrows(IllegalStateException::class.java) {
            q.update(10, QueuePhase.WAITING_PAPER, failure = PAPER_PREFLIGHT)
        }
    }

    @Test fun onlyAMatchingManifestCanProvideTheDigestForShortPdfReprint() {
        val digest = "AB".repeat(32)
        assertEquals(digest, retainedSourceDigest(7, 1, 7, 1024, 1024, digest))
        assertThrows(IllegalStateException::class.java) { retainedSourceDigest(7, 1, 8, 1024, 1024, digest) }
        assertThrows(IllegalStateException::class.java) { retainedSourceDigest(7, 1, 7, 1023, 1024, digest) }
        assertThrows(IllegalStateException::class.java) { retainedSourceDigest(7, 1, 7, 1024, 1024, "") }
    }

    @Test fun onlyResumablePaperWaitsOfferAContinueNotification() {
        val waiting = QueueRecord(10, "PDF", 4, QueuePhase.WAITING_PAPER, failure = PAPER_PREFLIGHT)
        assertEquals(PaperEvent.WAITING, paperEvent(waiting, false))
        assertEquals(PaperEvent.WAITING, paperEvent(waiting.copy(failure = "PAPER_OUT", confirmed = 2), true))
        assertEquals(PaperEvent.UNCERTAIN, paperEvent(waiting.copy(phase = QueuePhase.OUTCOME_UNKNOWN), true))
        assertNull(paperEvent(waiting.copy(phase = QueuePhase.ERROR, failure = "PAPER_OUT"), false))
    }

    @Test fun estimatesMatchIndependentBatchBoundariesAndDistinctRasterCounts() {
        val duplex = JobSpecification.create(14, "", 1, manualDuplex = true)
        val plans = listOf(JobSpecification.create(100, "", 1), JobSpecification.create(1000, "", 1),
            JobSpecification.create(1000, "", 2), JobSpecification.create(10, "", 4, collated = false),
            JobSpecification.create(17, "", 2, pagesPerSheet = 4), duplex,
            duplex.remainingAfterManualCheck(2), duplex.remainingAfterManualCheck(8))
        for (plan in plans) for (limit in listOf(1, 4, 8, 16)) for (staged in listOf(true, false)) {
            val order = plan.outputPageOrder
            val boundaries = (1..order.size).filter {
                it == order.size || it == plan.paperTurnAt || (staged && it % limit == 0)
            }
            var completed = 0
            for (base in 0..order.size) {
                if (boundaries.getOrNull(completed) == base) completed++
                assertEquals(boundaries.size - completed,
                    DocumentContinuation.batchesRemaining(plan, base, staged, limit))
            }
            for (first in setOf(0, 1, order.lastIndex)) {
                val budget = DocumentContinuation.RasterBudget(plan, staged, limit, first)
                val suffix = boundaries.filter { it > first }
                var base = first
                val prefix = order.take(first).toMutableSet()
                val tasks = suffix.map { end ->
                    val pages = order.subList(base, end)
                    assertEquals(pages, DocumentContinuation.segment(plan, base, staged, limit))
                    val cached = setOf(pages.first())
                    assertEquals(prefix.size + cached.count { it !in prefix }, budget.prepared(base, cached))
                    prefix.addAll(pages)
                    base = end
                    pages.toSet().size
                }
                var remaining = tasks.sum()
                base = first
                suffix.forEachIndexed { index, end ->
                    assertEquals(remaining, budget.tasks(base, emptySet()))
                    assertEquals(remaining - 1, budget.tasks(base, setOf(order[base])))
                    remaining -= tasks[index]
                    base = end
                }
            }
        }
    }

    @Test fun progressCanReuseRowsUntilButtonsOrIdentityChange() {
        val old = QueueRecord(1, "PDF", 20, QueuePhase.PREPARING)
        assertTrue(progressOnly(old, old.copy(preparedPages = 1, totalEtaSeconds = 12)))
        assertTrue(progressOnly(old, old.copy(phase = QueuePhase.WAITING_CONFIRMATION, confirmed = 4)))
        assertFalse(progressOnly(old, old.copy(cancelRequested = true)))
        assertFalse(progressOnly(old, old.copy(id = 2)))
        assertFalse(progressOnly(old, old.copy(phase = QueuePhase.WAITING_PAPER)))
        assertFalse(progressOnly(old, old.copy(phase = QueuePhase.OUTCOME_UNKNOWN)))
    }
}
