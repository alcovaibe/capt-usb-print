package com.cryonum.captusbprint

import android.app.Activity
import android.app.Instrumentation
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.graphics.Rect
import android.view.inspector.WindowInspector
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean
import android.widget.ImageButton
import androidx.core.content.FileProvider
import com.cryonum.captusbprint.updates.UpdateInstaller
import java.io.File

/** Real native control, debug isolation and provider checks, without network or installer launch. */
class UpdateSmoke : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        var screen: Activity? = null
        val apk = File(targetContext.cacheDir, "updates/smoke.apk")
        try {
            check(!BuildConfig.PUBLIC_UPDATE_CHECKS)
            screen = startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitForIdleSync()
            val activity = checkNotNull(screen)
            var description = activity.getString(R.string.rd_gear)
            fun find(view: View): ImageButton? {
                if (view is ImageButton && view.contentDescription == description) return view
                if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
                return null
            }
            runOnMainSync {
                val gear = checkNotNull(find(activity.window.decorView)) { "Missing settings" }
                check(gear.isShown && gear.performClick())
            }
            waitForIdleSync()
            runOnMainSync {
                val main = activity as MainActivity
                main.onBackPressedDispatcher.onBackPressed()
                check(!main.isFinishing) { "Back closed the home screen" }
                val gear = checkNotNull(find(main.window.decorView)) { "Back did not return home" }
                check(gear.performClick())
            }
            waitForIdleSync()
            description = activity.getString(R.string.updates_check)
            lateinit var control: ImageButton
            runOnMainSync {
                control = checkNotNull(find(activity.window.decorView)) { "Missing update button in settings" }
                control.requestRectangleOnScreen(Rect(0, 0, control.width, control.height), true)
            }
            waitForIdleSync()
            runOnMainSync {
                control = checkNotNull(find(activity.window.decorView)) { "Missing update control" }
                val expected = (56 * activity.resources.displayMetrics.density).toInt()
                check(control.width == expected && control.height == expected) { "Wrong update touch target" }
                val position = IntArray(2); control.getLocationOnScreen(position)
                check(position[0] > activity.resources.displayMetrics.widthPixels / 2)
                check(control.getGlobalVisibleRect(Rect())) { "Update button outside settings viewport" }
                check(control.isEnabled)
            }
            screenshot("updates-main.png")
            uiAutomation.serviceInfo?.let { service ->
                service.flags = service.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                uiAutomation.serviceInfo = service
            }
            // Wait for the real Activity window to be focused before invoking its button.
            fun onMain(condition: () -> Boolean): Boolean {
                val value = AtomicBoolean()
                runOnMainSync { value.set(condition()) }
                return value.get()
            }
            val focusDeadline = SystemClock.elapsedRealtime() + 15000
            while (!onMain { activity.hasWindowFocus() && control.isShown && control.isEnabled } &&
                SystemClock.elapsedRealtime() < focusDeadline) SystemClock.sleep(100)
            check(onMain { activity.hasWindowFocus() && control.isShown && control.isEnabled }) {
                "Update control did not gain window focus"
            }
            runOnMainSync { check(control.performClick()) }
            waitForIdleSync()
            val deadline = SystemClock.elapsedRealtime() + 15000
            val expectedMessage = activity.getString(R.string.updates_disabled)
            // Inspect the actual attached, focused Dialog view on the UI thread.
            // Accessibility snapshots on API 36 can lag behind a real Dialog.
            // This still requires the exact localized text, a visible measured
            // TextView in a distinct foreground window, and a real button click.
            fun contains(view: View): Boolean {
                if (view is TextView && view.text.toString() == expectedMessage &&
                    view.isShown && view.getGlobalVisibleRect(Rect())) return true
                if (view is ViewGroup) for (i in 0 until view.childCount)
                    if (contains(view.getChildAt(i))) return true
                return false
            }
            fun visibleMessage(): Boolean = onMain {
                WindowInspector.getGlobalWindowViews().any { root ->
                    root !== activity.window.decorView && root.isAttachedToWindow &&
                        root.hasWindowFocus() && root.isShown && contains(root)
                }
            }
            var shown = visibleMessage()
            while (!shown && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(100)
                shown = visibleMessage()
            }
            check(shown) { "Manual debug check did not explain release-channel isolation in a focused dialog" }
            screenshot("updates-result.png")
            apk.parentFile!!.mkdirs(); apk.writeBytes(byteArrayOf(1, 2, 3))
            val intent = UpdateInstaller.installIntent(targetContext, apk)
            check(intent.data?.scheme == "content")
            check(intent.type == "application/vnd.android.package-archive")
            check(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            targetContext.contentResolver.openInputStream(intent.data!!)!!.use { check(it.readBytes().contentEquals(apk.readBytes())) }
            try {
                FileProvider.getUriForFile(targetContext, "${targetContext.packageName}.updates", File(targetContext.filesDir, "private-report.json"))
                error("Update provider exposes private files")
            } catch (_: IllegalArgumentException) { }
            result.putString("stream", "CAPT_UPDATE_UI_SMOKE_PASSED\n")
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            runCatching { screenshot("updates-result.png") }
            result.putString("stream", "CAPT_UPDATE_UI_SMOKE_FAILED: ${error.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, result)
        } finally {
            apk.delete()
            screen?.let { activity -> runOnMainSync { activity.finish() } }
        }
    }
    private fun screenshot(name: String) {
        val bitmap = checkNotNull(uiAutomation.takeScreenshot())
        try {
            val file = File(targetContext.getExternalFilesDir(null), name)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
    }
}
