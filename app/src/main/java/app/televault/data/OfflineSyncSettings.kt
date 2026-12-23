package app.televault.data

import android.content.Context
import android.content.SharedPreferences
import app.televault.core.OfflineSyncMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Background offline-download preference (1.0.5). Device-level, not
 * per account: it is about this phone's data plan. Default Wi-Fi
 * only — before 1.0.5 there was no choice at all and a 337.7 MB
 * video downloaded itself over mobile data after an update.
 */
class OfflineSyncSettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(
            PREFS, Context.MODE_PRIVATE,
        )

    private val _mode = MutableStateFlow(load())
    val mode: StateFlow<OfflineSyncMode> = _mode.asStateFlow()

    private fun load(): OfflineSyncMode = runCatching {
        OfflineSyncMode.valueOf(prefs.getString(KEY_MODE, null) ?: "")
    }.getOrDefault(OfflineSyncMode.WifiOnly)

    fun setMode(mode: OfflineSyncMode) {
        prefs.edit().putString(KEY_MODE, mode.name).commit()
        _mode.value = mode
    }

    companion object {
        private const val PREFS = "televault_offline_sync"
        private const val KEY_MODE = "mode"

        @Volatile private var instance: OfflineSyncSettingsStore? = null

        fun get(context: Context): OfflineSyncSettingsStore =
            instance ?: synchronized(this) {
                instance ?: OfflineSyncSettingsStore(context)
                    .also { instance = it }
            }
    }
}
