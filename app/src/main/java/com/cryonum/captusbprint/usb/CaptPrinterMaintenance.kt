package com.cryonum.captusbprint.usb

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.SystemClock
import android.util.AtomicFile
import com.cryonum.captusbprint.BuildConfig
import com.cryonum.captusbprint.core.*
import java.io.File

/** One explicit user action. No USB reset, guessed JobID, raster or print-job replay. */
internal object CaptPrinterMaintenance {
    data class Result(val cleared: Boolean, val paperReady: Boolean, val failure: String?,
                      val verification: String? = null, val reportWarning: Boolean = false)
    fun file(context: Context) = File(context.noBackupFilesDir, "capt-printer-maintenance.json")
    fun deviceKey(context: Context): String {
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val devices = usb.deviceList.values.filter {
            UsbDeviceProfiles.identify(it.vendorId, it.productId)?.modelName == "Canon LBP2900"
        }
        val device = UsbDeviceProfiles.requireSingle(devices, null) { it.deviceName }
        check(usb.hasPermission(device)) { "USB_PERMISSION" }
        return device.deviceName
    }
    /** Read-only CAPT admission BEFORE rasterization. No reservation, clear, online,
     * job-start or page commands. The actual engine repeats its own preflight. */
    fun checkReady(context: Context, key: String, capture: (Map<String, Any?>) -> Unit,
                   cancelled: () -> Boolean) {
        check(!CaptPrinterStateStore.requiresClear(context)) { "PRINTER_CLEAR_REQUIRED" }
        check(!CaptUsbOwnership.isOccupied()) { "USB_BUSY" }
        val started = SystemClock.elapsedRealtime()
        val trace = CaptProtocolTrace(phase = { "CAPT_READ_ONLY_PREFLIGHT" }, now = { SystemClock.elapsedRealtime() })
        try {
            CaptUsbSession.open(context, key, { Thread.currentThread().isInterrupted },
                trace, "QUEUE_PREPARATION_PREFLIGHT").use { usb ->
                ReadOnlyPreflight.checkPrinter(trace, { usb.query(it) }, guard = {
                    if (cancelled() || Thread.currentThread().isInterrupted)
                        throw java.util.concurrent.CancellationException()
                }, now = { SystemClock.elapsedRealtime() }, pause = { Thread.sleep(it) })
            }
        } catch (error: CaptPaperOut) {
            throw IllegalStateException("PAPER_OUT", error)
        } catch (error: CaptPreflightFailure) {
            throw IllegalStateException(error.code, error)
        } catch (error: TransferUncertainException) {
            runCatching { CaptPrinterStateStore.requireClear(context, "CAPT_WRITE_UNCERTAIN") }
            throw IllegalStateException("CAPT_WRITE_UNCERTAIN", error)
        } catch (error: CaptReplyReadFailure) {
            throw IllegalStateException("CAPT_TRANSPORT_INVALID", error)
        } catch (error: CaptCommandAckFailure) {
            throw IllegalStateException("CAPT_COMMAND_REJECTED", error)
        } catch (error: IllegalStateException) {
            val code = when {
                error.message?.contains("in use") == true -> "USB_BUSY"
                error.message?.contains("not connected") == true -> "PRINTER_DISCONNECTED"
                error.message?.contains("not granted") == true -> "USB_PERMISSION"
                else -> error.message?.takeIf { it.matches(Regex("[A-Z_]{1,64}")) } ?: "PRINTER_STATUS"
            }
            if (error is java.util.concurrent.CancellationException) throw error
            throw IllegalStateException(code, error)
        } finally {
            // Save both success and failure after releasing the read-only USB lease.
            // No print operation is inferred from this exchange.
            capture(trace.snapshot() + ("elapsedMillis" to SystemClock.elapsedRealtime() - started))
        }
    }

    fun run(context: Context, selectedDevice: () -> String = { deviceKey(context) }): Result =
        maintain(context, selectedDevice, verifyOnly = false)

    fun verify(context: Context, selectedDevice: () -> String = { deviceKey(context) }): Result =
        maintain(context, selectedDevice, verifyOnly = true)

