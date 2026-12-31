package com.cryonum.captusbprint

import com.cryonum.captusbprint.queue.*
import org.junit.Assert.*
import org.junit.Test

class StageCQueueTest {
    private fun job(id: Long) = QueueRecord(id, "PDF", 10)
    @Test fun stagedCopyCannotRaceAnExistingWorkerBeforeForegroundHandoff() {
        val q = DocumentQueue()
        q.add(job(1).copy(ready = false))
        assertNull(q.next())
        assertFalse(q.hasRunnableWork())
        q.activate(1)
        assertTrue(q.hasRunnableWork())
        assertEquals(1L, q.next()!!.id)
        val cancelled = DocumentQueue()
        cancelled.add(job(2).copy(ready = false)); cancelled.cancel(2)
        assertNull(cancelled.next())
        assertFalse(cancelled.hasRunnableWork())
        assertThrows(IllegalStateException::class.java) { cancelled.activate(2) }
    }

    @Test fun pauseNotificationRequiresParkedOrWaitingJobsAndNoActiveOrPaperWait() {
        assertTrue(canOfferPauseNotification(listOf(job(1)),true))
        assertFalse(canOfferPauseNotification(listOf(job(1)),false))
        assertFalse(canOfferPauseNotification(listOf(job(1).copy(ready=false)),true))
        assertFalse(canOfferPauseNotification(listOf(job(1),job(2).copy(phase=QueuePhase.WAITING_PAPER)),true))
        assertFalse(canOfferPauseNotification(listOf(job(1),job(2).copy(phase=QueuePhase.TRANSMITTING)),true))
        assertFalse(canOfferPauseNotification(emptyList(),true))
    }
    @Test fun paperNotificationNeverTreatsUncertainBoundaryAsResumable() {
        assertEquals(PaperEvent.WAITING,paperEvent(job(1).copy(phase=QueuePhase.WAITING_PAPER),false))
        assertEquals(PaperEvent.UNCERTAIN,paperEvent(job(1).copy(phase=QueuePhase.OUTCOME_UNKNOWN,
            failure="PRINTER_CLEAR_REQUIRED"),true))
        assertNull(paperEvent(job(1).copy(phase=QueuePhase.OUTCOME_UNKNOWN,failure="USB_TIMEOUT"),false))
        assertNull(paperEvent(job(1).copy(phase=QueuePhase.CANCELLED),true))
    }
    @Test fun completionNotificationRequiresConfirmedOutcomeNotJustFullCount() {
        assertTrue(isCompletionEvent(job(1).copy(phase=QueuePhase.COUNTER_CONFIRMED,confirmed=10)))
        assertFalse(isCompletionEvent(job(1).copy(phase=QueuePhase.OUTCOME_UNKNOWN,confirmed=10)))
        assertFalse(isCompletionEvent(job(1).copy(phase=QueuePhase.COUNTER_CONFIRMED,confirmed=9)))
        assertFalse(isCompletionEvent(job(1).copy(phase=QueuePhase.WAITING_CONFIRMATION,confirmed=10)))
    }
    @Test fun statisticsCountsOnlyConfirmedSidesAndDistinguishesUncertainJobs() {
        val rows=listOf(job(1).copy(phase=QueuePhase.COUNTER_CONFIRMED,confirmed=10),
            job(2).copy(phase=QueuePhase.OUTCOME_UNKNOWN,confirmed=4),job(3),
            job(4).copy(phase=QueuePhase.CANCELLED))
        val stats=QueueHistoryStatistics.from(rows)
        assertEquals(4,stats.jobs); assertEquals(1,stats.completed); assertEquals(1,stats.uncertain)
        assertEquals(1,stats.cancelled); assertEquals(1,stats.live)
        assertEquals(14L,stats.confirmedSides)
        assertEquals(0L,QueueHistoryStatistics.from(emptyList()).confirmedSides)
        val mixed=QueueHistoryStatistics.from(listOf(
            QueueRecord(10,"SYSTEM_PDF",10,phase=QueuePhase.COUNTER_CONFIRMED,confirmed=10),
            job(11).copy(phase=QueuePhase.OUTCOME_UNKNOWN,confirmed=3,reprintOfId=8),
            job(12)))
        assertEquals(13L,mixed.confirmedSides)
        assertEquals(1,mixed.systemJobs)
        assertEquals(10L,mixed.systemConfirmedSides)
        assertEquals(1,mixed.reprintJobs)
        assertEquals(3L,mixed.uncertainConfirmedSides)
    }
    @Test fun historyFilterDoesNotMutateQueueOrMatchDocumentContents() {
        val rows=listOf(job(1).copy(documentName="Report.pdf"),
            job(2).copy(phase=QueuePhase.ERROR,failure="USB_TIMEOUT"),
            job(3).copy(phase=QueuePhase.COUNTER_CONFIRMED,confirmed=10))
        assertEquals(listOf(1L),filterQueue(rows,QueueFilter.LIVE,"REPORT").map { it.id })
        assertEquals(listOf(2L),filterQueue(rows,QueueFilter.FAILED,"timeout").map { it.id })
        assertEquals(listOf(3L),filterQueue(rows,QueueFilter.COMPLETED,"").map { it.id })
        assertEquals(3,rows.size)
        assertEquals(listOf(3L),filterQueue(rows,QueueFilter.ALL,"COUNTER_CONFIRMED").map { it.id })
        assertEquals(listOf(4L),filterQueue(listOf(job(4).copy(reprintOfId=98)),QueueFilter.ALL,"98").map { it.id })
    }
    @Test fun removeSingleHistoryNeverDeletesLiveJobs() {
        val q = DocumentQueue(); q.add(job(1)); q.add(job(2)); q.cancel(1)
        assertThrows(IllegalStateException::class.java) { q.removeHistory(2) }
        q.removeHistory(1)
        assertEquals(listOf(2L),q.snapshot().map { it.id })
    }
    @Test fun completedHistoryRetentionNeverMakesOldRecordRunnable() {
        val q = DocumentQueue(); q.add(job(1)); q.next()
        q.update(1,QueuePhase.WAITING_PRINTER); q.update(1,QueuePhase.TRANSMITTING,usbStarted=true)
        q.update(1,QueuePhase.WAITING_CONFIRMATION,10); q.update(1,QueuePhase.COUNTER_CONFIRMED,10)
        q.markHistoryRetained(1,true)
        q.add(job(2).copy(ready=false,reprintOfId=1))
        assertNull(q.next())
        assertEquals(10,q.snapshot().first().confirmed)
        assertEquals(0,q.snapshot().last().confirmed)
        assertTrue(q.snapshot().first().historyRetained)
    }
    @Test fun disablingCompletedRetentionKeepsCountersAndLiveJobs() {
        val q=DocumentQueue()
        q.restore(listOf(job(1).copy(phase=QueuePhase.COUNTER_CONFIRMED,confirmed=10,historyRetained=true),job(2)),
            publishedQueued=setOf(2L))
        q.markHistoryRetained(1,false)
        assertFalse(q.snapshot().first().historyRetained)
        assertEquals(10,q.snapshot().first().confirmed)
        assertEquals(QueuePhase.QUEUED,q.snapshot().last().phase)
    }
    @Test fun waitingEditRejectsStaleParentAndCannotReplaceSystemJob() {
        val q = DocumentQueue(); q.add(job(1)); q.add(QueueRecord(2,"SYSTEM_PDF",10))
        q.pauseForPrinter()
        assertFalse(q.canReplaceWaiting(2))
        assertThrows(IllegalStateException::class.java) {
            q.replaceWaiting(1,QueueRecord(3,"SYSTEM_PDF",10,recoveredFromId=1))
        }
        q.replaceWaiting(1,job(4).copy(recoveredFromId=1))
        assertThrows(IllegalStateException::class.java) { q.replaceWaiting(1,job(5).copy(recoveredFromId=1)) }
        assertEquals(listOf(4L,2L),q.snapshot().filter { !it.phase.terminal }.map { it.id })
    }
    @Test fun editingAnUnstartedPdfKeepsQueuePositionAndConsumesOldIntent() {
        val q = DocumentQueue(); q.add(job(1)); q.add(job(2)); q.add(job(3))
        assertFalse(q.canReplaceWaiting(2))
        q.pauseForPrinter()
        q.replaceWaiting(2, job(4).copy(recoveredFromId=2))
        assertEquals(listOf(1L,4L,3L),q.snapshot().filter { !it.phase.terminal }.map { it.id })
        assertEquals(4L,q.snapshot().single { it.id==2L }.recoveryChildId)
        val p = com.cryonum.captusbprint.core.JobSpecification.create(7,"2-7",1,reverse=true)
        assertEquals(listOf(5,5,4,4,3,3),p.reviseWaiting("4-6",2,false).outputPageOrder)
        assertThrows(IllegalArgumentException::class.java) { p.reviseWaiting("1",1,true) }
    }
    @Test fun layoutCombinationMatrixPreservesSelectionCopiesAndRecoveryOrRejectsInvalidMixes() {
        val o = com.cryonum.captusbprint.core.Orientation.PORTRAIT
        val l = com.cryonum.captusbprint.core.Orientation.LANDSCAPE
        val parities = com.cryonum.captusbprint.core.PageParity.entries
        val c = com.cryonum.captusbprint.core.DocumentContinuation
        var valid = 0
        var invalid = 0
        for (parity in parities) for (reverse in listOf(false,true))
        for (copies in listOf(1,2)) for (collated in listOf(false,true))
        for (duplex in listOf(false,true)) for (n in listOf(1,2,4,8))
        for (orientation in listOf(o,l)) for (rotation in listOf(0,90))
        for (scale in listOf(0,100)) for (auto in listOf(false,true)) {
            val selected = (0..7).filter { parity.name == "ALL" ||
                (parity.name == "ODD" && it%2==0) || (parity.name == "EVEN" && it%2==1) }
                .let { if(reverse) it.reversed() else it }
            val allowed = (!duplex || (copies==1 && parity.name=="ALL" && !reverse)) &&
                (n==1 || (!duplex && orientation==o && rotation==0 && !auto)) &&
                (scale==0 || n==1)
            val build = {
                com.cryonum.captusbprint.core.JobSpecification.create(8,"",copies,orientation,
                    contentRotationDegrees=rotation,parity=parity,reverse=reverse,collated=collated,
                    manualDuplex=duplex,pagesPerSheet=n,scalePercent=scale,tonerSaver=true,contrastPercent=125,
                    margins=com.cryonum.captusbprint.core.PrintMargins(12,15,20,25),
                    autoOrientations=if(auto) List(8){ if(it%2==0) o else l } else null)
            }
            if (!allowed) {
                assertThrows(IllegalArgumentException::class.java) { build() }; invalid++; continue
            }
            val plan = build(); valid++
            assertEquals(selected,plan.pageIndices)
            assertEquals(selected,plan.sheetGroups.flatten())
            val keys=selected.chunked(n).map { it.first() }
            val expected=if(duplex) selected.filterIndexed { i,_ -> i%2==0 } +
                selected.filterIndexed { i,_ -> i%2==1 }.reversed()
                else if(collated) List(copies){keys}.flatten() else keys.flatMap { key -> List(copies){key} }
            assertEquals(expected,plan.outputPageOrder)
            val offset=plan.outputPageOrder.size/2
            val remaining=plan.remainingAfterManualCheck(offset)
            val restored=com.cryonum.captusbprint.core.JobSpecification.restorePrepared(
                remaining.pageIndices,remaining.copies,remaining.orientation,remaining.contentRotationDegrees,
                remaining.layout,remaining.pageOrientations,remaining.outputOffset,remaining.collated,
                remaining.manualDuplex,remaining.pagesPerSheet,remaining.scalePercent,remaining.tonerSaver,
                remaining.contrastPercent,remaining.margins)
            assertEquals(remaining,restored)
            assertEquals(expected.drop(offset),restored.outputPageOrder)
            for (limit in listOf(1,4,8,16)) {
                var base=0
                val result=ArrayList<Int>()
                while(base<expected.size) {
                    val segment=c.segment(plan,base,true,limit)
                    assertTrue(segment.size in 1..limit)
                    plan.paperTurnAt?.let { turn -> if(base<turn) assertTrue(base+segment.size<=turn) }
                    result.addAll(segment); base+=segment.size
                }
                assertEquals(expected,result)
            }
        }
        assertTrue(valid>0 && invalid>0)
    }
    @Test fun autoOrientationUsesEachSelectedPageAndPersistsAcrossManualRecovery() {
        val o = com.cryonum.captusbprint.core.Orientation.PORTRAIT
        val l = com.cryonum.captusbprint.core.Orientation.LANDSCAPE
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(4,"2-4",2,autoOrientations=listOf(o,l,o,l))
        assertEquals(l, plan.orientation)
        assertEquals(listOf(l,o,l,l,o,l), plan.outputPageOrder.map { plan.orientationForPage(it) })
        assertEquals(o, plan.remainingAfterManualCheck(1).orientationForPage(2))
        val restored = com.cryonum.captusbprint.core.JobSpecification.restorePrepared(plan.pageIndices, plan.copies,
            plan.orientation, 0, plan.layout, plan.pageOrientations)
        assertEquals(plan, restored)
    }
    @Test fun asymmetricMarginsRotateWithLogicalLandscapeAndSurviveRecovery() {
        val margins = com.cryonum.captusbprint.core.PrintMargins(12,20,30,40)
        val g = com.cryonum.captusbprint.document.A4PageGeometry
        val o = com.cryonum.captusbprint.core.Orientation.LANDSCAPE
        val logical = g.printableBox(o, margins)
        val physical = g.physicalPrintableBox(o, margins)
        assertEquals(g.PORTRAIT_WIDTH-logical.bottom, physical.left, 0.001)
        assertEquals(logical.left, physical.top, 0.001)
        val fit = g.fit(300,500,o,0,margins).content
        assertTrue(fit.left >= logical.left && fit.right <= logical.right + 0.001)
        assertTrue(fit.top >= logical.top && fit.bottom <= logical.bottom + 0.001)
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(7,"",1,margins=margins)
        assertEquals(margins, plan.remainingAfterManualCheck(2).margins)
        assertThrows(IllegalArgumentException::class.java) { com.cryonum.captusbprint.core.PrintMargins(0,11,11,11) }
    }
    @Test fun blankSelectionDoesNotReorderCopiesAndRejectsDuplexOrAllBlank() {
        val p = com.cryonum.captusbprint.core.JobSpecification.create(7,"2-7",2,reverse=true)
        val filtered = p.withoutBlankPages(setOf(5,2))
        assertEquals(listOf(6,4,3,1,6,4,3,1), filtered.outputPageOrder)
        assertThrows(IllegalArgumentException::class.java) { p.withoutBlankPages(p.pageIndices.toSet()) }
        val duplex = com.cryonum.captusbprint.core.JobSpecification.create(6,"",1,manualDuplex=true)
        assertThrows(IllegalArgumentException::class.java) { duplex.withoutBlankPages(setOf(0)) }
    }
    @Test fun contrastChangesIntermediateTonesButPreservesWhiteAndBlack() {
        val m = com.cryonum.captusbprint.document.MonochromeBands
        fun dots(color: Int, contrast: Int) = m.packArgb(IntArray(64) { color },16,0,4, contrastPercent = contrast)
            .sumOf { Integer.bitCount(it.toInt() and 255) }
        assertTrue(dots(0xff505050.toInt(), 200) > dots(0xff505050.toInt(), 100))
        assertTrue(dots(0xffb0b0b0.toInt(), 200) < dots(0xffb0b0b0.toInt(), 100))
        assertEquals(0, dots(-1, 50)); assertEquals(64, dots(0xff000000.toInt(), 50))
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(7,"",1,contrastPercent = 150)
        assertEquals(150, plan.remainingAfterManualCheck(2).contrastPercent)
    }
    @Test fun tonerSaverReducesBlackDotsAndSurvivesContinuation() {
        val m = com.cryonum.captusbprint.document.MonochromeBands
        val pixels = IntArray(16*4) { 0xff000000.toInt() }
        val normal = m.packArgb(pixels,16,0,4)
        val saved = m.packArgb(pixels,16,0,4, tonerSaver = true)
        fun dots(a: ByteArray) = a.sumOf { Integer.bitCount(it.toInt() and 255) }
        assertEquals(64, dots(normal))
        assertTrue(dots(saved) in 1..63)
        assertTrue(m.packArgb(IntArray(64) { -1 },16,0,4, tonerSaver = true).all { it == 0.toByte() })
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(7,"",1,tonerSaver = true)
        assertTrue(plan.remainingAfterManualCheck(2).tonerSaver)
    }
    @Test fun lowMemoryPolicyKeepsNativeStripSizeAndDoesNotLowerPdfResolution() {
        val p = com.cryonum.captusbprint.document.RasterMemoryPolicy
        assertEquals(64, p.pdfRows(true, 512L*1024*1024))
        assertEquals(64, p.pdfRows(false, 32L*1024*1024))
        assertEquals(256, p.pdfRows(false, 256L*1024*1024))
    }
    @Test fun etaIncludesMeasuredBatchOverheadWithoutInventingSamples() {
        val eta = QueueEta()
        eta.raster(1000); eta.raster(1000); eta.printed(2000); eta.printed(2000)
        assertEquals(4L to 12L, eta.estimate(4,4,2))
        eta.batchOverhead(3000); eta.batchOverhead(1000)
        assertEquals(4L to 16L, eta.estimate(4,4,2))
        assertEquals(0L to 0L, eta.estimate(0,0,0))
    }
    @Test fun exhaustedSpoolReservationDeletesIncompletePageAndNeverPublishesIt() {
        val dir=java.nio.file.Files.createTempDirectory("capt-spool-quota").toFile()
        try {
            for (budget in listOf(0L,12L,30L,300L)) {
                var reserved=0L
                val file=java.io.File(dir,"page.bin")
                val error=assertThrows(IllegalStateException::class.java) {
                    com.cryonum.captusbprint.document.StoredCaptPage.write(file,
                        produce={ accept ->
                            var y=0
                            while(y<com.cryonum.captusbprint.core.CaptTestPage.HEIGHT) {
                                val lines=minOf(64,com.cryonum.captusbprint.core.CaptTestPage.HEIGHT-y)
                                accept(y,ByteArray(620*lines)); y+=lines
                            }
                        },
                        encode={ _,_,_,_ -> ByteArray(20){1} },
                        cancelled={false},
                        reserve={ bytes ->
                            check(reserved+bytes<=budget) { "QUEUE_STORAGE_LIMIT" }
                            reserved+=bytes
                        })
                }
                assertEquals("QUEUE_STORAGE_LIMIT",error.message)
                assertFalse(file.exists())
                assertTrue(reserved<=budget)
            }
            val full=QueueStorageEstimate(0,1,0)
            assertFalse(full.fitsMinimum)
            assertFalse(com.cryonum.captusbprint.core.DocumentContinuation.canPrefetch(1,512L*1024*1024,0))
        } finally { dir.deleteRecursively() }
    }
    @Test fun storageEstimateUsesBoundedSpoolRangeAndNeverGuessesCompression() {
        val mib = 1024L * 1024
        val e = QueueStorageEstimate(5*mib, 4, 30*mib)
        assertTrue(e.fitsMinimum); assertFalse(e.fitsMaximum)
        assertEquals(5*mib + 4*562, e.minimumBytes)
        assertEquals(53*mib + 4*452, e.maximumBytes)
        assertFalse(QueueStorageEstimate(5*mib, 1, 5*mib).fitsMinimum)
        assertTrue(QueueStorageEstimate(0, 0, 0).fitsMaximum)
    }
    @Test fun speculativePreparationNeedsSeparateBoundedDiskAndMemoryBudget() {
        val c = com.cryonum.captusbprint.core.DocumentContinuation
        val mib = 1024L * 1024
        assertTrue(c.canPrefetch(4, 256*mib, 64*mib))
        assertFalse(c.canPrefetch(4, 64*mib, 64*mib))
        assertFalse(c.canPrefetch(4, 256*mib, 48*mib))
        assertFalse(c.canPrefetch(17, 512*mib, 512*mib))
    }
    @Test fun adaptiveBatchBoundariesAreStableAndRespectResourceCaps() {
        val c = com.cryonum.captusbprint.core.DocumentContinuation
        val mib = 1024L * 1024
        assertEquals(1, c.chooseBatchLimit(0, 32*mib, 256*mib))
        assertEquals(4, c.chooseBatchLimit(0, 96*mib, 256*mib))
        assertEquals(16, c.chooseBatchLimit(0, 512*mib, 256*mib))
        assertEquals(4, c.chooseBatchLimit(16, 512*mib, 60*mib))
        assertEquals(1, c.chooseBatchLimit(1, 512*mib, 256*mib))
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(151, "", 1)
        for (limit in listOf(1,4,8,16)) {
            var base = 0
            val visited = mutableListOf<Int>()
            while (base < 151) {
                val group = c.segment(plan, base, true, limit)
                assertTrue(group.size in 1..limit); visited.addAll(group); base += group.size
            }
            assertEquals((0..150).toList(), visited)
        }
        assertEquals(listOf(5,6,7), c.segment(plan, 5, true, 4))
    }
    @Test fun unknownSpoolIsNotDisposableAfterHistoryLoss() {
        assertTrue(shouldPreserveUnknownSpool(true, true))
        assertFalse(shouldPreserveUnknownSpool(false, true))
        assertFalse(shouldPreserveUnknownSpool(true, false))
    }
    @Test fun systemOriginSurvivesQueueRestoreWithoutLiveFrameworkHandle() {
        val q = DocumentQueue()
        q.restore(listOf(QueueRecord(1, "SYSTEM_PDF", 6), job(2)), publishedQueued = setOf(1L, 2L))
        assertTrue(q.snapshot().first().isSystemPrint)
        assertFalse(q.snapshot().last().isSystemPrint)
    }
    @Test fun optionalDocumentNameHintNeverNeedsProviderMetadataOrOpaqueId() {
        assertEquals("report.pdf", documentNameHint("primary:Download/report.pdf"))
        assertEquals("word.DOCX", documentNameHint("word.DOCX"))
        assertEquals("scan.png", documentNameHint("raw:/storage/emulated/0/scan.png"))
        assertNull(documentNameHint("msf:12345"))
        assertNull(documentNameHint("opaque-token"))
        assertNull(documentNameHint(null))
        assertNull(documentNameHint(".pdf"))
        assertEquals("word.docx", documentNameHint("word\u202e.docx"))
    }
    @Test fun multiFileHandoffIsAtomicAndNeverMergesDocuments() {
        val q = DocumentQueue()
        for (i in 1L..4L) q.add(QueueRecord(i, "PDF", 151, ready = false))
        assertThrows(IllegalStateException::class.java) { q.activateAll(listOf(1L, 99L)) }
        assertNull(q.next())
        q.activateAll(listOf(1L, 2L, 3L, 4L))
        assertEquals(4, q.snapshot().size)
        assertEquals(listOf(151, 151, 151, 151), q.snapshot().map { it.sheets })
        assertEquals(1L, q.next()!!.id)
    }
    @Test fun identicalBytesAndPrintParametersAreRequiredForContentDuplicate() {
        val a = com.cryonum.captusbprint.core.JobSpecification.create(151, "", 1)
        val b = com.cryonum.captusbprint.core.JobSpecification.create(151, "1-151", 1)
        assertTrue(samePrintIntent("hash", a, "hash", b))
        assertFalse(samePrintIntent("hash", a, "other", b))
        assertFalse(samePrintIntent("hash", a, "hash",
            com.cryonum.captusbprint.core.JobSpecification.create(151, "", 2)))
        assertFalse(samePrintIntent("hash", a, "hash", b.remainingAfterManualCheck(30)))
    }
    @Test fun repeatedSubmissionIsRejectedButFourIndependentJobsStaySeparate() {
        val q = DocumentQueue()
        for (i in 1L..4L) q.add(QueueRecord(i, "PDF", 151, submissionId = "request-$i"))
        assertEquals(listOf(151, 151, 151, 151), q.snapshot().map { it.sheets })
        assertEquals(4, q.snapshot().map { it.id }.distinct().size)
        val duplicate = DocumentQueue()
        duplicate.add(QueueRecord(1, "PDF", 151, submissionId = "same"))
        assertThrows(IllegalStateException::class.java) {
            duplicate.add(QueueRecord(2, "PDF", 151, submissionId = "same"))
        }
        assertEquals(1, duplicate.snapshot().size)
    }
    @Test fun recoveryParentIsConsumedExactlyOnceAcrossRestore() {
        val q = DocumentQueue(); q.add(job(1)); q.cancel(1)
        q.addRecovery(1, job(2).copy(recoveredFromId = 1))
        assertEquals(2L, q.snapshot().single { it.id == 1L }.recoveryChildId)
        val restored = DocumentQueue(); restored.restore(q.snapshot())
        assertThrows(IllegalStateException::class.java) {
            restored.addRecovery(1, job(3).copy(recoveredFromId = 1))
        }
        assertEquals(2, restored.snapshot().size)
    }
    @Test fun manualRecoveryGetsPriorityWithoutMergingOrDiscardingQueuedJobs() {
        val q = DocumentQueue()
        q.add(job(1)); q.add(job(2)); q.pauseForPrinter()
        q.addPriority(job(3))
        q.resumeAfterInspection()
        assertEquals(3L, q.next()!!.id)
        assertEquals(setOf(1L, 2L), q.snapshot().filter { it.phase == QueuePhase.QUEUED }.map { it.id }.toSet())
    }
    @Test fun pauseAtAcknowledgedBoundaryKeepsOriginalOffsetAndOwnerOrder() {
        val q = DocumentQueue(); q.add(job(1)); q.add(job(2)); q.next()
        q.update(1, QueuePhase.WAITING_PRINTER)
        q.update(1, QueuePhase.TRANSMITTING, usbStarted = true)
        q.update(1, QueuePhase.WAITING_CONFIRMATION, 8)
        q.pauseForPrinter()
        assertEquals(QueuePhase.QUEUED, q.parkSegment(1, 8).phase)
        assertNull(q.next())
        q.resumeAfterInspection()
        assertEquals(1L, q.next()!!.id)
        assertEquals(8, q.snapshot().first().confirmed)
    }
    @Test fun reorderWaitingNeverDisplacesActiveOrPartiallyPrintedOwner() {
        val q = DocumentQueue(); q.add(job(1)); q.add(job(2)); q.add(job(3))
        q.next()
        assertFalse(q.moveWaiting(1, 1))
        assertTrue(q.moveWaiting(3, -1))
        assertEquals(listOf(1L, 3L, 2L), q.snapshot().map { it.id })
        q.update(1, QueuePhase.WAITING_PRINTER)
        q.update(1, QueuePhase.TRANSMITTING, usbStarted = true)
        q.update(1, QueuePhase.WAITING_CONFIRMATION, 8)
        q.pauseForPrinter(); q.parkSegment(1, 8)
        assertFalse(q.moveWaiting(1, 1))
        q.resumeAfterInspection()
        assertEquals(1L, q.next()!!.id)
    }
    @Test fun interruptedIdleJobPreservesConfirmedBoundaryAndPauses() {
        val q = DocumentQueue(); q.add(job(1).copy(confirmed = 8, usbStarted = true))
        q.interruptIdle(1)
        assertEquals(QueuePhase.OUTCOME_UNKNOWN, q.snapshot().single().phase)
        assertEquals(8, q.snapshot().single().confirmed)
        assertEquals("SERVICE_INTERRUPTED", q.snapshot().single().failure)
        assertNull(q.next())
    }
    @Test fun bootRestoresOnlyPublishedVerifiedManifestJobsAndRequiresExplicitResume() {
        val q = DocumentQueue()
        q.restore(listOf(job(1).copy(confirmed = 8, usbStarted = true),
            job(2).copy(ready = false), job(3)), publishedQueued = setOf(1L, 2L, 3L))
        assertEquals(QueuePhase.QUEUED, q.snapshot()[0].phase)
        assertEquals(QueuePhase.ERROR, q.snapshot()[1].phase)
        assertNull(q.next())
        q.resumeAfterInspection()
        assertEquals(1L, q.next()!!.id)
        assertEquals(8, q.snapshot()[0].confirmed)
    }
    @Test fun usbReconnectCannotSilentlySwitchDeviceWithinAttempt() {
        val guard = QueueConnectionGuard()
        assertEquals("usb-1", guard.observe("usb-1"))
        assertEquals("usb-1", guard.observe("usb-1"))
        val failure = assertThrows(IllegalStateException::class.java) { guard.observe("usb-2") }
        assertEquals("USB_DEVICE_CHANGED", failure.message)
        assertEquals("usb-2", QueueConnectionGuard().observe("usb-2"))
    }
    @Test fun deletingLeasedSpoolIsDeferredUntilWorkerReturnsOwnership() {
        val leases = QueueFileLeases()
        leases.acquire(1)
        assertTrue(leases.held(1))
        assertEquals(setOf(1L), leases.ids())
        assertFalse(leases.requestDelete(1))
        assertFalse(leases.requestDelete(1))
        assertTrue(leases.requestDelete(2))
        assertThrows(IllegalStateException::class.java) { leases.acquire(1) }
        assertTrue(leases.release(1))
        assertTrue(leases.requestDelete(1))
        leases.acquire(1)
        assertFalse(leases.release(1))
    }
    @Test fun concurrentIntakesReserveQueueSlotsBeforePublication() {
        assertTrue(hasQueueAdmission(0, 0))
        assertTrue(hasQueueAdmission(1, 2))
        assertFalse(hasQueueAdmission(1, 3))
        assertFalse(hasQueueAdmission(4, 0))
        assertFalse(hasQueueAdmission(Int.MAX_VALUE, Int.MAX_VALUE))
    }
    @Test fun historyClearPreservesWaitingAndRecoverableJobs() {
        val q = DocumentQueue()
        q.add(job(1)); q.cancel(1); q.add(job(2)); q.cancel(2); q.add(job(3))
        q.clearHistory(setOf(2L))
        assertEquals(listOf(2L, 3L), q.snapshot().map { it.id })
        assertEquals(3L, q.next()!!.id)
    }
    @Test fun fifoAndSingleOwnerIncludePendingCancellation() {
        val q = DocumentQueue()
        q.add(job(1)); q.add(job(2)); q.add(job(3))
        assertEquals(1L, q.next()!!.id)
        assertThrows(IllegalStateException::class.java) { q.update(1, QueuePhase.COUNTER_CONFIRMED, 10) }
        assertNull(q.next())
        q.cancel(2)
        q.update(1, QueuePhase.WAITING_PRINTER)
        q.update(1, QueuePhase.TRANSMITTING, usbStarted = true)
        q.update(1, QueuePhase.WAITING_CONFIRMATION, 10)
        q.update(1, QueuePhase.COUNTER_CONFIRMED, 10)
        assertEquals(3L, q.next()!!.id)
        assertEquals(QueuePhase.CANCELLED, q.snapshot()[1].phase)
    }
    @Test fun uncertainOutcomePausesSuccessorsAndResumeDoesNotReplayFailedJob() {
        val q = DocumentQueue(); q.add(job(1)); q.add(job(2)); q.next()
        q.update(1, QueuePhase.WAITING_PRINTER)
        q.update(1, QueuePhase.TRANSMITTING, usbStarted = true)
        q.update(1, QueuePhase.WAITING_CONFIRMATION, 2)
        q.cancel(1)
        assertTrue(q.snapshot()[0].cancelRequested)
        q.update(1, QueuePhase.OUTCOME_UNKNOWN)
        assertTrue(q.paused); assertNull(q.next())
        q.resumeAfterInspection()
        assertEquals(2L, q.next()!!.id)
        assertEquals(2, q.snapshot()[0].confirmed)
        assertThrows(IllegalStateException::class.java) { q.update(1, QueuePhase.PREPARING) }
    }
    @Test fun preparationProgressDoesNotConfirmPhysicalSheets() {
        val q = DocumentQueue()
        q.add(QueueRecord(1, "PDF", 151))
        q.next()
        q.preparation(1, 0, 151)
        val progress = q.preparation(1, 37, 151)
        assertEquals(37, progress.preparedPages)
        assertEquals(151, progress.preparationTotal)
        assertEquals(0, progress.confirmed)
        assertThrows(IllegalArgumentException::class.java) { q.preparation(1, 36, 151) }
        assertThrows(IllegalArgumentException::class.java) { q.preparation(1, 152, 151) }
        q.cancel(1)
        val cancelled = q.update(1, QueuePhase.CANCELLED)
        assertEquals(37, cancelled.preparedPages)
        assertEquals(0, cancelled.confirmed)
    }
    @Test fun stagedPdfUsesFixedPhysicalBoundariesEvenWithRangesCopiesAndContinuation() {
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(30, "2,5,9,10-16", 2)
        val c = com.cryonum.captusbprint.core.DocumentContinuation
        val order = plan.outputPageOrder
        assertEquals(order.take(8), c.segment(plan, 0, true))
        assertEquals(order.subList(3, 8), c.segment(plan, 3, true))
        assertEquals(order.subList(8, 16), c.segment(plan, 8, true))
        assertEquals(order.drop(16), c.segment(plan, 16, true))
        assertEquals(order.drop(3), c.segment(plan, 3, false))
        assertEquals(10, c.preparedCount(plan, 10, setOf(order[10])))
        for (pages in listOf(151, 500)) {
            val large = com.cryonum.captusbprint.core.JobSpecification.create(pages, "", 1)
            var confirmed = 0
            val seen = ArrayList<Int>()
            while (confirmed < pages) {
                val batch = c.segment(large, confirmed, true)
                assertTrue(batch.size in 1..8)
                seen.addAll(batch)
                confirmed += batch.size
            }
            assertEquals(large.outputPageOrder, seen)
        }
    }

