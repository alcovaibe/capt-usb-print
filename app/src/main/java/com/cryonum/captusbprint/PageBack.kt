package com.cryonum.captusbprint

import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback

/** Only consume Back while a subpage is visible. AndroidX handles both keys and gestures. */
internal class PageBack(owner: ComponentActivity, pop: () -> Unit) {
    private val callback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = pop()
    }

    init {
        owner.onBackPressedDispatcher.addCallback(owner, callback)
    }

    fun active(show: Boolean) {
        callback.isEnabled = show
    }
}
