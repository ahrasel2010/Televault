package app.televault.backup

import android.content.Context
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import app.televault.core.BackupLogic
import app.televault.core.BackupNetwork
import app.televault.core.BackupSchedule
import app.televault.core.Diagnostics
import app.televault.data.BackupSettings
import app.televault.data.BackupSettingsStore
import java.util.concurrent.TimeUnit

/**
 * Schedules Auto Backup with WorkManager.
 *
 * - Periodic work carries the schedule + constraints (network, charging).
 *   If the conditions are not met at the due time, WorkManager does not
 *   drop the run: it waits and runs when they are met.
 * - WorkManager survives app kill and phone restart by itself (it keeps
 *   its own boot receiver), so no RECEIVE_BOOT_COMPLETED handling is
 *   needed in the app.
 * - "Immediately" = 15-minute periodic check (WorkManager minimum) plus,
 *   while the app process is alive, a MediaStore content observer that
 *   enqueues a run shortly after new photos/videos appear.
 * - "Mobile data only" has no WorkManager constraint: the request uses
 *   CONNECTED and the worker checks the transport itself, retrying later
 *   when Wi-Fi is active instead.
 */
object BackupScheduler {
    const val PERIODIC_WORK_NAME = "televault-auto-backup"
    const val NOW_WORK_NAME = "televault-backup-now"
    const val INPUT_MANUAL = "manual"

    private var observer: ContentObserver? = null
    private var observerHandler: Handler? = null
    private var pendingObserverRun: Runnable? = null

    private fun constraints(settings: BackupSettings, manual: Boolean): Constraints {
        val networkType = when (settings.network) {
            // UNMETERED = Wi-Fi/Ethernet that is not marked metered.
            BackupNetwork.WifiOnly -> NetworkType.UNMETERED
            BackupNetwork.MobileOnly, BackupNetwork.Any -> NetworkType.CONNECTED
        }
        return Constraints.Builder()
            .setRequiredNetworkType(networkType)
            // "Back up now" is an explicit user action: it bypasses the
            // schedule and charging rule, but never the network choice
            // (that choice protects the user's data plan).
            .setRequiresCharging(settings.chargingOnly && !manual)
            .build()
    }

