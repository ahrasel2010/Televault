package app.televault.backup

import android.content.Context
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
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
import app.televault.data.AccountStore
import app.televault.data.BackupSettings
import app.televault.data.BackupSettingsStore
import java.util.concurrent.TimeUnit

/**
 * Schedules Auto Backup with WorkManager — PER ACCOUNT (1.0.11).
 *
 * Every account slot has its own settings (on/off, schedule,
 * network, charging, folders, last/next/attempt) and its own
 * periodic work; the account you are in backs up into itself.
 * Before 1.0.11 there was one "backup target" account: adding a
 * new account and configuring backup there edited the old
 * account's settings, showed its counts, and the run waited
 * forever for a switch back to the target.
 *
 * - One-time runs (due / Back up now / Immediately observer) for
 *   ALL accounts go through one WorkManager chain
 *   ([QUEUE_WORK_NAME], APPEND_OR_REPLACE), so due backups for
 *   several accounts run one after another, never in parallel and
 *   never into the wrong account. A queued-slot record stops
 *   repeated due-checks stacking duplicates for the same account.
 * - Periodic work carries each account's schedule + constraints.
 *   App-start refresh KEEPs existing timers (1.0.6: re-planning on
 *   every open pushed the daily run back forever); an hourly
 *   watchdog plus foreground checks evaluate "overdue?" for every
 *   account and queue a constrained one-time run.
 * - WorkManager survives app kill and phone restart by itself.
 * - "Immediately" = 15-minute periodic check plus a MediaStore
 *   observer while the process is alive.
 * - "Mobile data only" has no WorkManager constraint: CONNECTED
 *   plus the worker's own transport check.
 */
object BackupScheduler {
    // Pre-1.0.11 single-account work names, cancelled on refresh.
    private const val LEGACY_PERIODIC_WORK_NAME = "televault-auto-backup"
    private const val LEGACY_NOW_WORK_NAME = "televault-backup-now"
    private const val LEGACY_DUE_WORK_NAME = "televault-backup-due"
    const val QUEUE_WORK_NAME = "televault-backup-queue"
    const val WATCHDOG_WORK_NAME = "televault-backup-watchdog"
    const val INPUT_MANUAL = "manual"
    const val INPUT_SLOT = "slot_id"

    private const val QUEUE_PREFS = "televault_backup_queue"
    private const val KEY_QUEUED = "queued_slots"

    private var observer: ContentObserver? = null
    private var observerHandler: Handler? = null
    private var pendingObserverRun: Runnable? = null

    fun periodicWorkName(slotId: String) = "televault-auto-backup-$slotId"
    fun slotTag(slotId: String) = "televault-backup-slot-$slotId"

    // ---- queued-slot record (dedup across due-checks) ----

    @Synchronized
    private fun queuedMap(context: Context): MutableMap<String, Boolean> {
        val stored = context.applicationContext
            .getSharedPreferences(QUEUE_PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_QUEUED, emptySet()) ?: emptySet()
        return stored.mapNotNull { entry ->
            val slot = entry.substringBefore(':')
            if (slot.isBlank()) null else slot to (entry.endsWith(":1"))
        }.toMap().toMutableMap()
    }

