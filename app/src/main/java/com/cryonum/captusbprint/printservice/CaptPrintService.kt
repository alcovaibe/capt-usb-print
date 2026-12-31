package com.cryonum.captusbprint.printservice

import com.cryonum.captusbprint.queue.etaText

import android.os.Handler
import android.os.Looper
import android.print.PrintJobId
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import com.cryonum.captusbprint.PrintAttempts
import com.cryonum.captusbprint.R
import com.cryonum.captusbprint.queue.*
import com.cryonum.captusbprint.usb.UsbAttachmentEpoch
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Android owns this bound service's lifetime while jobs are active; no background FGS launch. */
class CaptPrintService : PrintService() {
    private val main = Handler(Looper.getMainLooper())
    private val intake = Executors.newSingleThreadExecutor()
    private val jobs = LinkedHashMap<PrintJobId, Handle>()
    private val syncing = HashMap<PrintJobId, PrintJob>()
    private var connected = false
    private var drainScheduled = false
    private class Handle(val job: PrintJob, val request: SystemPrintRequest?, val attemptId: String? = null) {
        val generation = PrintQueueRuntime.cancelGeneration()
        val cancelled = AtomicBoolean(false)
        var lastBlockReason: Int? = null
        var importing = false
        var queueId: Long? = null
    }
    private val listener: () -> Unit = { if (connected) updateJobs() }
    private val tick = object : Runnable {
        override fun run() {
            if (!connected) return
            updateJobs()
            main.postDelayed(this, 2500)
        }
    }
    private fun state(job: PrintJob) = when {
        job.isCompleted -> FrameworkState.COMPLETED
        job.isCancelled -> FrameworkState.CANCELLED
        job.isFailed -> FrameworkState.FAILED
        else -> FrameworkState.ACTIVE
    }

    private fun ensureStarted(job: PrintJob): Boolean = job.isStarted || job.start() || job.isStarted

    /** Detach from intake before trying a terminal transition, even if Android replies false. */
    private fun finish(job: PrintJob, target: FrameworkState, message: Int = R.string.system_print_failed) {
        val id = job.id
        val queueId = jobs.remove(id)?.queueId ?: job.tag?.removePrefix(QUEUE_TAG)?.toLongOrNull()
        if (syncing.containsKey(id)) return
        syncing[id] = job
        fun sync(attempt: Int) {
            if (!connected || syncing[id] !== job) return
            val result = try {
                synchronizeTerminal(target, attempt, { state(job) }) {
                    when (target) {
                        FrameworkState.COMPLETED -> ensureStarted(job) && job.complete()
                        FrameworkState.CANCELLED -> job.cancel()
                        FrameworkState.FAILED -> job.fail(getString(message))
                        FrameworkState.ACTIVE -> error("INVALID_TARGET")
                    }
                }
            } catch (_: RuntimeException) {
                if (attempt < 3) StatusSync.RETRY else StatusSync.EXHAUSTED
            }
            SystemPrintDiagnostics.record(this, "ANDROID_STATUS_" + result.name, queueId = queueId,
                error = if (result == StatusSync.DONE) null else "STATUS_MISMATCH", phase = target.name)
            if (result == StatusSync.RETRY) main.postDelayed({ sync(attempt + 1) }, 350L * attempt)
            else syncing.remove(id)
        }
        sync(1)
    }

    override fun onConnected() {
        connected = true
        PrintQueueRuntime.initialize(this)
        PrintQueueRuntime.addListener(listener)
        SystemPrintDiagnostics.record(this, "SERVICE_CONNECTED")
        // Tagged attempts are reconciled, never re-read or automatically printed again.
        activePrintJobs.forEach { onPrintJobQueued(it) }
        main.post(tick)
    }
    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession = CanonPrinterDiscovery(this)

