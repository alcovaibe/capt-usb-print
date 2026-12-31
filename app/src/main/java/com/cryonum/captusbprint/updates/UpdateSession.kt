package com.cryonum.captusbprint.updates

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import android.os.Build
import com.cryonum.captusbprint.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Retained by MainActivity across rotation; contains only application context. */
internal class UpdateSession(application: Application) : AndroidViewModel(application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app = application.applicationContext
    private val source = SiteUpdateSource()
    private val prefs = app.getSharedPreferences("app_update_check", Context.MODE_PRIVATE)
    val controller = UpdateController(scope, source, object : UpdatePreferences {
        override var lastAutomaticAttempt: Long
            get() = prefs.getLong("last_automatic_attempt", 0)
            set(value) { prefs.edit().putLong("last_automatic_attempt", value).apply() }
        override var deferredCode: Int
            get() = prefs.getInt("deferred_code", 0)
            set(value) { prefs.edit().putInt("deferred_code", value).apply() }
    }, BuildConfig.PUBLIC_UPDATE_CHECKS && app.packageName == UpdateUrls.APPLICATION_ID,
        BuildConfig.VERSION_CODE.toLong(), Build.VERSION.SDK_INT,
        hasPending = { SystemUpdateDownloader.hasPending(app) },
        downloaderFactory = { SystemUpdateDownloader(app) })

    override fun onCleared() {
        controller.close()
        scope.cancel()
        source.close()
    }
}
