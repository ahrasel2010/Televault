package app.televault.face

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/** Live People scan progress, shown on the People screen. */
data class FaceScanState(
    val running: Boolean = false,
    val paused: Boolean = false,
    val totalToDo: Int = 0,
    val finishedThisRun: Int = 0,
    val facesFoundThisRun: Int = 0,
    val message: String = "",
    /** True when the last run could not proceed (e.g. no permission). */
    val blocked: Boolean = false,
) {
    val fraction: Float
        get() = if (totalToDo > 0) {
            (finishedThisRun.toFloat() / totalToDo).coerceIn(0f, 1f)
        } else {
            0f
        }
}

/**
 * In-process scan state + pause/cancel switches (worker and UI share
 * the process). Durable progress lives in Room scanned_media rows, so
 * a killed scan resumes where it stopped instead of starting over.
 */
object FaceScanProgress {
    private val _state = MutableStateFlow(FaceScanState())
    val state: StateFlow<FaceScanState> = _state.asStateFlow()

    val pauseRequested = AtomicBoolean(false)
    val cancelRequested = AtomicBoolean(false)

    fun update(transform: (FaceScanState) -> FaceScanState) {
        _state.value = transform(_state.value)
    }

    private val runGuard = AtomicBoolean(false)

    fun tryAcquireRun(): Boolean = runGuard.compareAndSet(false, true)

    fun releaseRun() {
        runGuard.set(false)
    }
}

/**
 * Whether the user has turned People on. The first scan is always a
 * deliberate tap on the People screen; only then do new Auto Backup
 * photos get scanned automatically. Nobody's library is face-scanned
 * before they ask for the feature.
 */
object FaceScanPrefs {
    private const val PREFS = "televault_people"
    private const val KEY_ENABLED = "people_enabled"
    private const val KEY_LAST_SUMMARY = "people_last_summary"

    // Enabled per Telegram account: turning People on for one
    // account must not start face-scanning into another account
    // that never asked for it.
    fun isEnabled(context: Context): Boolean {
        val accountId = app.televault.data.AccountScope.currentStamp(context)
        return context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED + "_" + accountId, false)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val accountId = app.televault.data.AccountScope.currentStamp(context)
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED + "_" + accountId, enabled).apply()
    }

    fun lastSummary(context: Context): String =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_SUMMARY, "") ?: ""

    fun setLastSummary(context: Context, summary: String) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_SUMMARY, summary).apply()
    }
}
