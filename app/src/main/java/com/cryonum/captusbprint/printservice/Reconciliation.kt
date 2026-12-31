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
