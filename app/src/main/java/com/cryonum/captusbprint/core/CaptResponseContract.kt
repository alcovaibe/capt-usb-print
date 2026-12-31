package com.cryonum.captusbprint.core

/** A well-formed negative Reserve response. A lost or malformed reply cannot prove rejection. */
class CaptReserveRejected(val resultByte: Int) :
    IllegalArgumentException("ReserveUnit signaled an error; no automatic recovery")

/**
 * One contract per USB session. It owns protocol decisions even with no event recorder.
 * Status payloads remain the responsibility of the command-specific parsers.
 */
class CaptResponseContract(private val trace: CaptProtocolTrace? = null) {
    var reservedJobId: Int? = null
        private set
    var endAcknowledged = false
        private set
    var abortAcknowledged = false
        private set
    var releaseAcknowledged = false
        private set

    fun accept(command: Int, raw: ByteArray, request: ByteArray = byteArrayOf()): ByteArray {
        trace?.rawReply(command, raw, request)
        try {
            when (command) {
                CaptJobProtocol.RESERVE_UNIT -> {
                    val id = CaptJobProtocol.parseReservedJob(raw)
                    reservedJobId = id
                    endAcknowledged = false
                    abortAcknowledged = false
                    releaseAcknowledged = false
                    trace?.event("RESERVATION_CONFIRMED", mapOf("jobId" to id))
                }
                CaptJobProtocol.SET_POWER_DOWN -> {
                    val body = CaptFrame.parseReply(command, raw)
                    require(body.size == 2) { "Invalid SetPowerDown response length" }
                    trace?.powerDownReply((body[0].toInt() and 255) or ((body[1].toInt() and 255) shl 8))
                }
                else -> {
                    CaptCommandAcks.requireAccepted(command, raw)
                    if (command == CaptJobProtocol.SET_JOB_INFO2 && request.size > 16) {
                        when (request[16].toInt() and 255) {
                            CaptJobProtocol.END_FLAG -> endAcknowledged = true
                            CaptJobProtocol.ABORT_FLAG -> abortAcknowledged = true
                        }
                    }
                    if (command == CaptJobProtocol.RELEASE_UNIT) releaseAcknowledged = true
                }
            }
        } catch (failure: CaptCommandAckFailure) {
            trace?.rejected(command, failure.resultByte)
            throw failure
        } catch (failure: CaptReserveRejected) {
            trace?.rejected(command, failure.resultByte)
            throw failure
        }
        if (command == CaptJobProtocol.RESERVE_UNIT || command == CaptJobProtocol.SET_JOB_INFO2 ||
            command == CaptJobProtocol.RELEASE_UNIT) trace?.observeLifecycle(this)
        return raw
    }
}
