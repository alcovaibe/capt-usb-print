package com.cryonum.captusbprint.updates

import android.content.Context
import android.app.DownloadManager
import android.content.SharedPreferences
import android.net.Uri
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import java.io.File
import java.io.IOException
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal class MissingUpdateAsset : IOException("Update asset not found")

internal class InvalidUpdateApk : IOException("Invalid update APK")

internal class MissingDownloadResource(val status: UpdateStatus) : IOException(status.name)

internal fun <T : Any> downloadResource(status: UpdateStatus, lookup: () -> T?): T {
    val result = try { lookup() } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) { null }
    return result ?: throw MissingDownloadResource(status)
}

internal interface UpdateDownloader {
    suspend fun download(release: UpdateManifest.Release, progress: (Long, Long?) -> Unit): File
    suspend fun verify(file: File, release: UpdateManifest.Release)
    fun retainForInstaller(file: File) {}
    fun pendingRelease(): UpdateManifest.Release? = null
    fun installed(release: UpdateManifest.Release) {}
    fun discardPending() {}
    fun keepsDownloadedFile(file: File): Boolean = false
}

/** Uses Android's durable system download queue so transfers survive activity/process death and reboot. */
internal data class UpdateAsset(val abi: String?, val name: String, val url: String, val size: Int?)

/** Never let a live system cursor escape the IO coroutine. Cancellation can
 * discard a withContext return value before its caller has a chance to close it. */
internal fun <R : java.io.Closeable, V> readDownloadRow(resource: R?, read: (R) -> V): V? =
    resource?.use(read)

private data class DownloadRow(val status: Int, val received: Long, val total: Long, val reason: Int)

