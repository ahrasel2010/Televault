package app.televault.data

import android.content.Context
import app.televault.core.ManualUploadEntry
import app.televault.core.ManualUploadQueueLogic

/**
 * Durable manual-upload queue (1.0.14): entries, the user's Pause
 * choice and the current flood-wait resume time, per account slot.
 * This is what lets a manual upload survive the app being closed
 * or killed during a Telegram flood wait — the WorkManager worker
 * reads the same store when it wakes up.
 *
 * All writes commit() synchronously: a kill right after enqueue /
 * pause / flood must not lose the state (apply() could).
 */
object ManualUploadQueueStore {
    private const val PREFS = "televault_manual_upload_queue"
    private const val KEY_ENTRIES = "entries"
    private const val KEY_PAUSED_PREFIX = "paused_"
    private const val KEY_FLOOD_RESUME_PREFIX = "flood_resume_"

    private fun prefs(context: Context) =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun loadAll(context: Context): List<ManualUploadEntry> =
        ManualUploadQueueLogic.decode(
            prefs(context).getString(KEY_ENTRIES, null),
        )

    @Synchronized
    fun load(context: Context, slotId: String): List<ManualUploadEntry> =
        ManualUploadQueueLogic.forSlot(loadAll(context), slotId)

    @Synchronized
    private fun saveAll(context: Context, entries: List<ManualUploadEntry>) {
        prefs(context).edit()
            .putString(KEY_ENTRIES, ManualUploadQueueLogic.encode(entries))
            .commit()
    }

    @Synchronized
    fun append(context: Context, newEntries: List<ManualUploadEntry>) {
        if (newEntries.isEmpty()) return
        saveAll(context, loadAll(context) + newEntries)
    }

    @Synchronized
    fun remove(context: Context, entryId: String) {
        saveAll(context, loadAll(context).filter { it.id != entryId })
    }

    @Synchronized
    fun update(context: Context, entry: ManualUploadEntry) {
        saveAll(
            context,
            loadAll(context).map { if (it.id == entry.id) entry else it },
        )
    }

    /** Removes and returns every queued entry for [slotId]. */
    @Synchronized
    fun clearSlot(
        context: Context,
        slotId: String,
    ): List<ManualUploadEntry> {
        val all = loadAll(context)
        val mine = ManualUploadQueueLogic.forSlot(all, slotId)
        saveAll(context, all.filter { it.slotId != slotId })
        setPaused(context, slotId, false)
        setFloodResumeAtMs(context, slotId, 0L)
        return mine
    }

    @Synchronized
    fun isPaused(context: Context, slotId: String): Boolean =
        prefs(context).getBoolean(KEY_PAUSED_PREFIX + slotId, false)

    @Synchronized
    fun setPaused(context: Context, slotId: String, paused: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_PAUSED_PREFIX + slotId, paused)
            .commit()
    }

    @Synchronized
    fun floodResumeAtMs(context: Context, slotId: String): Long =
        prefs(context).getLong(KEY_FLOOD_RESUME_PREFIX + slotId, 0L)

    @Synchronized
    fun setFloodResumeAtMs(context: Context, slotId: String, atMs: Long) {
        prefs(context).edit()
            .putLong(KEY_FLOOD_RESUME_PREFIX + slotId, atMs)
            .commit()
    }

    /** Slots that still have queued manual uploads. */
    @Synchronized
    fun slotsWithQueue(context: Context): Set<String> =
        loadAll(context).map { it.slotId }.toSet()
}