    /**
     * Applies [settings]. [resetTimer] = true when the user changed the
     * schedule/conditions (the next run is re-planned from now); false on
     * app start, where an existing periodic plan must keep its timer
     * instead of being pushed back on every app open.
     */
    fun apply(context: Context, settings: BackupSettings, resetTimer: Boolean) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        if (!settings.enabled) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            unregisterObserver(context)
            Diagnostics.log("backup", "auto backup off; periodic work cancelled")
            return
        }
        val intervalMs = BackupLogic.periodicIntervalMs(settings.schedule)
        val flexMs = BackupLogic.flexIntervalMs(settings.schedule)
        val builder = PeriodicWorkRequestBuilder<BackupWorker>(
            intervalMs, TimeUnit.MILLISECONDS,
            // Flex must be > 0 and < interval; 0 means "no flex".
            if (flexMs > 0) flexMs else intervalMs - 1, TimeUnit.MILLISECONDS,
        )
            .setConstraints(constraints(settings, manual = false))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .addTag(PERIODIC_WORK_NAME)
        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            // UPDATE applies new interval/constraints (including
            // after a backup-target change) without cancelling a
            // run that is already executing.
            ExistingPeriodicWorkPolicy.UPDATE,
            builder.build(),
        )
        if (settings.schedule == BackupSchedule.Immediately) {
            registerObserver(context)
        } else {
            unregisterObserver(context)
        }
        Diagnostics.log(
            "backup",
            "scheduled: ${settings.schedule.label}, ${settings.network.label}, " +
                "chargingOnly=${settings.chargingOnly}, resetTimer=$resetTimer",
        )
    }

    /** App-start refresh: restore the plan if WorkManager lost it (force-stop etc.). */
    fun refresh(context: Context) {
        val settings = BackupSettingsStore.get(context).refresh()
        apply(context, settings, resetTimer = false)
    }

    /**
     * "Back up now" / observer-triggered run. Observer runs KEEP
     * (never two at once). A manual tap REPLACEs merely-queued work
     * (so it is never dropped behind a run waiting for charging),
     * but APPENDs behind a run that is actually executing: REPLACE
     * there cancelled the live worker, and the replacement then
     * found the run guard still held and silently did nothing.
     */
    fun backUpNow(context: Context, manual: Boolean = true) {
        val settings = BackupSettingsStore.get(context).refresh()
        if (!manual && !settings.enabled) return
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(constraints(settings, manual = manual))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            // Expedited work may not carry charging/battery constraints,
            // so only the manual run (which bypasses charging) is expedited.
            .apply {
                if (manual) {
                    setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
            }
            .setInputData(workDataOf(INPUT_MANUAL to manual))
            .addTag(NOW_WORK_NAME)
            .build()
        val policy = when {
            !manual -> ExistingWorkPolicy.KEEP
            BackupProgress.state.value.running ->
                ExistingWorkPolicy.APPEND_OR_REPLACE
            else -> ExistingWorkPolicy.REPLACE
        }
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(NOW_WORK_NAME, policy, request)
        Diagnostics.log("backup", "one-time backup enqueued (manual=$manual)")
    }

    /** Turning backup off also stops a running backup. */
    fun cancelAll(context: Context) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
        workManager.cancelUniqueWork(NOW_WORK_NAME)
        BackupProgress.cancelRequested.set(true)
        unregisterObserver(context)
    }

    // ---- "Immediately": react to new media while the process is alive ----

    private fun registerObserver(context: Context) {
        if (observer != null) return
        val appContext = context.applicationContext
        val handler = Handler(Looper.getMainLooper())
        val contentObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                // Debounce: a burst of photos becomes one backup run,
                // and the file is finished writing before we read it.
                pendingObserverRun?.let { handler.removeCallbacks(it) }
                val runnable = Runnable {
                    val settings = BackupSettingsStore.get(appContext).refresh()
                    if (settings.enabled &&
                        settings.schedule == BackupSchedule.Immediately
                    ) {
                        backUpNow(appContext, manual = false)
                    }
                }
                pendingObserverRun = runnable
                handler.postDelayed(runnable, OBSERVER_DEBOUNCE_MS)
            }
        }
        runCatching {
            appContext.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, contentObserver,
            )
            appContext.contentResolver.registerContentObserver(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, contentObserver,
            )
            observer = contentObserver
            observerHandler = handler
            Diagnostics.log("backup", "media observer registered (Immediately schedule)")
        }.onFailure {
            Diagnostics.log("backup", "media observer failed: ${it.message}")
        }
    }

    private fun unregisterObserver(context: Context) {
        val current = observer ?: return
        runCatching { context.applicationContext.contentResolver.unregisterContentObserver(current) }
        pendingObserverRun?.let { observerHandler?.removeCallbacks(it) }
        pendingObserverRun = null
        observer = null
        observerHandler = null
    }

    /**
     * Current transports: (isWifiOrEthernet, isMobile). With a VPN
     * active the default network reports only TRANSPORT_VPN, so the
     * underlying physical networks are checked too - otherwise Auto
     * Backup would never run while a VPN is on.
     */
    fun currentTransports(context: Context): Pair<Boolean, Boolean> {
        val manager = context.getSystemService(ConnectivityManager::class.java)
            ?: return false to false
        val networks = LinkedHashSet<android.net.Network>()
        manager.activeNetwork?.let { networks.add(it) }
        // The physical network under a VPN also appears here.
        runCatching { networks.addAll(manager.allNetworks) }
        var wifi = false
        var mobile = false
        for (network in networks) {
            val caps = manager.getNetworkCapabilities(network) ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                continue
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) {
                wifi = true
            }
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                mobile = true
            }
        }
        return wifi to mobile
    }

    private const val OBSERVER_DEBOUNCE_MS = 30_000L
}
