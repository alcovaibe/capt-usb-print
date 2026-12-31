package com.cryonum.captusbprint

import android.app.Activity
import android.app.Dialog
import android.annotation.SuppressLint
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.ScrollView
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

    @SuppressLint("ClickableViewAccessibility")
    private fun preview(activity: Activity, export: QueueReportBundle.Export) {
        val c = activity
        fun dp(value: Int) = CaptUi.dp(c, value)
        val dialog = Dialog(c)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val sheet = CaptUi.column(c)
        sheet.background = CaptUi.surface(c).apply {
            val r = dp(16).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        sheet.setPadding(dp(16), dp(12), dp(16), dp(16))
        val handle = View(c).apply {
            background = CaptUi.surface(c, R.color.ui_divider, 2)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            var y = 0f
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> y = e.rawY
                    MotionEvent.ACTION_UP -> if (e.rawY - y > dp(48)) dialog.cancel()
                }
                true
            }
        }
        sheet.addView(handle, LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        val title = CaptUi.title(c, R.string.support_report_title, false)
        title.addView(CaptUi.icon(c, R.drawable.ui_ic_close, R.string.rd_close) { dialog.cancel() })
        sheet.addView(title)
        val current = export.current
        val status = if (current == null) R.string.support_report_no_attempt else when (current.optString("outcomeStage")) {
            "OUTCOME_UNKNOWN", "UNKNOWN_AFTER_PRINT_COMMAND" -> R.string.support_report_uncertain
            "PRINTER_COUNTER_CONFIRMED", "COUNTER_CONFIRMED" -> R.string.support_report_confirmed
            "FAILED_BEFORE_PRINT_COMMANDS", "FAILED_BEFORE_PRINT" -> R.string.support_report_not_started
            "CANCELLED" -> R.string.support_report_cancelled
            "WAITING_FOR_PAPER", "WAITING_PAPER" -> R.string.support_report_paper
            else -> when {
                current.optString("outcomeError") == "CAPT_RESERVE_REJECTED" -> R.string.reserve_rejected
                current.optString("outcomeError") == "CAPT_WRITE_UNCERTAIN" -> R.string.write_uncertain
                current.optString("outcomeError") == "QUEUE_PAUSED" -> R.string.support_report_paused
                !current.isNull("outcomeError") || current.optString("outcomeStage") == "ERROR" ->
                    R.string.support_report_error
                else -> R.string.support_report_recorded
            }
        }
        if (current != null) {
            val instant = current.optLong("startedAtMillis")
            val date = if (android.text.format.DateUtils.isToday(instant)) c.getString(R.string.rd_today,
                android.text.format.DateFormat.getTimeFormat(c).format(Date(instant)))
                else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(instant))
            val source = when (current.optJSONObject("queueRecord")?.optString("format")
                ?: current.optString("origin")) {
                "PDF", "DIRECT_PDF", "PDF_TEST" -> R.string.rd_pdf
                "DIRECT_BATCH" -> R.string.rd_batch_docs
                "SYSTEM_PDF", "SYSTEM_PRINT" -> R.string.rd_from_android
                "TEST_ONE_PAGE", "TEST_TWO_PAGES" -> R.string.rd_test
                "DIRECT_DOCUMENT", "OFFICE_PRINT", "DOCUMENT_IMPORT", "OFFICE_PREPARATION" -> R.string.rd_doc
                else -> R.string.rd_attempt
            }
            sheet.addView(CaptUi.label(c, date + " · " + c.getString(source), bold = true))
        }
        if (current?.optString("reportRole") == "ARCHIVE")
            sheet.addView(CaptUi.label(c, c.getString(R.string.report_archived), tone = R.color.ui_warning, small = true))
        val error = status in setOf(R.string.support_report_error, R.string.support_report_uncertain,
            R.string.support_report_not_started)
        val paused = status == R.string.support_report_paused || status == R.string.support_report_paper
        val fill = when { error -> R.color.ui_danger; paused -> R.color.ui_amber; else -> R.color.ui_background }
        val badge = CaptUi.card(c, fill, fill)
        badge.addView(CaptUi.label(c, c.getString(status), when {
            error -> R.drawable.ui_ic_alert
            paused -> R.drawable.ui_ic_pause
            status == R.string.support_report_confirmed -> R.drawable.ui_ic_ok
            else -> R.drawable.ui_ic_checklist
        }, when { error -> R.color.ui_error; paused -> R.color.ui_warning; else -> R.color.ui_ink }))
        sheet.addView(badge, CaptUi.gap(c))
        CaptUi.fold(sheet, R.string.rd_includes,
            CaptUi.label(c, c.getString(R.string.rd_privacy), tone = R.color.ui_muted, small = true))
        sheet.addView(CaptUi.label(c, c.getString(R.string.rd_json,
            Formatter.formatFileSize(c, export.file.length())), R.drawable.ui_ic_file, R.color.ui_muted, small = true))
        if (export.omissions > 0) sheet.addView(CaptUi.label(c, c.getString(R.string.support_report_partial),
            R.drawable.ui_ic_alert, R.color.ui_warning, small = true))
        val share = CaptUi.action(c, R.string.support_report_send, true, R.drawable.ui_ic_share) {
            dialog.dismiss()
            send(activity, export.file)
        }
        sheet.addView(share, CaptUi.gap(c, 16))
        sheet.addView(CaptUi.action(c, android.R.string.cancel) { dialog.cancel() }.apply {
            CaptUi.button(this, flat = true)
            gravity = Gravity.CENTER
        }, CaptUi.gap(c))
        dialog.setOnCancelListener { export.file.delete() }
        dialog.setCanceledOnTouchOutside(true)
        dialog.setContentView(ScrollView(c).apply { addView(sheet) })
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            setDimAmount(.5f)
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setLayout(-1, -2)
        }
        val lifecycle = (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) dialog.cancel()
        }
        lifecycle?.addObserver(observer)
        dialog.setOnDismissListener { lifecycle?.removeObserver(observer) }
        dialog.show()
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
