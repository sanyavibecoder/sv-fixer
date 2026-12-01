package com.october.fixer

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.DigestOutputStream
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/**
 * Updates outside a store use matching version.json and APK files on GitHub and GitFlic.
 * Android asks the user to confirm the install and verifies the APK's signing key.
 */
object Updater {
    private const val TAG = "Fixer"
    private const val MANIFEST_LIMIT = 64L * 1024
    private const val APK_LIMIT = 64L * 1024 * 1024
    private const val DOWNLOAD_PREFIX = "fixer-update-"
    private const val STALE_DOWNLOAD_MS = 24 * 3600_000L
    private const val INSTALL_PREFS = "fixer_install"
    private const val INSTALL_SESSION = "session"
    private const val INSTALL_VERSION = "version"
    private const val ACTION_INSTALL_RESULT = "com.october.fixer.INSTALL_RESULT"
    private var confirmation: PendingIntent? = null
    private val apkName = Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.apk")
    private val sources: List<(String) -> URL> = listOf(
        { name -> URL("https://raw.githubusercontent.com/sanyavibecoder/sv-fixer/updates/$name") },
        { name -> URL("https://gitflic.ru/project/id1099025136/sv-fixer/blob/raw?file=$name&commit=updates") },
    )

    class Release(val code: Int, val name: String, val apk: String, val sha256: String, val notes: String)
    internal data class ApkIdentity(val packageName: String, val versionCode: Long)

    sealed interface CheckResult {
        data class Available(val release: Release) : CheckResult
        data object Current : CheckResult
        data object DnsFailure : CheckResult
        data object Timeout : CheckResult
        data object NetworkFailure : CheckResult
        data class HttpFailure(val code: Int) : CheckResult
        data object InvalidResponse : CheckResult
    }

    private class HttpException(val code: Int, message: String) : IllegalStateException(message)

    fun parse(json: String): Release? {
        val o = try { JSONObject(json) } catch (_: JSONException) { return null }
        val code = o.optInt("versionCode", 0).takeIf { it > 0 } ?: return null
        val sha = o.optString("sha256").lowercase().takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return null
        val apk = o.optString("apk", "Fixer.apk").takeIf(apkName::matches) ?: return null
        return Release(code, o.optString("versionName", "?"), apk, sha, o.optString("notes"))
    }

    internal fun versionResult(current: Int, json: String): CheckResult {
        val release = parse(json) ?: return CheckResult.InvalidResponse
        return if (release.code > current) CheckResult.Available(release) else CheckResult.Current
    }

    /** Blocking: call off the main thread. */
    fun check(current: Int): CheckResult = check(current, ::openConnection).also { result ->
        Log.i(TAG, "update check: have $current, result ${result.javaClass.simpleName}")
    }

    internal fun check(current: Int, connect: (URL) -> HttpsURLConnection): CheckResult {
        var firstFailure: CheckResult? = null
        for (source in sources) {
            val result = try {
                val body = ByteArrayOutputStream()
                fetch(source("version.json"), MANIFEST_LIMIT, body, connect)
                versionResult(current, String(body.toByteArray(), Charsets.UTF_8))
            } catch (e: Exception) {
                when (e) {
                    is UnknownHostException -> CheckResult.DnsFailure
                    is SocketTimeoutException -> CheckResult.Timeout
                    is HttpException -> if (e.code in 100..599) CheckResult.HttpFailure(e.code) else CheckResult.InvalidResponse
                    is EOFException, is IllegalStateException, is NumberFormatException -> CheckResult.InvalidResponse
                    else -> CheckResult.NetworkFailure
                }
            }
            if (result is CheckResult.Available || result == CheckResult.Current) return result
            if (firstFailure == null) firstFailure = result
        }
        return firstFailure ?: CheckResult.NetworkFailure
    }

    /** Downloads and checks the APK; [progress] gets 0..100, or -1 when the length is unknown. Blocking. */
    fun download(c: Context, r: Release, progress: (Int) -> Unit): File {
        val packages = c.packageManager
        val current = packages.getPackageInfo(c.packageName, 0)
        val installed = ApkIdentity(c.packageName, current.longVersionCode)
        return download(
            c.cacheDir, r, installed, ::openConnection,
            { apk ->
                packages.getPackageArchiveInfo(apk.path, 0)?.let {
                    ApkIdentity(it.packageName, it.longVersionCode)
                }
            },
            progress,
        )
    }

