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
    private class Handle(val job: PrintJob, val request: SystemPrintRequest?, val attemptId: String? = null,
                         val selection: SystemUsbSelection? = null) {
        val starting = StatusAttempts()
        val blocking = StatusAttempts()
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
    /** Main-thread snapshot only. Android identifiers never enter persistent queue state. */
    private fun publishPending() {
        PrintQueueRuntime.systemIntakePending(jobs.values.filter { it.queueId == null }.map { it.job.id }.toSet())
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
        if (syncing.containsKey(id)) return
        val previous = jobs.remove(id)
        publishPending()
        val queueId = previous?.queueId ?: taggedSystemRecord(job.tag, PrintQueueRuntime.snapshot())?.id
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
        if (connected) return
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
        if (printJob.tag != null || !printJob.isQueued) { reconcile(printJob); return }
        val attemptId = PrintAttempts.begin(this, "SYSTEM_PRINT")
        SystemPrintDiagnostics.record(this, "JOB_RECEIVED")
        try {
            require(printJob.info.printerId == generatePrinterId(CanonUsbAvailability.LOCAL_ID))
            check(jobs.size < 4) { "SYSTEM_QUEUE_FULL" }
            val selection = SystemUsbSelection(UsbAttachmentEpoch.current(),
                CanonUsbAvailability.devices(this).singleOrNull()?.deviceName)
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
            jobs[printJob.id] = Handle(printJob, request, attemptId, selection)
            publishPending()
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
        val record = taggedSystemRecord(job.tag, PrintQueueRuntime.snapshot())
        val id = record?.id
        val canReattach = record != null && record.ready && !record.phase.terminal && PrintQueueRuntime.owns(record.id)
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
                if (record != null && !record.phase.terminal) cancelQueueJob(record.id)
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

    private fun cancelQueueJob(id: Long) {
        try {
            PrintQueueRuntime.cancel(id)
        } catch (_: Exception) {
            SystemPrintDiagnostics.record(this, "QUEUE_CANCEL_FAILED", queueId = id,
                error = "QUEUE_PERSIST_FAILED")
        }
    }

    private fun syncProgressState(handle: Handle, blockReason: Int? = null): Boolean {
        val job = handle.job
        val exhausted = (if (blockReason == null) handle.starting else handle.blocking).exhausted
        val result = if (blockReason == null) {
            handle.starting.tryChange({ job.isStarted }, { job.start() })
        } else {
            handle.blocking.tryChange({ job.isBlocked }, { job.block(getString(blockReason)) })
        }
        if (result == StatusSync.DONE) return true
        if (exhausted) return false // Already reported. Only observe late state changes.
        SystemPrintDiagnostics.record(this, "ANDROID_STATUS_" + result.name, queueId = handle.queueId,
            error = "STATUS_MISMATCH", phase = if (blockReason == null) "START" else "BLOCK")
        if (result == StatusSync.EXHAUSTED && handle.queueId == null && !handle.importing) {
            finish(job, FrameworkState.FAILED, R.string.system_interrupted)
        }
        return false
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
        if (handle.job.isQueued && !syncProgressState(handle)) return
        if (syncProgressState(handle, reason)) handle.job.setStatus(getString(reason))
    }
    private fun begin(handle: Handle) {
        if (handle.cancelled.get() || handle.importing || handle.queueId != null) return
        val selection = requireNotNull(handle.selection)
        val device = CanonUsbAvailability.devices(this).singleOrNull()
        if (!selection.matches(UsbAttachmentEpoch.current(), device?.deviceName)) {
            trace(handle, "INTAKE_REJECTED", "USB_DEVICE_CHANGED")
            SystemPrintDiagnostics.record(this, "INTAKE_REJECTED", error = "USB_DEVICE_CHANGED")
            finish(handle.job, FrameworkState.FAILED, R.string.queue_usb_changed)
            return
        }
        if (device == null || !CanonUsbAvailability.hasPermission(this, device)) {
            block(handle, CanonUsbAvailability.reason(this)); return
        }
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
        if (!syncProgressState(handle)) return
        handle.lastBlockReason = null
        trace(handle, "INTAKE_START")
        SystemPrintDiagnostics.record(this, "INTAKE_START", handle.request)
        var descriptor: android.os.ParcelFileDescriptor? = null
        try {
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
                        deviceKey, documentName, selection.epoch,
                        observedDevice = { com.cryonum.captusbprint.usb.CaptPrinterMaintenance.deviceKey(applicationContext) }) { handle.cancelled.get() || handle.generation != PrintQueueRuntime.cancelGeneration() }
                }
                val posted = main.post {
                    handle.importing = false
                    if (!acceptsIntakeCallback(connected, jobs[handle.job.id], handle)) {
                        outcome.getOrNull()?.let(::cancelQueueJob)
                        return@post
                    }
                    outcome.fold(onSuccess = { id ->
                        handle.queueId = id
                        publishPending()
                        if (handle.cancelled.get() || handle.generation != PrintQueueRuntime.cancelGeneration() ||
                            state(handle.job) != FrameworkState.ACTIVE) {
                            cancelQueueJob(id)
                            trace(handle, "CANCELLED")
                            if (connected) { finish(handle.job, FrameworkState.CANCELLED) }
                        } else {
                            try {
                                check(selection.matches(UsbAttachmentEpoch.current(),
                                    CanonUsbAvailability.grantedDevice(this)?.deviceName)) { "USB_DEVICE_CHANGED" }
                                check(handle.job.setTag(QUEUE_TAG + id))
                                PrintQueueRuntime.activate(id)
                                trace(handle, "QUEUE_ACCEPTED")
                                SystemPrintDiagnostics.record(this, "QUEUE_ACCEPTED", handle.request, id)
                                scheduleDrain()
                            } catch (error: Exception) {
                                trace(handle, "ACTIVATION_FAILED", errorCode(error))
                                cancelQueueJob(id)
                                finish(handle.job, FrameworkState.FAILED, if (errorCode(error) == "USB_DEVICE_CHANGED")
                                    R.string.queue_usb_changed else R.string.system_intake_failed)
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
                if (!posted) outcome.getOrNull()?.let(::cancelQueueJob)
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
        val records = PrintQueueRuntime.snapshot().associateBy { it.id }
        jobs.values.toList().forEach { handle ->
            if (handle.generation != PrintQueueRuntime.cancelGeneration() && !handle.cancelled.get()) {
                handle.cancelled.set(true)
                handle.queueId?.let { cancelQueueJob(it) }
                if (!handle.importing && handle.queueId == null) {
                    finish(handle.job, FrameworkState.CANCELLED); return@forEach
                }
            }
            // For a completed local attempt, finish() records Android conflicts without
            // replacing the physical result or submitting the job again.
            if (records[handle.queueId]?.phase?.terminal != true &&
                (handle.job.isCancelled || handle.job.isFailed || handle.job.isCompleted)) {
                handle.cancelled.set(true)
                handle.queueId?.let { cancelQueueJob(it) }
                jobs.remove(handle.job.id)
                publishPending()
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
                if (!syncProgressState(handle)) return@forEach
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
        if (!connected) return
        if (syncing.containsKey(printJob.id)) {
            SystemPrintDiagnostics.record(this, "CANCEL_DURING_STATUS_SYNC")
            return
        }
        val handle = jobs[printJob.id] ?: Handle(printJob, null).also {
            it.queueId = taggedSystemRecord(printJob.tag, PrintQueueRuntime.snapshot())?.id
            jobs[printJob.id] = it
            publishPending()
        }
        handle.cancelled.set(true)
        handle.queueId?.let { cancelQueueJob(it) }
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
                    cancelQueueJob(id)
            }
        }
        jobs.clear()
        syncing.clear()
        PrintQueueRuntime.systemIntakePending(emptySet())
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
    }
}
