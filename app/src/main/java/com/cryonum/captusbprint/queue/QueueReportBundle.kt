package com.cryonum.captusbprint.queue

import android.content.Context
import com.cryonum.captusbprint.BuildConfig
import com.cryonum.captusbprint.FirstPdfPrintAttempt
import com.cryonum.captusbprint.printservice.SystemPrintDiagnostics
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/** An explicit, immutable export of existing sanitized reports, never document/spool files.
 * Reads and validates one bounded report at a time; the full bundle is not held in RAM.
 */
internal object QueueReportBundle {
    private const val MAX_PART_BYTES = 1024 * 1024
    private const val MAX_PARTS_BYTES = 7 * 1024 * 1024
    const val MAX_BUNDLE_BYTES = 8L * 1024 * 1024

    const val MAX_ZIP_BYTES = 28L * 1024 * 1024

    /** Explicit export of sanitized reports only; no spool, provider URI or document data. */
    fun createZip(context: Context): File {
        val summary = create(context)
        val target = File.createTempFile("capt-queue-archive-", ".zip", summary.parentFile)
        try {
            java.util.zip.ZipOutputStream(target.outputStream().buffered()).use { zip ->
                var used = 0L
                val omitted = JSONArray()
                fun add(file: File, entry: String, limit: Long) {
                    val bytes = runCatching {
                        check(file.length() in 1..limit)
                        file.inputStream().buffered().use { input ->
                            val out = ByteArrayOutputStream()
                            val block = ByteArray(8192)
                            while (true) {
                                val n = input.read(block)
                                if (n < 0) break
                                check(out.size().toLong()+n <= limit)
                                out.write(block,0,n)
                            }
                            out.toByteArray()
                        }.also { JSONObject(String(it,Charsets.UTF_8)) }
                    }.getOrNull()
                    if (bytes == null || used + bytes.size > MAX_ZIP_BYTES - 64*1024) {
                        omitted.put(entry); return
                    }
                    zip.putNextEntry(java.util.zip.ZipEntry(entry))
                    zip.write(bytes); zip.closeEntry(); used += bytes.size
                }
                add(summary,"queue.json",MAX_BUNDLE_BYTES)
                QueueSessionJournal.files(context).forEach { file ->
                    add(file,"sessions/${file.name}",QueueSessionJournal.MAX_ENTRY_BYTES.toLong())
                }
                com.cryonum.captusbprint.LocalCrashJournal.files(context).forEach { file ->
                    add(file,"crashes/${file.name}",64L*1024)
                }
                val manifest = JSONObject().put("schemaVersion",1).put("omittedEntries",omitted)
                    .put("documentDataIncluded",false).toString().toByteArray(Charsets.UTF_8)
                zip.putNextEntry(java.util.zip.ZipEntry("archive-manifest.json"))
                zip.write(manifest); zip.closeEntry()
            }
            check(target.length() in 1..MAX_ZIP_BYTES)
            target.parentFile?.listFiles()?.filter { it.name.startsWith("capt-queue-archive-") && it != target }
                ?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() }
            return target
        } catch (error: Throwable) { target.delete(); throw error }
        finally { summary.delete() }
    }

    fun create(context: Context): File {
        val records = PrintQueueRuntime.snapshot().asReversed()
        val omissions = JSONArray()
        var used = 0
        fun report(source: File, kind: String, id: Long? = null): String? {
            fun omitted(reason: String): String? {
                omissions.put(JSONObject().put("kind", kind).put("jobId", id ?: JSONObject.NULL)
                    .put("reason", reason))
                return null
            }
            if (!source.isFile) return omitted("NOT_AVAILABLE")
            if (source.length() !in 1..MAX_PART_BYTES.toLong()) return omitted("SIZE_LIMIT")
            return try {
                // Do not use AtomicFile.openRead here: export must not rename a live writer's backup.
                val bytes = source.inputStream().buffered().use { input ->
                    val output = ByteArrayOutputStream()
                    val block = ByteArray(8192)
                    while (true) {
                        val count = input.read(block)
                        if (count < 0) break
                        check(output.size() + count <= MAX_PART_BYTES)
                        output.write(block, 0, count)
                    }
                    output.toByteArray()
                }
                val json = JSONObject(String(bytes, Charsets.UTF_8)).toString()
                val size = json.toByteArray(Charsets.UTF_8).size
                if (used + size > MAX_PARTS_BYTES) omitted("BUNDLE_LIMIT")
                else { used += size; json }
            } catch (_: Exception) { omitted("UNREADABLE_OR_INVALID") }
        }
        val directory = File(context.cacheDir, "reports").apply { mkdirs() }
        val destination = File.createTempFile("capt-queue-", ".json", directory)
        try {
            destination.bufferedWriter(Charsets.UTF_8).use { writer ->
                val summaries = JSONArray()
                records.forEach { r -> summaries.put(JSONObject().put("jobId", r.id)
                    .put("format", r.format).put("phase", r.phase.name).put("sheets", r.sheets)
                    .put("confirmed", r.confirmed).put("failureClass", r.failure ?: JSONObject.NULL)
                    .put("usbStarted", r.usbStarted).put("cancelRequested", r.cancelRequested)
                    .put("preparedPages", r.preparedPages).put("preparationTotal", r.preparationTotal)
                    .put("preparationEtaSeconds", r.preparationEtaSeconds ?: JSONObject.NULL)
                    .put("totalEtaSeconds", r.totalEtaSeconds ?: JSONObject.NULL)
                    .put("nextSourcePage", r.nextSourcePage ?: JSONObject.NULL)
                    .put("nextCopy", r.nextCopy ?: JSONObject.NULL)) }
                val header = JSONObject().put("schemaVersion", 1).put("reportType", "queue_bundle")
                    .put("appVersion", BuildConfig.VERSION_NAME).put("sourceRevision", BuildConfig.SOURCE_REVISION)
                    .put("generatedAtMillis", System.currentTimeMillis()).put("automaticRetry", false)
                    .put("queuePaused", PrintQueueRuntime.isPaused())
                    .put("maintenanceState", PrintQueueRuntime.maintenanceState())
                    .put("queue", summaries).toString()
                writer.write(header.dropLast(1))
                writer.write(",\"systemPrint\":")
                writer.write(report(SystemPrintDiagnostics.file(context), "systemPrint") ?: "null")
                writer.write(",\"latestPdfPrint\":")
                val latest = report(FirstPdfPrintAttempt.reportFile(context), "latestPdfPrint")
                writer.write(latest ?: "null")
                val latestId = latest?.let { JSONObject(it).optLong("jobId", -1L) }
                writer.write(",\"latestPdfPrintMatchesCurrentQueue\":")
                writer.write((latestId != null && records.any { it.id == latestId }).toString())
                writer.write(",\"usbDiagnostics\":")
                writer.write(report(File(context.filesDir, "capt-diagnostic-latest.json"), "usbDiagnostics") ?: "null")
                writer.write(",\"printerMaintenance\":")
                writer.write(report(com.cryonum.captusbprint.usb.CaptPrinterMaintenance.file(context), "printerMaintenance") ?: "null")
                writer.write(",\"printerReservation\":")
                writer.write(report(com.cryonum.captusbprint.usb.CaptPrinterStateStore.file(context), "printerReservation") ?: "null")
                writer.write(",\"jobs\":[")
                var separator = ""
                records.forEach { record ->
                    val source = PrintQueueRuntime.reportFile(record.id)
                    val existing = report(source, "job", record.id)
                    // A cancelled, never-started job has no protocol report by design. Export
                    // its known queue evidence without inventing a USB attempt or outcome.
                    val json = existing ?: if (!source.exists() && !record.usbStarted && record.phase.terminal) {
                        JSONObject().put("schemaVersion", 2).put("reportType", "queue_metadata_only")
                            .put("jobId", record.id).put("phase", record.phase.name)
                            .put("format", record.format).put("requestedSheets", record.sheets)
                            .put("confirmed", record.confirmed).put("usbStarted", false)
                            .put("automaticRetry", false)
                            .put("failureClass", record.failure ?: JSONObject.NULL)
                            .put("result", JSONObject.NULL).toString()
                    } else null
                    if (json != null) {
                        writer.write(separator); writer.write(json); separator = ","
                    }
                }
                writer.write("],\"omittedReports\":")
                writer.write(omissions.toString()); writer.write("}\n")
            }
            check(destination.length() in 1..MAX_BUNDLE_BYTES)
            directory.listFiles()?.filter { it.name.startsWith("capt-queue-") && it != destination }
                ?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() }
            return destination
        } catch (error: Throwable) { destination.delete(); throw error }
    }
}

/** Bounded, private per-CAPT-print-session journal; checkpoints replace the
 * same UUID's entry, so earlier completed reservations survive later batches.
 * No document bytes, names, URI, source hash, or reusable USB state. */
internal object QueueSessionJournal {
    const val MAX_ENTRY_BYTES = 512 * 1024
    private const val MAX_ENTRIES = 32
    private fun directory(context: Context) = File(context.noBackupFilesDir,"capt-session-journal").apply { mkdirs() }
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
        val atomic = android.util.AtomicFile(File(directory(context),"$jobId-$session.json"))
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
