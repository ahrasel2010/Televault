package app.televault.data

import android.content.Context
import android.content.SharedPreferences
import app.televault.core.BackupNetwork
import app.televault.core.BackupSchedule
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Auto Backup preferences (Phase 2). Plain SharedPreferences: these are
 * user choices, not secrets. Defaults follow the plan: daily, Wi-Fi only,
 * only while charging (battery + data friendly; "Back up now" bypasses
 * the schedule and charging, but never the network choice).
 * Backup itself defaults OFF until the user turns it on and grants the
 * photo/video permission — nothing uploads without that explicit opt-in.
 */
data class BackupSettings(
    val enabled: Boolean = false,
    val schedule: BackupSchedule = BackupSchedule.Daily,
    val network: BackupNetwork = BackupNetwork.WifiOnly,
    val chargingOnly: Boolean = true,
    /** When a backup run last completed its queue pass (0 = never). */
    val lastRunFinishedMs: Long = 0,
    /** Human-readable result of the last run, for the Settings screen. */
    val lastRunSummary: String = "",
    /** When a backup attempt last started (0 = never), run or early exit. */
    val lastAttemptMs: Long = 0,
    /**
     * Why the last attempt ended the way it did ("waiting for Wi-Fi",
     * "Telegram not ready yet", the run summary…). Before 1.0.6 early
     * exits were invisible: the screen showed a stale last-backup date
     * and "about now" while every attempt quietly gave up.
     */
    val lastAttemptOutcome: String = "",
    /**
     * Source folders the user unticked in Settings (folderKeys, see
     * BackupLogic.sourceFolderKey). Empty = every real folder backs up.
     * Junk folders are filtered before this and never listed.
     */
    val excludedSourceFolders: Set<String> = emptySet(),
    /** Opt-in: also back up photos under 10 KB (icons/thumbnails). */
    val includeSmallPhotos: Boolean = false,
    /** User paused Auto Backup; survives app kill/restart. */
    val paused: Boolean = false,
    /**
     * Source folders the user has seen in Settings. Null until first
     * scan initialises it; afterwards a brand-new folder is NOT
     * backed up until ticked (see BackupLogic.isSourceFolderSelected).
     */
    val knownSourceFolders: Set<String>? = null,
    /**
     * When the user last changed this account's backup config
     * (0 = never configured on this phone). Drives Registry
     * config sync last-writer-wins; worker attempt/run stamps
     * never touch it.
     */
    val configUpdatedAtMs: Long = 0,
    /**
     * Folder names ("bucketName|Kind") restored from the Registry
     * before photo permission/a folder scan was available on this
     * phone. Applied (and cleared) when the folder list loads.
     * Null = nothing pending.
     */
    val pendingSelectedFolderNames: Set<String>? = null,
) {
    /** True once the user really configured backup for this account. */
    val isConfigured: Boolean
        get() = configUpdatedAtMs > 0 || enabled ||
            lastRunFinishedMs > 0
}

