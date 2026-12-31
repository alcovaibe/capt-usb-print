package com.cryonum.captusbprint.queue

import android.content.Context
import android.os.Build
import com.cryonum.captusbprint.BuildConfig
import com.cryonum.captusbprint.FirstPdfPrintAttempt
import com.cryonum.captusbprint.LocalCrashJournal
import com.cryonum.captusbprint.PrintAttempts
import com.cryonum.captusbprint.printservice.SystemPrintDiagnostics
import com.cryonum.captusbprint.usb.CaptPrinterMaintenance
import com.cryonum.captusbprint.usb.CaptPrinterStateStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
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

    /** Restrict legacy reports to non-content telemetry even when older writers had extra fields. */
    private val privateFields = setOf("documentname", "documenttitle", "filename", "file", "uri",
        "sourceuri", "contenturi", "path", "filepath", "devicepath", "devicekey", "serial",
        "serialnumber", "serialno", "deviceid", "androidid", "url", "downloadid", "sha256", "sourcesha256",
        "compressedsha256", "sourcedigest", "documenthash", "payload", "raster", "exceptionmessage",
        "sourcefile", "sourcepath", "documentpath", "documenturi", "sheetnames", "account", "email")
    private val sensitiveText = Regex("""(?i)(?:://|/(?:sdcard|storage|mnt|data|dev/bus/usb)/|@)""")
    private fun sanitize(value: Any?, depth: Int = 0): Any {
        check(depth <= 32)
        when (value) {
            is JSONObject -> {
                for (key in value.keys().asSequence().toList()) {
                    if (key.lowercase().replace("_", "") in privateFields || sensitiveText.containsMatchIn(key)) {
                        value.remove(key)
                    } else value.put(key, sanitize(value.get(key), depth + 1))
                }
            }
            is JSONArray -> {
                for (i in 0 until value.length()) value.put(i, sanitize(value.get(i), depth + 1))
            }
            is String -> if (sensitiveText.containsMatchIn(value)) return "[REDACTED]"
        }
        return value ?: JSONObject.NULL
    }

    private fun summary(record: QueueRecord) = JSONObject().apply {
        put("jobId", record.id); put("format", record.format); put("phase", record.phase.name)
        put("sheets", record.sheets); put("confirmed", record.confirmed)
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

    fun capture(context: Context): Export {
        val journal = PrintAttempts.snapshot(context)
        sanitize(journal)
        val generatedAt = System.currentTimeMillis()
        val (records, paused, maintenance) = synchronized(PrintQueueRuntime) {
            Triple(PrintQueueRuntime.snapshot().asReversed(), PrintQueueRuntime.isPaused(),
                PrintQueueRuntime.maintenanceState())
        }
        val attempts = journal.getJSONArray("attempts")
        val current = currentEntry(attempts, records, paused)
        val currentJob = current?.optLong("jobId", -1L) ?: -1L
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
        fun report(source: File, kind: String, id: Long? = null, limit: Int = MAX_PART_BYTES,
                   ordinal: Int? = null): String? {
            fun omitted(reason: String) = omit(kind, reason, id, ordinal)
            if (!source.isFile) return omitted("NOT_AVAILABLE")
            if (source.length() !in 1..limit.toLong()) return omitted("SIZE_LIMIT")
            return try {
                // AtomicFile.openRead could rename an active writer's backup. Export is read-only.
                val bytes = source.inputStream().buffered().use { input ->
                    val output = ByteArrayOutputStream()
                    val block = ByteArray(8192)
                    while (true) {
                        val count = input.read(block)
                        if (count < 0) break
                        check(output.size() + count <= limit)
                        output.write(block, 0, count)
                    }
                    output.toByteArray()
                }
                val item = JSONObject(String(bytes, Charsets.UTF_8))
                if (id != null && item.optLong("jobId", -1L) != id) return omitted("JOB_ID_MISMATCH")
                sanitize(item)
                if (kind == "latestPdfPrint") {
                    val linked = current != null && (
                        current.getString("attemptId") == item.optString("attemptId", "") ||
                            currentJob > 0 && currentJob == item.optLong("jobId", -1L) &&
                            records.any { it.id == currentJob } &&
                            item.optLong("generatedAtMillis", -1L) >= current.getLong("startedAtMillis"))
                    val sameBuild = item.optString("sourceRevision") == BuildConfig.SOURCE_REVISION &&
                        item.optString("appVersion") == BuildConfig.VERSION_NAME
                    item.put("reportRole", if (linked && sameBuild) "CURRENT" else "ARCHIVE")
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
                val header = JSONObject().put("schemaVersion", 2).put("reportType", "application_diagnostics")
                    .put("reportId", UUID.randomUUID().toString())
                    .put("appVersion", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
                    .put("sourceRevision", BuildConfig.SOURCE_REVISION)
                    .put("apiLevel", Build.VERSION.SDK_INT).put("phoneModel", Build.MODEL)
                    .put("generatedAtMillis", generatedAt).put("automaticRetry", false)
                    .put("documentDataIncluded", false).put("snapshotOnly", true)
                    .put("currentAttempt", current ?: JSONObject.NULL)
                    .put("queuePaused", paused).put("maintenanceState", maintenance)
                    .put("queue", summaries).toString()
                writer.write(header.dropLast(1))
                fun field(key: String, content: String?) {
                    writer.write(",\"$key\":"); writer.write(content ?: "null")
                }
                field("attemptJournal", journal.toString())
                field("systemPrint", report(SystemPrintDiagnostics.file(context), "systemPrint"))
                val latest = report(FirstPdfPrintAttempt.reportFile(context), "latestPdfPrint")
                field("latestPdfPrint", latest)
                val latestId = latest?.let { JSONObject(it).optLong("jobId", -1L) }
                field("latestPdfPrintMatchesCurrentQueue", (latestId != null && records.any { it.id == latestId }).toString())
                field("usbDiagnostics", report(File(context.filesDir, "capt-diagnostic-latest.json"), "usbDiagnostics"))
                field("printerMaintenance", report(CaptPrinterMaintenance.file(context), "printerMaintenance"))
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
                records.sortedByDescending { it.id == currentJob }.forEach { record ->
                    val source = PrintQueueRuntime.reportFile(record.id)
                    val existing = report(source, "job", record.id)
                    val json = existing ?: if (!source.exists() && !record.usbStarted && record.phase.terminal) {
                        summary(record).put("schemaVersion", 2).put("reportType", "queue_metadata_only")
                            .put("requestedSheets", record.sheets).put("automaticRetry", false)
                            .put("result", JSONObject.NULL).toString()
                    } else null
                    if (json != null) {
                        writer.write(separator); writer.write(json); separator = ","
                    }
                }
                writer.write("]")
                val changed = records != PrintQueueRuntime.snapshot().asReversed() ||
                    paused != PrintQueueRuntime.isPaused() || maintenance != PrintQueueRuntime.maintenanceState()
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
