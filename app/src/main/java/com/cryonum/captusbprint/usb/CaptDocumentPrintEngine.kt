package com.cryonum.captusbprint.usb

import android.content.Context
import com.cryonum.captusbprint.core.CaptProtocolTrace
import com.cryonum.captusbprint.core.CaptResponseContract
import com.cryonum.captusbprint.core.CaptRecoveryFailure
import com.cryonum.captusbprint.core.CaptReserveRejected
import com.cryonum.captusbprint.core.Lbp2900Status
import com.cryonum.captusbprint.core.TransferUncertainException
import com.cryonum.captusbprint.core.CaptCommandAckFailure
import com.cryonum.captusbprint.core.CaptReplyReadFailure
import android.os.SystemClock
import com.cryonum.captusbprint.core.CaptDocumentPreflight
import com.cryonum.captusbprint.core.CaptPrinterRecovery
import com.cryonum.captusbprint.core.CaptPaperOut
import com.cryonum.captusbprint.core.CaptPrintCancelled
import com.cryonum.captusbprint.core.CaptInputStatusParser
import com.cryonum.captusbprint.core.CaptPreflightFailure
import com.cryonum.captusbprint.core.CaptExtendedStatus
import com.cryonum.captusbprint.core.CaptExtendedStatusParser
import com.cryonum.captusbprint.core.CaptJobProtocol
import com.cryonum.captusbprint.core.CaptPageCounterProgress
import com.cryonum.captusbprint.core.CaptPageCounters
import com.cryonum.captusbprint.core.DocumentPageProgress
import com.cryonum.captusbprint.core.JobSpecification
import com.cryonum.captusbprint.core.CaptPrinterInfoParser
import com.cryonum.captusbprint.document.PreparedCaptPage
import com.cryonum.captusbprint.document.OfflinePdfHiscoaPreparation

internal enum class CaptSheetPhase { TRANSMITTING, WAITING_CONFIRMATION }

private class CaptStatusTimeout(stage: String) :
    IllegalStateException("Status deadline exceeded at $stage")

/**
 * Stage C: bounded disk-prepared A4 document sheets in ONE
 * observed LBP2900 CAPT job. Derives the control sequence from the accepted
 * Stage B two-sheet engine, with shared LBP2900 startup admission.
 *
 * No speculative pipelining: next descriptor follows confirmation of previous
 * shipped/completed counters. No replay, power cycle or recovery on 0x8C.
 */
internal object CaptDocumentPrintEngine {
    private const val WAIT_READY_MS = 15_000L
    private const val WAIT_PAGE_MS = 90_000L

    fun run(
        context: Context,
        deviceKey: String,
        prepared: List<PreparedCaptPage>,
        cancelled: () -> Boolean,
        progress: (String) -> Unit = {},
        checkpoint: (CaptTestPrintResult) -> Unit = {},
        owner: String = "DOCUMENT_QUEUE",
        onSheetPhase: (CaptSheetPhase) -> Unit = {},
        beforeOpen: () -> Unit = {}
    ): CaptTestPrintResult {
        val generation = CaptPrinterStateStore.generation()
        val attachment = UsbAttachmentEpoch.session()
        val stop = { cancelled() || CaptPrinterStateStore.generation() != generation }
        val protocol = CaptProtocolTrace(now = { SystemClock.elapsedRealtime() })
        protocol.lifecycle = { CaptPrinterStateStore.record(context, it) }
        val result = runPrepared(
            prepared, stop, progress, checkpoint,
            openSession = {
                check(!CaptPrinterStateStore.requiresClear(context)) { "PRINTER_CLEAR_REQUIRED" }
                // A soft cancel must not interrupt a reply or a CAPT frame.
                val usb = CaptUsbSession.open(context, deviceKey,
                    { Thread.currentThread().isInterrupted }, protocol, owner)
                object : PdfBatchSession {
                    override fun query(command: Int, payload: ByteArray) = usb.query(command, payload)
                    override fun sendFrame(frame: ByteArray) = usb.sendFrame(frame)
                    override fun sendOnly(command: Int) = usb.sendOnly(command)
                    override fun close() = usb.close()
                }
            },
            now = { SystemClock.elapsedRealtime() },
            pause = { Thread.sleep(it) }, protocol = protocol, onSheetPhase = onSheetPhase,
            checkDevice = {
                beforeOpen()
                check(attachment == UsbAttachmentEpoch.session()) { "USB_DEVICE_CHANGED" }
            },
            beforeReserve = { CaptPrinterStateStore.requireClear(context, "RESERVATION_PENDING") }
        )
        if (result.outcome == "unknown_after_print_command" || result.outcome == "rejected_before_page" ||
            result.failureCode == "PRINTER_CLEAR_REQUIRED")
            runCatching { CaptPrinterStateStore.requireClear(context,
                result.failureCode ?: "UNCERTAIN_PRINT_ATTEMPT") }
                .onFailure { protocol.event("LEDGER_WRITE_FAILED", mapOf("failureClass" to it.javaClass.simpleName)) }
        return result.copy(protocolDiagnostics = protocol.snapshot())
    }

