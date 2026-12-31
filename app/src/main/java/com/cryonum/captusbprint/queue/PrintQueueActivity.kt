package com.cryonum.captusbprint.queue

import android.app.Activity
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
import com.cryonum.captusbprint.MainActivity
import com.cryonum.captusbprint.printservice.CanonUsbAvailability

class PrintQueueActivity : Activity() {
    private lateinit var jobs: LinearLayout
    private lateinit var scroll: ScrollView
    private val exportWorker = Executors.newSingleThreadExecutor()
    private var filter = QueueFilter.ALL
    private var search = ""
    private data class RowViews(val detail: TextView, val counter: TextView)
    private val progressViews = HashMap<Long, RowViews>()
    private var rendered = emptyList<QueueRecord>()
    private var renderedState: Triple<String, Boolean, Boolean>? = null
    private var updatePosted = false
    private val progressUpdate = Runnable {
        updatePosted = false
        if (!isDestroyed && !isFinishing && !updateProgress()) render()
    }
    private val listener: () -> Unit = {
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
        if (search.isNotBlank() && changed.any { progressViews.containsKey(records[it].id) !=
            filterQueue(listOf(records[it]), filter, search).isNotEmpty() }) return false
        changed.forEach { index ->
            val record = records[index]
            progressViews[record.id]?.let { bindProgress(record, it) }
        }
        rendered = records
        return true
    }

