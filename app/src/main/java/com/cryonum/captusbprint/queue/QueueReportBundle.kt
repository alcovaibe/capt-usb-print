package com.cryonum.captusbprint.queue

import android.content.Context
import android.os.Build
import com.cryonum.captusbprint.BuildConfig
import com.cryonum.captusbprint.FirstPdfPrintAttempt
import com.cryonum.captusbprint.LocalCrashJournal
import com.cryonum.captusbprint.PrintAttempts
import com.cryonum.captusbprint.SupportReportJson
import com.cryonum.captusbprint.printservice.SystemPrintDiagnostics
import com.cryonum.captusbprint.usb.CaptPrinterMaintenance
import com.cryonum.captusbprint.usb.CaptPrinterStateStore
import com.cryonum.captusbprint.usb.UsbAttachmentEpoch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * One user-requested snapshot for all screens. Reads only diagnostics producers,
 * never the queue's persistence file, manifests, sources, print buffers or USB.
 * Parse and stream one bounded section at a time, keeping space for metadata.
 */
internal object QueueReportBundle {
    const val MAX_BUNDLE_BYTES = 28L * 1024 * 1024
    private const val MAX_PART_BYTES = 1024 * 1024
    private const val MAX_PARTS_BYTES = 26 * 1024 * 1024

    data class Export(val file: File, val current: JSONObject?, val omissions: Int)
    fun create(context: Context): File = capture(context).file

    private fun summary(record: QueueRecord) = JSONObject().apply {
        put("jobId", record.id); put("format", record.format); put("phase", record.phase.name)
        put("sheets", record.sheets); put("confirmed", record.confirmed)
        put("completedAtMillis", record.completedAtMillis ?: JSONObject.NULL)
        put("outcomeReviewed", record.outcomeReviewed)
        put("failureClass", record.failure ?: JSONObject.NULL)
        put("usbStarted", record.usbStarted); put("cancelRequested", record.cancelRequested)
        put("ready", record.ready); put("duplexAwaitingTurn", record.duplexAwaitingTurn)
        put("preparedPages", record.preparedPages); put("preparationTotal", record.preparationTotal)
        put("preparationEtaSeconds", record.preparationEtaSeconds ?: JSONObject.NULL)
        put("totalEtaSeconds", record.totalEtaSeconds ?: JSONObject.NULL)
        put("nextSourcePage", record.nextSourcePage ?: JSONObject.NULL)
        put("nextCopy", record.nextCopy ?: JSONObject.NULL)
    }

    /** A rejection can refer to an older job or to a cancelled hold. Its phase must not mask
     * the new refusal. After admission the live queue wins, even if an old block is on disk. */
    internal fun currentEntry(attempts: JSONArray, records: List<QueueRecord>, paused: Boolean): JSONObject? {
        val entry = attempts.optJSONObject(attempts.length() - 1) ?: return null
        if (entry.optString("sourceRevision") != BuildConfig.SOURCE_REVISION ||
            entry.optInt("versionCode") != BuildConfig.VERSION_CODE) return null
        val current = JSONObject(entry.toString())
        val stage = current.optString("stage")
        val jobId = current.optLong("jobId", -1L)
        val ids = mutableSetOf(jobId)
        if (current.optString("origin") == "DIRECT_BATCH") {
            val events = current.getJSONArray("events")
            for (i in 0 until events.length()) ids.add(events.getJSONObject(i).optLong("jobId", -1L))
        }
        val linked = records.filter { it.id in ids }
        current.put("queueRecord", linked.firstOrNull { it.id == jobId }?.let(::summary) ?: JSONObject.NULL)
        current.put("queueRecords", JSONArray(linked.map(::summary)))
        val selected = linked.minByOrNull { record -> when (record.phase) {
            QueuePhase.OUTCOME_UNKNOWN -> 0
            QueuePhase.ERROR -> 1
            QueuePhase.WAITING_PAPER -> 2
            QueuePhase.CANCELLED -> 3
            QueuePhase.COUNTER_CONFIRMED -> 5
            else -> 4
        } }
        val admissionResult = stage in setOf("REJECTED", "CANCELLED", "CANCEL_FAILED",
            "ACTIVATION_FAILED", "INTAKE_FAILED", "REQUEST_REJECTED", "DATA_UNAVAILABLE")
        val showAttempt = selected == null || admissionResult ||
            (selected.phase == QueuePhase.QUEUED && (stage == "JOB_BLOCKED" && paused ||
                stage == "QUEUED" && !current.isNull("errorCode")))
        current.put("outcomeJobId", if (showAttempt) JSONObject.NULL else selected?.id)
        current.put("outcomeStage", if (showAttempt) stage else selected?.phase?.name)
        val error = if (showAttempt) current.opt("errorCode") else selected?.failure
        current.put("outcomeError", error ?: JSONObject.NULL)
        return current
    }

