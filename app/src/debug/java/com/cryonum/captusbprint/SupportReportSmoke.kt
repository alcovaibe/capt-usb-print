package com.cryonum.captusbprint

import android.content.Context
import android.content.ContextWrapper
import com.cryonum.captusbprint.printservice.SystemPrintDiagnostics
import com.cryonum.captusbprint.queue.QueueReportBundle
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Uses the real Android JSON parser, AtomicFile and filesystem. No live documents or commands. */
internal object SupportReportSmoke {
    fun verify(context: Context) {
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
        } finally { root.deleteRecursively() }
    }
}
