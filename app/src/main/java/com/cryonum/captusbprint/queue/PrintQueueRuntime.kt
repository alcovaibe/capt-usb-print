package com.cryonum.captusbprint.queue

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.AtomicFile
import com.cryonum.captusbprint.BuildConfig
import com.cryonum.captusbprint.PrintAttempts
import com.cryonum.captusbprint.usb.CaptUsbOwnership
import com.cryonum.captusbprint.usb.UsbAttachmentEpoch
import com.cryonum.captusbprint.FirstPdfPrintAttempt
import com.cryonum.captusbprint.core.DiagnosticJson
import com.cryonum.captusbprint.core.HiscoaNative
import com.cryonum.captusbprint.core.JobSpecification
import com.cryonum.captusbprint.core.DocumentLayout
import com.cryonum.captusbprint.core.DocumentContinuation
import com.cryonum.captusbprint.core.Orientation
import com.cryonum.captusbprint.usb.CaptPrinterMaintenance
import com.cryonum.captusbprint.usb.CaptPrinterStateStore
import com.cryonum.captusbprint.document.DocumentSession
import com.cryonum.captusbprint.document.DocumentInspector
import com.cryonum.captusbprint.document.SystemSpoolReader
import com.cryonum.captusbprint.document.StoredCaptPage
import com.cryonum.captusbprint.printservice.SystemPrintRequest
import com.cryonum.captusbprint.usb.CaptDocumentPrintEngine
import com.cryonum.captusbprint.usb.CaptTestPrintResult
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong

/** Process-wide ownership of document sources, persistent metadata and one executor's jobs. */
internal object PrintQueueRuntime {
    private const val MAX_DISK_BYTES = 256L * 1024 * 1024
    private const val HEADROOM = 8L * 1024 * 1024
    private val ids = AtomicLong(System.currentTimeMillis())
    private val unavailableSources = mutableSetOf<Long>()
    private val queue = DocumentQueue(
        isBackPass = { row -> sources[row.id]?.plan?.isBackPass(row.confirmed) == true },
        protectedFile = { id -> id in sources || id in unavailableSources || fileLeases.held(id) }
    )
    private var reportWarning = false
    // Opaque Android job IDs stay in memory. A count alone cannot detect a
    // replacement while the operator is reading a confirmation dialog.
    private var systemIntakeWaiting: Set<android.print.PrintJobId> = emptySet()
    @Synchronized fun systemIntakePending(pending: Set<android.print.PrintJobId>) {
        if (systemIntakeWaiting != pending) {
            systemIntakeWaiting = pending.toSet()
            main.post { listeners.forEach { it() } }
        }
    }
    @Synchronized fun pendingSystemJobs() = systemIntakeWaiting.toSet()
    private val stalledWriters = mutableSetOf<Long>()
    @Synchronized fun hasReportWarning() = reportWarning
    @Synchronized fun waitingForWriter() = stalledWriters.isNotEmpty()
    @Synchronized private fun warnReport() {
        if (!reportWarning) {
            reportWarning = true
            main.post { listeners.forEach { it() } }
        }
    }
    private val sources = HashMap<Long, Work>()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private var initialized = false
    private val allocations = HashMap<Long, Long>()
    private val intakes = HashSet<Long>()
    private val interrupted = HashSet<Long>()
    private val fileLeases = QueueFileLeases()
    private var cancelVersion = 0L
    private var orphanBytes = 0L
    private var maintenanceBusy = false
    private var recoveryTicket: RecoveryTicket? = null
    private var maintenanceDevice: QueueConnectionGuard? = null
    private var maintenanceAttempt: String? = null
    private var maintenanceFailure: String? = null
    private lateinit var app: Context
    private data class Work(var source: DocumentSession?, val plan: JobSpecification,
                            var deviceKey: String, val directory: File,
                            val systemMetadata: Map<String, Any?>? = null,
                            var prepared: Map<Int, StoredCaptPage>? = null,
                            val batchLimit: Int = DocumentContinuation.PDF_BATCH_SHEETS,
                            val staged: Boolean = source?.overview?.format?.name == "PDF" &&
                                (plan.outputPageOrder.size > batchLimit || plan.manualDuplex),
                            var sourceDigest: String? = null,
                            val recoveredFrom: Long? = null, var attachmentEpoch: Long = UsbAttachmentEpoch.current(),
                            var reprintVerified: Boolean = false)
    private fun root() = File(app.noBackupFilesDir, "print-queue").apply { mkdirs() }
    private fun history() = File(app.noBackupFilesDir, "print-history.json")
    @Synchronized fun requestedBatchLimit(): Int = app.getSharedPreferences("print-queue-options", Context.MODE_PRIVATE)
        .getInt("batchLimit", 0).takeIf { it == 0 || it in DocumentContinuation.batchChoices } ?: 0
    @Synchronized fun setRequestedBatchLimit(limit: Int) {
        require(limit == 0 || limit in DocumentContinuation.batchChoices)
        app.getSharedPreferences("print-queue-options", Context.MODE_PRIVATE).edit().putInt("batchLimit", limit).apply()
    }
    @Synchronized fun lowMemoryMode(): Boolean = app.getSharedPreferences("print-queue-options", Context.MODE_PRIVATE)
        .getBoolean("lowMemory", false)
    @Synchronized fun setLowMemoryMode(enabled: Boolean) {
        app.getSharedPreferences("print-queue-options", Context.MODE_PRIVATE).edit().putBoolean("lowMemory", enabled).apply()
    }
    @Synchronized private fun newBatchLimit(): Int = DocumentContinuation.chooseBatchLimit(requestedBatchLimit(),
        if (lowMemoryMode()) 32L * 1024 * 1024 else Runtime.getRuntime().maxMemory(), minOf(MAX_DISK_BYTES - orphanBytes - allocations.values.sum(),
            root().usableSpace - HEADROOM).coerceAtLeast(0))
    @Synchronized private fun availableSpoolBytes(): Long =
        minOf(MAX_DISK_BYTES - orphanBytes - allocations.values.sum(), root().usableSpace - HEADROOM).coerceAtLeast(0)
    @Synchronized fun estimateStorage(sourceBytes: Long, pdf: Boolean, outputSheets: Int): QueueStorageEstimate {
        val available = availableSpoolBytes()
        val limit = if (pdf) DocumentContinuation.chooseBatchLimit(requestedBatchLimit(),
            if (lowMemoryMode()) 32L * 1024 * 1024 else Runtime.getRuntime().maxMemory(),
            (available - sourceBytes).coerceAtLeast(0)) else 1
        return QueueStorageEstimate(sourceBytes, minOf(outputSheets, limit), available)
    }
    @Synchronized private fun prefetchStopped(): Boolean = queue.paused || maintenanceBusy
    @Synchronized private fun canPrefetch(pages: Int): Boolean =
        !lowMemoryMode() && DocumentContinuation.canPrefetch(pages, Runtime.getRuntime().maxMemory(),
            minOf(MAX_DISK_BYTES - orphanBytes - allocations.values.sum(), root().usableSpace - HEADROOM))
    private fun restoredMargins(json: JSONObject): com.cryonum.captusbprint.core.PrintMargins? =
        json.optJSONArray("margins")?.let { values ->
            check(values.length() == 4)
            com.cryonum.captusbprint.core.PrintMargins.from((0 until 4).map { values.getInt(it) })
        }
    private fun restoredBatchLimit(json: JSONObject): Int =
        json.optInt("batchLimit", DocumentContinuation.PDF_BATCH_SHEETS).also { check(it in DocumentContinuation.batchChoices) }
    private fun preservationMarker() = File(app.noBackupFilesDir, "print-history-preserve-spool.json")
    private var preserveUnknownSpool = false
    @Synchronized fun preservedUnknownBytes(): Long = if (preserveUnknownSpool) orphanBytes else 0L

    @Synchronized fun initialize(context: Context) {
        if (initialized) return
        app = context.applicationContext
        UsbAttachmentEpoch.register(app) { main.post { listeners.forEach { it() } } }
        val f = history()
        preserveUnknownSpool = preservationMarker().exists()
        try {
            if (f.isFile || File(f.path + ".bak").isFile) {
                val json = AtomicFile(f).openRead().use {
                    check(it.channel.size() in 1..1024 * 1024)
                    JSONObject(it.bufferedReader().readText())
                }
                reportWarning = json.optBoolean("reportWarning")
                if (json.optBoolean("maintenancePending"))
                    CaptPrinterStateStore.requireClear(app, "MAINTENANCE_INTERRUPTED")
                val items = json.getJSONArray("jobs")
                check(items.length() <= 50)
                val records = (0 until items.length()).map { n ->
                    val o = items.getJSONObject(n)
                    QueueRecord(o.getLong("id"), o.getString("format"), o.getInt("sheets"),
                        QueuePhase.valueOf(o.getString("phase")), o.getInt("confirmed"),
                        o.getBoolean("usbStarted"), failure = if (o.isNull("failure")) null else o.getString("failure"),
                        ready = o.optBoolean("ready", false),
                        preparedPages = o.optInt("preparedPages", 0), preparationTotal = o.optInt("preparationTotal", 0),
                        submissionId = o.optString("submissionId", "").takeIf { it.isNotEmpty() && it != "null" },
                        documentName = safeDocumentName(o.optString("documentName", "").takeUnless { it == "null" }),
                        manualDuplex = o.optBoolean("manualDuplex"), duplexAwaitingTurn = o.optBoolean("duplexAwaitingTurn"),
                        recoveryChildId = o.optLong("recoveryChildId", 0).takeIf { it > 0 },
                        recoveredFromId = o.optLong("recoveredFromId", 0).takeIf { it > 0 },
                        historyRetained = o.optBoolean("historyRetained"),
                        reprintOfId = o.optLong("reprintOfId", 0).takeIf { it > 0 },
                        outcomeReviewed = o.optBoolean("outcomeReviewed", false),
                        completedAtMillis = o.optLong("completedAtMillis", 0).takeIf { it > 0 })
                }
                val resumable = records.filter { it.phase == QueuePhase.WAITING_PAPER && it.confirmed < it.sheets }
                    .mapNotNull { record ->
                        runCatching {
                            if (record.failure == PAPER_PREFLIGHT) readManualRecovery(record) else readWork(record)
                        }.getOrNull()?.let { work ->
                            sources[record.id] = work
                            allocations[record.id] = work.directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                            record.id
                        }
                    }.toSet()
                val parked = records.filter { it.phase == QueuePhase.QUEUED && it.ready &&
                    it.confirmed < it.sheets && it.recoveryChildId == null }
                    .mapNotNull { record ->
                        runCatching { readManualRecovery(record) }.getOrNull()?.let { work ->
                            val bytes = work.directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                            if (allocations.values.sum() + bytes > MAX_DISK_BYTES) null else {
                                sources[record.id] = work
                                allocations[record.id] = bytes
                                record.id
                            }
                        }
                    }.toSet()
                check(allocations.values.sum() <= MAX_DISK_BYTES)
                // Never replay at boot: all restored, published PDF jobs require explicit resume.
                queue.restore(records, json.optBoolean("paused"), resumable, parked)
            } else if (root().listFiles()?.any { it.isDirectory } == true) {
                error("HISTORY_MISSING_WITH_SPOOL")
            }
        } catch (_: Exception) {
            // Unknown files may be the only copies of interrupted documents.
            // Persist a fail-closed marker before replacing unreadable history.
            preserveUnknownSpool = true
            // Corrupt metadata must not prevent manual diagnostics or imply a successful print.
            sources.clear(); allocations.clear()
            queue.restore(listOf(QueueRecord(ids.incrementAndGet(), "UNKNOWN", 1,
                QueuePhase.OUTCOME_UNKNOWN, failure = "HISTORY_UNREADABLE")))
        }
        // A retained terminal PDF is never runnable: only a new explicit operator
        // recovery action may create a suffix job after verified maintenance.
        queue.snapshot().filter { it.phase.terminal && it.confirmed < it.sheets &&
            it.format in setOf("PDF", "SYSTEM_PDF") && it.recoveryChildId == null }
            .sortedByDescending { it.completedAtMillis ?: it.id }.filter {
                File(File(root(), it.id.toString()), "source.bin").isFile
            }.take(4).forEach { record ->
                runCatching { readManualRecovery(record) }.onSuccess { work ->
                    val bytes = work.directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    if (allocations.values.sum() + bytes <= MAX_DISK_BYTES) {
                        sources[record.id] = work; allocations[record.id] = bytes
                    }
                }
                // Failed validation is not authorization to erase a possibly unique copy.
                if (record.id !in sources) {
                    unavailableSources.add(record.id)
                    allocations[record.id] = File(root(), record.id.toString()).walkTopDown()
                        .filter { it.isFile }.sumOf { it.length() }
                }
            }
        // A successful job's retained PDF is a local history artifact, never runnable.
        queue.snapshot().filter { it.phase == QueuePhase.COUNTER_CONFIRMED && it.historyRetained }
            .sortedByDescending { it.id }.take(if (keepCompletedPdf()) 4 else 0).forEach { record ->
                runCatching { readManualRecovery(record) }.onSuccess { work ->
                    val bytes = work.directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    if (allocations.values.sum() + bytes <= MAX_DISK_BYTES) {
                        sources[record.id] = work; allocations[record.id] = bytes
                    }
                }
            }
        queue.snapshot().filter { it.historyRetained && it.id !in sources }.forEach {
            queue.markHistoryRetained(it.id,false)
        }
        // Only an explicitly paused paper-out segment with a proven boundary may survive.
        // An unacknowledged release still requires explicit verified printer maintenance.
        // It remains paused until the user presses Continue; CRC is checked before USB.
        sweepOrphans()
        ids.set(maxOf(ids.get(), queue.snapshot().maxOfOrNull { it.id } ?: 0,
            root().listFiles()?.mapNotNull { it.name.toLongOrNull()?.takeIf { id -> id in 1 until Long.MAX_VALUE } }?.maxOrNull() ?: 0))
        initialized = true
        persist()
        queue.snapshot().filter { it.historyRetained && it.phase == QueuePhase.COUNTER_CONFIRMED }.forEach { row ->
            sources[row.id]?.let { verifyRetainedPdf(row.id, it) }
        }
    }

