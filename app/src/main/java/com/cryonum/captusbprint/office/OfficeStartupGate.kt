package com.cryonum.captusbprint.office

/**
 * No current owner may open an Office snapshot or create a preview directory
 * before admission. A failed startup check is retryable. Once admitted, the
 * roots may contain live previews and must never be swept again in this process.
 */
internal class OfficeStartupGate {
    @Volatile var ready = false
        private set

    @Synchronized
    fun check(workerRunning: () -> Boolean?, cleanup: () -> Boolean): OfficeFailure? {
        if (ready) return null
        when (workerRunning()) {
            null -> return OfficeFailure.STARTUP_UNKNOWN
            true -> return OfficeFailure.STARTUP_WORKER_ACTIVE
            false -> Unit
        }
        if (!cleanup()) return OfficeFailure.STARTUP_CLEANUP_FAILED
        ready = true
        return null
    }
}