    private fun maintain(context: Context, selectedDevice: () -> String, verifyOnly: Boolean): Result {
        val action = if (verifyOnly) "VERIFY_READY" else "GLOBAL_CLEAR"
        val trace = CaptProtocolTrace(phase = { action }, now = { SystemClock.elapsedRealtime() })
        trace.event("CLEANUP_STARTED", mapOf("action" to action))
        // Do not persist a successful clear merely because a probe released its ID.
        // The final fresh status must also pass, including after a process crash.
        trace.lifecycle = { if (it["releaseAcknowledged"] != true) CaptPrinterStateStore.record(context, it) }
        var result = Result(false, false, "CLEAR_NOT_CONFIRMED")
        try {
            CaptPrinterStateStore.requireClear(context, "CLEAR_IN_PROGRESS")
            // A cancelled test may be finishing its aligned exchange on the Activity worker.
            val deadline = SystemClock.elapsedRealtime() + 12_000
            while (CaptUsbOwnership.isOccupied() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
            val attachment = UsbAttachmentEpoch.session()
            val device = selectedDevice()
            CaptUsbSession.open(context, device,
                { Thread.currentThread().isInterrupted }, trace, "EXPLICIT_PRINTER_CLEAR").use { usb ->
                val cleared = CaptPrinterRecovery.clearAndVerify(query = { command, payload ->
                    if (command == CaptJobProtocol.RESERVE_UNIT)
                        check(selectedDevice() == device) { "USB_DEVICE_CHANGED" }
                    check(attachment == UsbAttachmentEpoch.session()) { "USB_DEVICE_CHANGED" }
                    usb.query(command, payload)
                }, now = { SystemClock.elapsedRealtime() }, pause = { Thread.sleep(it) },
                    verifyOnly = verifyOnly, responses = CaptResponseContract(trace))
                if (!cleared.paperReady) throw CaptRecoveryFailure("PAPER_NOT_READY")
                check(selectedDevice() == device && attachment == UsbAttachmentEpoch.session()) { "USB_DEVICE_CHANGED" }
                CaptPrinterStateStore.cleared(context, cleared.paperReady)
                result = Result(true, cleared.paperReady, null, cleared.verification)
                trace.event("CLEAR_VERIFIED", mapOf("verification" to cleared.verification))
            }
        } catch (error: Throwable) {
            val code = when (error) {
                is CaptRecoveryFailure -> error.code
                is CaptCommandAckFailure -> "CAPT_COMMAND_REJECTED"
                is CaptReserveRejected -> "CAPT_RESERVE_REJECTED"
                is TransferUncertainException -> "CAPT_WRITE_UNCERTAIN"
                is CaptReplyReadFailure -> "CAPT_TRANSPORT_INVALID"
                is InterruptedException -> "MAINTENANCE_INTERRUPTED"
                else -> error.message?.takeIf { it.matches(Regex("[A-Z_]{1,64}")) }
                    ?: if (error is IllegalArgumentException) "CAPT_STATUS_INVALID" else "CLEAR_NOT_CONFIRMED"
            }
            if (error is CaptRecoveryFailure) trace.event("STATUS_CONFLICT", mapOf("failureCode" to code))
            val fields = mutableMapOf<String, Any?>("failureClass" to code)
            if (error is CaptReplyReadFailure) {
                fields["transportRecovery"] = "POWER_CYCLE_RECONNECT_AND_EXPLICIT_CLEAR"
            }
            if (error is CaptCommandAckFailure) {
                fields["command"] = error.command
                fields["resultByte"] = error.resultByte
            }
            if (error is CaptReserveRejected) {
                fields["command"] = CaptJobProtocol.RESERVE_UNIT
                fields["resultByte"] = error.resultByte
            }
            trace.event("CLEAR_FAILED", fields)
            val storedState = if (error is CaptCommandAckFailure && !verifyOnly)
                "CLEAR_COMMAND_REJECTED" else code
            runCatching { CaptPrinterStateStore.requireClear(context, storedState) }
            result = Result(false, false, code)
        }
        return withDiagnosticCopy(result) {
            val diagnostics = trace.snapshot()
            val wire = diagnostics["context"] as? Map<*, *>
            val bytes = DiagnosticJson.stringify(mapOf("schemaVersion" to 2, "action" to action,
                "attemptId" to diagnostics["sessionId"], "appVersion" to BuildConfig.VERSION_NAME,
                "sourceRevision" to BuildConfig.SOURCE_REVISION, "usbSession" to wire?.get("usbSession"),
                "cleared" to result.cleared, "paperReady" to result.paperReady,
                "failureClass" to result.failure, "verification" to result.verification,
                "generatedAtMillis" to System.currentTimeMillis(),
                "protocolDiagnostics" to diagnostics)).toByteArray(Charsets.UTF_8)
            val atomic = AtomicFile(file(context))
            val stream = atomic.startWrite()
            try {
                stream.write(bytes)
                stream.fd.sync()
                atomic.finishWrite(stream)
            } catch (error: Throwable) { atomic.failWrite(stream); throw error }
            check(file(context).length() == bytes.size.toLong() && atomic.readFully().contentEquals(bytes))
        }
    }

    /** The hardware verdict has already been durably recorded. A diagnostic copy
     * cannot change that verdict or fail unrelated jobs through serviceFailure. */
    internal fun withDiagnosticCopy(result: Result, save: () -> Unit): Result = try {
        save()
        result
    } catch (_: Exception) {
        result.copy(reportWarning = true)
    }
}
