package com.cryonum.captusbprint

import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.view.Gravity
import com.cryonum.captusbprint.updates.UpdateSession
import com.cryonum.captusbprint.updates.UpdatePanel
import android.view.View
import com.cryonum.captusbprint.printservice.CanonUsbAvailability
import com.cryonum.captusbprint.usb.UsbAttachmentEpoch
import com.cryonum.captusbprint.queue.PrintQueueActivity
import com.cryonum.captusbprint.queue.QueuePhase
import com.cryonum.captusbprint.queue.PrintQueueRuntime
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.cryonum.captusbprint.BuildConfig
import com.cryonum.captusbprint.core.DiagnosticJson
import com.cryonum.captusbprint.core.CaptTestPagePreparation
import com.cryonum.captusbprint.usb.CaptPrinterStateStore
import com.cryonum.captusbprint.usb.CaptTestPrintEngine
import com.cryonum.captusbprint.usb.CaptTwoPagePrintEngine
import com.cryonum.captusbprint.usb.PermissionEvents
import com.cryonum.captusbprint.usb.UsbDiagnostic
import com.cryonum.captusbprint.usb.UsbRow
import com.cryonum.captusbprint.usb.UsbSnapshot
import com.cryonum.captusbprint.usb.UsbObservation
import com.cryonum.captusbprint.usb.UsbPermissionReceiver
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity() {
    private lateinit var updateSession: UpdateSession
    private lateinit var updatePanel: UpdatePanel
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var devices: LinearLayout
    private var currentReport: String = ""
    private var lastSnapshot: UsbSnapshot? = null
    private val diagnosticEvents = mutableListOf<Map<String, Any?>>()
    private var permissionRequestPending = false
    private var captProbeInProgress = false
    private val diagnosticCancelled = AtomicBoolean(false)
    private var rasterPreparationInProgress = false
    private var testPrintInProgress = false
    private val testPrintCancelled = AtomicBoolean(false)
    private var scanGeneration = 0
    private var receiverRegistered = false
    private val monitor = Handler(Looper.getMainLooper())
    private var monitoring = false
    private var observedKeys: Set<String>? = null
    private val pollUsb = object : Runnable {
        override fun run() {
            if (!monitoring) return
            val manager = getSystemService(Context.USB_SERVICE) as UsbManager
            val keys = runCatching { manager.deviceList.keys.toSet() }.getOrNull()
            if (keys != null && keys != observedKeys) {
                observedKeys = keys
                UsbObservation.record(keys.size)
                refresh()
            }
            monitor.postDelayed(this, 2500L)
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                monitor.removeCallbacks(pollUsb)
                monitor.post(pollUsb)
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun text(value: String): TextView = TextView(this).apply {
        this.text = value
        textSize = 16f
        setPadding(0, dp(6), 0, dp(6))
        setTextIsSelectable(true)
    }

    private fun button(title: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = title
            setOnClickListener { onClick() }
        }

    private enum class Page(val title: Int) {
        HOME(R.string.rd_home), USB(R.string.rd_connect), CHECK(R.string.rd_diagnostics),
        SETTINGS(R.string.rd_gear), SYSTEM(R.string.rd_system)
    }

    private var page = Page.HOME
    private lateinit var scrolling: ScrollView
    private lateinit var back: PageBack
    private val queueListener: () -> Unit = {
        if (monitoring && page == Page.HOME && !isDestroyed && homeSignature != homeState()) drawPage()
    }
    private var readiness: Boolean? = null
    private var homeSignature: List<Any?>? = null
    private var lastProbeEpoch = -1L
    private var scanning = true
    private var scanFailed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CaptUi.systemBars(window, this)
        updateSession = ViewModelProvider(this)[UpdateSession::class.java]
        updatePanel = UpdatePanel(this, updateSession)
        restoreDiagnosticEvents()
        status = text("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        devices = CaptUi.column(this).apply { setPadding(dp(16), dp(8), dp(16), dp(24)) }
        scrolling = ScrollView(this).apply { isFillViewport = true; addView(devices) }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(scrolling) { view, insets ->
            val safe = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                androidx.core.view.WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(scrolling)
        back = PageBack(this) { open(Page.HOME) }
        val initial = if (intent.action == ACTION_USB) Page.USB else Page.HOME
        page = Page.entries.getOrNull(savedInstanceState?.getInt("page") ?: -1) ?: initial
        drawPage()
        scrolling.post { scrolling.scrollTo(0, savedInstanceState?.getInt("scroll") ?: 0) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("page", page.ordinal)
        outState.putInt("scroll", scrolling.scrollY)
    }

    private fun open(target: Page) {
        if (target == Page.HOME && page == Page.USB && intent.action == ACTION_USB) {
            finish()
            return
        }
        page = target
        drawPage()
        scrolling.scrollTo(0, 0)
    }

    private fun pickFile() {
        startActivity(Intent(this, DocumentActivity::class.java).setAction(DocumentActivity.PICK))
    }
    private fun openQueue() = startActivity(Intent(this, PrintQueueActivity::class.java))
    private fun systemSettings() {
        runCatching { startActivity(Intent(android.provider.Settings.ACTION_PRINT_SETTINGS)) }
            .onFailure { Toast.makeText(this, R.string.system_settings_unavailable, Toast.LENGTH_LONG).show() }
    }

    private fun caption(id: Int) = CaptUi.label(this, getString(id), tone = R.color.ui_muted, small = true)
    private fun link(title: Int, icon: Int, action: () -> Unit) =
        button(getString(title), action).apply { CaptUi.row(this, icon) }

    private fun reportLink() =
        button(getString(R.string.support_report_share)) { SupportReportExport.share(this@MainActivity) }.apply {
            CaptUi.row(this, R.drawable.ui_ic_share)
        }

    private fun drawPage() {
        if (isFinishing || isDestroyed) return
        val c = this
        (status.parent as? android.view.ViewGroup)?.removeView(status)
        devices.removeAllViews()
        val home = page == Page.HOME
        back.active(!home)
        val bar = CaptUi.title(c, page.title, !home)
        if (home) {
            bar.addView(CaptUi.icon(c, R.drawable.ui_ic_gear, R.string.rd_gear) { open(Page.SETTINGS) })
        } else bar.getChildAt(0).setOnClickListener { open(Page.HOME) }
        devices.addView(bar)
        val printers = lastSnapshot?.devices.orEmpty().filter { it.profile?.modelName == "Canon LBP2900" }
        val row = printers.singleOrNull()
        val ready = row?.permissionGranted == true
        val state = when {
            scanFailed -> R.string.ui_usb_scan_error
            scanning && lastSnapshot == null -> R.string.ui_usb_checking
            printers.size > 1 -> R.string.system_usb_multiple
            row == null -> R.string.rd_plug
            !ready -> R.string.rd_grant
            else -> R.string.rd_linked
        }
        when (page) {
            Page.HOME -> homePage(ready, state)
            Page.USB -> {
                if (row != null) devices.addView(caption(R.string.rd_found))
                val steps = CaptUi.card(c)
                if (row != null) {
                    steps.addView(CaptUi.label(c, getString(R.string.rd_cable), R.drawable.ui_ic_ok, R.color.ui_ok))
                    steps.addView(caption(R.string.rd_established))
                    CaptUi.divider(steps)
                }
                steps.addView(CaptUi.label(c, getString(state),
                    if (ready) R.drawable.ui_ic_ok else R.drawable.ui_ic_clock,
                    if (ready) R.color.ui_ok else R.color.ui_warning, bold = true))
                if (row != null && !ready) {
                    steps.addView(caption(R.string.rd_grant_body))
                    steps.addView(caption(R.string.rd_grant_hint))
                }
                devices.addView(steps, CaptUi.gap(c))
                if (row != null && !ready) {
                    devices.addView(CaptUi.action(c, R.string.rd_ask, true, R.drawable.ui_ic_usb) {
                        requestUsbAccess(row)
                    }.apply { isEnabled = !permissionRequestPending }, CaptUi.gap(c))
                    if (permissionRequestPending || returnAfterGrant) devices.addView(CaptUi.label(c, PermissionEvents.outcome, small = true))
                }
                devices.addView(CaptUi.action(c, R.string.rd_recheck, icon = R.drawable.ui_ic_refresh) {
                    recordEvent("RefreshUsb", "requested", "User requested USB rescan")
                    refresh()
                }, CaptUi.gap(c))
                CaptUi.fold(devices, R.string.rd_not_found, caption(R.string.rd_cable_hint))
                devices.addView(link(R.string.rd_offline, R.drawable.ui_ic_file) { pickFile() })
            }
            Page.SYSTEM -> {
                val card = CaptUi.card(c)
                card.addView(CaptUi.label(c, getString(R.string.rd_system_body)))
                card.addView(link(R.string.rd_system_open, R.drawable.ui_ic_printer) { systemSettings() })
                devices.addView(card)
            }
            Page.CHECK -> checks(row?.takeIf { ready }, state)
            Page.SETTINGS -> settings()
        }
    }

    private fun homeState(): List<Any?> {
        val records = PrintQueueRuntime.snapshot()
        return listOf(PrintQueueRuntime.maintenanceState(), PrintQueueRuntime.isPaused(),
            PrintQueueRuntime.pendingSystemJobs().size,
            records.count { !it.phase.terminal }, records.any { it.phase == QueuePhase.WAITING_PAPER },
            records.any { it.phase == QueuePhase.OUTCOME_UNKNOWN && !it.outcomeReviewed }, UsbAttachmentEpoch.current())
    }

    private fun homePage(ready: Boolean, state: Int) {
        homeSignature = homeState()
        val c = this
        val records = PrintQueueRuntime.snapshot()
        val live = records.count { !it.phase.terminal }
        val paused = PrintQueueRuntime.isPaused()
        val maintenance = PrintQueueRuntime.maintenanceState()
        val clearPause = paused && live == 0 && ready && maintenance in setOf("", "CLEARED") &&
            PrintQueueRuntime.pendingSystemJobs().isEmpty() &&
            records.none { it.phase == QueuePhase.OUTCOME_UNKNOWN && !it.outcomeReviewed }
        val printer = CaptUi.card(c)
        printer.addView(CaptUi.label(c, getString(R.string.rd_model), R.drawable.ui_ic_printer,
            bold = true).apply { textSize = 20f })
        printer.addView(CaptUi.label(c, getString(if (ready && paused) R.string.rd_usb else state),
            R.drawable.ui_ic_usb, R.color.ui_muted))
        if (ready) {
            val probe = readiness.takeIf { lastProbeEpoch == UsbAttachmentEpoch.current() }
            val verified = probe == true || (probe == null && maintenance == "CLEARED" &&
                CaptPrinterStateStore.snapshot(c).optBoolean("paperReady"))
            val line = when {
                maintenance == "CLEAR_REJECTED" -> R.string.clear_rejected
                maintenance == "VERIFY_REJECTED" -> R.string.verify_rejected
                maintenance == "WRITE_UNCERTAIN" -> R.string.write_uncertain
                maintenance == "WAITING_WRITER" -> R.string.writer_busy
                maintenance == "PAPER_NOT_READY" -> R.string.verify_printer_unknown
                maintenance == "REQUIRED" -> R.string.queue_clear_required
                maintenance == "TEST_BUSY" -> R.string.queue_test_busy
                maintenance == "BUSY" -> R.string.queue_clear_busy
                maintenance == "PAPER_OUT" || records.any { it.phase == QueuePhase.WAITING_PAPER } -> R.string.rd_paper
                probe == false -> R.string.rd_check_ready
                paused && verified -> R.string.rd_idle
                !paused && live == 0 && verified -> R.string.rd_ready
                else -> R.string.rd_tip_ready
            }
            val ok = line == R.string.rd_ready || line == R.string.rd_idle
            printer.addView(CaptUi.label(c, getString(line),
                if (ok) R.drawable.ui_ic_ok else R.drawable.ui_ic_checklist,
                if (ok && !paused) R.color.ui_ok else R.color.ui_ink, small = !ok).apply {
                if (line == R.string.rd_ready)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ui_ic_ok, 0, R.drawable.ui_ic_dot, 0)
            })
        } else printer.addView(link(R.string.rd_connect, R.drawable.ui_ic_usb) { open(Page.USB) })
        if (!paused) {
            CaptUi.divider(printer)
            printer.addView(CaptUi.label(c, if (live == 0) getString(R.string.rd_empty) else
                getString(R.string.rd_queued, live), R.drawable.ui_ic_queue))
        }
        devices.addView(printer, CaptUi.gap(c))
        if (paused) {
            val banner = CaptUi.card(c, R.color.ui_amber, R.color.ui_amber)
            banner.addView(CaptUi.label(c, getString(R.string.rd_paused), R.drawable.ui_ic_pause, R.color.ui_warning, bold = true))
            banner.addView(CaptUi.label(c, when {
                records.any { it.phase == QueuePhase.OUTCOME_UNKNOWN && !it.outcomeReviewed } -> getString(R.string.rd_inspect)
                clearPause -> getString(R.string.rd_paused_body)
                live > 0 -> getString(R.string.rd_queued, live)
                else -> getString(R.string.rd_open_queue)
            }, small = true))
            devices.addView(banner, CaptUi.gap(c, 16))
        }
        val menu = CaptUi.card(c)
        if (clearPause) {
            devices.addView(CaptUi.action(c, R.string.queue_enable_new, true, R.drawable.ui_ic_ok) {
                val attempt = PrintAttempts.begin(c, "QUEUE_RESUME")
                runCatching {
                    val epoch = UsbAttachmentEpoch.current()
                    val usb = checkNotNull(CanonUsbAvailability.grantedDevice(c))
                    PrintQueueRuntime.resumeAfterInspection(false, usb.deviceName, epoch, emptySet(), emptySet())
                }.onSuccess { PrintAttempts.record(c, attempt, "INTAKE_ENABLED") }.onFailure {
                    PrintAttempts.record(c, attempt, "REJECTED", "QUEUE_CHANGED")
                    Toast.makeText(c, R.string.queue_refresh_required, Toast.LENGTH_LONG).show()
                }
                drawPage()
            }, CaptUi.gap(c, 16))
            devices.addView(caption(R.string.rd_no_auto).apply { gravity = Gravity.CENTER })
        } else if (paused) {
            devices.addView(CaptUi.action(c, R.string.rd_open_queue, true, R.drawable.ui_ic_queue) { openQueue() }, CaptUi.gap(c, 16))
        } else {
            devices.addView(CaptUi.action(c, R.string.document_pick, true, R.drawable.ui_ic_file) { pickFile() }, CaptUi.gap(c, 16))
            devices.addView(caption(R.string.rd_formats).apply { gravity = Gravity.CENTER })
            devices.addView(caption(R.string.rd_media).apply { gravity = Gravity.CENTER })
        }
        if (!paused || clearPause) {
            menu.addView(link(if (paused) R.string.rd_open_queue else R.string.queue_title, R.drawable.ui_ic_queue) { openQueue() })
            CaptUi.divider(menu)
        }
        if (paused) {
            menu.addView(link(R.string.document_pick, R.drawable.ui_ic_file) { pickFile() })
        } else {
            menu.addView(link(R.string.rd_diagnostics, R.drawable.ui_ic_checklist) { open(Page.CHECK) })
            CaptUi.divider(menu)
            menu.addView(link(R.string.rd_system, R.drawable.ui_ic_printer) { open(Page.SYSTEM) })
        }
        CaptUi.divider(menu)
        if (paused && (testPrintInProgress || captProbeInProgress || rasterPreparationInProgress)) {
            menu.addView(link(R.string.rd_diagnostics, R.drawable.ui_ic_checklist) { open(Page.CHECK) })
            CaptUi.divider(menu)
        }
        menu.addView(reportLink())
        devices.addView(menu, CaptUi.gap(c, 16))
    }

    private fun checks(row: UsbRow?, state: Int) {
        val c = this
        val working = testPrintInProgress || captProbeInProgress || rasterPreparationInProgress
        devices.addView(CaptUi.label(c, getString(R.string.rd_model) + " · " + getString(state), R.drawable.ui_ic_usb))
        if (row == null) devices.addView(link(R.string.rd_connect, R.drawable.ui_ic_usb) { open(Page.USB) })
        val local = CaptUi.card(c)
        local.addView(CaptUi.label(c, getString(R.string.rd_diagnosis), bold = true))
        local.addView(CaptUi.action(c, R.string.rd_probe, true) { row?.let { diagnosePrinter(it) } }
            .apply { isEnabled = !working && row != null })
        local.addView(caption(R.string.rd_probe_hint))
        local.addView(CaptUi.action(c, R.string.rd_prepare) { prepareTestPageOffline() }
            .apply { isEnabled = !working }, CaptUi.gap(c))
        local.addView(caption(R.string.rd_prepare_hint))
        devices.addView(local, CaptUi.gap(c))
        val paper = CaptUi.card(c)
        paper.addView(CaptUi.label(c, getString(R.string.rd_on_paper), bold = true))
        paper.addView(CaptUi.label(c, getString(R.string.rd_warn_print), R.drawable.ui_ic_alert, R.color.ui_warning, true))
        paper.addView(CaptUi.action(c, R.string.rd_one) {
            if (row != null) AlertDialog.Builder(c).setTitle(R.string.rd_one).setMessage(R.string.rd_warn_print)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.rd_one) { _, _ -> printExperimentalTestPage(row) }.show()
        }.apply { isEnabled = !working && row != null }, CaptUi.gap(c))
        paper.addView(CaptUi.action(c, R.string.rd_two) { row?.let { confirmTwoPagePrint(it) } }
            .apply { isEnabled = !working && row != null }, CaptUi.gap(c))
        if (testPrintInProgress) paper.addView(CaptUi.action(c, R.string.cancel_test_page) {
            testPrintCancelled.set(true)
            status.setText(R.string.test_page_cancel_requested)
            recordEvent("CancelTestPage", "requested", "User requested test cancellation")
        })
        if (working) paper.addView(caption(R.string.rd_wait_check))
        devices.addView(paper, CaptUi.gap(c, 16))
        diagnosticEvents.lastOrNull { it["action"] == "PrinterDiagnostics" }?.let { event ->
            val time = runCatching { java.time.Instant.parse(event["timeUtc"].toString()).toEpochMilli() }.getOrNull()
            if (time != null) devices.addView(CaptUi.label(c, getString(R.string.rd_last_check,
                java.text.DateFormat.getDateTimeInstance(3, 3).format(Date(time))), bold = true))
            if (status.text.isBlank()) status.text = event["summary"]?.toString()
        }
        devices.addView(status)
        devices.addView(reportLink())
    }

    private fun settings() {
        val c = this
        val print = CaptUi.card(c)
        print.addView(CaptUi.label(c, getString(R.string.rd_home), bold = true))
        print.addView(android.widget.Switch(c).apply {
            setText(R.string.rd_memory)
            minimumHeight = dp(48)
            isChecked = PrintQueueRuntime.lowMemoryMode()
            setOnCheckedChangeListener { _, checked -> PrintQueueRuntime.setLowMemoryMode(checked) }
        })
        CaptUi.divider(print)
        val current = PrintQueueRuntime.requestedBatchLimit()
        val sizes = listOf(0, 1, 4, 8, 16)
        val labels = sizes.map { if (it == 0) getString(R.string.rd_auto)
            else resources.getQuantityString(R.plurals.rd_sides, it, it) }.toTypedArray()
        print.addView(link(R.string.rd_batch, 0) {
            AlertDialog.Builder(c).setTitle(R.string.rd_batch)
                .setSingleChoiceItems(labels, sizes.indexOf(current)) { dialog, index ->
                    PrintQueueRuntime.setRequestedBatchLimit(sizes[index])
                    dialog.dismiss()
                    drawPage()
                }.setNegativeButton(android.R.string.cancel, null).show()
        }.apply { text = getString(R.string.rd_batch) + " · " + labels[sizes.indexOf(current)] })
        CaptUi.divider(print)
        print.addView(link(R.string.rd_system_open, 0) { systemSettings() })
        devices.addView(print, CaptUi.gap(c))
        val store = CaptUi.card(c)
        store.addView(CaptUi.label(c, getString(R.string.rd_storage), bold = true))
        store.addView(android.widget.Switch(c).apply {
            setText(R.string.rd_retain)
            minimumHeight = dp(48)
            isChecked = PrintQueueRuntime.keepCompletedPdf()
            setOnCheckedChangeListener { _, checked ->
                fun save() {
                    runCatching { PrintQueueRuntime.setKeepCompletedPdf(checked) }.onFailure {
                        Toast.makeText(c, R.string.failure_history, Toast.LENGTH_LONG).show()
                    }
                    drawPage()
                }
                if (checked) save() else AlertDialog.Builder(c).setMessage(R.string.queue_disable_retention_confirm)
                    .setNegativeButton(android.R.string.cancel) { _, _ -> drawPage() }
                    .setOnCancelListener { drawPage() }
                    .setPositiveButton(android.R.string.ok) { _, _ -> save() }.show()
            }
        })
        store.addView(caption(R.string.rd_retention))
        devices.addView(store, CaptUi.gap(c, 16))
        val app = CaptUi.card(c)
        app.addView(CaptUi.label(c, getString(R.string.rd_app), bold = true))
        app.addView(caption(R.string.rd_version))
        app.addView(CaptUi.label(c, getString(
            R.string.rd_version_value, getString(R.string.app_name),
            BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE
        )))
        CaptUi.divider(app)
        (updatePanel.view.parent as? android.view.ViewGroup)?.removeView(updatePanel.view)
        val update = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL }
        update.addView(CaptUi.action(c, R.string.updates_check) { updatePanel.check() }.apply {
            CaptUi.row(this, arrow = 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        update.addView(updatePanel.view, LinearLayout.LayoutParams(dp(56), dp(56)))
        app.addView(update)
        CaptUi.divider(app)
        app.addView(link(R.string.rd_legal, 0) { com.cryonum.captusbprint.office.OfficeLicenses.show(c) })
        devices.addView(app, CaptUi.gap(c, 16))
        devices.addView(caption(R.string.rd_footer).apply { gravity = Gravity.CENTER }, CaptUi.gap(c, 16))
    }

    companion object { const val ACTION_USB = "com.cryonum.captusbprint.USB_STATUS" }

    override fun onStart() {
        super.onStart()
        PrintQueueRuntime.addListener(queueListener)
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
    }

    override fun onResume() {
        super.onResume()
        updatePanel.resume()
        PermissionEvents.listener = {
            if (permissionRequestPending) {
                permissionRequestPending = false
                recordEvent("UsbPermission", "result", PermissionEvents.outcome)
            }
            refresh()
        }
        if (permissionRequestPending &&
            PermissionEvents.outcome != getString(R.string.permission_pending)
        ) {
            permissionRequestPending = false
            recordEvent("UsbPermission", "result", PermissionEvents.outcome)
            refresh()
        }
        monitoring = true
        observedKeys = null
        monitor.post(pollUsb)
    }

    override fun onPause() {
        updatePanel.pause()
        diagnosticCancelled.set(true)
        monitoring = false
        monitor.removeCallbacks(pollUsb)
        PermissionEvents.listener = null
        super.onPause()
    }

    override fun onStop() {
        if (receiverRegistered) {
            unregisterReceiver(usbReceiver)
            receiverRegistered = false
        }
        PrintQueueRuntime.removeListener(queueListener)
        super.onStop()
    }

    override fun onDestroy() {
        scanGeneration += 1
        testPrintCancelled.set(true)
        diagnosticCancelled.set(true)
        worker.shutdown() // Let an aligned print session acknowledge cancel/release.
        super.onDestroy()
    }

    private fun refresh() {
        val generation = ++scanGeneration
        scanning = true
        scanFailed = false
        worker.execute {
            val scan = runCatching { UsbDiagnostic.scan(applicationContext) }
            runOnUiThread {
                if (isFinishing || isDestroyed || generation != scanGeneration) return@runOnUiThread
                scanning = false
                scan.onSuccess { render(it) }.onFailure {
                    val reason = it.javaClass.simpleName
                    scanFailed = true
                    lastSnapshot = null
                    drawPage()
                    currentReport = "Diagnostic scan failed: " + reason +
                        "\nNo print commands were sent.\n"
                    recordEvent("UsbScan", "failed", reason)
                }
            }
        }
    }

    private fun render(snapshot: UsbSnapshot) {
        lastSnapshot = snapshot
        currentReport = snapshot.report + "\n" + UsbObservation.reportLine() +
            "\nUSB permission event in current session: " + PermissionEvents.outcome +
            "\nCurrent USB permission state is listed per device above.\n"
        saveDiagnosticSnapshot()
        if (page == Page.USB && snapshot.devices.filter { it.profile?.modelName == "Canon LBP2900" }
                .singleOrNull()?.permissionGranted == true && permissionRequestPending.not() &&
                returnAfterGrant) {
            returnAfterGrant = false
            open(Page.HOME)
        } else if (page != Page.SETTINGS && page != Page.SYSTEM) drawPage()
    }

    private var returnAfterGrant = false
    private fun requestUsbAccess(row: UsbRow) {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager
        val device = manager.deviceList.values.firstOrNull { it.deviceName == row.deviceKey }
        if (device == null) {
            recordEvent("UsbPermission", "failed", "USB device no longer enumerated")
            refresh()
            return
        }
        if (manager.hasPermission(device)) {
            recordEvent("UsbPermission", "already_granted", "Permission from UsbManager")
            refresh()
            return
        }
        try {
            val permissionIntent = Intent(this, UsbPermissionReceiver::class.java).apply {
                action = PermissionEvents.ACTION
            }
            val pending = PendingIntent.getBroadcast(
                this, device.deviceId, permissionIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            PermissionEvents.outcome = getString(R.string.permission_pending)
            returnAfterGrant = true
            permissionRequestPending = true
            manager.requestPermission(device, pending)
            drawPage()
        } catch (error: Exception) {
            permissionRequestPending = false
            PermissionEvents.outcome = "Ошибка запроса USB: " + error.javaClass.simpleName
            recordEvent("UsbPermission", "failed", PermissionEvents.outcome)
            refresh()
        }
    }

    private fun diagnosePrinter(row: UsbRow) {
        if (captProbeInProgress || testPrintInProgress || rasterPreparationInProgress) return
        val checkedEpoch = UsbAttachmentEpoch.current()
        captProbeInProgress = true
        diagnosticCancelled.set(false)
        status.text = getString(R.string.printer_diagnostics_running)
        drawPage()
        worker.execute {
            val result = PrinterDiagnostics.run(applicationContext, row,
                { diagnosticCancelled.get() || Thread.currentThread().isInterrupted }) { command ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && !diagnosticCancelled.get())
                        status.text = getString(R.string.probe_capt_running, command)
                }
            }
            runOnUiThread {
                captProbeInProgress = false
                lastProbeEpoch = checkedEpoch
                readiness = result.outcome == "completed" && result.report["assessment"] == "NO_KNOWN_BLOCKERS" &&
                    result.report["transferParametersUsable"] == true
                // Persist even when the user leaves or Android recreates this Activity.
                val saved = recordEvent("PrinterDiagnostics", result.outcome, result.summary,
                    decoded = result.report, reportLine = result.summary)
                if (isFinishing || isDestroyed) return@runOnUiThread
                drawPage()
                val message = if (saved) result.summary else getString(R.string.printer_diagnostics_save_failed)
                val details = (result.report["steps"] as? List<*>)?.mapNotNull { it as? Map<*, *> }
                    ?.joinToString("\n") { step ->
                        "${step["action"]}: ${step["reportText"] ?: step["summary"] ?: step["reason"]}"
                    }.orEmpty()
                currentReport += "\n" + message + "\n" + details + "\n"
                status.text = message
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun prepareTestPageOffline() {
        if (rasterPreparationInProgress || captProbeInProgress || testPrintInProgress) return
        rasterPreparationInProgress = true
        drawPage()
        status.text = getString(R.string.preparing_test_page)
        worker.execute {
            val prepared = runCatching { CaptTestPagePreparation.prepare() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                rasterPreparationInProgress = false
                val details = prepared.fold(
                    { page ->
                        "A4 600dpi ${page.widthPixels}x${page.heightPixels}; " +
                            "bands=${page.bands}; rawBytes=${page.rawBytes}; " +
                            "compressedBytes=${page.compressedBytes}; " +
                            "maxBandBytes=${page.maxBandBytes}; " +
                            "sha256=${page.compressedSha256}; " +
                            "descriptorBytes=${page.descriptorBytes}; " +
                            "no page data sent to USB."
                    },
                    { error ->
                        "HISCOA local preparation failed: ${error.javaClass.simpleName}; no USB transfer."
                    }
                )
                val metrics = prepared.getOrNull()?.let { page ->
                    mapOf<String, Any?>(
                        "widthPixels" to page.widthPixels,
                        "heightPixels" to page.heightPixels,
                        "bands" to page.bands,
                        "rawBytes" to page.rawBytes,
                        "compressedBytes" to page.compressedBytes,
                        "maxBandBytes" to page.maxBandBytes,
                        "compressedSha256" to page.compressedSha256,
                        "descriptorBytes" to page.descriptorBytes,
                        "usbPrintCommandSent" to false
                    )
                } ?: emptyMap()
                recordEvent("PrepareTestPage", if (prepared.isSuccess) "success" else "failed",
                    details, decoded = metrics, reportLine = details)
                currentReport += "\n" + details + "\n"
                status.setText(if (prepared.isSuccess) R.string.rd_prepared else R.string.rd_prepare_failed)
                drawPage()
            }
        }
    }

    private fun printExperimentalTestPage(row: UsbRow) {
        if (testPrintInProgress || captProbeInProgress || rasterPreparationInProgress) return
        testPrintInProgress = true
        readiness = null
        drawPage()
        testPrintCancelled.set(false)
        status.text = getString(R.string.test_page_started)
        val printGeneration = CaptPrinterStateStore.generation()
        val attemptId = PrintAttempts.begin(this, "TEST_ONE_PAGE")
        worker.execute {
            val result = CaptTestPrintEngine.run(applicationContext, row.deviceKey,
                { testPrintCancelled.get() || CaptPrinterStateStore.generation() != printGeneration }) { progress ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) status.text = progress
                }
            }
            PrintAttempts.record(applicationContext, attemptId, result.outcome.uppercase(), result.failureCode,
                sessionId = result.protocolDiagnostics["sessionId"] as? String)
            runOnUiThread {
                testPrintInProgress = false
                val last = result.trace.lastOrNull().orEmpty()
                val detail = "CAPT test print: ${result.outcome}; stage=${result.stage}; " +
                    "sentPrintDataBytes=${result.sentPrintDataBytes}; " +
                    "printerCompletedCounter=${result.printerConfirmedPages ?: "unavailable"}; $last"
                currentReport += "\n" + detail + "\n"
                val saved = recordEvent("PrintTestPage", result.outcome, result.summary,
                    result.lastStatusFrameHex,
                    mapOf<String, Any?>(
                        "attemptId" to attemptId, "failureCode" to result.failureCode,
                        "stage" to result.stage,
                        "sentPrintDataBytes" to result.sentPrintDataBytes,
                        "compressedSha256" to result.compressedSha256,
                        "printerConfirmedPages" to result.printerConfirmedPages,
                        "protocolDiagnostics" to result.protocolDiagnostics, "trace" to result.trace,
                        "automaticRetry" to false
                    ), detail)
                if (isFinishing || isDestroyed) return@runOnUiThread
                drawPage()
                if (!saved) {
                    status.text = result.summary + "\n" + getString(R.string.printer_diagnostics_save_failed)
                    return@runOnUiThread
                }
                status.text = result.summary
                Toast.makeText(this, result.summary, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun confirmTwoPagePrint(row: UsbRow) {
        if (testPrintInProgress || captProbeInProgress || rasterPreparationInProgress) return
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.two_page_confirm_title))
            .setMessage(getString(R.string.two_page_confirm_message))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(getString(R.string.two_page_confirm_action)) { _, _ ->
                printExperimentalTwoPages(row)
            }
            .show()
    }

    private fun printExperimentalTwoPages(row: UsbRow) {
        if (testPrintInProgress || captProbeInProgress || rasterPreparationInProgress) return
        testPrintInProgress = true
        readiness = null
        drawPage()
        testPrintCancelled.set(false)
        status.text = getString(R.string.two_page_started)
        val printGeneration = CaptPrinterStateStore.generation()
        val attemptId = PrintAttempts.begin(this, "TEST_TWO_PAGES")
        worker.execute {
            val result = CaptTwoPagePrintEngine.run(applicationContext, row.deviceKey,
                { testPrintCancelled.get() || CaptPrinterStateStore.generation() != printGeneration }) { message ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) status.text = message
                }
            }
            PrintAttempts.record(applicationContext, attemptId, result.outcome.uppercase(), result.failureCode,
                sessionId = result.protocolDiagnostics["sessionId"] as? String)
            runOnUiThread {
                testPrintInProgress = false
                val detail = "CAPT two-page experiment: ${result.outcome}; stage=${result.stage}; " +
                    "sentPrintDataBytes=${result.sentPrintDataBytes}; " +
                    "confirmedPages=${result.printerConfirmedPages ?: "unavailable"}; " +
                    result.trace.lastOrNull().orEmpty()
                currentReport += "\n" + detail + "\n"
                val saved = recordEvent("PrintTwoTestPages", result.outcome, result.summary,
                    result.lastStatusFrameHex,
                    mapOf<String, Any?>(
                        "attemptId" to attemptId, "failureCode" to result.failureCode,
                        "stage" to result.stage,
                        "requestedPages" to 2,
                        "oneReservedCaptJob" to true,
                        "sentPrintDataBytes" to result.sentPrintDataBytes,
                        "compressedSha256" to result.compressedSha256,
                        "printerConfirmedPages" to result.printerConfirmedPages,
                        "protocolDiagnostics" to result.protocolDiagnostics, "trace" to result.trace,
                        "automaticRetry" to false
                    ), detail)
                if (isFinishing || isDestroyed) return@runOnUiThread
                drawPage()
                if (!saved) {
                    status.text = result.summary + "\n" + getString(R.string.printer_diagnostics_save_failed)
                    return@runOnUiThread
                }
                status.text = result.summary
                Toast.makeText(this, result.summary, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun utcNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    private fun recordEvent(
        action: String,
        outcome: String,
        summary: String,
        rawFrameHex: String? = null,
        decoded: Map<String, Any?> = emptyMap(),
        reportLine: String? = null
    ): Boolean {
        diagnosticEvents.add(linkedMapOf(
            "eventId" to java.util.UUID.randomUUID().toString(),
            "timeUtc" to utcNow(),
            "action" to action,
            "outcome" to outcome,
            "summary" to summary,
            "rawResponseFrameHex" to rawFrameHex,
            "decoded" to decoded,
            "reportText" to reportLine,
            "printedPages" to if (outcome == "printer_counter_confirmed") when (action) {
                "PrintTestPage" -> 1
                "PrintTwoTestPages" -> 2
                else -> null
            } else null
        ))
        if (diagnosticEvents.size > 64) diagnosticEvents.removeAt(0)
        return saveDiagnosticSnapshot()
    }

    private fun jsonReport(): String {
        val snapshot = lastSnapshot
        val report = linkedMapOf<String, Any?>(
            "schemaVersion" to 1,
            "generatedAtUtc" to utcNow(),
            "app" to linkedMapOf(
                "name" to "CAPT USB Print",
                "versionName" to BuildConfig.VERSION_NAME,
                "versionCode" to BuildConfig.VERSION_CODE,
                "sourceRevision" to BuildConfig.SOURCE_REVISION
            ),
            "scan" to linkedMapOf(
                "available" to (snapshot != null),
                "deviceCount" to snapshot?.devices?.size,
                "devices" to (snapshot?.devices?.map {
                    linkedMapOf(
                        "label" to it.title,
                        "vendorId" to it.vendorId,
                        "productId" to it.productId,
                        "vendorIdHex" to String.format(Locale.ROOT, "%04X", it.vendorId),
                        "productIdHex" to String.format(Locale.ROOT, "%04X", it.productId),
                        "permissionGranted" to it.permissionGranted,
                        "profile" to it.profile?.modelName,
                        "protocolFamily" to it.profile?.protocolFamily
                    )
                } ?: emptyList<Any>()),
                "reportText" to (snapshot?.report ?: currentReport),
                "usbObservation" to UsbObservation.reportLine(),
                "permissionEventInSession" to PermissionEvents.outcome
            ),
            "commands" to diagnosticEvents.toList(),
            "lastUpdateDownload" to getSharedPreferences("app_update_diagnostics", MODE_PRIVATE).all,
            "historyPolicy" to mapOf("maxEvents" to com.cryonum.captusbprint.core.DiagnosticEventRetention.MAX_EVENTS,
                "maxEventBytesTotal" to com.cryonum.captusbprint.core.DiagnosticEventRetention.MAX_EVENTS_BYTES,
                "wholeSessionEviction" to true),
            "note" to "USB scans are read-only. PrintTestPage is an explicitly initiated physical print attempt; printedPages counts only pages confirmed for that event by CAPT counters, not visually verified sheets. No document raster or serial number is included. Events are saved as private JSON; only the share button exports them."
        )
        return DiagnosticJson.stringify(report) + "\n"
    }

    private val diagnosticHistory: DiagnosticHistory by lazy {
        DiagnosticHistory(File(filesDir, "capt-diagnostic-latest.json"))
    }

    private fun saveDiagnosticSnapshot(): Boolean {
        val saved = diagnosticHistory.save(jsonReport())
        if (saved) {
            diagnosticEvents.clear()
            diagnosticEvents.addAll(diagnosticHistory.loadEvents())
        }
        return saved
    }

    private fun restoreDiagnosticEvents() {
        diagnosticEvents.addAll(diagnosticHistory.loadEvents())
    }


}