    /** Hashing a retained PDF must never hold the runtime monitor or run on the UI.
     * Deletion invalidates the identity check; this worker never publishes a job. */
    private fun verifyRetainedPdf(id: Long, work: Work) {
        PrintQueueWorker.execute {
            val matches = runCatching {
                sourceDigest(work) { synchronized(this) { sources[id] !== work } } == work.sourceDigest
            }.getOrDefault(false)
            synchronized(this) {
                if (sources[id] === work && matches) {
                    work.reprintVerified = true
                    main.post { listeners.forEach { it() } }
                }
            }
        }
    }

    private fun manualFile(work: Work) = File(work.directory, "manual-recovery.json")

    private fun readManualRecovery(record: QueueRecord): Work {
        val directory = File(root(), record.id.toString())
        val manifest = File(directory, "manual-recovery.json")
        val json = AtomicFile(manifest).openRead().use {
            check(it.channel.size() in 1..128 * 1024)
            JSONObject(it.bufferedReader().readText())
        }
        check(json.getInt("schemaVersion") == 1 && json.getLong("jobId") == record.id)
        val pages = json.getJSONArray("pages")
        check(pages.length() in 1..JobSpecification.MAX_SOURCE_PAGES)
        val indices = (0 until pages.length()).map { pages.getInt(it) }
        val orientations = json.getJSONObject("pageOrientations").let { values ->
            check(values.length() <= JobSpecification.MAX_SOURCE_PAGES)
            values.keys().asSequence().associate { key ->
                val index = key.toInt()
                check(index.toString() == key)
                index to Orientation.valueOf(values.getString(key))
            }
        }
        val plan = JobSpecification.restorePrepared(indices, json.getInt("copies"),
            Orientation.valueOf(json.getString("orientation")), json.getInt("rotation"),
            DocumentLayout.valueOf(json.getString("layout")), orientations, json.optInt("outputOffset", 0), json.optBoolean("collated", true), json.optBoolean("manualDuplex", false), json.optInt("pagesPerSheet", 1), json.optInt("scalePercent", 0), json.optBoolean("tonerSaver", false), json.optInt("contrastPercent", 100), restoredMargins(json))
        plan.checkResumePlan(record)
        val file = File(directory, "source.bin")
        check(file.isFile && file.length() == json.getLong("sourceBytes") &&
            file.length() in 1..DocumentInspector.MAX_SOURCE_BYTES)
        val digest = json.getString("sourceSha256")
        check(digest.matches(Regex("[0-9A-F]{64}")))
        val image = record.format in setOf("JPEG", "PNG")
        check(!image || record.phase in setOf(QueuePhase.WAITING_PAPER, QueuePhase.QUEUED))
        // Only the immutable source and its recovery manifest are required for an
        // explicitly restored job. Never reuse an interrupted derived raster.
        directory.listFiles()?.filter { it.name.matches(Regex("page-[0-9]+\\.bin")) ||
            it.name in setOf("resume.json", "resume.json.bak", "resume.json.new", "lookahead") }?.forEach {
            check(it.deleteRecursively()) { "QUEUE_SPOOL_DELETE_FAILED" }
        }
        val batchLimit = restoredBatchLimit(json)
        return Work(null, plan, "", directory,
            systemMetadata = if (record.isSystemPrint) mapOf("restoredSystemJob" to true) else null,
            batchLimit = batchLimit, staged = !image && (plan.outputPageOrder.size > batchLimit || plan.manualDuplex),
            sourceDigest = digest, recoveredFrom = record.recoveredFromId)
    }

    /** Durable recovery metadata for PDFs, and for image waits before the first send.
     * This manifest is never an automatic resume permission. */
    private fun writeManualManifest(id: Long, work: Work, cancelled: () -> Boolean) {
        val file = File(work.directory, "source.bin")
        check(file.isFile)
        work.sourceDigest = work.sourceDigest ?: sourceDigest(work, cancelled)
        atomicWrite(manualFile(work), mapOf("schemaVersion" to 1, "jobId" to id,
            "sourceBytes" to file.length(), "sourceSha256" to work.sourceDigest, "batchLimit" to work.batchLimit,
            "pages" to work.plan.pageIndices, "copies" to work.plan.copies,
            "outputOffset" to work.plan.outputOffset, "collated" to work.plan.collated,
            "manualDuplex" to work.plan.manualDuplex, "pagesPerSheet" to work.plan.pagesPerSheet, "scalePercent" to work.plan.scalePercent, "tonerSaver" to work.plan.tonerSaver, "contrastPercent" to work.plan.contrastPercent, "margins" to work.plan.margins?.millimeters(),
            "orientation" to work.plan.orientation.name, "rotation" to work.plan.contentRotationDegrees,
            "layout" to work.plan.layout.name,
            "pageOrientations" to work.plan.pageOrientations.mapKeys { it.key.toString() }.mapValues { it.value.name }))
    }

    /** Retain up to four terminal private PDFs, under the existing disk quota.
     * Its metadata describes the original plan, never a new automatic print intent. */
    @Synchronized private fun retainManualRecovery(id: Long, work: Work): Boolean {
        val record = queue.snapshot().firstOrNull { it.id == id } ?: return false
        if (fileLeases.held(id) || !record.phase.terminal ||
            (!record.usbStarted && record.failure !in setOf("SERVICE_INTERRUPTED", "PROCESS_INTERRUPTED",
                "PRINTER_DISCONNECTED", "PRINTER_MULTIPLE", "USB_PERMISSION", "USB_DEVICE_CHANGED", "USB_BUSY", "USB_PROBE_BUSY",
                "PAPER_OUT", "PRINTER_STATUS", "CAPT_TRANSPORT_INVALID", "CAPT_STATUS_INVALID",
                "CAPT_COMMAND_REJECTED", "CAPT_WRITE_UNCERTAIN", "CAPT_RESERVE_REJECTED",
                "CAPT_INPUT_STATUS_TIMEOUT", "CAPT_STATUS_CONFLICT",
                "QUEUE_PERSIST_FAILED", "LOOKAHEAD_TIMEOUT", "PRINTER_CLEAR_REQUIRED", "JOB_EDIT_FAILED",
                "RESUME_SOURCE_INVALID")) ||
            record.confirmed >= record.sheets ||
            record.phase !in setOf(QueuePhase.OUTCOME_UNKNOWN, QueuePhase.ERROR, QueuePhase.CANCELLED) ||
            record.format !in setOf("PDF", "SYSTEM_PDF")) return false
        val file = File(work.directory, "source.bin")
        if (!file.isFile) return false
        // The worker has stopped; no in-flight raster or USB may read these files.
        // Never retire the previous atomic file before the replacement is visible.
        try {
            retainSourceFiles(work.directory) { writeManualManifest(id, work) { false } }
        } catch (_: Exception) {
            // The import manifest is immutable and already committed before activation.
            // Retain both files even if storage is full or derived-file cleanup failed.
            warnReport()
        }
        work.prepared = null
        allocations[id] = work.directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        queue.snapshot().filter { it.phase.terminal && it.confirmed < it.sheets &&
            (it.id in unavailableSources || it.id in sources && it.format in setOf("PDF", "SYSTEM_PDF")) }
            .sortedByDescending { it.completedAtMillis ?: it.id }.drop(4).forEach { cleanup(it.id) }
        main.post { listeners.forEach { it() } }
        return true
    }

    @Synchronized fun keepCompletedPdf(): Boolean = app.getSharedPreferences("print-queue-options", Context.MODE_PRIVATE)
        .getBoolean("keepCompletedPdf", false)
    @Synchronized fun setKeepCompletedPdf(enabled: Boolean) {
        check(app.getSharedPreferences("print-queue-options", Context.MODE_PRIVATE).edit()
            .putBoolean("keepCompletedPdf", enabled).commit())
        if (!enabled) {
            val retained = queue.snapshot().filter { it.historyRetained && it.phase == QueuePhase.COUNTER_CONFIRMED &&
                !fileLeases.held(it.id) }
            retained.forEach { queue.markHistoryRetained(it.id,false) }
            persist()
            retained.forEach { cleanup(it.id) }
        }
    }
    @Synchronized private fun retainCompletedPdf(id: Long, work: Work): Boolean {
        if (!keepCompletedPdf() || fileLeases.held(id)) return false
        val row = queue.snapshot().firstOrNull { it.id == id } ?: return false
        if (row.phase != QueuePhase.COUNTER_CONFIRMED || row.format != "PDF" ||
            work.sourceDigest == null || !File(work.directory, "source.bin").isFile || !manualFile(work).isFile) return false
        work.directory.listFiles()?.filter { it.name !in setOf("source.bin", "manual-recovery.json") }?.forEach {
            check(it.deleteRecursively()) { "QUEUE_SPOOL_DELETE_FAILED" }
        }
        work.prepared = null
        allocations[id] = work.directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        work.reprintVerified = true
        queue.markHistoryRetained(id, true)
        persist()
        queue.snapshot().filter { it.phase == QueuePhase.COUNTER_CONFIRMED && it.historyRetained }
            .sortedByDescending { it.id }.drop(4).forEach {
                queue.markHistoryRetained(it.id, false); persist(); cleanup(it.id)
            }
        return true
    }
    @Synchronized fun reprintPlan(id: Long): JobSpecification? =
        if (keepCompletedPdf() && !fileLeases.held(id) && queue.snapshot().any { it.id == id && it.phase == QueuePhase.COUNTER_CONFIRMED && it.historyRetained })
            sources[id]?.takeIf { it.reprintVerified && it.sourceDigest != null && manualFile(it).isFile && File(it.directory, "source.bin").isFile }?.plan
        else null

    /** User-confirmed new held job. Reuses bytes, never old USB state or counters. */
    @Synchronized fun reprint(id: Long, expected: JobSpecification, deviceKey: String,
                              approvedEpoch: Long = UsbAttachmentEpoch.current()): Long {
        check(!isPaused() && hasRoom() && reprintPlan(id) == expected &&
            (!expected.isBackPass(0) || (!hasWork() && intakes.isEmpty()))) { "REPRINT_UNAVAILABLE" }
        val original = sources.getValue(id)
        val digest = requireNotNull(original.sourceDigest)
        val nextId = ids.incrementAndGet()
        val directory = File(root(), nextId.toString()).apply { check(mkdir()) }
        var published = false
        try {
            Os.link(File(original.directory, "source.bin").absolutePath, File(directory, "source.bin").absolutePath)
            val limit = newBatchLimit()
            val work = Work(null, expected, deviceKey, directory, batchLimit = limit,
                staged = expected.outputPageOrder.size > limit || expected.manualDuplex, sourceDigest = digest,
                attachmentEpoch = approvedEpoch)
            rejectDuplicate(work)
            writeManualManifest(nextId, work) { false }
            val bytes = directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            // Conservative accounting charges both logical owners despite shared inode.
            check(orphanBytes + allocations.values.sum() + bytes <= MAX_DISK_BYTES) { "QUEUE_STORAGE_LIMIT" }
            queue.add(QueueRecord(nextId,"PDF",expected.outputPageOrder.size,ready=false,
                documentName=queue.snapshot().single { it.id == id }.documentName,
                manualDuplex=expected.manualDuplex, reprintOfId=id))
            sources[nextId] = work; allocations[nextId] = bytes; published = true
            persist()
            return nextId
        } catch (error: Throwable) {
            if (published) {
                queue.cancel(nextId)
                runCatching { persist() }; cleanup(nextId)
            } else if (!directory.deleteRecursively())
                orphanBytes += directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            throw error
        }
    }

    @Synchronized fun canRecover(id: Long): Boolean =
        !fileLeases.held(id) && sources[id]?.let { manualFile(it).isFile } == true &&
            queue.snapshot().any { it.id == id && it.phase.terminal && it.format in setOf("PDF", "SYSTEM_PDF") &&
                it.confirmed < it.sheets && it.recoveryChildId == null }