    /** Same production sequence with injected I/O and clock for bounded fault tests. */
    internal fun runPrepared(
        prepared: List<PreparedCaptPage>,
        cancelled: () -> Boolean,
        progress: (String) -> Unit = {},
        checkpoint: (CaptTestPrintResult) -> Unit = {},
        openSession: () -> PdfBatchSession,
        now: () -> Long,
        pause: (Long) -> Unit,
        protocol: CaptProtocolTrace = CaptProtocolTrace(now = now),
        onSheetPhase: (CaptSheetPhase) -> Unit = {},
        checkDevice: () -> Unit = {},
        beforeReserve: () -> Unit = {}
    ): CaptTestPrintResult {
        var stage = "VALIDATING_DOCUMENT_JOB"
        protocol.phase = { stage }
        var bytesSent = 0L
        var lastFrame: String? = null
        var confirmedPages: Int? = null
        val responses = CaptResponseContract(protocol)
        var jobStarted = false
        var wireAligned = true
        var cleanupMode = false
        var cleaned = false
        var pageAnnounced = false
        var paperBoundaryKnown = false
        var rasterAttempted = false
        var reserveAttempted = false
        var wireCommand = 0
        var wireFrameBytes = 0
        var cleanupFailureCode: String? = null
        var primaryFailureStage: String? = null
        val trace = ArrayList<String>()

        // Preserve only known admission codes. Exception text may include provider details.
        fun admissionFailure(error: Throwable): String? = when (error.message) {
            "PRINTER_MULTIPLE", "PRINTER_DISCONNECTED", "USB_DEVICE_CHANGED", "USB_PERMISSION",
            "USB_BUSY", "PRINTER_CLEAR_REQUIRED", "QUEUE_HAS_WORK", "QUEUE_PERSIST_FAILED" -> error.message
            else -> null
        }
        fun note(message: String) {
            if (trace.size < 180) trace.add(message)
            progress(message)
        }
        fun guard() {
            check(!Thread.currentThread().isInterrupted) { "Worker interrupted; connection state uncertain" }
            if (!cleanupMode && cancelled()) throw CaptPrintCancelled()
        }
        fun hex(raw: ByteArray): String = CaptProtocolTrace.hex(raw)

        try {
            // Every sheet was bounded and compressed by the caller BEFORE USB.
            // Disk-backed pages retain metadata only; video frames are read one band at a time.
            require(prepared.size in 1..JobSpecification.MAX_OUTPUT_PAGES) { "Document output exceeds the bounded job limit" }
            prepared.forEach { page ->
                check(page.bandCount == 110 &&
                    page.compressedBytes in 1..OfflinePdfHiscoaPreparation.MAX_COMPRESSED_PAGE_BYTES) {
                    "Invalid prepared document sheet"
                }
            }
            val totalPages = prepared.size
            note("Offline document job ready: $totalPages physical A4 sheets; no content logged")
            stage = "PREFLIGHT"
            guard()
            checkDevice()
            openSession().use { session ->
                fun rawQuery(command: Int, payload: ByteArray): ByteArray {
                    guard()
                    wireCommand = command
                    wireFrameBytes = 4 + payload.size
                    if (command == CaptJobProtocol.RESERVE_UNIT) {
                        // Preflight may have waited for Input on the old connection. Check the
                        // original selection again before writing any durable reservation marker.
                        checkDevice()
                        guard()
                        // A process death between submission and receipt must not reopen admission.
                        try { beforeReserve() }
                        catch (failure: Exception) { throw IllegalStateException("QUEUE_PERSIST_FAILED", failure) }
                        reserveAttempted = true
                    }
                    wireAligned = false
                    val frame = session.query(command, payload)
                    wireAligned = true
                    lastFrame = hex(frame)
                    return frame
                }
                fun query(command: Int, payload: ByteArray = byteArrayOf()): ByteArray =
                    responses.accept(command, rawQuery(command, payload), payload)
                fun send(frame: ByteArray) {
                    guard()
                    wireCommand = (frame[0].toInt() and 255) or ((frame[1].toInt() and 255) shl 8)
                    wireFrameBytes = frame.size
                    wireAligned = false
                    session.sendFrame(frame)
                    wireAligned = true
                }
                var pageNumber = 0
                var startSent = false
                var counters: CaptPageCounters? = null
                fun state(observe: (CaptExtendedStatus) -> Unit = {}): CaptExtendedStatus =
                    Lbp2900Status.settle(
                        { CaptExtendedStatusParser.parse(query(CaptJobProtocol.GET_EXTENDED_STATUS)) },
                        { CaptInputStatusParser.parse(query(CaptJobProtocol.GET_INPUT_STATUS)) },
                        now, pause, stopOnPaperOut = !cleanupMode) { s ->
                        // Include transient NEED_INPUT and the paper-out sample itself.
                        // A later matching sample cannot repair a previous counter reset.
                        if (pageNumber > 0 && !cleanupMode) {
                            counters = DocumentPageProgress.observe(checkNotNull(counters), s, pageNumber, startSent)
                        }
                        observe(s)
                    }

                fun activeState(changingMode: Boolean = false): CaptExtendedStatus {
                    val s = state()
                    Lbp2900Status.checkActive(s, changingMode, allowOffline = stage == "CONFIGURING_JOB")
                    protocol.consistent(s)
                    return s
                }

                fun waitState(timeoutMs: Long, changingMode: Boolean = false,
                              accept: (CaptExtendedStatus) -> Boolean): CaptExtendedStatus {
                    val deadline = now() + timeoutMs
                    var remainingSamples = timeoutMs / 120 + 1
                    do {
                        guard()
                        val s = activeState(changingMode)
                        if (now() > deadline) throw CaptStatusTimeout(stage)
                        if (accept(s)) return s
                        pause(120)
                    } while (now() < deadline && --remainingSamples > 0)
                    throw CaptStatusTimeout(stage)
                }

                try {
                    val info = CaptPrinterInfoParser.parse(query(CaptJobProtocol.GET_PRINTER_INFO))
                    check(info.transferParametersUsable) { "Printer transfer limit invalid" }
                    val chunkSize = info.safeChunkBytes ?: error("Missing printer chunk limit")
                    check(chunkSize in 64..0xFF00)
                    note("Printer Info: Blk=${info.blockSize}; Buf=${info.bufferSize}; chunk=$chunkSize")
                    protocol.consistent(CaptDocumentPreflight.awaitReady(
                        { query(it) }, ::guard, now, pause, ::note))
                    stage = "RESERVING_ONE_JOB"
                    query(CaptJobProtocol.RESERVE_UNIT, CaptJobProtocol.reserveRequest())
                    val jobId = checkNotNull(responses.reservedJobId)
                    note("ReserveUnit once; JobID present")
                    stage = "CONFIGURING_JOB"
                    query(CaptJobProtocol.SET_POWER_DOWN, CaptJobProtocol.powerDownSettings())
                    CaptDocumentPreflight.afterPowerDown(
                        { query(it) }, ::guard, now, pause, ::note)
                    query(CaptJobProtocol.SET_JOB_INFO2,
                        CaptJobProtocol.jobInfo(jobId, CaptJobProtocol.START_FLAG))
                    jobStarted = true
                    val configured = activeState()
                    if ((configured.auxiliaryByte and 4) != 0) throw CaptRecoveryFailure("PRINTER_STATUS")
                    if ((configured.basicStatusByte and 0x10) == 0) {
                        query(CaptJobProtocol.GO_OFFLINE, byteArrayOf(0, 0))
                        waitState(WAIT_READY_MS, changingMode = true) {
                            (it.basicStatusByte and 0x12) == 0x10 && (it.auxiliaryByte and 4) == 0
                        }
                    }
                    for (command in listOf(CaptJobProtocol.DISCARD_DATA, CaptJobProtocol.CLEAR_MIS_PRINT,
                        CaptJobProtocol.CLEAR_ERROR)) {
                        query(command)
                        val offline = activeState()
                        if ((offline.basicStatusByte and 0x10) == 0 || (offline.auxiliaryByte and 4) != 0)
                            throw CaptRecoveryFailure("PRINTER_STATUS")
                    }
                    query(CaptJobProtocol.GO_ONLINE, CaptJobProtocol.goOnlineSettings())
                    val ready = waitState(WAIT_READY_MS, changingMode = true) {
                        (it.basicStatusByte and 0x06) == 0 && (it.basicStatusByte and 0x10) == 0
                    }
                    check(CaptPageCounterProgress.hasNoOutstandingPage(ready)) { "Page still pending after job prologue" }
                    val initial: CaptPageCounters = CaptPageCounterProgress.snapshot(ready)
                    // Only the post-GoOnline 0/0/0/0 state has been physically observed
                    // for a fresh LBP2900 job. Do not guess StartPrint numbering otherwise.
                    check(initial.decoding == 0 && initial.printing == 0 &&
                        initial.out == 0 && initial.completed == 0 && initial.received == 0) {
                        "Unverified initial page numbering in document batch"
                    }
                    counters = initial
                    note("One reserved job; initial CAPT counters all zero")

                    for (number in 1..totalPages) {
                        guard()
                        val page = prepared[number - 1]
                        stage = "PAGE_${number}_DESCRIPTOR"
                        onSheetPhase(CaptSheetPhase.TRANSMITTING)
                        note("Page $number/$totalPages: A4/600dpi document descriptor")
                        val descriptor = page.descriptorFrame()
                        pageNumber = number
                        startSent = false
                        pageAnnounced = true
                        protocol.event("PAGE_ANNOUNCED", mapOf("page" to number))
                        send(descriptor)

                        stage = "PAGE_${number}_TRANSMITTING"
                        var observedBand = -1
                        page.forEachVideoFrame(chunkSize, cancelled = cancelled) { index, frame ->
                            guard()
                            val current = activeState()
                            if (current.bufferSlots == 0) {
                                if (!startSent) {
                                    waitState(WAIT_READY_MS) {
                                        DocumentPageProgress.decoded(initial, it, number)
                                    }
                                    query(CaptJobProtocol.START_PRINT, CaptJobProtocol.pageNumber(number))
                                    startSent = true
                                    note("StartPrint($number) during bounded buffer drain")
                                }
                                waitState(WAIT_READY_MS) { it.bufferSlots >= 1 }
                            }
                            guard()
                            rasterAttempted = true
                            send(frame)
                            bytesSent += frame.size
                            if (index != observedBand) {
                                observedBand = index
                                if (index % 30 == 0) note("Page $number: sent strip ${index + 1}/110")
                            }
                        }

                        stage = "PAGE_${number}_START_PRINT"
                        guard()
                        wireAligned = false
                        wireCommand = CaptJobProtocol.BLACK_END
                        wireFrameBytes = 4
                        session.sendOnly(CaptJobProtocol.BLACK_END)
                        wireAligned = true
                        if (!startSent) {
                            waitState(WAIT_READY_MS) {
                                DocumentPageProgress.decoded(initial, it, number)
                            }
                            query(CaptJobProtocol.START_PRINT, CaptJobProtocol.pageNumber(number))
                            startSent = true
                            note("StartPrint($number) after IC_BLACK_END")
                        }

                        stage = "PAGE_${number}_WAITING_CONFIRMATION"
                        onSheetPhase(CaptSheetPhase.WAITING_CONFIRMATION)
                        val observed = waitState(WAIT_PAGE_MS) {
                            DocumentPageProgress.completed(initial, it, number)
                        }
                        confirmedPages = number
                        protocol.pagesConfirmed(number)
                        note("document page $number/$totalPages: counters agree at completed=${observed.pageCompleted}; visual check is separate")
                        // Persist each confirmed sheet BEFORE another printer command.
                        // A crash can retain a lower bound, never imply the whole job succeeded.
                        checkpoint(CaptTestPrintResult("in_progress", "document page counter checkpoint",
                            stage, bytesSent, null, confirmedPages, lastFrame, trace.toList(),
                            protocolDiagnostics = protocol.snapshot()))
                        if (number == 1 && totalPages > 1) {
                            // Upstream LBP2900 sends job continuation once after Printed>=1,
                            // between pages, not a second ReserveUnit/GoOnline.
                            stage = "CONTINUING_SAME_JOB"
                            query(CaptJobProtocol.SET_JOB_INFO2,
                                CaptJobProtocol.jobInfo(jobId, CaptJobProtocol.CONTINUE_FLAG))
                            note("SetJobInfo2(flag=2) once, still the same reserved JobID")
                        }
                    }

                    stage = "FINALIZING_ONE_JOB"
                    query(CaptJobProtocol.SET_JOB_INFO2,
                        CaptJobProtocol.jobInfo(jobId, CaptJobProtocol.END_FLAG))
                    query(CaptJobProtocol.RELEASE_UNIT, CaptJobProtocol.pageNumber(jobId))
                    stage = "DOCUMENT_COUNTER_CONFIRMED"
                    protocol.event("PRINT_CONFIRMED", mapOf("pages" to confirmedPages))
                    note("$totalPages document sheets confirmed by CAPT counters; one job released; owner must check paper")
                } catch (stop: Throwable) {
                    primaryFailureStage = stage
                    if (stop is CaptRecoveryFailure || stop is CaptPreflightFailure)
                        protocol.event("STATUS_CONFLICT", mapOf("failureCode" to
                            if (stop is CaptRecoveryFailure) stop.code else (stop as CaptPreflightFailure).code))
                    if (stop is TransferUncertainException) protocol.writeFailed(wireCommand, wireFrameBytes, stop)
                    if (stop is CaptPaperOut) {
                        paperBoundaryKnown = !pageAnnounced ||
                            CaptPrinterRecovery.rejectedCounters(stop.status, confirmedPages ?: 0)
                        protocol.event("PAPER_OUT_OBSERVED", mapOf(
                            "failureStage" to primaryFailureStage, "confirmedPages" to confirmedPages,
                            "paperBoundaryCandidate" to paperBoundaryKnown,
                            "auxiliaryByte" to stop.status.auxiliaryByte,
                            "pageDecoding" to stop.status.pageDecoding, "pagePrinting" to stop.status.pagePrinting,
                            "pageOut" to stop.status.pageOut, "pageCompleted" to stop.status.pageCompleted,
                            "pageReceived" to stop.status.pageReceived))
                    }
                    val softStop = stop is CaptPrintCancelled || stop is CaptPaperOut ||
                        (stop is java.util.concurrent.CancellationException && cancelled())
                    if (softStop && wireAligned && !Thread.currentThread().isInterrupted) {
                        cleanupMode = true
                        stage = "CANCELLING_JOB"
                        try {
                            val id = responses.reservedJobId
                            protocol.event("CLEANUP_STARTED", mapOf("hasOwnedJob" to (id != null)))
                            if (id != null) {
                                protocol.deferReleaseCommit()
                                // Compare all five counters even while servicing pending Input.
                                // A late advance or reset invalidates the old boundary permanently.
                                fun observe(s: CaptExtendedStatus) {
                                    if (stop is CaptPaperOut && pageAnnounced &&
                                        !CaptPrinterRecovery.sameCounters(stop.status, s)) {
                                        if (paperBoundaryKnown) protocol.event("STATUS_CONFLICT",
                                            mapOf("failureCode" to "LATE_PAGE_COUNTER_CHANGE"))
                                        paperBoundaryKnown = false
                                    }
                                }
                                fun waitDelivery(deadline: Long) {
                                    repeat(126) {
                                        val s = state(::observe)
                                        if (s.engineFlags != 0 || (s.basicStatusByte and 0x80) != 0 ||
                                            (s.engineCommunicationByte != 0 && !CaptPrinterRecovery.isPaperOut(s)) ||
                                            s.pageReceived == null) throw CaptRecoveryFailure("PRINTER_STATUS")
                                        if (now() >= deadline) throw CaptRecoveryFailure("PAPER_DELIVERY_UNSETTLED")
                                        if ((s.auxiliaryByte and 0x04) == 0) {
                                            if (stop is CaptPaperOut && pageAnnounced &&
                                                !CaptPrinterRecovery.canResumeAfter(s, confirmedPages ?: 0))
                                                paperBoundaryKnown = false
                                            return
                                        }
                                        pause(120)
                                    }
                                    throw CaptRecoveryFailure("PAPER_DELIVERY_UNSETTLED")
                                }
                                val deadline = now() + WAIT_READY_MS
                                fun cleanupQuery(command: Int, body: ByteArray): ByteArray {
                                    stage = "WAITING_DELIVERY_BEFORE_CLEANUP"
                                    waitDelivery(deadline)
                                    stage = "CANCELLING_JOB"
                                    return rawQuery(command, body)
                                }
                                if (confirmedPages == totalPages) {
                                    if (!responses.endAcknowledged) {
                                        val end = CaptJobProtocol.jobInfo(id, CaptJobProtocol.END_FLAG)
                                        responses.accept(CaptJobProtocol.SET_JOB_INFO2,
                                            cleanupQuery(CaptJobProtocol.SET_JOB_INFO2, end), end)
                                    }
                                    if (!responses.releaseAcknowledged) {
                                        val release = CaptJobProtocol.pageNumber(id)
                                        responses.accept(CaptJobProtocol.RELEASE_UNIT,
                                            cleanupQuery(CaptJobProtocol.RELEASE_UNIT, release), release)
                                    }
                                } else CaptPrinterRecovery.cancelOwned(::cleanupQuery, id, jobStarted, responses)
                                stage = "CHECKING_DELIVERY_AFTER_CLEANUP"
                                waitDelivery(now() + WAIT_READY_MS)
                                if (stop !is CaptPaperOut || paperBoundaryKnown) protocol.commitVerifiedRelease()
                            }
                            cleaned = true
                            protocol.event("OWNED_JOB_CLEANED", mapOf("paperOut" to (stop is CaptPaperOut)))
                        } catch (cleanup: Throwable) {
                            paperBoundaryKnown = false
                            if (cleanup is TransferUncertainException)
                                protocol.writeFailed(wireCommand, wireFrameBytes, cleanup)
                            cleanupFailureCode = when (cleanup) {
                                is TransferUncertainException -> "CAPT_WRITE_UNCERTAIN"
                                is CaptReplyReadFailure -> "CAPT_TRANSPORT_INVALID"
                                is CaptCommandAckFailure -> "CAPT_COMMAND_REJECTED"
                                is CaptRecoveryFailure -> cleanup.code
                                is java.io.IOException -> "CAPT_TRANSPORT_INVALID"
                                else -> "CLEAR_NOT_CONFIRMED"
                            }
                            protocol.event("CLEANUP_FAILED", mapOf("failureCode" to cleanupFailureCode,
                                "primaryStage" to primaryFailureStage,
                                "abortAcknowledged" to responses.abortAcknowledged,
                                "releaseAcknowledged" to responses.releaseAcknowledged))
                            note("Cancellation/clear not acknowledged: $cleanupFailureCode; no guessed release or replay")
                        }
                    }
                    throw stop
                }
            }

            return CaptTestPrintResult(
                "printer_counter_confirmed",
                "CAPT подтвердил $totalPages листа в одном задании. Проверь физические отпечатки.",
                stage, bytesSent, null, confirmedPages, lastFrame, trace,
                protocolDiagnostics = protocol.snapshot()
            )
        } catch (error: Throwable) {
            val uncertain = reserveAttempted || bytesSent > 0L || error is TransferUncertainException
            val outcome = when {
                error is CaptReserveRejected && !pageAnnounced -> "rejected_before_page"
                error is CaptPaperOut && !cancelled() && paperBoundaryKnown && cleaned -> "waiting_for_paper"
                (error is CaptPrintCancelled || error is java.util.concurrent.CancellationException) &&
                    (cleaned || !uncertain) -> "cancelled"
                uncertain -> "unknown_after_print_command"
                else -> "failed_before_print_commands"
            }
            val primaryCode = when (error) {
                is CaptStatusTimeout -> "USB_TIMEOUT"
                is CaptRecoveryFailure -> error.code
                is CaptReserveRejected -> "CAPT_RESERVE_REJECTED"
                is TransferUncertainException -> "CAPT_WRITE_UNCERTAIN"
                is CaptPaperOut -> "PAPER_OUT"
                is CaptPrintCancelled, is java.util.concurrent.CancellationException -> "CANCELLED"
                is CaptPreflightFailure -> error.code
                is CaptCommandAckFailure -> "CAPT_COMMAND_REJECTED"
                is CaptReplyReadFailure, is java.io.IOException -> "CAPT_TRANSPORT_INVALID"
                else -> admissionFailure(error) ?: "PRINTER_ERROR"
            }
            protocol.event("PRINT_STOPPED", mapOf("primaryFailureCode" to primaryCode,
                "primaryStage" to (primaryFailureStage ?: stage), "cleanupFailureCode" to cleanupFailureCode,
                "paperBoundaryKnown" to paperBoundaryKnown, "pageAnnounced" to pageAnnounced,
                "rasterAttempted" to rasterAttempted, "printerMayHaveChanged" to uncertain,
                "reservation" to when {
                    error is CaptReserveRejected -> "REJECTED"
                    responses.reservedJobId != null -> "ACCEPTED"
                    reserveAttempted -> "UNCONFIRMED"
                    else -> "NOT_ATTEMPTED"
                }))
            note("Stopped at ${primaryFailureStage ?: stage}: $primaryCode; cleanup=$cleanupFailureCode; no automatic retry or recovery")
            return CaptTestPrintResult(
                outcome,
                if (outcome == "rejected_before_page") "Принтер отказал до передачи страницы. Проверьте готовность принтера."
                else if (error is TransferUncertainException || cleanupFailureCode == "CAPT_WRITE_UNCERTAIN")
                    "Передача USB оборвалась. Часть команды могла дойти до принтера. Автоматического повтора нет."
                else if (outcome == "waiting_for_paper") "Бумага закончилась. Отправка остановлена; подтверждено ${confirmedPages ?: 0} лист(а). Загрузите бумагу."
                else if (outcome == "cancelled") "Задание отменено. Уже принятый лист может выйти."
                else if ((confirmedPages ?: 0) > 0) "CAPT подтвердил $confirmedPages лист(а); дальнейший исход задания не подтверждён. Автоматического повтора нет."
                else if (stage == "CONFIGURING_JOB" || stage.startsWith("RESERVING"))
                    "Подготовка задания остановлена; данные страницы не отправлены. Подробности сохранены в JSON."
                else if (uncertain) "Печать документа не подтверждена; возможен частичный выпуск листов. Не повторяйте задание автоматически."
                else "Задание не отправлено. Проверьте подключение и готовность принтера.",
                stage, bytesSent, null, confirmedPages, lastFrame, trace,
                failureCode = if (cleanupFailureCode == "CAPT_WRITE_UNCERTAIN") cleanupFailureCode else when (error) {
                    is CaptStatusTimeout, is CaptReserveRejected, is TransferUncertainException,
                    is CaptRecoveryFailure -> primaryCode
                    is CaptPaperOut -> if (cleaned && paperBoundaryKnown) "PAPER_OUT" else if (cleaned) "PAPER_BOUNDARY_UNKNOWN" else "PRINTER_CLEAR_REQUIRED"
                    is CaptPrintCancelled -> if (cleaned || !uncertain) null else "PRINTER_CLEAR_REQUIRED"
                    is CaptPreflightFailure -> error.code
                    is CaptCommandAckFailure -> "CAPT_COMMAND_REJECTED"
                    is CaptReplyReadFailure -> "CAPT_TRANSPORT_INVALID"
                    is java.io.IOException -> if (!wireAligned) "CAPT_TRANSPORT_INVALID" else admissionFailure(error)
                    else -> admissionFailure(error)
                }, protocolDiagnostics = protocol.snapshot()
            )
        }
    }
}
