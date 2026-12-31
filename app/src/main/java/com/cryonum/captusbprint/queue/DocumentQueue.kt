package com.cryonum.captusbprint.queue

internal enum class QueuePhase {
    QUEUED, PREPARING, WAITING_PRINTER, TRANSMITTING, WAITING_CONFIRMATION, WAITING_PAPER,
    COUNTER_CONFIRMED, CANCELLED, ERROR, OUTCOME_UNKNOWN;
    val terminal get() = this in setOf(COUNTER_CONFIRMED, CANCELLED, ERROR, OUTCOME_UNKNOWN)
}

internal data class QueueRecord(val id: Long, val format: String, val sheets: Int,
    val phase: QueuePhase = QueuePhase.QUEUED, val confirmed: Int = 0,
    val usbStarted: Boolean = false, val cancelRequested: Boolean = false,
    val failure: String? = null, val ready: Boolean = true,
    val preparedPages: Int = 0, val preparationTotal: Int = 0,
    val preparationEtaSeconds: Long? = null, val totalEtaSeconds: Long? = null,
    val nextSourcePage: Int? = null, val nextCopy: Int? = null,
    val submissionId: String? = null, val documentName: String? = null,
    val manualDuplex: Boolean = false, val duplexAwaitingTurn: Boolean = false,
    val recoveryChildId: Long? = null, val recoveredFromId: Long? = null,
    val historyRetained: Boolean = false, val reprintOfId: Long? = null,
    val outcomeReviewed: Boolean = false, val completedAtMillis: Long? = null) {
    // Persisted origin, independent of the volatile framework handle or Work.
    val isSystemPrint: Boolean get() = format == "SYSTEM_PDF"
}

