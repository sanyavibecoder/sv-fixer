package com.october.fixer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock

internal class YoutubeMeasurementNotification private constructor(
    private val context: Context,
    private val manager: NotificationManager,
    private val tag: String,
) {
    private val openFixer = PendingIntent.getActivity(
        context,
        OPEN_REQUEST,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    fun finish(interrupted: Boolean) {
        val title = if (interrupted) R.string.help_youtube_measurement_interrupted else R.string.help_youtube_measurement_finished
        post(builder(title, R.string.help_youtube_return).setTimeoutAfter(RESULT_TIMEOUT_MS).build())
    }

    fun cancel() = manager.cancel(tag, ID)

    private fun builder(title: Int, message: Int): Notification.Builder {
        val text = context.getString(message)
        return Notification.Builder(context, CHANNEL)
            .setContentTitle(context.getString(title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_shades)
            .setContentIntent(openFixer)
            .setOnlyAlertOnce(true)
    }

    private fun post(notification: Notification): Boolean = try {
        manager.notify(tag, ID, notification)
        true
    } catch (_: SecurityException) {
        false
    }

    companion object {
        private const val CHANNEL = "youtube_measurement"
        private const val ID = 1
        private const val OPEN_REQUEST = 7410
        private const val RESULT_TIMEOUT_MS = 5 * 60 * 1000L

        fun canShow(context: Context) = canShow(context.getSystemService(NotificationManager::class.java))

        private fun canShow(manager: NotificationManager) = manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

        fun start(context: Context, runId: String, deadline: Long, runningMessage: Int): YoutubeMeasurementNotification? {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return null
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!canShow(manager)) return null
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.help_youtube_measurement_channel), NotificationManager.IMPORTANCE_HIGH)
                    .apply { setSound(null, null) },
            )
            val timer = YoutubeMeasurementNotification(context, manager, "youtube_measurement:" + runId)
            val notification = timer.builder(R.string.help_youtube_measurement_title, runningMessage)
                .setWhen(System.currentTimeMillis() + remaining)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .setOngoing(true)
                .setTimeoutAfter(remaining + 5_000L)
                .build()
            return timer.takeIf { it.post(notification) }
        }
    }
}
