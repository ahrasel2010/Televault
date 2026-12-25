package app.televault.backup

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import app.televault.core.Diagnostics

/**
 * Hourly, unconstrained due-check (1.0.6). It never uploads anything
 * itself: it refreshes every account's plan and due-checks each one,
 * queueing overdue backups under each account's own
 * network/charging constraints, one account after another. This exists because the daily
 * periodic work alone silently did not run for 9 days (flex window +
 * UNMETERED gating + HyperOS deferral + the app-start re-plan), with
 * nothing on screen saying why.
 */
class BackupWatchdogWorker(
    appContext: Context,
    params: WorkerParameters,
) : Worker(appContext, params) {
    override fun doWork(): Result {
        runCatching { BackupScheduler.refresh(applicationContext) }
            .onFailure {
                Diagnostics.log("backup", "watchdog check failed: ${it.message}")
            }
        return Result.success()
    }
}
