package com.cryonum.captusbprint.printservice

import com.cryonum.captusbprint.queue.QueuePhase
import com.cryonum.captusbprint.queue.QueueRecord

/** Reconciliation observes persisted facts. A terminal success is never an error or a retry. */
internal fun reconciliationError(record: QueueRecord?, canReattach: Boolean): String? =
    when (record?.phase) {
        null -> "INTAKE_INTERRUPTED"
        QueuePhase.COUNTER_CONFIRMED, QueuePhase.CANCELLED -> null
        QueuePhase.OUTCOME_UNKNOWN -> record.failure ?: "OUTCOME_UNKNOWN"
        QueuePhase.ERROR -> record.failure ?: "PRINTER_ERROR"
        else -> if (canReattach) record.failure else "SERVICE_INTERRUPTED"
    }

internal enum class FrameworkState { ACTIVE, COMPLETED, CANCELLED, FAILED }
internal enum class StatusSync { DONE, CONFLICT, RETRY, EXHAUSTED }

/** Only Android state may be synchronized. No document descriptor or queue worker is accessible here. */
internal fun synchronizeTerminal(target: FrameworkState, attempt: Int,
                                 read: () -> FrameworkState, transition: () -> Boolean): StatusSync {
    require(target != FrameworkState.ACTIVE && attempt in 1..3)
    val before = read()
    if (before == target) return StatusSync.DONE
    if (before != FrameworkState.ACTIVE) return StatusSync.CONFLICT
    if (transition()) return StatusSync.DONE
    return when (read()) {
        target -> StatusSync.DONE
        FrameworkState.ACTIVE -> if (attempt < 3) StatusSync.RETRY else StatusSync.EXHAUSTED
        else -> StatusSync.CONFLICT
    }
}