/** FIFO intent, not automatic replay. Uncertain/failed USB jobs pause the queue. */
internal class DocumentQueue(
    private val isBackPass: (QueueRecord) -> Boolean = { false },
    private val protectedFile: (Long) -> Boolean = { false }
) {
    // Session-local approval. Restoring a snapshot always requires a new decision.
    private var approvedOnly: Long? = null
    private fun eligible(row: QueueRecord) = row.phase == QueuePhase.QUEUED && row.ready &&
        !row.duplexAwaitingTurn && (approvedOnly == null || approvedOnly == row.id)

    /** Execution priority is independent of history age. Reserve a slot BEFORE mutation. */
    private fun reserveHistorySlot(parent: Long?) {
        if (records.size < 50) return
        val victim = records.asSequence().filter { row ->
            row.phase.terminal && row.id != parent && !row.historyRetained &&
                (row.phase != QueuePhase.OUTCOME_UNKNOWN || row.outcomeReviewed) && !protectedFile(row.id)
        }.minWithOrNull(compareBy({ it.completedAtMillis ?: it.id }, { it.id }))
        check(victim != null) { "QUEUE_HISTORY_FULL" }
        records.remove(victim)
    }

    private val records = ArrayList<QueueRecord>()
    var paused = false; private set
    private var active: Long? = null
    @Synchronized fun snapshot() = records.toList()
    @Synchronized fun candidate() = records.firstOrNull(::eligible)
    @Synchronized fun singleApproval() = approvedOnly != null
    @Synchronized fun hasRunnableWork() = candidate() != null
    @Synchronized fun add(record: QueueRecord) {
        require(record.id > 0 && record.sheets in 1..2000)
        check(records.none { it.id == record.id })
        check(record.submissionId == null || records.none { it.submissionId == record.submissionId }) {
            "DUPLICATE_SUBMISSION"
        }
        check(records.count { !it.phase.terminal } < 4) { "Queue full" }
        reserveHistorySlot(record.recoveredFromId)
        records.add(record)
    }
    /** Publish the child and consume its parent in the same queue snapshot. */
    @Synchronized fun addRecovery(parentId: Long, child: QueueRecord) {
        val parent = records.single { it.id == parentId }
        check(parent.phase.terminal && parent.recoveryChildId == null)
        check(child.recoveredFromId == parentId && child.id != parentId)
        check(records.none { it.recoveredFromId == parentId })
        addPriority(child)
        val at = records.indexOfFirst { it.id == parentId }
        check(at >= 0)
        records[at] = records[at].copy(recoveryChildId = child.id)
    }
    @Synchronized fun canReplaceWaiting(id: Long): Boolean = paused && active == null &&
        records.any { it.id == id && it.phase == QueuePhase.QUEUED && it.ready &&
            !it.usbStarted && it.confirmed == 0 && !it.isSystemPrint && !it.duplexAwaitingTurn }
    @Synchronized fun replaceWaiting(id: Long, child: QueueRecord) {
        check(canReplaceWaiting(id))
        require(child.id > 0 && child.sheets in 1..2000 && child.recoveredFromId == id &&
            child.phase == QueuePhase.QUEUED && child.ready && !child.usbStarted && child.confirmed == 0)
        check(records.none { it.id == child.id })
        check(child.format == records.single { it.id == id }.format && !child.isSystemPrint)
        check(child.recoveryChildId == null && !child.historyRetained)
        reserveHistorySlot(id)
        val at = records.indexOfFirst { it.id == id }
        val parent = records[at]
        records[at] = child
        records.add(parent.copy(phase = QueuePhase.CANCELLED, failure = "JOB_EDITED", recoveryChildId = child.id))

    }
    @Synchronized fun addPriority(record: QueueRecord) {
        check(active == null)
        add(record)
        records.removeAt(records.indexOfFirst { it.id == record.id })
        records.add(0, record)
    }
    /** Reorder unstarted, activated jobs only; an active/parked job is never displaced. */
    @Synchronized fun moveWaiting(id: Long, delta: Int): Boolean {
        require(delta == -1 || delta == 1)
        val eligible = records.indices.filter { index ->
            val item = records[index]
            item.phase == QueuePhase.QUEUED && item.ready && !item.usbStarted && item.confirmed == 0
        }
        val from = eligible.indexOfFirst { records[it].id == id }
        if (from < 0 || from + delta !in eligible.indices) return false
        java.util.Collections.swap(records, eligible[from], eligible[from + delta])
        return true
    }
    @Synchronized fun activateAll(ids: List<Long>) {
        require(ids.isNotEmpty() && ids.distinct().size == ids.size)
        check(ids.all { id -> records.any { it.id == id && it.phase == QueuePhase.QUEUED && !it.ready } })
        ids.forEach { activate(it) }
    }
    @Synchronized fun activate(id: Long) {
        val index = records.indexOfFirst { it.id == id }
        check(index >= 0 && records[index].phase == QueuePhase.QUEUED && !records[index].ready)
        val row = records[index].copy(ready = true)
        records[index] = row
        // A reprint may itself be the suffix that starts on a back side.
        if (row.manualDuplex && isBackPass(row)) pauseForPrinter()
    }
    @Synchronized fun next(): QueueRecord? {
        if (paused || active != null) return null
        val record = candidate() ?: return null
        active = record.id
        return update(record.id, QueuePhase.PREPARING)
    }
    @Synchronized fun update(id: Long, phase: QueuePhase, confirmed: Int? = null,
                             usbStarted: Boolean? = null, failure: String? = null): QueueRecord {
        val at = records.indexOfFirst { it.id == id }
        check(at >= 0)
        val old = records[at]
        check(!old.phase.terminal)
        val allowed = when (old.phase) {
            QueuePhase.QUEUED -> setOf(QueuePhase.PREPARING, QueuePhase.CANCELLED, QueuePhase.ERROR)
            QueuePhase.PREPARING -> setOf(QueuePhase.WAITING_PAPER, QueuePhase.WAITING_PRINTER, QueuePhase.CANCELLED, QueuePhase.ERROR, QueuePhase.OUTCOME_UNKNOWN)
            QueuePhase.WAITING_PRINTER -> setOf(QueuePhase.TRANSMITTING, QueuePhase.CANCELLED, QueuePhase.ERROR, QueuePhase.OUTCOME_UNKNOWN)
            QueuePhase.TRANSMITTING -> setOf(QueuePhase.WAITING_CONFIRMATION, QueuePhase.WAITING_PAPER, QueuePhase.CANCELLED, QueuePhase.ERROR, QueuePhase.OUTCOME_UNKNOWN)
            QueuePhase.WAITING_CONFIRMATION -> setOf(QueuePhase.TRANSMITTING, QueuePhase.WAITING_CONFIRMATION,
                QueuePhase.COUNTER_CONFIRMED, QueuePhase.WAITING_PAPER, QueuePhase.CANCELLED, QueuePhase.ERROR, QueuePhase.OUTCOME_UNKNOWN)
            QueuePhase.WAITING_PAPER -> setOf(QueuePhase.CANCELLED, QueuePhase.ERROR, QueuePhase.OUTCOME_UNKNOWN)
            else -> emptySet()
        }
        check(phase in allowed) { "Invalid queue transition" }
        if (phase == QueuePhase.WAITING_PAPER && old.phase == QueuePhase.PREPARING) {
            check(failure == PAPER_PREFLIGHT && old.confirmed < old.sheets && !old.cancelRequested &&
                (confirmed == null || confirmed == old.confirmed) && usbStarted != true)
        }
        if (phase == QueuePhase.COUNTER_CONFIRMED) check((confirmed ?: old.confirmed) == old.sheets)
        require(confirmed == null || confirmed in old.confirmed..old.sheets)
        val next = old.copy(phase = phase, confirmed = confirmed ?: old.confirmed,
            duplexAwaitingTurn = false,
            usbStarted = old.usbStarted || usbStarted == true, failure = failure, outcomeReviewed = false,
            completedAtMillis = if (phase.terminal) System.currentTimeMillis() else null,
            preparationEtaSeconds = if (phase.terminal || phase == QueuePhase.WAITING_PAPER) null else old.preparationEtaSeconds,
            totalEtaSeconds = if (phase.terminal || phase == QueuePhase.WAITING_PAPER) null else old.totalEtaSeconds)
        records[at] = next
        if (phase.terminal || phase == QueuePhase.WAITING_PAPER) {
            if (active == id) active = null
            if (approvedOnly == id) {
                approvedOnly = null
                paused = true
            }
            if (phase == QueuePhase.WAITING_PAPER ||
                (next.usbStarted && phase !in setOf(QueuePhase.COUNTER_CONFIRMED, QueuePhase.CANCELLED))) paused = true
        }
        return next
    }
    /** Keep FIFO ownership across a fully confirmed, acknowledged CAPT segment.
     * No transition through QUEUED and no automatic restart after process death. */
    @Synchronized fun nextSegment(id: Long, confirmed: Int): QueueRecord {
        check(active == id)
        val at = records.indexOfFirst { it.id == id }
        check(at >= 0)
        val old = records[at]
        check(old.phase == QueuePhase.WAITING_CONFIRMATION && old.usbStarted)
        check(!old.cancelRequested)
        require(confirmed == old.confirmed && confirmed in 1 until old.sheets)
        return old.copy(phase = QueuePhase.PREPARING, failure = null).also { records[at] = it }
    }

    /** Park only after an acknowledged batch, preserving the physical offset. */
    @Synchronized fun parkSegment(id: Long, confirmed: Int, paperTurn: Boolean = false): QueueRecord {
        check(paused && active == id)
        val at = records.indexOfFirst { it.id == id }
        check(at >= 0)
        val old = records[at]
        check(old.phase == QueuePhase.WAITING_CONFIRMATION && old.usbStarted && !old.cancelRequested)
        require(confirmed == old.confirmed && confirmed in 1 until old.sheets)
        val parked = old.copy(phase = QueuePhase.QUEUED, preparationEtaSeconds = null, totalEtaSeconds = null,
            duplexAwaitingTurn = paperTurn || (old.manualDuplex && isBackPass(old)))
        records.removeAt(at); records.add(0, parked); active = null
        return parked
    }

    /** Preparation counts distinct source pages, never physically confirmed sheets. */
    @Synchronized fun preparation(id: Long, prepared: Int, total: Int): QueueRecord {
        val at = records.indexOfFirst { it.id == id }
        check(at >= 0)
        val old = records[at]
        check(old.phase == QueuePhase.PREPARING)
        require(total in 1..old.sheets && prepared in 0..total)
        require(old.preparationTotal == 0 || old.preparationTotal == total)
        require(prepared >= old.preparedPages)
        return old.copy(preparedPages = prepared, preparationTotal = total).also { records[at] = it }
    }
    @Synchronized fun position(id: Long, sourcePage: Int?, copy: Int?): QueueRecord {
        val at = records.indexOfFirst { it.id == id }
        check(at >= 0)
        val old = records[at]
        return old.copy(nextSourcePage = sourcePage, nextCopy = copy).also { records[at] = it }
    }

    @Synchronized fun estimate(id: Long, preparation: Long?, total: Long?): QueueRecord {
        val at = records.indexOfFirst { it.id == id }
        check(at >= 0)
        val old = records[at]
        if (old.phase.terminal || old.phase == QueuePhase.WAITING_PAPER || old.cancelRequested) return old
        require(preparation == null || preparation >= 0)
        require(total == null || total >= 0)
        return old.copy(preparationEtaSeconds = preparation, totalEtaSeconds = total).also { records[at] = it }
    }

    @Synchronized fun interruptIdle(id: Long) {
        val old = records.single { it.id == id }
        check(old.phase == QueuePhase.QUEUED || old.phase == QueuePhase.WAITING_PAPER)
        // No worker owns an idle record; the last known physical boundary survives.
        val at = records.indexOfFirst { it.id == id }
        records[at] = old.copy(phase = if (old.usbStarted) QueuePhase.OUTCOME_UNKNOWN else QueuePhase.ERROR,
            failure = "SERVICE_INTERRUPTED", preparationEtaSeconds = null, totalEtaSeconds = null)
        paused = true
    }
    @Synchronized fun cancel(id: Long) {
        val at = records.indexOfFirst { it.id == id }
        check(at >= 0)
        val old = records[at]
        if (old.phase.terminal) return
        if (old.phase in setOf(QueuePhase.QUEUED, QueuePhase.WAITING_PAPER)) update(id, QueuePhase.CANCELLED)
        else records[at] = old.copy(cancelRequested = true, preparationEtaSeconds = null, totalEtaSeconds = null)
    }
    @Synchronized fun unreviewed(): Set<Long> =
        records.filter { it.phase == QueuePhase.OUTCOME_UNKNOWN && !it.outcomeReviewed }.map { it.id }.toSet()

    @Synchronized fun resumeAfterInspection(turned: Boolean = false, reviewed: Set<Long> = emptySet(), only: Long? = null) {
        check(active == null && records.none { it.phase == QueuePhase.WAITING_PAPER })
        val turning = records.indices.filter { records[it].phase == QueuePhase.QUEUED && records[it].duplexAwaitingTurn }
        check(turning.isEmpty() || turned) { "PAPER_TURN_REQUIRED" }
        if (only != null) check(records.any { it.id == only && it.ready && it.phase == QueuePhase.QUEUED })
        check(turning.size <= 1 && (only == null || turning.all { records[it].id == only }))
        approvedOnly = only ?: turning.singleOrNull()?.let { records[it].id }
        turning.forEach { records[it] = records[it].copy(duplexAwaitingTurn = false) }
        records.indices.forEach { index ->
            val row = records[index]
            if (row.id in reviewed && row.phase == QueuePhase.OUTCOME_UNKNOWN)
                records[index] = row.copy(outcomeReviewed = true)
        }
        paused = false
    }
    @Synchronized fun pauseForPrinter() {
        paused = true
        // A pause invalidates a prior stack acknowledgement, even if a service
        // start failed before the worker got a chance to take the approved job.
        records.indices.forEach { index ->
            val row = records[index]
            if (row.phase == QueuePhase.QUEUED && row.manualDuplex && !row.duplexAwaitingTurn &&
                isBackPass(row)) records[index] = row.copy(duplexAwaitingTurn = true)
        }
    }
    @Synchronized fun resumePaper(id: Long) {
        check(active == null)
        val at = records.indexOfFirst { it.id == id }
        check(at >= 0)
        val old = records[at]
        check(old.phase == QueuePhase.WAITING_PAPER && old.confirmed < old.sheets)
        approvedOnly = id
        // The resumed segment has priority over later queued documents.
        records.removeAt(at)
        records.add(0, old.copy(phase = QueuePhase.QUEUED, cancelRequested = false, failure = null, ready = true))
        paused = false
    }
    @Synchronized fun requireStackCheck(id: Long) {
        val at = records.indexOfFirst { it.id == id }
        val row = records[at]
        check(row.manualDuplex && row.phase == QueuePhase.QUEUED)
        records[at] = row.copy(duplexAwaitingTurn = true)
        paused = true
    }

    /** No new USB admission after a checkpoint that was not durably acknowledged. */
    @Synchronized fun persistenceFailed(id: Long) {
        val at = records.indexOfFirst { it.id == id }
        val row = records[at]
        records[at] = row.copy(phase = if (row.usbStarted) QueuePhase.OUTCOME_UNKNOWN else QueuePhase.ERROR,
            failure = "QUEUE_PERSIST_FAILED", outcomeReviewed = false)
        if (active == id) active = null
        approvedOnly = null
        paused = true
    }

    @Synchronized fun markHistoryRetained(id: Long, retained: Boolean) {
        val at = records.indexOfFirst { it.id == id }
        check(at >= 0 && records[at].phase == QueuePhase.COUNTER_CONFIRMED)
        records[at] = records[at].copy(historyRetained = retained)
    }
    @Synchronized fun removeHistory(id: Long) {
        check(records.any { it.id == id && it.phase.terminal })
        records.removeAll { it.id == id }
    }
    @Synchronized fun clearHistory(retain: Set<Long>) {
        records.removeAll { it.phase.terminal && it.id !in retain }
    }
    @Synchronized fun clearTerminal() {
        check(active == null && records.all { it.phase.terminal })
        records.clear(); approvedOnly = null; paused = false
    }
    @Synchronized fun restore(old: List<QueueRecord>, wasPaused: Boolean = false, resumable: Set<Long> = emptySet(),
                              publishedQueued: Set<Long> = emptySet()) {
        check(records.isEmpty() && active == null)
        val bounded = old.takeLast(50)
        require(bounded.map { it.id }.distinct().size == bounded.size)
        bounded.forEach { require(it.id in 1 until Long.MAX_VALUE && it.sheets in 1..2000 && it.confirmed in 0..it.sheets) }
        bounded.forEach { require(it.phase != QueuePhase.COUNTER_CONFIRMED || it.confirmed == it.sheets) }
        bounded.forEach { record ->
            records.add(if (record.phase.terminal || (record.phase == QueuePhase.WAITING_PAPER && record.id in resumable) ||
                (record.phase == QueuePhase.QUEUED && record.ready && record.id in publishedQueued)) record.copy(
                    preparationEtaSeconds = null, totalEtaSeconds = null) else record.copy(
                phase = if (record.usbStarted) QueuePhase.OUTCOME_UNKNOWN else QueuePhase.ERROR,
                failure = "PROCESS_INTERRUPTED", outcomeReviewed = false, preparationEtaSeconds = null, totalEtaSeconds = null))
        }
        if (wasPaused || bounded.any { !it.phase.terminal } || publishedQueued.isNotEmpty() ||
            records.any { (it.phase == QueuePhase.OUTCOME_UNKNOWN && !it.outcomeReviewed) || it.phase == QueuePhase.WAITING_PAPER })
            pauseForPrinter()
    }
}