    @Synchronized fun discardRecovery(id: Long) {
        check(!maintenanceBusy && canRecover(id))
        cleanup(id); persist()
    }

    @Synchronized fun recoverySlotAvailable(): Boolean = !waitingForWriter() && queue.snapshot().let { records ->
        records.count { !it.phase.terminal } < 4 &&
            records.none { !it.phase.terminal && (it.phase != QueuePhase.QUEUED || it.duplexAwaitingTurn) }
    }
    @Synchronized fun requestManualRecovery(id: Long, lastPrinted: Int, approvedDevice: String? = null,
                                             attemptId: String? = null, stackReady: Boolean = false) {
        check(!maintenanceBusy && recoverySlotAvailable() && intakes.isEmpty() && canRecover(id))
        val old = queue.snapshot().single { it.id == id }
        require(lastPrinted in 0 until old.sheets)
        val side = sources.getValue(id).plan.plannedSide(lastPrinted)
        check(side.frontPage == null || stackReady) { "PAPER_TURN_REQUIRED" }
        if (old.failure == "CAPT_RESERVE_REJECTED") check(lastPrinted == old.confirmed)
        beginMaintenance(approvedDevice, attemptId) {
            recoveryTicket = RecoveryTicket(id, cancelVersion, lastPrinted)
            CaptPrinterStateStore.requestCancellation()
        }
    }

    @Synchronized private fun checkRecovery(id: Long) =
        checkNotNull(recoveryTicket).checkCurrent(id, cancelVersion)

    /** User-authorized NEW suffix job, not a change to the original CAPT count. */
    fun recoverManual(id: Long, lastPrinted: Int) {
        var newId: Long? = null
        var newDirectory: File? = null
        var copied: DocumentSession? = null
        var committed = false
        try {
            val work = synchronized(this) {
                checkRecovery(id)
                check(recoveryTicket?.lastPrinted == lastPrinted) { "RECOVERY_PLAN_CHANGED" }
                check(maintenanceBusy && recoverySlotAvailable() && canRecover(id))
                sources.getValue(id)
            }
            val plan = work.plan.remainingAfterManualCheck(lastPrinted)
            check(sourceDigest(work) { checkRecovery(id); false } == work.sourceDigest) { "RESUME_SOURCE_INVALID" }
            val file = File(work.directory, "source.bin")
            val overview = DocumentInspector.inspectPdf(file, file.length())
            check(plan.pageIndices.all { it in 0 until overview.pageCount })
            val source = synchronized(this) {
                work.source ?: DocumentSession(file, overview).also { work.source = it }
            }
            checkRecovery(id)
            checkedMaintenanceDevice()
            val result = CaptPrinterMaintenance.verify(app) {
                checkRecovery(id)
                checkedMaintenanceDevice()
            }
            synchronized(this) {
                checkRecovery(id)
                if (result.reportWarning) warnReport()
                maintenanceFailure = result.failure ?: if (!result.paperReady) "PAPER_NOT_READY" else null
            }
            if (!result.cleared || !result.paperReady) {
                maintenanceLog("REJECTED", maintenanceFailure)
                return
            }
            val device = checkedMaintenanceDevice()
            val (nextId, directory) = synchronized(this) {
                checkRecovery(id)
                check(maintenanceBusy && recoverySlotAvailable() && intakes.isEmpty() && canRecover(id))
                check(root().usableSpace >= HEADROOM) { "QUEUE_STORAGE_LIMIT" }
                val nextId = ids.incrementAndGet()
                newId = nextId
                val directory = File(root(), nextId.toString()).apply { check(mkdir()) }
                newDirectory = directory
                allocations[nextId] = 0
                intakes.add(nextId)
                nextId to directory
            }
            // Maintenance excludes new submissions; the reserved intake protects
            // the link while the manifest is written and fsynced outside the monitor.
            checkRecovery(id)
            copied = source.linkForRecovery(directory)
            val newWork = Work(copied, plan, device, directory,
                batchLimit = work.batchLimit, sourceDigest = work.sourceDigest, recoveredFrom = id)
            writeManualManifest(nextId, newWork) { checkRecovery(id); false }
            val actualBytes = directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            synchronized(this) {
                checkRecovery(id)
                checkedMaintenanceDevice()
                check(maintenanceBusy && recoverySlotAvailable() && intakes == setOf(nextId) && canRecover(id))
                queue.addRecovery(id, QueueRecord(nextId, "PDF", plan.outputPageOrder.size,
                    documentName = queue.snapshot().single { it.id == id }.documentName, manualDuplex = plan.manualDuplex,
                    recoveredFromId = id))
                sources[nextId] = newWork
                queue.resumeAfterInspection(reviewed = setOf(id), only = nextId)
                if (queue.unreviewed().isNotEmpty()) queue.pauseForPrinter()
                persist()
                committed = true
                maintenanceLog("QUEUE_ACCEPTED", job = nextId)
                // Charge the new owner before releasing the old one; if unlink fails,
                // conservatively account for both paths until orphan reconciliation.
                allocations[nextId] = actualBytes
                intakes.remove(nextId)
                cleanup(id)
                persist()
            }
        } catch (error: Throwable) {
            synchronized(this) {
                maintenanceFailure = if (error is CancellationException) null else "MANUAL_RECOVERY_FAILED"
                if (!committed) maintenanceLog(if (error is CancellationException) "CANCELLED" else "REJECTED",
                    maintenanceFailure)
                if (!committed) {
                    newId?.let { value ->
                        val published = queue.snapshot().any { it.id == value && it.recoveredFromId == id }
                        if (published) {
                            // Atomic history publication may have failed AFTER the
                            // in-memory parent was consumed. Preserve both links;
                            // the child is explicitly recoverable, never runnable.
                            if (queue.snapshot().any { it.id == value && !it.phase.terminal })
                                queue.update(value, QueuePhase.ERROR, failure = "MANUAL_RECOVERY_FAILED")
                            allocations[value] = newDirectory?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0
                            intakes.remove(value)
                        } else {
                            sources.remove(value)
                            copied?.close()
                            if (newDirectory?.deleteRecursively() != true)
                                orphanBytes += newDirectory?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0
                            allocations.remove(value)
                            intakes.remove(value)
                        }
                    }
                }
                queue.pauseForPrinter()
                runCatching { persist() }
            }
        } finally { finishMaintenance() }
    }

