package com.cryonum.captusbprint

import android.content.Context
import android.content.ContextWrapper
import com.cryonum.captusbprint.printservice.SystemPrintDiagnostics
import com.cryonum.captusbprint.queue.QueueReportBundle
import com.cryonum.captusbprint.queue.QueueRecord
import com.cryonum.captusbprint.queue.QueuePhase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Uses the real Android JSON parser, AtomicFile and filesystem. No live documents or commands. */
internal object SupportReportSmoke {
    private fun verifyCurrentAttempt() {
        val entry = JSONObject().put("sourceRevision", BuildConfig.SOURCE_REVISION)
            .put("versionCode", BuildConfig.VERSION_CODE).put("jobId", 42L)
            .put("stage", "JOB_BLOCKED").put("errorCode", "QUEUE_PAUSED")
        val attempts = JSONArray().put(entry)
        val job = QueueRecord(42L, "SYSTEM_PDF", 1, QueuePhase.COUNTER_CONFIRMED, confirmed = 1)
        val complete = checkNotNull(QueueReportBundle.currentEntry(attempts, listOf(job), false))
        check(complete.getString("outcomeStage") == "COUNTER_CONFIRMED" && complete.isNull("outcomeError"))
        entry.put("stage", "REJECTED")
        val cancelled = job.copy(phase = QueuePhase.CANCELLED, confirmed = 0)
        val rejected = checkNotNull(QueueReportBundle.currentEntry(attempts, listOf(cancelled), true))
        check(rejected.getString("outcomeStage") == "REJECTED" && rejected.getString("outcomeError") == "QUEUE_PAUSED")
        entry.put("origin", "DIRECT_BATCH").put("stage", "QUEUED")
            .put("events", JSONArray().put(JSONObject().put("jobId", 43L)))
        val failed = job.copy(id = 43L, phase = QueuePhase.ERROR, confirmed = 0, failure = "USB_TIMEOUT")
        val batch = checkNotNull(QueueReportBundle.currentEntry(attempts, listOf(job, failed), false))
        check(batch.getLong("outcomeJobId") == 43L && batch.getString("outcomeError") == "USB_TIMEOUT")
        entry.put("versionCode", -1)
        check(QueueReportBundle.currentEntry(attempts, listOf(job), false) == null)
    }