/** A per-attempt estimate from completed units only; no wall-clock or guessed printer speed. */
internal class QueueEta {
    private var rasterMillis = 0L
    private var rasterCount = 0
    private var printMillis = 0L
    private var printCount = 0
    private var overheadMillis = 0L
    private var overheadCount = 0
    fun batchOverhead(ms: Long) { require(ms >= 0); overheadMillis += ms; overheadCount++ }
    fun raster(ms: Long) { require(ms >= 0); rasterMillis += ms.coerceAtLeast(1); rasterCount++ }
    fun printed(ms: Long) { require(ms >= 0); printMillis += ms.coerceAtLeast(1); printCount++ }
    private fun remaining(ms: Long, count: Int, left: Int): Long? {
        require(left >= 0)
        if (left == 0) return 0
        if (count < 2) return null
        return kotlin.math.ceil(ms.toDouble() / count * left / 1000).toLong().coerceAtLeast(1)
    }
    fun estimate(rasterLeft: Int, sheetsLeft: Int, batchesLeft: Int = 0): Pair<Long?, Long?> {
        require(batchesLeft >= 0)
        val prep = remaining(rasterMillis, rasterCount, rasterLeft)
        val print = remaining(printMillis, printCount, sheetsLeft)
        // Measured admission/validation/release overhead, not a fictional fixed
        // printer speed. Before the first completed batch this component is unknown.
        val overhead = if (overheadCount == 0) 0L
            else kotlin.math.ceil(overheadMillis.toDouble() / overheadCount * batchesLeft / 1000).toLong()
        return prep to if (prep != null && print != null) prep + print + overhead else null
    }
}

