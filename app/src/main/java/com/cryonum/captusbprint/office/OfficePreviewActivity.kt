package com.cryonum.captusbprint.office

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.*
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.cryonum.captusbprint.DocumentPreviewPanel
import com.cryonum.captusbprint.CaptUi
import com.cryonum.captusbprint.DocumentSubmission
import com.cryonum.captusbprint.SupportReportExport
import com.cryonum.captusbprint.document.HeldHandoff
import com.cryonum.captusbprint.R
import com.cryonum.captusbprint.core.JobSpecification
import com.cryonum.captusbprint.core.Orientation
import com.cryonum.captusbprint.queue.PrintQueueActivity
import java.io.File
import java.io.InputStream
import java.util.UUID

/**
 * Shared production/synthetic Office workflow over a private source.
 * Debug/probe subclasses provide ONLY fixed synthetic assets; no Intent file paths or URIs.
 * User intake uses a validated private snapshot; no external path reaches the renderer.
 */
internal abstract class OfficePreviewActivity : Activity() {
    protected abstract val officeKind: OfficeKind
    protected abstract fun openSource(): InputStream
    protected open val service: Class<out OfficeWorkerService> get() = OfficeWorkerService::class.java
    protected open val allowQueue: Boolean get() = false
    protected open val sourceAvailable: Boolean get() = true
    protected open val sourceDescription: Int get() = R.string.office_internal_fixture
    protected open val documentName: String? get() = null
    private lateinit var preparation: OfficePreviewPreparation
    private lateinit var preview: DocumentPreviewPanel
    private lateinit var message: TextView
    private lateinit var geometry: TextView
    private lateinit var sheetRows: LinearLayout
    private lateinit var fit: Switch
    private lateinit var sheetChoice: Button
    private lateinit var scroll: ScrollView
    private lateinit var acknowledge: CheckBox
    private lateinit var range: EditText
    private lateinit var parity: Spinner
    private lateinit var reverse: CheckBox
    private lateinit var copies: EditText
    private lateinit var collate: CheckBox
    private lateinit var tonerSaver: CheckBox
    private lateinit var contrast: Spinner
    private val contrastChoices = listOf(50,75,100,125,150,175,200)
    private fun selectedContrast() = contrastChoices[contrast.selectedItemPosition.coerceIn(0, contrastChoices.lastIndex)]
    private lateinit var print: Button
    private lateinit var cancel: Button
    private lateinit var retry: Button
    private lateinit var firstSelected: Button
    private lateinit var reviewHint: TextView
    private lateinit var queueMessage: TextView
    private var failedRenderPage: Int? = null
    private var dialog: AlertDialog? = null
    @Volatile private var foregroundVersion = 0L
    private var preparationAttempt: DocumentSubmission? = null
    private var queueAttempt: DocumentSubmission? = null
    private var bitmap: Bitmap? = null
    private var metadata: OfficePreviewMetadata? = null
    private var lastFailure: OfficeFailure? = null
    private var names = emptyList<String>()
    private val selected = sortedSetOf<Int>()
    private var initialAll = true
    private var token = 0L
    @Volatile private var renderToken = 0L
    private var page = 0
    private var previewReady = false
    private var loading = false
    private var enqueuing = false
    private var visible = false
    private var muted = false
    private var restored: Bundle? = null
    private val sheetHandler = Handler(Looper.getMainLooper())
    private var pendingSheetPreparation = false
    private val prepareSelectedSheets = Runnable {
        pendingSheetPreparation = false
        if (!isFinishing && !isDestroyed) reprepare()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!sourceAvailable) {
            DocumentSubmission(this, "OFFICE_PREPARATION").event("REJECTED", "OFFICE_SOURCE_EXPIRED")
            dialog = AlertDialog.Builder(this).setMessage(R.string.office_source_expired)
                .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
                .setOnCancelListener { finish() }.show()
            return
        }
        restored = savedInstanceState
        CaptUi.systemBars(window, this)
        val inset = CaptUi.dp(this, 16)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(inset, 0, inset, inset) }
        val bar = CaptUi.title(this, if (officeKind.spreadsheet) R.string.rd_excel else R.string.rd_word)
        body.addView(bar)
        message = CaptUi.label(this, getString(R.string.document_loading), tone = R.color.ui_muted,
            small = true).apply { tag = "office-status" }
        body.addView(message)
        val options = CaptUi.card(this)
        val sheetList = CaptUi.column(this)
        sheetRows = CaptUi.column(this).apply { tag = "office-sheets" }
        sheetList.addView(sheetRows)
        sheetList.addView(Button(this).apply {
            setText(R.string.office_all_sheets); tag = "office-all"
            visibility = if (officeKind.spreadsheet) View.VISIBLE else View.GONE
            setOnClickListener {
                if (enqueuing) return@setOnClickListener
                selected.clear(); selected.addAll(names.indices); initialAll = true
                syncChecks(); reprepare()
            }
        })
        sheetChoice = CaptUi.fold(options, R.string.office_select_sheet, sheetList,
            savedInstanceState?.getBoolean("openSheets") == true)
        fit = Switch(this).apply {
            minimumHeight = CaptUi.dp(context, 48)
            setText(R.string.office_fit_width); tag = "office-fit"
            visibility = if (officeKind.spreadsheet) View.VISIBLE else View.GONE
            isChecked = officeKind.spreadsheet && (savedInstanceState?.getBoolean("fit", true) ?: true)
            setOnCheckedChangeListener { _, _ -> if (!muted) reprepare() }
        }
        options.addView(fit)
        if (officeKind.spreadsheet) body.addView(options, CaptUi.gap(this))
        cancel = Button(this).apply {
            setText(R.string.document_cancel_import); tag = "office-cancel"
            setOnClickListener { if (!enqueuing) { cancelPendingSheetPreparation(); preparation.cancel(); invalidatePreview(); updateActions() } }
        }
        body.addView(cancel)
        retry = Button(this).apply {
            setText(R.string.office_retry)
            tag = "office-retry"
            setOnClickListener {
                val index = failedRenderPage
                if (index != null && metadata != null) render(index) else reprepare()
            }
        }
        body.addView(retry)
        preview = DocumentPreviewPanel(this).apply {
            tag = "office-preview"
            onDetail = { focus -> showDetail(focus) }
            onPrevious = { render(page - 1) }; onNext = { render(page + 1) }
        }
        body.addView(preview, CaptUi.gap(this))
        val settings = CaptUi.card(this)
        settings.addView(CaptUi.label(this, getString(R.string.rd_range), bold = true))
        range = EditText(this).apply {
            setSingleLine(true); hint = getString(R.string.document_all_pages); tag = "office-range"
            isEnabled = false
            isSaveEnabled = false
            setText(savedInstanceState?.getString("range").orEmpty())
            minimumHeight = CaptUi.dp(context, 48)
            contentDescription = getString(R.string.document_pages)
        }
        settings.addView(range)
        val extra = CaptUi.column(this)
        extra.addView(CaptUi.label(this, getString(R.string.document_page_parity)))
        parity = Spinner(this).apply {
            adapter = ArrayAdapter(this@OfficePreviewActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf(R.string.document_parity_all, R.string.document_parity_odd, R.string.document_parity_even).map { getString(it) })
            setSelection((savedInstanceState?.getInt("parity") ?: 0).coerceIn(0, 2))
        }
        extra.addView(parity)
        reverse = CheckBox(this).apply {
            setText(R.string.document_reverse_pages)
            isChecked = savedInstanceState?.getBoolean("reverse") ?: false
        }
        extra.addView(reverse)
        copies = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER; setSingleLine(true); tag = "office-copies"
            setText(savedInstanceState?.getString("copies") ?: "1")
        }
        settings.addView(CaptUi.copies(this, copies))
        collate = CheckBox(this).apply {
            setText(R.string.document_collate)
            isChecked = savedInstanceState?.getBoolean("collate", true) ?: true
        }
        extra.addView(collate)
        tonerSaver = CheckBox(this).apply {
            setText(R.string.document_toner_saver)
            isChecked = savedInstanceState?.getBoolean("tonerSaver") ?: false
        }
        extra.addView(tonerSaver)
        extra.addView(CaptUi.label(this, getString(R.string.document_contrast)))
        contrast = Spinner(this).apply {
            adapter = ArrayAdapter(this@OfficePreviewActivity, android.R.layout.simple_spinner_dropdown_item, contrastChoices.map { "$it%" })
            setSelection((savedInstanceState?.getInt("contrast") ?: 2).coerceIn(0, contrastChoices.lastIndex))
        }
        extra.addView(contrast)
        settings.addView(CaptUi.label(this, getString(R.string.rd_a4_mono), R.drawable.ui_ic_printer,
            R.color.ui_muted, small = true))
        geometry = CaptUi.label(this, getString(R.string.office_original_layout), small = true).apply { tag = "office-geometry" }
        extra.addView(geometry)
        CaptUi.fold(settings, R.string.rd_print_settings, extra)
        body.addView(settings, CaptUi.gap(this))
        val reviewCard = CaptUi.card(this)
        reviewCard.addView(CaptUi.label(this, getString(if (officeKind.spreadsheet) R.string.rd_review_excel
            else R.string.rd_review_word), R.drawable.ui_ic_alert, R.color.ui_warning, small = true))
        val info = CaptUi.column(this)
        listOf(sourceDescription, R.string.office_compatibility, R.string.office_fonts).forEach {
            info.addView(CaptUi.label(this, getString(it), small = true))
        }
        val license = CaptUi.action(this, R.string.office_licenses) { OfficeLicenses.show(this) }.apply { tag = "office-licenses" }
        info.addView(license)
        val report = Button(this).apply {
            setText(R.string.support_report_share)
            setOnClickListener { SupportReportExport.share(this@OfficePreviewActivity) }
        }
        bar.addView(CaptUi.icon(this, R.drawable.ui_ic_more, R.string.rd_more) {
            val menu = PopupMenu(this, bar.getChildAt(bar.childCount - 1))
            for (item in listOf(report, license)) menu.menu.add(item.text).setOnMenuItemClickListener { item.performClick() }
            menu.show()
        })
        acknowledge = CheckBox(this).apply {
            setText(R.string.office_reviewed); tag = "office-reviewed"
            setOnCheckedChangeListener { _, _ -> updateActions() }
        }
        reviewCard.addView(acknowledge)
        CaptUi.fold(reviewCard, R.string.rd_details, info)
        body.addView(reviewCard, CaptUi.gap(this))
        scroll = ScrollView(this).apply { addView(body) }
        firstSelected = Button(this).apply {
            tag = "office-first-selected"
            setOnClickListener {
                val index = runCatching { plan().pageIndices.first() }.getOrNull() ?: return@setOnClickListener
                render(index)
                scroll.post { scroll.smoothScrollTo(0, preview.top) }
            }
        }
        reviewHint = CaptUi.label(this, "", tone = R.color.ui_muted, small = true).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(inset, 0, inset, CaptUi.dp(context, 8))
        }
        queueMessage = TextView(this).apply {
            setPadding(inset, 0, inset, 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        print = Button(this).apply { setText(R.string.document_print); CaptUi.button(this, primary = true); tag = "office-print"; setOnClickListener { confirmPrint() } }
        body.addView(firstSelected, body.indexOfChild(preview) + 1)
        body.addView(queueMessage)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(-1,0,1f))
            addView(print, LinearLayout.LayoutParams(-1, -2).apply {
                marginStart = inset; marginEnd = inset; bottomMargin = CaptUi.dp(this@OfficePreviewActivity, 8)
            })
            addView(reviewHint)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(safe.left,safe.top,safe.right,safe.bottom); insets
        }
        setContentView(root); ViewCompat.requestApplyInsets(root)
        val source = File(noBackupFilesDir, "office-ui/${UUID.randomUUID()}")
        preparation = OfficePreviewPreparation(this, officeKind, source, { openSource() }, service) { state ->
            if (isFinishing || isDestroyed || pendingSheetPreparation) return@OfficePreviewPreparation
            token = state.version
            loading = state.phase == LatestPreparation.Phase.LOADING
            when (state.phase) {
                LatestPreparation.Phase.LOADING -> {
                    invalidatePreview(); metadata = null
                    preview.showDocument(); preview.setLoading()
                    message.setText(if (officeKind.spreadsheet && names.isEmpty())
                        R.string.office_loading_sheets else R.string.document_loading)
                }
                LatestPreparation.Phase.READY -> {
                    val next = requireNotNull(state.metadata)
                    if (names != next.sheets) {
                        names = next.sheets
                        if (initialAll) { selected.clear(); selected.addAll(names.indices) }
                        buildSheetRows()
                    }
                    if (next.sheetsOnly) {
                        // Publish the list before attempting any sheet's print layout. Keep it
                        // usable even if the subsequent all-sheet Fit/PDF conversion fails.
                        preparationAttempt?.event("OFFICE_SHEETS_READY")
                        reprepare(resetPosition = false)
                        return@OfficePreviewPreparation
                    }
                    preparationAttempt?.event("OFFICE_CONVERTED")
                    metadata = next
                    message.text = getString(R.string.office_ready, next.pageCount)
                    val saved = restored; restored = null
                    // Validate the exact field value against this conversion, without an
                    // all-pages fallback. Invalid text remains visible for correction.
                    val first = runCatching { plan().pageIndices.first() }.getOrNull()
                    render((first ?: saved?.getInt("page") ?: 0).coerceIn(0, next.pageCount - 1))
                    if (saved != null) scroll.post { scroll.scrollTo(0, saved.getInt("scroll")) }
                }
                LatestPreparation.Phase.CANCELLED -> {
                    preparationAttempt?.event("CANCELLED", "OFFICE_CANCELLED")
                    metadata = null; invalidatePreview()
                    if (officeKind.spreadsheet && !initialAll && selected.isEmpty()) {
                        message.setText(R.string.office_select_sheet); preview.showError(message.text.toString())
                    } else showFailure(OfficeFailure.CANCELLED)
                }
                LatestPreparation.Phase.FAILED -> {
                    val failure = requireNotNull(state.failure)
                    preparationAttempt?.event("OFFICE_CONVERSION_FAILED", failure.name)
                    metadata = null
                    invalidatePreview()
                    showFailure(failure)
                }
            }
            updateActions()
        }
        savedInstanceState?.getIntArray("sheets")?.let {
            initialAll = false; selected.addAll(it.filter { index -> index in 0..255 })
        }
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!muted) {
                    acknowledge.isChecked = false
                    val first = runCatching { plan().pageIndices.first() }.getOrNull()
                    if (first != null && first != page) render(first)
                    updateActions()
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        }
        range.addTextChangedListener(watcher); copies.addTextChangedListener(watcher)
        parity.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!muted) {
                    acknowledge.isChecked = false
                    runCatching { plan().pageIndices.first() }.getOrNull()?.let { if (it != page) render(it) }
                    updateActions()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        collate.setOnCheckedChangeListener { _, _ ->
            acknowledge.isChecked = false
            updateActions()
        }
        tonerSaver.setOnCheckedChangeListener { _, _ ->
            acknowledge.isChecked = false
            render(page)
            updateActions()
        }
        contrast.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!muted && metadata != null) {
                    acknowledge.isChecked = false
                    render(page)
                    updateActions()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        reverse.setOnCheckedChangeListener { _, _ ->
            if (!muted) {
                acknowledge.isChecked = false
                runCatching { plan().pageIndices.first() }.getOrNull()?.let { if (it != page) render(it) }
                updateActions()
            }
        }
        if (officeKind.spreadsheet) inspectSheets() else reprepare(resetPosition = false)
    }
    private fun invalidatePreview() {
        ++renderToken; previewReady = false
        failedRenderPage = null
        if (::queueMessage.isInitialized) queueMessage.text = ""
        if (::preview.isInitialized) preview.clearImage()
        bitmap?.recycle(); bitmap = null
        if (::acknowledge.isInitialized) acknowledge.isChecked = false
    }
    private fun buildSheetRows() {
        sheetRows.removeAllViews()
        names.forEachIndexed { index, name ->
            sheetRows.addView(CheckBox(this).apply {
                text = name; tag = "office-sheet-$index"; isChecked = index in selected
                setOnCheckedChangeListener { _, checked ->
                    if (!muted && !enqueuing) {
                        initialAll = false
                        if (checked) selected.add(index) else selected.remove(index)
                        scheduleSheetPreparation()
                    }
                }
            })
        }
    }
    private fun syncChecks() {
        muted = true
        for (i in 0 until sheetRows.childCount) (sheetRows.getChildAt(i) as CheckBox).isChecked = i in selected
        muted = false
    }
    // Rapid checkbox changes must not launch disposable native workers for
    // intermediate selections. Invalidate the reviewed version immediately;
    // only the final selection after a short quiet interval is converted.
    private fun cancelPendingSheetPreparation() {
        sheetHandler.removeCallbacks(prepareSelectedSheets)
        pendingSheetPreparation = false
    }
    private fun scheduleSheetPreparation() {
        if (!::preparation.isInitialized || enqueuing) return
        cancelPendingSheetPreparation()
        pendingSheetPreparation = true
        preparation.cancel()
        token = preparation.version
        invalidatePreview(); metadata = null; lastFailure = null; loading = true
        page = 0; restored = null
        preview.showDocument(); preview.setLoading()
        message.setText(R.string.document_loading)
        updateActions()
        sheetHandler.postDelayed(prepareSelectedSheets, 200L)
    }
    private fun reprepare(resetPosition: Boolean = true) {
        if (!::preparation.isInitialized || enqueuing) return
        cancelPendingSheetPreparation()
        if (officeKind.spreadsheet && names.isEmpty()) { inspectSheets(); return }
        invalidatePreview(); metadata = null; lastFailure = null; loading = true
        if (resetPosition) { page = 0; restored = null }
        preparationAttempt = DocumentSubmission(this, "OFFICE_PREPARATION")
        if (officeKind.spreadsheet && !initialAll && selected.isEmpty()) {
            preparationAttempt?.event("REJECTED", "OFFICE_NO_SHEETS")
            preparation.cancel(); token = preparation.version; loading = false
            message.setText(R.string.office_select_sheet); preview.showError(getString(R.string.office_select_sheet))
            updateActions(); return
        }
        token = preparation.prepare(if (officeKind.spreadsheet && !initialAll) selected.toList() else null, fit.isChecked)
        preview.showDocument(); preview.setLoading(); updateActions()
    }
    private fun inspectSheets() {
        invalidatePreview(); metadata = null; lastFailure = null; loading = true
        preparationAttempt = DocumentSubmission(this, "OFFICE_PREPARATION")
        token = preparation.inspectSheets()
        message.setText(R.string.office_loading_sheets)
        preview.showDocument(); preview.setLoading(); updateActions()
    }
    private fun showDetail(focus: Pair<Float, Float>) {
        if (!previewReady || enqueuing || !visible) return
        val version = token
        val draw = renderToken
        val foreground = foregroundVersion
        preview.beginDetail()
        fun deliver(detail: Bitmap?) {
            if (!visible || foregroundVersion != foreground || isFinishing || isDestroyed ||
                draw != renderToken || version != token) detail?.recycle()
            else preview.finishDetail(detail)
        }
        val accepted = preparation.render(version, page, { draw != renderToken || foregroundVersion != foreground },
            { deliver(it) }, { deliver(null) }, tonerSaver.isChecked, selectedContrast(), detail = focus)
        if (!accepted) deliver(null)
    }

    private fun render(index: Int) {
        val meta = metadata ?: return
        if (enqueuing || index !in 0 until meta.pageCount) return
        invalidatePreview()
        val draw = renderToken
        val version = token
        lastFailure = null
        page = index
        preview.setLoading()
        updateActions()
        fun renderFailed(code: OfficeFailure) {
            if (draw != renderToken || version != token || isDestroyed || isFinishing) return
            preparationAttempt?.event("OFFICE_RENDER_FAILED", code.name)
            invalidatePreview()
            failedRenderPage = index
            lastFailure = code
            message.text = getString(R.string.office_render_failed, index + 1)
            preview.showError(message.text.toString())
            updateActions()
        }
        val accepted = preparation.render(version, index, { draw != renderToken }, { next ->
            if (draw != renderToken || version != token || isDestroyed || isFinishing) {
                next.recycle()
            } else {
                bitmap = next
                previewReady = true
                preparationAttempt?.event("OFFICE_PREVIEW_READY")
                message.text = getString(R.string.office_ready, meta.pageCount)
                preview.showBitmap(next, index, meta.pageCount)
                geometry.text = getString(R.string.office_page_geometry, if (meta.orientations[index] == Orientation.PORTRAIT)
                    getString(R.string.document_portrait) else getString(R.string.document_landscape))
                updateActions()
            }
        }, ::renderFailed, tonerSaver = tonerSaver.isChecked, contrastPercent = selectedContrast())
        if (!accepted) renderFailed(OfficeFailure.CANCELLED)
    }
    private fun plan(): JobSpecification {
        val meta = requireNotNull(metadata)
        return JobSpecification.preparedPdf(meta.orientations, range.text.toString(), copies.text.toString().trim().toInt(),
            com.cryonum.captusbprint.core.PageParity.entries[parity.selectedItemPosition.coerceIn(0, 2)], reverse.isChecked, collate.isChecked, tonerSaver = tonerSaver.isChecked, contrastPercent = selectedContrast())
    }
    private fun updateActions() {
        if (!::print.isInitialized) return
        val first = runCatching { plan().pageIndices.first() }.getOrNull()
        val review = OfficeReview.state(loading || enqueuing, metadata != null, failedRenderPage != null,
            previewReady, first, page, acknowledge.isChecked)
        print.isEnabled = allowQueue && visible && review == OfficeReview.READY
        cancel.visibility = if (loading) View.VISIBLE else View.GONE
        cancel.isEnabled = !enqueuing
        retry.visibility = if (review == OfficeReview.RETRY_CONVERSION || review == OfficeReview.RETRY_RENDER)
            View.VISIBLE else View.GONE
        retry.setText(if (review == OfficeReview.RETRY_RENDER) R.string.office_render_retry else R.string.office_retry)
        firstSelected.visibility = if (review == OfficeReview.SHOW_FIRST) View.VISIBLE else View.GONE
        if (review == OfficeReview.SHOW_FIRST)
            firstSelected.text = getString(R.string.office_first_selected, requireNotNull(first) + 1)
        reviewHint.text = when (review) {
            OfficeReview.INVALID_PLAN -> getString(R.string.document_plan_invalid)
            OfficeReview.ACKNOWLEDGE -> getString(if (range.text.isNotBlank())
                R.string.office_review_range else R.string.rd_review)
            OfficeReview.WAIT -> getString(if (enqueuing) R.string.document_enqueuing else R.string.document_loading)
            OfficeReview.RETRY_CONVERSION, OfficeReview.RETRY_RENDER -> getString(R.string.office_retry)
            OfficeReview.SHOW_FIRST ->
                getString(R.string.office_print_review_hint, requireNotNull(first) + 1)
            else -> ""
        }
        reviewHint.visibility = if (reviewHint.text.isEmpty()) View.GONE else View.VISIBLE
        acknowledge.isEnabled = review == OfficeReview.ACKNOWLEDGE || review == OfficeReview.READY
        if (officeKind.spreadsheet) {
            sheetChoice.text = when {
                names.isEmpty() -> getString(R.string.office_loading_sheets)
                selected.size == 1 && selected.first() in names.indices -> getString(R.string.rd_sheet, names[selected.first()])
                else -> getString(R.string.rd_sheet_count, selected.size, names.size)
            }
        }
        fit.isEnabled = !enqueuing
        range.isEnabled = !enqueuing && !loading && !pendingSheetPreparation && metadata != null
        copies.isEnabled = !enqueuing; parity.isEnabled = !enqueuing; reverse.isEnabled = !enqueuing; collate.isEnabled = !enqueuing; tonerSaver.isEnabled = !enqueuing; contrast.isEnabled = !enqueuing
        for (i in 0 until sheetRows.childCount) sheetRows.getChildAt(i).isEnabled = !enqueuing
    }
    private fun confirmPrint() {
        val attempt = DocumentSubmission(this, "OFFICE_PRINT")
        queueMessage.text = ""
        if (!attempt.queueAvailable(queueMessage)) return
        if (!allowQueue || !visible || !previewReady || !acknowledge.isChecked || enqueuing)
            return attempt.reject(queueMessage, "PREVIEW_NOT_READY", R.string.document_plan_invalid)
        val frozen = runCatching { plan() }.getOrNull()
            ?: return attempt.reject(queueMessage, "INVALID_PLAN", R.string.document_plan_invalid)
        if (frozen.pageIndices.first() != page)
            return attempt.reject(queueMessage, "FIRST_SHEET_REVIEW_REQUIRED", R.string.document_preview_first)
        val device = attempt.printer(queueMessage) ?: return
        val version = token
        attempt.event("AWAITING_CONFIRMATION")
        dialog = AlertDialog.Builder(this).setTitle(R.string.document_print)
            .setOnDismissListener { if (dialog === it) dialog = null }
            .setMessage(getString(R.string.office_selected_pages, OfficeReview.selectedPages(frozen.pageIndices),
                frozen.outputPageOrder.size) + "\n" +
                getString(R.string.office_print_confirm,frozen.outputPageOrder.size,frozen.copies) +
                (if (frozen.tonerSaver) "\n" + getString(R.string.document_toner_saver) else "") +
                (if (frozen.contrastPercent != 100) "\n" + getString(R.string.document_contrast_value, frozen.contrastPercent) else ""))
            .setNegativeButton(android.R.string.cancel) { _, _ -> attempt.cancel() }
            .setOnCancelListener { attempt.cancel() }
            .setPositiveButton(R.string.document_print_action) { _, _ ->
                if (!visible || version != token || !previewReady || !acknowledge.isChecked || enqueuing ||
                    frozen.pageIndices.first() != page || runCatching { plan() }.getOrNull() != frozen) {
                    attempt.reject(queueMessage, "PLAN_CHANGED", R.string.document_plan_invalid)
                    return@setPositiveButton
                }
                if (!attempt.queueAvailable(queueMessage) || attempt.printer(queueMessage, device.deviceName) == null)
                    return@setPositiveButton
                val foreground = foregroundVersion
                queueAttempt = attempt
                enqueuing = true
                attempt.event("ENQUEUE_STARTED")
                updateActions()
                fun refused(code: OfficeFailure) {
                    if (isFinishing || isDestroyed || version != token) return
                    queueAttempt = null
                    enqueuing = false
                    // A refused queue admission does not invalidate the reviewed PDF or bitmap.
                    val reason = when (code) {
                        OfficeFailure.NO_SPACE -> OfficeFailure.QUEUE_STORAGE_LIMIT
                        OfficeFailure.ENGINE_FAILED -> OfficeFailure.QUEUE_FAILED
                        else -> code
                    }
                    attempt.reject(queueMessage, reason.name, OfficePreviewMessages.resource(reason))
                    updateActions()
                }
                val accepted = preparation.enqueueHeld(version, range.text.toString(), frozen.copies, device.deviceName, { id ->
                    attempt.event("HELD", job = id)
                    queueAttempt = null
                    enqueuing = false
                    val decision = HeldHandoff.decide(!isFinishing && !isDestroyed, token == version,
                        visible, foreground == foregroundVersion)
                    if (decision != HeldHandoff.CONTINUE) {
                        attempt.event("CANCELLED", "SCREEN_STOPPED")
                        attempt.discard(listOf(id))
                        if (decision == HeldHandoff.CANCEL_AND_UNLOCK) {
                            queueMessage.setText(R.string.document_screen_stopped)
                            updateActions()
                        }
                        return@enqueueHeld
                    }
                    updateActions()
                    if (!attempt.queueAvailable(queueMessage) || attempt.printer(queueMessage, device.deviceName) == null) {
                        attempt.discard(listOf(id))
                        return@enqueueHeld
                    }
                    if (attempt.activate(queueMessage, listOf(id))) {
                        startActivity(Intent(this, PrintQueueActivity::class.java))
                    } else attempt.discard(listOf(id))
                }, ::refused, documentName, frozen)
                if (!accepted) refused(OfficeFailure.CANCELLED)
            }.show()
    }

    private fun showFailure(code: OfficeFailure) { lastFailure = code; message.setText(OfficePreviewMessages.resource(code)); preview.showError(message.text.toString()) }
    override fun onStart() { super.onStart(); visible = true; updateActions() }
    override fun onStop() {
        visible = false
        foregroundVersion++
        if (::preview.isInitialized) {
            preview.cancelDetail()
            dialog?.takeIf { it.isShowing }?.cancel()
            dialog = null
        }
        super.onStop()
    }
    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        if (::scroll.isInitialized) {
            out.putInt("scroll", scroll.scrollY)
            out.putBoolean("openSheets", sheetChoice.isSelected)
        }
        if (!initialAll) out.putIntArray("sheets",selected.toIntArray())
        if (!::fit.isInitialized) return
        out.putBoolean("fit",fit.isChecked); out.putString("range",range.text.toString())
        out.putString("copies",copies.text.toString()); out.putInt("page",page)
        out.putInt("parity", parity.selectedItemPosition)
        out.putBoolean("reverse", reverse.isChecked)
        out.putBoolean("collate", collate.isChecked)
        out.putBoolean("tonerSaver", tonerSaver.isChecked)
        out.putInt("contrast", contrast.selectedItemPosition)
    }
    override fun onDestroy() {
        dialog?.dismiss()
        dialog = null
        cancelPendingSheetPreparation()
        queueAttempt?.event("CANCELLED", "SCREEN_STOPPED")
        if (loading) preparationAttempt?.event("CANCELLED", "SCREEN_STOPPED")
        invalidatePreview()
        if (::preparation.isInitialized) preparation.close()
        super.onDestroy()
    }
    // Instrumentation can exercise the same held handoff without finding a USB printer.
    internal fun enqueueHeldForSmoke(success: (Long) -> Unit, failure: (OfficeFailure) -> Unit) {
        check(previewReady && acknowledge.isChecked && plan().pageIndices.first() == page)
        preparation.enqueueHeld(token,range.text.toString(),plan().copies,"offline-office-ui-no-usb",success,failure, reviewedPlan = plan())
    }
    internal data class Snapshot(val version: Long,val ready: Boolean,val page: Int,val pages: Int,val sheets: List<Int>,val fit: Boolean,val failure: OfficeFailure?,val loading: Boolean,val sheetCount: Int)
    internal fun snapshot() = Snapshot(token,previewReady,page,metadata?.pageCount ?: 0,selected.toList(),fit.isChecked,lastFailure,loading,names.size)
}
