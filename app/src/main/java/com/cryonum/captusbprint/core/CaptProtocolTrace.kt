package com.cryonum.captusbprint.core

import java.util.ArrayDeque
import java.util.UUID

/** Private, bounded wire evidence. Never passed to UI progress or Logcat.
 * Keeps the beginning AND tail so polling cannot erase setup or a final failure.
 * Callers provide only protocol metadata: never document, raster, serial or USB path.
 */
class CaptProtocolTrace(
    var phase: () -> String = { "OPENING" },
    private val recordEvents: Boolean = true,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    companion object {
        const val HEAD_EVENTS = 24
        const val TAIL_EVENTS = 56
        const val MILESTONES = 16
        const val MAX_RAW_BYTES = 1024
        private val failureEvents = setOf("COMMAND_REJECTED", "READ_FAILED", "WRITE_FAILED", "PAPER_OUT_OBSERVED",
            "STATUS_CONFLICT", "PRINT_STOPPED", "CLEAR_FAILED", "CLEANUP_FAILED")
        private val failureFields = setOf("command", "resultByte", "reason", "failureCode", "failureClass",
            "primaryFailureCode", "primaryStage", "confirmedPages", "acceptedBytes", "uncertainBytes")
        fun hex(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            val digits = "0123456789ABCDEF"
            val text = CharArray(bytes.size * 3 - 1)
            bytes.forEachIndexed { index, value ->
                val byte = value.toInt() and 255
                text[index * 3] = digits[byte ushr 4]
                text[index * 3 + 1] = digits[byte and 15]
                if (index < bytes.lastIndex) text[index * 3 + 2] = ' '
            }
            return String(text)
        }
    }
    private val id = UUID.randomUUID().toString()
    private val head = ArrayList<Map<String, Any?>>()
    private val tail = ArrayDeque<Map<String, Any?>>()
    // Give middle-of-job evidence a fixed share of the old 96-event budget.
    // The named entries survive arbitrary amounts of status polling.
    private val markers = linkedMapOf<String, Map<String, Any?>>()
    private val phases = ArrayDeque<Map<String, Any?>>()
    private var lastPhase: String? = null
    private var collapsedPolls = 0L
    private var precedingPoll: Map<String, Any?>? = null
    private var incompleteWrite: Map<String, Any?>? = null
    private var sequence = 0L
    private var exchange = 0L
    private var metadata: Map<String, Any?> = emptyMap()
    private var reservedJob: Int? = null
    private var endAcknowledged = false
    private var releaseAcknowledged = false
    private var abortAcknowledged = false
    private var releaseCommitDeferred = false
    var lifecycle: ((Map<String, Any?>) -> Unit)? = null
    private var confirmedPages: Int? = null
    private var powerDownResponseWord: Int? = null

    fun context(values: Map<String, Any?>) { metadata = values.toMap() }

    private fun mark(key: String, data: Map<String, Any?>) {
        if (!recordEvents) return
        markers[key] = data
        trimPhases()
    }

    private fun trimPhases() {
        while (markers.size + phases.size > MILESTONES && phases.isNotEmpty()) phases.removeFirst()
    }

    private fun stamp(event: String): Map<String, Any?> = mapOf("event" to event, "phase" to phase(),
        "monotonicMs" to now(), "exchange" to exchange, "index" to sequence)

    fun consistent(status: CaptExtendedStatus) {
        if (!recordEvents) return
        mark("lastConsistent", stamp("LAST_CONSISTENT_STATUS") + mapOf(
            "basic" to status.basicStatusByte, "aux" to status.auxiliaryByte,
            "decoding" to status.pageDecoding, "printing" to status.pagePrinting,
            "out" to status.pageOut, "completed" to status.pageCompleted, "received" to status.pageReceived))
    }

    fun writeFailed(command: Int, size: Int, failure: TransferUncertainException) {
        if (incompleteWrite != null) return
        val data = mapOf("phase" to phase(), "command" to command, "frameBytes" to size,
            "acceptedBytes" to failure.acceptedBytes, "uncertainBytes" to size - failure.acceptedBytes,
            "frameBoundaryKnown" to false)
        incompleteWrite = data
        event("WRITE_FAILED", data)
    }

    fun event(name: String, values: Map<String, Any?> = emptyMap()) {
        if (!recordEvents) return
        val item = linkedMapOf<String, Any?>(
            "index" to ++sequence, "exchange" to exchange,
            "monotonicMs" to now(), "phase" to phase(), "event" to name
        ).apply { putAll(values) }
        if (item["phase"] != lastPhase) {
            lastPhase = item["phase"] as String
            phases.addLast(stamp("STAGE_CHANGED"))
            trimPhases()
        }
        when (name) {
            "PAGE_ANNOUNCED" -> {
                if ("firstPage" !in markers) mark("firstPage", item)
                mark("lastPage", item)
            }
            "STATUS_CONFLICT" -> if ("firstConflict" !in markers) mark("firstConflict", item)
            "CLEANUP_STARTED" -> mark("cleanupStart", item)
            "CLEANUP_FAILED", "OWNED_JOB_CLEANED", "CLEAR_VERIFIED", "CLEAR_FAILED" -> mark("cleanupEnd", item)
            "PRINT_STOPPED", "PRINT_CONFIRMED" -> mark("outcome", item)
        }
        if (name in failureEvents && "firstFailure" !in markers) {
            mark("firstFailure", stamp(name) + values.filterKeys { it in failureFields })
        }
        when {
            name == "REPLY" && item["command"] == CaptJobProtocol.GET_EXTENDED_STATUS -> {
                if (collapsePoll(item)) return
                precedingPoll = item
            }
            name == "QUERY" && item["command"] == CaptJobProtocol.GET_EXTENDED_STATUS -> Unit
            name != "USB_TRANSFER" -> precedingPoll = null
        }
        if (head.size < HEAD_EVENTS) head += item
        else {
            if (tail.size == TAIL_EVENTS) tail.removeFirst()
            tail.addLast(item)
        }
    }

    /** Never merge incomplete replies, across phases, or across another command.
     * Each published snapshot owns immutable maps, including the repeat count. */
    private fun collapsePoll(item: Map<String, Any?>): Boolean {
        val previous = precedingPoll ?: return false
        if (previous["phase"] != item["phase"] || previous["rawFrameHex"] != item["rawFrameHex"] ||
            item["rawTruncated"] != false) return false
        val lastExchange = (previous["lastExchange"] ?: previous["exchange"]) as Long
        if (exchange != lastExchange + 1) return false
        if (tail.none { it === previous } && head.none { it === previous }) return false
        // Discard only the now fully framed repeat, preserving the original raw transfer.
        while (tail.peekLast()?.get("exchange") == exchange) tail.removeLast()
        while (head.lastOrNull()?.get("exchange") == exchange) head.removeAt(head.lastIndex)
        val updated = previous + mapOf("repeatCount" to ((previous["repeatCount"] as? Int ?: 0) + 1),
            "lastExchange" to exchange, "lastMonotonicMs" to item["monotonicMs"])
        if (tail.peekLast() === previous) {
            tail.removeLast()
            tail.addLast(updated)
        } else head[head.lastIndex] = updated
        precedingPoll = updated
        collapsedPolls++
        return true
    }

    fun begin(command: Int) {
        exchange++
        event("QUERY", mapOf("command" to command))
    }

    fun beginWrite(command: Int, bytes: Int) {
        exchange++
        event("SEND_FRAME", mapOf("command" to command, "frameBytes" to bytes))
    }

    fun transfer(direction: String, command: Int, offset: Int, requested: Int, actual: Int,
                 bytes: ByteArray? = null) {
        if (!recordEvents) return
        event("USB_TRANSFER", linkedMapOf<String, Any?>(
            "direction" to direction, "command" to command, "offset" to offset,
            "requestedBytes" to requested, "transferReturnCode" to actual
        ).apply {
            // Only control IN frames belong here; OUT video/job strings are never copied.
            if (direction == "IN" && bytes != null) {
                put("rawHex", hex(bytes.take(MAX_RAW_BYTES).toByteArray()))
                put("rawTruncated", bytes.size > MAX_RAW_BYTES)
            }
        })
    }

    /** Record the actual reply BEFORE validation so a rejected ACK remains available. */
    internal fun rawReply(command: Int, raw: ByteArray, payload: ByteArray = byteArrayOf()) {
        if (!recordEvents) return
        event("REPLY", linkedMapOf<String, Any?>("command" to command,
            "rawFrameHex" to hex(raw.take(MAX_RAW_BYTES).toByteArray()),
            "totalBytes" to raw.size, "rawTruncated" to (raw.size > MAX_RAW_BYTES)).apply {
            // Scalar protocol arguments only; never JobInfo strings or OUT payload.
            if (command == CaptJobProtocol.SET_JOB_INFO2 && payload.size >= 20) {
                put("jobFlag", payload[16].toInt() and 255)
                put("jobId", (payload[18].toInt() and 255) or ((payload[19].toInt() and 255) shl 8))
            }
            if ((command == CaptJobProtocol.START_PRINT || command == CaptJobProtocol.RELEASE_UNIT) && payload.size == 2)
                put("pageOrJobId", (payload[0].toInt() and 255) or ((payload[1].toInt() and 255) shl 8))
        })
    }

    internal fun powerDownReply(word: Int) {
        powerDownResponseWord = word
        event("POWER_DOWN_REPLY", mapOf("responseWord" to word, "printAcceptance" to false,
            "requiresExtendedStateCheck" to true))
    }

    internal fun rejected(command: Int, resultByte: Int) {
        event("COMMAND_REJECTED", mapOf("command" to command, "resultByte" to resultByte))
    }

    internal fun observeLifecycle(response: CaptResponseContract) {
        reservedJob = response.reservedJobId
        endAcknowledged = response.endAcknowledged
        abortAcknowledged = response.abortAcknowledged
        releaseAcknowledged = response.releaseAcknowledged
        if (!releaseCommitDeferred || !releaseAcknowledged) lifecycle?.invoke(snapshot())
    }

    // Keep the durable open reservation while the cancellation path verifies
    // delivery. An ACK alone must not admit another job after process death.
    internal fun deferReleaseCommit() { releaseCommitDeferred = true }

    internal fun commitVerifiedRelease() {
        check(releaseCommitDeferred && releaseAcknowledged)
        releaseCommitDeferred = false
        lifecycle?.invoke(snapshot())
    }

    fun pagesConfirmed(pages: Int) {
        confirmedPages = pages
        event("PAGE_COUNTER_CONFIRMED", mapOf("pages" to pages))
    }

    fun snapshot(): Map<String, Any?> = linkedMapOf(
        "schemaVersion" to 1, "sessionId" to id, "context" to metadata,
        "incompleteWrite" to incompleteWrite,
        "lastPhase" to phase(), "reservedJobId" to reservedJob,
        "endAcknowledged" to endAcknowledged, "abortAcknowledged" to abortAcknowledged,
        "releaseAcknowledged" to releaseAcknowledged,
        "printerConfirmedPages" to confirmedPages, "powerDownResponseWord" to powerDownResponseWord,
        "totalEvents" to sequence, "omittedEvents" to (sequence - head.size - tail.size),
        "events" to (head.toList() + tail.toList()), "collapsedPolls" to collapsedPolls,
        "milestones" to (markers.values + phases).distinct().sortedBy { it["index"] as Long },
        "documentDataIncluded" to false, "automaticRecovery" to false
    )
}
