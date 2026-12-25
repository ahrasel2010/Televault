package app.televault.backup

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/** Live Auto Backup progress, shown in Settings and the notification. */
data class BackupProgressState(
    val running: Boolean = false,
    /** Account slot this run belongs to (per-account backup). */
    val slotId: String = "",
    val paused: Boolean = false,
    val totalToDo: Int = 0,
    val finishedThisRun: Int = 0,
    /** Files already on Telegram, skipped before the queue count. */
    val alreadyBackedUp: Int = 0,
    val currentFileName: String = "",
    val currentFileBytesDone: Long = 0,
    val currentFileBytesTotal: Long = 0,
    val message: String = "",
    /** e.g. "Part 2 of 3" for a split large file. */
    val partInfo: String = "",
) {
    val fraction: Float
        get() = if (totalToDo > 0) {
            (finishedThisRun.toFloat() / totalToDo).coerceIn(0f, 1f)
        } else {
            0f
        }
}

/**
 * In-process backup state + pause/cancel switches. The worker and the UI
 * run in the same process (WorkManager default), so plain flows are
 * enough; durable state lives in Room, not here.
 */
object BackupProgress {
    private val _state = MutableStateFlow(BackupProgressState())
    val state: StateFlow<BackupProgressState> = _state.asStateFlow()

    /** User pressed Pause: worker waits, current upload is paused in TDLib. */
    val pauseRequested = AtomicBoolean(false)

    /** User pressed Cancel / turned backup off: worker stops after this file. */
    val cancelRequested = AtomicBoolean(false)

    fun update(transform: (BackupProgressState) -> BackupProgressState) {
        _state.value = transform(_state.value)
    }

    private val runGuard = AtomicBoolean(false)

    /** Only one backup run at a time, even if periodic + manual overlap. */
    fun tryAcquireRun(): Boolean = runGuard.compareAndSet(false, true)

    fun releaseRun() {
        runGuard.set(false)
    }

    fun reset() {
        pauseRequested.set(false)
        cancelRequested.set(false)
        _state.value = BackupProgressState()
    }
}
