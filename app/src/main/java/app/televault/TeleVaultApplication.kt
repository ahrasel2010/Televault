package app.televault

import android.app.Application
import app.televault.backup.BackupNotifications
import app.televault.backup.BackupScheduler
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
    }
}
