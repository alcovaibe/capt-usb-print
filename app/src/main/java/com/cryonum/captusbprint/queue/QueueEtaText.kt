package com.cryonum.captusbprint.queue

import android.content.Context
import com.cryonum.captusbprint.R

internal fun QueueRecord.etaText(context: Context): String {
    if (cancelRequested || phase.terminal || phase == QueuePhase.WAITING_PAPER || phase == QueuePhase.QUEUED) return ""
    fun duration(seconds: Long): String = if (seconds < 60) context.getString(R.string.queue_eta_less_minute)
        else context.getString(R.string.queue_eta_minutes, (seconds + 59) / 60)
    return totalEtaSeconds?.takeIf { it > 0 }?.let {
        context.getString(R.string.queue_eta_total, duration(it))
    } ?: preparationEtaSeconds?.takeIf { it > 0 }?.let {
        context.getString(R.string.queue_eta_preparation, duration(it))
    } ?: ""
}
