package com.cryonum.captusbprint.queue

import com.cryonum.captusbprint.core.JobSpecification
import java.io.File
import java.util.concurrent.TimeUnit

internal fun sameResumeSelection(waiting: List<QueueRecord>, expected: Set<Long>,
                                system: Set<*>, expectedSystem: Set<*>, turn: Long?): Boolean =
    waiting.map { it.id } == expected.toList() && system == expectedSystem &&
        waiting.filter { it.duplexAwaitingTurn }.map { it.id } == listOfNotNull(turn)

/** Side numbers refer to the current job. Source groups/copies refer to the original plan. */
internal data class PlannedSide(val pages: List<Int>, val copy: Int, val frontPage: Int?)

internal fun JobSpecification.isBackPass(index: Int): Boolean =
    manualDuplex && index in outputPageOrder.indices && outputOffset + index >= pageIndices.size / 2

internal fun JobSpecification.plannedSide(index: Int): PlannedSide {
    val page = outputPageOrder[index]
    val front = if (isBackPass(index))
        pageIndices[2 * (pageIndices.lastIndex - outputOffset - index)] + 1 else null
    return PlannedSide(sourceGroup(page).map { it + 1 }, copyForSheet(index), front)
}

/** History cannot silently override the persisted pass or move a resume boundary. */
internal fun JobSpecification.checkResumePlan(row: QueueRecord) {
    check(outputPageOrder.size == row.sheets && manualDuplex == row.manualDuplex &&
        (!row.duplexAwaitingTurn || row.phase.terminal || isBackPass(row.confirmed))) {
        "RESUME_SOURCE_INVALID"
    }
}

internal fun JobSpecification.checkRasterKeys(keys: Set<Int>, confirmed: Int, staged: Boolean, limit: Int) {
    val order = outputPageOrder
    check(confirmed in order.indices)
    if (!staged) {
        check(!manualDuplex && keys == order.toSet()) { "RESUME_SOURCE_INVALID" }
        return
    }
    val base = maxOf(confirmed - confirmed % limit, paperTurnAt?.takeIf { it <= confirmed } ?: 0)
    val batch = com.cryonum.captusbprint.core.DocumentContinuation.segment(this, base, true, limit)
    val remaining = com.cryonum.captusbprint.core.DocumentContinuation.segment(this, confirmed, true, limit)
    check(batch.containsAll(keys) && keys.containsAll(remaining)) { "RESUME_SOURCE_INVALID" }
}

/** Diagnostics have no authority over the durable queue or the printer. */
internal inline fun diagnosticCopy(onFailure: () -> Unit, write: () -> Unit) {
    try { write() } catch (_: Exception) { onFailure() }
}

/** Preserve the published manifest and its AtomicFile backup across an interrupted replacement. */
internal fun retainSourceFiles(directory: File, publish: () -> Unit) {
    publish()
    check(File(directory, "manual-recovery.json").isFile) { "RESUME_SOURCE_MISSING" }
    directory.listFiles()?.filter { it.name !in setOf("source.bin", "manual-recovery.json",
        "manual-recovery.json.bak") }?.forEach {
        check(it.deleteRecursively()) { "QUEUE_SPOOL_DELETE_FAILED" }
    }
}

/** A deadline bounds the serial worker's wait. Only actual writer termination releases ownership. */
internal fun waitForWriter(thread: Thread, timeoutMillis: Long,
                           cancelMillis: Long = 2_000, stopping: () -> Boolean = { false },
                           onStop: () -> Unit = {}): Boolean {
    require(timeoutMillis > 0 && cancelMillis > 0)
    var start = System.nanoTime()
    var duration = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    var stopSent = false
    while (thread.isAlive) {
        if (!stopSent && stopping()) {
            // A cancellation can arrive while awaiting promotion. Never extend
            // the original deadline, even when the cancellation budget is larger.
            stopSent = true
            val now = System.nanoTime()
            duration = minOf(duration - (now - start), TimeUnit.MILLISECONDS.toNanos(cancelMillis))
            start = now
            onStop()
        }
        val left = duration - (System.nanoTime() - start)
        if (left <= 0) return false
        try {
            thread.join(TimeUnit.NANOSECONDS.toMillis(left).coerceIn(1, 100))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
    }
    return true
}
