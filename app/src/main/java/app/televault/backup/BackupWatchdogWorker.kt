package app.televault.backup

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import app.televault.core.Diagnostics

/**
 * Hourly, unconstrained due-check (1.0.6). It never uploads anything
 * itself: it asks [BackupScheduler.checkDue] whether a scheduled run
 * is overdue, and that queues the real backup under the user's own
 * network/charging constraints. This exists because the daily
 * periodic work alone silently did not run for 9 days (flex window +
 * UNMETERED gating + HyperOS deferral + the app-start re-plan), with
 * nothing on screen saying why.
 */
class BackupWatchdogWorker(
    appContext: Context,
    params: WorkerParameters,
) : Worker(appContext, params) {
    override fun doWork(): Result {
        runCatching { BackupScheduler.checkDue(applicationContext, source = "watchdog") }
            .onFailure {
                Diagnostics.log("backup", "watchdog check failed: ${it.message}")
            }
        return Result.success()
    }
}