    @Test fun acknowledgedSegmentKeepsOwnershipAndCrashDoesNotReplay() {
        val q = DocumentQueue(); q.add(QueueRecord(1, "PDF", 151)); q.add(job(2))
        q.next()
        q.preparation(1, 8, 151)
        q.update(1, QueuePhase.WAITING_PRINTER)
        q.update(1, QueuePhase.TRANSMITTING, usbStarted = true)
        q.update(1, QueuePhase.WAITING_CONFIRMATION, 8)
        assertThrows(IllegalArgumentException::class.java) { q.nextSegment(1, 7) }
        assertEquals(QueuePhase.PREPARING, q.nextSegment(1, 8).phase)
        assertNull(q.next())
        assertEquals(8, q.snapshot().first().confirmed)
        q.preparation(1, 16, 151)
        val recovered = DocumentQueue()
        recovered.restore(q.snapshot())
        assertEquals(QueuePhase.OUTCOME_UNKNOWN, recovered.snapshot().first().phase)
        assertEquals(8, recovered.snapshot().first().confirmed)
        assertNull(recovered.next())
        q.cancel(1)
        q.update(1, QueuePhase.CANCELLED)
        assertEquals(2L, q.next()!!.id)
    }

    @Test fun oddEvenFilterUsesOriginalPageNumbersAndRejectsEmptySelection() {
                assertEquals(listOf(2, 4, 6), com.cryonum.captusbprint.core.JobSpecification.create(10, "2-8", 1,
            parity = com.cryonum.captusbprint.core.PageParity.ODD).pageIndices)
        assertEquals(listOf(1, 3, 5, 7), com.cryonum.captusbprint.core.JobSpecification.create(10, "2-8", 1,
            parity = com.cryonum.captusbprint.core.PageParity.EVEN).pageIndices)
        assertThrows(IllegalArgumentException::class.java) {
            com.cryonum.captusbprint.core.JobSpecification.create(1, "", 1, parity = com.cryonum.captusbprint.core.PageParity.EVEN)
        }
    }
    @Test fun reverseRespectsSelectionAndSurvivesManualContinuation() {
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(10, "2,5-8", 2,
            parity = com.cryonum.captusbprint.core.PageParity.EVEN, reverse = true)
        assertEquals(listOf(7, 5, 1, 7, 5, 1), plan.outputPageOrder)
        assertEquals(listOf(1, 7, 5, 1), plan.remainingAfterManualCheck(2).outputPageOrder)
    }
    @Test fun uncollatedCopiesPreservePhysicalOutputOffsetAndCopyNumber() {
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(10, "2,5,9", 2, collated = false)
        assertEquals(listOf(1, 1, 4, 4, 8, 8), plan.outputPageOrder)
        assertEquals(listOf(1, 2, 1, 2, 1, 2), plan.outputPageOrder.indices.map { plan.copyForSheet(it) })
        val remaining = plan.remainingAfterManualCheck(3)
        assertEquals(listOf(4, 8, 8), remaining.outputPageOrder)
        assertEquals(2, remaining.copyForSheet(0))
    }
    @Test fun manualDuplexRequiresExplicitTurnAndCannotCrossPassInOneSegment() {
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(6, "", 1, manualDuplex = true)
        val c = com.cryonum.captusbprint.core.DocumentContinuation
        assertEquals(listOf(0, 2, 4, 5, 3, 1), plan.outputPageOrder)
        assertEquals(3, plan.paperTurnAt)
        assertEquals(listOf(0, 2, 4), c.segment(plan, 0, true))
        assertEquals(listOf(5, 3, 1), c.segment(plan, 3, true))
        assertThrows(IllegalArgumentException::class.java) {
            com.cryonum.captusbprint.core.JobSpecification.create(5, "", 1, manualDuplex = true)
        }
        val q = DocumentQueue(); q.add(QueueRecord(1, "PDF", 6, manualDuplex = true)); q.next()
        q.update(1, QueuePhase.WAITING_PRINTER); q.update(1, QueuePhase.TRANSMITTING, usbStarted = true)
        q.update(1, QueuePhase.WAITING_CONFIRMATION, 3); q.pauseForPrinter()
        q.parkSegment(1, 3, true)
        assertThrows(IllegalStateException::class.java) { q.resumeAfterInspection() }
        assertNull(q.next())
        q.resumeAfterInspection(true)
        assertEquals(3, q.next()!!.confirmed)
    }
    @Test fun nUpGroupsCountPhysicalSheetsAndKeepCopyAndRecoveryMapping() {
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(7, "", 2, pagesPerSheet = 4)
        assertEquals(listOf(listOf(0,1,2,3), listOf(4,5,6)), plan.sheetGroups)
        assertEquals(listOf(0,4,0,4), plan.outputPageOrder)
        assertEquals(listOf(4,0,4), plan.remainingAfterManualCheck(1).outputPageOrder)
        assertEquals(2, plan.copyForSheet(2))
        assertEquals(listOf(4,5,6), plan.sourceGroup(4))
        assertThrows(IllegalArgumentException::class.java) {
            com.cryonum.captusbprint.core.JobSpecification.create(6, "", 1, manualDuplex = true, pagesPerSheet = 2)
        }
    }
    @Test fun actualPdfScaleUsesPointsAndPreservesScaleAcrossRecovery() {
        val geometry = com.cryonum.captusbprint.document.A4PageGeometry
        val o = com.cryonum.captusbprint.core.Orientation.PORTRAIT
        val actual = geometry.scaledPdf(72, 144, o, 0, 100).content
        assertEquals(600.0, actual.width, 0.0001)
        assertEquals(1200.0, actual.height, 0.0001)
        val rotated = geometry.scaledPdf(72, 144, o, 90, 50).content
        assertEquals(600.0, rotated.width, 0.0001)
        assertEquals(300.0, rotated.height, 0.0001)
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(7, "", 1, scalePercent = 125)
        assertEquals(125, plan.remainingAfterManualCheck(3).scalePercent)
        assertThrows(IllegalArgumentException::class.java) {
            com.cryonum.captusbprint.core.JobSpecification.create(7, "", 1, pagesPerSheet = 2, scalePercent = 100)
        }
    }
    @Test fun selectedRange31To151NeverStartsAtOriginalPageOne() {
        val plan = com.cryonum.captusbprint.core.JobSpecification.create(151, "31-151", 1)
        assertEquals((30..150).toList(), plan.outputPageOrder)
        val c = com.cryonum.captusbprint.core.DocumentContinuation
        assertEquals((30..37).toList(), c.segment(plan, 0, true))
        assertEquals((38..45).toList(), c.segment(plan, 8, true))
        val copies = com.cryonum.captusbprint.core.JobSpecification.create(151, "", 4)
        val resumed = copies.remainingAfterManualCheck(46)
        assertEquals(558, resumed.outputPageOrder.size)
        assertEquals(46, resumed.outputPageOrder.first())
        assertEquals(1, resumed.copyForSheet(0))
        assertEquals(2, resumed.copyForSheet(105))
        assertEquals(1, resumed.remainingAfterManualCheck(106).outputPageOrder.first())
        assertEquals(0, copies.remainingAfterManualCheck(151).outputPageOrder.first())
        assertEquals(2, copies.remainingAfterManualCheck(151).copyForSheet(0))
        assertThrows(IllegalArgumentException::class.java) { copies.remainingAfterManualCheck(604) }
        assertThrows(IllegalArgumentException::class.java) { copies.remainingAfterManualCheck(-1) }
        val restored = com.cryonum.captusbprint.core.JobSpecification.restorePrepared(
            resumed.pageIndices, resumed.copies, resumed.orientation, resumed.contentRotationDegrees,
            resumed.layout, resumed.pageOrientations, resumed.outputOffset)
        assertEquals(resumed.outputPageOrder, restored.outputPageOrder)
    }