    override fun onPrintJobQueued(printJob: PrintJob) {
        if (!connected || jobs.containsKey(printJob.id) || syncing.containsKey(printJob.id)) return
        if (!printJob.isQueued && !printJob.isStarted && !printJob.isBlocked) return
        if (printJob.tag != null) { reconcile(printJob); return }
        val attemptId = PrintAttempts.begin(this, "SYSTEM_PRINT")
        SystemPrintDiagnostics.record(this, "JOB_RECEIVED")
        try {
            require(printJob.info.printerId == generatePrinterId(CanonUsbAvailability.LOCAL_ID))
            check(jobs.size < 4) { "SYSTEM_QUEUE_FULL" }
            val info = printJob.info
            val attributes = info.attributes
            val media = requireNotNull(attributes.mediaSize)
            val resolution = requireNotNull(attributes.resolution)
            val margins = requireNotNull(attributes.minMargins)
            val request = SystemPrintRequest(printJob.document.info.pageCount,
                info.pages?.map { SystemPageSelection.Range(it.start, it.end) }, info.copies,
                media.widthMils, media.heightMils, resolution.horizontalDpi, resolution.verticalDpi,
                attributes.colorMode, attributes.duplexMode,
                listOf(margins.leftMils, margins.topMils, margins.rightMils, margins.bottomMils))
            SystemPrintDiagnostics.record(this, "REQUEST_SNAPSHOT", request)
            request.validate()
            check(printJob.setTag(WAITING_TAG))
            check(ensureStarted(printJob))
            jobs[printJob.id] = Handle(printJob, request, attemptId)
            SystemPrintDiagnostics.record(this, "REQUEST_VALIDATED", request)
            updateJobs()
        } catch (error: Exception) {
            PrintAttempts.record(this, attemptId, "REQUEST_REJECTED", errorCode(error))
            SystemPrintDiagnostics.record(this, "REQUEST_REJECTED", error = errorCode(error))
            finish(printJob, FrameworkState.FAILED, if (errorCode(error) == "SYSTEM_QUEUE_FULL")
                R.string.system_queue_full else R.string.system_request_rejected)
        }
    }

    private fun reconcile(job: PrintJob) {
        val id = job.tag?.removePrefix(QUEUE_TAG)?.toLongOrNull()
        val record = PrintQueueRuntime.snapshot().firstOrNull { it.id == id }
        val canReattach = record != null && !record.phase.terminal && PrintQueueRuntime.owns(record.id)
        when (record?.phase) {
            QueuePhase.COUNTER_CONFIRMED -> finish(job, FrameworkState.COMPLETED)
            QueuePhase.CANCELLED -> finish(job, FrameworkState.CANCELLED)
            QueuePhase.OUTCOME_UNKNOWN -> finish(job, FrameworkState.FAILED, R.string.system_outcome_unknown)
            QueuePhase.ERROR -> finish(job, FrameworkState.FAILED, failureMessage(record.failure))
            else -> if (record != null && canReattach) {
                // Retained paper-out sources stay blocked; only the queue's Continue action resumes them.
                jobs[job.id] = Handle(job, null).apply { queueId = record.id }
                updateJobs()
            } else {
                if (record != null && !record.phase.terminal) PrintQueueRuntime.cancel(record.id)
                finish(job, FrameworkState.FAILED, R.string.system_interrupted)
            }
        }
        SystemPrintDiagnostics.record(this, "TAGGED_JOB_RECONCILED", queueId = id,
            error = reconciliationError(record, canReattach), phase = record?.phase?.name)
    }

    private fun failureMessage(code: String?): Int = when (code) {
        "CAPT_STATUS_CONFLICT" -> R.string.failure_status_conflict
        "CAPT_STATUS_INVALID" -> R.string.failure_status_invalid
        "USB_TIMEOUT" -> R.string.failure_timeout
        "CAPT_RESERVE_REJECTED" -> R.string.reserve_rejected
        "CAPT_WRITE_UNCERTAIN" -> R.string.write_uncertain
        "USB_DEVICE_CHANGED" -> R.string.queue_usb_changed
        "QUEUE_HISTORY_FULL" -> R.string.history_full
        "PRINTER_MULTIPLE" -> R.string.system_usb_multiple
        else -> R.string.system_print_failed
    }