    /** Legacy maintenance has its build only in the protocol context. Never infer a
     * connection from model, timestamps, USB paths or matching firmware alone. */
    internal fun describe(item: JSONObject, now: Long, incident: Long?, attachment: String,
                          revision: String = BuildConfig.SOURCE_REVISION,
                          version: String = BuildConfig.VERSION_NAME): JSONObject {
        val trace = item.optJSONObject("protocolDiagnostics")
            ?: item.optJSONObject("result")?.optJSONObject("protocolDiagnostics")
        val context = trace?.optJSONObject("context")
        fun value(key: String) = listOfNotNull(item, context).firstNotNullOfOrNull {
            it.optString(key, "").takeIf { text -> text.isNotBlank() && text != "null" }
        }
        val at = item.optLong("generatedAtMillis", item.optLong("startedAtMillis", -1L))
        val stamp = OperationHistory(at, value("sourceRevision").orEmpty(), value("appVersion").orEmpty(),
            value("usbSession"), value("versionCode")?.toIntOrNull())
        val reasons = stamp.relation(now, incident, revision, version, attachment, BuildConfig.VERSION_CODE)
        return JSONObject().apply {
            put("atMillis", at.takeIf { it > 0 } ?: JSONObject.NULL)
            put("appVersion", value("appVersion") ?: JSONObject.NULL)
            put("versionCode", stamp.code ?: JSONObject.NULL)
            put("sourceRevision", value("sourceRevision") ?: JSONObject.NULL)
            put("usbSession", stamp.attachment ?: JSONObject.NULL)
            put("attemptId", value("attemptId") ?: trace?.opt("sessionId") ?: JSONObject.NULL)
            put("jobId", item.opt("jobId") ?: JSONObject.NULL)
            put("stage", value("action") ?: value("phase") ?: value("outcomeStage") ?: value("stage") ?: JSONObject.NULL)
            put("failureClass", value("failureClass") ?: value("outcomeError") ?: JSONObject.NULL)
            put("cleared", item.opt("cleared") ?: JSONObject.NULL)
            put("paperReady", item.opt("paperReady") ?: JSONObject.NULL)
            put("relation", JSONArray(reasons))
            put("reportRole", if (reasons.isEmpty()) "CURRENT" else "ARCHIVE")
        }
    }

