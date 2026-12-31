package com.cryonum.captusbprint.queue

/** Metadata is diagnostic evidence only. A matching session is never a USB permission. */
internal data class OperationHistory(val at: Long, val revision: String, val version: String,
                                     val attachment: String?) {
    fun relation(now: Long, incident: Long?, revisionNow: String, versionNow: String,
                 attachmentNow: String): List<String> = buildList {
        if (at <= 0 || at > now) add("TIME_UNKNOWN")
        else if (incident != null && at < incident) add("BEFORE_INCIDENT")
        if (revision.isBlank() || version.isBlank()) add("BUILD_UNKNOWN")
        else if (revision != revisionNow || version != versionNow) add("OTHER_BUILD")
        if (attachment.isNullOrBlank()) add("CONNECTION_UNKNOWN")
        else if (attachment != attachmentNow) add("OTHER_CONNECTION")
    }
}
