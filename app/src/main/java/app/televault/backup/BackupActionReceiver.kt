package app.televault.backup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.televault.data.BackupSettingsStore
import app.televault.td.RepositoryProvider
import app.televault.td.TransferPhase

/**
 * Pause / Resume / Cancel actions on the Auto Backup progress
 * notification (0.5.2). Each action mirrors AppViewModel's
 * pauseBackup / resumeBackup / cancelBackup exactly, so the
 * notification buttons and the in-app buttons can never drift
 * apart in behaviour. Declared in the manifest with
 * exported=false and reached only through the explicit-component
 * PendingIntents BackupNotifications builds.
 */
class BackupActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        val repository = RepositoryProvider.get(appContext)
        // Act on the RUNNING backup's account, not whichever
        // account the UI happens to be on.
        val progress = BackupProgress.state.value
        val settingsStore = if (progress.running &&
            progress.slotId.isNotBlank()
        ) {
            BackupSettingsStore.get(appContext, progress.slotId)
        } else {
            BackupSettingsStore.get(appContext)
        }
        when (intent.action) {
            ACTION_PAUSE -> {
                settingsStore.update { it.copy(paused = true) }
                BackupProgress.pauseRequested.set(true)
                BackupProgress.update { it.copy(paused = true) }
                // Only the backup's own transfer pauses; a manual
                // upload running at the same time is never touched.
                if (repository.isBackupTransferActive()) {
                    repository.pauseUpload()
                }
            }
            ACTION_RESUME -> {
                settingsStore.update { it.copy(paused = false) }
                BackupProgress.pauseRequested.set(false)
                BackupProgress.update { it.copy(paused = false) }
                if (repository.isBackupTransferActive() ||
                    repository.transfer.value.phase == TransferPhase.Paused
                ) {
                    repository.resumeUpload()
                }
                // If no run is active (paused across a restart),
                // kick one.
                if (!BackupProgress.state.value.running &&
                    settingsStore.refresh().enabled
                ) {
                    BackupScheduler.backUpNow(
                        appContext, settingsStore.slotId, manual = true,
                    )
                }
            }
            ACTION_CANCEL -> {
                settingsStore.update { it.copy(paused = false) }
                BackupProgress.cancelRequested.set(true)
                BackupProgress.pauseRequested.set(false)
                BackupScheduler.cancelFloodWake(
                    appContext, settingsStore.slotId,
                )
                if (repository.isBackupTransferActive()) {
                    repository.cancelUpload()
                }
            }
            ACTION_MANUAL_PAUSE, ACTION_MANUAL_RESUME,
            ACTION_MANUAL_CANCEL -> {
                // Manual upload queue actions (1.0.14): same
                // pause/resume/cancel the transfer card offers,
                // working during a flood wait too. The slot rides
                // in the intent so one account's queue is never
                // paused/cancelled from another's notification.
                val slotId = intent.getStringExtra(EXTRA_SLOT)
                    ?.takeIf { it.isNotBlank() }
                    ?: repository.activeSlot.value
                when (intent.action) {
                    ACTION_MANUAL_PAUSE ->
                        repository.pauseManualUploads(slotId)
                    ACTION_MANUAL_RESUME ->
                        repository.resumeManualUploads(slotId)
                    else -> repository.cancelManualUploads(slotId)
                }
                return
            }
            else -> return
        }
        // Reflect the new state in the notification right away: a
        // paused worker may not tick again until resumed, so
        // without this the button would keep saying Pause.
        BackupNotifications.showProgress(
            appContext,
            BackupProgress.state.value,
        )
    }

    companion object {
        const val ACTION_PAUSE = "app.televault.action.BACKUP_PAUSE"
        const val ACTION_RESUME = "app.televault.action.BACKUP_RESUME"
        const val ACTION_CANCEL = "app.televault.action.BACKUP_CANCEL"
        const val ACTION_MANUAL_PAUSE =
            "app.televault.action.MANUAL_UPLOAD_PAUSE"
        const val ACTION_MANUAL_RESUME =
            "app.televault.action.MANUAL_UPLOAD_RESUME"
        const val ACTION_MANUAL_CANCEL =
            "app.televault.action.MANUAL_UPLOAD_CANCEL"
        const val EXTRA_SLOT = "slot_id"
    }
}
