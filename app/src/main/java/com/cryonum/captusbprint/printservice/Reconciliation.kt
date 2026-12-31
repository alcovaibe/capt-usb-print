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
    val changed = try { transition() } catch (_: RuntimeException) { false }
    if (changed) return StatusSync.DONE
    return when (read()) {
        target -> StatusSync.DONE
        FrameworkState.ACTIVE -> if (attempt < 3) StatusSync.RETRY else StatusSync.EXHAUSTED
        else -> StatusSync.CONFLICT
    }
}

internal const val QUEUE_TAG = "capt-queue:"

/** A malformed or unrelated tag must never authorize cancellation of a local job. */
internal fun taggedSystemRecord(tag: String?, records: List<QueueRecord>): QueueRecord? {
    if (tag == null || !tag.startsWith(QUEUE_TAG)) return null
    val id = tag.substring(QUEUE_TAG.length).toLongOrNull() ?: return null
    if (id <= 0L || tag != QUEUE_TAG + id) return null
    return records.singleOrNull { it.id == id && it.isSystemPrint }
}

/** Capture once, including while permission, queue capacity or maintenance is pending. */
internal class SystemUsbSelection(val epoch: Long, private val key: String?) {
    fun matches(currentEpoch: Long, currentKey: String?) =
        epoch == currentEpoch && key == currentKey
}

/** Limit consecutive unsuccessful attempts for one non-terminal framework state. */
internal class StatusAttempts {
    private var failures = 0

    val exhausted get() = failures >= 3

    fun tryChange(alreadyApplied: () -> Boolean, transition: () -> Boolean): StatusSync {
        val applied = try {
            if (alreadyApplied()) true
            else if (exhausted) return StatusSync.EXHAUSTED
            else {
                val changed = try { transition() } catch (_: RuntimeException) { false }
                changed || alreadyApplied()
            }
        } catch (_: RuntimeException) {
            // A failed state read cannot authorize intake or an unbounded retry.
            false
        }
        if (applied) {
            failures = 0
            return StatusSync.DONE
        }
        if (!exhausted) failures++
        return if (exhausted) StatusSync.EXHAUSTED else StatusSync.RETRY
    }
}

/** Only the handle registered for this binding can publish an asynchronously imported PDF. */
internal fun <T : Any> acceptsIntakeCallback(connected: Boolean, current: T?, submitted: T) =
    connected && current === submitted
