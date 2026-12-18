package app.televault.face

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import app.televault.MainActivity
import app.televault.R
import app.televault.core.Diagnostics
import java.util.concurrent.TimeUnit

/**
 * Schedules the People face scan.
 *
 * The first (full) scan can be thousands of photos, so it runs only
 * while charging on an unmetered network (Wi-Fi), as agreed with the
 * user; WorkManager waits for those conditions instead of dropping
 * the run, and Room scanned_media rows make it resumable. Later
 * incremental scans (new photos after Auto Backup) are small, so
 * they only require the battery not to be low.
 *
 * Note the scan itself needs no network at all — detection and
 * embedding are on-device. The unmetered constraint on the first
 * scan is a battery/heat guard the user asked for, not an upload.
 */
object FaceScanScheduler {
    const val WORK_NAME = "televault-people-scan"
    const val INPUT_FULL = "full"

    /** First/full scan from the People screen (user tapped Scan). */
    fun scanNow(context: Context) {
        FaceScanPrefs.setEnabled(context, true)
        enqueue(context, full = true)
    }

    /**
     * Incremental scan after Auto Backup. No-op until the user has
     * turned People on with a first manual scan.
     */
    fun scanIncremental(context: Context) {
        if (!FaceScanPrefs.isEnabled(context)) return
        enqueue(context, full = false)
    }

    private fun enqueue(context: Context, full: Boolean) {
        val constraints = if (full) {
            Constraints.Builder()
                .setRequiresCharging(true)
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .build()
        } else {
            Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()
        }
        val request = OneTimeWorkRequestBuilder<FaceScanWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .setInputData(workDataOf(INPUT_FULL to full))
            .addTag(WORK_NAME)
            .build()
        // KEEP: never two scans at once; a queued/running scan already
        // picks up every unscanned photo, including new ones.
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        Diagnostics.log("people", "face scan enqueued (full=$full)")
    }

    fun pause() {
        FaceScanProgress.pauseRequested.set(true)
        FaceScanProgress.update { it.copy(paused = true) }
    }

    fun resume() {
        FaceScanProgress.pauseRequested.set(false)
        FaceScanProgress.update { it.copy(paused = false) }
    }

    /** Stops the scan; finished photos stay scanned (resumable). */
    fun cancel(context: Context) {
        FaceScanProgress.cancelRequested.set(true)
        FaceScanProgress.pauseRequested.set(false)
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork(WORK_NAME)
        FaceScanProgress.update {
            it.copy(running = false, paused = false, message = "Scan stopped.")
        }
    }
}

/** People scan notifications (progress + done), low importance. */
object FaceScanNotifications {
    const val CHANNEL_ID = "people_scan"
    const val PROGRESS_NOTIFICATION_ID = 4301
    const val DONE_NOTIFICATION_ID = 4302

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "People scan",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Grouping photos by face on this phone"
                },
            )
        }
    }

    private fun openAppIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun progressNotification(context: Context, state: FaceScanState): Notification {
        ensureChannel(context)
        val title = when {
            state.paused -> "People scan paused"
            state.totalToDo > 0 ->
                "Scanning photos ${minOf(state.finishedThisRun + 1, state.totalToDo)}" +
                    " of ${state.totalToDo}"
            else -> "People scan"
        }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle(title)
            .setContentText(state.message.ifBlank { "Grouping by face on this phone" })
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

    fun showProgress(context: Context, state: FaceScanState) {
        ensureChannel(context)
        context.getSystemService(NotificationManager::class.java)
            ?.notify(PROGRESS_NOTIFICATION_ID, progressNotification(context, state))
    }

    fun showDone(context: Context, summary: String) {
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_backup)
            .setContentTitle("People")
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