    private fun trace(handle: Handle, stage: String, error: String? = null) {
        handle.attemptId?.let { PrintAttempts.record(this, it, stage, error, handle.queueId) }
    }

    private fun block(handle: Handle, reason: Int) {
        if (handle.lastBlockReason != reason) {
            handle.lastBlockReason = reason
            val code = when (reason) {
                R.string.system_usb_missing -> "PRINTER_DISCONNECTED"
                R.string.system_usb_multiple -> "PRINTER_MULTIPLE"
                R.string.system_usb_permission -> "USB_PERMISSION"
                R.string.queue_clear_required -> "PRINTER_CLEAR_REQUIRED"
                R.string.queue_clear_busy -> "MAINTENANCE_BUSY"
                R.string.queue_test_busy -> "USB_BUSY"
                R.string.system_queue_full -> "SYSTEM_QUEUE_FULL"
                R.string.queue_waiting_paper_system -> "PAPER_OUT"
                else -> "QUEUE_PAUSED"
            }
            trace(handle, "JOB_BLOCKED", code)
            SystemPrintDiagnostics.record(this, "JOB_BLOCKED", handle.request, handle.queueId, code)
        }
        if (handle.job.isQueued && !ensureStarted(handle.job)) return
        if (handle.job.isStarted && !handle.job.block(getString(reason)) && !handle.job.isBlocked)
            SystemPrintDiagnostics.record(this, "ANDROID_BLOCK_REJECTED", queueId = handle.queueId)
        else if (handle.job.isBlocked) handle.job.setStatus(getString(reason))
    }
    private fun begin(handle: Handle) {
        if (handle.cancelled.get() || handle.importing || handle.queueId != null) return
        val selectedEpoch = UsbAttachmentEpoch.current()
        val device = CanonUsbAvailability.grantedDevice(this)
        if (device == null) { block(handle, CanonUsbAvailability.reason(this)); return }
        if (PrintQueueRuntime.isPaused()) {
            block(handle, when (PrintQueueRuntime.maintenanceState()) {
                "CLEAR_REJECTED" -> R.string.clear_rejected
                "WRITE_UNCERTAIN" -> R.string.write_uncertain
                "REQUIRED" -> R.string.queue_clear_required
                "BUSY" -> R.string.queue_clear_busy
                "TEST_BUSY" -> R.string.queue_test_busy
                else -> R.string.system_queue_paused
            }); return
        }
        if (!PrintQueueRuntime.hasRoom()) { block(handle, R.string.system_queue_full); return }
        handle.lastBlockReason = null
        trace(handle, "INTAKE_START")
        SystemPrintDiagnostics.record(this, "INTAKE_START", handle.request)
        var descriptor: android.os.ParcelFileDescriptor? = null
        try {
            check(ensureStarted(handle.job))
            check(handle.job.setTag(INTAKE_TAG))
            descriptor = requireNotNull(handle.job.document.data)
            handle.importing = true
            handle.job.setStatus(getString(R.string.system_reading))
            val input = requireNotNull(descriptor)
            val deviceKey = device.deviceName
            val documentName = handle.job.document.info.name
            intake.execute {
                val outcome = runCatching {
                    PrintQueueRuntime.enqueueSystem(applicationContext, input, requireNotNull(handle.request),
                        deviceKey, documentName, selectedEpoch,
                        observedDevice = { com.cryonum.captusbprint.usb.CaptPrinterMaintenance.deviceKey(applicationContext) }) { handle.cancelled.get() || handle.generation != PrintQueueRuntime.cancelGeneration() }
                }
                main.post {
                    handle.importing = false
                    outcome.fold(onSuccess = { id ->
                        handle.queueId = id
                        if (!connected || handle.cancelled.get() || handle.generation != PrintQueueRuntime.cancelGeneration()) {
                            PrintQueueRuntime.cancel(id)
                            trace(handle, "CANCELLED")
                            if (connected) { finish(handle.job, FrameworkState.CANCELLED) }
                        } else {
                            try {
                                check(handle.job.setTag(QUEUE_TAG + id))
                                PrintQueueRuntime.activate(id)
                                trace(handle, "QUEUE_ACCEPTED")
                                SystemPrintDiagnostics.record(this, "QUEUE_ACCEPTED", handle.request, id)
                                scheduleDrain()
                            } catch (error: Exception) {
                                trace(handle, "ACTIVATION_FAILED", errorCode(error))
                                PrintQueueRuntime.cancel(id)
                                finish(handle.job, FrameworkState.FAILED, R.string.system_intake_failed)
                            }
                        }
                    }, onFailure = { error ->
                        trace(handle, "INTAKE_FAILED", errorCode(error))
                        SystemPrintDiagnostics.record(this, "INTAKE_FAILED", handle.request, error = errorCode(error))
                        if (connected) {
                            if (handle.cancelled.get() || error is CancellationException)
                                finish(handle.job, FrameworkState.CANCELLED)
                            else finish(handle.job, FrameworkState.FAILED, when (errorCode(error)) {
                                "USB_DEVICE_CHANGED", "QUEUE_HISTORY_FULL" -> failureMessage(errorCode(error))
                                else -> R.string.system_intake_failed
                            })
                        }
                    })
                    if (connected) updateJobs()
                }
            }
        } catch (error: Exception) {
            runCatching { descriptor?.close() }
            handle.importing = false
            trace(handle, "DATA_UNAVAILABLE", errorCode(error))
            SystemPrintDiagnostics.record(this, "DATA_UNAVAILABLE", handle.request, error = errorCode(error))
            finish(handle.job, FrameworkState.FAILED, R.string.system_intake_failed)
        }
    }