    @Test fun etaWaitsForSamplesAndSeparatesRasterFromPhysicalSheets() {
        val eta = QueueEta()
        assertEquals(null to null, eta.estimate(4, 8))
        eta.raster(2000); eta.raster(4000)
        assertEquals(12L to null, eta.estimate(4, 8))
        eta.printed(5000); eta.printed(7000)
        assertEquals(12L to 60L, eta.estimate(4, 8))
        assertEquals(0L to 0L, eta.estimate(0, 0))
        val q = DocumentQueue(); q.add(job(1)); q.next()
        q.estimate(1, 12, 60)
        q.cancel(1)
        assertNull(q.snapshot().first().totalEtaSeconds)
    }

    @Test fun processDeathAtEveryActivePhaseNeverReplaysAndPreservesDurableCheckpoint() {
        for (phase in listOf(QueuePhase.PREPARING,QueuePhase.WAITING_PRINTER,QueuePhase.TRANSMITTING,
            QueuePhase.WAITING_CONFIRMATION)) {
            for (started in listOf(false,true)) {
                val boundary = if (started) 8 else 0
                val persisted = QueueRecord(10,"PDF",151,phase=phase,confirmed=boundary,
                    usbStarted=started,preparedPages=16,preparationTotal=151)
                val restored = DocumentQueue()
                restored.restore(listOf(persisted,job(11)),publishedQueued=setOf(11L))
                val failed = restored.snapshot().single { it.id==10L }
                assertEquals(if (started) QueuePhase.OUTCOME_UNKNOWN else QueuePhase.ERROR,failed.phase)
                assertEquals(boundary,failed.confirmed)
                assertEquals("PROCESS_INTERRUPTED",failed.failure)
                assertNull(restored.next())
                restored.resumeAfterInspection()
                assertEquals(11L,restored.next()!!.id)
            }
        }
        // A proven parked boundary, unlike an in-flight USB attempt, is resumable
        // only after explicit inspection. A held intake is never published.
        val q=DocumentQueue()
        q.restore(listOf(QueueRecord(20,"PDF",151,confirmed=8,usbStarted=true),
            job(21).copy(ready=false)),publishedQueued=setOf(20L,21L))
        assertNull(q.next())
        assertEquals(QueuePhase.ERROR,q.snapshot().last().phase)
        q.resumeAfterInspection()
        assertEquals(8,q.next()!!.confirmed)
    }
    @Test fun interruptedPreparationRemainsExplicitlyRecoverableButNeverRunnable() {
        val q = DocumentQueue()
        q.restore(listOf(job(1).copy(phase = QueuePhase.PREPARING, confirmed = 0),
            job(2).copy(phase = QueuePhase.PREPARING, confirmed = 8, usbStarted = true)))
        assertEquals(QueuePhase.ERROR, q.snapshot()[0].phase)
        assertEquals(QueuePhase.OUTCOME_UNKNOWN, q.snapshot()[1].phase)
        assertEquals(8, q.snapshot()[1].confirmed)
        assertNull(q.next())
    }
    @Test fun restartNeverResumesQueuedOrActiveDocuments() {
        val q = DocumentQueue()
        q.restore(listOf(job(1), job(2).copy(phase = QueuePhase.TRANSMITTING,
            usbStarted = true, confirmed = 3), job(3).copy(phase = QueuePhase.COUNTER_CONFIRMED, confirmed = 10)))
        assertEquals(listOf(QueuePhase.ERROR, QueuePhase.OUTCOME_UNKNOWN, QueuePhase.COUNTER_CONFIRMED),
            q.snapshot().map { it.phase })
        assertEquals(3, q.snapshot()[1].confirmed)
        assertTrue(q.paused); q.resumeAfterInspection(); assertNull(q.next())
    }
    @Test fun storageAndHistoryAreBoundedAndCountersCannotRegress() {
        val q = DocumentQueue(); (1L..4L).forEach { q.add(job(it)) }
        assertThrows(IllegalStateException::class.java) { q.add(job(5)) }
        q.next(); q.update(1, QueuePhase.WAITING_PRINTER)
        q.update(1, QueuePhase.TRANSMITTING, usbStarted = true)
        q.update(1, QueuePhase.WAITING_CONFIRMATION, 2)
        assertThrows(IllegalArgumentException::class.java) { q.update(1, QueuePhase.WAITING_CONFIRMATION, 1) }
        assertThrows(IllegalArgumentException::class.java) { q.update(1, QueuePhase.WAITING_CONFIRMATION, 11) }
        val history = DocumentQueue()
        (1L..60L).forEach { history.add(job(it)); history.next(); history.update(it, QueuePhase.WAITING_PRINTER)
            history.update(it, QueuePhase.TRANSMITTING, usbStarted = true)
            history.update(it, QueuePhase.WAITING_CONFIRMATION, 10)
            history.update(it, QueuePhase.COUNTER_CONFIRMED, 10) }
        assertEquals(50, history.snapshot().size)
        assertEquals(11L, history.snapshot().first().id)
    }
    @Test fun corruptRestoreIsAtomicAndCannotCreatePhantomSuccess() {
        val q = DocumentQueue()
        assertThrows(IllegalArgumentException::class.java) { q.restore(listOf(job(1), job(-1))) }
        assertTrue(q.snapshot().isEmpty())
        q.restore(listOf(job(1).copy(phase = QueuePhase.ERROR)), wasPaused = true)
        assertTrue(q.paused)
    }
    @Test fun paperOutReleasesWorkerButOnlyExplicitContinuationResumesTheSameOutputPosition() {
        val q = DocumentQueue(); q.add(job(1)); q.add(job(2)); q.next()
        q.update(1, QueuePhase.WAITING_PRINTER)
        q.update(1, QueuePhase.TRANSMITTING, usbStarted = true)
        q.update(1, QueuePhase.WAITING_CONFIRMATION, 3)
        q.update(1, QueuePhase.WAITING_PAPER, 3, failure = "PAPER_OUT")
        assertTrue(q.paused); assertNull(q.next())
        assertThrows(IllegalStateException::class.java) { q.resumeAfterInspection() }
        q.resumePaper(1)
        assertEquals(1L, q.next()!!.id)
        assertEquals(3, q.snapshot().first().confirmed)
        q.update(1, QueuePhase.WAITING_PRINTER)
        q.update(1, QueuePhase.TRANSMITTING)
        assertThrows(IllegalArgumentException::class.java) { q.update(1, QueuePhase.WAITING_CONFIRMATION, 1) }
        q.update(1, QueuePhase.WAITING_CONFIRMATION, 10)
        q.update(1, QueuePhase.COUNTER_CONFIRMED, 10)
        assertTrue(q.paused)
        assertNull(q.next())
        assertEquals(QueuePhase.QUEUED, q.snapshot().single { it.id == 2L }.phase)
        q.resumeAfterInspection()
        assertEquals(2L, q.next()!!.id)
    }
    @Test fun restartRetainsOnlyValidatedPaperPauseAndNeverStartsItAutomatically() {
        val q = DocumentQueue()
        q.restore(listOf(job(1).copy(phase = QueuePhase.WAITING_PAPER, usbStarted = true, confirmed = 2),
            job(2).copy(phase = QueuePhase.WAITING_PAPER, usbStarted = true, confirmed = 3)), resumable = setOf(1))
        assertEquals(QueuePhase.WAITING_PAPER, q.snapshot()[0].phase)
        assertEquals(QueuePhase.OUTCOME_UNKNOWN, q.snapshot()[1].phase)
        assertFalse(q.hasRunnableWork()); assertNull(q.next())
        q.cancel(1)
        assertEquals(QueuePhase.CANCELLED, q.snapshot()[0].phase)
        q.clearTerminal()
        assertTrue(q.snapshot().isEmpty()); assertFalse(q.paused)
    }
    @Test fun cleanCancellationDoesNotPauseSuccessorsButCannotClearAnActiveOwner() {
        val q = DocumentQueue(); q.add(job(1)); q.add(job(2)); q.next()
        q.update(1, QueuePhase.WAITING_PRINTER)
        q.update(1, QueuePhase.TRANSMITTING, usbStarted = true)
        q.update(1, QueuePhase.WAITING_CONFIRMATION, 1)
        q.cancel(1); q.cancel(2)
        assertThrows(IllegalStateException::class.java) { q.clearTerminal() }
        assertTrue(q.snapshot()[0].cancelRequested)
        q.update(1, QueuePhase.CANCELLED, 1)
        assertFalse(q.paused)
        q.clearTerminal(); assertTrue(q.snapshot().isEmpty())
    }
}
