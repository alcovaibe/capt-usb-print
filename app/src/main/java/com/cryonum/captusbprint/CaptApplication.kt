package com.cryonum.captusbprint

import android.app.Application
import com.cryonum.captusbprint.queue.PrintQueueRuntime
import com.cryonum.captusbprint.office.OfficeWorkerClient
import java.io.File

class CaptApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // The isolated PDF worker has no app storage or queue responsibilities.
        if (android.os.Process.isIsolated()) return
        LocalCrashJournal.install(this)
        com.cryonum.captusbprint.document.IsolatedPdf.install(this)
        // An Office child must not initialize USB/queue or delete a live UI preview.
        if (Application.getProcessName() != packageName) return
        // Only at process startup: no live preview owns these transient files yet.
        File(cacheDir, "stage-c-inspection").deleteRecursively()
        // Office work is never resumed after its owning UI process has died.
        OfficeWorkerClient.cleanupAtStartup(this)
        runCatching { PrintQueueRuntime.initialize(this) }
    }
}

/** One bounded local JVM crash report per process role. Never collect exception
 * messages, thread names, raw stack text, document data or user identifiers.
 * The original Android uncaught handler still terminates the process. */
internal object LocalCrashJournal {
    private val recording = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun role(context: android.content.Context) =
        if (Application.getProcessName() == context.packageName) "main" else "office"
    fun files(context: android.content.Context) = listOf("main","office").map {
        File(context.noBackupFilesDir,"capt-crash-$it.json")
    }.filter { it.isFile }
    fun install(context: android.content.Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val app = context.applicationContext
        val process = role(app)
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                if (recording.compareAndSet(false,true)) runCatching {
                    val frames = error.stackTrace.take(32).map { frame ->
                        mapOf("class" to frame.className.take(200),
                            "method" to frame.methodName.take(120),"line" to frame.lineNumber)
                    }
                    val data = com.cryonum.captusbprint.core.DiagnosticJson.stringify(mapOf(
                        "schemaVersion" to 1,"role" to process,"exceptionType" to error.javaClass.name.take(200),
                        "appVersion" to BuildConfig.VERSION_NAME,"apiLevel" to android.os.Build.VERSION.SDK_INT,
                        "timestampMillis" to System.currentTimeMillis(),"frames" to frames,
                        "exceptionMessageIncluded" to false,"documentDataIncluded" to false))
                        .toByteArray(Charsets.UTF_8)
                    check(data.size <= 64*1024)
                    val atomic = android.util.AtomicFile(File(app.noBackupFilesDir,"capt-crash-$process.json"))
                    val stream = atomic.startWrite()
                    try { stream.write(data); atomic.finishWrite(stream) }
                    catch (failure: Throwable) { atomic.failWrite(stream); throw failure }
                }
            } finally {
                if (previous != null) previous.uncaughtException(thread,error)
                else {
                    android.os.Process.killProcess(android.os.Process.myPid())
                    kotlin.system.exitProcess(10)
                }
            }
        }
    }
}
