package com.cryonum.captusbprint.queue

import androidx.activity.ComponentActivity
import android.app.AlertDialog
import android.os.Bundle
import android.content.Intent
import com.cryonum.captusbprint.SupportReportExport
import java.util.concurrent.Executors
import android.widget.*
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.cryonum.captusbprint.R
import com.cryonum.captusbprint.PrintAttempts
import com.cryonum.captusbprint.usb.UsbAttachmentEpoch
import com.cryonum.captusbprint.CaptUi
import com.cryonum.captusbprint.PageBack
import android.view.View
import com.cryonum.captusbprint.MainActivity
import com.cryonum.captusbprint.printservice.CanonUsbAvailability

class PrintQueueActivity : ComponentActivity() {
    private lateinit var jobs: LinearLayout
    private lateinit var scroll: ScrollView
    private val dialogs = mutableSetOf<AlertDialog>()
    private var options: PopupMenu? = null
    private var dialogEpoch = UsbAttachmentEpoch.current()

    private fun AlertDialog.Builder.showInQueue() = create().showInQueue()

    private fun AlertDialog.showInQueue(): AlertDialog {
        dialogs.add(this)
        setOnDismissListener { dialogs.remove(this) }
        show()
        return this
    }

    private fun closePrompts() {
        options?.dismiss()
        options = null
        dialogs.toList().forEach { it.dismiss() }
        dialogs.clear()
    }

    private val exportWorker = Executors.newSingleThreadExecutor()
    private var filter = QueueFilter.ALL
    private var search = ""
    private data class RowViews(val detail: TextView, val counter: TextView, val bar: ProgressBar)
    private val progressViews = HashMap<Long, RowViews>()
    private var rendered = emptyList<QueueRecord>()
    private var renderedState: Triple<String, Boolean, Boolean>? = null
    private var updatePosted = false
    private val progressUpdate = Runnable {
        updatePosted = false
        if (!isDestroyed && !isFinishing && !updateProgress()) render()
    }
    private val listener: () -> Unit = {
        if (dialogEpoch != UsbAttachmentEpoch.current()) {
            dialogEpoch = UsbAttachmentEpoch.current()
            closePrompts()
        }
        if (!isDestroyed && !isFinishing && !updatePosted) {
            updatePosted = true
            scroll.postOnAnimation(progressUpdate)
        }
    }

    /** Only structural changes rebuild the screen. A progress tick keeps the same
     * views, accessibility focus and scroll position. Never throttle the journal. */
    private fun updateProgress(): Boolean {
        val records = PrintQueueRuntime.snapshot()
        val state = Triple(PrintQueueRuntime.maintenanceState(), PrintQueueRuntime.isPaused(),
            CanonUsbAvailability.grantedDevice(this) != null)
        if (state != renderedState || records.size != rendered.size) return false
        val changed = records.indices.filter { records[it] != rendered[it] }
        // A terminal transition may have just released a recovery-file lease,
        // even if the second callback arrives with exactly the same record.
        if (changed.isEmpty()) return records.any { it.phase.isActivePrint() }
        if (changed.any { !progressOnly(rendered[it], records[it]) }) return false
        changed.forEach { index ->
            val record = records[index]
            progressViews[record.id]?.let { bindProgress(record, it) }
        }
        rendered = records
        return true
    }

    private fun bindProgress(record: QueueRecord, views: RowViews) {
        val title = when {
            record.duplexAwaitingTurn -> getString(R.string.rd_second)
            record.phase == QueuePhase.PREPARING && record.preparationTotal > 0 ->
                getString(R.string.queue_preparation_progress, record.preparedPages, record.preparationTotal)
            record.phase == QueuePhase.TRANSMITTING && record.confirmed < record.sheets ->
                getString(R.string.rd_transmit, record.confirmed + 1)
            record.phase == QueuePhase.COUNTER_CONFIRMED && record.completedAtMillis != null ->
                getString(R.string.rd_complete, java.text.DateFormat.getDateTimeInstance(3, 3)
                    .format(java.util.Date(record.completedAtMillis)))
            record.phase == QueuePhase.QUEUED -> resources.getQuantityString(R.plurals.rd_sheets,
                record.sheets, record.sheets) + " · " + getString(R.string.rd_waiting)
            else -> phase(record.phase)
        }
        views.detail.text = title + (if (record.phase == QueuePhase.ERROR)
            record.failure?.let { "\n" + failure(it) }.orEmpty() else "")
        views.counter.text = getString(if (record.manualDuplex) R.string.rd_duplex_confirmed
            else R.string.rd_confirmed, record.confirmed, record.sheets)
        views.counter.visibility = if (record.phase.isActivePrint() || record.confirmed > 0 &&
            record.phase != QueuePhase.COUNTER_CONFIRMED) View.VISIBLE else View.GONE
        views.bar.visibility = if (record.phase.isActivePrint()) View.VISIBLE else View.GONE
        views.bar.max = record.sheets
        views.bar.progress = record.confirmed
        views.bar.contentDescription = views.counter.text
    }
    private var dismissedIssue: Long? = null
    private var showTurnAfterInspection = false
    private lateinit var back: PageBack
    private var focusedId: Long? = null

    private fun returnToQueue() {
        dismissedIssue = focusedId
        showTurnAfterInspection = false
        render()
        scroll.scrollTo(0, 0)
    }