/** Local-only display label; never part of report or submission identity. */
internal fun safeDocumentName(name: String?): String? = name?.substringAfterLast('/')?.substringAfterLast('\\')
    ?.filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
    ?.trim()?.take(160)?.takeIf { it.isNotEmpty() }

/** Compare immutable print intent, never a document name or approximate page count. */
internal fun samePrintIntent(digest: String, plan: com.cryonum.captusbprint.core.JobSpecification,
    otherDigest: String?, otherPlan: com.cryonum.captusbprint.core.JobSpecification): Boolean =
    digest == otherDigest && plan == otherPlan

/** Pin a USB device address for this drain attempt; a new address requires explicit recovery. */
internal class QueueConnectionGuard(expected: String? = null, private val epoch: Long = 0L) {
    private var first: String? = expected
    fun observe(key: String, currentEpoch: Long = 0L): String {
        check(epoch == currentEpoch && (first == null || first == key)) { "USB_DEVICE_CHANGED" }
        first = key
        return key
    }
}

/** All calls are under the runtime monitor. Deletion waits for the last owner. */
internal class QueueFileLeases {
    private val owned = HashSet<Long>()
    private val pending = HashSet<Long>()
    fun acquire(id: Long) { check(owned.add(id)) }
    fun held(id: Long) = id in owned
    fun ids(): Set<Long> = owned.toSet()
    fun requestDelete(id: Long): Boolean {
        if (id !in owned) return true
        pending.add(id)
        return false
    }
    fun release(id: Long): Boolean {
        check(owned.remove(id))
        return pending.remove(id)
    }
}

