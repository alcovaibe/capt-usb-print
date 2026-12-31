package com.cryonum.captusbprint.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicLong

/** Ephemeral only. A matching USB address is insufficient if an intervening
 * LBP2900 detach/attach was observed. Never persist or export an address. */
internal object UsbAttachmentEpoch {
    private val counter = AtomicLong()
    private val process = java.util.UUID.randomUUID().toString()
    // No persistent device identifier or USB address. Values expire on process death.
    fun session(): String = "$process-${current()}"
    private var registered = false
    private var changed: (() -> Unit)? = null
    fun current(): Long = counter.get()
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED &&
                intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            if (device == null || UsbDeviceProfiles.identify(device.vendorId, device.productId)?.modelName == "Canon LBP2900") {
                counter.incrementAndGet()
                changed?.invoke()
            }
        }
    }

    @Synchronized fun register(context: Context, onChanged: () -> Unit) {
        if (registered) return
        changed = onChanged
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context.applicationContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
    }
}
