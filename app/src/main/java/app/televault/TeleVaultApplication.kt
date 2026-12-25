package app.televault

import android.app.Application
import app.televault.backup.BackupNotifications
import app.televault.backup.BackupScheduler
import app.televault.backup.ManualUploadScheduler
import app.televault.core.Diagnostics

class TeleVaultApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        BackupNotifications.ensureChannel(this)
        // Restore the Auto Backup plan if WorkManager lost it (force-stop,
        // app update). KEEP policy: an existing plan keeps its timer.
        // WorkManager itself reschedules after phone restart.
        runCatching { BackupScheduler.refresh(this) }
            .onFailure { Diagnostics.log("backup", "scheduler refresh failed: ${it.message}") }
        // Persisted manual-upload queues (1.0.14): files queued
        // before a kill/restart finish by themselves; a paused
        // queue stays paused until the user resumes it.
        runCatching { ManualUploadScheduler.resumePersistedQueues(this) }
            .onFailure {
                Diagnostics.log(
                    "upload", "manual queue resume failed: ${it.message}",
                )
            }
    }
}