internal class SystemUpdateDownloader(
    context: Context,
    private val verifier: suspend (File, UpdateManifest.Release) -> Unit = { file, release ->
        GithubUpdateDownloader.verifyApk(context.applicationContext, file, release)
    },
) : UpdateDownloader {
    private val app = context.applicationContext
    private val manager = downloadResource(UpdateStatus.NO_MANAGER) {
        app.getSystemService(DownloadManager::class.java)
    }
    private val prefs: SharedPreferences = app.getSharedPreferences("app_update_download", Context.MODE_PRIVATE)
    private val diagnostics = app.getSharedPreferences("app_update_diagnostics", Context.MODE_PRIVATE)
    private val directory = File(downloadResource(UpdateStatus.NO_STORAGE) {
        app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
    }, "updates")

    override fun pendingRelease(): UpdateManifest.Release? = synchronized(lock) {
        val json = prefs.getString(KEY_RELEASE, null) ?: return@synchronized null
        runCatching { UpdateManifest.parse(json.toByteArray(Charsets.UTF_8)).release }.getOrNull()
            ?: run { discardPending(); null }
    }

    override suspend fun download(release: UpdateManifest.Release, progress: (Long, Long?) -> Unit): File {
        val destination = File(directory, "capt-update-${release.versionCode}.apk")
        val id = withContext(Dispatchers.IO) {
            val owner = currentCoroutineContext()
            synchronized(lock) {
                owner.ensureActive()
                if (!directory.isDirectory && !directory.mkdirs()) throw MissingDownloadResource(UpdateStatus.NO_STORAGE)
                val savedCode = prefs.getInt(KEY_CODE, 0)
                val savedId = prefs.getLong(KEY_ID, -1L)
                val savedTaskExists = savedCode == release.versionCode && savedId > 0L &&
                    query(savedId) != null
                if (savedTaskExists) {
                    savedId
                } else {
                    if (savedId > 0L) manager.remove(savedId)
                    destination.delete()
                    directory.listFiles()?.filter { it.name.startsWith("capt-update-") && it != destination }?.forEach { it.delete() }
                    val deviceAbis = Build.SUPPORTED_ABIS.toList()
                    val asset = GithubUpdateDownloader.selectAsset(release, deviceAbis)
                    val request = DownloadManager.Request(Uri.parse(asset.url))
                        .setTitle("CAPT USB Print · ${release.versionName}")
                        .setDescription("Загрузка обновления приложения")
                        .setMimeType("application/vnd.android.package-archive")
                        .setAllowedOverMetered(true)
                        .setAllowedOverRoaming(false)
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setDestinationUri(Uri.fromFile(destination))
                    val payload = releaseJson(release)
                    owner.ensureActive()
                    val newId = manager.enqueue(request)
                    try {
                        if (!prefs.edit().putLong(KEY_ID, newId).putInt(KEY_CODE, release.versionCode)
                                .putString(KEY_RELEASE, payload).putLong(KEY_DOWNLOADED_AT, 0L).commit()) {
                            throw IOException("Unable to persist update download")
                        }
                    } catch (error: Exception) {
                        runCatching { manager.remove(newId) }
                        throw error
                    }
                    runCatching {
                        diagnostics.edit().putString("deviceAbis", deviceAbis.joinToString(","))
                            .putString("abi", asset.abi ?: "universal").putString("file", asset.name)
                            .putString("url", asset.url).putLong("size", asset.size?.toLong() ?: -1L)
                            .putInt("versionCode", release.versionCode).putLong("downloadId", newId).apply()
                        android.util.Log.i("CaptUpdate", "ABI=${asset.abi ?: "universal"} file=${asset.name} size=${asset.size} url=${asset.url}")
                    }
                    newId
                }
            }
        }

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val row = withContext(Dispatchers.IO) { query(id) } ?: throw IOException("System download was removed")
                when (row.status) {
                    DownloadManager.STATUS_PENDING, DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED -> {
                        val downloaded = row.received.coerceAtLeast(0L)
                        if (downloaded > GithubUpdateDownloader.MAX_APK_BYTES) throw InvalidUpdateApk()
                        val total = row.total.takeIf { it > 0L }
                        progress(downloaded, total)
                    }
                    DownloadManager.STATUS_FAILED -> {
                        throw IOException("System download failed (${row.reason})")
                    }
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        val downloaded = row.received.coerceAtLeast(0L)
                        if (!destination.isFile || destination.length() != downloaded || downloaded !in 1..GithubUpdateDownloader.MAX_APK_BYTES) {
                            throw InvalidUpdateApk()
                        }
                        val expectedSize = GithubUpdateDownloader.selectAsset(release, Build.SUPPORTED_ABIS.toList()).size
                        if (expectedSize != null && downloaded != expectedSize.toLong()) throw InvalidUpdateApk()
                        verify(destination, release)
                        synchronized(lock) {
                            if (prefs.getLong(KEY_ID, -1L) != id) throw IOException("System download was replaced")
                            if (prefs.getLong(KEY_DOWNLOADED_AT, 0L) == 0L) {
                                check(prefs.edit().putLong(KEY_DOWNLOADED_AT, System.currentTimeMillis()).commit()) {
                                    "Unable to persist update completion time"
                                }
                            }
                        }
                        progress(downloaded, downloaded)
                        return destination
                    }
                }
                delay(POLL_INTERVAL_MS)
            }
        } catch (cancelled: CancellationException) {
            // The system owns the transfer. Losing this coroutine must not cancel the OS download.
            throw cancelled
        } catch (error: Exception) {
            synchronized(lock) {
                // A stale transfer must not delete a newer attempt's file for the same version.
                if (prefs.getLong(KEY_ID, -1L) == id) {
                    runCatching { manager.remove(id) }
                    prefs.edit().clear().commit()
                    destination.delete()
                }
            }
            throw error
        }
    }

    private fun query(id: Long): DownloadRow? =
        readDownloadRow(manager.query(DownloadManager.Query().setFilterById(id))) { cursor ->
            if (!cursor.moveToFirst()) null else DownloadRow(
                cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            )
        }

    override suspend fun verify(file: File, release: UpdateManifest.Release) = verifier(file, release)

    override fun keepsDownloadedFile(file: File): Boolean = runCatching {
        file.canonicalFile.parentFile == directory.canonicalFile && file.name.startsWith("capt-update-")
    }.getOrDefault(false)

    override fun installed(release: UpdateManifest.Release) {
        synchronized(lock) {
            if (prefs.getInt(KEY_CODE, 0) == release.versionCode) {
                val id = prefs.getLong(KEY_ID, -1L)
                if (id > 0L) manager.remove(id)
                File(directory, "capt-update-${release.versionCode}.apk").delete()
                prefs.edit().clear().commit()
            }
        }
    }

    override fun discardPending() {
        synchronized(lock) {
            val id = prefs.getLong(KEY_ID, -1L)
            val code = prefs.getInt(KEY_CODE, 0)
            if (id > 0L) manager.remove(id)
            prefs.edit().clear().commit()
            if (code > 0) File(directory, "capt-update-$code.apk").delete()
        }
    }

    private fun releaseJson(release: UpdateManifest.Release): String = JSONObject()
        .put("schemaVersion", if (release.assetSizes.isEmpty()) 1 else 2).put("platform", "android").put("channel", "experimental")
        .put("applicationId", UpdateUrls.APPLICATION_ID)
        .put("release", JSONObject().put("versionCode", release.versionCode).put("versionName", release.versionName)
            .put("minSdk", release.minSdk).put("releaseUrl", release.releaseUrl)
            .put("notes", JSONObject().put("ru", release.ru).put("en", release.en))
            .apply { if (release.assetSizes.isNotEmpty()) put("assetSizes", JSONObject(release.assetSizes)) }).toString()

    companion object {
        fun hasPending(app: Context): Boolean =
            app.getSharedPreferences("app_update_download", Context.MODE_PRIVATE).contains(KEY_RELEASE)

        private val lock = Any()
        private const val KEY_ID = "download_id"
        private const val KEY_CODE = "version_code"
        private const val KEY_RELEASE = "release_manifest"
        private const val KEY_DOWNLOADED_AT = "downloaded_at"
        private const val POLL_INTERVAL_MS = 750L
    }
}

