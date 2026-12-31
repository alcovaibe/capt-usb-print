package com.cryonum.captusbprint.document

/** The UI thread owns completion and attachment. The import worker only reads [cancelled].
 * An interrupted activity must neither reopen a one-shot URI nor consume its successor's result. */
internal class ImportHandoff<T : Any>(private val discard: (T) -> Unit) {
    @Volatile var cancelled = false
        private set
    private var receiver: ((T) -> Unit)? = null
    private var value: T? = null
    private var delivered = false

    fun attach(next: (T) -> Unit) {
        if (cancelled || delivered) return
        receiver = next
        deliver()
    }

    fun detach() { receiver = null }

    fun complete(result: T) {
        if (cancelled || delivered || value != null) {
            discard(result)
            return
        }
        value = result
        deliver()
    }

    fun cancel() {
        cancelled = true
        detach()
        val pending = value
        value = null
        pending?.let(discard)
    }

    private fun deliver() {
        val receive = receiver ?: return
        val pending = value ?: return
        value = null
        detach()
        delivered = true
        receive(pending)
    }
}