/** Count reservations as occupied queue slots until their held record is published. */
internal fun hasQueueAdmission(live: Int, pending: Int, limit: Int = 4): Boolean {
    require(live >= 0 && pending >= 0 && limit > 0)
    return live.toLong() + pending < limit
}

/** Best-effort filename-shaped URI hint; never a provider call, format decision,
 * raw URI, or opaque document ID. A missing hint uses the normal format/job label. */
internal fun documentNameHint(segment: String?): String? {
    val name = safeDocumentName(segment?.substringAfterLast(':')) ?: return null
    if (name.substringBeforeLast('.', "").isBlank()) return null
    return name.takeIf {
        it.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in
            setOf("pdf", "jpg", "jpeg", "png", "doc", "docx", "xls", "xlsx")
    }
}

/** Unknown job directories are not disposable when the durable index was lost. */
internal fun shouldPreserveUnknownSpool(historyLost: Boolean, directory: Boolean): Boolean = historyLost && directory

/** Conservative range; the compressed size cannot be known before rendering. */
internal data class QueueStorageEstimate(val sourceBytes: Long, val batchPages: Int, val availableBytes: Long) {
    init { require(sourceBytes in 0..256L*1024*1024 && batchPages in 0..16 && availableBytes >= 0) }
    val minimumBytes: Long get() = sourceBytes + batchPages * (12L + 110L * 5L)
    val maximumBytes: Long get() = sourceBytes + batchPages * (12L * 1024 * 1024 + 452)
    val fitsMinimum: Boolean get() = availableBytes >= minimumBytes
    val fitsMaximum: Boolean get() = availableBytes >= maximumBytes
}

