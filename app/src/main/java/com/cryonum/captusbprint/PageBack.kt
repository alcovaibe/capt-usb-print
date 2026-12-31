package com.cryonum.captusbprint

import android.app.Activity
import android.os.Build
import android.window.OnBackInvokedDispatcher

/** Use platform Back for an in-Activity subpage. Leave the root gesture to Android. */
internal class PageBack(private val activity: Activity, private val pop: () -> Unit) {
    private var unregister: (() -> Unit)? = null
    var enabled = false
        private set
    fun active(show: Boolean) {
        if (show == enabled) return
        enabled = show
        if (Build.VERSION.SDK_INT >= 33) {
            if (show) {
                val dispatcher = activity.onBackInvokedDispatcher
                val callback = android.window.OnBackInvokedCallback { pop() }
                dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                unregister = { dispatcher.unregisterOnBackInvokedCallback(callback) }
            } else {
                unregister?.invoke()
                unregister = null
            }
        }
    }
}