    private fun bindProgress(record: QueueRecord, views: RowViews) {
        views.detail.text = (if (record.phase == QueuePhase.PREPARING && record.preparationTotal > 0)
            getString(R.string.queue_preparation_progress, record.preparedPages, record.preparationTotal)
        else phase(record.phase)) + record.etaText(this).let { if (it.isEmpty()) "" else "\n" + it } +
            (if (!record.phase.terminal && record.nextSourcePage != null && record.nextCopy != null)
                "\n" + getString(R.string.queue_next_source_page, record.nextSourcePage, record.nextCopy) else "") +
            (record.failure?.let { "\n" + getString(R.string.queue_failure, failure(it)) } ?: "")
        views.counter.text = getString(R.string.ui_queue_count, record.confirmed, record.sheets)
        views.counter.contentDescription = getString(
            if (record.manualDuplex) R.string.queue_duplex_sides else R.string.queue_progress,
            record.confirmed, record.sheets)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        filter = QueueFilter.entries.getOrElse(savedInstanceState?.getInt("filter") ?: 0) { QueueFilter.ALL }
        search = savedInstanceState?.getString("search").orEmpty().take(160)
        CaptUi.systemBars(window, this)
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
    }
    override fun onStart() { super.onStart(); PrintQueueRuntime.addListener(listener); render() }
    override fun onResume() { super.onResume(); render() }
    override fun onStop() {
        PrintQueueRuntime.removeListener(listener)
        scroll.removeCallbacks(progressUpdate)
        updatePosted = false
        super.onStop()
    }
    private fun render() {
        val priorScroll = scroll.scrollY
        progressViews.clear()
        jobs.removeAllViews()
        scroll.post { if (!isDestroyed && !isFinishing) scroll.scrollTo(0,priorScroll) }
        jobs.addView(CaptUi.title(this, R.string.queue_title))
        jobs.addView(TextView(this).apply {
            setText(R.string.queue_explanation)
            textSize = 14f
            setTextColor(CaptUi.color(this@PrintQueueActivity, R.color.ui_muted))
            setPadding(0, 0, 0, CaptUi.dp(this@PrintQueueActivity, 12))
        })
        jobs.addView(Button(this).apply {
            val current = PrintQueueRuntime.requestedBatchLimit()
            text = getString(R.string.queue_batch_setting, if (current == 0) getString(R.string.queue_batch_auto) else current.toString())
            setOnClickListener {
                val choices = listOf(0, 1, 4, 8, 16)
                val labels = choices.map { if (it == 0) getString(R.string.queue_batch_auto) else it.toString() }.toTypedArray()
                AlertDialog.Builder(this@PrintQueueActivity).setTitle(R.string.queue_batch_title)
                    .setSingleChoiceItems(labels, choices.indexOf(current)) { dialog, index ->
                        PrintQueueRuntime.setRequestedBatchLimit(choices[index])
                        dialog.dismiss(); render()
                    }.setNegativeButton(android.R.string.cancel, null).show()
            }
        })
        jobs.addView(CheckBox(this).apply {
            setText(R.string.queue_low_memory); isChecked = PrintQueueRuntime.lowMemoryMode()
            setOnCheckedChangeListener { _, checked -> PrintQueueRuntime.setLowMemoryMode(checked) }
        })
        jobs.addView(CheckBox(this).apply {
            setText(R.string.queue_keep_completed)
            isChecked = PrintQueueRuntime.keepCompletedPdf()
            setOnCheckedChangeListener { _, checked ->
                if (checked) runCatching { PrintQueueRuntime.setKeepCompletedPdf(true) }.onFailure { render() }
                else AlertDialog.Builder(this@PrintQueueActivity).setMessage(R.string.queue_disable_retention_confirm)
                    .setNegativeButton(android.R.string.cancel) { _, _ -> render() }
                    .setOnCancelListener { render() }
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        runCatching { PrintQueueRuntime.setKeepCompletedPdf(false) }
                            .onFailure { Toast.makeText(this@PrintQueueActivity,R.string.failure_history,Toast.LENGTH_LONG).show() }
                        render()
                    }.show()
            }
        })
        val records = PrintQueueRuntime.snapshot()
        jobs.addView(Button(this).apply {
            setText(R.string.queue_statistics)
            setOnClickListener {
                val stats = QueueHistoryStatistics.from(PrintQueueRuntime.snapshot())
                AlertDialog.Builder(this@PrintQueueActivity).setTitle(R.string.queue_statistics)
                    .setMessage(getString(R.string.queue_statistics_body,stats.jobs,stats.completed,stats.failed,
                        stats.cancelled,stats.uncertain,stats.live,stats.confirmedSides) +
                        "\n\n" + getString(R.string.queue_statistics_origin,
                            stats.jobs-stats.systemJobs,stats.confirmedSides-stats.systemConfirmedSides,
                            stats.systemJobs,stats.systemConfirmedSides,stats.reprintJobs,stats.uncertainConfirmedSides))
                    .setPositiveButton(android.R.string.ok,null).show()
            }
        })
        val preserved = PrintQueueRuntime.preservedUnknownBytes()
        if (preserved > 0) jobs.addView(TextView(this).apply {
            text = getString(R.string.queue_history_preserved, android.text.format.Formatter.formatFileSize(this@PrintQueueActivity, preserved))
        })
        val maintenance = PrintQueueRuntime.maintenanceState()
        val busy = PrintQueueRuntime.isMaintenanceBusy()
        val usbReady = CanonUsbAvailability.grantedDevice(this) != null
        rendered = records
        renderedState = Triple(maintenance, PrintQueueRuntime.isPaused(), usbReady)
        val maintenanceText = when (maintenance) {
            "BUSY" -> R.string.queue_clear_busy
            "TEST_BUSY" -> R.string.queue_test_busy
            "QUEUE_PERSIST_FAILED" -> R.string.queue_failure_history_preserve
            "REQUIRED" -> R.string.queue_clear_required
            "TRANSPORT_INVALID" -> R.string.queue_transport_recovery
            "MANUAL_RECOVERY_FAILED" -> R.string.queue_manual_recovery_failed
            "CLEARED" -> R.string.queue_clear_verified
            "PAPER_NOT_READY" -> R.string.queue_paper_not_ready
            else -> null
        }
        maintenanceText?.let { jobs.addView(TextView(this).apply { setText(it) }) }
        if (!usbReady) {
            jobs.addView(TextView(this).apply {
                setText(CanonUsbAvailability.reason(this@PrintQueueActivity))
            })
            jobs.addView(Button(this).apply {
                setText(R.string.queue_open_usb)
                CaptUi.button(this, primary = true, icon = R.drawable.ui_ic_usb)
                isEnabled = !busy
                setOnClickListener {
                    startActivity(Intent(this@PrintQueueActivity, MainActivity::class.java))
                }
            })
        }
        jobs.addView(Button(this).apply {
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
                    }.show()
            }
        })
        jobs.addView(Button(this).apply {
            setText(R.string.queue_cancel_waiting); isEnabled = !busy && records.any { it.phase == QueuePhase.QUEUED }
            setOnClickListener {
                AlertDialog.Builder(this@PrintQueueActivity).setMessage(R.string.queue_cancel_waiting_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ -> PrintQueueRuntime.cancelWaitingJobs() }.show()
            }
        })
        jobs.addView(Button(this).apply {
            setText(R.string.queue_clear_history_only); isEnabled = !busy && records.any { it.phase.terminal }
            setOnClickListener {
                AlertDialog.Builder(this@PrintQueueActivity).setMessage(R.string.queue_clear_history_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        runCatching { PrintQueueRuntime.clearHistoryOnly() }
                            .onFailure { Toast.makeText(this@PrintQueueActivity,R.string.failure_history,Toast.LENGTH_LONG).show() }
                        render()
                    }.show()
            }
        })
        jobs.addView(Button(this).apply {
            setText(R.string.queue_pause_boundary)
            isEnabled = !busy && !PrintQueueRuntime.isPaused() && records.any { !it.phase.terminal }
            setOnClickListener {
                AlertDialog.Builder(this@PrintQueueActivity).setMessage(R.string.queue_pause_boundary_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ -> PrintQueueRuntime.pauseAtBoundary() }.show()
            }
        })
        if (PrintQueueRuntime.isPaused() && !busy && maintenance !in setOf("REQUIRED", "TRANSPORT_INVALID", "TEST_BUSY") &&
            records.none { it.phase == QueuePhase.WAITING_PAPER || it.phase in setOf(QueuePhase.PREPARING,
                QueuePhase.WAITING_PRINTER, QueuePhase.TRANSMITTING, QueuePhase.WAITING_CONFIRMATION) }) {
            val waiting = records.filter { it.phase == QueuePhase.QUEUED }
            val waitingIds = waiting.map { it.id }.toSet()
            val reviewed = records.filter { it.phase == QueuePhase.OUTCOME_UNKNOWN && !it.outcomeReviewed }
                .map { it.id }.toSet()
            val turn = waiting.any { it.duplexAwaitingTurn }
            val label = when {
                turn -> R.string.queue_duplex_resume
                waiting.isEmpty() -> R.string.queue_enable_new
                else -> R.string.queue_resume
            }
            jobs.addView(TextView(this).apply {
                text = when {
                    turn -> getString(R.string.queue_duplex_turn)
                    waiting.isEmpty() -> getString(R.string.queue_paused_empty)
                    else -> getString(R.string.queue_paused_count, waiting.size)
                }
            })
            jobs.addView(Button(this).apply {
                setText(label)
                isEnabled = usbReady && waiting.all { it.ready }
                setOnClickListener {
                    val epoch = UsbAttachmentEpoch.current()
                    val connection = CanonUsbAvailability.grantedDevice(this@PrintQueueActivity)
                    if (connection == null) { render(); return@setOnClickListener }
                    val message = buildString {
                        append(when {
                            turn -> getString(R.string.queue_duplex_turn_confirm)
                            waiting.isEmpty() -> getString(R.string.queue_enable_new_confirm)
                            else -> getString(R.string.queue_resume_count_confirm, waiting.size)
                        })
                        if (reviewed.isNotEmpty()) append("\n\n" + getString(R.string.queue_review_unknown,
                            reviewed.joinToString(", ") { it.toString().takeLast(6) }))
                    }
                    AlertDialog.Builder(this@PrintQueueActivity).setMessage(message)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(label) { _, _ ->
                            val attempt = PrintAttempts.begin(this@PrintQueueActivity, "QUEUE_RESUME")
                            runCatching {
                                PrintQueueRuntime.resumeAfterInspection(turn, connection.deviceName, epoch, waitingIds, reviewed)
                                if (waiting.isNotEmpty()) runCatching { PrintQueueService.start(this@PrintQueueActivity) }.onFailure {
                                    PrintQueueRuntime.pauseAtBoundary()
                                    throw it
                                }
                                PrintAttempts.record(this@PrintQueueActivity, attempt,
                                    if (waiting.isEmpty()) "INTAKE_ENABLED" else "QUEUE_RESUMED", jobId = waiting.firstOrNull()?.id)
                            }.onFailure { error ->
                                PrintAttempts.record(this@PrintQueueActivity, attempt, "REJECTED",
                                    error.message ?: "SERVICE_START_FAILED")
                                Toast.makeText(this@PrintQueueActivity,
                                    R.string.queue_refresh_required, Toast.LENGTH_LONG).show()
                            }
                            render()
                        }.show()
                }
            })
        }
        jobs.addView(TextView(this).apply {
            setText(R.string.ui_queue_jobs)
            CaptUi.section(this)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        if (records.isEmpty()) jobs.addView(TextView(this).apply { setText(R.string.queue_empty) })
        val shown = filterQueue(records, filter, search)
        jobs.addView(Button(this).apply {
            text = getString(R.string.queue_filter_count,shown.size,records.size)
            setOnClickListener { configureFilter() }
        })
        val hiddenLive = records.count { !it.phase.terminal } - shown.count { !it.phase.terminal }
        if (hiddenLive > 0) jobs.addView(TextView(this).apply {
            text = getString(R.string.queue_filter_hidden_live,hiddenLive)
        })
        if (filter != QueueFilter.ALL || search.isNotBlank()) jobs.addView(Button(this).apply {
            setText(R.string.queue_filter_reset)
            setOnClickListener { filter=QueueFilter.ALL; search=""; render() }
        })
        if (shown.isEmpty() && records.isNotEmpty())
            jobs.addView(TextView(this).apply { setText(R.string.queue_filter_empty) })
        val waiting = records.filter { it.phase == QueuePhase.QUEUED && it.ready && !it.usbStarted && it.confirmed == 0 }
        (shown.filter { !it.phase.terminal } + shown.filter { it.phase.terminal }.asReversed()).forEach { record ->
            val c = this
            val row = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, CaptUi.dp(c, 12), 0, CaptUi.dp(c, 12))
            }
            val icon = ImageView(c).apply {
                setImageResource(R.drawable.ui_ic_file)
                imageTintList = android.content.res.ColorStateList.valueOf(CaptUi.color(c, R.color.ui_muted))
                importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            row.addView(icon, LinearLayout.LayoutParams(CaptUi.dp(c, 24), CaptUi.dp(c, 24)).apply { marginEnd = CaptUi.dp(c, 12) })
            val progressText = TextView(c).apply {
                textSize = 13f
                setTextColor(CaptUi.color(c, R.color.ui_muted))
                setTextIsSelectable(true)
            }
            val detail = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(c).apply {
                    text = (record.documentName?.let { "$it\n" } ?: "") + (if (record.manualDuplex) getString(R.string.document_manual_duplex) + "\n" else "") + getString(R.string.ui_queue_job, record.id.toString().takeLast(6),
                        if (record.format == "SYSTEM_PDF") getString(R.string.system_pdf_format) else record.format)
                    textSize = 15f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextIsSelectable(true)
                })
                addView(progressText)
            }
            row.addView(detail, LinearLayout.LayoutParams(0, -2, 1f))
            val counter = TextView(c).apply {
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(CaptUi.dp(c, 12), 0, 0, 0)
            }
            row.addView(counter)
            val views = RowViews(progressText, counter)
            progressViews[record.id] = views
            bindProgress(record, views)
            jobs.addView(row)
            jobs.addView(Button(this).apply {
                setText(R.string.queue_details)
                setOnClickListener { showDetails(record.id) }
            })
            val waitingIndex = waiting.indexOfFirst { it.id == record.id }
            if (waitingIndex >= 0 && waiting.size > 1) {
                jobs.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(Button(this@PrintQueueActivity).apply {
                        setText(R.string.queue_move_up); isEnabled = !busy && waitingIndex > 0
                        setOnClickListener { runCatching { PrintQueueRuntime.moveWaiting(record.id, -1) } }
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(Button(this@PrintQueueActivity).apply {
                        setText(R.string.queue_move_down); isEnabled = !busy && waitingIndex < waiting.lastIndex
                        setOnClickListener { runCatching { PrintQueueRuntime.moveWaiting(record.id, 1) } }
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                })
            }
            val reprint = PrintQueueRuntime.reprintPlan(record.id)
            if (reprint != null) jobs.addView(Button(this).apply {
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
                        }.show()
                }
            })
            val editable = PrintQueueRuntime.editablePlan(record.id)
            if (editable != null) jobs.addView(Button(this).apply {
                setText(R.string.queue_edit_waiting)
                setOnClickListener { editWaiting(record, editable) }
            })
            if (record.phase == QueuePhase.WAITING_PAPER) {
                jobs.addView(TextView(this).apply {
                    setText(when (record.failure) {
                        "PRINTER_CLEAR_REQUIRED" -> R.string.queue_paper_recovery_help
                        PAPER_PREFLIGHT -> R.string.queue_paper_before_batch
                        else -> R.string.queue_paper_help
                    })
                })
                jobs.addView(Button(this).apply {
                    text = getString(R.string.queue_paper_continue, record.confirmed + 1)
                    isEnabled = !busy
                    setOnClickListener {
                        AlertDialog.Builder(this@PrintQueueActivity)
                            .setMessage(getString(R.string.queue_paper_confirm, record.confirmed + 1))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(R.string.queue_paper_continue_action) { _, _ ->
                                runCatching { PrintQueueService.continuePaper(this@PrintQueueActivity, record.id) }
                                    .onFailure { Toast.makeText(this@PrintQueueActivity,
                                        R.string.queue_start_failed, Toast.LENGTH_LONG).show() }
                            }.show()
                    }
                })
            }
            if (PrintQueueRuntime.canRecover(record.id)) {
                jobs.addView(TextView(this).apply { setText(R.string.queue_manual_recovery_help) })
                jobs.addView(Button(this).apply {
                    setText(R.string.queue_manual_recovery)
                    isEnabled = !busy && PrintQueueRuntime.recoverySlotAvailable()
                    setOnClickListener { manualRecovery(record) }
                })
                jobs.addView(Button(this).apply {
                    setText(R.string.queue_discard_recovery); isEnabled = !busy
                    setOnClickListener {
                        AlertDialog.Builder(this@PrintQueueActivity)
                            .setMessage(R.string.queue_discard_recovery_confirm)
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                runCatching { PrintQueueRuntime.discardRecovery(record.id) }
                            }.show()
                    }
                })
            }
            if (!record.phase.terminal) jobs.addView(Button(this).apply {
                setText(if (record.cancelRequested) R.string.system_cancelling else R.string.queue_cancel)
                isEnabled = !record.cancelRequested
                setOnClickListener {
                    runCatching { PrintQueueRuntime.cancel(record.id) }.onFailure {
                        Toast.makeText(this@PrintQueueActivity,R.string.failure_preparation,Toast.LENGTH_LONG).show()
                    }
                }
            })
            if (record.phase.terminal) jobs.addView(Button(this).apply {
                setText(R.string.queue_remove_history_item)
                isEnabled = !busy
                setOnClickListener {
                    AlertDialog.Builder(this@PrintQueueActivity).setMessage(R.string.queue_remove_history_confirm)
                        .setNegativeButton(android.R.string.cancel,null)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            runCatching { PrintQueueRuntime.removeHistory(record.id) }
                                .onFailure { Toast.makeText(this@PrintQueueActivity,R.string.failure_history,Toast.LENGTH_LONG).show() }
                            render()
                        }.show()
                }
            })
            CaptUi.divider(jobs)
        }
        jobs.addView(Button(this).apply {
            setText(R.string.support_report_share)
            CaptUi.button(this, flat = true, icon = R.drawable.ui_ic_share)
            setOnClickListener { SupportReportExport.share(this@PrintQueueActivity) }
        })
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("filter",filter.ordinal); outState.putString("search",search)
    }
    private fun configureFilter() {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24,0,24,0) }
        val mode = Spinner(this).apply {
            adapter = ArrayAdapter(this@PrintQueueActivity,android.R.layout.simple_spinner_dropdown_item,
                listOf(R.string.queue_filter_all,R.string.queue_filter_live,R.string.queue_filter_completed,R.string.queue_filter_failed).map { getString(it) })
            setSelection(filter.ordinal); panel.addView(this)
        }
        val input = EditText(this).apply {
            setSingleLine(true); hint = getString(R.string.queue_filter_query); setText(search)
            filters = arrayOf(android.text.InputFilter.LengthFilter(160)); panel.addView(this)
        }
        AlertDialog.Builder(this).setTitle(R.string.queue_filter_title).setView(panel)
            .setNegativeButton(android.R.string.cancel,null)
            .setNeutralButton(R.string.queue_filter_reset) { _, _ -> filter=QueueFilter.ALL; search=""; render() }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                filter=QueueFilter.entries[mode.selectedItemPosition.coerceIn(0,QueueFilter.entries.lastIndex)]
                search=input.text.toString().trim(); render()
            }.show()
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
            .setPositiveButton(android.R.string.ok,null).show()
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
                    }.show()
            }
        }
        dialog.show()
    }

    private fun manualRecovery(record: QueueRecord) {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.queue_manual_last_printed)
            setSingleLine(true)
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.queue_manual_recovery)
            .setMessage(getString(R.string.queue_manual_count, record.sheets, record.confirmed) +
                if (record.manualDuplex) "\n" + getString(R.string.queue_duplex_recovery) else "")
            .setView(input)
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
                AlertDialog.Builder(this)
                    .setMessage(getString(R.string.queue_manual_confirm, last + 1, record.sheets, record.sheets - last))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.queue_paper_continue_action) { _, _ ->
                        runCatching { PrintQueueService.recoverManual(this, record.id, last) }
                            .onFailure { Toast.makeText(this, R.string.queue_manual_recovery_failed, Toast.LENGTH_LONG).show() }
                    }.show()
            }
        }
        dialog.show()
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
        "CAPT_STATUS_CONFLICT" -> R.string.failure_status_conflict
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