    internal fun download(
        cacheDir: File,
        release: Release,
        installed: ApkIdentity,
        connect: (URL) -> HttpsURLConnection,
        inspectApk: (File) -> ApkIdentity?,
        progress: (Int) -> Unit,
    ): File {
        require(apkName.matches(release.apk))
        val expectedVersion = release.code.toLong()
        check(expectedVersion > installed.versionCode) { "обновление не новее установленной версии" }
        deleteStaleDownloads(cacheDir, System.currentTimeMillis())
        var lastFailure: Exception? = null
        for (source in sources) {
            val file = File.createTempFile(DOWNLOAD_PREFIX, ".apk", cacheDir)
            try {
                progress(-1)
                val digest = MessageDigest.getInstance("SHA-256")
                DigestOutputStream(file.outputStream(), digest).use { output ->
                    fetch(source(release.apk), APK_LIMIT, output, connect, progress)
                }
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                check(sha == release.sha256) { "файл повреждён при загрузке" }
                val archive = inspectApk(file) ?: error("не удалось прочитать APK")
                check(archive.packageName == installed.packageName) { "APK другого приложения" }
                check(archive.versionCode == expectedVersion) { "версия APK не совпадает с данными обновления" }
                progress(100)
                return file
            } catch (e: Exception) {
                lastFailure = e
                file.delete()
            }
        }
        throw lastFailure ?: IllegalStateException("нет сервера обновлений")
    }

    /** Removes APKs left by a download or install that the process did not finish (killed, swiped away). */
    internal fun deleteStaleDownloads(cacheDir: File, now: Long) {
        cacheDir.listFiles { f -> f.isFile && f.name.startsWith(DOWNLOAD_PREFIX) && f.name.endsWith(".apk") }
            ?.filter { now - it.lastModified() > STALE_DOWNLOAD_MS }
            ?.forEach { it.delete() }
    }