    private fun scheduleDrain() {
        if (!connected || drainScheduled || PrintQueueRuntime.isPaused() || !PrintQueueRuntime.hasRunnableWork()) return
        drainScheduled = true
        PrintQueueWorker.execute {
            try { PrintQueueRuntime.drain {} }
            catch (_: Throwable) { PrintQueueRuntime.serviceFailure() }
            finally { main.post { drainScheduled = false; if (connected) updateJobs() } }
        }
    }
    private fun updateJobs() {
        if (!connected) return
        PrintQueueRuntime.systemIntakePending(jobs.values.any { it.queueId == null })
        val records = PrintQueueRuntime.snapshot().associateBy { it.id }
        jobs.values.toList().forEach { handle ->
            if (handle.generation != PrintQueueRuntime.cancelGeneration() && !handle.cancelled.get()) {
                handle.cancelled.set(true)
                handle.queueId?.let { PrintQueueRuntime.cancel(it) }
                if (!handle.importing && handle.queueId == null) {
                    finish(handle.job, FrameworkState.CANCELLED); return@forEach
                }
            }
            if (handle.job.isCancelled || handle.job.isFailed || handle.job.isCompleted) {
                handle.cancelled.set(true)
                handle.queueId?.let { PrintQueueRuntime.cancel(it) }
                jobs.remove(handle.job.id)
                return@forEach
            }
            val id = handle.queueId
            if (id == null) { begin(handle); return@forEach }
            val record = records[id]
            if (record == null) {
                finish(handle.job, FrameworkState.CANCELLED); return@forEach
            }
            if (record.phase.terminal) {
                when (record.phase) {
                    QueuePhase.COUNTER_CONFIRMED -> finish(handle.job, FrameworkState.COMPLETED)
                    QueuePhase.CANCELLED -> finish(handle.job, FrameworkState.CANCELLED)
                    QueuePhase.OUTCOME_UNKNOWN -> finish(handle.job, FrameworkState.FAILED, R.string.system_outcome_unknown)
                    else -> finish(handle.job, FrameworkState.FAILED, failureMessage(record.failure))
                }
                trace(handle, record.phase.name, record.failure)
                SystemPrintDiagnostics.record(this, "JOB_" + record.phase.name, queueId = id,
                    error = record.failure, phase = record.phase.name)
            } else if (record.phase == QueuePhase.WAITING_PAPER) {
                handle.job.setProgress(record.confirmed.toFloat() / record.sheets)
                block(handle, R.string.queue_waiting_paper_system)
            } else if (PrintQueueRuntime.isPaused() && record.phase == QueuePhase.QUEUED) {
                block(handle, R.string.system_queue_paused)
            } else {
                if (!ensureStarted(handle.job)) {
                    SystemPrintDiagnostics.record(this, "ANDROID_START_REJECTED", queueId = id)
                    return@forEach
                }
                handle.lastBlockReason = null
                handle.job.setProgress(record.confirmed.toFloat() / record.sheets)
                handle.job.setStatus((if (record.phase == QueuePhase.PREPARING && record.preparationTotal > 0)
                    getString(R.string.queue_preparation_progress, record.preparedPages, record.preparationTotal)
                else getString(when (record.phase) {
                    QueuePhase.QUEUED -> R.string.queue_queued
                    QueuePhase.PREPARING -> R.string.queue_preparing
                    QueuePhase.WAITING_PRINTER -> R.string.queue_waiting_printer
                    QueuePhase.WAITING_CONFIRMATION -> R.string.queue_waiting_confirmation
                    else -> R.string.queue_transmitting
                })) + record.etaText(this).let { if (it.isEmpty()) "" else " · " + it })
            }
        }
        if (jobs.values.any { it.queueId != null }) scheduleDrain()
    }
    override fun onRequestCancelPrintJob(printJob: PrintJob) {
        if (syncing.containsKey(printJob.id)) {
            SystemPrintDiagnostics.record(this, "CANCEL_DURING_STATUS_SYNC")
            return
        }
        val handle = jobs[printJob.id] ?: Handle(printJob, null).also {
            it.queueId = printJob.tag?.removePrefix(QUEUE_TAG)?.toLongOrNull()
            jobs[printJob.id] = it
        }
        handle.cancelled.set(true)
        handle.queueId?.let { PrintQueueRuntime.cancel(it) }
        if (!handle.importing && handle.queueId == null) { finish(printJob, FrameworkState.CANCELLED) }
        else printJob.setStatus(getString(R.string.system_cancelling))
        trace(handle, "CANCEL_REQUESTED")
        SystemPrintDiagnostics.record(this, "CANCEL_REQUESTED", queueId = handle.queueId)
        updateJobs()
    }
    override fun onDisconnected() {
        connected = false
        main.removeCallbacks(tick)
        PrintQueueRuntime.removeListener(listener)
        jobs.values.forEach { handle ->
            if (handle.queueId == null) trace(handle, "INTAKE_INTERRUPTED", "SERVICE_INTERRUPTED")
            SystemPrintDiagnostics.record(this, "SERVICE_JOB_DISCONNECTED", handle.request, handle.queueId,
                when {
                    handle.importing -> "INTAKE_INTERRUPTED"
                    handle.queueId == null -> "WAITING_JOB_DISCONNECTED"
                    else -> "QUEUE_JOB_DISCONNECTED"
                })
            handle.cancelled.set(true)
            handle.queueId?.let { id ->
                if (PrintQueueRuntime.snapshot().firstOrNull { it.id == id }?.phase != QueuePhase.WAITING_PAPER)
                    runCatching { PrintQueueRuntime.cancel(id) }
            }
        }
        jobs.clear()
        syncing.clear()
        PrintQueueRuntime.systemIntakePending(false)
        SystemPrintDiagnostics.record(this, "SERVICE_DISCONNECTED")
    }
    override fun onDestroy() {
        if (connected) onDisconnected()
        intake.shutdown() // queued cancelled imports still run finally/close their descriptors
        super.onDestroy()
    }
    private fun errorCode(error: Throwable): String = error.message?.takeIf {
        it.matches(Regex("[A-Z_]{1,64}"))
    } ?: error.javaClass.simpleName
    companion object {
        private const val WAITING_TAG = "capt-waiting"
        private const val INTAKE_TAG = "capt-intake"
        private const val QUEUE_TAG = "capt-queue:"
    }
}
