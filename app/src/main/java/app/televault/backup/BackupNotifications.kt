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
    const val MANUAL_UPLOAD_NOTIFICATION_ID = 4203
    const val MANUAL_UPLOAD_DONE_NOTIFICATION_ID = 4204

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

    // Distinct request codes per action so the three broadcast
    // PendingIntents never overwrite each other.
    private const val REQUEST_PAUSE = 42011
    private const val REQUEST_RESUME = 42012
    private const val REQUEST_CANCEL = 42013

    private fun actionIntent(
        context: Context,
        action: String,
        requestCode: Int,
    ): PendingIntent {
        // Explicit component: BackupActionReceiver is not exported,
        // so only this app's own PendingIntents can reach it.
        val intent = Intent(context, BackupActionReceiver::class.java)
            .setAction(action)
        return PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE,
        )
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
        // The message carries the flood-wait countdown + resume
        // time (1.0.14); showing only the file name hid it, so
        // the notification said nothing while Telegram made the
        // backup wait. File name stays, message follows it.
        val text = when {
            state.message.isBlank() -> state.currentFileName
            state.currentFileName.isBlank() -> state.message
            else -> "${state.currentFileName} — ${state.message}"
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(
                state.totalToDo.coerceAtLeast(0),
                state.finishedThisRun.coerceAtMost(state.totalToDo.coerceAtLeast(0)),
                state.totalToDo <= 0,
            )
        // Pause/Resume + Cancel straight from the notification
        // (0.5.2), handled by BackupActionReceiver with exactly the
        // same logic as the in-app buttons.
        if (state.paused) {
            builder.addAction(
                android.R.drawable.ic_media_play,
                "Resume",
                actionIntent(
                    context,
                    BackupActionReceiver.ACTION_RESUME,
                    REQUEST_RESUME,
                ),
            )
        } else {
            builder.addAction(
                android.R.drawable.ic_media_pause,
                "Pause",
                actionIntent(
                    context,
                    BackupActionReceiver.ACTION_PAUSE,
                    REQUEST_PAUSE,
                ),
            )
        }
        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Cancel",
            actionIntent(
                context,
                BackupActionReceiver.ACTION_CANCEL,
                REQUEST_CANCEL,
            ),
        )
        return builder.build()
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

    // ---- Manual upload queue (1.0.14) ----

    private fun manualActionIntent(
        context: Context,
        action: String,
        requestCode: Int,
        slotId: String,
    ): PendingIntent {
        val intent = Intent(context, BackupActionReceiver::class.java)
            .setAction(action)
            .putExtra(BackupActionReceiver.EXTRA_SLOT, slotId)
            // Distinct data per slot+action so PendingIntents for
            // two accounts never overwrite each other.
            .setData(android.net.Uri.parse("televault://manual/$slotId/$action"))
        return PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * Ongoing manual-upload notification: queue count, current
     * file, and the flood-wait countdown/resume time when Telegram
     * rate-limits, with Pause/Resume + Cancel that work during
     * the wait too.
     */
    fun manualUploadNotification(
        context: Context,
        slotId: String,
        title: String,
        text: String,
        paused: Boolean,
    ): Notification {
        ensureChannel(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (paused) {
            builder.addAction(
                android.R.drawable.ic_media_play,
                "Resume",
                manualActionIntent(
                    context,
                    BackupActionReceiver.ACTION_MANUAL_RESUME,
                    42032,
                    slotId,
                ),
            )
        } else {
            builder.addAction(
                android.R.drawable.ic_media_pause,
                "Pause",
                manualActionIntent(
                    context,
                    BackupActionReceiver.ACTION_MANUAL_PAUSE,
                    42031,
                    slotId,
                ),
            )
        }
        builder.addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Cancel",
            manualActionIntent(
                context,
                BackupActionReceiver.ACTION_MANUAL_CANCEL,
                42033,
                slotId,
            ),
        )
        return builder.build()
    }

    fun showManualUpload(
        context: Context,
        slotId: String,
        title: String,
        text: String,
        paused: Boolean,
    ) {
        ensureChannel(context)
        context.getSystemService(NotificationManager::class.java)?.notify(
            MANUAL_UPLOAD_NOTIFICATION_ID,
            manualUploadNotification(context, slotId, title, text, paused),
        )
    }

    fun clearManualUpload(context: Context) {
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(MANUAL_UPLOAD_NOTIFICATION_ID)
    }

    fun showManualUploadDone(context: Context, summary: String) {
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle("TeleVault upload")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setContentIntent(openAppIntent(context))
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java)
            ?.notify(MANUAL_UPLOAD_DONE_NOTIFICATION_ID, notification)
    }
}
