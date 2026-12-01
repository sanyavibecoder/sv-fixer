package com.october.fixer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.lang.ref.WeakReference

/** Opened only by Fixer or its immutable notification intents. */
class UpdateActivity : Activity() {
    private enum class Phase { OFFER, DOWNLOADING, READY, PERMISSION, INSTALLING }

    // Retain an in-flight transfer when the activity is recreated by a configuration change.
    private class Attempt(val release: Updater.Release) {
        var phase = Phase.OFFER
        var progress = -1
        var message = 0
        var apk: File? = null
        var staging = false
        var changed: (() -> Unit)? = null
    }

    private lateinit var attempt: Attempt
    private var startDownload = false
    private lateinit var title: TextView
    private lateinit var go: TextView
    private lateinit var later: TextView
    private lateinit var notes: TextView
    private lateinit var progressBar: ProgressBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val release = intent.extras?.let(::readRelease)
        if (release == null) {
            finish()
            return
        }
        if (UpdateMonitor.installedVersion(this) >= release.code) {
            leave()
            return
        }
        val retained = lastNonConfigurationInstance as? Attempt
        attempt = retained ?: Attempt(release).apply {
            apk = savedInstanceState?.getString(STATE_APK)?.let { File(cacheDir, it) }?.takeIf(File::isFile)
            message = savedInstanceState?.getInt(STATE_MESSAGE) ?: 0
            phase = when {
                Updater.pendingSession(this@UpdateActivity) != null -> Phase.INSTALLING
                apk != null && savedInstanceState?.getBoolean(STATE_PERMISSION) == true -> Phase.PERMISSION
                apk != null && savedInstanceState?.getBoolean(STATE_CONTINUE) == true -> Phase.READY
                else -> Phase.OFFER
            }
        }
        startDownload = retained == null && attempt.phase == Phase.OFFER &&
            (savedInstanceState?.getBoolean(STATE_CONTINUE) ?: (intent.action == ACTION_DOWNLOAD))
        setContentView(R.layout.dialog_update)
        window.setLayout(
            resources.displayMetrics.widthPixels - (40 * resources.displayMetrics.density).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        setFinishOnTouchOutside(false)
        title = findViewById(R.id.updateTitle)
        go = findViewById(R.id.updateGo)
        later = findViewById(R.id.updateLater)
        notes = findViewById(R.id.updateNotes)
        progressBar = findViewById(R.id.updateProgress)
        go.setOnClickListener {
            if (!canLeave()) return@setOnClickListener
            when (attempt.phase) {
                Phase.OFFER -> if (attempt.apk?.isFile == true) continueInstall() else download()
                Phase.INSTALLING -> cancelInstall()
                else -> Unit
            }
        }
        later.setOnClickListener {
            UpdateMonitor.defer(this, attempt.release.code)
            UpdateMonitor.clearAvailable(this)
            leave()
        }
        attempt.changed = ::refresh
        refresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!::attempt.isInitialized || attempt.phase != Phase.OFFER || attempt.staging) return
        val release = intent.extras?.let(::readRelease) ?: return
        if (UpdateMonitor.installedVersion(this) >= release.code) return
        val previous = attempt.release
        if (release.code != previous.code || release.sha256 != previous.sha256 || release.apk != previous.apk) {
            attempt.apk?.delete()
            attempt = Attempt(release).apply { changed = ::refresh }
        }
        setIntent(intent)
        startDownload = intent.action == ACTION_DOWNLOAD
    }

    override fun onResume() {
        super.onResume()
        if (!::attempt.isInitialized) return
        active = WeakReference(this)
        if (startDownload) {
            startDownload = false
            if (attempt.apk?.isFile == true) continueInstall() else download()
        }
        if (attempt.phase == Phase.PERMISSION && packageManager.canRequestPackageInstalls()) {
            attempt.phase = Phase.READY
        }
        refresh()
        Updater.resumeConfirmation(this)
        if (attempt.phase == Phase.INSTALLING && !attempt.staging &&
            Updater.pendingSession(this) == null
        ) {
            installEnded(attempt.release.code, aborted = true)
        }
    }

    override fun onPause() {
        if (active?.get() === this) {
            active = null
        }
        super.onPause()
    }

    override fun onRetainNonConfigurationInstance(): Any? = if (::attempt.isInitialized) attempt else null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::attempt.isInitialized) return
        outState.putString(STATE_APK, attempt.apk?.name)
        outState.putInt(STATE_MESSAGE, attempt.message)
        outState.putBoolean(STATE_PERMISSION, attempt.phase == Phase.PERMISSION)
        outState.putBoolean(STATE_CONTINUE, attempt.phase == Phase.DOWNLOADING || attempt.phase == Phase.READY)
    }

    override fun onDestroy() {
        if (::attempt.isInitialized) {
            attempt.changed = null
            if (isFinishing) attempt.apk?.delete()
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_INSTALL_PERMISSION || !::attempt.isInitialized || attempt.phase != Phase.PERMISSION) return
        // Settings does not guarantee a result code. Read the actual permission instead.
        if (packageManager.canRequestPackageInstalls()) {
            attempt.phase = Phase.READY
        } else {
            attempt.phase = Phase.OFFER
            attempt.message = R.string.update_permission_denied
        }
        refresh()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (::attempt.isInitialized && canLeave()) leave()
    }

    private fun canLeave() = !attempt.staging &&
        (attempt.phase == Phase.OFFER || attempt.phase == Phase.INSTALLING)

    private fun leave() {
        if (isTaskRoot) startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun refresh() {
        if (attempt.phase == Phase.READY && active?.get() === this) {
            continueInstall()
            return
        }
        val phase = attempt.phase
        val progress = attempt.progress
        title.text = getString(R.string.update_release_title, attempt.release.name)
        progressBar.visibility = if (phase == Phase.DOWNLOADING) View.VISIBLE else View.GONE
        progressBar.isIndeterminate = progress < 0
        if (progress >= 0) progressBar.progress = progress
        go.isEnabled = canLeave()
        later.visibility = if (canLeave()) View.VISIBLE else View.GONE
        go.text = when (phase) {
            Phase.DOWNLOADING -> if (progress < 0) getString(R.string.update_downloading)
                else getString(R.string.update_download_percent, progress)
            Phase.PERMISSION -> getString(R.string.update_allow_install)
            Phase.READY -> getString(R.string.update_install_title)
            Phase.INSTALLING -> getString(if (attempt.staging) R.string.update_install_title else R.string.update_install_cancel)
            Phase.OFFER -> getString(when {
                attempt.apk != null && !packageManager.canRequestPackageInstalls() -> R.string.update_allow_install
                attempt.message != 0 -> R.string.update_retry
                else -> R.string.update_go
            })
        }
        notes.text = when {
            attempt.message != 0 -> getString(attempt.message)
            phase == Phase.INSTALLING -> getString(R.string.update_install_confirm)
            else -> attempt.release.notes.ifEmpty { getString(R.string.update_notes_default) }
        }
    }

    private fun download() {
        UpdateMonitor.clearAvailable(this)
        val work = attempt
        val app = applicationContext
        work.phase = Phase.DOWNLOADING
        work.progress = -1
        work.message = 0
        refresh()
        Thread({
            try {
                val apk = Updater.download(app, work.release) { percent ->
                    main.post {
                        work.progress = percent
                        work.changed?.invoke()
                    }
                }
                main.post {
                    work.apk = apk
                    work.phase = Phase.READY
                    work.changed?.invoke()
                }
            } catch (e: Exception) {
                Log.w("Fixer", "Update download failed", e)
                main.post {
                    work.phase = Phase.OFFER
                    work.message = R.string.update_download_failed
                    work.changed?.invoke()
                }
            }
        }, "update-download").start()
    }

    @Suppress("DEPRECATION")
    private fun continueInstall() {
        val apk = attempt.apk?.takeIf(File::isFile)
        if (apk == null) {
            attempt.apk = null
            attempt.phase = Phase.OFFER
            download()
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            attempt.phase = Phase.PERMISSION
            attempt.message = R.string.update_permission_prompt
            try {
                startActivityForResult(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")),
                    REQ_INSTALL_PERMISSION,
                )
            } catch (e: RuntimeException) {
                Log.w("Fixer", "Could not open installation settings", e)
                attempt.phase = Phase.OFFER
                attempt.message = R.string.update_permission_unavailable
            }
            refresh()
            return
        }
        val work = attempt
        val app = applicationContext
        work.phase = Phase.INSTALLING
        work.message = 0
        work.staging = true
        refresh()
        Thread({
            try {
                Updater.install(app, apk, work.release.code)
                apk.delete()
                main.post { work.apk = null }
            } catch (e: Exception) {
                Log.w("Fixer", "Could not start installation", e)
                main.post {
                    work.phase = Phase.OFFER
                    work.message = R.string.update_install_failed
                    work.changed?.invoke()
                }
            } finally {
                main.post {
                    work.staging = false
                    work.changed?.invoke()
                }
            }
        }, "update-install").start()
    }

    private fun cancelInstall() {
        val session = Updater.pendingSession(this)
        val work = attempt
        if (session == null) {
            installEnded(work.release.code, aborted = true)
            return
        }
        val app = applicationContext
        work.staging = true
        refresh()
        Thread({
            val result = runCatching { Updater.cancelInstall(app, session) }
            main.post {
                work.staging = false
                if (work.phase == Phase.INSTALLING) {
                    if (result.isSuccess) {
                        work.phase = Phase.OFFER
                        work.message = R.string.update_install_aborted
                    } else {
                        Log.w("Fixer", "Could not cancel installation", result.exceptionOrNull())
                        work.message = R.string.update_install_cancel_failed
                    }
                }
                work.changed?.invoke()
            }
        }, "update-cancel").start()
    }

    private fun installEnded(version: Int, aborted: Boolean): Boolean {
        if (attempt.release.code != version || attempt.phase != Phase.INSTALLING) return false
        attempt.phase = Phase.OFFER
        attempt.message = if (aborted) R.string.update_install_aborted else R.string.update_install_failed
        refresh()
        return true
    }

    companion object {
        private const val ACTION_DOWNLOAD = "com.october.fixer.DOWNLOAD_UPDATE"
        private const val REQ_INSTALL_PERMISSION = 1
        private const val STATE_APK = "verified_file"
        private const val STATE_MESSAGE = "message"
        private const val STATE_PERMISSION = "awaiting_permission"
        private const val STATE_CONTINUE = "continue_update"
        private val main = Handler(Looper.getMainLooper())
        private var active: WeakReference<UpdateActivity>? = null

        fun offer(c: Context, release: Updater.Release, start: Boolean = false) = Intent(c, UpdateActivity::class.java)
            .setAction(if (start) ACTION_DOWNLOAD else null)
            .putExtra("code", release.code)
            .putExtra("name", release.name.take(100))
            .putExtra("apk", release.apk)
            .putExtra("sha", release.sha256)
            .putExtra("notes", release.notes.take(12_000))

        private fun readRelease(extras: Bundle): Updater.Release? {
            val code = extras.getInt("code")
            if (code <= 0) return null
            return Updater.Release(
                code, extras.getString("name") ?: return null, extras.getString("apk") ?: return null,
                extras.getString("sha") ?: return null, extras.getString("notes").orEmpty(),
            )
        }

        fun confirmIfVisible() = active?.get()?.let { Updater.resumeConfirmation(it) } ?: false

        fun installFailed(c: Context, version: Int, aborted: Boolean) {
            if (active?.get()?.installEnded(version, aborted) == true || aborted) return
            Toast.makeText(c, R.string.update_install_failed, Toast.LENGTH_LONG).show()
        }
    }
}
