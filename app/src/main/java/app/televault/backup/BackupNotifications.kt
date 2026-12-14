package app.televault.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.televault.MainActivity
import app.televault.R

/**
 * Backup notifications: ongoing progress (foreground service) and a short
 * completion summary. Without POST_NOTIFICATIONS permission these are
 * silently skipped by Android — backup itself still runs.
 */
object BackupNotifications {
    const val CHANNEL_ID = "auto_backup"
    const val PROGRESS_NOTIFICATION_ID = 4201
    const val DONE_NOTIFICATION_ID = 4202

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Auto Backup",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Progress of photo and video backup to Telegram"
                },
            )
        }
    }

    private fun openAppIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun progressNotification(context: Context, state: BackupProgressState): Notification {
        ensureChannel(context)
        val title = when {
            state.paused -> "TeleVault backup paused"
            state.totalToDo > 0 ->
                "Backing up ${minOf(state.finishedThisRun + 1, state.totalToDo)} of ${state.totalToDo}"
            else -> "TeleVault backup"
        }
        val text = state.currentFileName.ifBlank { state.message }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(
                state.totalToDo.coerceAtLeast(0),
                state.finishedThisRun.coerceAtMost(state.totalToDo.coerceAtLeast(0)),
                state.totalToDo <= 0,
            )
            .build()
    }

    fun showProgress(context: Context, state: BackupProgressState) {
        ensureChannel(context)
        context.getSystemService(NotificationManager::class.java)
            ?.notify(PROGRESS_NOTIFICATION_ID, progressNotification(context, state))
    }

    fun showDone(context: Context, summary: String) {
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle("TeleVault backup")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setContentIntent(openAppIntent(context))
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java)
            ?.notify(DONE_NOTIFICATION_ID, notification)
    }

    fun clearProgress(context: Context) {
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(PROGRESS_NOTIFICATION_ID)
    }
}