    @Synchronized
    private fun saveQueued(context: Context, map: Map<String, Boolean>) {
        context.applicationContext
            .getSharedPreferences(QUEUE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(
                KEY_QUEUED,
                map.map { (slot, manual) -> "$slot:${if (manual) 1 else 0}" }
                    .toSet(),
            )
            .commit()
    }

    /** True when a run for [slotId] is already queued (manual flag). */
    fun queuedManual(context: Context, slotId: String): Boolean? =
        queuedMap(context)[slotId]

    @Synchronized
    fun markQueued(context: Context, slotId: String, manual: Boolean) {
        val map = queuedMap(context)
        map[slotId] = (map[slotId] ?: false) || manual
        saveQueued(context, map)
    }

    @Synchronized
    fun clearQueued(context: Context, slotId: String) {
        val map = queuedMap(context)
        if (map.remove(slotId) != null) saveQueued(context, map)
    }

    private fun constraints(settings: BackupSettings, manual: Boolean): Constraints {
        val networkType = when (settings.network) {
            BackupNetwork.WifiOnly -> NetworkType.UNMETERED
            BackupNetwork.MobileOnly, BackupNetwork.Any -> NetworkType.CONNECTED
        }
        return Constraints.Builder()
            .setRequiredNetworkType(networkType)
            // "Back up now" bypasses schedule and charging, never
            // the network choice (that protects the data plan).
            .setRequiresCharging(settings.chargingOnly && !manual)
            .build()
    }

    /**
     * Applies [settings] for [slotId]. [resetTimer] = true when the
     * user changed schedule/conditions; false on app start, where
     * the existing periodic plan keeps its timer (1.0.6).
     */
    fun apply(
        context: Context,
        slotId: String,
        settings: BackupSettings,
        resetTimer: Boolean,
    ) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        if (!settings.enabled) {
            workManager.cancelUniqueWork(periodicWorkName(slotId))
            Diagnostics.log(
                "backup",
                "auto backup off for $slotId; its periodic work cancelled",
            )
            refreshObserver(context)
            return
        }
        val intervalMs = BackupLogic.periodicIntervalMs(settings.schedule)
        val flexMs = BackupLogic.flexIntervalMs(settings.schedule)
        val builder = PeriodicWorkRequestBuilder<BackupWorker>(
            intervalMs, TimeUnit.MILLISECONDS,
            if (flexMs > 0) flexMs else intervalMs - 1, TimeUnit.MILLISECONDS,
        )
            .setConstraints(constraints(settings, manual = false))
            .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.MINUTES)
            .setInputData(
                workDataOf(INPUT_MANUAL to false, INPUT_SLOT to slotId),
            )
            .addTag(periodicWorkName(slotId))
            .addTag(slotTag(slotId))
        workManager.enqueueUniquePeriodicWork(
            periodicWorkName(slotId),
            if (resetTimer) {
                ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE
            } else {
                ExistingPeriodicWorkPolicy.KEEP
            },
            builder.build(),
        )
        ensureWatchdog(context)
        refreshObserver(context)
        Diagnostics.log(
            "backup",
            "scheduled $slotId: ${settings.schedule.label}, " +
                "${settings.network.label}, " +
                "chargingOnly=${settings.chargingOnly}, resetTimer=$resetTimer",
        )
        if (resetTimer) {
            // Conditions may have changed: drop this slot's queued
            // due run (queued under old constraints) and re-evaluate.
            // Other accounts' queued runs are untouched.
            if (queuedManual(context, slotId) == false) {
                workManager.cancelAllWorkByTag(slotTag(slotId))
                clearQueued(context, slotId)
                // The periodic plan was just re-enqueued above and
                // carries the same tag; re-apply it so the tag
                // cancel cannot kill the fresh plan.
                apply(context, slotId, settings, resetTimer = false)
            }
            checkDue(context, slotId, source = "settings-change")
        }
    }

    private fun ensureWatchdog(context: Context) {
        val watchdog = PeriodicWorkRequestBuilder<BackupWatchdogWorker>(
            1, TimeUnit.HOURS, 15, TimeUnit.MINUTES,
        )
            .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.MINUTES)
            .addTag(WATCHDOG_WORK_NAME)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniquePeriodicWork(
                WATCHDOG_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                watchdog,
            )
    }

    /** Due-check for every account (app start, foreground, watchdog). */
    fun checkDue(context: Context, source: String) {
        for (slotId in AccountStore.knownSlots(context)) {
            checkDue(context, slotId, source)
        }
    }

    /**
     * The overdue safety net for one account. If a run is due, a
     * constrained one-time run joins the shared queue (one account
     * after another); WorkManager fires it when this account's
     * network/charging conditions are met. Every decision is
     * logged with its reason.
     */
    fun checkDue(context: Context, slotId: String, source: String) {
        val settings = BackupSettingsStore.get(context, slotId).refresh()
        if (!settings.enabled) return
        val now = System.currentTimeMillis()
        val dueAt = BackupLogic.dueAtMs(settings.schedule, settings.lastRunFinishedMs)
        if (!BackupLogic.isDue(settings.schedule, settings.lastRunFinishedMs, now)) {
            Diagnostics.log(
                "backup",
                "due-check $slotId ($source): not due yet (dueAt=$dueAt)",
            )
            return
        }
        if (settings.paused) {
            Diagnostics.log(
                "backup", "due-check $slotId ($source): overdue but paused",
            )
            return
        }
        if (BackupProgress.state.value.running &&
            BackupProgress.state.value.slotId == slotId
        ) {
            Diagnostics.log(
                "backup", "due-check $slotId ($source): run already active",
            )
            return
        }
        if (queuedManual(context, slotId) != null) {
            Diagnostics.log(
                "backup", "due-check $slotId ($source): already queued",
            )
            return
        }
        if (!BackupLogic.autoAttemptAllowed(settings.lastAttemptMs, now)) {
            Diagnostics.log(
                "backup",
                "due-check $slotId ($source): overdue, last attempt " +
                    "${(now - settings.lastAttemptMs) / 60_000} min ago; " +
                    "waiting for the attempt gap",
            )
            return
        }
        val (isWifi, isMobile) = currentTransports(context)
        val waits = BackupLogic.waitingFor(
            network = settings.network,
            chargingOnly = settings.chargingOnly,
            paused = false,
            isWifi = isWifi,
            isMobile = isMobile,
            isCharging = isCharging(context),
        )
        enqueueRun(context, slotId, settings, manual = false)
        Diagnostics.log(
            "backup",
            "due-check $slotId ($source): OVERDUE since $dueAt; queued " +
                "(wifi=$isWifi mobile=$isMobile " +
                "charging=${isCharging(context)} " +
                "waitingFor=${waits.map { BackupLogic.waitLabel(it) }})",
        )
    }

    /** True while plugged in (charging or full on charger). */
    fun isCharging(context: Context): Boolean {
        val battery = context.applicationContext.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        ) ?: return false
        val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    /**
     * App-start / watchdog refresh: restore every account's plan
     * (KEEP timers), cancel pre-1.0.11 single-account work, then
     * due-check every account.
     */
    fun refresh(context: Context) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        workManager.cancelUniqueWork(LEGACY_PERIODIC_WORK_NAME)
        workManager.cancelUniqueWork(LEGACY_NOW_WORK_NAME)
        workManager.cancelUniqueWork(LEGACY_DUE_WORK_NAME)
        var anyEnabled = false
        for (slotId in AccountStore.knownSlots(context)) {
            val settings = BackupSettingsStore.get(context, slotId).refresh()
            if (settings.enabled) anyEnabled = true
            apply(context, slotId, settings, resetTimer = false)
        }
        if (anyEnabled) ensureWatchdog(context)
        refreshObserver(context)
        checkDue(context, source = "app-start")
    }

    private fun enqueueRun(
        context: Context,
        slotId: String,
        settings: BackupSettings,
        manual: Boolean,
    ): Boolean {
        if (!BackupLogic.shouldQueueBackup(queuedManual(context, slotId), manual)) {
            Diagnostics.log(
                "backup",
                "backup for $slotId already queued; not stacking another",
            )
            return false
        }
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(constraints(settings, manual = manual))
            .setBackoffCriteria(
                if (manual) BackoffPolicy.EXPONENTIAL else BackoffPolicy.LINEAR,
                if (manual) 5 else 15, TimeUnit.MINUTES,
            )
            .apply {
                if (manual) {
                    setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
            }
            .setInputData(workDataOf(INPUT_MANUAL to manual, INPUT_SLOT to slotId))
            .addTag(QUEUE_WORK_NAME)
            .addTag(slotTag(slotId))
            .build()
        // One shared chain for all accounts: runs execute one after
        // another. APPEND_OR_REPLACE so a cancelled/failed run for
        // one account never cancels the next account's queued run.
        // A manual Back up now jumps ahead of merely-queued runs
        // for other accounts (never a running one): those runs are
        // re-queued behind it, so an old account's overdue backup
        // cannot make the current account wait.
        val othersQueued = if (manual &&
            !BackupProgress.state.value.running
        ) {
            queuedMap(context).filterKeys { it != slotId }
        } else {
            emptyMap()
        }
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(
                QUEUE_WORK_NAME,
                if (othersQueued.isNotEmpty()) {
                    ExistingWorkPolicy.REPLACE
                } else {
                    ExistingWorkPolicy.APPEND_OR_REPLACE
                },
                request,
            )
        markQueued(context, slotId, manual)
        for ((otherSlot, otherManual) in othersQueued) {
            clearQueued(context, otherSlot)
            val otherSettings =
                BackupSettingsStore.get(context, otherSlot).refresh()
            if (otherManual || otherSettings.enabled) {
                enqueueRun(context, otherSlot, otherSettings, otherManual)
            }
        }
        Diagnostics.log(
            "backup", "one-time backup queued for $slotId (manual=$manual)",
        )
        return true
    }

    /**
     * "Back up now" / observer run for [slotId] (default: the
     * active account). Returns false when an equivalent run is
     * already queued for that account.
     */
    fun backUpNow(
        context: Context,
        slotId: String = AccountStore.activeSlot(context),
        manual: Boolean = true,
    ): Boolean {
        val settings = BackupSettingsStore.get(context, slotId).refresh()
        if (!manual && !settings.enabled) return false
        return enqueueRun(context, slotId, settings, manual)
    }

    /**
     * Turning backup off / removing an account stops only that
     * account's work; other accounts' plans and queued runs stay.
     */
    fun cancelAll(
        context: Context,
        slotId: String = AccountStore.activeSlot(context),
    ) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        workManager.cancelUniqueWork(periodicWorkName(slotId))
        workManager.cancelAllWorkByTag(slotTag(slotId))
        clearQueued(context, slotId)
        val progress = BackupProgress.state.value
        if (progress.running &&
            (progress.slotId == slotId || progress.slotId.isBlank())
        ) {
            BackupProgress.cancelRequested.set(true)
        }
        refreshObserver(context)
    }

    // ---- "Immediately": react to new media while the process is alive ----

    private fun immediatelySlots(context: Context): List<String> =
        AccountStore.knownSlots(context).filter { slotId ->
            val settings = BackupSettingsStore.get(context, slotId).refresh()
            settings.enabled &&
                settings.schedule == BackupSchedule.Immediately &&
                !settings.paused
        }

    private fun refreshObserver(context: Context) {
        if (immediatelySlots(context).isEmpty()) {
            unregisterObserver(context)
        } else {
            registerObserver(context)
        }
    }

    private fun registerObserver(context: Context) {
        if (observer != null) return
        val appContext = context.applicationContext
        val handler = Handler(Looper.getMainLooper())
        val contentObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                pendingObserverRun?.let { handler.removeCallbacks(it) }
                val runnable = Runnable {
                    for (slotId in immediatelySlots(appContext)) {
                        backUpNow(appContext, slotId, manual = false)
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
            Diagnostics.log("backup", "media observer registered (Immediately)")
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