class BackupSettingsStore(
    context: Context,
    val slotId: String = AccountStore.MAIN_SLOT,
) {
    // Per-account settings: schedule/network/folder choices belong to
    // the account Auto Backup uploads into. Slot 1 keeps the original
    // preference file so Phase 2 settings survive.
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(
            if (slotId == AccountStore.MAIN_SLOT) PREFS else PREFS + "_" + slotId,
            Context.MODE_PRIVATE,
        )

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<BackupSettings> = _settings.asStateFlow()

    private fun load(): BackupSettings = BackupSettings(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        schedule = runCatching {
            BackupSchedule.valueOf(prefs.getString(KEY_SCHEDULE, null) ?: "")
        }.getOrDefault(BackupSchedule.Daily),
        network = runCatching {
            BackupNetwork.valueOf(prefs.getString(KEY_NETWORK, null) ?: "")
        }.getOrDefault(BackupNetwork.WifiOnly),
        chargingOnly = prefs.getBoolean(KEY_CHARGING, true),
        lastRunFinishedMs = prefs.getLong(KEY_LAST_RUN, 0),
        lastRunSummary = prefs.getString(KEY_LAST_SUMMARY, "") ?: "",
        lastAttemptMs = prefs.getLong(KEY_LAST_ATTEMPT, 0),
        lastAttemptOutcome = prefs.getString(KEY_LAST_OUTCOME, "") ?: "",
        // Copy: SharedPreferences string sets must not be mutated in place.
        excludedSourceFolders =
            prefs.getStringSet(KEY_EXCLUDED_FOLDERS, emptySet())?.toSet() ?: emptySet(),
        includeSmallPhotos = prefs.getBoolean(KEY_INCLUDE_SMALL, false),
        paused = prefs.getBoolean(KEY_PAUSED, false),
        knownSourceFolders = if (prefs.getBoolean(KEY_KNOWN_INIT, false)) {
            prefs.getStringSet(KEY_KNOWN_FOLDERS, emptySet())?.toSet() ?: emptySet()
        } else {
            null
        },
        configUpdatedAtMs = prefs.getLong(KEY_CONFIG_UPDATED, 0),
        pendingSelectedFolderNames =
            if (prefs.getBoolean(KEY_PENDING_INIT, false)) {
                prefs.getStringSet(KEY_PENDING_FOLDERS, emptySet())
                    ?.toSet() ?: emptySet()
            } else {
                null
            },
    )

    /** Re-read from disk (the worker may have updated the last-run fields). */
    fun refresh(): BackupSettings = load().also { _settings.value = it }

    /**
     * Serialized load-transform-write with commit(): the worker writes
     * run summaries while the user toggles settings, and neither side
     * may overwrite the other's change or lose it to an app kill.
     */
    @Synchronized
    fun update(transform: (BackupSettings) -> BackupSettings): BackupSettings {
        val next = transform(load())
        prefs.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putString(KEY_SCHEDULE, next.schedule.name)
            .putString(KEY_NETWORK, next.network.name)
            .putBoolean(KEY_CHARGING, next.chargingOnly)
            .putLong(KEY_LAST_RUN, next.lastRunFinishedMs)
            .putString(KEY_LAST_SUMMARY, next.lastRunSummary)
            .putLong(KEY_LAST_ATTEMPT, next.lastAttemptMs)
            .putString(KEY_LAST_OUTCOME, next.lastAttemptOutcome)
            .putStringSet(KEY_EXCLUDED_FOLDERS, next.excludedSourceFolders)
            .putBoolean(KEY_INCLUDE_SMALL, next.includeSmallPhotos)
            .putBoolean(KEY_PAUSED, next.paused)
            .putBoolean(KEY_KNOWN_INIT, next.knownSourceFolders != null)
            .putStringSet(KEY_KNOWN_FOLDERS, next.knownSourceFolders ?: emptySet())
            .putLong(KEY_CONFIG_UPDATED, next.configUpdatedAtMs)
            .putBoolean(KEY_PENDING_INIT, next.pendingSelectedFolderNames != null)
            .putStringSet(
                KEY_PENDING_FOLDERS,
                next.pendingSelectedFolderNames ?: emptySet(),
            )
            .commit()
        _settings.value = next
        return next
    }

    /**
     * A run completed its queue pass. Recorded even when some files
     * failed or remain: before 1.0.6 only a fully clean run stamped
     * this, so with 8 repeatedly-failing files "Last backup" froze
     * 9 days in the past and the schedule looked dead. The summary
     * still says honestly what did not finish.
     */
    fun recordRunFinished(summary: String) {
        val now = System.currentTimeMillis()
        update {
            it.copy(
                lastRunFinishedMs = now,
                lastRunSummary = summary,
                lastAttemptMs = now,
                lastAttemptOutcome = summary,
            )
        }
    }

    /**
     * The user just changed this account's backup config (ticked a
     * folder, chose Immediately, enabled backup…). An earlier empty
     * or failed attempt must not make the new work wait out the
     * auto-attempt gap, and its stale outcome ("No folders ticked")
     * must not stay on screen after the user fixed exactly that.
     */
    fun clearAttemptGap() {
        update { it.copy(lastAttemptMs = 0, lastAttemptOutcome = "") }
    }

    /** An attempt started, or ended before/without a queue pass. */
    fun recordAttempt(outcome: String) {
        val now = System.currentTimeMillis()
        update {
            it.copy(
                lastAttemptMs = now,
                lastAttemptOutcome = outcome,
                lastRunSummary = outcome,
            )
        }
    }

    companion object {
        private const val PREFS = "televault_backup"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_SCHEDULE = "schedule"
        private const val KEY_NETWORK = "network"
        private const val KEY_CHARGING = "charging_only"
        private const val KEY_LAST_RUN = "last_run_finished_ms"
        private const val KEY_LAST_SUMMARY = "last_run_summary"
        private const val KEY_LAST_ATTEMPT = "last_attempt_ms"
        private const val KEY_LAST_OUTCOME = "last_attempt_outcome"
        private const val KEY_EXCLUDED_FOLDERS = "excluded_source_folders"
        private const val KEY_INCLUDE_SMALL = "include_small_photos"
        private const val KEY_PAUSED = "paused"
        private const val KEY_KNOWN_INIT = "known_folders_init"
        private const val KEY_KNOWN_FOLDERS = "known_source_folders"
        private const val KEY_CONFIG_UPDATED = "config_updated_at_ms"
        private const val KEY_PENDING_INIT = "pending_folders_init"
        private const val KEY_PENDING_FOLDERS = "pending_selected_folders"

        private val instances = mutableMapOf<String, BackupSettingsStore>()

        /**
         * Settings for the ACTIVE account (1.0.11 per-account Auto
         * Backup). Before this, every screen and worker read the
         * single "backup target" account's settings, so adding a
         * new account and ticking a folder there silently edited
         * the old account's config and showed its counts, while
         * the backup itself waited forever for a switch back.
         */
        fun get(context: Context): BackupSettingsStore =
            get(context, AccountStore.activeSlot(context))

        fun get(context: Context, slotId: String): BackupSettingsStore =
            synchronized(this) {
                instances.getOrPut(slotId) { BackupSettingsStore(context, slotId) }
            }
    }
}
