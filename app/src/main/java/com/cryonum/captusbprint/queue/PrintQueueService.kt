package com.cryonum.captusbprint.queue

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.cryonum.captusbprint.R
import com.cryonum.captusbprint.PrintAttempts
import java.util.concurrent.atomic.AtomicBoolean

/** Started from a visible user action with an existing USB grant. Never sticky/replayed. */
class PrintQueueService : Service() {
    private val expectedStop = AtomicBoolean(false)
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.queue_title), NotificationManager.IMPORTANCE_LOW))
    }
    @android.annotation.SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        expectedStop.set(false)
        try {
            startForeground(17, notification(getString(R.string.queue_preparing)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            PrintQueueRuntime.initialize(this)
            if (intent?.action == CANCEL) PrintQueueRuntime.stopServiceJobs()
            if (intent?.action == PAUSE) runCatching { PrintQueueRuntime.pauseAtBoundary() }
            PrintQueueWorker.execute {
                    try {
                        when (intent?.action) {
                            CLEAR -> PrintQueueRuntime.clearRequested()
                            VERIFY -> PrintQueueRuntime.clearPrinterOnly(verifyOnly = true)
                            PRINTER_CLEAR -> PrintQueueRuntime.clearPrinterOnly()
                            CONTINUE -> PrintQueueRuntime.continuePaper(intent.getLongExtra("jobId", -1))
                            RECOVER -> PrintQueueRuntime.recoverManual(intent.getLongExtra("jobId", -1),
                                intent.getIntExtra("lastPrinted", -1))
                        }
                        PrintQueueRuntime.drain { record ->
                            runCatching {
                                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(17,
                                    notification((if (record.phase == QueuePhase.PREPARING && record.preparationTotal > 0)
                                        getString(R.string.queue_preparation_progress, record.preparedPages, record.preparationTotal)
                                    else if (record.phase == QueuePhase.WAITING_PRINTER) getString(R.string.queue_waiting_printer)
                                    else {
                                        val count = getString(if (record.manualDuplex) R.string.queue_duplex_sides
                                            else R.string.queue_progress, record.confirmed, record.sheets)
                                        when (record.phase) {
                                            QueuePhase.WAITING_CONFIRMATION -> getString(R.string.queue_waiting_confirmation) + " · " + count
                                            QueuePhase.TRANSMITTING -> getString(R.string.queue_transmitting) + " · " + count
                                            else -> count
                                        }
                                    }) +
                                        record.etaText(this).let { if (it.isEmpty()) "" else " · " + it }))
                            }
                        }
                    } catch (_: Throwable) {
                        PrintQueueRuntime.serviceFailure()
                    } finally {
                        runCatching {
                            if (PrintQueueRuntime.canNotifyPaused()) QueueEventNotifications.paused(this)
                            else QueueEventNotifications.clearPause(this)
                        }
                        if (!PrintQueueRuntime.hasRunnableWork() || PrintQueueRuntime.isPaused()) {
                            // A newer startId has its own queued worker command.
                            expectedStop.set(true)
                            if (stopSelfResult(startId)) stopForeground(STOP_FOREGROUND_REMOVE)
                            else expectedStop.set(false)
                        }
                    }
            }
        } catch (_: Exception) {
            expectedStop.set(true)
            when (intent?.action) {
                CLEAR -> PrintQueueWorker.execute { runCatching { PrintQueueRuntime.clearRequested() } }
                CONTINUE, RECOVER, VERIFY, PRINTER_CLEAR -> PrintQueueRuntime.maintenanceStartFailed()
                // Losing the USB grant can prevent foreground entry. Cancellation
                // still has to invalidate an outstanding recovery ticket.
                CANCEL -> runCatching { PrintQueueRuntime.stopServiceJobs() }
                else -> PrintQueueRuntime.serviceFailure(directOnly = true)
            }
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }
    private fun notification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 1, Intent(this, PrintQueueActivity::class.java), flags)
        val cancel = PendingIntent.getService(this, 2,
            Intent(this, PrintQueueService::class.java).setAction(CANCEL), flags)
        val pause = PendingIntent.getService(this, 3,
            Intent(this,PrintQueueService::class.java).setAction(PAUSE),flags)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(getString(R.string.queue_title)).setContentText(text)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause,getString(R.string.queue_pause_boundary),pause)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.queue_cancel_all), cancel)
            .build()
    }
    override fun onDestroy() {
        if (!expectedStop.get()) runCatching { PrintQueueRuntime.serviceFailure(directOnly = true) }
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL = "capt_usb_jobs"
        private const val CANCEL = "com.cryonum.captusbprint.CANCEL_QUEUE"
        private const val PAUSE = "com.cryonum.captusbprint.PAUSE_QUEUE"
        private const val CLEAR = "com.cryonum.captusbprint.CLEAR_QUEUE"
        private const val VERIFY = "com.cryonum.captusbprint.VERIFY_READY"
        private const val PRINTER_CLEAR = "com.cryonum.captusbprint.CLEAR_PRINTER"
        private const val CONTINUE = "com.cryonum.captusbprint.CONTINUE_PAPER"
        private const val RECOVER = "com.cryonum.captusbprint.RECOVER_MANUAL"
        fun clearPrinter(context: Context, verifyOnly: Boolean = false) {
            val key = com.cryonum.captusbprint.usb.CaptPrinterMaintenance.deviceKey(context)
            PrintQueueRuntime.requestPrinterClear(key)
            runCatching { start(context, if (verifyOnly) VERIFY else PRINTER_CLEAR) }.onFailure {
                PrintQueueRuntime.maintenanceStartFailed()
                throw it
            }
        }
        fun clear(context: Context) {
            // Do not cancel jobs or change persistent recovery state without a usable USB grant.
            // A later detach is still handled conservatively by the maintenance worker.
            val key = com.cryonum.captusbprint.usb.CaptPrinterMaintenance.deviceKey(context)
            PrintQueueRuntime.requestClear(key)
            runCatching { start(context, CLEAR) }.onFailure {
                PrintQueueWorker.execute { runCatching { PrintQueueRuntime.clearRequested() } }
            }
        }
        fun continuePaper(context: Context, id: Long, stackReady: Boolean = false) {
            // Check the grant BEFORE changing intent; no new permission dialog or replay.
            val attempt = PrintAttempts.begin(context, "QUEUE_RECOVERY")
            try {
                val key = com.cryonum.captusbprint.usb.CaptPrinterMaintenance.deviceKey(context)
                PrintQueueRuntime.requestPaperContinuation(id, key, attempt, stackReady)
            } catch (error: Throwable) {
                PrintAttempts.record(context, attempt, "REJECTED", error.message ?: "CONTINUATION_STATE_FAILED", id)
                throw error
            }
            runCatching { start(context, CONTINUE, id) }.onFailure {
                PrintQueueRuntime.maintenanceStartFailed()
                throw it
            }
        }
        fun recoverManual(context: Context, id: Long, lastPrinted: Int, stackReady: Boolean = false) {
            val attempt = PrintAttempts.begin(context, "QUEUE_RECOVERY")
            try {
                val key = com.cryonum.captusbprint.usb.CaptPrinterMaintenance.deviceKey(context)
                PrintQueueRuntime.requestManualRecovery(id, lastPrinted, key, attempt, stackReady)
            } catch (error: Throwable) {
                PrintAttempts.record(context, attempt, "REJECTED", error.message ?: "MANUAL_RECOVERY_FAILED")
                throw error
            }
            runCatching { start(context, RECOVER, id, lastPrinted) }.onFailure {
                PrintQueueRuntime.maintenanceStartFailed()
                throw it
            }
        }
        fun start(context: Context) = start(context, null)
        private fun start(context: Context, action: String?, id: Long = -1, lastPrinted: Int = -1) {
            val usb = context.getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
            val device = usb.deviceList.values.filter {
                com.cryonum.captusbprint.usb.UsbDeviceProfiles.identify(it.vendorId, it.productId)?.modelName == "Canon LBP2900"
            }.singleOrNull()
            check(device != null && usb.hasPermission(device)) { "A granted Canon USB device is required" }
            // Only callers reached from a visible Activity may start this service.
            context.startForegroundService(Intent(context, PrintQueueService::class.java).setAction(action).putExtra("jobId", id).putExtra("lastPrinted", lastPrinted))
        }
    }
}

