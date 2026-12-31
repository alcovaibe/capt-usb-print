package com.cryonum.captusbprint

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Attempt identity exists before validation, including rejected requests with no job.
 * Order by begin, never by last callback: a late completion must not hide a new refusal.
 * Only application codes, random identifiers and counters, never intent extras or exceptions.
 * This is telemetry, not the queue's mandatory durable before-USB marker.
 */
internal object PrintAttempts {
    private const val HISTORY = 32
    private const val STEPS = 24
    private const val MAX_BYTES = 512 * 1024
    private val worker = Executors.newSingleThreadExecutor()
    private val token = Regex("[A-Z][A-Z0-9_]{0,63}")
    private val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    // Only the writer touches these. Failed writes remain visible in the current process.
    private var loadedFile: File? = null
    private val entries = mutableListOf<JSONObject>()
    private var writeFailed = false
    private var loadFailed = false
    private var dropped = 0L

    private fun file(context: Context) = File(context.noBackupFilesDir, "print-attempts.json")

    fun begin(context: Context, origin: String): String {
        val id = UUID.randomUUID().toString()
        post(context, id, "REQUESTED", null, null, null, code(origin))
        return id
    }

    fun record(context: Context, attemptId: String, stage: String, errorCode: String? = null,
               jobId: Long? = null, sessionId: String? = null) {
        if (!uuid.matches(attemptId)) return
        post(context, attemptId, code(stage), errorCode?.let(::code),
            jobId?.takeIf { it > 0 }, sessionId?.takeIf(uuid::matches), null)
    }

    private fun code(value: String) = if (token.matches(value)) value else "UNCLASSIFIED"

    private fun post(context: Context, id: String, stage: String, error: String?,
                     job: Long?, session: String?, origin: String?) {
        val app = context.applicationContext
        val time = System.currentTimeMillis()
        val attachment = com.cryonum.captusbprint.usb.UsbAttachmentEpoch.session()
        worker.execute {
            try {
                val path = file(app)
                load(path)
                val entry = if (origin != null) {
                    if (entries.size >= HISTORY) { entries.removeAt(0); dropped++ }
                    JSONObject().put("attemptId", id).put("origin", origin).put("usbSession", attachment)
                        .put("appVersion", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
                        .put("sourceRevision", BuildConfig.SOURCE_REVISION).put("startedAtMillis", time)
                        .put("jobId", JSONObject.NULL).put("sessionId", JSONObject.NULL)
                        .put("events", JSONArray()).also { entries.add(it) }
                } else entries.firstOrNull { it.optString("attemptId") == id } ?: return@execute
                val events = entry.getJSONArray("events")
                if (events.length() >= STEPS) {
                    events.remove(1) // retain the initial request plus the latest milestones
                    entry.put("omittedEvents", entry.optInt("omittedEvents") + 1)
                }
                events.put(JSONObject().put("atMillis", time).put("stage", stage)
                    .put("errorCode", error ?: JSONObject.NULL)
                    .put("jobId", job ?: JSONObject.NULL).put("sessionId", session ?: JSONObject.NULL))
                entry.put("stage", stage).put("errorCode", error ?: JSONObject.NULL).put("updatedAtMillis", time)
                if (job != null) entry.put("jobId", job)
                if (session != null) entry.put("sessionId", session)
                val bytes = JSONObject().put("schemaVersion", 1).put("attempts", JSONArray(entries))
                    .put("omittedAttempts", dropped).toString().toByteArray(Charsets.UTF_8)
                check(bytes.size <= MAX_BYTES)
                val atomic = AtomicFile(path)
                val stream = atomic.startWrite()
                try { stream.write(bytes); atomic.finishWrite(stream) }
                catch (error: Throwable) { atomic.failWrite(stream); throw error }
                writeFailed = false
            } catch (_: Exception) { writeFailed = true }
        }
    }

    private fun load(path: File) {
        if (loadedFile == path) return
        loadedFile = path
        entries.clear()
        writeFailed = false
        loadFailed = false
        dropped = 0L
        if (!path.isFile) return
        try {
            val stored = SupportReportJson.read(path, MAX_BYTES)
            check(stored.getInt("schemaVersion") == 1)
            val attempts = stored.getJSONArray("attempts")
            check(attempts.length() <= HISTORY)
            for (i in 0 until attempts.length()) {
                val item = attempts.getJSONObject(i)
                check(uuid.matches(item.getString("attemptId")) && item.getJSONArray("events").length() in 1..STEPS)
                check(item.getLong("startedAtMillis") >= 0L && token.matches(item.getString("stage")))
                check(token.matches(item.getString("origin")))
                check(item.isNull("jobId") || item.getLong("jobId") > 0L)
                entries.add(item)
            }
            dropped = stored.optLong("omittedAttempts").coerceAtLeast(0)
        } catch (_: Exception) { entries.clear(); loadFailed = true }
    }

    /** Called off the main thread. A barrier for already posted events, with no writes on export. */
    fun snapshot(context: Context): JSONObject = try {
        worker.submit<JSONObject> {
            load(file(context))
            JSONObject().put("schemaVersion", 1).put("attempts", JSONArray(JSONArray(entries).toString()))
                .put("omittedAttempts", dropped).put("readFailed", loadFailed).put("writeFailed", writeFailed)
        }.get(5, TimeUnit.SECONDS)
    } catch (_: Exception) {
        JSONObject().put("schemaVersion", 1).put("attempts", JSONArray()).put("readFailed", true)
    }
}