/** Search local display labels and identifiers only; never inspect document bytes. */
internal enum class QueueFilter { ALL, LIVE, COMPLETED, FAILED }
internal fun filterQueue(records: List<QueueRecord>, filter: QueueFilter, query: String): List<QueueRecord> {
    val term = query.trim().take(160)
    return records.filter { row ->
        val matches = when (filter) {
            QueueFilter.ALL -> true
            QueueFilter.LIVE -> !row.phase.terminal
            QueueFilter.COMPLETED -> row.phase == QueuePhase.COUNTER_CONFIRMED
            QueueFilter.FAILED -> row.phase.terminal && row.phase != QueuePhase.COUNTER_CONFIRMED
        }
        matches && (term.isEmpty() || row.id.toString().contains(term) || row.format.contains(term, true) ||
            row.documentName?.contains(term, true) == true || row.failure?.contains(term, true) == true ||
            row.phase.name.contains(term,true) || row.recoveredFromId?.toString()?.contains(term) == true ||
            row.reprintOfId?.toString()?.contains(term) == true)
    }
}

/** Evidence from retained queue history, not the printer's lifetime meter. */
internal data class QueueHistoryStatistics(val jobs: Int, val completed: Int, val failed: Int,
    val cancelled: Int, val uncertain: Int, val confirmedSides: Long, val live: Int,
    val systemJobs: Int, val systemConfirmedSides: Long, val reprintJobs: Int,
    val uncertainConfirmedSides: Long) {
    companion object {
        fun from(rows: List<QueueRecord>) = QueueHistoryStatistics(rows.size,
            rows.count { it.phase == QueuePhase.COUNTER_CONFIRMED },
            rows.count { it.phase == QueuePhase.ERROR },
            rows.count { it.phase == QueuePhase.CANCELLED },
            rows.count { it.phase == QueuePhase.OUTCOME_UNKNOWN },
            rows.sumOf { it.confirmed.toLong() },
            rows.count { !it.phase.terminal },
            rows.count { it.isSystemPrint },
            rows.filter { it.isSystemPrint }.sumOf { it.confirmed.toLong() },
            rows.count { it.reprintOfId != null },
            rows.filter { it.phase == QueuePhase.OUTCOME_UNKNOWN }.sumOf { it.confirmed.toLong() })
    }
}

