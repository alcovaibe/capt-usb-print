package com.cryonum.captusbprint.queue

import com.cryonum.captusbprint.core.JobSpecification
import java.io.File
import java.util.concurrent.TimeUnit

/** Side numbers refer to the current job. Source groups/copies refer to the original plan. */
internal data class PlannedSide(val pages: List<Int>, val copy: Int, val frontPage: Int?)

internal fun JobSpecification.plannedSide(index: Int): PlannedSide {
    val page = outputPageOrder[index]
    val front = if (manualDuplex && outputOffset + index >= pageIndices.size / 2)
        pageIndices[2 * (pageIndices.lastIndex - outputOffset - index)] + 1 else null
    return PlannedSide(sourceGroup(page).map { it + 1 }, copyForSheet(index), front)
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
internal fun waitForWriter(thread: Thread, timeoutMillis: Long): Boolean {
    require(timeoutMillis > 0)
    val start = System.nanoTime()
    val duration = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    while (thread.isAlive) {
        val left = duration - (System.nanoTime() - start)
        if (left <= 0) return false
        try {
            thread.join(TimeUnit.NANOSECONDS.toMillis(left).coerceAtLeast(1))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
    }
    return true
}