    /** Hands the APK to the system installer; it shows its own "Update?" sheet via [InstallResult]. */
    @Synchronized
    fun install(c: Context, apk: File, version: Int) {
        val pi = c.packageManager.packageInstaller
        val prefs = installPrefs(c)
        val previousId = prefs.getInt(INSTALL_SESSION, -1)
        check(previousId < 0 || pi.getSessionInfo(previousId) == null) { "update already in progress" }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(c.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val id = pi.createSession(params)
        try {
            pi.openSession(id).use { s ->
                apk.inputStream().use { input ->
                    s.openWrite("fixer.apk", 0, apk.length()).use { out ->
                        input.copyTo(out)
                        s.fsync(out)
                    }
                }
                val done = PendingIntent.getBroadcast(
                    c, id, Intent(c, InstallResult::class.java).setAction(ACTION_INSTALL_RESULT),
                    PendingIntent.FLAG_MUTABLE,
                )
                // Commit to disk before Android can replace this process.
                check(prefs.edit().putInt(INSTALL_SESSION, id).putInt(INSTALL_VERSION, version).commit())
                s.commit(done.intentSender)
            }
        } catch (e: Exception) {
            if (prefs.getInt(INSTALL_SESSION, -1) == id) prefs.edit().clear().apply()
            runCatching { pi.abandonSession(id) }
            throw e
        }
    }

    private fun installPrefs(c: Context) = c.getSharedPreferences(INSTALL_PREFS, Context.MODE_PRIVATE)

    fun pendingSession(c: Context): Int? {
        val id = installPrefs(c).getInt(INSTALL_SESSION, -1)
        if (id < 0) return null
        val info = c.packageManager.packageInstaller.getSessionInfo(id) ?: return null
        return id.takeIf { info.appPackageName == c.packageName && info.installerPackageName == c.packageName }
    }

    @Synchronized
    fun cancelInstall(c: Context, expectedSession: Int) {
        // A confirmation/failure may have completed or a new session may have begun.
        if (pendingSession(c) == expectedSession) {
            c.packageManager.packageInstaller.abandonSession(expectedSession)
        }
    }

    fun resumeConfirmation(activity: Activity): Boolean {
        val open = confirmation ?: return false
        confirmation = null
        UpdateMonitor.clearConfirmation(activity)
        return try {
            open.send()
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        }
    }

    private fun openConnection(url: URL): HttpsURLConnection = url.openConnection() as HttpsURLConnection

    private fun fetch(
        destination: URL,
        limit: Long,
        output: OutputStream,
        connect: (URL) -> HttpsURLConnection,
        progress: ((Int) -> Unit)? = null,
    ) {
        var url = destination
        repeat(6) {
            if (url.protocol != "https") throw ProtocolException("сервер перенаправил на адрес без HTTPS")
            val connection = connect(url)
            try {
                connection.connectTimeout = 8_000
                connection.readTimeout = 15_000
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Accept-Encoding", "identity")

                val code = connection.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val location = connection.getHeaderField("Location")
                        ?: throw HttpException(code, "сервер не указал адрес перенаправления")
                    url = URL(url, location)
                    return@repeat
                }
                if (code != 200) throw HttpException(code, "сервер ответил $code")

                val total = connection.contentLengthLong
                check(total <= limit) { "файл слишком большой" }
                if (total > 0) progress?.invoke(0)
                var copied = 0L
                var lastPercent = 0
                connection.inputStream.use { input ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        check(copied <= limit) { "файл слишком большой" }
                        output.write(buffer, 0, count)
                        if (progress != null && total > 0) {
                            val percent = (copied * 100 / total).coerceAtMost(99).toInt()
                            if (percent != lastPercent) {
                                progress(percent)
                                lastPercent = percent
                            }
                        }
                    }
                }
                if (total >= 0 && copied != total) throw EOFException("получено $copied из $total байт")
                return
            } finally {
                connection.disconnect()
            }
        }
        throw ProtocolException("слишком много перенаправлений")
    }

    /** The installer's answer: its confirmation sheet first, then success or an error. */
    class InstallResult : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_MY_PACKAGE_REPLACED -> {
                    UpdateMonitor.schedule(c)
                    UpdateMonitor.clearAvailable(c)
                    UpdateMonitor.clearConfirmation(c)
                    complete(c, ownInstall = installedByFixer(c))
                    return
                }
                UpdateMonitor.ACTION_DISMISS -> {
                    val version = i.getIntExtra(UpdateMonitor.EXTRA_VERSION, 0)
                    if (version > 0) UpdateMonitor.defer(c, version)
                    return
                }
                ACTION_INSTALL_RESULT -> Unit
                else -> return
            }
            val prefs = installPrefs(c)
            val id = i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
            val version = prefs.getInt(INSTALL_VERSION, 0)
            if (id < 0 || id != prefs.getInt(INSTALL_SESSION, -1) || version <= 0) return

            when (val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    val open = PendingIntent.getActivity(
                        c, id, confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    confirmation = open
                    if (!UpdateActivity.confirmIfVisible()) UpdateMonitor.showConfirmation(c, open)
                }
                PackageInstaller.STATUS_SUCCESS -> complete(c, ownInstall = true)
                else -> {
                    prefs.edit().clear().apply()
                    confirmation?.cancel()
                    confirmation = null
                    UpdateMonitor.clearConfirmation(c)
                    val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    Log.w(TAG, "update install: status=$status $msg")
                    UpdateActivity.installFailed(c, version, status == PackageInstaller.STATUS_FAILURE_ABORTED)
                }
            }
        }

        private fun complete(c: Context, ownInstall: Boolean) {
            val prefs = installPrefs(c)
            val version = prefs.getInt(INSTALL_VERSION, 0)
            if (version <= 0 || !ownInstall || UpdateMonitor.installedVersion(c) != version.toLong()) return
            prefs.edit().clear().apply()
            UpdateMonitor.clearAvailable(c)
            UpdateMonitor.clearConfirmation(c)
            UpdateMonitor.showInstalled(c)
        }

        @Suppress("DEPRECATION")
        private fun installedByFixer(c: Context): Boolean = if (Build.VERSION.SDK_INT >= 30) {
            c.packageManager.getInstallSourceInfo(c.packageName).initiatingPackageName == c.packageName
        } else {
            c.packageManager.getInstallerPackageName(c.packageName) == c.packageName
        }
    }
}