    private fun connection() {
        startActivity(Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_USB))
    }

    private fun reportLink() = Button(this).apply {
        setText(R.string.support_report_share)
        CaptUi.row(this, R.drawable.ui_ic_share)
        setOnClickListener { SupportReportExport.share(this@PrintQueueActivity) }
    }

    private fun confirmCancel(id: Long) {
        AlertDialog.Builder(this).setMessage(R.string.rd_cancel_hint)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.queue_cancel) { _, _ ->
                runCatching { PrintQueueRuntime.cancel(id) }.onFailure {
                    Toast.makeText(this, R.string.failure_preparation, Toast.LENGTH_LONG).show()
                }
            }.showInQueue()
    }

    private fun sideLabel(row: QueueRecord, index: Int): String {
        val label = getString(R.string.side_label, index + 1, row.sheets)
        val plan = PrintQueueRuntime.localPlan(row.id) ?: return label
        if (row.format !in setOf("PDF", "SYSTEM_PDF") || index !in plan.outputPageOrder.indices) return label
        val side = plan.plannedSide(index)
        return getString(R.string.side_pdf, label, side.pages.joinToString(", "), side.copy)
    }

    private fun stackHint(row: QueueRecord, index: Int): String? {
        val plan = PrintQueueRuntime.localPlan(row.id) ?: return null
        if (!plan.manualDuplex || index !in plan.outputPageOrder.indices) return null
        val side = plan.plannedSide(index)
        return getString(R.string.side_back, side.frontPage ?: return null, side.pages.single())
    }

    private fun confirmContinuation(row: QueueRecord, index: Int, message: String, start: (Boolean) -> Unit) {
        val epoch = UsbAttachmentEpoch.current()
        val hint = stackHint(row, index)
        val ready = CheckBox(this).apply { isSaveEnabled = false; setText(R.string.stack_ready) }
        val builder = AlertDialog.Builder(this).setMessage(listOfNotNull(message,
            sideLabel(row, index), hint, getString(R.string.one_job_only)).joinToString("\n\n"))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.queue_paper_continue_action) { _, _ ->
                if (epoch != UsbAttachmentEpoch.current() || isFinishing || isDestroyed)
                    Toast.makeText(this, R.string.queue_refresh_required, Toast.LENGTH_LONG).show()
                else if (hint == null || ready.isChecked) start(ready.isChecked)
            }
        if (hint != null) builder.setView(ready)
        val dialog = builder.showInQueue()
        if (hint != null) {
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            button.isEnabled = false
            ready.setOnCheckedChangeListener { _, checked -> button.isEnabled = checked }
        }
    }

    private fun showInterruption(record: QueueRecord) {
        val c = this
        val error = CaptUi.card(c, R.color.ui_danger, R.color.ui_error)
        error.addView(CaptUi.label(c, getString(if (record.failure == "PRINTER_DISCONNECTED")
            R.string.rd_broken else R.string.rd_unknown), R.drawable.ui_ic_alert, R.color.ui_error, bold = true))
        val next = record.confirmed + 1
        val boundaryKnown = record.failure !in setOf("PROCESS_INTERRUPTED", "SERVICE_INTERRUPTED", "QUEUE_PERSIST_FAILED")
        if (boundaryKnown && next <= record.sheets) error.addView(CaptUi.label(c,
            getString(R.string.rd_current_page) + "\n" + sideLabel(record, next - 1), small = true))
        if (record.failure == "CAPT_WRITE_UNCERTAIN") error.addView(CaptUi.label(c,
            getString(R.string.write_uncertain), small = true))
        jobs.addView(error, CaptUi.gap(c))
        val pages = CaptUi.card(c)
        pages.addView(CaptUi.label(c, getString(R.string.rd_check_print), bold = true))
        if (record.confirmed > 0) pages.addView(CaptUi.label(c,
            if (record.confirmed == 1) getString(R.string.rd_confirmed_first)
            else getString(R.string.rd_confirmed_range, record.confirmed), R.drawable.ui_ic_ok, R.color.ui_ok))
        if (!boundaryKnown && next < record.sheets) {
            pages.addView(CaptUi.label(c, getString(R.string.rd_uncertain_many, next, record.sheets),
                R.drawable.ui_ic_unknown, R.color.ui_warning))
        } else if (next <= record.sheets) {
            pages.addView(CaptUi.label(c, getString(R.string.rd_uncertain, sideLabel(record, next - 1)),
                R.drawable.ui_ic_unknown, R.color.ui_warning))
            pages.addView(CaptUi.label(c, getString(R.string.rd_check_output), tone = R.color.ui_muted, small = true))
            // The engine persists the previous counter before sending the next descriptor.
            if (next < record.sheets) pages.addView(CaptUi.label(c,
                if (next + 1 == record.sheets) getString(R.string.rd_remaining_one, record.sheets)
                else getString(R.string.rd_remaining, next + 1, record.sheets), R.drawable.ui_ic_clock))
        } else pages.addView(CaptUi.label(c, getString(R.string.rd_confirmed_all), R.drawable.ui_ic_unknown))
        jobs.addView(pages, CaptUi.gap(c, 16))
        if (PrintQueueRuntime.isPaused()) jobs.addView(CaptUi.card(c, R.color.ui_amber, R.color.ui_amber).apply {
            addView(CaptUi.label(c, getString(R.string.rd_no_retry), R.drawable.ui_ic_pause, R.color.ui_warning))
        }, CaptUi.gap(c))
        jobs.addView(CaptUi.action(c, R.string.rd_recheck, true, R.drawable.ui_ic_usb) { connection() }, CaptUi.gap(c, 16))
        jobs.addView(reportLink().apply { CaptUi.button(this, icon = R.drawable.ui_ic_share)
            gravity = android.view.Gravity.CENTER }, CaptUi.gap(c))
        jobs.addView(CaptUi.action(c, R.string.rd_open_queue) { returnToQueue() }.apply { CaptUi.row(this) })
        jobs.addView(CaptUi.action(c, R.string.rd_details) { showDetails(record.id) }.apply { CaptUi.row(this) })
    }

    private fun turnover(row: QueueRecord): CheckBox {
        val c = this
        val note = CaptUi.card(c, R.color.ui_amber, R.color.ui_amber)
        note.addView(CaptUi.label(c, getString(R.string.rd_pass), R.drawable.ui_ic_ok, R.color.ui_warning, bold = true))
        val count = row.sheets - row.confirmed
        val plan = PrintQueueRuntime.localPlan(row.id)
        val inProgress = plan != null && plan.outputOffset + row.confirmed > plan.pageIndices.size / 2
        note.addView(CaptUi.label(c, getString(if (inProgress) R.string.stack_remaining else R.string.rd_reload,
            resources.getQuantityString(R.plurals.rd_sheets, count, count)), bold = true))
        note.addView(CaptUi.label(c, getString(R.string.queue_duplex_turn), small = true))
        stackHint(row, row.confirmed)?.let { note.addView(CaptUi.label(c, it, bold = true)) }
        jobs.addView(note, CaptUi.gap(c))
        val scheme = CaptUi.card(c)
        scheme.addView(CaptUi.label(c, getString(R.string.rd_stack), bold = true))
        val stack = LinearLayout(c).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, CaptUi.dp(c, 12), 0, CaptUi.dp(c, 12))
        }
        for (index in 1..minOf(count, 2)) {
            val side = plan?.plannedSide(row.confirmed + index - 1)
            val front = side?.frontPage ?: continue
            stack.addView(CaptUi.label(c, getString(R.string.stack_pair, front, side.pages.single()), bold = true).apply {
                contentDescription = getString(R.string.side_back, front, side.pages.single())
                gravity = android.view.Gravity.CENTER
                textSize = 20f
                minimumHeight = CaptUi.dp(c, 94)
                background = CaptUi.surface(c, R.color.ui_background, 4).apply {
                    setStroke(CaptUi.dp(c, 1), getColor(R.color.ui_muted))
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (index > 1) marginStart = CaptUi.dp(c, 16)
            })
        }
        scheme.addView(stack)
        scheme.addView(CaptUi.label(c, getString(R.string.rd_stack_hint), small = true))
        jobs.addView(scheme, CaptUi.gap(c, 16))
        return CheckBox(c).apply {
            setText(if (inProgress) R.string.stack_ready else R.string.rd_reloaded)
            isSaveEnabled = false
            isChecked = false
            jobs.addView(this, CaptUi.gap(c))
        }
    }

    private fun jobTitle(row: QueueRecord): String = row.documentName ?: when (row.format) {
        "JPEG", "PNG" -> getString(R.string.rd_photo, row.format)
        "SYSTEM_PDF" -> getString(R.string.system_pdf_format)
        "PDF" -> getString(R.string.rd_pdf)
        else -> getString(R.string.rd_file, row.format)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        filter = QueueFilter.entries.getOrElse(savedInstanceState?.getInt("filter") ?: 0) { QueueFilter.ALL }
        search = savedInstanceState?.getString("search").orEmpty().take(160)
        CaptUi.systemBars(window, this)
        back = PageBack(this) { returnToQueue() }
        dismissedIssue = savedInstanceState?.getLong("dismissed")?.takeIf { it > 0 }
        PrintQueueRuntime.initialize(this)
        val inset = CaptUi.dp(this, 16)
        jobs = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(inset, 0, inset, inset) }
        scroll = ScrollView(this).apply { isFillViewport = true; addView(jobs) }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom); insets
        }
        setContentView(scroll)
        ViewCompat.requestApplyInsets(scroll)
        scroll.post { scroll.post { scroll.scrollTo(0, savedInstanceState?.getInt("scroll") ?: 0) } }
    }
    override fun onStart() {
        super.onStart()
        dialogEpoch = UsbAttachmentEpoch.current()
        PrintQueueRuntime.addListener(listener)
        render()
    }
    override fun onResume() { super.onResume(); render() }
    override fun onStop() {
        PrintQueueRuntime.removeListener(listener)
        closePrompts()
        scroll.removeCallbacks(progressUpdate)
        updatePosted = false
        super.onStop()
    }
    private fun render() {
        val priorScroll = scroll.scrollY
        val priorIssue = focusedId
        progressViews.clear()
        jobs.removeAllViews()
        scroll.post { if (!isDestroyed && !isFinishing) scroll.scrollTo(0, if (priorIssue != focusedId) 0 else priorScroll) }
        val records = PrintQueueRuntime.snapshot()
        val issue = records.lastOrNull { it.phase == QueuePhase.OUTCOME_UNKNOWN && !it.outcomeReviewed }
        val turnJob = records.firstOrNull { it.duplexAwaitingTurn && it.phase == QueuePhase.QUEUED }
        val focus = if (showTurnAfterInspection && issue?.id == dismissedIssue && issue != null && turnJob != null) turnJob
            else (issue ?: turnJob)?.takeIf { it.id != dismissedIssue }
        val turning = focus != null && focus.duplexAwaitingTurn && focus.phase == QueuePhase.QUEUED
        focusedId = focus?.id
        back.active(focus != null)
        val bar = CaptUi.title(this, when {
            turning -> R.string.rd_second
            focus != null -> R.string.rd_inspect
            else -> R.string.queue_title
        })
        jobs.addView(bar)
        if (focus != null) bar.getChildAt(0).setOnClickListener { returnToQueue() }
        if (focus?.phase == QueuePhase.OUTCOME_UNKNOWN) {
            renderedState = null
            showInterruption(focus)
            return
        }
        val actions = mutableListOf<Button>()
        bar.addView(CaptUi.icon(this, R.drawable.ui_ic_more, R.string.rd_more) {
            val menu = PopupMenu(this, bar.getChildAt(bar.childCount - 1))
            actions.filter { it.isEnabled }.forEach { button ->
                menu.menu.add(button.text).setOnMenuItemClickListener { button.performClick() }
            }
            options?.dismiss()
            options = menu
            menu.setOnDismissListener { if (options === it) options = null }
            menu.show()
        })
        actions.add(Button(this).apply {
            setText(R.string.queue_statistics)
            setOnClickListener {
                val stats = QueueHistoryStatistics.from(PrintQueueRuntime.snapshot())
                AlertDialog.Builder(this@PrintQueueActivity).setTitle(R.string.queue_statistics)
                    .setMessage(getString(R.string.queue_statistics_body,stats.jobs,stats.completed,stats.failed,
                        stats.cancelled,stats.uncertain,stats.live,stats.confirmedSides) +
                        "\n\n" + getString(R.string.queue_statistics_origin,
                            stats.jobs-stats.systemJobs,stats.confirmedSides-stats.systemConfirmedSides,
                            stats.systemJobs,stats.systemConfirmedSides,stats.reprintJobs,stats.uncertainConfirmedSides))
                    .setPositiveButton(android.R.string.ok,null).showInQueue()
            }
        })
        val preserved = PrintQueueRuntime.preservedUnknownBytes()
        if (preserved > 0) jobs.addView(TextView(this).apply {
            text = getString(R.string.queue_history_preserved, android.text.format.Formatter.formatFileSize(this@PrintQueueActivity, preserved))
        })
        val maintenance = PrintQueueRuntime.maintenanceState()
        val busy = PrintQueueRuntime.isMaintenanceBusy() || PrintQueueRuntime.waitingForWriter()
        val usbReady = CanonUsbAvailability.grantedDevice(this) != null
        rendered = records
        renderedState = Triple(maintenance, PrintQueueRuntime.isPaused(), usbReady)
        if (usbReady) jobs.addView(CaptUi.label(this, getString(R.string.rd_connected),
            R.drawable.ui_ic_dot, R.color.ui_ok, small = true))
        if (!turning && (issue != null || turnJob != null)) {
            jobs.addView(CaptUi.action(this, if (issue != null) R.string.rd_inspect else R.string.rd_second, true) {
                dismissedIssue = null
                render()
                scroll.scrollTo(0, 0)
            }, CaptUi.gap(this))
        }
        val maintenanceText = when (maintenance) {
            "BUSY" -> R.string.queue_clear_busy
            "WAITING_WRITER" -> R.string.writer_busy
            "CLEAR_REJECTED" -> R.string.clear_rejected
            "VERIFY_REJECTED" -> R.string.verify_rejected
            "WRITE_UNCERTAIN" -> R.string.write_uncertain
            "PAPER_OUT" -> R.string.rd_paper
            "CLEARED" -> R.string.verify_printer_ok
            "TEST_BUSY" -> R.string.queue_test_busy
            "QUEUE_PERSIST_FAILED" -> R.string.queue_failure_history_preserve
            "REQUIRED" -> R.string.queue_clear_required
            "TRANSPORT_INVALID" -> R.string.queue_transport_recovery
            "MANUAL_RECOVERY_FAILED" -> R.string.queue_manual_recovery_failed
            "PAPER_NOT_READY" -> R.string.queue_paper_not_ready
            else -> null
        }
        maintenanceText?.let { jobs.addView(TextView(this).apply { setText(it) }) }
        if (PrintQueueRuntime.hasReportWarning()) jobs.addView(CaptUi.label(this,
            getString(R.string.report_warning), tone = R.color.ui_warning, small = true))
        if (usbReady && !busy && records.none { it.phase.isActivePrint() }) {
            jobs.addView(CaptUi.action(this, R.string.verify_printer, maintenance !in setOf("", "CLEARED")) {
                AlertDialog.Builder(this).setMessage(R.string.verify_printer_detail)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.verify_printer) { _, _ ->
                        runCatching { PrintQueueService.clearPrinter(this, verifyOnly = true) }.onFailure {
                            Toast.makeText(this, R.string.queue_start_failed, Toast.LENGTH_LONG).show()
                        }
                    }.showInQueue()
            }, CaptUi.gap(this))
        }
        if (!usbReady) {
            jobs.addView(TextView(this).apply {
                setText(CanonUsbAvailability.reason(this@PrintQueueActivity))
            })
            jobs.addView(Button(this).apply {
                setText(R.string.queue_open_usb)
                CaptUi.button(this, primary = true, icon = R.drawable.ui_ic_usb)
                isEnabled = !busy
                setOnClickListener {
                    connection()
                }
            })
        }
        actions.add(Button(this).apply {
            setText(R.string.queue_clear_printer_only); isEnabled = !busy &&
                records.none { it.phase in setOf(QueuePhase.PREPARING, QueuePhase.WAITING_PRINTER,
                    QueuePhase.TRANSMITTING, QueuePhase.WAITING_CONFIRMATION) }
            setOnClickListener {
                if (CanonUsbAvailability.grantedDevice(this@PrintQueueActivity) == null) {
                    Toast.makeText(this@PrintQueueActivity,
                        CanonUsbAvailability.reason(this@PrintQueueActivity), Toast.LENGTH_LONG).show()
                    render()
                    return@setOnClickListener
                }
                AlertDialog.Builder(this@PrintQueueActivity).setMessage(R.string.queue_clear_printer_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.queue_clear_printer_only) { _, _ ->
                        runCatching { PrintQueueService.clearPrinter(this@PrintQueueActivity) }.onFailure {
                            val reason = if (CanonUsbAvailability.grantedDevice(this@PrintQueueActivity) == null)
                                CanonUsbAvailability.reason(this@PrintQueueActivity) else R.string.queue_start_failed
                            Toast.makeText(this@PrintQueueActivity, reason, Toast.LENGTH_LONG).show()
                            render()
                        }
                    }.showInQueue()
            }
        })
        actions.add(Button(this).apply {
            setText(R.string.queue_cancel_waiting); isEnabled = !busy && records.any { it.phase == QueuePhase.QUEUED }
            setOnClickListener {
                AlertDialog.Builder(this@PrintQueueActivity).setMessage(R.string.queue_cancel_waiting_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ -> PrintQueueRuntime.cancelWaitingJobs() }.showInQueue()
            }
        })
        actions.add(Button(this).apply {
            setText(R.string.queue_clear_history_only); isEnabled = !busy && records.any { it.phase.terminal }
            setOnClickListener {
                AlertDialog.Builder(this@PrintQueueActivity).setMessage(R.string.queue_clear_history_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        runCatching { PrintQueueRuntime.clearHistoryOnly() }
                            .onFailure { Toast.makeText(this@PrintQueueActivity,R.string.failure_history,Toast.LENGTH_LONG).show() }
                        render()
                    }.showInQueue()
            }
        })
        actions.add(Button(this).apply {
            setText(R.string.queue_pause_boundary)
            isEnabled = !busy && !PrintQueueRuntime.isPaused() && records.any { !it.phase.terminal }
            setOnClickListener {
                AlertDialog.Builder(this@PrintQueueActivity).setMessage(R.string.queue_pause_boundary_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ -> PrintQueueRuntime.pauseAtBoundary() }.showInQueue()
            }
        })
        if (issue != null && turnJob != null && !turning) {
            jobs.addView(CaptUi.action(this, R.string.rd_second) {
                dismissedIssue = issue.id
                showTurnAfterInspection = true
                render()
            })
        }
        if ((turnJob == null || turning) && PrintQueueRuntime.isPaused() && !busy && maintenance in setOf("", "CLEARED", "MANUAL_RECOVERY_FAILED") &&
            records.none { it.phase == QueuePhase.WAITING_PAPER || it.phase in setOf(QueuePhase.PREPARING,
                QueuePhase.WAITING_PRINTER, QueuePhase.TRANSMITTING, QueuePhase.WAITING_CONFIRMATION) }) {
            val waiting = records.filter { it.phase == QueuePhase.QUEUED }
            val waitingIds = waiting.map { it.id }.toSet()
            val pendingSystem = PrintQueueRuntime.pendingSystemJobs()
            val totalWaiting = waiting.size + pendingSystem.size
            val reviewed = records.filter { it.phase == QueuePhase.OUTCOME_UNKNOWN && !it.outcomeReviewed }
                .map { it.id }.toSet()
            val turn = waiting.any { it.duplexAwaitingTurn }
            val label = when {
                turn -> R.string.queue_duplex_resume
                totalWaiting == 0 -> R.string.queue_enable_new
                else -> R.string.queue_resume
            }
            val check = if (turn) turnover(requireNotNull(turnJob)) else null
            if (!turn) jobs.addView(CaptUi.label(this, if (totalWaiting == 0) getString(R.string.queue_paused_empty)
                else getString(R.string.queue_paused_count, totalWaiting), R.drawable.ui_ic_pause, R.color.ui_warning))
            val checkHint = CaptUi.label(this, getString(R.string.rd_ready_check), tone = R.color.ui_muted, small = true)
            jobs.addView(Button(this).apply {
                setText(label)
                CaptUi.button(this, primary = true)
                val available = usbReady && waiting.all { it.ready }
                isEnabled = available && !turn
                check?.setOnCheckedChangeListener { _, marked ->
                    isEnabled = available && marked
                    checkHint.visibility = if (marked) View.GONE else View.VISIBLE
                }
                setOnClickListener {
                    if (turn && check?.isChecked != true) return@setOnClickListener
                    val epoch = UsbAttachmentEpoch.current()
                    val connection = CanonUsbAvailability.grantedDevice(this@PrintQueueActivity)
                    if (connection == null) { render(); return@setOnClickListener }
                    val message = buildString {
                        append(when {
                            turn -> getString(R.string.queue_duplex_turn_confirm) + "\n" + getString(R.string.one_job_only)
                            totalWaiting == 0 -> getString(R.string.queue_enable_new_confirm)
                            else -> getString(R.string.queue_resume_count_confirm, totalWaiting)
                        })
                        if (!turn) waiting.forEach { append("\n• " + jobTitle(it)) }
                        if (!turn && pendingSystem.isNotEmpty())
                            append("\n• " + getString(R.string.pending_android_jobs, pendingSystem.size))
                        if (reviewed.isNotEmpty()) append("\n\n" + getString(R.string.queue_review_unknown,
                            reviewed.joinToString(", ") { it.toString().takeLast(6) }))
                    }
                    AlertDialog.Builder(this@PrintQueueActivity).setMessage(message)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(label) { _, _ ->
                            val attempt = PrintAttempts.begin(this@PrintQueueActivity, "QUEUE_RESUME")
                            runCatching {
                                PrintQueueRuntime.resumeAfterInspection(turn, connection.deviceName, epoch, waitingIds,
                                    reviewed, pendingSystem, turnJob?.id)
                                if (waiting.isNotEmpty()) runCatching { PrintQueueService.start(this@PrintQueueActivity) }.onFailure {
                                    PrintQueueRuntime.pauseAtBoundary()
                                    throw it
                                }
                                PrintAttempts.record(this@PrintQueueActivity, attempt,
                                    if (totalWaiting == 0) "INTAKE_ENABLED" else "QUEUE_RESUMED",
                                    jobId = turnJob?.id ?: waiting.firstOrNull()?.id)
                            }.onFailure { error ->
                                PrintAttempts.record(this@PrintQueueActivity, attempt, "REJECTED",
                                    error.message ?: "SERVICE_START_FAILED")
                                Toast.makeText(this@PrintQueueActivity,
                                    R.string.queue_refresh_required, Toast.LENGTH_LONG).show()
                            }
                            render()
                        }.showInQueue()
                }
            }, CaptUi.gap(this))
            if (turn) jobs.addView(checkHint)
        }
        if (turning && turnJob != null) {
            jobs.addView(CaptUi.action(this, R.string.rd_cancel) { confirmCancel(turnJob.id) }.apply {
                CaptUi.button(this, flat = true)
                setTextColor(getColor(R.color.ui_error))
            })
            jobs.addView(CaptUi.label(this, getString(R.string.rd_return), small = true))
            jobs.addView(reportLink())
            return
        }
        val active = records.filter { !it.phase.terminal }
        val history = filterQueue(records.filter { it.phase.terminal }, filter, search).asReversed()
        val shown = active + history
        if (records.isEmpty()) jobs.addView(CaptUi.label(this, getString(R.string.rd_empty), R.drawable.ui_ic_queue))
        val historyHeader = CaptUi.column(this)
        historyHeader.addView(CaptUi.label(this, getString(R.string.rd_history), bold = true))
        historyHeader.addView(CaptUi.action(this, R.string.rd_search, icon = R.drawable.ui_ic_search) {
            configureFilter()
        }.apply {
            if (search.isNotBlank()) text = search
            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        })
        if (filter != QueueFilter.ALL || search.isNotBlank()) historyHeader.addView(Button(this).apply {
            setText(R.string.queue_filter_reset)
            setOnClickListener { filter=QueueFilter.ALL; search=""; render() }
        })
        if (history.isEmpty()) historyHeader.addView(CaptUi.label(this,
            getString(if (records.any { it.phase.terminal }) R.string.queue_filter_empty else R.string.rd_history_empty),
            tone = R.color.ui_muted, small = true))
        val waiting = records.filter { it.phase == QueuePhase.QUEUED && it.ready && !it.usbStarted && it.confirmed == 0 }
        shown.forEachIndexed { index, record ->
            val c = this
            if (index == active.size) jobs.addView(historyHeader, CaptUi.gap(c, 16))
            val paper = record.phase == QueuePhase.WAITING_PAPER
            val card = if (paper) CaptUi.card(c, R.color.ui_surface, R.color.ui_warning) else CaptUi.card(c)
            jobs.addView(card, CaptUi.gap(c, 12))
            val summary = CaptUi.column(c)
            summary.addView(CaptUi.label(c, jobTitle(record), when (record.phase) {
                QueuePhase.COUNTER_CONFIRMED -> R.drawable.ui_ic_ok
                QueuePhase.QUEUED -> R.drawable.ui_ic_clock
                QueuePhase.OUTCOME_UNKNOWN -> R.drawable.ui_ic_unknown
                QueuePhase.ERROR -> R.drawable.ui_ic_alert
                QueuePhase.WAITING_PAPER -> R.drawable.ui_ic_tray
                else -> R.drawable.ui_ic_file
            }, bold = true))
            val counter = CaptUi.label(c, "", small = true)
            val progress = ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal).apply {
                progressTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.ui_primary))
            }
            val detail = CaptUi.label(c, "", tone = R.color.ui_muted, small = true)
            summary.addView(counter)
            summary.addView(progress, LinearLayout.LayoutParams(-1, CaptUi.dp(c, 12)))
            summary.addView(detail)
            val views = RowViews(detail, counter, progress)
            progressViews[record.id] = views
            bindProgress(record, views)
            if (!paper) card.addView(summary)
            if (record.failure == "CAPT_RESERVE_REJECTED" && record.confirmed < record.sheets)
                card.addView(CaptUi.label(c, sideLabel(record, record.confirmed), bold = true))
            if (record.phase.terminal && record.format in setOf("PDF", "SYSTEM_PDF") &&
                record.confirmed < record.sheets && record.recoveryChildId == null &&
                record.phase in setOf(QueuePhase.OUTCOME_UNKNOWN, QueuePhase.ERROR) &&
                PrintQueueRuntime.localPlan(record.id) == null)
                card.addView(CaptUi.label(c, getString(R.string.source_missing), small = true))
            val tools = CaptUi.column(c)
            tools.addView(CaptUi.action(c, R.string.queue_details) { showDetails(record.id) })
            val waitingIndex = waiting.indexOfFirst { it.id == record.id }
            if (waitingIndex >= 0 && waiting.size > 1) {
                val moves = CaptUi.column(c)
                moves.addView(CaptUi.action(c, R.string.queue_move_up) {
                    runCatching { PrintQueueRuntime.moveWaiting(record.id, -1) }
                }.apply { isEnabled = !busy && waitingIndex > 0 })
                moves.addView(CaptUi.action(c, R.string.queue_move_down) {
                    runCatching { PrintQueueRuntime.moveWaiting(record.id, 1) }
                }.apply { isEnabled = !busy && waitingIndex < waiting.lastIndex })
                CaptUi.fold(card, R.string.rd_position, moves)
            }
            val reprint = PrintQueueRuntime.reprintPlan(record.id)
            if (reprint != null) tools.addView(Button(this).apply {
                setText(R.string.queue_reprint)
                isEnabled = !busy && usbReady && !PrintQueueRuntime.isPaused() && PrintQueueRuntime.hasRoom()
                setOnClickListener {
                    AlertDialog.Builder(this@PrintQueueActivity)
                        .setMessage(getString(R.string.queue_reprint_confirm,reprint.outputPageOrder.size))
                        .setNegativeButton(android.R.string.cancel,null)
                        .setPositiveButton(R.string.queue_reprint) { _, _ ->
                            val attempt = PrintAttempts.begin(this@PrintQueueActivity, "REPRINT")
                            val epoch = UsbAttachmentEpoch.current()
                            val device = CanonUsbAvailability.grantedDevice(this@PrintQueueActivity)
                            if (device == null) {
                                PrintAttempts.record(this@PrintQueueActivity, attempt, "REJECTED", "USB_NOT_READY")
                                render()
                                return@setPositiveButton
                            }
                            exportWorker.execute {
                                val result = runCatching { PrintQueueRuntime.reprint(record.id, reprint, device.deviceName, epoch) }
                                runOnUiThread {
                                    if (isDestroyed || isFinishing) {
                                        result.getOrNull()?.let { PrintQueueRuntime.cancel(it) }
                                        PrintAttempts.record(this@PrintQueueActivity, attempt, "CANCELLED", jobId = result.getOrNull())
                                        return@runOnUiThread
                                    }
                                    result.fold({ id ->
                                        runCatching {
                                            PrintQueueService.start(this@PrintQueueActivity)
                                            PrintQueueRuntime.activate(id)
                                            // A worker may already own the new job after activation.
                                            runCatching { PrintQueueService.start(this@PrintQueueActivity) }
                                            PrintAttempts.record(this@PrintQueueActivity, attempt, "QUEUE_ACCEPTED", jobId = id)
                                        }.onFailure {
                                            PrintAttempts.record(this@PrintQueueActivity, attempt, "REJECTED", "SERVICE_START_FAILED", id)
                                            PrintQueueRuntime.cancel(id)
                                            Toast.makeText(this@PrintQueueActivity,R.string.queue_reprint_failed,Toast.LENGTH_LONG).show()
                                        }
                                    }, { error ->
                                        PrintAttempts.record(this@PrintQueueActivity, attempt, "REJECTED",
                                            error.message ?: "REPRINT_UNAVAILABLE")
                                        Toast.makeText(this@PrintQueueActivity,R.string.queue_reprint_failed,Toast.LENGTH_LONG).show()
                                    })
                                    render()
                                }
                            }
                        }.showInQueue()
                }
            })
            val editable = PrintQueueRuntime.editablePlan(record.id)
            if (editable != null) tools.addView(Button(this).apply {
                setText(R.string.queue_edit_waiting)
                setOnClickListener { editWaiting(record, editable) }
            })
            if (paper) {
                card.addView(CaptUi.label(c, getString(R.string.rd_paper), R.drawable.ui_ic_tray, R.color.ui_warning, bold = true))
                if (record.failure == PAPER_PREFLIGHT && record.confirmed == 0 && !record.usbStarted)
                    card.addView(CaptUi.label(c, getString(R.string.rd_paper_before, record.sheets), small = true))
                card.addView(CaptUi.label(c, getString(when (record.failure) {
                    "PRINTER_CLEAR_REQUIRED" -> R.string.queue_paper_recovery_help
                    PAPER_PREFLIGHT -> R.string.rd_paper_in
                    else -> R.string.queue_paper_help
                }), small = true))
                card.addView(Button(this).apply {
                    setText(R.string.rd_paper_check)
                    CaptUi.button(this, primary = true)
                    isEnabled = !busy && usbReady
                    setOnClickListener {
                        confirmContinuation(record, record.confirmed,
                            getString(R.string.queue_paper_confirm, record.confirmed + 1)) { ready ->
                            runCatching { PrintQueueService.continuePaper(this@PrintQueueActivity, record.id, ready) }
                                .onFailure { Toast.makeText(this@PrintQueueActivity,
                                    R.string.queue_start_failed, Toast.LENGTH_LONG).show() }
                        }
                    }
                })
            }
            if (PrintQueueRuntime.canRecover(record.id)) {
                val refused = record.failure == "CAPT_RESERVE_REJECTED"
                tools.addView(TextView(this).apply { setText(if (refused) R.string.reserve_retry_detail
                    else R.string.queue_manual_recovery_help) })
                tools.addView(Button(this).apply {
                    setText(if (refused) R.string.reserve_retry else R.string.queue_manual_recovery)
                    isEnabled = !busy && PrintQueueRuntime.recoverySlotAvailable()
                    setOnClickListener { manualRecovery(record) }
                })
                tools.addView(Button(this).apply {
                    setText(R.string.queue_discard_recovery); isEnabled = !busy
                    setOnClickListener {
                        AlertDialog.Builder(this@PrintQueueActivity)
                            .setMessage(R.string.queue_discard_recovery_confirm)
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                runCatching { PrintQueueRuntime.discardRecovery(record.id) }
                            }.showInQueue()
                    }
                })
            }
            if (!record.phase.terminal) card.addView(Button(this).apply {
                setText(if (record.cancelRequested) R.string.system_cancelling else R.string.queue_cancel)
                CaptUi.button(this)
                if (paper) setTextColor(getColor(R.color.ui_error))
                isEnabled = !record.cancelRequested
                setOnClickListener { confirmCancel(record.id) }
            }, CaptUi.gap(c))
            if (paper) {
                card.addView(CaptUi.label(c, getString(R.string.rd_paper_confirm), tone = R.color.ui_muted, small = true))
                CaptUi.divider(card)
                card.addView(summary)
            }
            if (record.phase.terminal) tools.addView(Button(this).apply {
                setText(R.string.queue_remove_history_item)
                isEnabled = !busy
                setOnClickListener {
                    AlertDialog.Builder(this@PrintQueueActivity).setMessage(R.string.queue_remove_history_confirm)
                        .setNegativeButton(android.R.string.cancel,null)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            runCatching { PrintQueueRuntime.removeHistory(record.id) }
                                .onFailure { Toast.makeText(this@PrintQueueActivity,R.string.failure_history,Toast.LENGTH_LONG).show() }
                            render()
                        }.showInQueue()
                }
            })
            CaptUi.fold(card, R.string.rd_details, tools, record.phase == QueuePhase.OUTCOME_UNKNOWN && !record.outcomeReviewed)
        }
        if (history.isEmpty()) jobs.addView(historyHeader, CaptUi.gap(this, 16))
        jobs.addView(reportLink(), CaptUi.gap(this))
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        dismissedIssue?.let { outState.putLong("dismissed", it) }
        outState.putInt("scroll", scroll.scrollY)
        outState.putInt("filter",filter.ordinal); outState.putString("search",search)
    }
    private fun configureFilter() {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24,0,24,0) }
        val historyModes = listOf(QueueFilter.ALL, QueueFilter.COMPLETED, QueueFilter.FAILED)
        val mode = Spinner(this).apply {
            adapter = ArrayAdapter(this@PrintQueueActivity,android.R.layout.simple_spinner_dropdown_item,
                listOf(R.string.queue_filter_all,R.string.queue_filter_completed,R.string.queue_filter_failed).map { getString(it) })
            setSelection(historyModes.indexOf(filter).coerceAtLeast(0)); panel.addView(this)
        }
        val input = EditText(this).apply {
            setSingleLine(true); hint = getString(R.string.queue_filter_query); setText(search)
            filters = arrayOf(android.text.InputFilter.LengthFilter(160)); panel.addView(this)
        }
        AlertDialog.Builder(this).setTitle(R.string.queue_filter_title).setView(panel)
            .setNegativeButton(android.R.string.cancel,null)
            .setNeutralButton(R.string.queue_filter_reset) { _, _ -> filter=QueueFilter.ALL; search=""; render() }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                filter=historyModes[mode.selectedItemPosition.coerceIn(0,historyModes.lastIndex)]
                search=input.text.toString().trim(); render()
            }.showInQueue()
    }

    private fun showDetails(id: Long) {
        val row = PrintQueueRuntime.snapshot().firstOrNull { it.id == id } ?: return
        val plan = PrintQueueRuntime.localPlan(id)
        val info = buildString {
            appendLine("ID: ${row.id}")
            row.documentName?.let { appendLine(it) }
            appendLine(row.format)
            appendLine(phase(row.phase))
            appendLine(getString(R.string.ui_queue_count,row.confirmed,row.sheets))
            row.failure?.let { appendLine(getString(R.string.queue_failure,failure(it))); appendLine(it) }
            if (row.phase == QueuePhase.OUTCOME_UNKNOWN)
                appendLine(getString(R.string.queue_failure_unknown_help))
            appendLine(getString(R.string.queue_detail_usb, row.usbStarted.toString()))
            row.recoveredFromId?.let { appendLine(getString(R.string.queue_detail_parent,it.toString())) }
            row.reprintOfId?.let { appendLine(getString(R.string.queue_detail_parent,it.toString())) }
            if (plan != null) {
                appendLine(getString(R.string.queue_detail_plan,plan.copies,plan.pagesPerSheet,plan.scalePercent,plan.contrastPercent))
                appendLine(plan.pageIndices.take(100).joinToString(", ") { (it+1).toString() } +
                    if (plan.pageIndices.size > 100) ", …" else "")
            } else {
                // Older history can retain diagnostics without retaining the PDF.
                // Display only bounded, validated scalar plan metadata.
                val report = runCatching {
                    val file = PrintQueueRuntime.reportFile(id)
                    check(file.length() in 1..(1024L*1024))
                    val bytes = file.inputStream().use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            check(out.size()+count <= 1024*1024)
                            out.write(buffer,0,count)
                        }
                        out.toByteArray()
                    }
                    org.json.JSONObject(String(bytes,Charsets.UTF_8)).also {
                        check(it.getLong("jobId") == id && it.getInt("requestedSheets") == row.sheets)
                    }
                }.getOrNull()
                if (report != null) {
                    appendLine(getString(R.string.queue_detail_report_metadata))
                    appendLine(getString(R.string.queue_detail_plan,report.optInt("copies",1),
                        report.optInt("pagesPerSheet",1),report.optInt("scalePercent",0),report.optInt("contrastPercent",100)))
                    report.optJSONArray("sourcePageNumbers")?.let { pages ->
                        appendLine((0 until minOf(100,pages.length())).mapNotNull { index ->
                            pages.optInt(index,-1).takeIf { it in 1..1000 }
                        }.joinToString(", ") + if(pages.length()>100) ", …" else "")
                    }
                } else appendLine(getString(R.string.queue_detail_no_metadata))
            }
            appendLine(getString(R.string.queue_detail_source, getString(
                if (PrintQueueRuntime.owns(id)) R.string.queue_detail_source_available else R.string.queue_detail_source_removed)))
        }
        val view = TextView(this).apply { text = info; setTextIsSelectable(true); setPadding(24,16,24,16) }
        AlertDialog.Builder(this).setTitle(R.string.queue_details)
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton(android.R.string.ok,null).showInQueue()
    }

    private fun editWaiting(record: QueueRecord, plan: com.cryonum.captusbprint.core.JobSpecification) {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24,0,24,0) }
        val range = EditText(this).apply {
            hint = getString(R.string.queue_edit_range); setSingleLine(true)
            isEnabled = !plan.manualDuplex && plan.pagesPerSheet == 1; panel.addView(this)
        }
        val copies = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER; setSingleLine(true)
            setText(plan.copies.toString()); isEnabled = !plan.manualDuplex; panel.addView(this)
        }
        val collate = CheckBox(this).apply {
            setText(R.string.document_collate); isChecked = plan.collated; panel.addView(this)
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.queue_edit_waiting).setView(panel)
            .setMessage(getString(R.string.queue_edit_help, plan.copies, plan.outputPageOrder.size))
            .setNegativeButton(android.R.string.cancel,null).setPositiveButton(android.R.string.ok,null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val selection = range.text.toString(); val count = copies.text.toString().trim().toIntOrNull()
                val ordered = collate.isChecked
                val revised = runCatching { plan.reviseWaiting(selection, requireNotNull(count), ordered) }.getOrNull()
                if (revised == null || count == null) { range.error = getString(R.string.document_plan_invalid); return@setOnClickListener }
                dialog.dismiss()
                AlertDialog.Builder(this).setMessage(getString(R.string.queue_edit_confirm, revised.outputPageOrder.size, revised.copies))
                    .setNegativeButton(android.R.string.cancel,null).setPositiveButton(android.R.string.ok) { _, _ ->
                        exportWorker.execute {
                            val result = runCatching { PrintQueueRuntime.editWaiting(record.id, plan, selection, count, ordered) }
                            runOnUiThread {
                                if (!isDestroyed && !isFinishing) {
                                    if (result.isFailure) Toast.makeText(this, R.string.queue_edit_failed, Toast.LENGTH_LONG).show()
                                    render()
                                }
                            }
                        }
                    }.showInQueue()
            }
        }
        dialog.showInQueue()
    }

    private fun manualRecovery(record: QueueRecord) {
        fun confirm(last: Int) {
            confirmContinuation(record, last, getString(R.string.queue_manual_confirm,
                last + 1, record.sheets, record.sheets - last)) { ready ->
                runCatching { PrintQueueService.recoverManual(this, record.id, last, ready) }
                    .onFailure { Toast.makeText(this, R.string.queue_manual_recovery_failed, Toast.LENGTH_LONG).show() }
            }
        }
        if (record.failure == "CAPT_RESERVE_REJECTED") {
            confirm(record.confirmed)
            return
        }
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.queue_manual_last_printed)
            setSingleLine(true)
        }
        val review = CaptUi.column(this)
        review.addView(input)
        if (record.phase == QueuePhase.OUTCOME_UNKNOWN && record.confirmed < record.sheets &&
            record.failure !in setOf("PROCESS_INTERRUPTED", "SERVICE_INTERRUPTED", "QUEUE_PERSIST_FAILED")) {
            val next = record.confirmed + 1
            review.addView(CaptUi.action(this, R.string.rd_missing) {
                input.setText(record.confirmed.toString())
            }.apply { text = getString(R.string.rd_missing, sideLabel(record, next - 1)) })
            if (next < record.sheets) review.addView(CaptUi.action(this, R.string.rd_done) {
                input.setText(next.toString())
            }.apply { text = getString(R.string.rd_done, sideLabel(record, next - 1)) })
            else review.addView(CaptUi.label(this, getString(R.string.rd_all_done), small = true))
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.queue_manual_recovery)
            .setMessage(getString(R.string.queue_manual_count, record.sheets, record.confirmed) +
                if (record.manualDuplex) "\n" + getString(R.string.queue_duplex_recovery) else "")
            .setView(ScrollView(this).apply { addView(review) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val last = input.text.toString().trim().toIntOrNull()
                if (last == null || last !in 0 until record.sheets) {
                    input.error = getString(R.string.document_plan_invalid)
                    return@setOnClickListener
                }
                dialog.dismiss()
                confirm(last)
            }
        }
        dialog.showInQueue()
    }

    override fun onDestroy() { exportWorker.shutdown(); super.onDestroy() }
    private fun failure(code: String) = getString(when (code) {
        "PRINTER_DISCONNECTED" -> R.string.failure_disconnected
        "PRINTER_MULTIPLE" -> R.string.system_usb_multiple
        "USB_PROBE_BUSY" -> R.string.queue_probe_busy
        PAPER_PREFLIGHT -> R.string.queue_waiting_paper
        "USB_PERMISSION" -> R.string.failure_permission
        "USB_DEVICE_CHANGED" -> R.string.queue_usb_changed
        "QUEUE_STORAGE_LIMIT" -> R.string.queue_storage_limit
        "DUPLICATE_PRINT_INTENT" -> R.string.queue_duplicate_intent
        "USB_BUSY" -> R.string.failure_busy
        "USB_TIMEOUT" -> R.string.failure_timeout
        "CAPT_STATUS_CONFLICT", "CAPT_INPUT_STATUS_TIMEOUT" -> R.string.failure_status_conflict
        "CAPT_STATUS_INVALID" -> R.string.failure_status_invalid
        "CAPT_TRANSPORT_INVALID" -> R.string.queue_transport_recovery
        "PRINTER_STATUS", "PRINTER_ERROR" -> R.string.failure_printer
        "PAPER_OUT" -> R.string.queue_waiting_paper
        "PAPER_BOUNDARY_UNKNOWN" -> R.string.queue_paper_boundary_unknown
        "PRINTER_CLEAR_REQUIRED" -> R.string.queue_clear_required
        "RESUME_SOURCE_INVALID" -> R.string.queue_resume_source_invalid
        "PROCESS_INTERRUPTED", "SERVICE_INTERRUPTED" -> R.string.failure_interrupted
        "HISTORY_UNREADABLE", "HISTORY_MISSING_WITH_SPOOL", "QUEUE_PERSIST_FAILED" -> R.string.queue_failure_history_preserve
        "BATCH_RELEASE_NOT_VERIFIED", "CLEAR_NOT_CONFIRMED", "CLEANUP_FAILED", "PAPER_DELIVERY_UNSETTLED" -> R.string.queue_failure_release
        "CAPT_COMMAND_REJECTED" -> R.string.queue_failure_rejected
        "CAPT_RESERVE_REJECTED" -> R.string.reserve_rejected
        "CAPT_WRITE_UNCERTAIN" -> R.string.write_uncertain
        "LOOKAHEAD_TIMEOUT" -> R.string.writer_timeout
        "QUEUE_HISTORY_FULL" -> R.string.history_full
        "QUEUE_SPOOL_MISSING", "RESUME_SOURCE_MISSING", "CONTINUATION_STATE_FAILED" -> R.string.queue_failure_spool
        "QUEUE_SPOOL_DELETE_FAILED" -> R.string.queue_failure_storage_cleanup
        "INTAKE_INTERRUPTED", "SYSTEM_INTAKE_FAILED" -> R.string.queue_failure_intake
        "JOB_EDITED" -> R.string.queue_failure_edited
        "JOB_EDIT_STALE", "JOB_EDIT_FAILED", "REPRINT_UNAVAILABLE" -> R.string.queue_failure_edit
        "RECOVERY_LINK_FAILED", "MANUAL_RECOVERY_FAILED" -> R.string.queue_manual_recovery_failed
        "SERVICE_START_FAILED" -> R.string.queue_start_failed
        "PRINTER_BUSY" -> R.string.failure_busy
        "PAPER_NOT_READY" -> R.string.queue_paper_not_ready
        "DUPLICATE_SUBMISSION" -> R.string.queue_duplicate_intent
        else -> R.string.failure_preparation
    })
    private fun phase(phase: QueuePhase): String = getString(when (phase) {
        QueuePhase.QUEUED -> R.string.queue_queued
        QueuePhase.PREPARING -> R.string.queue_preparing
        QueuePhase.WAITING_PRINTER -> R.string.queue_waiting_printer
        QueuePhase.TRANSMITTING -> R.string.queue_transmitting
        QueuePhase.WAITING_CONFIRMATION -> R.string.queue_waiting_confirmation
        QueuePhase.WAITING_PAPER -> R.string.queue_waiting_paper
        QueuePhase.COUNTER_CONFIRMED -> R.string.queue_confirmed
        QueuePhase.CANCELLED -> R.string.queue_cancelled
        QueuePhase.ERROR -> R.string.queue_error
        QueuePhase.OUTCOME_UNKNOWN -> R.string.queue_unknown
    })
}
