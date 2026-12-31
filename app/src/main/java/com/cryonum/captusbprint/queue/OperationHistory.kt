package com.cryonum.captusbprint.queue

/** Metadata is diagnostic evidence only. A matching session is never a USB permission. */
internal data class OperationHistory(val at: Long, val revision: String, val version: String,
                                     val attachment: String?, val code: Int? = null) {
    fun relation(now: Long, incident: Long?, revisionNow: String, versionNow: String,
                 attachmentNow: String, codeNow: Int? = null): List<String> = buildList {
        if (at <= 0 || at > now) add("TIME_UNKNOWN")
        else if (incident != null && at < incident) add("BEFORE_INCIDENT")
        if (revision.isBlank() || version.isBlank()) add("BUILD_UNKNOWN")
        else if (revision != revisionNow || version != versionNow ||
            (code != null && codeNow != null && code != codeNow)) add("OTHER_BUILD")
        if (attachment.isNullOrBlank()) add("CONNECTION_UNKNOWN")
        else if (attachment != attachmentNow) add("OTHER_CONNECTION")
    }
}

/** A missing or stale optional copy must not outrank a confirmed queue checkpoint. */
internal fun lastUsbCheckpoint(records: List<QueueRecord>, now: Long) =
    records.asSequence().filter { it.usbStarted && it.phase.terminal && (it.completedAtMillis ?: 0L) in 1..now }
        .maxByOrNull { requireNotNull(it.completedAtMillis) }
