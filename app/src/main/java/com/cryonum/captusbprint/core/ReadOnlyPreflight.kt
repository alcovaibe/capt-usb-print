package com.cryonum.captusbprint.core

/**
 * Admission before rasterization. Only bounded read-only status exchanges are allowed.
 * Retain malformed status frames before the parser can reject them.
 */
internal object ReadOnlyPreflight {
    fun checkPrinter(trace: CaptProtocolTrace, query: (Int) -> ByteArray,
                     guard: () -> Unit, now: () -> Long, pause: (Long) -> Unit) {
        CaptDocumentPreflight.awaitReady(query = { command ->
            check(command == CaptJobProtocol.GET_EXTENDED_STATUS || command == CaptJobProtocol.GET_INPUT_STATUS)
            query(command).also { trace.rawReply(command, it) }
        }, guard = guard, now = now, pause = pause, note = {
            trace.event("PREFLIGHT_STATUS", mapOf("detail" to it.take(512)))
        })
        trace.event("PREFLIGHT_READY")
    }
}