/** Advisory notifications never control the queue or expose document names. */
internal object QueueEventNotifications {
    private const val CHANNEL = "capt_usb_job_events"
    private const val COMPLETION = 18
    private const val PAPER = 19
    private const val PAUSED = 20
    @android.annotation.SuppressLint("MissingPermission")
    private fun post(context: Context, id: Int, title: String, message: String, tag: String? = null) {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.queue_event_channel),
            NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context,id,Intent(context,PrintQueueActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(tag,id,Notification.Builder(context,CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done).setContentTitle(title).setContentText(message)
            .setContentIntent(open).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE).build())
    }
    fun paper(context: Context, row: QueueRecord, observed: Boolean = false) {
        val event = paperEvent(row,observed) ?: return
        val title = if (event == PaperEvent.UNCERTAIN) R.string.queue_event_paper_uncertain else R.string.queue_waiting_paper
        post(context,PAPER,context.getString(title),
            context.getString(R.string.queue_event_paper,row.confirmed,row.sheets))
    }
    @android.annotation.SuppressLint("MissingPermission")
    fun paused(context: Context) {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL,context.getString(R.string.queue_event_channel),
            NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context,PAUSED,Intent(context,PrintQueueActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(PAUSED,Notification.Builder(context,CHANNEL).setSmallIcon(android.R.drawable.ic_media_pause)
            .setContentTitle(context.getString(R.string.queue_paused)).setContentText(context.getString(R.string.queue_event_pause))
            .setContentIntent(open).addAction(android.R.drawable.ic_media_play,context.getString(R.string.queue_resume),open)
            .setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE).build())
    }
    fun clearPause(context: Context) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(PAUSED)
    }
    fun clearPaper(context: Context) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(PAPER)
    }
    fun completed(context: Context, row: QueueRecord) {
        if (!isCompletionEvent(row)) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        post(context,COMPLETION,context.getString(R.string.queue_event_complete),
            context.getString(R.string.queue_progress,row.confirmed,row.sheets), "capt-completed-${row.id}")
        // Separate notifications for independent jobs; keep the latest eight.
        manager.activeNotifications.filter { it.id == COMPLETION && it.tag?.startsWith("capt-completed-") == true }
            .sortedByDescending { it.postTime }.drop(8).forEach { manager.cancel(it.tag,it.id) }
    }
}
