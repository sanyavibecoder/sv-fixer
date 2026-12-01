package com.october.fixer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import android.util.Log

/** Shares an in-flight request between the activity and Android's periodic job. */
object UpdateMonitor {
    private const val CHECK_INTERVAL = 6 * 3600_000L
    // JobScheduler may run a periodic job up to its flex window early; a full-interval gate would skip that run.
    private const val MIN_CHECK_GAP = CHECK_INTERVAL - 30 * 60_000L
    private const val REMINDER_INTERVAL = 24 * 3600_000L
    private const val JOB_ID = 451
    private const val CHANNEL = "fixer_updates"
    private const val AVAILABLE = 3
    private const val INSTALLED = 4
    private const val CONFIRM = 5
    private const val KEY_LAST_CHECK = "update_last_check"
    private const val KEY_LATER = "update_later"
    private const val KEY_LATER_AT = "update_later_at"
    internal const val ACTION_DISMISS = "com.october.fixer.UPDATE_DISMISSED"
    internal const val EXTRA_VERSION = "update_version"

    private val callbacks = mutableListOf<(Updater.CheckResult) -> Unit>()
    private fun prefs(c: Context) = c.getSharedPreferences(FixVpnService.PREFS, Context.MODE_PRIVATE)

    fun schedule(c: Context) {
        val scheduler = c.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(c, CheckJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(CHECK_INTERVAL)
            .setPersisted(true)
            .build()
        if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) Log.w("Fixer", "Could not schedule update checks")
    }

    /** Called on the main thread. Foreground requests bypass the background interval. */
    fun check(c: Context, skipInterval: Boolean = false, done: (Updater.CheckResult) -> Unit): Boolean {
        val app = c.applicationContext
        if (!skipInterval) {
            val prefs = prefs(app)
            val now = System.currentTimeMillis()
            val lastCheck = prefs.getLong(KEY_LAST_CHECK, 0)
            if (now - lastCheck in 0 until MIN_CHECK_GAP) return false
            prefs.edit().putLong(KEY_LAST_CHECK, now).apply()
        }
        if (callbacks.isNotEmpty()) {
            callbacks += done
            return true
        }
        callbacks += done
        Thread({
            val result = Updater.check(installedVersion(app).toInt())
            Handler(Looper.getMainLooper()).post {
                val waiting = callbacks.toList()
                callbacks.clear()
                if (result == Updater.CheckResult.Current) clearAvailable(app)
                waiting.forEach { it(result) }
            }
        }, "update-check").start()
        return true
    }

    fun installedVersion(c: Context) = c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode

    fun isDeferred(c: Context, code: Int): Boolean {
        val prefs = prefs(c)
        return prefs.getInt(KEY_LATER, 0) == code &&
            System.currentTimeMillis() - prefs.getLong(KEY_LATER_AT, 0) in 0 until REMINDER_INTERVAL
    }

    fun defer(c: Context, code: Int) {
        prefs(c).edit().putInt(KEY_LATER, code).putLong(KEY_LATER_AT, System.currentTimeMillis()).apply()
    }

    private fun availableManager(c: Context): NotificationManager? {
        val manager = c.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, c.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        return manager.takeIf {
            it.areNotificationsEnabled() && it.getNotificationChannel(CHANNEL).importance != NotificationManager.IMPORTANCE_NONE
        }
    }

    fun announce(c: Context, release: Updater.Release): Boolean {
        val manager = availableManager(c) ?: return false
        val details = updateIntent(c, release, start = false)
        val update = updateIntent(c, release, start = true)
        val dismiss = PendingIntent.getBroadcast(
            c, release.code, Intent(c, Updater.InstallResult::class.java)
                .setAction(ACTION_DISMISS).putExtra(EXTRA_VERSION, release.code),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return post(manager, AVAILABLE, notification(c, R.string.update_available_title, update)
            .setContentText(c.getString(R.string.update_available_description, release.name))
            .setContentIntent(details)
            .setDeleteIntent(dismiss)
            .addAction(action(c, R.string.update_go, update)))
    }

    private fun updateIntent(c: Context, release: Updater.Release, start: Boolean): PendingIntent {
        val activity = UpdateActivity.offer(c, release, start).setIdentifier(release.sha256)
        return PendingIntent.getActivity(
            c, release.code, activity.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun showConfirmation(c: Context, open: PendingIntent): Boolean {
        val manager = availableManager(c) ?: return false
        return post(manager, CONFIRM, notification(c, R.string.update_install_title, open)
            .setContentText(c.getString(R.string.update_install_confirm)))
    }

    fun showInstalled(c: Context) {
        val manager = availableManager(c) ?: return
        val open = PendingIntent.getActivity(
            c, INSTALLED, Intent.makeRestartActivityTask(ComponentName(c, MainActivity::class.java)),
            PendingIntent.FLAG_IMMUTABLE,
        )
        post(manager, INSTALLED, notification(c, R.string.update_installed, open)
            .addAction(action(c, R.string.update_open, open)))
    }

    private fun notification(c: Context, title: Int, open: PendingIntent) = Notification.Builder(c, CHANNEL)
        .setSmallIcon(R.drawable.ic_shades)
        .setContentTitle(c.getString(title))
        .setContentIntent(open)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)

    private fun action(c: Context, label: Int, open: PendingIntent) =
        Notification.Action.Builder(Icon.createWithResource(c, R.drawable.ic_shades), c.getString(label), open).build()

    private fun post(manager: NotificationManager, id: Int, notification: Notification.Builder) = try {
        manager.notify(id, notification.build())
        true
    } catch (e: SecurityException) {
        Log.w("Fixer", "Update notifications are unavailable", e)
        false
    }

    fun clearAvailable(c: Context) = c.getSystemService(NotificationManager::class.java).cancel(AVAILABLE)
    fun clearConfirmation(c: Context) = c.getSystemService(NotificationManager::class.java).cancel(CONFIRM)
    fun clearInstalled(c: Context) = c.getSystemService(NotificationManager::class.java).cancel(INSTALLED)

    class CheckJob : JobService() {
        private var run: Any? = null

        override fun onStartJob(params: JobParameters): Boolean {
            Thread({ Updater.deleteStaleDownloads(cacheDir, System.currentTimeMillis()) }, "update-cleanup").start()
            if (availableManager(this) == null) return false
            val check = Any()
            run = check
            val started = UpdateMonitor.check(this) { result ->
                if (run !== check) return@check
                run = null
                if (result is Updater.CheckResult.Available && !isDeferred(this, result.release.code)) {
                    announce(this, result.release)
                }
                jobFinished(params, false)
            }
            if (!started) run = null
            return started
        }

        override fun onStopJob(params: JobParameters): Boolean {
            run = null
            return false
        }
    }
}