    fun capture(context: Context): Export {
        val journal = PrintAttempts.snapshot(context)
        val generatedAt = System.currentTimeMillis()
        val (records, paused, maintenance) = synchronized(PrintQueueRuntime) {
            Triple(PrintQueueRuntime.snapshot().asReversed(), PrintQueueRuntime.isPaused(),
                PrintQueueRuntime.maintenanceState())
        }
        val attachment = UsbAttachmentEpoch.session()
        val attempts = journal.getJSONArray("attempts")
        val current = currentEntry(attempts, records, paused)
        val currentIds = mutableSetOf<Long>()
        current?.getJSONArray("queueRecords")?.let { linked ->
            for (i in 0 until linked.length()) currentIds.add(linked.getJSONObject(i).getLong("jobId"))
        }
        // A request from a previous connection may still be the newest request.
        // Its position in the journal alone does not establish a current USB link.
        val request = current?.let { describe(it, generatedAt, null, attachment) }
        val requestRole = request?.getString("reportRole") ?: "ARCHIVE"
        current?.put("reportRole", requestRole)?.put("relation", request?.getJSONArray("relation"))
        // Only the detached export snapshot receives role labels. The local journal is read-only.
        for (i in 0 until attempts.length()) {
            val item = attempts.getJSONObject(i)
            val role = if (item.getString("attemptId") == current?.getString("attemptId")) requestRole else "ARCHIVE"
            item.put("reportRole", role)
            item.put("relation", describe(item, generatedAt, null, attachment).getJSONArray("relation"))
        }
        val omissions = JSONArray()
        var used = 0
        var incomplete = 0
        fun omit(kind: String, reason: String, id: Long? = null, ordinal: Int? = null): String? {
            if (reason != "NOT_AVAILABLE" && reason != "OTHER_BUILD") incomplete++
            omissions.put(JSONObject().put("kind", kind).put("jobId", id ?: JSONObject.NULL)
                .put("reason", reason).put("ordinal", ordinal ?: JSONObject.NULL))
            return null
        }
        if (journal.optBoolean("readFailed")) omit("attemptJournal", "READ_FAILED")
        if (journal.optBoolean("writeFailed")) omit("attemptJournal", "IN_MEMORY_ONLY")
        if (current == null) omit("currentAttempt", if (attempts.length() == 0) "NOT_AVAILABLE" else "OTHER_BUILD")
        else if (!current.isNull("jobId") && current.isNull("queueRecord")) {
            omit("currentQueueRecord", "NOT_AVAILABLE", current.getLong("jobId"))
        }
        val overview = JSONObject().put("usbSession", attachment)
            .put("queuePaused", paused).put("maintenanceState", maintenance)
            .put("reportWarning", PrintQueueRuntime.hasReportWarning())
            .put("inspectionRequired", JSONArray(records.filter { it.phase == QueuePhase.OUTCOME_UNKNOWN &&
                !it.outcomeReviewed }.map { it.id }))
        overview.put("request", request ?: JSONObject.NULL)
        val checkpoint = lastUsbCheckpoint(records, generatedAt)
        overview.put("lastUsbCheckpoint", checkpoint?.let(::summary) ?: JSONObject.NULL)
        var lastPrintTime = checkpoint?.completedAtMillis
        fun report(source: File, kind: String, id: Long? = null, limit: Int = MAX_PART_BYTES,
                   ordinal: Int? = null): String? {
            fun omitted(reason: String) = omit(kind, reason, id, ordinal)
            if (!source.isFile) return omitted("NOT_AVAILABLE")
            if (source.length() !in 1..limit.toLong()) return omitted("SIZE_LIMIT")
            return try {
                val item = SupportReportJson.read(source, limit)
                if (id != null && item.optLong("jobId", -1L) != id) return omitted("JOB_ID_MISMATCH")
                if (kind == "latestPdfPrint" || kind == "job") {
                    val linked = current != null && (
                        current.getString("attemptId") == item.optString("attemptId", "") ||
                            item.optLong("jobId", -1L) in currentIds &&
                            item.optLong("generatedAtMillis", -1L) >= current.getLong("startedAtMillis"))
                    val sameBuild = item.optString("sourceRevision") == BuildConfig.SOURCE_REVISION &&
                        item.optString("appVersion") == BuildConfig.VERSION_NAME
                    val details = describe(item, generatedAt, lastPrintTime, attachment)
                    val role = if (linked && sameBuild) details.getString("reportRole") else "ARCHIVE"
                    item.put("reportRole", role)
                    item.put("relation", details.getJSONArray("relation"))
                    if (kind == "latestPdfPrint") {
                        item.optLong("generatedAtMillis").takeIf { it in 1..generatedAt }?.let {
                            lastPrintTime = maxOf(lastPrintTime ?: 0L, it)
                        }
                        overview.put("print", details.put("reportRole", role))
                    }
                } else if (kind == "printerMaintenance") {
                    val details = describe(item, generatedAt, lastPrintTime, attachment)
                    item.put("reportRole", details.getString("reportRole"))
                    item.put("relation", details.getJSONArray("relation"))
                    overview.put("maintenance", details)
                }
                val json = item.toString()
                val size = json.toByteArray(Charsets.UTF_8).size
                if (used + size > MAX_PARTS_BYTES) omitted("BUNDLE_LIMIT")
                else { used += size; json }
            } catch (_: Exception) { omitted("UNREADABLE_OR_INVALID") }
        }
        val directory = File(context.cacheDir, "reports").apply { check(isDirectory || mkdirs()) }
        val destination = File.createTempFile("capt-support-", ".json", directory)
        try {
            destination.bufferedWriter(Charsets.UTF_8).use { writer ->
                val summaries = JSONArray()
                records.forEach { summaries.put(summary(it)) }
                val latest = report(FirstPdfPrintAttempt.reportFile(context), "latestPdfPrint")
                val service = report(CaptPrinterMaintenance.file(context), "printerMaintenance")
                val header = JSONObject().put("schemaVersion", 2).put("reportType", "application_diagnostics")
                    .put("reportId", UUID.randomUUID().toString())
                    .put("appVersion", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
                    .put("sourceRevision", BuildConfig.SOURCE_REVISION)
                    .put("apiLevel", Build.VERSION.SDK_INT).put("phoneModel", Build.MODEL)
                    .put("generatedAtMillis", generatedAt).put("automaticRetry", false)
                    .put("documentDataIncluded", false).put("snapshotOnly", true)
                    .put("operationSummary", overview)
                    .put("currentAttempt", current ?: JSONObject.NULL)
                    .put("queuePaused", paused).put("maintenanceState", maintenance)
                    .put("queue", summaries).toString()
                writer.write(header.dropLast(1))
                fun field(key: String, content: String?) {
                    writer.write(",\"$key\":"); writer.write(content ?: "null")
                }
                field("attemptJournal", journal.toString())
                field("systemPrint", report(SystemPrintDiagnostics.file(context), "systemPrint"))
                field("latestPdfPrint", latest)
                val latestId = latest?.let { JSONObject(it).optLong("jobId", -1L) }
                field("latestPdfPrintMatchesCurrentQueue", (latestId != null && records.any { it.id == latestId }).toString())
                field("usbDiagnostics", report(File(context.filesDir, "capt-diagnostic-latest.json"), "usbDiagnostics"))
                field("printerMaintenance", service)
                field("printerReservation", report(CaptPrinterStateStore.file(context), "printerReservation"))
                fun parts(name: String, files: List<File>, limit: Int) {
                    writer.write(",\"$name\":[")
                    var separator = ""
                    files.forEachIndexed { index, file ->
                        report(file, name, limit = limit, ordinal = index)?.let { json ->
                            writer.write(separator); writer.write(json); separator = ","
                        }
                    }
                    writer.write("]")
                }
                parts("crashes", LocalCrashJournal.files(context), 64 * 1024)
                parts("sessions", QueueSessionJournal.files(context), QueueSessionJournal.MAX_ENTRY_BYTES)
                writer.write(",\"jobs\":[")
                var separator = ""
                records.sortedByDescending { it.id in currentIds }.forEach { record ->
                    val source = PrintQueueRuntime.reportFile(record.id)
                    val existing = report(source, "job", record.id)
                    val json = existing ?: if (!source.exists() && !record.usbStarted && record.phase.terminal) {
                        summary(record).put("schemaVersion", 2).put("reportType", "queue_metadata_only")
                            .put("reportRole", if (record.id in currentIds) requestRole else "ARCHIVE")
                            .put("requestedSheets", record.sheets).put("automaticRetry", false)
                            .put("result", JSONObject.NULL).toString()
                    } else null
                    if (json != null) {
                        writer.write(separator); writer.write(json); separator = ","
                    }
                }
                writer.write("]")
                val changed = records != PrintQueueRuntime.snapshot().asReversed() ||
                    attachment != UsbAttachmentEpoch.session() || paused != PrintQueueRuntime.isPaused() || maintenance != PrintQueueRuntime.maintenanceState()
                field("queueChangedDuringExport", changed.toString())
                field("omittedReports", omissions.toString())
                writer.write("}\n")
            }
            check(destination.length() in 1..MAX_BUNDLE_BYTES)
            directory.listFiles()?.filter { it.name.startsWith("capt-support-") && it != destination }
                ?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() }
            return Export(destination, current, incomplete)
        } catch (error: Throwable) { destination.delete(); throw error }
    }
}

