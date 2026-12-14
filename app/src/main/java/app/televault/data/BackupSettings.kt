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
    /** When a backup run last finished (0 = never). */
    val lastRunFinishedMs: Long = 0,
    /** Human-readable result of the last run, for the Settings screen. */
    val lastRunSummary: String = "",
    /**
     * Source folders the user unticked in Settings (folderKeys, see
     * BackupLogic.sourceFolderKey). Empty = every real folder backs up.
     * Junk folders are filtered before this and never listed.
     */
    val excludedSourceFolders: Set<String> = emptySet(),
    /** Opt-in: also back up photos under 10 KB (icons/thumbnails). */
    val includeSmallPhotos: Boolean = false,
)

class BackupSettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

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
        // Copy: SharedPreferences string sets must not be mutated in place.
        excludedSourceFolders =
            prefs.getStringSet(KEY_EXCLUDED_FOLDERS, emptySet())?.toSet() ?: emptySet(),
        includeSmallPhotos = prefs.getBoolean(KEY_INCLUDE_SMALL, false),
    )

    /** Re-read from disk (the worker may have updated the last-run fields). */
    fun refresh(): BackupSettings = load().also { _settings.value = it }

    fun update(transform: (BackupSettings) -> BackupSettings): BackupSettings {
        val next = transform(load())
        prefs.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putString(KEY_SCHEDULE, next.schedule.name)
            .putString(KEY_NETWORK, next.network.name)
            .putBoolean(KEY_CHARGING, next.chargingOnly)
            .putLong(KEY_LAST_RUN, next.lastRunFinishedMs)
            .putString(KEY_LAST_SUMMARY, next.lastRunSummary)
            .putStringSet(KEY_EXCLUDED_FOLDERS, next.excludedSourceFolders)
            .putBoolean(KEY_INCLUDE_SMALL, next.includeSmallPhotos)
            .apply()
        _settings.value = next
        return next
    }

    fun recordRunFinished(summary: String) {
        update {
            it.copy(
                lastRunFinishedMs = System.currentTimeMillis(),
                lastRunSummary = summary,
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
        private const val KEY_EXCLUDED_FOLDERS = "excluded_source_folders"
        private const val KEY_INCLUDE_SMALL = "include_small_photos"

        @Volatile
        private var instance: BackupSettingsStore? = null

        fun get(context: Context): BackupSettingsStore =
            instance ?: synchronized(this) {
                instance ?: BackupSettingsStore(context).also { instance = it }
            }
    }
}
