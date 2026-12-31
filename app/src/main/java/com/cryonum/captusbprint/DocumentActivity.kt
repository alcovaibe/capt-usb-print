package com.cryonum.captusbprint

import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.*
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.cryonum.captusbprint.core.JobSpecification
import com.cryonum.captusbprint.core.Orientation
import com.cryonum.captusbprint.core.PageParity
import com.cryonum.captusbprint.document.*
import com.cryonum.captusbprint.office.*
import java.util.UUID
import com.cryonum.captusbprint.queue.PrintQueueActivity
import com.cryonum.captusbprint.queue.PrintQueueRuntime
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** In-memory hand-off only. A process restart expires the copy and asks for a fresh selection. */
internal class SelectedDocument : ViewModel() {
    data class Snapshot(val source: DocumentSession, val uri: Uri, val orientations: List<Orientation>, val name: String?)
    var retained: Snapshot? = null
    override fun onCleared() {
        retained?.source?.close()
        retained = null
    }
}

/** Normal documents use the foreground queue; the explicit one-sheet PDF pilot is cancellable. */
class DocumentActivity : ComponentActivity() {
    private val selectionState by viewModels<SelectedDocument>()
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var message: TextView
    private lateinit var status: TextView
    private lateinit var pageRange: EditText
    private lateinit var startPage: EditText
    private lateinit var parity: Spinner
    private lateinit var reverse: CheckBox
    private lateinit var copies: EditText
    private lateinit var collate: CheckBox
    private lateinit var tonerSaver: CheckBox
    private var reviewedTonerSaver = false
    private lateinit var contrast: Spinner
    private val contrastChoices = listOf(50,75,100,125,150,175,200)
    private var reviewedContrast = 100
    private var margins: com.cryonum.captusbprint.core.PrintMargins? = null
    private var reviewedMargins: com.cryonum.captusbprint.core.PrintMargins? = null
    private var sourceOrientations = emptyList<Orientation>()
    private var reviewedOrientation = Orientation.PORTRAIT
    private var reviewedRotation = 0
    private lateinit var marginButton: Button
    private lateinit var skipBlank: CheckBox
    private var blankScan = false
    private val blankCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    private var blankSelection: Pair<JobSpecification, Set<Int>>? = null
    private fun selectedContrast() = contrastChoices[contrast.selectedItemPosition.coerceIn(0, contrastChoices.lastIndex)]
    private lateinit var manualDuplex: CheckBox
    private lateinit var nUp: SheetChoices
    private lateinit var nUpNote: TextView
    private lateinit var pageBar: LinearLayout
    private lateinit var rangeCard: LinearLayout
    private lateinit var quick: LinearLayout
    private lateinit var advanced: LinearLayout
    private lateinit var selection: LinearLayout
    private lateinit var pageScroll: ScrollView
    private lateinit var total: TextView
    private lateinit var applySettings: Button
    private lateinit var orderHeading: Button
    private lateinit var qualityHeading: Button
    private lateinit var orientationHeading: Button
    private lateinit var back: PageBack
    private var editing = false
    companion object { const val PICK = "com.cryonum.captusbprint.PICK" }
    private lateinit var showSource: CheckBox
    private var displayedSheet: PreviewGroup? = null
    private lateinit var scaleMode: Spinner
    private lateinit var scaleValue: EditText
    private var reviewedScale = 0
    private var reviewedGroup: List<Int> = emptyList()
    private var reviewedNUp = 1
    private lateinit var orientation: RadioGroup
    private lateinit var rotation: CheckBox
    private lateinit var preview: DocumentPreviewPanel
    private lateinit var reportButton: Button
    private lateinit var print: Button
    private lateinit var showFirst: Button
    private val refreshFirst = Runnable {
        val source = session ?: return@Runnable
        if (isFinishing || isDestroyed || copying) return@Runnable
        val requested = runCatching { plan(source) }.getOrNull()
        val first = requested?.let(::firstOutput)
        if (first != null) requestPreview(first)
        else preview.showError(getString(if (requested == null) R.string.document_plan_invalid else R.string.document_blank_all))
    }
    private lateinit var pick: Button
    private lateinit var pickMultiple: Button
    private var foregroundVersion = 0L
    private var batchDialog: AlertDialog? = null
    private var importAttempt: String? = null
    private lateinit var cancelImport: Button
    private lateinit var printActions: LinearLayout
    private lateinit var testPrint: Button
    private lateinit var cancelTestPrint: Button
    private val testCancelled = AtomicBoolean(false)
    private var testRunning = false
    private var session: DocumentSession? = null
    private var bitmap: Bitmap? = null
    private var sourceUri: Uri? = null
    private var documentName: String? = null
    private var displayedPage = 0
    @Volatile private var generation = 0
    @Volatile private var previewGeneration = 0
    private var previewReady = false
    private var copying = false
    private var importing = false
    private var visible = false
    private var restoring: Bundle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoring = savedInstanceState
        CaptUi.systemBars(window, this)
        val inset = CaptUi.dp(this, 16)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(inset, 0, inset, inset) }
        editing = savedInstanceState?.getBoolean("editing") == true
        back = PageBack(this) { settingsPage(false) }
        pageBar = CaptUi.column(this)
        layout.addView(pageBar)
        selection = CaptUi.column(this)
        layout.addView(selection)
        quick = CaptUi.card(this)
        advanced = CaptUi.column(this)
        val order = CaptUi.column(this)
        val quality = CaptUi.column(this)
        val profiles = CaptUi.column(this)
        fun label(parent: LinearLayout, res: Int) {
            parent.addView(CaptUi.label(this, getString(res), bold = true))
        }
        pick = Button(this).apply {
            setText(R.string.document_pick)
            CaptUi.button(this, primary = true, icon = R.drawable.ui_ic_file)
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "*/*"; addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_MIME_TYPES, DocumentIntake.MIME_TYPES)
                }
                runCatching { @Suppress("DEPRECATION") startActivityForResult(intent, 101) }
                    .onFailure {
                        DocumentSubmission(this@DocumentActivity, "DOCUMENT_IMPORT")
                            .reject(message, "PICKER_UNAVAILABLE", R.string.document_open_failed)
                    }
            }
        }
        selection.addView(pick, CaptUi.gap(this))
        pickMultiple = Button(this).apply {
            setText(R.string.document_pick_multiple)
            setOnClickListener {
                if (copying || importing) return@setOnClickListener
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "*/*"; addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "image/jpeg", "image/png"))
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                runCatching { @Suppress("DEPRECATION") startActivityForResult(intent, 102) }
                    .onFailure {
                        DocumentSubmission(this@DocumentActivity, "DOCUMENT_IMPORT")
                            .reject(message, "PICKER_UNAVAILABLE", R.string.document_open_failed)
                    }
            }
        }
        selection.addView(pickMultiple, CaptUi.gap(this))
        cancelImport = Button(this).apply {
            setText(R.string.document_cancel_import)
            visibility = View.GONE
            setOnClickListener {
                if (blankScan) {
                    blankCancelled.set(true)
                    status.setText(R.string.document_blank_cancelled)
                    return@setOnClickListener
                }
                importAttempt?.let { PrintAttempts.record(this@DocumentActivity, it, "CANCELLED", "USER_CANCELLED") }
                importAttempt = null
                ++generation; ++previewGeneration
                importing = false; sourceUri = null; restoring = null
                preview.showError(getString(R.string.document_import_cancelled))
                message.setText(R.string.document_import_cancelled)
                updatePrintActions()
            }
        }
        layout.addView(cancelImport)
        selection.addView(Button(this).apply {
            setText(R.string.queue_title)
            CaptUi.button(this, flat = true, icon = R.drawable.ui_ic_queue)
            setOnClickListener { startActivity(Intent(this@DocumentActivity, PrintQueueActivity::class.java)) }
        })
        message = CaptUi.label(this, getString(R.string.document_pick_hint), tone = R.color.ui_muted, small = true)
        layout.addView(message)
        preview = DocumentPreviewPanel(this).apply {
            onPrevious = { navigatePreview(-1) }
            onNext = { navigatePreview(1) }
            onDetail = { if (previewReady && !copying) requestPreview(displayedPage, it) }
        }
        layout.addView(preview)
        showSource = CheckBox(this).apply {
            setText(R.string.document_preview_source)
            visibility = View.GONE
            setOnCheckedChangeListener { _, _ -> requestPreview(displayedPage) }
        }
        layout.addView(showSource)
        val pageOptions = CaptUi.card(this)
        layout.addView(pageOptions, CaptUi.gap(this))
        pageOptions.addView(CaptUi.label(this, getString(R.string.rd_a4), R.drawable.ui_ic_printer, bold = true))
        CaptUi.divider(pageOptions)
        label(pageOptions, R.string.rd_pages)
        pageRange = EditText(this).apply { setSingleLine(true); hint = getString(R.string.document_all_pages) }
        pageRange.tag = "document-range"
        pageRange.minimumHeight = CaptUi.dp(this, 48)
        pageRange.contentDescription = getString(R.string.document_pages)
        pageOptions.addView(pageRange)
        layout.addView(quick, CaptUi.gap(this))
        layout.addView(advanced, CaptUi.gap(this))
        rangeCard = pageOptions
        label(order, R.string.document_start_page)
        startPage = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER; setSingleLine(true); hint = "1"
        }
        order.addView(startPage)
        order.addView(CaptUi.label(this, getString(R.string.document_start_page_help), tone = R.color.ui_muted, small = true))
        label(order, R.string.document_page_parity)
        parity = Spinner(this).apply {
            adapter = ArrayAdapter(this@DocumentActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf(R.string.document_parity_all, R.string.document_parity_odd, R.string.document_parity_even).map { getString(it) })
        }
        order.addView(parity)
        reverse = CheckBox(this).apply { setText(R.string.document_reverse_pages); tag = "document-reverse" }
        order.addView(reverse)
        skipBlank = CheckBox(this).apply { setText(R.string.document_skip_blank); isEnabled = false }
        quality.addView(skipBlank)
        copies = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER; setSingleLine(true)
            setText("1")
        }
        quick.addView(CaptUi.copies(this, copies))
        CaptUi.divider(quick)
        collate = CheckBox(this).apply { setText(R.string.document_collate); isChecked = true }
        val advancedCopies = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setText(copies.text)
        }
        fun syncCopy(from: EditText, to: EditText) {
            from.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    if (s.toString() != to.text.toString()) to.setText(s.toString())
                }
            })
        }
        syncCopy(copies, advancedCopies)
        syncCopy(advancedCopies, copies)
        order.addView(CaptUi.copies(this, advancedCopies))
        order.addView(collate)
        tonerSaver = CheckBox(this).apply { setText(R.string.document_toner_saver) }
        quality.addView(tonerSaver)
        label(quality, R.string.document_contrast)
        contrast = Spinner(this).apply {
            adapter = ArrayAdapter(this@DocumentActivity, android.R.layout.simple_spinner_dropdown_item, contrastChoices.map { "$it%" })
            setSelection(2)
        }
        quality.addView(contrast)
        manualDuplex = CheckBox(this).apply { setText(R.string.document_manual_duplex) }
        order.addView(manualDuplex)
        val imposition = CaptUi.card(this)
        label(imposition, R.string.rd_layout)
        imposition.addView(CaptUi.label(this, getString(R.string.rd_per_sheet), small = true))
        nUp = SheetChoices(this)
        imposition.addView(nUp)
        nUpNote = CaptUi.label(this, "", tone = R.color.ui_muted, small = true)
        imposition.addView(nUpNote)
        advanced.addView(imposition)
        label(quality, R.string.document_scale)
        scaleMode = Spinner(this).apply {
            adapter = ArrayAdapter(this@DocumentActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf(R.string.document_scale_fit, R.string.document_scale_actual, R.string.document_scale_custom).map { getString(it) })
        }
        quality.addView(scaleMode)
        scaleValue = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER; setSingleLine(true); setText("100"); visibility = View.GONE
        }
        quality.addView(scaleValue)
        quality.addView(CaptUi.label(this, getString(R.string.document_scale_help), tone = R.color.ui_muted, small = true))
        marginButton = Button(this).apply {
            setText(R.string.document_margins_default)
            setOnClickListener { configureMargins() }
        }
        quality.addView(marginButton)
        orientation = RadioGroup(this).apply {
            listOf(R.string.document_auto, R.string.document_portrait, R.string.document_landscape).forEachIndexed { i, textId ->
                addView(RadioButton(this@DocumentActivity).apply {
                    id = View.generateViewId(); setText(textId); tag = i; isChecked = i == 0; minimumHeight = CaptUi.dp(context, 48)
                })
            }
        }
        orientationHeading = CaptUi.fold(quick, R.string.document_orientation, orientation)
        CaptUi.divider(quick)
        quick.addView(CaptUi.action(this, R.string.rd_print_settings) { settingsPage(true) }
            .apply { CaptUi.row(this) })
        rotation = CheckBox(this).apply { setText(R.string.document_rotate) }
        quality.addView(rotation)
        profiles.addView(Button(this).apply {
            setText(R.string.document_profiles)
            setOnClickListener { configureProfile() }
        })
        val folds = CaptUi.card(this)
        orderHeading = CaptUi.fold(folds, R.string.rd_order, order, savedInstanceState?.getBoolean("orderOpen") == true)
        CaptUi.divider(folds)
        qualityHeading = CaptUi.fold(folds, R.string.rd_quality, quality, savedInstanceState?.getBoolean("qualityOpen") == true)
        CaptUi.divider(folds)
        CaptUi.fold(folds, R.string.rd_profiles, profiles).apply {
            text = getString(R.string.rd_profiles) + "\n" + getString(R.string.rd_usual)
        }
        advanced.addView(folds, CaptUi.gap(this))
        fun refreshSheets() {
            if (session == null || copying) return
            // Revoke the old review immediately, including while typing a partial range.
            ++previewGeneration
            previewReady = false
            preview.setLoading()
            updatePrintActions()
            preview.removeCallbacks(refreshFirst)
            preview.postDelayed(refreshFirst, 200L)
        }
        val selectionWatcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = refreshSheets()
        }
        listOf(pageRange, startPage, copies, scaleValue).forEach { it.addTextChangedListener(selectionWatcher) }
        reverse.setOnCheckedChangeListener { _, _ -> refreshSheets() }
        skipBlank.setOnCheckedChangeListener { _, _ -> refreshSheets() }
        manualDuplex.setOnCheckedChangeListener { _, checked -> if (checked) skipBlank.isChecked = false; refreshSheets() }
        parity.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = refreshSheets()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        nUp.changed = { position ->
            showSource.visibility = if (position > 0) View.VISIBLE else View.GONE
            showSource.isChecked = false
            if (position > 0) {
                manualDuplex.isChecked = false
                skipBlank.isChecked = false
                scaleMode.setSelection(0)
                rotation.isChecked = false
                (orientation.getChildAt(1) as RadioButton).isChecked = true
            }
            session?.let { source ->
                val first = runCatching { plan(source).outputPageOrder.first() }.getOrDefault(0)
                requestPreview(first)
            }
        }
        scaleMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                scaleValue.visibility = if (position == 2) View.VISIBLE else View.GONE
                if (session != null) requestPreview(displayedPage)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        orientation.setOnCheckedChangeListener { _, _ -> requestPreview(displayedPage) }
        rotation.setOnCheckedChangeListener { _, _ -> requestPreview(displayedPage) }
        tonerSaver.setOnCheckedChangeListener { _, _ -> requestPreview(displayedPage) }
        contrast.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (session != null) requestPreview(displayedPage)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        status = TextView(this).apply { setTextIsSelectable(true) }
        layout.addView(status)
        print = Button(this).apply { setText(R.string.document_print); CaptUi.button(this, primary = true); setOnClickListener { confirmPrint() } }
        testPrint = Button(this).apply {
            setText(R.string.document_test_print)
            setOnClickListener { confirmTestPrint() }
        }
        cancelTestPrint = Button(this).apply {
            setText(R.string.cancel_test_page)
            setOnClickListener {
                testCancelled.set(true)
                status.setText(R.string.test_page_cancel_requested)
            }
        }
        reportButton = Button(this).apply {
            setText(R.string.support_report_share)
            CaptUi.button(this, flat = true, icon = R.drawable.ui_ic_share)
            setOnClickListener { SupportReportExport.share(this@DocumentActivity) }
        }
        pageScroll = ScrollView(this).apply { isFillViewport = true; addView(layout) }
        total = CaptUi.label(this, "", small = true, bold = true).apply { gravity = android.view.Gravity.CENTER }
        applySettings = CaptUi.action(this, R.string.rd_apply, true) { settingsPage(false) }
        showFirst = CaptUi.action(this, R.string.document_show_first) {
            showSource.isChecked = false
            refreshFirst.run()
        }
        printActions = CaptUi.column(this).apply {
            setPadding(inset, 0, inset, CaptUi.dp(this@DocumentActivity, 8))
            addView(total)
            addView(showFirst)
            addView(print)
            addView(applySettings)
            addView(cancelTestPrint)
        }
        settingsPage(editing)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(pageScroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(printActions)
        }
        updatePrintActions()
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom); insets
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        selectionState.retained?.let { retained ->
            selectionState.retained = null
            sourceUri = retained.uri
            bindSession(retained.source, retained.uri, retained.orientations, retained.name)
            return
        }
        if (savedInstanceState != null) {
            restoring = null
            if (savedInstanceState.getBoolean("hadSource") || savedInstanceState.containsKey("uri"))
                message.setText(R.string.source_reselect)
        }
        val shared = if (savedInstanceState == null && intent?.action == Intent.ACTION_SEND) {
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else { @Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) }
        } else null
        val uri = shared ?: intent?.clipData?.takeIf {
            savedInstanceState == null && it.itemCount > 0
        }?.getItemAt(0)?.uri
        if (uri != null) inspect(uri)
        else if (savedInstanceState == null && intent.action == PICK) pick.performClick()
        else if (savedInstanceState == null && intent?.action == Intent.ACTION_SEND)
            DocumentSubmission(this, "DOCUMENT_IMPORT").reject(message, "MISSING_URI", R.string.document_open_failed)
    }
    private fun settingsPage(show: Boolean) {
        editing = show
        back.active(show)
        val bar = CaptUi.title(this, if (show) R.string.rd_settings else R.string.rd_preview)
        if (show) bar.getChildAt(0).setOnClickListener { settingsPage(false) }
        else bar.addView(CaptUi.icon(this, R.drawable.ui_ic_more, R.string.rd_more) { showMenu(bar) })
        pageBar.removeAllViews()
        pageBar.addView(bar)
        updatePrintActions()
        pageScroll.scrollTo(0, 0)
        if (!show && session != null) {
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(pageScroll.windowToken, 0)
            showSource.isChecked = false
            val first = runCatching { plan(requireNotNull(session)).outputPageOrder.first() }.getOrDefault(displayedPage)
            requestPreview(first)
        }
    }

    private fun showMenu(bar: LinearLayout) {
        val popup = PopupMenu(this, bar.getChildAt(bar.childCount - 1))
        fun item(view: Button) {
            popup.menu.add(view.text).apply {
                isEnabled = view.isEnabled
                setOnMenuItemClickListener { view.performClick() }
            }
        }
        if (testPrint.visibility == View.VISIBLE) item(testPrint)
        item(pick)
        item(pickMultiple)
        popup.menu.add(R.string.queue_title).setOnMenuItemClickListener {
            startActivity(Intent(this, PrintQueueActivity::class.java))
            true
        }
        item(reportButton)
        popup.show()
    }

    override fun onStart() { super.onStart(); visible = true }
    override fun onStop() {
        visible = false
        foregroundVersion++
        batchDialog?.dismiss()
        saveRange()
        if (testRunning) testCancelled.set(true)
        if (blankScan) blankCancelled.set(true)
        super.onStop()
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) {
            if (requestCode == 101 && intent.action == PICK && session == null) finish()
            return
        }
        if (requestCode == 101) {
            val uri = data?.data
            if (uri == null) {
                DocumentSubmission(this, "DOCUMENT_IMPORT").reject(message, "MISSING_URI", R.string.document_open_failed)
            } else {
                restoring = null
                inspect(uri)
            }
        }
        if (requestCode == 102) {
            val uris = data?.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }
                ?: listOfNotNull(data?.data)
            stageMultiple(uris.distinct())
        }
    }

    /** Held, independent queue records; no output until the user confirms all files. */
    private fun stageMultiple(uris: List<Uri>) {
        val attempt = DocumentSubmission(this, "DIRECT_BATCH")
        if (copying || importing) return attempt.reject(message, "IMPORT_BUSY", R.string.office_error_busy)
        if (!attempt.queueAvailable(message)) return
        if (uris.size !in 1..4) return attempt.reject(message, "BATCH_SIZE", R.string.document_multiple_limit)
        val device = attempt.printer(message) ?: return
        copying = true
        updatePrintActions()
        val request = generation
        val foreground = foregroundVersion
        attempt.event("IMPORT_STARTED")
        worker.execute {
            val held = ArrayList<Long>()
            val labels = ArrayList<String>()
            var enqueueing = false
            val outcome = runCatching {
                for (uri in uris) {
                    if (request != generation) throw CancellationException()
                    val label = com.cryonum.captusbprint.queue.documentNameHint(uri.lastPathSegment)
                    // Same bounded, isolated, metadata-free provider intake as single-file import.
                    val snapshot = OfficeWorkerClient.importSource(applicationContext, uri,
                        cancelled = { request != generation }, allowStandard = true).use { imported ->
                        check(imported.importedKind == null) { "UNSUPPORTED_MULTI_FILE_FORMAT" }
                        val directory = File(cacheDir, "stage-c-inspection").apply { check(isDirectory || mkdirs()) }
                        val target = File(directory, "${UUID.randomUUID()}.bin")
                        try {
                            java.nio.file.Files.move(imported.file.toPath(), target.toPath())
                            DocumentInspector.openCopiedSession(applicationContext, target) { request != generation }
                        } catch (error: Throwable) {
                            target.delete()
                            throw error
                        }
                    }
                    snapshot.use { source ->
                        val meta = source.overview
                        val plan = JobSpecification.create(meta.pageCount, "", 1,
                            PageOrientationChoice.AUTO.resolve(meta.width, meta.height),
                            autoOrientations = if (meta.format == DocumentFormat.PDF) source.readPageOrientations { request != generation } else null)
                        enqueueing = true
                        val id = PrintQueueRuntime.enqueue(applicationContext, source, plan, device.deviceName,
                            UUID.randomUUID().toString(), label)
                        enqueueing = false
                        held.add(id)
                        attempt.event("HELD", job = id)
                        labels.add("${label ?: meta.format.name} — ${plan.outputPageOrder.size}")
                    }
                }
            }
            runOnUiThread {
                fun unlock() {
                    if (isDestroyed || isFinishing || request != generation) return
                    copying = false
                    updatePrintActions()
                }
                val decision = HeldHandoff.decide(!isDestroyed && !isFinishing, request == generation,
                    visible, foreground == foregroundVersion)
                if (decision != HeldHandoff.CONTINUE) {
                    attempt.event("CANCELLED", "SCREEN_STOPPED")
                    attempt.discard(held)
                    if (decision == HeldHandoff.CANCEL_AND_UNLOCK) {
                        unlock()
                        message.setText(R.string.document_batch_stopped)
                    }
                    return@runOnUiThread
                }
                outcome.exceptionOrNull()?.let { error ->
                    unlock()
                    if (enqueueing) {
                        val reason = queueFailure(error)
                        attempt.reject(message, reason.name, if (reason == OfficeFailure.QUEUE_DUPLICATE)
                            R.string.document_multiple_duplicate else OfficePreviewMessages.resource(reason))
                    } else {
                        attempt.reject(message, importCode(error), if (error is OfficeConversionFailure ||
                            error is PrivateDocumentImport.Failure) importFailure(error) else R.string.document_multiple_failed)
                    }
                    attempt.discard(held)
                    return@runOnUiThread
                }
                var submitted = false
                val dialog = AlertDialog.Builder(this).setTitle(R.string.document_pick_multiple)
                    .setMessage(getString(R.string.document_multiple_confirm, held.size, labels.joinToString("\n")))
                    .setNegativeButton(android.R.string.cancel) { _, _ -> attempt.cancel() }
                    .setOnCancelListener { attempt.cancel() }
                    .setPositiveButton(R.string.document_print_action) { _, _ ->
                        if (!visible || foreground != foregroundVersion || request != generation) {
                            attempt.reject(message, "SCREEN_STOPPED", R.string.document_batch_stopped)
                            return@setPositiveButton
                        }
                        if (!attempt.queueAvailable(message) || attempt.printer(message, device.deviceName) == null)
                            return@setPositiveButton
                        submitted = attempt.activate(message, held)
                    }.create()
                batchDialog = dialog
                dialog.setOnDismissListener {
                    if (batchDialog === dialog) batchDialog = null
                    if (!submitted) {
                        if (foreground != foregroundVersion) {
                            attempt.event("CANCELLED", "SCREEN_STOPPED")
                            if (!isDestroyed && !isFinishing && request == generation)
                                message.setText(R.string.document_batch_stopped)
                        }
                        attempt.discard(held)
                    }
                    unlock()
                    if (submitted && visible) startActivity(Intent(this, PrintQueueActivity::class.java))
                }
                dialog.show()
            }
        }
    }
    private fun rangeKey(uri: Uri): String {
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(uri.toString().toByteArray(Charsets.UTF_8))
        return "selection-" + com.cryonum.captusbprint.core.CaptProtocolTrace.hex(hash).replace(" ", "")
    }

    private fun saveRange() {
        val source = session ?: return
        val uri = sourceUri ?: return
        if (runCatching { plan(source) }.isFailure) return
        val prefs = getPreferences(MODE_PRIVATE)
        val key = rangeKey(uri)
        // Bound stored selections to 20 document URI hashes; no raw URI or content.
        val keys = (listOf(key) + (prefs.getString("selectionKeys", "") ?: "")
            .split(",").filter { it.startsWith("selection-") && it != key }).distinct()
        val editor = prefs.edit()
        keys.drop(20).forEach { editor.remove(it).remove(it + "-start").remove(it + "-parity").remove(it + "-reverse") }
        editor.putString("selectionKeys", keys.take(20).joinToString(","))
            .putString("lastSelectionKey", key)
            .putString(key, pageRange.text.toString())
            .putString(key + "-start", startPage.text.toString())
            .putInt(key + "-parity", parity.selectedItemPosition)
            .putBoolean(key + "-reverse", reverse.isChecked)
            .apply()
    }

    private fun inspect(uri: Uri) {
        val attempt = DocumentSubmission(this, "DOCUMENT_IMPORT")
        if (copying) return attempt.reject(message, "IMPORT_BUSY", R.string.office_error_busy)
        importAttempt = attempt.id
        attempt.event("IMPORT_STARTED")
        saveRange()
        sourceUri = uri
        documentName = null
        blankSelection = null
        val request = ++generation
        ++previewGeneration
        previewReady = false
        val old = session; session = null
        showSource.isChecked = false
        displayedSheet = null
        importing = true
        updatePrintActions()
        preview.clearImage(); bitmap?.recycle(); bitmap = null
        preview.setLoading(); message.setText(R.string.document_loading)
        worker.execute {
            old?.close()
            var officeSource: File? = null
            var officeKind: OfficeKind? = null
            var candidateSession: DocumentSession? = null
            var candidateOrientations = emptyList<Orientation>()
            // A name is optional, local-only and untrusted. Never query the provider
            // (including DISPLAY_NAME): a granted stream need not support metadata.
            val name = com.cryonum.captusbprint.queue.documentNameHint(uri.lastPathSegment)
            val result = runCatching {
                OfficeWorkerClient.importSource(applicationContext, uri,
                    cancelled = { request != generation }, allowStandard = true).use { imported ->
                    val kind = imported.importedKind
                    if (kind != null) {
                        val directory = File(noBackupFilesDir, "office-ui/intake-${UUID.randomUUID()}")
                        officeSource = directory
                        check(directory.mkdirs())
                        java.nio.file.Files.move(imported.file.toPath(), File(directory, "source.bin").toPath())
                        officeKind = kind
                        null
                    } else {
                        val directory = File(cacheDir, "stage-c-inspection").apply { check(isDirectory || mkdirs()) }
                        val target = File(directory, "${UUID.randomUUID()}.bin")
                        java.nio.file.Files.move(imported.file.toPath(), target.toPath())
                        DocumentInspector.openCopiedSession(applicationContext, target) { request != generation }.also {
                            candidateSession = it
                            candidateOrientations = it.readPageOrientations { request != generation }
                        }
                    }
                }
            }
            if (result.isFailure) {
                candidateSession?.close()
                officeSource?.let { OfficePrivateFiles.deleteTree(it) }; officeSource = null
            }
            runOnUiThread {
                if (isDestroyed || isFinishing || request != generation) {
                    if (importAttempt == attempt.id) attempt.event("CANCELLED", "IMPORT_INTERRUPTED")
                    result.getOrNull()?.close()
                    officeSource?.let { directory -> Thread { OfficePrivateFiles.deleteTree(directory) }.start() }
                    return@runOnUiThread
                }
                importing = false
                updatePrintActions()
                result.fold({ source ->
                    if (source == null) {
                        val directory = requireNotNull(officeSource)
                        sourceUri = null; restoring = null
                        runCatching {
                            startActivity(Intent(this, OfficeDocumentActivity::class.java)
                                .putExtra("office-source", directory.name.removePrefix("intake-"))
                                .putExtra("document-name", name)
                                .putExtra("office-kind", requireNotNull(officeKind).name))
                        }.onSuccess {
                            attempt.event("OFFICE_IMPORTED")
                            // The Office screen owns the private snapshot; the provider-facing
                            // intake screen no longer needs to remain in the activity stack.
                            finish()
                        }.onFailure {
                            worker.execute { OfficePrivateFiles.deleteTree(directory) }
                            attempt.reject(message, "OFFICE_SCREEN_FAILED", R.string.document_open_failed)
                        }
                        return@fold
                    }
                    attempt.event("IMPORTED")
                    bindSession(source, uri, candidateOrientations, name)
                }, {
                    sourceUri = null
                    attempt.event("IMPORT_FAILED", importCode(it))
                    val text = getString(importFailure(it))
                    message.text = text
                    preview.showError(text)
                })
            }
        }
    }
    private fun bindSession(source: DocumentSession, uri: Uri, candidateOrientations: List<Orientation>, name: String?) {
        session = source
        sourceOrientations = candidateOrientations
        documentName = name
        val meta = source.overview
        message.text = name ?: meta.format.label
        val saved = restoring; restoring = null
        val prefs = getPreferences(MODE_PRIVATE)
        val key = rangeKey(uri)
        val remembered = prefs.contains(key)
        pageRange.setText(saved?.getString("pages") ?: if (remembered) prefs.getString(key, "") else "")
        startPage.setText(saved?.getString("startPage") ?: if (remembered) prefs.getString(key + "-start", "") else "")
        parity.setSelection((saved?.getInt("parity") ?: if (remembered) prefs.getInt(key + "-parity", 0) else 0).coerceIn(0, 2))
        reverse.isChecked = saved?.getBoolean("reverse") ?: (remembered && prefs.getBoolean(key + "-reverse", false))
        copies.setText(saved?.getString("copies") ?: "1")
        collate.isChecked = saved?.getBoolean("collate", true) ?: true
        tonerSaver.isChecked = saved?.getBoolean("tonerSaver") ?: false
        contrast.setSelection((saved?.getInt("contrast") ?: 2).coerceIn(0, contrastChoices.lastIndex))
        manualDuplex.isChecked = saved?.getBoolean("manualDuplex") ?: false
        manualDuplex.isEnabled = source.overview.format == DocumentFormat.PDF
        skipBlank.isEnabled = source.overview.format == DocumentFormat.PDF
        skipBlank.isChecked = skipBlank.isEnabled && (saved?.getBoolean("skipBlank") ?: false)
        nUp.setSelection(if (source.overview.format == DocumentFormat.PDF) (saved?.getInt("nUp") ?: 0).coerceIn(0, 3) else 0)
        nUp.isEnabled = source.overview.format == DocumentFormat.PDF
        scaleMode.setSelection(if (source.overview.format == DocumentFormat.PDF) (saved?.getInt("scaleMode") ?: 0).coerceIn(0, 2) else 0)
        scaleValue.setText(saved?.getString("scaleValue") ?: "100")
        scaleMode.isEnabled = source.overview.format == DocumentFormat.PDF
        scaleValue.isEnabled = scaleMode.isEnabled
        margins = saved?.getIntArray("margins")?.let { runCatching { com.cryonum.captusbprint.core.PrintMargins.from(it.toList()) }.getOrNull() }
        updateMarginsLabel()
        // Keep an invalid remembered selection visible; never silently
        // replace it with an all-pages print. ConfirmPrint validates again.
        val invalidSelection = runCatching { plan(source) }.isFailure
        if (invalidSelection) message.append("\n" + getString(R.string.document_saved_range_invalid))
        val choice = if (nUp.selectedItemPosition > 0) 1 else (saved?.getInt("orientation") ?: getPreferences(MODE_PRIVATE).getInt("orientation", 0)).coerceIn(0,2)
        (orientation.getChildAt(choice) as RadioButton).isChecked = true
        rotation.isChecked = nUp.selectedItemPosition == 0 && (saved?.getBoolean("rotation") ?: getPreferences(MODE_PRIVATE).getBoolean("rotation", false))
        val initial = runCatching { plan(source).outputPageOrder.first() }.getOrDefault(0)
        requestPreview((saved?.getInt("page") ?: initial).coerceIn(0, meta.pageCount - 1))
        if (saved != null) pageScroll.post { pageScroll.scrollTo(0, saved.getInt("scroll")) }
    }

    internal data class IntakeSnapshot(val format: DocumentFormat?, val ready: Boolean, val importing: Boolean,
                                       val displayedPage: Int, val printEnabled: Boolean)
    internal fun intakeSnapshot() = IntakeSnapshot(session?.overview?.format, previewReady, importing,
        displayedPage, print.isEnabled)

    private fun orientationMode() = findViewById<RadioButton>(orientation.checkedRadioButtonId)?.tag as? Int ?: 0
    private fun selectedOrientation(page: Int = 0): Orientation {
        val source = session ?: return Orientation.PORTRAIT
        return when (orientationMode()) {
            1 -> Orientation.PORTRAIT; 2 -> Orientation.LANDSCAPE
            else -> if (nUp.selectedItemPosition > 0) Orientation.PORTRAIT
                else sourceOrientations.getOrNull(page) ?: PageOrientationChoice.AUTO.resolve(source.overview.width, source.overview.height)
        }
    }
    private fun navigatePreview(delta: Int) {
        val sheet = displayedSheet
        val target = when {
            sheet == null -> displayedPage + delta
            delta < 0 -> sheet.previous
            else -> sheet.next
        } ?: return
        requestPreview(target)
    }

    private fun requestPreview(requestedPage: Int, detail: Pair<Float, Float>? = null) {
        preview.removeCallbacks(refreshFirst)
        val source = session ?: return
        if (copying || requestedPage !in 0 until source.overview.pageCount) return
        val request = generation
        val render = ++previewGeneration
        val degrees = if (rotation.isChecked) 90 else 0
        val currentPlan = runCatching { plan(source) }.getOrNull()
        val layoutMode = nUp.selectedItemPosition > 0 && !showSource.isChecked
        if (layoutMode && currentPlan == null) {
            previewReady = false
            preview.showError(getString(R.string.document_plan_invalid))
            updatePrintActions()
            return
        }
        val sheet = currentPlan?.takeIf { layoutMode }?.let { PreviewGroup.forPage(it, requestedPage) }
        val page = sheet?.pages?.first() ?: requestedPage
        val orientation = if (currentPlan != null && page in currentPlan.pageIndices) currentPlan.orientationForPage(page)
            else selectedOrientation(page)
        val group = sheet?.pages ?: listOf(page)
        val n = if (sheet == null) 1 else requireNotNull(currentPlan).pagesPerSheet
        val scale = currentPlan?.scalePercent ?: 0
        val toner = tonerSaver.isChecked
        val contrastValue = selectedContrast()
        val marginValue = margins
        if (detail == null) {
            previewReady = false
            preview.setLoading()
            updatePrintActions()
        } else preview.beginDetail()
        worker.execute {
            val result = runCatching { source.renderLayoutPreview(page, orientation, degrees, group, n, scale, lowMemory = PrintQueueRuntime.lowMemoryMode(), tonerSaver = toner, contrastPercent = contrastValue, margins = marginValue, detail = detail) {
                request != generation || render != previewGeneration } }
            runOnUiThread {
                if (isDestroyed || isFinishing || request != generation || render != previewGeneration) {
                    result.getOrNull()?.recycle(); return@runOnUiThread
                }
                if (detail != null) {
                    preview.finishDetail(result.getOrNull())
                    return@runOnUiThread
                }
                result.fold({ next ->
                    preview.clearImage(); bitmap?.recycle(); bitmap = next
                    displayedPage = page; previewReady = true
                    reviewedGroup = group; reviewedNUp = n; reviewedScale = scale; reviewedTonerSaver = toner; reviewedContrast = contrastValue; reviewedMargins = marginValue; reviewedOrientation = orientation; reviewedRotation = degrees
                    displayedSheet = sheet
                    preview.showDocument()
                    if (sheet == null) preview.showBitmap(next, page, source.overview.pageCount,
                        if (showSource.isChecked) null else getString(R.string.rd_first, page + 1, source.overview.pageCount))
                    else preview.showBitmap(next, sheet.position, sheet.total,
                        getString(R.string.document_preview_sheet, sheet.position + 1, sheet.total, sheet.pageNumbers))
                    importAttempt?.let { PrintAttempts.record(this, it, "PREVIEW_READY") }
                    status.text = ""
                }, {
                    importAttempt?.let { id -> PrintAttempts.record(this, id, "PREVIEW_FAILED", "RENDER_FAILED") }
                    preview.showError(getString(R.string.document_open_failed))
                })
                updatePrintActions()
            }
        }
    }
    /** Three explicit reusable slots, containing only settings, no URIs or page selections. */
    private fun configureProfile() {
        if (copying || session == null) return
        val prefs = getSharedPreferences("print-profiles", MODE_PRIVATE)
        val labels = (1..3).map { slot ->
            getString(R.string.document_profile_slot,slot) +
                if (prefs.contains("slot-$slot")) " •" else ""
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle(R.string.document_profiles).setItems(labels) { _, index ->
            val key = "slot-${index+1}"
            AlertDialog.Builder(this).setTitle(labels[index]).setItems(arrayOf(
                getString(R.string.document_profile_load),getString(R.string.document_profile_save),
                getString(R.string.document_profile_delete))) { _, action ->
                when (action) {
                    0 -> {
                        val raw = prefs.getString(key,null)
                        if (raw == null) { status.setText(R.string.document_profile_empty); return@setItems }
                        runCatching { applyProfile(org.json.JSONObject(raw)) }.onFailure {
                            status.setText(R.string.document_profile_incompatible)
                        }
                    }
                    1 -> {
                        if (runCatching { plan(requireNotNull(session)) }.isFailure) {
                            status.setText(R.string.document_plan_invalid); return@setItems
                        }
                        val value = org.json.JSONObject()
                            .put("copies",copies.text.toString().trim().toInt())
                            .put("collate",collate.isChecked).put("toner",tonerSaver.isChecked)
                            .put("contrast",contrast.selectedItemPosition).put("duplex",manualDuplex.isChecked)
                            .put("nup",nUp.selectedItemPosition).put("scaleMode",scaleMode.selectedItemPosition)
                            .put("scaleValue",scaleValue.text.toString().trim().take(3))
                            .put("orientation",orientationMode()).put("rotate",rotation.isChecked)
                            .put("skipBlank",skipBlank.isChecked)
                        margins?.let { value.put("margins",org.json.JSONArray(it.millimeters())) }
                        prefs.edit().putString(key,value.toString()).apply()
                        status.setText(R.string.document_profile_saved)
                    }
                    2 -> prefs.edit().remove(key).apply()
                }
            }.show()
        }.show()
    }
    private fun applyProfile(value: org.json.JSONObject) {
        val source = requireNotNull(session)
        val pdf = source.overview.format == DocumentFormat.PDF
        val count = value.getInt("copies").also { require(it in 1..JobSpecification.MAX_COPIES) }
        val mode = value.getInt("orientation").also { require(it in 0..2) }
        val n = value.getInt("nup").also { require(it in 0..3) }
        val scale = value.getInt("scaleMode").also { require(it in 0..2) }
        val custom = value.optString("scaleValue","100")
        if (scale == 2) require(custom.toInt() in 25..200)
        val mappedMargins = value.optJSONArray("margins")?.let { array ->
            require(array.length()==4)
            com.cryonum.captusbprint.core.PrintMargins.from((0 until 4).map { array.getInt(it) })
        }
        val duplex = value.optBoolean("duplex")
        val skip = value.optBoolean("skipBlank")
        val rotate = if (value.optBoolean("rotate")) 90 else 0
        val contrastIndex = value.optInt("contrast",2).also { require(it in contrastChoices.indices) }
        val pagesPerSheet = listOf(1,2,4,8)[n]
        val scalePercent = when(scale) { 1 -> 100; 2 -> custom.toInt(); else -> 0 }
        require(pdf || (n==0 && scale==0 && !duplex && !skip))
        require(!skip || (!duplex && n==0))
        val paperOrientation = when(mode) {
            1 -> Orientation.PORTRAIT
            2 -> Orientation.LANDSCAPE
            else -> if (n>0) Orientation.PORTRAIT else sourceOrientations.firstOrNull()
                ?: PageOrientationChoice.AUTO.resolve(source.overview.width,source.overview.height)
        }
        // Validate the entire candidate against the current document and selection
        // before touching any widget. A rejected profile must not partly apply.
        val revised = JobSpecification.create(source.overview.pageCount,selectedRange(source),count,paperOrientation,
            contentRotationDegrees=rotate,parity=PageParity.entries[parity.selectedItemPosition.coerceIn(0,2)],
            reverse=reverse.isChecked,collated=value.optBoolean("collate",true),manualDuplex=duplex,
            pagesPerSheet=pagesPerSheet,scalePercent=scalePercent,tonerSaver=value.optBoolean("toner"),
            contrastPercent=contrastChoices[contrastIndex],margins=mappedMargins,
            autoOrientations=if(pdf && mode==0 && n==0) sourceOrientations else null)
        source.validatePlan(revised)
        copies.setText(count.toString()); collate.isChecked=value.optBoolean("collate",true)
        tonerSaver.isChecked=value.optBoolean("toner")
        contrast.setSelection(contrastIndex)
        manualDuplex.isChecked=value.optBoolean("duplex")
        nUp.setSelection(n); scaleMode.setSelection(scale); scaleValue.setText(custom)
        orientation.check((0 until orientation.childCount).map { orientation.getChildAt(it) }
            .first { it.tag == mode }.id)
        rotation.isChecked=value.optBoolean("rotate"); skipBlank.isChecked=value.optBoolean("skipBlank")
        margins=mappedMargins; updateMarginsLabel(); blankSelection=null
        requestPreview(revised.outputPageOrder.first())
        status.setText(R.string.document_profile_loaded)
    }

    private fun updateMarginsLabel() {
        marginButton.text = margins?.let { getString(R.string.document_margins_value, it.left, it.top, it.right, it.bottom) }
            ?: getString(R.string.document_margins_default)
    }
    private fun configureMargins() {
        if (copying) return
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24,0,24,0) }
        val fields = listOf(R.string.document_margin_left, R.string.document_margin_top,
            R.string.document_margin_right, R.string.document_margin_bottom).mapIndexed { index, label ->
            panel.addView(TextView(this).apply { setText(label) })
            EditText(this).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setSingleLine(true); setText((margins?.millimeters()?.get(index) ?: 11).toString())
                panel.addView(this)
            }
        }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.document_margins_title).setView(panel)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.document_margins_reset) { _, _ ->
                margins = null; updateMarginsLabel(); requestPreview(displayedPage)
            }.setPositiveButton(android.R.string.ok, null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = runCatching { com.cryonum.captusbprint.core.PrintMargins.from(fields.map { it.text.toString().trim().toInt() }) }.getOrNull()
                if (value == null) {
                    fields.first().error = getString(R.string.document_margins_invalid); return@setOnClickListener
                }
                margins = value; updateMarginsLabel(); dialog.dismiss(); requestPreview(displayedPage)
            }
        }
        dialog.show()
    }

    private fun selectedRange(source: DocumentSession): String {
        val range = pageRange.text.toString().trim()
        val start = startPage.text.toString().trim()
        require(start.isEmpty() || range.isEmpty()) // never silently override a selected range
        return if (start.isEmpty()) range else {
            val first = start.toInt()
            require(first in 1..source.overview.pageCount)
            "$first-${source.overview.pageCount}"
        }
    }

    private fun plan(source: DocumentSession): JobSpecification {
        val selection = selectedRange(source)
        val n = listOf(1, 2, 4, 8)[nUp.selectedItemPosition.coerceIn(0, 3)]
        val scale = when (scaleMode.selectedItemPosition) {
            1 -> 100
            2 -> scaleValue.text.toString().trim().toInt().also { require(it in 25..200) }
            else -> 0
        }
        require((!manualDuplex.isChecked && n == 1 && scale == 0) || source.overview.format == DocumentFormat.PDF)
        return JobSpecification.create(source.overview.pageCount,
            selection, copies.text.toString().trim().toInt(), selectedOrientation(),
            contentRotationDegrees = if (rotation.isChecked) 90 else 0,
            parity = PageParity.entries[parity.selectedItemPosition.coerceIn(0, 2)], reverse = reverse.isChecked, collated = collate.isChecked, manualDuplex = manualDuplex.isChecked, pagesPerSheet = n, scalePercent = scale, tonerSaver = tonerSaver.isChecked, contrastPercent = selectedContrast(), margins = margins,
            autoOrientations = if (source.overview.format == DocumentFormat.PDF && orientationMode() == 0 && n == 1)
                sourceOrientations.also { require(it.size == source.overview.pageCount) } else null)
    }

    private fun firstOutput(plan: JobSpecification): Int? {
        val skipped = blankSelection?.takeIf { skipBlank.isChecked && it.first == plan }?.second.orEmpty()
        return plan.outputPageOrder.firstOrNull { it !in skipped }
    }

    private fun updatePrintActions() {
        pick.isEnabled = !copying && !importing
        pickMultiple.isEnabled = pick.isEnabled
        cancelImport.visibility = if (importing || blankScan) View.VISIBLE else View.GONE
        cancelImport.setText(if (blankScan) R.string.document_blank_stop else R.string.document_cancel_import)
        val source = session
        fun visible(show: Boolean) = if (show) View.VISIBLE else View.GONE
        selection.visibility = visible(source == null && !importing)
        showSource.visibility = visible(source != null && nUp.selectedItemPosition > 0)
        rangeCard.visibility = visible(source != null)
        quick.visibility = visible(source != null && !editing)
        advanced.visibility = visible(source != null && editing)
        printActions.visibility = visible(source != null)
        print.visibility = visible(!editing && !testRunning)
        applySettings.visibility = visible(editing)
        applySettings.isEnabled = !copying
        total.visibility = visible(!editing)
        val grouped = nUp.selectedItemPosition > 0
        nUpNote.text = if (grouped) getString(R.string.rd_nup, 1 shl nUp.selectedItemPosition) else ""
        nUpNote.visibility = visible(grouped)
        val pdf = source?.overview?.format == DocumentFormat.PDF
        val expected = source?.let { runCatching { plan(it) }.getOrNull() }
        if (source != null) {
            val p = expected
            val count = p?.outputPageOrder?.size ?: 0
            val sheets = if (p?.manualDuplex == true) count / 2 else count
            val copyLabel = p?.let { resources.getQuantityString(R.plurals.rd_copies, it.copies, it.copies) }
            total.text = when {
                copying -> getString(R.string.document_enqueuing)
                p == null -> getString(R.string.document_plan_invalid)
                firstOutput(p) == null -> getString(R.string.document_blank_all)
                !previewReady -> getString(R.string.preview_loading)
                else -> resources.getQuantityString(R.plurals.rd_sheets, sheets, sheets) + " · " + copyLabel
            }
            orderHeading.text = getString(R.string.rd_order) + (copyLabel?.let { "\n" + it + ", " +
                getString(if (reverse.isChecked) R.string.rd_reverse else R.string.rd_normal_order) } ?: "")
            qualityHeading.text = getString(R.string.rd_quality) + "\n" +
                (if (margins == null) getString(R.string.rd_default_quality) else marginButton.text)
            orientationHeading.text = getString(R.string.document_orientation) + " · " +
                (orientation.getChildAt(orientationMode()) as RadioButton).text
            manualDuplex.isEnabled = pdf && !grouped
            rotation.isEnabled = !grouped && !testRunning
            scaleMode.isEnabled = pdf && !grouped
            skipBlank.isEnabled = pdf && !grouped && !manualDuplex.isChecked
            orientationHeading.isEnabled = !grouped && !testRunning
            for (i in 0 until orientation.childCount) orientation.getChildAt(i).isEnabled = orientationHeading.isEnabled
            if (grouped) orientationHeading.text = getString(R.string.document_orientation) + " · " +
                getString(R.string.document_portrait) + " · " + getString(R.string.rd_nup_short)
            nUp.visibility = visible(pdf)
            (nUp.parent as View).visibility = visible(pdf)
            listOf(manualDuplex, skipBlank).forEach { it.visibility = visible(pdf) }
        }
        val first = expected?.let(::firstOutput)
        val firstVisible = expected != null && first != null && displayedPage == first && reviewedNUp == expected.pagesPerSheet &&
            reviewedGroup == expected.sourceGroup(first)
        showFirst.visibility = visible(previewReady && !editing && first != null && !firstVisible)
        showFirst.isEnabled = !copying
        print.isEnabled = previewReady && !copying && !editing && firstVisible
        testPrint.visibility = if (session?.overview?.format == DocumentFormat.PDF) View.VISIBLE else View.GONE
        testPrint.isEnabled = previewReady && !copying && !editing
        cancelTestPrint.visibility = if (testRunning) View.VISIBLE else View.GONE
    }

    /** Fixed localized messages only; never display provider exception text or a source URI. */
    private fun importCode(error: Throwable): String = when (error) {
        is SecurityException -> "SOURCE_ACCESS"
        is CancellationException -> "CANCELLED"
        is OfficeConversionFailure -> error.reason.name
        is PrivateDocumentImport.Failure -> error.reason.name
        else -> "DOCUMENT_OPEN_FAILED"
    }

    private fun importFailure(error: Throwable): Int = when (error) {
        is SecurityException -> R.string.document_access_failed
        is CancellationException -> R.string.document_import_cancelled
        is OfficeConversionFailure -> OfficePreviewMessages.resource(error.reason)
        is PrivateDocumentImport.Failure -> when (error.reason) {
            PrivateDocumentImport.Reason.TOO_LARGE -> R.string.document_import_too_large
            PrivateDocumentImport.Reason.NO_SPACE -> R.string.document_import_no_space
            PrivateDocumentImport.Reason.EMPTY -> R.string.document_import_empty
            PrivateDocumentImport.Reason.NO_DATA -> R.string.document_import_no_data
            PrivateDocumentImport.Reason.TIMED_OUT -> R.string.document_import_timed_out
            PrivateDocumentImport.Reason.UNSUPPORTED -> R.string.document_import_unsupported
            else -> R.string.document_open_failed
        }
        else -> R.string.document_open_failed
    }

    /** Restore the previously owner-tested one-sheet pilot, without changing either CAPT engine. */
    private fun confirmTestPrint() {
        val attempt = DocumentSubmission(this, "PDF_TEST")
        val source = session ?: return attempt.reject(status, "NO_DOCUMENT", R.string.document_plan_invalid)
        if (copying || !previewReady) return attempt.reject(status, "PREVIEW_NOT_READY", R.string.document_plan_invalid)
        val frozen = runCatching { plan(source) }.getOrElse {
            return attempt.reject(status, "INVALID_PLAN", R.string.document_plan_invalid)
        }
        if (frozen.pagesPerSheet != 1 || frozen.manualDuplex || frozen.scalePercent != 0 || frozen.tonerSaver ||
            frozen.contrastPercent != 100 || frozen.margins != null || skipBlank.isChecked)
            return attempt.reject(status, "PDF_TEST_LAYOUT", R.string.document_test_default_layout)
        FirstPdfPrintGate.rejection(source.overview.format, frozen, displayedPage)?.let {
            attempt.event("REJECTED", "PDF_TEST_SELECTION")
            status.text = it
            return
        }
        if (!attempt.queueAvailable(status)) return
        if (PrintQueueRuntime.hasWork()) return attempt.reject(status, "QUEUE_BUSY", R.string.document_test_queue_busy)
        val device = attempt.printer(status) ?: return
        val request = generation
        val page = displayedPage
        AlertDialog.Builder(this).setTitle(R.string.document_test_print)
            .setMessage(getString(R.string.document_test_confirm, page + 1))
            .setNegativeButton(android.R.string.cancel) { _, _ -> attempt.cancel() }
            .setOnCancelListener { attempt.cancel() }
            .setPositiveButton(R.string.document_test_action) { _, _ ->
                if (source !== session || request != generation || page != displayedPage ||
                    !visible || !previewReady || copying || skipBlank.isChecked ||
                    runCatching { plan(source) }.getOrNull() != frozen) {
                    attempt.reject(status, "PLAN_CHANGED", R.string.document_plan_invalid)
                    return@setPositiveButton
                }
                if (!attempt.queueAvailable(status) || attempt.printer(status, device.deviceName) == null)
                    return@setPositiveButton
                if (PrintQueueRuntime.hasWork()) {
                    attempt.reject(status, "QUEUE_BUSY", R.string.document_test_queue_busy)
                    return@setPositiveButton
                }
                copying = true; testRunning = true; testCancelled.set(false)
                pick.isEnabled = false; pageRange.isEnabled = false; startPage.isEnabled = false; copies.isEnabled = false
                rotation.isEnabled = false
                for (i in 0 until orientation.childCount) orientation.getChildAt(i).isEnabled = false
                updatePrintActions()
                status.setText(R.string.document_test_preparing)
                worker.execute {
                    val result = runCatching {
                        FirstPdfPrintAttempt.execute(applicationContext, source, page,
                            frozen.contentRotationDegrees, device.deviceName,
                            cancelled = { testCancelled.get() || request != generation },
                            attemptId = attempt.id) { stage ->
                            runOnUiThread {
                                if (!isDestroyed && !isFinishing && request == generation) status.text = stage
                            }
                        }
                    }.onFailure { attempt.event("PDF_TEST_FAILED", "PDF_TEST_INTERRUPTED") }
                    runOnUiThread {
                        if (isDestroyed || isFinishing) return@runOnUiThread
                        copying = false; testRunning = false
                        pick.isEnabled = true; pageRange.isEnabled = true; startPage.isEnabled = true; copies.isEnabled = true
                        rotation.isEnabled = true
                        for (i in 0 until orientation.childCount) orientation.getChildAt(i).isEnabled = true
                        updatePrintActions()
                        status.text = result.getOrElse { getString(R.string.document_test_failed) }
                    }
                }
            }.show()
    }

    private fun scanBlankPages(source: DocumentSession, raw: JobSpecification, attempt: DocumentSubmission) {
        if (source.overview.format != DocumentFormat.PDF || raw.manualDuplex || raw.pagesPerSheet != 1) {
            return attempt.reject(status, "BLANK_SCAN_INCOMPATIBLE", R.string.document_blank_incompatible)
        }
        val version = generation
        attempt.event("BLANK_SCAN_STARTED")
        blankCancelled.set(false); blankScan = true; copying = true
        updatePrintActions()
        worker.execute {
            val result = runCatching {
                val blank = linkedSetOf<Int>()
                val stopped = { blankCancelled.get() || generation != version }
                raw.pageIndices.forEachIndexed { index, page ->
                    if (stopped()) throw CancellationException()
                    if (source.isBlankPrintPage(page, raw, stopped)) blank.add(page)
                    runOnUiThread {
                        if (blankScan && generation == version && !isDestroyed)
                            status.text = getString(R.string.document_blank_progress, index+1, raw.pageIndices.size)
                    }
                }
                blank.toSet()
            }
            runOnUiThread {
                if (isDestroyed || isFinishing || generation != version) {
                    attempt.event("CANCELLED", "SCREEN_STOPPED")
                    return@runOnUiThread
                }
                blankScan = false
                copying = false
                updatePrintActions()
                if (blankCancelled.get() || result.exceptionOrNull() is CancellationException) {
                    attempt.event("CANCELLED", "BLANK_SCAN_CANCELLED")
                    status.setText(R.string.document_blank_cancelled)
                    return@runOnUiThread
                }
                if (result.isFailure) {
                    attempt.reject(status, "BLANK_SCAN_FAILED", R.string.document_blank_failed)
                    return@runOnUiThread
                }
                if (!visible || source !== session || !skipBlank.isChecked || runCatching { plan(source) }.getOrNull() != raw) {
                    attempt.reject(status, "PLAN_CHANGED", R.string.document_plan_invalid)
                    return@runOnUiThread
                }
                blankSelection = raw to result.getOrThrow()
                attempt.event("BLANK_SCAN_READY")
                confirmPrint(attempt)
            }
        }
    }

    private fun confirmPrint(attempt: DocumentSubmission = DocumentSubmission(this,
        if (session?.overview?.format == DocumentFormat.PDF) "DIRECT_PDF" else "DIRECT_DOCUMENT")) {
        if (!attempt.queueAvailable(status)) return
        val source = session ?: return attempt.reject(status, "NO_DOCUMENT", R.string.document_plan_invalid)
        if (copying || !previewReady) return attempt.reject(status, "PREVIEW_NOT_READY", R.string.document_plan_invalid)
        val raw = runCatching { plan(source) }.getOrElse {
            return attempt.reject(status, "INVALID_PLAN", R.string.document_plan_invalid)
        }
        val skipping = skipBlank.isChecked
        if (skipping && blankSelection?.first != raw) return scanBlankPages(source, raw, attempt)
        val skipped = if (skipping) requireNotNull(blankSelection).second else emptySet()
        val frozen = if (skipping) runCatching { raw.withoutBlankPages(skipped) }.getOrElse {
            return attempt.reject(status, "ALL_PAGES_BLANK", R.string.document_blank_all)
        } else raw
        val firstGroup = frozen.sourceGroup(frozen.outputPageOrder.first())
        if (frozen.outputPageOrder.first() != displayedPage || reviewedGroup != firstGroup || reviewedNUp != frozen.pagesPerSheet || reviewedScale != frozen.scalePercent || reviewedTonerSaver != frozen.tonerSaver || reviewedContrast != frozen.contrastPercent || reviewedMargins != frozen.margins ||
            reviewedOrientation != frozen.orientationForPage(frozen.outputPageOrder.first()) || reviewedRotation != frozen.contentRotationDegrees) {
            showSource.isChecked = false
            requestPreview(frozen.outputPageOrder.first())
            return attempt.reject(status, "FIRST_SHEET_REVIEW_REQUIRED", R.string.document_preview_first)
        }
        val device = attempt.printer(status) ?: return
        val storage = PrintQueueRuntime.estimateStorage(source.overview.copiedBytes,
            source.overview.format == DocumentFormat.PDF, frozen.outputPageOrder.size)
        if (!storage.fitsMinimum) return attempt.reject(status, "QUEUE_STORAGE_LIMIT", R.string.queue_storage_limit)
        val storageText = getString(R.string.document_storage_estimate,
            android.text.format.Formatter.formatFileSize(this, storage.maximumBytes),
            android.text.format.Formatter.formatFileSize(this, storage.availableBytes)) +
            if (!storage.fitsMaximum) "\n" + getString(R.string.document_storage_uncertain) else ""
        val request = generation
        val submission = attempt.id
        attempt.event("AWAITING_CONFIRMATION")
        AlertDialog.Builder(this).setTitle(R.string.document_print)
            .setMessage(getString(R.string.document_print_confirm, frozen.outputPageOrder.size,
                frozen.copies, frozen.pageIndices.take(20).joinToString(", ") { (it+1).toString() } +
                    (if (frozen.pageIndices.size > 20) ", …" else ""),
                getString(if (frozen.pageOrientations.values.distinct().size > 1) R.string.document_mixed_orientation
                    else if (frozen.orientation == Orientation.PORTRAIT) R.string.document_portrait else R.string.document_landscape), frozen.contentRotationDegrees) +
                (if (frozen.manualDuplex) "\n\n" + getString(R.string.document_duplex_confirm, frozen.outputPageOrder.size / 2) else "") +
                (if (frozen.pagesPerSheet > 1) "\n" + getString(R.string.document_nup_confirm, frozen.pagesPerSheet) else "") +
                (if (frozen.scalePercent > 0) "\n" + getString(R.string.document_scale_confirm, frozen.scalePercent) else "") +
                (if (frozen.tonerSaver) "\n" + getString(R.string.document_toner_saver) else "") +
                (if (frozen.contrastPercent != 100) "\n" + getString(R.string.document_contrast_value, frozen.contrastPercent) else "") +
                (if (skipped.isNotEmpty()) "\n" + getString(R.string.document_blank_pages_confirm, skipped.size,
                    skipped.joinToString(", ") { (it+1).toString() }) else "") +
                (frozen.margins?.let { "\n" + getString(R.string.document_margins_value, it.left,it.top,it.right,it.bottom) } ?: "") +
                "\n\n" + storageText)
            .setNegativeButton(android.R.string.cancel) { _, _ -> attempt.cancel() }
            .setOnCancelListener { attempt.cancel() }
            .setPositiveButton(R.string.document_print_action) { _, _ ->
                if (source !== session || request != generation || !previewReady || copying ||
                    !visible || skipBlank.isChecked != skipping ||
                    runCatching { plan(source) }.getOrNull() != raw) {
                    attempt.reject(status, "PLAN_CHANGED", R.string.document_plan_invalid)
                    return@setPositiveButton
                }
                if (!attempt.queueAvailable(status) || attempt.printer(status, device.deviceName) == null)
                    return@setPositiveButton
                val foreground = foregroundVersion
                attempt.event("ENQUEUE_STARTED")
                // Notification denial does not remove the OS foreground-service requirement.
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 201)
                }
                copying = true; pick.isEnabled = false
                updatePrintActions()
                status.setText(R.string.document_enqueuing)
                saveRange()
                getPreferences(MODE_PRIVATE).edit()
                    .putInt("orientation", findViewById<RadioButton>(orientation.checkedRadioButtonId)?.tag as? Int ?: 0)
                    .putBoolean("rotation", rotation.isChecked).apply()
                worker.execute {
                    val result = runCatching {
                        PrintQueueRuntime.enqueue(applicationContext, source, frozen, device.deviceName, submission, documentName)
                    }
                    result.getOrNull()?.let { attempt.event("HELD", job = it) }
                    runOnUiThread {
                        val decision = HeldHandoff.decide(!isDestroyed && !isFinishing, request == generation,
                            visible, foreground == foregroundVersion)
                        if (decision != HeldHandoff.DISCARD_STALE) {
                            copying = false
                            updatePrintActions()
                        }
                        if (decision != HeldHandoff.CONTINUE) {
                            attempt.event("CANCELLED", "SCREEN_STOPPED")
                            attempt.discard(listOfNotNull(result.getOrNull()))
                            if (decision == HeldHandoff.CANCEL_AND_UNLOCK)
                                status.setText(R.string.document_screen_stopped)
                            return@runOnUiThread
                        }
                        result.fold({ id ->
                            if (!attempt.queueAvailable(status) || attempt.printer(status, device.deviceName) == null) {
                                attempt.discard(listOf(id))
                                return@fold
                            }
                            if (attempt.activate(status, listOf(id))) {
                                startActivity(Intent(this, PrintQueueActivity::class.java))
                            } else attempt.discard(listOf(id))
                        }, { error ->
                            val reason = queueFailure(error)
                            attempt.reject(status, reason.name, OfficePreviewMessages.resource(reason))
                        })
                    }
                }
            }.show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("editing", editing)
        outState.putBoolean("orderOpen", orderHeading.isSelected)
        outState.putBoolean("qualityOpen", qualityHeading.isSelected)
        outState.putInt("scroll", pageScroll.scrollY)
        outState.putBoolean("hadSource", sourceUri != null)
        outState.putString("pages", pageRange.text.toString()); outState.putString("copies", copies.text.toString())
        outState.putString("startPage", startPage.text.toString())
        outState.putInt("parity", parity.selectedItemPosition)
        outState.putBoolean("reverse", reverse.isChecked)
        outState.putBoolean("collate", collate.isChecked)
        outState.putBoolean("tonerSaver", tonerSaver.isChecked)
        outState.putInt("contrast", contrast.selectedItemPosition)
        outState.putBoolean("skipBlank", skipBlank.isChecked)
        margins?.let { outState.putIntArray("margins", it.millimeters().toIntArray()) }
        outState.putBoolean("manualDuplex", manualDuplex.isChecked)
        outState.putInt("nUp", nUp.selectedItemPosition)
        outState.putInt("scaleMode", scaleMode.selectedItemPosition)
        outState.putString("scaleValue", scaleValue.text.toString())
        outState.putInt("page", displayedPage)
        outState.putInt("orientation", findViewById<RadioButton>(orientation.checkedRadioButtonId)?.tag as? Int ?: 0)
        outState.putBoolean("rotation", rotation.isChecked)
    }
    override fun onDestroy() {
        testCancelled.set(true)
        ++generation; ++previewGeneration
        preview.removeCallbacks(refreshFirst)
        preview.clearImage(); bitmap?.recycle(); bitmap = null
        val source = session; session = null
        val uri = sourceUri
        if (isChangingConfigurations && !isFinishing && source != null && uri != null) {
            selectionState.retained = SelectedDocument.Snapshot(source, uri, sourceOrientations, documentName)
        } else worker.execute { source?.close() }
        worker.shutdown()
        super.onDestroy()
    }
}