/** Bounded, private per-CAPT-print-session journal; checkpoints replace the
 * same UUID's entry, so earlier completed reservations survive later batches.
 * No document bytes, names, URI, source hash, or reusable USB state. */
internal object QueueSessionJournal {
    const val MAX_ENTRY_BYTES = 512 * 1024
    private const val MAX_ENTRIES = 32
    private fun directory(context: Context) = File(context.noBackupFilesDir,"capt-session-journal")
    private val filename = Regex("[0-9]+-[0-9a-fA-F-]{36}\\.json")
    @Synchronized fun files(context: Context): List<File> = directory(context).listFiles()
        ?.filter { it.isFile && filename.matches(it.name) }
        ?.sortedByDescending { it.lastModified() }?.take(MAX_ENTRIES) ?: emptyList()
    @Synchronized fun record(context: Context, jobId: Long, base: Int, sheets: Int,
        result: com.cryonum.captusbprint.usb.CaptTestPrintResult) {
        val trace = result.protocolDiagnostics
        val session = trace["sessionId"] as? String ?: return
        require(jobId > 0 && base >= 0 && sheets > 0)
        check(java.util.UUID.fromString(session).toString().equals(session,true))
        val data = com.cryonum.captusbprint.core.DiagnosticJson.stringify(mapOf(
            "schemaVersion" to 1, "jobId" to jobId, "sessionId" to session,
            "segmentBase" to base,"segmentSheets" to sheets,"outcome" to result.outcome,
            "failureClass" to result.failureCode,"confirmedInSession" to result.printerConfirmedPages,
            "updatedAtMillis" to System.currentTimeMillis(),"protocolDiagnostics" to trace))
            .toByteArray(Charsets.UTF_8)
        check(data.size in 1..MAX_ENTRY_BYTES)
        val dir = directory(context).apply { check(isDirectory || mkdirs()) }
        val atomic = android.util.AtomicFile(File(dir,"$jobId-$session.json"))
        val stream = atomic.startWrite()
        try { stream.write(data); atomic.finishWrite(stream) }
        catch (error: Throwable) { atomic.failWrite(stream); throw error }
        directory(context).listFiles()?.filter { it.isFile && filename.matches(it.name) }
            ?.sortedByDescending { it.lastModified() }?.drop(MAX_ENTRIES)?.forEach { android.util.AtomicFile(it).delete() }
    }
    @Synchronized fun remove(context: Context, jobId: Long) {
        files(context).filter { it.name.startsWith("$jobId-") }.forEach { android.util.AtomicFile(it).delete() }
    }
}