/** Downloads only the exact release announced by the existing website manifest. */
internal class GithubUpdateDownloader(
    private val directory: File,
    private val verifier: suspend (File, UpdateManifest.Release) -> Unit,
    internal val client: OkHttpClient = newClient(),
    private val abi: String? = null,
) : UpdateDownloader, AutoCloseable {
    constructor(context: Context) : this(File(context.cacheDir, "updates"),
        { file, release -> verifyApk(context, file, release) }, abi = preferredAbi(Build.SUPPORTED_ABIS.toList()))
    private val installerFiles = java.util.concurrent.ConcurrentHashMap.newKeySet<File>()
    override fun retainForInstaller(file: File) { installerFiles.add(file) }
    private val ownedFiles = java.util.concurrent.ConcurrentHashMap.newKeySet<File>()

    override suspend fun download(release: UpdateManifest.Release, progress: (Long, Long?) -> Unit): File {
        val file = withContext(Dispatchers.IO) {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create update directory")
            File.createTempFile("update-", ".apk", directory).also { ownedFiles.add(it) }
        }
        try {
            // Releases before ABI splitting only have the universal asset. Only an actual
            // HTTP 404 permits fallback; network, signature and redirect errors still fail.
            val urls = listOfNotNull(abi?.let { downloadUrl(release, it) }, downloadUrl(release)).distinct()
            for ((index, initial) in urls.withIndex()) {
                try {
                    var url = initial
                    repeat(6) {
                        currentCoroutineContext().ensureActive()
                        val redirect = downloadResponse(url, file, progress)
                        if (redirect == null) {
                            verify(file, release)
                            return file
                        }
                        url = redirect
                    }
                    throw IOException("Too many download redirects")
                } catch (missing: MissingUpdateAsset) {
                    if (index == urls.lastIndex) throw missing
                }
            }
            throw IOException("Update asset unavailable")
        } catch (error: Exception) {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { file.delete() }
            throw error
        }
    }

    private suspend fun downloadResponse(url: HttpUrl, file: File, progress: (Long, Long?) -> Unit): HttpUrl? =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(Request.Builder().url(url)
                .header("Accept", "application/octet-stream")
                .header("User-Agent", "CAPT-USB-Print-Updates/1").build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val redirect = response.use {
                            if (it.code in listOf(301, 302, 303, 307, 308)) {
                                val location = it.header("Location") ?: throw InvalidUpdateApk()
                                validatedRedirect(url, location)
                            } else {
                                if (it.code == 404) throw MissingUpdateAsset()
                                if (it.code != 200) throw IOException("Download unavailable")
                                val body = it.body ?: throw InvalidUpdateApk()
                                val expected = body.contentLength().takeIf { length -> length >= 0 }
                                if (expected != null && (expected == 0L || expected > MAX_APK_BYTES)) throw InvalidUpdateApk()
                                var received = 0L
                                var lastProgress = 0L
                                progress(0, expected)
                                file.outputStream().use { output ->
                                    body.byteStream().use { input ->
                                        val buffer = ByteArray(32 * 1024)
                                        while (true) {
                                            if (call.isCanceled()) throw IOException("Download cancelled")
                                            val count = input.read(buffer)
                                            if (count == -1) break
                                            received += count
                                            if (received > MAX_APK_BYTES) throw InvalidUpdateApk()
                                            output.write(buffer, 0, count)
                                            if (received - lastProgress >= 64 * 1024) {
                                                progress(received, expected)
                                                lastProgress = received
                                            }
                                        }
                                    }
                                }
                                if (received == 0L || (expected != null && received != expected)) throw InvalidUpdateApk()
                                progress(received, expected)
                                null
                            }
                        }
                        if (continuation.isActive) continuation.resume(redirect)
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    } finally {
                        if (call.isCanceled()) file.delete()
                    }
                }
            })
        }

    override suspend fun verify(file: File, release: UpdateManifest.Release) = verifier(file, release)

    override fun close() {
        client.dispatcher.cancelAll()
        val executor = client.dispatcher.executorService
        executor.execute {
            try {
                client.connectionPool.evictAll()
                ownedFiles.filterNot { it in installerFiles }.forEach { it.delete() }
            } finally { executor.shutdown() }
        }
    }

    internal companion object {
        fun newClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .cookieJar(CookieJar.NO_COOKIES).cache(null)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.MINUTES).build()

        @Suppress("DEPRECATION")
        suspend fun verifyApk(context: Context, file: File, release: UpdateManifest.Release) = withContext(Dispatchers.IO) {
            if (!file.isFile || file.length() !in 1..MAX_APK_BYTES) throw InvalidUpdateApk()
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val candidate = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: throw InvalidUpdateApk()
            val installed = pm.getPackageInfo(context.packageName, flags)
            val candidateCode = if (Build.VERSION.SDK_INT >= 28) candidate.longVersionCode else candidate.versionCode.toLong()
            val installedCode = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode else installed.versionCode.toLong()
            val app = candidate.applicationInfo ?: throw InvalidUpdateApk()
            // Deliberately require the current signer(s); key rotation needs an explicit migration.
            val expected = if (Build.VERSION.SDK_INT >= 28) installed.signingInfo?.apkContentsSigners else installed.signatures
            val actual = if (Build.VERSION.SDK_INT >= 28) candidate.signingInfo?.apkContentsSigners else candidate.signatures
            validateIdentity(
                release, context.packageName, installedCode, Build.VERSION.SDK_INT,
                ApkIdentity(candidate.packageName, candidateCode, candidate.versionName, app.minSdkVersion,
                    app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0, actual?.map { it.toCharsString() }?.toSet().orEmpty()),
                expected?.map { it.toCharsString() }?.toSet().orEmpty(),
            )
            // Android's package installer performs the final cryptographic APK verification.
        }

        fun validateIdentity(release: UpdateManifest.Release, installedPackage: String, installedCode: Long,
            sdk: Int, apk: ApkIdentity, installedSigners: Set<String>) {
            if (installedPackage != UpdateUrls.APPLICATION_ID || apk.packageName != installedPackage ||
                apk.code != release.versionCode.toLong() || apk.code <= installedCode ||
                apk.name != release.versionName || apk.minSdk != release.minSdk || apk.minSdk > sdk ||
                apk.debuggable || installedSigners.isEmpty() || apk.signers != installedSigners
            ) throw InvalidUpdateApk()
        }

        // Universal Office APK contains three native engines. Still stream with a hard cap.
        const val MAX_APK_BYTES = 1024L * 1024 * 1024
        val supportedAbis = setOf("arm64-v8a", "armeabi-v7a", "x86_64")
        fun preferredAbi(deviceAbis: List<String>): String? = deviceAbis.firstOrNull { it in supportedAbis }
        fun selectAsset(release: UpdateManifest.Release, deviceAbis: List<String>): UpdateAsset {
            val available = release.assetSizes
            val abi = deviceAbis.firstOrNull { it in supportedAbis && (available.isEmpty() || available.containsKey(it)) }
            val name = UpdateUrls.assetName(release.versionName, release.versionCode, abi)
            return UpdateAsset(abi, name, downloadUrl(release, abi).toString(), available[abi ?: "universal"])
        }

        fun downloadUrl(release: UpdateManifest.Release, abi: String? = null): HttpUrl {
            require(abi == null || abi in supportedAbis)
            UpdateUrls.release(release.releaseUrl)
            val tag = UpdateUrls.tag(release.versionName, release.versionCode)
            require(release.releaseUrl.endsWith("/$tag"))
            val name = UpdateUrls.assetName(release.versionName, release.versionCode, abi)
            return "https://github.com/alcovaibe/capt-usb-print/releases/download/$tag/$name".toHttpUrl()
        }
        fun validatedRedirect(from: HttpUrl, location: String): HttpUrl {
            val url = from.resolve(location) ?: throw InvalidUpdateApk()
            if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.fragment != null || url.host !in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")
            ) throw InvalidUpdateApk()
            return url
        }
    }
}

internal data class ApkIdentity(val packageName: String?, val code: Long, val name: String?,
    val minSdk: Int, val debuggable: Boolean, val signers: Set<String>)