    fun verify(context: Context) {
        verifyCurrentAttempt()
        val root = File(context.cacheDir, "support-smoke-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val fixture = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir() = File(root, "no-backup").apply { mkdirs() }
            override fun getFilesDir() = File(root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        }
        try {
            val secret = "PRIVATE_SENTINEL"
            val old = JSONObject().put("phase", "COUNTER_CONFIRMED")
                .put("generatedAtMillis", 1L).put("appVersion", "0.0").put("sourceRevision", "fixture")
                .put("documentName", "$secret.pdf").put("sourceUri", "content://$secret")
                .put("nested", JSONObject().put("serialNumber", secret).put("sourceSha256", secret))
            FirstPdfPrintAttempt.reportFile(fixture).writeText(old.toString())
            File(fixture.filesDir, "capt-diagnostic-latest.json")
                .writeText(JSONObject().put("scan", JSONObject().put("deviceKey", secret)
                    .put("reportText", "/storage/emulated/0/$secret.pdf")).toString())
            val sessionId = UUID.randomUUID().toString()
            val sessions = File(fixture.noBackupFilesDir, "capt-session-journal").apply { check(mkdirs()) }
            File(sessions, "42-$sessionId.json").writeText(JSONObject().put("jobId", 42L)
                .put("sessionId", sessionId).put("payload", secret).toString())
            for (role in listOf("main", "office")) {
                File(fixture.noBackupFilesDir, "capt-crash-$role.json").writeText(JSONObject()
                    .put("role", role).put("exceptionMessage", secret).toString())
            }
            SystemPrintDiagnostics.record(fixture, "REQUEST_REJECTED", error = "UNSUPPORTED_PAPER")
            val system = SystemPrintDiagnostics.file(fixture)
            val systemBefore = system.readBytes()
            val previous = PrintAttempts.begin(fixture, "TEST_ONE_PAGE")
            val current = PrintAttempts.begin(fixture, "DIRECT_DOCUMENT")
            PrintAttempts.record(fixture, current, "REJECTED", "QUEUE_PAUSED")
            PrintAttempts.record(fixture, previous, "PRINTER_COUNTER_CONFIRMED", sessionId = sessionId)
            val before = PrintAttempts.snapshot(fixture).toString()
            repeat(25) {
                val bundle = QueueReportBundle.capture(fixture)
                try {
                    check(bundle.file.length() in 1..QueueReportBundle.MAX_BUNDLE_BYTES)
                    val text = bundle.file.readText()
                    check(!text.contains(secret) && !text.contains("MANUAL_SNAPSHOT"))
                    val json = JSONObject(text)
                    check(json.getString("reportType") == "application_diagnostics")
                    check(json.getBoolean("snapshotOnly") && !json.getBoolean("documentDataIncluded"))
                    val history = json.getJSONObject("attemptJournal").getJSONArray("attempts")
                    check(history.getJSONObject(0).getString("reportRole") == "ARCHIVE")
                    check(history.getJSONObject(1).getString("reportRole") == "CURRENT")
                    val latest = json.getJSONObject("currentAttempt")
                    check(latest.getString("attemptId") == current && latest.isNull("jobId"))
                    check(latest.getString("outcomeStage") == "REJECTED")
                    check(latest.getString("outcomeError") == "QUEUE_PAUSED")
                    val archive = json.getJSONObject("latestPdfPrint")
                    check(archive.getString("reportRole") == "ARCHIVE" && archive.getLong("generatedAtMillis") == 1L)
                    check(json.getJSONArray("sessions").getJSONObject(0).getString("sessionId") == sessionId)
                    check(json.getJSONArray("crashes").length() == 2)
                    val events = json.getJSONObject("systemPrint").getJSONArray("events")
                    check(events.length() == 1 && events.getJSONObject(0).getString("errorCode") == "UNSUPPORTED_PAPER")
                    check(systemBefore.contentEquals(system.readBytes()))
                    check(before == PrintAttempts.snapshot(fixture).toString())
                } finally { bundle.file.delete() }
            }
            val latest = FirstPdfPrintAttempt.reportFile(fixture)
            old.put("attemptId", current).put("generatedAtMillis", System.currentTimeMillis())
                .put("appVersion", BuildConfig.VERSION_NAME).put("sourceRevision", BuildConfig.SOURCE_REVISION)
                .put("phase", "REJECTED")
            latest.writeText(old.toString())
            val unknown = JSONObject(QueueReportBundle.create(fixture).readText()).getJSONObject("latestPdfPrint")
            check(unknown.getString("reportRole") == "ARCHIVE")
            check(unknown.getJSONArray("relation").toString().contains("CONNECTION_UNKNOWN"))
            val attachment = com.cryonum.captusbprint.usb.UsbAttachmentEpoch.session()
            old.put("usbSession", attachment)
            // Same source revision and display version, different Android build.
            old.put("versionCode", BuildConfig.VERSION_CODE - 1)
            latest.writeText(old.toString())
            val previousBuild = JSONObject(QueueReportBundle.create(fixture).readText()).getJSONObject("latestPdfPrint")
            check(previousBuild.getString("reportRole") == "ARCHIVE" &&
                previousBuild.getJSONArray("relation").toString().contains("OTHER_BUILD"))
            old.put("versionCode", BuildConfig.VERSION_CODE)
            latest.writeText(old.toString())
            val service = com.cryonum.captusbprint.usb.CaptPrinterMaintenance.file(fixture)
            service.writeText(JSONObject().put("action", "GLOBAL_CLEAR").put("cleared", true)
                .put("generatedAtMillis", 1L).put("usbSession", "old").put("appVersion", "prior")
                .put("sourceRevision", "fixture").toString())
            val linked = QueueReportBundle.create(fixture)
            check(JSONObject(linked.readText()).getJSONObject("latestPdfPrint").getString("reportRole") == "CURRENT")
            val overview = JSONObject(linked.readText()).getJSONObject("operationSummary")
            val previousService = overview.getJSONObject("maintenance")
            check(previousService.getString("reportRole") == "ARCHIVE")
            val reasons = previousService.getJSONArray("relation").toString()
            for (cause in listOf("BEFORE_INCIDENT", "OTHER_BUILD", "OTHER_CONNECTION")) check(cause in reasons)
            service.writeText(JSONObject().put("action", "GLOBAL_CLEAR").put("cleared", false)
                .put("generatedAtMillis", System.currentTimeMillis()).put("usbSession", attachment)
                .put("appVersion", BuildConfig.VERSION_NAME).put("sourceRevision", BuildConfig.SOURCE_REVISION)
                .put("failureClass", "CAPT_COMMAND_REJECTED").toString())
            val rejected = JSONObject(QueueReportBundle.create(fixture).readText())
                .getJSONObject("operationSummary").getJSONObject("maintenance")
            check(rejected.getString("reportRole") == "CURRENT" &&
                rejected.getString("failureClass") == "CAPT_COMMAND_REJECTED")
            for (bad in listOf("{}{}", "{\"data\":" + "[".repeat(40) + "]".repeat(40) + "}")) {
                latest.writeText(bad)
                val partial = JSONObject(QueueReportBundle.create(fixture).readText())
                check(partial.isNull("latestPdfPrint"))
                check(partial.getJSONObject("currentAttempt").getString("attemptId") == current)
                val omissions = partial.getJSONArray("omittedReports")
                check((0 until omissions.length()).any {
                    val entry = omissions.getJSONObject(it)
                    entry.getString("kind") == "latestPdfPrint" && entry.getString("reason") == "UNREADABLE_OR_INVALID"
                })
            }
        } finally { root.deleteRecursively() }
    }
}