internal fun isCompletionEvent(row: QueueRecord): Boolean =
    row.phase == QueuePhase.COUNTER_CONFIRMED && row.confirmed == row.sheets

internal enum class PaperEvent { WAITING, UNCERTAIN }
internal fun paperEvent(row: QueueRecord, observed: Boolean): PaperEvent? = when {
    row.phase == QueuePhase.WAITING_PAPER -> PaperEvent.WAITING
    row.phase == QueuePhase.OUTCOME_UNKNOWN && (observed || row.failure in setOf("PAPER_OUT","PAPER_BOUNDARY_UNKNOWN")) -> PaperEvent.UNCERTAIN
    else -> null
}

/** The notification is an inspection entry point, not permission to replay. */
internal fun canOfferPauseNotification(rows: List<QueueRecord>, paused: Boolean): Boolean =
    paused && rows.any { it.phase == QueuePhase.QUEUED && it.ready } &&
        rows.none { !it.phase.terminal && it.phase != QueuePhase.QUEUED }


/** Metadata is only an expected value. Compare the private source against it
 * on a worker before allowing retention or starting a new USB session. */
internal fun retainedSourceDigest(id: Long, schema: Int, storedId: Long,
                                  bytes: Long, storedBytes: Long, digest: String): String {
    check(schema == 1 && storedId == id && bytes > 0 && bytes == storedBytes &&
        digest.matches(Regex("[0-9A-F]{64}"))) { "RESUME_SOURCE_INVALID" }
    return digest
}

/** No side effects have started in the current segment. A prior batch may be complete. */
internal const val PAPER_PREFLIGHT = "PAPER_OUT_PREFLIGHT"

/** Captured once, before the async service hand-off. Late cancellation must win. */
internal data class RecoveryTicket(val id: Long, val generation: Long, val lastPrinted: Int = 0) {
    fun checkCurrent(parent: Long, current: Long) {
        if (parent != id || generation != current) throw java.util.concurrent.CancellationException()
    }
}


/** Never let a failed durable intent escape as a still-active service request. */
internal fun persistMaintenanceIntent(write: () -> Unit, rollback: () -> Unit) {
    try {
        write()
    } catch (error: Throwable) {
        rollback()
        throw IllegalStateException("QUEUE_PERSIST_FAILED", error)
    }
}

internal fun QueuePhase.isActivePrint(): Boolean = when (this) {
    QueuePhase.PREPARING, QueuePhase.WAITING_PRINTER, QueuePhase.TRANSMITTING, QueuePhase.WAITING_CONFIRMATION -> true
    else -> false
}

/** The row buttons capture only id while printing; transitions that change
 * available controls or ownership always rebuild the affected screen state. */
internal fun progressOnly(before: QueueRecord, after: QueueRecord): Boolean =
    before.phase.isActivePrint() && after.phase.isActivePrint() &&
        before.id == after.id && before.cancelRequested == after.cancelRequested &&
        before.sheets == after.sheets && before.format == after.format &&
        before.manualDuplex == after.manualDuplex && before.documentName == after.documentName
