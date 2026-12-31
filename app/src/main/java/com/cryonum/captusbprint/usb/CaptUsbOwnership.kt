package com.cryonum.captusbprint.usb

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-local, fail-fast owner of the Canon USB interface. All direct CAPT
 * sessions, read-only probes and claim diagnostics must take this lease.
 * Never queue behind a possibly uncertain print or silently replay a job.
 *
 * This protects in-process entry points only. It is NOT an OS-wide USB lock;
 * the Android non-forced claim and exact profile validation remain required.
 */
internal object CaptUsbOwnership {
    private var occupied = false
    private var queueSession: String? = null
    private var auxiliary = false
    private var test = false

    @Synchronized fun isAuxiliary() = auxiliary
    @Synchronized fun isTest() = test
    @Synchronized fun ownsDocument(session: String): Boolean =
        session.isNotBlank() && occupied && queueSession == session

    @Synchronized fun isOccupied() = occupied

    @Synchronized
    fun acquire(documentSession: String? = null, auxiliaryProbe: Boolean = false, testPage: Boolean = false,
                onClose: (() -> Unit)? = null): Lease {
        check(!occupied) { "Canon USB interface is in use by another operation" }
        occupied = true
        queueSession = documentSession
        auxiliary = auxiliaryProbe || testPage
        test = testPage
        return Lease(onClose)
    }

    fun <T> withExclusive(action: () -> T): T = acquire().use { action() }

    class Lease internal constructor(private val onClose: (() -> Unit)?) : AutoCloseable {
        private val released = AtomicBoolean(false)

        override fun close() {
            if (released.compareAndSet(false, true)) {
                synchronized(CaptUsbOwnership) {
                    check(occupied) { "USB ownership was already released" }
                    occupied = false
                    queueSession = null
                    auxiliary = false
                    test = false
                }
                onClose?.invoke()
            }
        }
    }
}