    private fun readWork(record: QueueRecord): Work {
        val directory = File(root(), record.id.toString())
        val manifest = File(directory, "resume.json")
        val json = AtomicFile(manifest).openRead().use {
            check(it.channel.size() in 1..128 * 1024)
            JSONObject(it.bufferedReader().readText())
        }
        check(json.getBoolean("resumeAllowed") && json.getInt("confirmed") == record.confirmed)
        val pages = json.getJSONArray("pages")
        check(pages.length() in 1..JobSpecification.MAX_SOURCE_PAGES)
        val indices = (0 until pages.length()).map { pages.getInt(it) }
        val orientations = json.optJSONObject("pageOrientations")?.let { values ->
            check(values.length() <= JobSpecification.MAX_SOURCE_PAGES)
            values.keys().asSequence().associate { key ->
                val index = key.toInt()
                check(index.toString() == key)
                index to Orientation.valueOf(values.getString(key))
            }
        } ?: emptyMap()
        val plan = JobSpecification.restorePrepared(indices, json.getInt("copies"),
            Orientation.valueOf(json.getString("orientation")), json.getInt("rotation"),
            DocumentLayout.valueOf(json.getString("layout")), orientations, json.optInt("outputOffset", 0), json.optBoolean("collated", true), json.optBoolean("manualDuplex", false), json.optInt("pagesPerSheet", 1), json.optInt("scalePercent", 0), json.optBoolean("tonerSaver", false), json.optInt("contrastPercent", 100), restoredMargins(json))
        plan.checkResumePlan(record)
        val schema = json.getInt("schemaVersion")
        check(schema in 1..2)
        val staged = schema == 2 && json.getBoolean("staged")
        val batchLimit = restoredBatchLimit(json)
        val sizes = json.getJSONObject("compressedBytes")
        val keys = sizes.keys().asSequence().map { key ->
            val page = key.toInt()
            check(key == page.toString() && page in indices)
            page
        }.toSet()
        plan.checkRasterKeys(keys, record.confirmed, staged, batchLimit)
        val digest = if (staged) {
            check(plan.outputPageOrder.size > batchLimit || plan.manualDuplex)
            val source = File(directory, "source.bin")
            check(source.isFile && source.length() == json.getLong("sourceBytes") &&
                source.length() in 1..DocumentInspector.MAX_SOURCE_BYTES)
            json.getString("sourceSha256").also { check(it.matches(Regex("[0-9A-F]{64}"))) }
        } else {
            // The one-batch paper spool can finish from CRC-checked raster alone.
            // Retaining a PDF for reprint additionally requires its original digest.
            val manifestFile = File(directory, "manual-recovery.json")
            if (record.format in setOf("PDF", "SYSTEM_PDF") &&
                (manifestFile.isFile || File(manifestFile.path + ".bak").isFile)) {
                val saved = AtomicFile(manifestFile).openRead().use {
                    check(it.channel.size() in 1..128 * 1024)
                    JSONObject(it.bufferedReader().readText())
                }
                val source = File(directory, "source.bin")
                check(source.isFile && source.length() in 1..DocumentInspector.MAX_SOURCE_BYTES)
                retainedSourceDigest(record.id, saved.getInt("schemaVersion"), saved.getLong("jobId"),
                    source.length(), saved.getLong("sourceBytes"), saved.getString("sourceSha256"))
            } else null
        }
        // Uncommitted speculative data is never part of a resume manifest.
        check(File(directory, "lookahead").deleteRecursively()) { "QUEUE_SPOOL_DELETE_FAILED" }
        val prepared = keys.associateWith { StoredCaptPage.open(File(directory, "page-$it.bin"), sizes.getInt(it.toString())) }
        val metadata = if (record.isSystemPrint || json.optJSONObject("systemPrint") != null)
            mapOf("restoredPausedSystemJob" to true) else null
        return Work(null, plan, "", directory, metadata, prepared, batchLimit, staged, digest)
    }
    /** Hash the immutable private PDF only for an explicitly resumable paper pause. */
    private fun sourceDigest(work: Work, cancelled: () -> Boolean): String {
        val file = File(work.directory, "source.bin")
        check(file.isFile && file.length() in 1..DocumentInspector.MAX_SOURCE_BYTES)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
                val count = input.read(buffer)
                if (count < 0) break
                check(count > 0)
                digest.update(buffer, 0, count)
            }
        }
        return com.cryonum.captusbprint.core.CaptProtocolTrace.hex(digest.digest()).replace(" ", "")
    }

    private fun writeWork(work: Work, confirmed: Int, resumeAllowed: Boolean) {
        atomicWrite(File(work.directory, "resume.json"), mapOf("schemaVersion" to if (work.staged) 2 else 1,
            "staged" to work.staged, "batchLimit" to work.batchLimit,
            "sourceBytes" to if (work.staged) File(work.directory, "source.bin").length() else null,
            "sourceSha256" to if (work.staged && resumeAllowed) requireNotNull(work.sourceDigest) else null,
            "resumeAllowed" to resumeAllowed, "confirmed" to confirmed,
            "pages" to work.plan.pageIndices, "copies" to work.plan.copies,
            "outputOffset" to work.plan.outputOffset, "collated" to work.plan.collated,
            "manualDuplex" to work.plan.manualDuplex, "pagesPerSheet" to work.plan.pagesPerSheet, "scalePercent" to work.plan.scalePercent, "tonerSaver" to work.plan.tonerSaver, "contrastPercent" to work.plan.contrastPercent, "margins" to work.plan.margins?.millimeters(),
            "orientation" to work.plan.orientation.name, "rotation" to work.plan.contentRotationDegrees,
            "pageOrientations" to work.plan.pageOrientations.mapKeys { it.key.toString() }.mapValues { it.value.name },
            "layout" to work.plan.layout.name, "systemPrint" to work.systemMetadata,
            "compressedBytes" to work.prepared!!.mapKeys { it.key.toString() }.mapValues { it.value.compressedBytes }))
    }

    private fun atomicWrite(file: File, data: Map<String, Any?>) {
        val bytes = (DiagnosticJson.stringify(data) + "\n").toByteArray(Charsets.UTF_8)
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            atomic.finishWrite(stream)
        } catch (error: Throwable) { atomic.failWrite(stream); throw error }
        // Never call failWrite after finishWrite. A readback error must not delete an API 29 base file.
        check(atomic.openRead().use { it.channel.size() == bytes.size.toLong() &&
            it.readBytes().contentEquals(bytes) }) { "QUEUE_PERSIST_FAILED" }
    }
    private fun persist() {
        // Queue history is bounded. An evicted terminal record must release its
        // private source and per-job report, unless a worker still holds a lease.
        val known = queue.snapshot().map { it.id }.toSet()
        if (preserveUnknownSpool && !preservationMarker().exists())
            atomicWrite(preservationMarker(), mapOf("schemaVersion" to 1, "preserveUnknownSpool" to true))
        atomicWrite(history(), mapOf("schemaVersion" to 2, "paused" to queue.paused,
            "maintenancePending" to maintenanceBusy, "reportWarning" to reportWarning,
            "jobs" to queue.snapshot().map { r -> mapOf("id" to r.id, "format" to r.format,
                "sheets" to r.sheets, "phase" to r.phase.name, "confirmed" to r.confirmed,
                "usbStarted" to r.usbStarted, "failure" to r.failure, "ready" to r.ready,
                "preparedPages" to r.preparedPages, "preparationTotal" to r.preparationTotal,
                "submissionId" to r.submissionId, "documentName" to r.documentName,
                "manualDuplex" to r.manualDuplex, "duplexAwaitingTurn" to r.duplexAwaitingTurn,
                "recoveryChildId" to r.recoveryChildId, "recoveredFromId" to r.recoveredFromId,
                "historyRetained" to r.historyRetained, "reprintOfId" to r.reprintOfId,
                "outcomeReviewed" to r.outcomeReviewed, "completedAtMillis" to r.completedAtMillis) }))
        // Delete evicted files only AFTER the new history snapshot is durable.
        sources.keys.filter { it !in known && it !in intakes }.toList().forEach { id ->
            cleanup(id)
            if (!fileLeases.held(id)) reportFile(id).delete()
        }
        main.post { listeners.forEach { it() } }
    }
    fun addListener(listener: () -> Unit) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) { listeners.remove(listener) }
    @Synchronized fun snapshot() = queue.snapshot()
    /** The same monitor protects auxiliary admission, intake reservation and queue ownership.
     * No call into the USB transport or wait is made with this monitor held. */
    @Synchronized fun acquireAuxiliaryUsb(testPage: Boolean = false): CaptUsbOwnership.Lease {
        check(!maintenanceBusy && intakes.isEmpty() && !hasWork()) { "QUEUE_HAS_WORK" }
        val changed: (() -> Unit)? = if (testPage) {
            { main.post { listeners.forEach { it() } }; Unit }
        } else null
        return CaptUsbOwnership.acquire(auxiliaryProbe = true, testPage = testPage, onClose = changed)
            .also { changed?.invoke() }
    }
    @Synchronized fun isPaused() = queue.paused || maintenanceBusy ||
        CaptUsbOwnership.isTest() || CaptPrinterStateStore.blocksIntake(app)
    @Synchronized fun canNotifyPaused() = canOfferPauseNotification(queue.snapshot(),
        queue.paused && !maintenanceBusy && !CaptPrinterStateStore.requiresClear(app))
    @Synchronized fun hasRunnableWork() = !maintenanceBusy && !CaptPrinterStateStore.requiresClear(app) && queue.hasRunnableWork()
    @Synchronized fun hasWork() = queue.snapshot().any { !it.phase.terminal }
    @Synchronized fun hasRoom() = !maintenanceBusy && !CaptUsbOwnership.isTest() && hasQueueAdmission(queue.snapshot().count { !it.phase.terminal }, intakes.size)
    @Synchronized fun cancelGeneration() = cancelVersion

    /** Same source bytes and exact immutable plan, only while the older job is live.
     * A completed job can be deliberately printed again. Never merge copy counts. */
    private fun rejectDuplicate(work: Work) {
        val digest = requireNotNull(work.sourceDigest)
        val live = queue.snapshot().filter { !it.phase.terminal }.map { it.id }.toSet()
        check(sources.none { (id, other) -> id in live &&
            samePrintIntent(digest, work.plan, other.sourceDigest, other.plan) }) { "DUPLICATE_PRINT_INTENT" }
    }

    /** Worker-thread only; caller retains its preview source and owns no queue files. */
    fun enqueue(context: Context, source: DocumentSession,
        plan: JobSpecification, deviceKey: String, submissionId: String? = null, documentName: String? = null): Long =
        enqueueChecked(context, source, plan, deviceKey, submissionId, documentName) {}

    /** Reserve a slot under the monitor, then copy/hash outside it. Publication
     * rechecks the cancellation generation, request token, and content fingerprint.
     * Held intake paths are excluded from orphan cleanup until ownership transfers. */
    fun enqueueChecked(context: Context, source: DocumentSession,
        plan: JobSpecification, deviceKey: String, submissionId: String? = null, documentName: String? = null, checkpoint: () -> Unit): Long {
        checkpoint()
        initialize(context)
        require(plan.pageIndices.all { it in 0 until source.overview.pageCount })
        source.validatePlan(plan)
        val selectedEpoch = UsbAttachmentEpoch.current()
        val (id, directory, generation) = synchronized(this) {
            check(hasRoom()) { "Queue full" }
            check(estimateStorage(source.overview.copiedBytes, source.overview.format.name == "PDF",
                plan.outputPageOrder.size).minimumBytes <= availableSpoolBytes()) { "QUEUE_STORAGE_LIMIT" }
            check(submissionId == null || queue.snapshot().none { it.submissionId == submissionId }) { "DUPLICATE_SUBMISSION" }
            val nextId = ids.incrementAndGet()
            val path = File(root(), nextId.toString()).apply { check(mkdir()) }
            allocations[nextId] = 0
            intakes.add(nextId)
            Triple(nextId, path, cancelVersion)
        }
        fun checkIntake() {
            checkpoint()
            if (cancelGeneration() != generation || Thread.currentThread().isInterrupted)
                throw CancellationException()
        }
        var copied: DocumentSession? = null
        try {
            copied = source.copyForPrint(directory) { bytes ->
                checkIntake()
                synchronized(this) {
                    check(cancelVersion == generation)
                    reserve(id, bytes)
                }
            }
            checkIntake()
            val work = Work(copied, plan, deviceKey, directory, batchLimit = newBatchLimit(), attachmentEpoch = selectedEpoch)
            work.sourceDigest = sourceDigest(work) { checkIntake(); false }
            if (source.overview.format.name == "PDF") writeManualManifest(id, work) { checkIntake(); false }
            val actualBytes = directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            checkIntake()
            synchronized(this) {
                check(!maintenanceBusy && cancelVersion == generation && id in intakes) { "INTAKE_INTERRUPTED" }
                check(submissionId == null || queue.snapshot().none { it.submissionId == submissionId }) { "DUPLICATE_SUBMISSION" }
                rejectDuplicate(work)
                check(orphanBytes + allocations.values.sum() - allocations.getValue(id) + actualBytes <= MAX_DISK_BYTES) { "QUEUE_STORAGE_LIMIT" }
                allocations[id] = actualBytes
                queue.add(QueueRecord(id, source.overview.format.name, plan.outputPageOrder.size,
                    ready = false, submissionId = submissionId, documentName = safeDocumentName(documentName),
                    manualDuplex = plan.manualDuplex))
                sources[id] = work
                persist()
                intakes.remove(id)
            }
            return id
        } catch (error: Throwable) {
            // The held job has never been activated. Remove publication before
            // closing the private file; keep its intake reservation until deletion.
            synchronized(this) {
                if (queue.snapshot().any { it.id == id && !it.phase.terminal })
                    queue.update(id, QueuePhase.ERROR, failure = "INTAKE_INTERRUPTED")
                sources.remove(id)
                runCatching { persist() }
            }
            runCatching { copied?.close() }
            val left = if (directory.deleteRecursively()) 0L
                else directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            synchronized(this) {
                orphanBytes += left
                allocations.remove(id)
                intakes.remove(id)
            }
            throw error
        }
    }

    /** Own the delivered PDF directly, sharing the same quota/FIFO; no content URI or second copy. */
    fun enqueueSystem(context: Context, descriptor: ParcelFileDescriptor, request: SystemPrintRequest,
                      deviceKey: String, documentName: String? = null,
                      selectedEpoch: Long = UsbAttachmentEpoch.current(),
                      observedDevice: () -> String = { deviceKey }, cancelled: () -> Boolean): Long {
        var id: Long? = null
        var directory: File? = null
        var source: DocumentSession? = null
        var generation = 0L
        try {
            val selected = QueueConnectionGuard(deviceKey, selectedEpoch)
            selected.observe(observedDevice(), UsbAttachmentEpoch.current())
            synchronized(this) {
                initialize(context)
                check(hasRoom()) { "Queue full" }
                id = ids.incrementAndGet()
                directory = File(root(), id.toString()).apply { check(mkdir()) }
                allocations[id!!] = 0
                intakes.add(id!!)
                generation = cancelVersion
            }
            val ownedId = id!!
            val ownedDirectory = directory!!
            val file = File(ownedDirectory, "source.bin")
            val bytes = SystemSpoolReader.copy(descriptor, file,
                { synchronized(this) { reserve(ownedId, it) } },
                { cancelled() || cancelGeneration() != generation })
            source = DocumentSession(file, DocumentInspector.inspectPdf(file, bytes))
            val plan = request.plan(source!!.overview.pageCount)
            val metadata = request.diagnostic() + mapOf("receivedPdfPages" to source!!.overview.pageCount,
                "rangeMapping" to request.selection(source!!.overview.pageCount).mode,
                "spoolPageNumbers" to plan.pageIndices.map { it + 1 })
            val work = Work(source!!, plan, deviceKey, ownedDirectory, metadata, batchLimit = newBatchLimit(), attachmentEpoch = selectedEpoch)
            writeManualManifest(ownedId, work) { cancelled() || cancelGeneration() != generation }
            val actualBytes = ownedDirectory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            synchronized(this) {
                if (cancelled() || generation != cancelVersion || maintenanceBusy) throw CancellationException()
                selected.observe(observedDevice(), UsbAttachmentEpoch.current())
                rejectDuplicate(work)
                check(orphanBytes + allocations.values.sum() - allocations.getValue(ownedId) + actualBytes <= MAX_DISK_BYTES) { "QUEUE_STORAGE_LIMIT" }
                allocations[ownedId] = actualBytes
                queue.add(QueueRecord(ownedId, "SYSTEM_PDF", plan.outputPageOrder.size, ready = false, documentName = safeDocumentName(documentName)))
                sources[ownedId] = work
                persist()
                intakes.remove(ownedId)
            }
            return ownedId
        } catch (error: Throwable) {
            synchronized(this) {
                source?.close()
                id?.let { value ->
                    intakes.remove(value)
                    sources.remove(value)
                    if (directory?.deleteRecursively() != true)
                        orphanBytes += directory?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0
                    allocations.remove(value)
                    if (queue.snapshot().any { it.id == value && !it.phase.terminal }) {
                        queue.update(value, QueuePhase.ERROR, failure = "SYSTEM_INTAKE_FAILED")
                        runCatching { persist() }
                    }
                }
            }
            throw error
        } finally { runCatching { descriptor.close() } }
    }
    /** Reconcile only unowned paths. Live intake/worker paths cannot be scavenged. */
    private fun sweepOrphans() {
        val owned = sources.keys + unavailableSources + intakes + fileLeases.ids()
        orphanBytes = 0
        root().listFiles()?.filter { it.name.toLongOrNull() !in owned }?.forEach { directory ->
            val id = directory.name.toLongOrNull()
            if (shouldPreserveUnknownSpool(preserveUnknownSpool, directory.isDirectory) || !directory.deleteRecursively())
                orphanBytes += directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            if (id != null) allocations.remove(id)
        }
    }
    private fun reserve(id: Long, extra: Long) {
        require(extra in 0..MAX_DISK_BYTES)
        if (orphanBytes + allocations.values.sum() + extra > MAX_DISK_BYTES) sweepOrphans()
        val used = orphanBytes + allocations.values.sum()
        check(used + extra <= MAX_DISK_BYTES && root().usableSpace >= extra + HEADROOM) {
            "QUEUE_STORAGE_LIMIT"
        }
        allocations[id] = allocations.getValue(id) + extra
    }
    /** Publish after the foreground-service request or the durable Android PrintJob tag handoff. */
    @Synchronized fun activateAll(ids: List<Long>) {
        try { queue.activateAll(ids); persist() }
        catch (error: Throwable) {
            ids.forEach { id -> if (queue.snapshot().any { it.id == id && !it.phase.terminal }) {
                queue.cancel(id); cleanup(id)
            } }
            runCatching { persist() }
            throw error
        }
    }
    @Synchronized fun activate(id: Long) {
        try { queue.activate(id); persist() }
        catch (error: Throwable) {
            // take() uses this same monitor, so a failed marker cannot race a USB start.
            queue.cancel(id); cleanup(id)
            runCatching { persist() }
            throw error
        }
    }
    @Synchronized fun cancel(id: Long) {
        if (queue.snapshot().none { it.id == id && !it.phase.terminal }) return
        queue.cancel(id)
        if (queue.snapshot().firstOrNull { it.id == id }?.phase == QueuePhase.CANCELLED) cleanup(id)
        persist()
    }
    @Synchronized fun editablePlan(id: Long): JobSpecification? =
        if (!maintenanceBusy && !fileLeases.held(id) && queue.canReplaceWaiting(id))
            sources[id]?.takeIf { it.plan.layout == DocumentLayout.APP_FIT && it.plan.outputOffset == 0 &&
                queue.snapshot().any { row -> row.id == id && row.format == "PDF" } &&
                manualFile(it).isFile && it.prepared.isNullOrEmpty() }?.plan
        else null

    /** New immutable manifest + hard link, then atomically replace queue position.
     * Preserve both owners on uncertain history publication; never start the edit. */
    @Synchronized fun editWaiting(id: Long, expected: JobSpecification, range: String, copies: Int, collated: Boolean): Long {
        check(editablePlan(id) == expected) { "JOB_EDIT_STALE" }
        val plan = expected.reviseWaiting(range, copies, collated)
        if (plan == expected) return id
        val work = sources.getValue(id)
        val old = queue.snapshot().single { it.id == id }
        val digest = requireNotNull(work.sourceDigest)
        val live = queue.snapshot().filter { !it.phase.terminal && it.id != id }.map { it.id }.toSet()
        check(sources.none { (otherId, other) -> otherId in live && samePrintIntent(digest, plan, other.sourceDigest, other.plan) }) {
            "DUPLICATE_PRINT_INTENT"
        }
        val nextId = ids.incrementAndGet()
        val directory = File(root(), nextId.toString()).apply { check(mkdir()) }
        var published = false
        try {
            Os.link(File(work.directory, "source.bin").absolutePath, File(directory, "source.bin").absolutePath)
            val replacement = Work(null, plan, work.deviceKey, directory, batchLimit = work.batchLimit,
                staged = plan.outputPageOrder.size > work.batchLimit || plan.manualDuplex, sourceDigest = digest, recoveredFrom = id, attachmentEpoch = work.attachmentEpoch)
            writeManualManifest(nextId, replacement) { false }
            val bytes = directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            check(orphanBytes + allocations.values.sum() - allocations.getValue(id) + bytes <= MAX_DISK_BYTES) { "QUEUE_STORAGE_LIMIT" }
            queue.replaceWaiting(id, QueueRecord(nextId, "PDF", plan.outputPageOrder.size,
                documentName = old.documentName, manualDuplex = plan.manualDuplex, recoveredFromId = id,
                reprintOfId = old.reprintOfId))
            sources[nextId] = replacement; allocations[nextId] = bytes; published = true
            persist()
            cleanup(id)
            persist()
            return nextId
        } catch (error: Throwable) {
            if (published) {
                if (queue.snapshot().any { it.id == nextId && !it.phase.terminal })
                    queue.update(nextId, QueuePhase.ERROR, failure = "JOB_EDIT_FAILED")
                queue.pauseForPrinter()
                runCatching { persist() }
            } else if (!directory.deleteRecursively()) {
                orphanBytes += directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }
            throw error
        }
    }

    @Synchronized fun moveWaiting(id: Long, delta: Int) {
        check(!maintenanceBusy)
        if (queue.moveWaiting(id, delta)) persist()
    }
    @Synchronized fun pauseAtBoundary() {
        check(!maintenanceBusy)
        queue.pauseForPrinter()
        persist()
        if (canNotifyPaused()) main.post { runCatching {
            if (canNotifyPaused()) QueueEventNotifications.paused(app)
        } }
    }
    @Synchronized fun resumeAfterInspection(turned: Boolean = false, approvedDevice: String? = null,
                                            epoch: Long = UsbAttachmentEpoch.current(),
                                            expected: Set<Long>? = null, reviewed: Set<Long> = emptySet(),
                                            expectedSystem: Set<android.print.PrintJobId> = emptySet(),
                                            expectedTurn: Long? = null) {
        check(!maintenanceBusy && !waitingForWriter() && !CaptUsbOwnership.isTest() && !CaptPrinterStateStore.requiresClear(app)) {
            "PRINTER_CLEAR_REQUIRED"
        }
        val waiting = queue.snapshot().filter { it.phase == QueuePhase.QUEUED }
        if (expected != null) {
            check(queue.paused && waiting.all { it.ready } && intakes.isEmpty() && queue.unreviewed() == reviewed &&
                sameResumeSelection(waiting, expected, systemIntakeWaiting, expectedSystem, expectedTurn)) {
                "QUEUE_CHANGED"
            }
            checkNotNull(approvedDevice)
            QueueConnectionGuard(approvedDevice, epoch).observe(CaptPrinterMaintenance.deviceKey(app), UsbAttachmentEpoch.current())
        }
        val only = waiting.singleOrNull { it.duplexAwaitingTurn }?.id
        queue.resumeAfterInspection(turned, reviewed, only)
        if (approvedDevice != null) waiting.filter { only == null || it.id == only }.forEach { row ->
            sources[row.id]?.let { it.deviceKey = approvedDevice; it.attachmentEpoch = epoch }
        }
        try { persist() } catch (error: Throwable) {
            queue.pauseForPrinter()
            throw error
        }
        main.post { runCatching { QueueEventNotifications.clearPause(app) } }
    }
    @Synchronized fun owns(id: Long) = sources.containsKey(id)
    @Synchronized fun maintenanceState(): String = when {
        maintenanceBusy -> "BUSY"
        waitingForWriter() -> "WAITING_WRITER"
        CaptPrinterStateStore.snapshot(app).optString("state") == "CLEAR_COMMAND_REJECTED" -> "CLEAR_REJECTED"
        maintenanceFailure in setOf("CAPT_COMMAND_REJECTED", "CAPT_RESERVE_REJECTED") -> "VERIFY_REJECTED"
        maintenanceFailure == "CAPT_WRITE_UNCERTAIN" ||
            CaptPrinterStateStore.snapshot(app).optString("state") == "CAPT_WRITE_UNCERTAIN" -> "WRITE_UNCERTAIN"
        maintenanceFailure == "PAPER_OUT" -> "PAPER_OUT"
        maintenanceFailure in setOf("PAPER_NOT_READY", "CAPT_IDLE_VERIFY_FAILED", "PAPER_DELIVERY_UNSETTLED") -> "PAPER_NOT_READY"
        maintenanceFailure == "CAPT_TRANSPORT_INVALID" -> "TRANSPORT_INVALID"
        maintenanceFailure == "MANUAL_RECOVERY_FAILED" -> "MANUAL_RECOVERY_FAILED"
        maintenanceFailure == "QUEUE_PERSIST_FAILED" -> "QUEUE_PERSIST_FAILED"
        CaptUsbOwnership.isTest() -> "TEST_BUSY"
        CaptPrinterStateStore.blocksIntake(app) -> "REQUIRED"
        CaptPrinterStateStore.snapshot(app).let { it.optString("state") == "CLEAR_VERIFIED" &&
            it.optBoolean("paperReady") && it.optString("usbSession") == UsbAttachmentEpoch.session() } -> "CLEARED"
        else -> ""
    }
    @Synchronized fun isMaintenanceBusy() = maintenanceBusy
    @Synchronized private fun beginMaintenance(approvedDevice: String? = null,
                                                attemptId: String? = null, record: () -> Unit) {
        check(!maintenanceBusy && !waitingForWriter())
        CaptPrinterStateStore.beginMaintenance()
        maintenanceBusy = true
        reportWarning = false
        maintenanceFailure = null
        maintenanceDevice = approvedDevice?.let { QueueConnectionGuard(it, UsbAttachmentEpoch.current()) }
        maintenanceAttempt = attemptId
        persistMaintenanceIntent(write = {
            record()
            persist()
        }, rollback = {
            // Foreground service will not be started. Leave all uncertain reservations
            // intact and make a fresh explicit inspection possible even on full disk.
            queue.pauseForPrinter()
            releaseMaintenance()
            maintenanceFailure = "QUEUE_PERSIST_FAILED"
            runCatching { persist() }
            main.post { listeners.forEach { it() } }
        })
    }

    private fun releaseMaintenance() {
        maintenanceBusy = false
        maintenanceDevice = null
        recoveryTicket = null
        maintenanceAttempt = null
        CaptPrinterStateStore.endMaintenance()
    }
    private fun checkedMaintenanceDevice(): String {
        val key = CaptPrinterMaintenance.deviceKey(app)
        return maintenanceDevice?.observe(key, UsbAttachmentEpoch.current()) ?: key
    }

    private fun maintenanceLog(stage: String, failure: String? = null, job: Long? = null) {
        maintenanceAttempt?.let { PrintAttempts.record(app, it, stage, failure, job) }
    }
    /** Independent maintenance: keep all waiting documents and diagnostic history. */
    @Synchronized fun requestPrinterClear(approvedDevice: String? = null) {
        check(queue.snapshot().none { it.phase in setOf(QueuePhase.PREPARING, QueuePhase.WAITING_PRINTER,
            QueuePhase.TRANSMITTING, QueuePhase.WAITING_CONFIRMATION) }) { "PRINTER_BUSY" }
        beginMaintenance(approvedDevice) {
            queue.pauseForPrinter()
            CaptPrinterStateStore.requestCancellation()
        }
    }
    fun clearPrinterOnly(verifyOnly: Boolean = false) {
        try {
            val result = if (verifyOnly) CaptPrinterMaintenance.verify(app, ::checkedMaintenanceDevice)
                else CaptPrinterMaintenance.run(app, ::checkedMaintenanceDevice)
            synchronized(this) {
                if (result.reportWarning) warnReport()
                maintenanceFailure = result.failure ?: if (!result.paperReady) "PAPER_NOT_READY" else null
                // Successful readiness may enable new work, never approve old jobs.
                if (verifyOnly && result.cleared && result.paperReady && !hasWork() &&
                    systemIntakeWaiting.isEmpty() && intakes.isEmpty() && queue.unreviewed().isEmpty())
                    queue.resumeAfterInspection()
            }
        } finally { finishMaintenance() }
    }
    @Synchronized fun cancelWaitingJobs() {
        check(!maintenanceBusy)
        queue.snapshot().filter { it.phase == QueuePhase.QUEUED }.forEach {
            queue.cancel(it.id); cleanup(it.id)
        }
        persist()
    }
    @Synchronized fun removeHistory(id: Long) {
        check(!maintenanceBusy && !fileLeases.held(id))
        queue.removeHistory(id)
        // Persist removal before releasing the private source.
        persist()
        cleanup(id)
        reportFile(id).delete()
        QueueSessionJournal.remove(app,id)
    }
    @Synchronized fun clearHistoryOnly() {
        check(!maintenanceBusy)
        val retain = queue.snapshot().filter { canRecover(it.id) || fileLeases.held(it.id) ||
            (it.phase == QueuePhase.OUTCOME_UNKNOWN && !it.outcomeReviewed) ||
            it.id in unavailableSources }.map { it.id }.toSet()
        val removable = queue.snapshot().filter { it.phase.terminal && it.id !in retain }
        queue.clearHistory(retain)
        persist()
        removable.forEach { cleanup(it.id); reportFile(it.id).delete(); QueueSessionJournal.remove(app,it.id) }
    }

    /** Legacy combined operation retained for callers that explicitly request destructive clear. */
    @Synchronized fun requestClear(approvedDevice: String? = null) {
        beginMaintenance(approvedDevice) {
            cancelVersion++
            CaptPrinterStateStore.requestCancellation()
            queue.snapshot().filter { !it.phase.terminal }.forEach { record ->
                queue.cancel(record.id)
                if (queue.snapshot().first { it.id == record.id }.phase == QueuePhase.CANCELLED) cleanup(record.id)
            }
        }
    }
    /** Worker only, after the active job has attempted its acknowledged cancellation. */
    fun clearRequested() {
        try {
            synchronized(this) {
                check(maintenanceBusy)
                queue.snapshot().filter { it.phase.terminal && !canRecover(it.id) }.forEach { cleanup(it.id) }
                // Retain terminal metadata and reports until hardware clear is verified.
                persist()
            }
            val result = CaptPrinterMaintenance.run(app, ::checkedMaintenanceDevice)
            synchronized(this) {
                if (result.reportWarning) warnReport()
                maintenanceFailure = result.failure
                if (result.cleared) {
                    queue.snapshot().filter { it.phase.terminal }.forEach { cleanup(it.id) }
                    queue.clearTerminal()
                    File(app.noBackupFilesDir, "print-reports").listFiles()?.forEach { it.delete() }
                    persist()
                }
            }
        } finally { finishMaintenance() }
    }
    @Synchronized fun requestPaperContinuation(id: Long, approvedDevice: String? = null,
                                               attemptId: String? = null, stackReady: Boolean = false) {
        val row = queue.snapshot().single { it.id == id && it.phase == QueuePhase.WAITING_PAPER }
        if (row.manualDuplex) check(stackReady ||
            sources.getValue(id).plan.plannedSide(row.confirmed).frontPage == null) { "PAPER_TURN_REQUIRED" }
        if (row.failure == PAPER_PREFLIGHT) check(!CaptPrinterStateStore.requiresClear(app)) { "PRINTER_CLEAR_REQUIRED" }
        beginMaintenance(approvedDevice, attemptId) { CaptPrinterStateStore.requestCancellation() }
    }
    fun continuePaper(id: Long) {
        var validated = false
        var leased = false
        try {
            val work = synchronized(this) {
                val owned = sources[id] ?: error("RESUME_SOURCE_MISSING")
                fileLeases.acquire(id); leased = true
                owned
            }
            val preflightOnly = snapshot().any { it.id == id && it.failure == PAPER_PREFLIGHT }
            if (preflightOnly) {
                // No reservation in this segment. Resume to the normal fresh checkReady()
                // before preparing anything; never clear or replay a prior batch here.
                validated = true
                val device = checkedMaintenanceDevice()
                synchronized(this) {
                    if (cancelled(id)) throw CancellationException()
                    work.deviceKey = device
                    work.attachmentEpoch = UsbAttachmentEpoch.current()
                    checkedMaintenanceDevice()
                    queue.resumePaper(id)
                    if (queue.unreviewed().isNotEmpty()) queue.pauseForPrinter()
                    persist()
                    maintenanceLog("QUEUE_ACCEPTED", job = id)
                }
                return
            }
            work.prepared!!.values.forEach { it.validate { cancelled(id) } }
            if (work.staged || work.sourceDigest != null) {
                check(sourceDigest(work) { cancelled(id) } == work.sourceDigest) { "RESUME_SOURCE_INVALID" }
                if (work.staged && work.source == null) {
                    val source = File(work.directory, "source.bin")
                    val overview = DocumentInspector.inspectPdf(source, source.length())
                    check(work.plan.pageIndices.all { it in 0 until overview.pageCount })
                    // PREPARED_PDF uses the persisted per-page orientations and
                    // explicit preservePdfLayout; the source hash pins the original PDF.
                    synchronized(this) {
                        if (cancelled(id)) throw CancellationException()
                        work.source = DocumentSession(source, overview)
                    }
                }
            }
            validated = true
            if (maintenanceDevice != null) checkedMaintenanceDevice()
            // Continuing a job is not consent for GO_OFFLINE or GLOBAL_CLEAR.
            val result = CaptPrinterMaintenance.verify(app) {
                if (cancelled(id)) throw CancellationException()
                checkedMaintenanceDevice()
            }
            synchronized(this) {
                if (result.reportWarning) warnReport()
                maintenanceFailure = result.failure ?: if (!result.paperReady) "PAPER_NOT_READY" else null
                if (result.cleared && result.paperReady && queue.snapshot().any {
                        it.id == id && it.phase == QueuePhase.WAITING_PAPER }) {
                    work.attachmentEpoch = UsbAttachmentEpoch.current()
                    work.deviceKey = checkedMaintenanceDevice()
                    queue.resumePaper(id)
                    if (queue.unreviewed().isNotEmpty()) queue.pauseForPrinter()
                    persist()
                    maintenanceLog("QUEUE_ACCEPTED", job = id)
                } else maintenanceLog("REJECTED", maintenanceFailure ?: "CANCELLED", id)
            }
        } catch (_: CancellationException) { maintenanceLog("CANCELLED", job = id) }
        catch (_: Throwable) {
            synchronized(this) {
                maintenanceFailure = if (validated) "CONTINUATION_STATE_FAILED" else "RESUME_SOURCE_INVALID"
                maintenanceLog("REJECTED", maintenanceFailure, id)
                val phase = queue.snapshot().firstOrNull { it.id == id }?.phase
                if ((!validated && phase == QueuePhase.WAITING_PAPER) || phase == QueuePhase.QUEUED) {
                    queue.update(id, QueuePhase.ERROR, failure = maintenanceFailure)
                    queue.pauseForPrinter()
                    if (validated) {
                        // Keep the import manifest when re-arming the resumed job failed.
                        maintenanceFailure = "QUEUE_PERSIST_FAILED"
                        queue.persistenceFailed(id)
                    } else if (sources[id]?.let { manualFile(it).isFile && it.sourceDigest != null } != true)
                        cleanup(id)
                    runCatching { persist() }
                }
            }
        } finally {
            synchronized(this) {
                if (leased) {
                    if (fileLeases.release(id)) cleanup(id)
                    else if (!validated && queue.snapshot().any { it.id == id && it.failure == "RESUME_SOURCE_INVALID" }) {
                        sources[id]?.let { work ->
                            if (!retainManualRecovery(id, work)) cleanup(id)
                        }
                    }
                }
            }
            finishMaintenance()
        }
    }
    @Synchronized fun maintenanceStartFailed() {
        maintenanceFailure = "SERVICE_START_FAILED"
        maintenanceLog("REJECTED", maintenanceFailure)
        finishMaintenance()
    }
    @Synchronized private fun finishMaintenance() {
        releaseMaintenance()
        try {
            persist()
        } catch (_: Exception) {
            queue.pauseForPrinter()
            maintenanceFailure = "QUEUE_PERSIST_FAILED"
            runCatching { CaptPrinterStateStore.requireClear(app, "QUEUE_PERSIST_FAILED") }
            main.post { listeners.forEach { it() } }
        }
    }
    @Synchronized private fun cancelled(id: Long) = queue.snapshot().firstOrNull { it.id == id }?.let { it.cancelRequested || it.phase.terminal } ?: true
    @Synchronized private fun preparation(id: Long, prepared: Int, total: Int): QueueRecord {
        val record = queue.preparation(id, prepared, total)
        persistCheckpoint(id)
        return record
    }
    @Synchronized private fun estimate(id: Long, preparation: Long?, total: Long?): QueueRecord {
        val record = queue.estimate(id, preparation, total)
        main.post { listeners.forEach { it() } }
        return record
    }
    @Synchronized private fun nextSegment(id: Long, confirmed: Int, paperTurn: Boolean = false): QueueRecord {
        if (cancelled(id)) throw CancellationException()
        if (paperTurn) queue.pauseForPrinter()
        val record = if (queue.paused) queue.parkSegment(id, confirmed, paperTurn) else queue.nextSegment(id, confirmed)
        persistCheckpoint(id)
        if (record.phase == QueuePhase.QUEUED) main.post { runCatching {
            if (canNotifyPaused()) QueueEventNotifications.paused(app)
        } }
        return record
    }

    /** Drop only acknowledged batch files; release exactly their reserved bytes. */
    @Synchronized private fun discardBatch(id: Long, work: Work) {
        for (page in requireNotNull(work.prepared).keys) {
            val file = File(work.directory, "page-$page.bin")
            check(file.isFile) { "QUEUE_SPOOL_MISSING" }
            val size = file.length()
            check(file.delete()) { "QUEUE_SPOOL_DELETE_FAILED" }
            val remaining = allocations.getValue(id) - size
            check(remaining >= 0)
            allocations[id] = remaining
        }
        work.prepared = emptyMap()
    }

    @Synchronized private fun persistCheckpoint(id: Long) {
        try {
            persist()
        } catch (error: Exception) {
            queue.persistenceFailed(id)
            runCatching { persist() }
            main.post { listeners.forEach { it() } }
            throw IllegalStateException("QUEUE_PERSIST_FAILED", error)
        }
    }

    @Synchronized private fun change(id: Long, phase: QueuePhase, confirmed: Int? = null,
        usbStarted: Boolean? = null, failure: String? = null, paperObserved: Boolean = false) {
        val previous = queue.snapshot().single { it.id == id }.phase
        queue.update(id, phase, confirmed, usbStarted, failure)
        if (phase == QueuePhase.ERROR && failure in setOf("PRINTER_DISCONNECTED", "PRINTER_MULTIPLE", "USB_PERMISSION", "USB_BUSY", "USB_PROBE_BUSY", "USB_DEVICE_CHANGED", "PRINTER_CLEAR_REQUIRED",
            "PAPER_OUT", "PRINTER_STATUS", "CAPT_TRANSPORT_INVALID", "CAPT_STATUS_INVALID", "CAPT_COMMAND_REJECTED",
            "CAPT_WRITE_UNCERTAIN", "CAPT_RESERVE_REJECTED", "CAPT_INPUT_STATUS_TIMEOUT",
            "CAPT_STATUS_CONFLICT", "LOOKAHEAD_TIMEOUT", "QUEUE_PERSIST_FAILED"))
            queue.pauseForPrinter()
        persistCheckpoint(id)
        if (previous != phase) {
            val row = queue.snapshot().single { it.id == id }
            main.post { runCatching {
                QueueEventNotifications.completed(app,row)
                QueueEventNotifications.paper(app,row,paperObserved)
                if (phase == QueuePhase.TRANSMITTING) QueueEventNotifications.clearPaper(app)
            } }
        }
    }
    @Synchronized private fun cleanup(id: Long) {
        if (!fileLeases.requestDelete(id)) return
        if (unavailableSources.remove(id)) {
            val directory = File(root(), id.toString())
            if (!directory.deleteRecursively()) orphanBytes += allocations[id] ?: 0L
            allocations.remove(id)
        }
        sources.remove(id)?.let {
            runCatching { it.source?.close() }
            if (!it.directory.deleteRecursively())
                orphanBytes += it.directory.walkTopDown().filter { file -> file.isFile }.sumOf { file -> file.length() }
            allocations.remove(id)
        }
    }
    @Synchronized fun stopServiceJobs(directOnly: Boolean = false) {
        // Explicit cancellation is not an unexpected service failure.
        if (!directOnly) cancelVersion++ // Also invalidate in-flight system pipes and pending intake.
        queue.snapshot().filter { !it.phase.terminal &&
            (!directOnly || !it.isSystemPrint) }.forEach {
            queue.cancel(it.id)
            if (it.phase in setOf(QueuePhase.QUEUED, QueuePhase.WAITING_PAPER)) cleanup(it.id)
        }
        persist()
    }
    @Synchronized fun serviceFailure(directOnly: Boolean = false) {
        if (!directOnly) cancelVersion++
        queue.snapshot().filter { !it.phase.terminal &&
            (!directOnly || !it.isSystemPrint) }.forEach {
            if (it.phase in setOf(QueuePhase.PREPARING, QueuePhase.WAITING_PRINTER,
                    QueuePhase.TRANSMITTING, QueuePhase.WAITING_CONFIRMATION)) {
                // A worker still owns the file: request a bounded stop, not destructive cleanup.
                interrupted.add(it.id)
                queue.cancel(it.id)
            } else {
                val work = sources[it.id]
                queue.interruptIdle(it.id)
                if (work == null || !runCatching { retainManualRecovery(it.id, work) }.getOrDefault(false))
                    cleanup(it.id)
            }
        }
        queue.pauseForPrinter()
        runCatching { persist() }
    }
    @Synchronized private fun serviceInterrupted(id: Long) = id in interrupted
    @Synchronized fun localPlan(id: Long): JobSpecification? = sources[id]?.plan
    fun reportFile(id: Long) = File(app.noBackupFilesDir, "print-reports/$id.json")
    @Synchronized private fun take(): Pair<QueueRecord, Work>? {
        if (maintenanceBusy || waitingForWriter() || queue.paused || CaptPrinterStateStore.requiresClear(app)) return null
        // Continuing one paper wait or a manual suffix does not approve any
        // other restored device binding. Keep later work available for review.
        val head = queue.candidate()
        if (head != null && sources[head.id]?.deviceKey == "") {
            queue.pauseForPrinter()
            persist()
            return null
        }
        val record = queue.next() ?: return null
        val work = sources[record.id] ?: error("No owned document source")
        // A maintenance warning still matters for its own continuation. Keep
        // warnings through recovery and reset only at a new independent job.
        if (!record.usbStarted && record.confirmed == 0 && record.recoveredFromId == null &&
            !queue.singleApproval()) reportWarning = false
        fileLeases.acquire(record.id)
        try {
            persist() // Durable PREPARING before work starts.
            return record to work
        } catch (error: Throwable) {
            fileLeases.release(record.id)
            queue.update(record.id, QueuePhase.ERROR, failure = "QUEUE_PERSIST_FAILED")
            queue.pauseForPrinter()
            if (!runCatching { retainManualRecovery(record.id, work) }.getOrDefault(true)) cleanup(record.id)
            main.post { listeners.forEach { it() } }
            return null
        }
    }

    /** Called only from the shared serial PrintQueueWorker. */
    fun drain(progress: (QueueRecord) -> Unit) {
        while (true) {
            val (record, work) = take() ?: break
            val id = record.id
            var usb = false
            var result: CaptTestPrintResult? = null
            var failure: String? = null
            var attemptStage = "PREPARATION_PREFLIGHT"
            val preparationTotal = work.plan.outputPageOrder.distinct().size
            var preparedPages = maxOf(record.preparedPages,
                DocumentContinuation.preparedCount(work.plan, record.confirmed, work.prepared?.keys ?: emptySet()))
            var segmentBase = record.confirmed
            var segmentSheets = 0
            var completedSegments = 0
            var previousSegmentPrintBytes = 0L
            var attemptUsbStarted = false
            val connection = QueueConnectionGuard(work.deviceKey, work.attachmentEpoch)
            fun currentDevice(): String = connection.observe(CaptPrinterMaintenance.deviceKey(app), UsbAttachmentEpoch.current())
            val startedAt = android.os.SystemClock.elapsedRealtime()
            var rasterStartedAt: Long? = null
            var rasterElapsedMillis: Long? = null
            var validationElapsedMillis: Long? = null
            var usbStartedAt: Long? = null
            var priorUsbMillis = 0L
            val eta = QueueEta()
            val tileRows = com.cryonum.captusbprint.document.RasterMemoryPolicy.pdfRows(lowMemoryMode(), Runtime.getRuntime().maxMemory())
            var lookahead: java.util.concurrent.FutureTask<Map<Int, Pair<Int, Long>>>? = null
            var lookaheadThread: Thread? = null
            var lookaheadStop: java.util.concurrent.atomic.AtomicBoolean? = null
            var lookaheadPromotedPages = 0
            var writerExit: java.util.concurrent.CompletableFuture<Unit>? = null
            var deferredExit: java.util.concurrent.CompletableFuture<Unit>? = null
            val speculativeDir = File(work.directory, "lookahead")
            fun preparePage(page: Int, file: File, stop: () -> Boolean): StoredCaptPage =
                StoredCaptPage.write(file, produce = { accept ->
                    val source = requireNotNull(work.source)
                    if (work.plan.pagesPerSheet > 1) source.forEachNUpBand(work.plan.sourceGroup(page),
                        work.plan.pagesPerSheet, stop, accept, pdfTileRows = tileRows, tonerSaver = work.plan.tonerSaver, contrastPercent = work.plan.contrastPercent, margins = work.plan.margins)
                    else source.forEachPrintBand(page, work.plan.orientationForPage(page),
                        work.plan.contentRotationDegrees, stop, accept,
                        preservePdfLayout = work.plan.layout != DocumentLayout.APP_FIT,
                        pdfTileRows = tileRows, scalePercent = work.plan.scalePercent, tonerSaver = work.plan.tonerSaver, contrastPercent = work.plan.contrastPercent, margins = work.plan.margins)
                }, encode = { pixels, stride, lines, last -> HiscoaNative.encodeBand(pixels, stride, lines, last) },
                    cancelled = stop, reserve = { synchronized(this) { reserve(id, it) } })
            fun reconcileSpool() {
                val bytes = work.directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                synchronized(this) { allocations[id] = bytes }
            }
            fun startLookahead(base: Int) {
                if (!work.staged || work.source == null || base >= record.sheets ||
                    base == work.plan.paperTurnAt || isPaused()) return
                val pages = DocumentContinuation.segment(work.plan, base, true, work.batchLimit).distinct()
                if (!canPrefetch(pages.size)) return
                check(lookahead == null)
                if (!speculativeDir.deleteRecursively() || !speculativeDir.mkdir()) return
                val stop = java.util.concurrent.atomic.AtomicBoolean(false)
                val task = java.util.concurrent.FutureTask<Map<Int, Pair<Int, Long>>> {
                    val results = linkedMapOf<Int, Pair<Int, Long>>()
                    val guard = { stop.get() || cancelled(id) || prefetchStopped() }
                    for (page in pages) {
                        if (guard()) throw CancellationException()
                        val start = android.os.SystemClock.elapsedRealtime()
                        val cached = preparePage(page, File(speculativeDir, "page-$page.bin"), guard)
                        results[page] = cached.compressedBytes to (android.os.SystemClock.elapsedRealtime() - start)
                    }
                    results
                }
                val exited = java.util.concurrent.CompletableFuture<Unit>()
                writerExit = exited
                val thread = Thread({
                    try { task.run() } finally { exited.complete(Unit) }
                }, "CAPT-PDF-lookahead")
                lookahead = task; lookaheadThread = thread; lookaheadStop = stop
                thread.start()
            }
            // Never abandon a writer: the queue lease covers both threads.
            // Promote only after the previous reservation was fully acknowledged.
            fun finishLookahead(promote: Boolean) {
                val task = lookahead ?: return
                val thread = requireNotNull(lookaheadThread)
                fun stopWriter() {
                    lookaheadStop?.set(true)
                    thread.interrupt()
                }
                if (!promote) stopWriter()
                if (!waitForWriter(thread, if (promote) 15_000 else 2_000,
                        stopping = { promote && (cancelled(id) || prefetchStopped()) },
                        onStop = ::stopWriter)) {
                    stopWriter()
                    deferredExit = requireNotNull(writerExit)
                    lookahead = null
                    synchronized(this) {
                        stalledWriters.add(id)
                        queue.pauseForPrinter()
                        main.post { listeners.forEach { it() } }
                    }
                    throw IllegalStateException("LOOKAHEAD_TIMEOUT")
                }
                val moved = mutableListOf<File>()
                try {
                    if (promote && !cancelled(id) && !isPaused()) {
                        val pages = runCatching { task.get() }.getOrNull()
                        if (pages != null) {
                            val promoted = linkedMapOf<Int, StoredCaptPage>()
                            try {
                                for ((page, info) in pages) {
                                    val target = File(work.directory, "page-$page.bin")
                                    check(!target.exists() && File(speculativeDir, target.name).renameTo(target))
                                    moved.add(target)
                                    promoted[page] = StoredCaptPage.open(target, info.first)
                                }
                                work.prepared = promoted
                                pages.values.forEach { eta.raster(it.second) }
                                lookaheadPromotedPages += promoted.size
                            } catch (_: Exception) {
                                moved.forEach { check(it.delete()) { "QUEUE_SPOOL_DELETE_FAILED" } }
                                work.prepared = emptyMap()
                            }
                        }
                    }
                } finally {
                    lookahead = null; lookaheadThread = null; lookaheadStop = null
                    check(speculativeDir.deleteRecursively()) { "QUEUE_SPOOL_DELETE_FAILED" }
                    reconcileSpool()
                }
            }
            var rasterLeft = 0
            var etaPreparation: Long? = null
            var etaTotal: Long? = null
            var measuredBatchOverheadMillis = 0L
            val budget = DocumentContinuation.RasterBudget(work.plan, work.staged, work.batchLimit, segmentBase)
            fun updateEta(confirmed: Int) {
                val nextPage = work.plan.outputPageOrder.getOrNull(confirmed)
                synchronized(this) {
                    queue.position(id, nextPage?.plus(1), nextPage?.let { work.plan.copyForSheet(confirmed) })
                }
                val estimates = eta.estimate(rasterLeft, record.sheets - confirmed, DocumentContinuation.batchesRemaining(
                    work.plan, confirmed, work.staged, work.batchLimit))
                etaPreparation = estimates.first
                etaTotal = estimates.second
                progress(estimate(id, etaPreparation, etaTotal))
            }
            var readOnlyPreflight: Map<String, Any?>? = null
            val reportSession = UsbAttachmentEpoch.session()
            val attemptId = java.util.UUID.randomUUID().toString()
            fun report(phase: String) = diagnosticCopy(::warnReport) {
                val data = linkedMapOf<String, Any?>(
                    "schemaVersion" to 2, "jobId" to id, "phase" to phase,
                    "attemptId" to attemptId, "usbSession" to reportSession,
                    "appVersion" to BuildConfig.VERSION_NAME, "versionCode" to BuildConfig.VERSION_CODE,
                    "sourceRevision" to BuildConfig.SOURCE_REVISION, "generatedAtMillis" to System.currentTimeMillis(),
                    "phoneModel" to Build.MODEL, "apiLevel" to Build.VERSION.SDK_INT,
                    "osBuild" to Build.DISPLAY, "abis" to Build.SUPPORTED_ABIS.toList(),
                    "pageSize" to Os.sysconf(android.system.OsConstants._SC_PAGESIZE),
                    "format" to record.format, "sourcePageNumbers" to work.plan.pageIndices.map { it + 1 },
                    "copies" to work.plan.copies, "requestedSheets" to work.plan.outputPageOrder.size,
                    "outputOffset" to work.plan.outputOffset, "collated" to work.plan.collated,
            "manualDuplex" to work.plan.manualDuplex, "pagesPerSheet" to work.plan.pagesPerSheet, "scalePercent" to work.plan.scalePercent, "tonerSaver" to work.plan.tonerSaver, "contrastPercent" to work.plan.contrastPercent, "margins" to work.plan.margins?.millimeters(),
                    "manualRecoveryFromJobId" to (record.recoveredFromId ?: work.recoveredFrom),
                    "reprintOfJobId" to record.reprintOfId,
                    "outputPageNumbers" to work.plan.outputPageOrder.map { it + 1 },
                    "outputSourceGroups" to work.plan.outputPageOrder.map { key -> work.plan.sourceGroup(key).map { it + 1 } },
                    "segmentSourcePages" to work.plan.outputPageOrder.drop(segmentBase).take(segmentSheets).map { it + 1 },
                    "segmentCopies" to (segmentBase until segmentBase + segmentSheets).map { work.plan.copyForSheet(it) },
                    "orientation" to work.plan.orientation.name, "rotation" to work.plan.contentRotationDegrees,
                    "pageOrientations" to work.plan.pageOrientations.mapKeys { it.key.toString() }.mapValues { it.value.name },
                    "paper" to "A4", "printerVidPid" to "04A9:2676", "automaticRetry" to false,
                    "documentLayout" to work.plan.layout.name, "systemPrint" to work.systemMetadata,
                    "confirmedBeforeAttempt" to record.confirmed, "manualContinuation" to (record.confirmed > 0),
                    "failureClass" to failure, "attemptStage" to attemptStage,
                    "preparedPages" to preparedPages, "preparationTotal" to preparationTotal,
                    "preparationEtaSeconds" to etaPreparation, "totalEtaSeconds" to etaTotal,
                    "elapsedMillis" to (android.os.SystemClock.elapsedRealtime() - startedAt),
                    "rasterElapsedMillis" to ((rasterElapsedMillis ?: 0L) +
                        (rasterStartedAt?.let { android.os.SystemClock.elapsedRealtime() - it } ?: 0L)),
                    "validationElapsedMillis" to validationElapsedMillis,
                    "measuredBatchOverheadMillis" to measuredBatchOverheadMillis,
                    "usbElapsedMillis" to (priorUsbMillis +
                        (usbStartedAt?.let { android.os.SystemClock.elapsedRealtime() - it } ?: 0L)),
                    "readOnlyPreflight" to readOnlyPreflight,
                    "usbAttemptStarted" to (attemptUsbStarted || phase == "USB_ATTEMPT_STARTED"),
                    "stagedPdf" to work.staged,
                    "batchSheetLimit" to if (work.staged) work.batchLimit else record.sheets,
                    "segmentBase" to segmentBase, "segmentSheets" to segmentSheets,
                    "completedSegmentsThisAttempt" to completedSegments,
                    "lookaheadPromotedPages" to lookaheadPromotedPages, "pdfTileRows" to tileRows,
                    "previousSegmentPrintBytes" to previousSegmentPrintBytes,
                    "result" to result?.let { mapOf(
                        "outcome" to it.outcome, "stage" to it.stage, "sentPrintDataBytes" to it.sentPrintDataBytes,
                        "printerConfirmedPages" to it.printerConfirmedPages, "lastStatusFrameHex" to it.lastStatusFrameHex,
                        "protocolDiagnostics" to it.protocolDiagnostics, "trace" to it.trace, "failureCode" to it.failureCode) })
                val directory = File(app.noBackupFilesDir, "print-reports").apply { mkdirs() }
                atomicWrite(reportFile(id), data)
                atomicWrite(FirstPdfPrintAttempt.reportFile(app), data)
                directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(24)?.forEach { it.delete() }
            }
            try {
                // A restored published job has only a private manifest until the user resumes.
                // Reopen after verifying the immutable source; discard no live spool here.
                if (work.source == null && (work.staged || work.prepared == null)) {
                    attemptStage = "VERIFYING_RESTORED_SOURCE"
                    check(sourceDigest(work) { cancelled(id) } == work.sourceDigest) { "RESUME_SOURCE_INVALID" }
                    val file = File(work.directory, "source.bin")
                    if (record.format in setOf("JPEG", "PNG")) {
                        val image = DocumentInspector.openCopiedSession(app, file) { cancelled(id) }
                        check(image.overview.format.name == record.format) { "RESUME_SOURCE_INVALID" }
                        image.validatePlan(work.plan)
                        work.source = image
                    } else {
                        val overview = DocumentInspector.inspectPdf(file, file.length())
                        check(work.plan.pageIndices.all { it in 0 until overview.pageCount })
                        work.source = DocumentSession(file, overview)
                    }
                }
                while (true) {
                    val order = DocumentContinuation.segment(work.plan, segmentBase, work.staged, work.batchLimit)
                    segmentSheets = order.size
                    rasterLeft = budget.tasks(segmentBase, work.prepared?.keys ?: emptySet())
                    preparedPages = maxOf(preparedPages, budget.prepared(segmentBase,
                        work.prepared?.keys ?: emptySet()))
                    readOnlyPreflight = null
                    attemptStage = "PREPARATION_PREFLIGHT"
                    report("PREPARING")
                    progress(preparation(id, preparedPages, preparationTotal))
                    updateEta(segmentBase)
                    if (cancelled(id)) throw CancellationException()
                    // A read-only readiness probe prevents expensive rendering for a
                    // disconnected, paper-out, busy or non-responsive printer.
                    check(!CaptPrinterStateStore.requiresClear(app)) { "PRINTER_CLEAR_REQUIRED" }
                    val admissionStart = android.os.SystemClock.elapsedRealtime()
                    // A scan started before intake may still be releasing its descriptor.
                    // No new auxiliary lease can start while this queue record is live.
                    while (CaptUsbOwnership.isAuxiliary()) {
                        if (cancelled(id)) throw CancellationException()
                        check(android.os.SystemClock.elapsedRealtime() - admissionStart < 15_000L) { "USB_PROBE_BUSY" }
                        Thread.sleep(25)
                    }
                    val preflightDevice = currentDevice()
                    attemptStage = "CAPT_READ_ONLY_PREFLIGHT"
                    report("PREPARING")
                    CaptPrinterMaintenance.checkReady(app, preflightDevice, { readOnlyPreflight = it }) { cancelled(id) }
                    report("PREPARING")
                    currentDevice()
                    var batchOverhead = android.os.SystemClock.elapsedRealtime() - admissionStart
                    attemptStage = "RASTERIZING_AND_COMPRESSING"
                    val cache = HashMap(work.prepared ?: emptyMap())
                    val requiredPages = order.distinct()
                    // Minimum legal spool size; the actual strip-by-strip reservation
                    // remains authoritative for incompressible documents.
                    check(QueueStorageEstimate(0, requiredPages.count { it !in cache }, availableSpoolBytes()).fitsMinimum) {
                        "QUEUE_STORAGE_LIMIT"
                    }
                    rasterStartedAt = android.os.SystemClock.elapsedRealtime()
                    for (page in requiredPages) {
                        if (cancelled(id)) throw CancellationException()
                        currentDevice()
                        if (cache.containsKey(page)) continue
                        val pageStarted = android.os.SystemClock.elapsedRealtime()
                        cache[page] = preparePage(page, File(work.directory, "page-$page.bin")) { cancelled(id) }
                        preparedPages = maxOf(preparedPages,
                            budget.prepared(segmentBase, cache.keys))
                        eta.raster(android.os.SystemClock.elapsedRealtime() - pageStarted)
                        rasterLeft--
                        progress(preparation(id, preparedPages, preparationTotal))
                        updateEta(segmentBase)
                        report("PREPARING")
                    }
                    rasterElapsedMillis = (rasterElapsedMillis ?: 0L) +
                        android.os.SystemClock.elapsedRealtime() - requireNotNull(rasterStartedAt)
                    rasterStartedAt = null
                    work.prepared = cache
                    // Account for actual files rather than accumulate old reservations
                    // from rewritten spool pages or small durable manifests.
                    val actualSpoolBytes = work.directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    synchronized(this) {
                        allocations[id] = actualSpoolBytes
                    }
                    attemptStage = "VALIDATING_SPOOL"
                    report("PREPARING")
                    val validationStartedAt = android.os.SystemClock.elapsedRealtime()
                    cache.values.forEach { it.validate { cancelled(id) } }
                    val validationDuration = android.os.SystemClock.elapsedRealtime() - validationStartedAt
                    validationElapsedMillis = (validationElapsedMillis ?: 0L) + validationDuration
                    batchOverhead += validationDuration
                    attemptStage = "PERSISTING_SPOOL"
                    writeWork(work, segmentBase, false) // Invalidate any resume intent before USB.
                    if (cancelled(id)) throw CancellationException()
                    attemptStage = "WAITING_PRINTER"
                    change(id, QueuePhase.WAITING_PRINTER)
                    progress(snapshot().first { it.id == id })
                    val deviceKey = currentDevice()
                    // Queue history and the invalidated resume manifest are mandatory before USB.
                    change(id, QueuePhase.TRANSMITTING, usbStarted = true)
                    report("USB_ATTEMPT_STARTED")
                    usb = true
                    attemptUsbStarted = true
                    usbStartedAt = android.os.SystemClock.elapsedRealtime()
                    attemptStage = "CAPT_PRINTING"
                    startLookahead(segmentBase + segmentSheets)
                    var sheetStarted = android.os.SystemClock.elapsedRealtime()
                    result = CaptDocumentPrintEngine.run(app, deviceKey,
                        order.map { cache.getValue(it) }, { cancelled(id) },
                        beforeOpen = { currentDevice() },
                        onSheetPhase = { sheet ->
                            val phase = when (sheet) {
                                com.cryonum.captusbprint.usb.CaptSheetPhase.TRANSMITTING -> QueuePhase.TRANSMITTING
                                com.cryonum.captusbprint.usb.CaptSheetPhase.WAITING_CONFIRMATION -> QueuePhase.WAITING_CONFIRMATION
                            }
                            if (snapshot().first { it.id == id }.phase != phase) change(id, phase)
                            attemptStage = phase.name
                            progress(snapshot().first { it.id == id })
                        }, checkpoint = { observed ->
                            val count = DocumentContinuation.totalConfirmed(segmentBase, observed.printerConfirmedPages,
                                segmentBase + segmentSheets)
                            result = observed.copy(printerConfirmedPages = count)
                            val now = android.os.SystemClock.elapsedRealtime()
                            eta.printed(now - sheetStarted)
                            sheetStarted = now
                            change(id, QueuePhase.WAITING_CONFIRMATION, count)
                            diagnosticCopy(::warnReport) { QueueSessionJournal.record(app,id,segmentBase,segmentSheets,observed) }
                            updateEta(count)
                            report("USB_ATTEMPT_STARTED")
                        })
                    val local = requireNotNull(result)
                    val confirmed = DocumentContinuation.totalConfirmed(segmentBase, local.printerConfirmedPages,
                        segmentBase + segmentSheets)
                    result = local.copy(printerConfirmedPages = confirmed)
                    if (local.outcome == "printer_counter_confirmed") {
                        // Only the acknowledged END and RELEASE of a fully confirmed
                        // batch admit another fresh CAPT reservation. Never replay a batch.
                        check(confirmed == segmentBase + segmentSheets &&
                            local.protocolDiagnostics["endAcknowledged"] == true &&
                            local.protocolDiagnostics["releaseAcknowledged"] == true &&
                            !CaptPrinterStateStore.requiresClear(app)) { "BATCH_RELEASE_NOT_VERIFIED" }
                        usb = false
                        priorUsbMillis += android.os.SystemClock.elapsedRealtime() - requireNotNull(usbStartedAt)
                        usbStartedAt = null
                        completedSegments++
                        // The tail after the last confirmed sheet includes END/RELEASE.
                        batchOverhead += (android.os.SystemClock.elapsedRealtime() - sheetStarted).coerceAtLeast(0)
                        measuredBatchOverheadMillis += batchOverhead
                        eta.batchOverhead(batchOverhead)
                        if (confirmed < record.sheets) {
                            diagnosticCopy(::warnReport) { QueueSessionJournal.record(app,id,segmentBase,segmentSheets,local) }
                            report("SEGMENT_CONFIRMED")
                            if (cancelled(id)) throw CancellationException()
                            discardBatch(id, work)
                            finishLookahead(promote = true)
                            previousSegmentPrintBytes += local.sentPrintDataBytes
                            // Persist the next phase while keeping this job the sole owner.
                            val next = nextSegment(id, confirmed, work.plan.paperTurnAt == confirmed)
                            segmentBase = confirmed
                            result = null
                            if (next.phase == QueuePhase.QUEUED) break
                            continue
                        }
                    }
                    val final = when {
                        serviceInterrupted(id) && local.outcome != "printer_counter_confirmed" ->
                            if (local.outcome == "unknown_after_print_command") QueuePhase.OUTCOME_UNKNOWN else QueuePhase.ERROR
                        else -> when (local.outcome) {
                        "printer_counter_confirmed" -> QueuePhase.COUNTER_CONFIRMED
                        "cancelled" -> QueuePhase.CANCELLED
                        "rejected_before_page" -> QueuePhase.ERROR
                        "waiting_for_paper" -> QueuePhase.WAITING_PAPER
                        "failed_before_print_commands" -> if (cancelled(id)) QueuePhase.CANCELLED else QueuePhase.ERROR
                        else -> QueuePhase.OUTCOME_UNKNOWN
                        }
                    }
                    val connectionError = if (local.outcome == "failed_before_print_commands")
                        runCatching { currentDevice() }.exceptionOrNull() else null
                    failure = when {
                        serviceInterrupted(id) && final != QueuePhase.COUNTER_CONFIRMED -> "SERVICE_INTERRUPTED"
                        final in setOf(QueuePhase.COUNTER_CONFIRMED, QueuePhase.CANCELLED) -> null
                        connectionError != null -> connectionError.message
                            ?.takeIf { it in setOf("PRINTER_DISCONNECTED", "PRINTER_MULTIPLE", "USB_PERMISSION", "USB_DEVICE_CHANGED") }
                            ?: "PRINTER_DISCONNECTED"
                        local.failureCode != null -> local.failureCode
                        local.trace.any { it.contains("not connected") } -> "PRINTER_DISCONNECTED"
                        local.trace.any { it.contains("not granted") } -> "USB_PERMISSION"
                        local.trace.any { it.contains("in use") } -> "USB_BUSY"
                        local.trace.any { it.contains("GetBasicStatus=0x") } -> "PRINTER_STATUS"
                        else -> "PRINTER_ERROR"
                    }
                    finishLookahead(promote = false)
                    if (final == QueuePhase.WAITING_PAPER) {
                        check(confirmed < record.sheets)
                        if (work.staged) work.sourceDigest = sourceDigest(work) { cancelled(id) }
                        writeWork(work, confirmed, true)
                    }
                    etaPreparation = null; etaTotal = null
                    val paperObserved = (local.protocolDiagnostics["events"] as? List<*>)?.any { entry ->
                        val event = entry as? Map<*,*>
                        event?.get("event") == "PAPER_OUT_OBSERVED" ||
                            (event?.get("event") == "PRINT_STOPPED" && event["primaryFailureCode"] == "PAPER_OUT")
                    } == true
                    change(id, final, confirmed, failure = failure, paperObserved = paperObserved)
                    diagnosticCopy(::warnReport) { QueueSessionJournal.record(app,id,segmentBase,segmentSheets,local) }
                    report(final.name)
                    break
                }
            } catch (error: Throwable) {
                failure = error.message?.takeIf { it.matches(Regex("[A-Z_]{1,64}")) } ?: error.javaClass.simpleName
                val paperBeforeUsb = !usb && attemptStage == "CAPT_READ_ONLY_PREFLIGHT" &&
                    failure == "PAPER_OUT" && !cancelled(id)
                if (paperBeforeUsb && record.format in setOf("JPEG", "PNG")) {
                    // The live job can still continue if the optional restart metadata
                    // cannot be saved. A cold start then fails closed in restore().
                    runCatching {
                        writeManualManifest(id, work) { cancelled(id) }
                        reconcileSpool()
                    }
                }
                val phase = if (usb) QueuePhase.OUTCOME_UNKNOWN
                            else if (paperBeforeUsb) QueuePhase.WAITING_PAPER
                            else if (serviceInterrupted(id)) QueuePhase.ERROR
                            else if (error is CancellationException) QueuePhase.CANCELLED else QueuePhase.ERROR
                if (paperBeforeUsb) failure = PAPER_PREFLIGHT
                if (serviceInterrupted(id)) failure = "SERVICE_INTERRUPTED"
                etaPreparation = null; etaTotal = null
                synchronized(this) {
                    if (paperBeforeUsb && cancelled(id)) {
                        runCatching { change(id, QueuePhase.CANCELLED) }
                    } else if (queue.snapshot().any { it.id == id && !it.phase.terminal })
                        runCatching { change(id, phase, result?.printerConfirmedPages, failure = failure) }
                }
                report(snapshot().firstOrNull { it.id == id }?.phase?.name ?: phase.name)
            } finally {
                runCatching { finishLookahead(promote = false) }
                // A timed-out writer completes this handoff only after leaving the file producer.
                // Neither Future.cancel() nor a thread interrupt proves that a native write stopped.
                fun releaseFiles() = synchronized(this) {
                    if (stalledWriters.remove(id)) {
                        speculativeDir.deleteRecursively()
                        reconcileSpool()
                        main.post { listeners.forEach { it() } }
                    }
                    val deletionRequested = fileLeases.release(id)
                    val phase = queue.snapshot().firstOrNull { it.id == id }?.phase
                    if (deletionRequested) cleanup(id)
                    else if (phase !in setOf(QueuePhase.WAITING_PAPER, QueuePhase.QUEUED)) {
                        val retained = runCatching {
                            retainCompletedPdf(id, work) || retainManualRecovery(id, work)
                        }.getOrDefault(false)
                        if (!retained && queue.snapshot().none { it.id == id && it.historyRetained }) cleanup(id)
                    }
                    interrupted.remove(id)
                }
                val exit = deferredExit
                if (exit == null) releaseFiles()
                else exit.thenRun { PrintQueueWorker.execute { releaseFiles() } }
            }
        }
    }
}
