package com.cryonum.captusbprint

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.text.format.Formatter
import android.widget.Toast
import androidx.core.content.FileProvider
import com.cryonum.captusbprint.queue.QueueReportBundle
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** The sole outbound report path. A tap prepares a local snapshot, never a printer command. */
internal object SupportReportExport {
    private val worker = Executors.newSingleThreadExecutor()
    private val exporting = AtomicBoolean()

    fun share(activity: Activity) {
        if (!exporting.compareAndSet(false, true)) return
        val app = activity.applicationContext
        Toast.makeText(activity, R.string.support_report_preparing, Toast.LENGTH_SHORT).show()
        worker.execute {
            val result = runCatching { QueueReportBundle.capture(app) }
            activity.runOnUiThread {
                exporting.set(false)
                if (activity.isDestroyed || activity.isFinishing || !activity.hasWindowFocus()) {
                    result.getOrNull()?.file?.delete()
                    return@runOnUiThread
                }
                result.fold({ preview(activity, it) }, { failed(activity) })
            }
        }
    }

    private fun preview(activity: Activity, export: QueueReportBundle.Export) {
        val current = export.current
        val summary = if (current == null) activity.getString(R.string.support_report_no_attempt) else {
            val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
                .format(Date(current.optLong("startedAtMillis")))
            val status = when (current.optString("outcomeStage")) {
                "OUTCOME_UNKNOWN", "UNKNOWN_AFTER_PRINT_COMMAND" -> R.string.support_report_uncertain
                "PRINTER_COUNTER_CONFIRMED", "COUNTER_CONFIRMED" -> R.string.support_report_confirmed
                "FAILED_BEFORE_PRINT_COMMANDS", "FAILED_BEFORE_PRINT" -> R.string.support_report_not_started
                "CANCELLED" -> R.string.support_report_cancelled
                "WAITING_FOR_PAPER", "WAITING_PAPER" -> R.string.support_report_paper
                else -> when {
                    current.optString("outcomeError") == "QUEUE_PAUSED" -> R.string.support_report_paused
                    !current.isNull("outcomeError") || current.optString("outcomeStage") == "ERROR" ->
                        R.string.support_report_error
                    else -> R.string.support_report_recorded
                }
            }
            activity.getString(R.string.support_report_last, date, activity.getString(status))
        }
        val text = summary + "\n\n" + activity.getString(R.string.support_report_description,
            Formatter.formatFileSize(activity, export.file.length())) +
            if (export.omissions > 0) "\n\n" + activity.getString(R.string.support_report_partial) else ""
        AlertDialog.Builder(activity).setTitle(R.string.support_report_title).setMessage(text)
            .setNegativeButton(android.R.string.cancel) { _, _ -> export.file.delete() }
            .setOnCancelListener { export.file.delete() }
            .setPositiveButton(R.string.support_report_send) { _, _ -> send(activity, export.file) }
            .show()
    }

    private fun send(activity: Activity, file: File) {
        runCatching {
            check(file.length() in 1..QueueReportBundle.MAX_BUNDLE_BYTES)
            val uri = FileProvider.getUriForFile(activity, "${BuildConfig.APPLICATION_ID}.reportprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newUri(activity.contentResolver, file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(intent, activity.getString(R.string.support_report_send)))
        }.onFailure { failed(activity) }
    }

    private fun failed(activity: Activity) {
        Toast.makeText(activity, R.string.document_share_failed, Toast.LENGTH_LONG).show()
    }
}
