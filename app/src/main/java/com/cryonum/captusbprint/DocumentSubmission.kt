package com.cryonum.captusbprint

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.widget.TextView
import com.cryonum.captusbprint.printservice.CanonUsbAvailability
import com.cryonum.captusbprint.queue.PrintQueueActivity
import com.cryonum.captusbprint.queue.PrintQueueRuntime

/** Common foreground admission. Do not retain source names, URIs or USB paths in reports. */
internal class DocumentSubmission(private val activity: Activity, origin: String) {
    val id = PrintAttempts.begin(activity, origin)
    fun event(stage: String, code: String? = null, job: Long? = null) =
        PrintAttempts.record(activity, id, stage, code, jobId = job)

    fun reject(status: TextView, code: String, resource: Int) {
        event("REJECTED", code)
        status.setText(resource)
    }

    fun cancel() = event("CANCELLED", "USER_CANCELLED")

    /** One device-list snapshot. Verify the same device again after a confirmation dialog. */
    fun printer(status: TextView, expected: String? = null): UsbDevice? {
        try {
            val devices = CanonUsbAvailability.devices(activity)
            val manager = activity.getSystemService(Context.USB_SERVICE) as UsbManager
            when {
                devices.isEmpty() -> reject(status, "PRINTER_DISCONNECTED", R.string.system_usb_missing)
                devices.size != 1 -> reject(status, "PRINTER_MULTIPLE", R.string.system_usb_multiple)
                expected != null && devices.single().deviceName != expected ->
                    reject(status, "USB_DEVICE_CHANGED", R.string.document_usb_changed)
                !manager.hasPermission(devices.single()) ->
                    reject(status, "USB_PERMISSION", R.string.system_usb_permission)
                else -> return devices.single()
            }
        } catch (_: RuntimeException) {
            reject(status, "USB_QUERY_FAILED", R.string.document_no_printer)
        }
        return null
    }

    fun queueAvailable(status: TextView): Boolean {
        if (!PrintQueueRuntime.isPaused()) return true
        val (code, resource) = when (PrintQueueRuntime.maintenanceState()) {
            "REQUIRED" -> "PRINTER_CLEAR_REQUIRED" to R.string.queue_clear_required
            "TEST_BUSY" -> "USB_BUSY" to R.string.queue_clear_busy
            "BUSY" -> "MAINTENANCE_BUSY" to R.string.queue_clear_busy
            "PAPER_NOT_READY" -> "PAPER_NOT_READY" to R.string.queue_paper_not_ready
            "TRANSPORT_INVALID" -> "CAPT_TRANSPORT_INVALID" to R.string.queue_transport_recovery
            "MANUAL_RECOVERY_FAILED" -> "MANUAL_RECOVERY_FAILED" to R.string.queue_manual_recovery_failed
            else -> "QUEUE_PAUSED" to R.string.queue_paused
        }
        reject(status, code, resource)
        AlertDialog.Builder(activity).setMessage(resource)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.queue_title) { _, _ ->
                activity.startActivity(Intent(activity, PrintQueueActivity::class.java))
            }.show()
        return false
    }

    fun discard(jobs: List<Long>) {
        jobs.forEach { job ->
            runCatching { PrintQueueRuntime.cancel(job) }.onFailure {
                event("CANCEL_FAILED", "QUEUE_CANCEL_FAILED", job)
            }
        }
    }
}
