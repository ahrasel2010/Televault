package app.televault.data

import android.content.Context
import app.televault.core.Phase3Logic

/** One account as the UI shows it. */
data class AccountInfo(
    val slotId: String,
    val userId: String,
    val displayName: String,
    val isActive: Boolean,
    /** Same Telegram account already added in another slot. */
    val isDuplicate: Boolean = false,
    /** This account's own Auto Backup switch/schedule (per-account). */
    val backupEnabled: Boolean = false,
    val backupScheduleLabel: String = "",
    val hasCredentials: Boolean,
)

/**
 * Multi-account slots (Phase 3). Each slot is a fully separate Telegram
 * login: its own TDLib database directory (tdlib-<slot>), its own
 * api_id/api_hash + registry ids (SecretStore per slot) and its own
 * Auto Backup settings (BackupSettingsStore per slot). Room rows are
 * separated by accountId (the Telegram user id).
 *
 * "slot1" is the original single account from Phase 0-2: its secret
 * store and backup settings keep the original preference names, and its
 * TDLib directory is migrated by rename on first Phase 3 launch, so the
 * existing login survives the update.
 */
object AccountStore {
    const val MAIN_SLOT = "slot1"
    private const val PREFS = "televault_accounts"
    private const val KEY_ACTIVE_SLOT = "active_slot"
    private const val KEY_BACKUP_TARGET_SLOT = "backup_target_slot"
    private const val KEY_SLOTS = "slots"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun activeSlot(context: Context): String =
        prefs(context).getString(KEY_ACTIVE_SLOT, MAIN_SLOT) ?: MAIN_SLOT

    fun setActiveSlot(context: Context, slotId: String) {
        prefs(context).edit().putString(KEY_ACTIVE_SLOT, slotId).apply()
        ensureSlotKnown(context, slotId)
    }

    /**
     * Legacy (pre-1.0.11) single "backup target" slot. Auto Backup
     * is per-account now: the account you are in backs up into
     * itself. This value is only a fallback for backup work queued
     * by older versions, which carried no slot id.
     */
    fun backupTargetSlot(context: Context): String =
        prefs(context).getString(KEY_BACKUP_TARGET_SLOT, MAIN_SLOT) ?: MAIN_SLOT

    fun setBackupTargetSlot(context: Context, slotId: String) {
        prefs(context).edit().putString(KEY_BACKUP_TARGET_SLOT, slotId).apply()
        ensureSlotKnown(context, slotId)
    }

    fun knownSlots(context: Context): List<String> {
        val stored = prefs(context).getStringSet(KEY_SLOTS, emptySet())
            ?.toSet() ?: emptySet()
        return Phase3Logic.sortedSlots(
            stored + MAIN_SLOT + activeSlot(context) + backupTargetSlot(context),
        )
    }

    fun ensureSlotKnown(context: Context, slotId: String) {
        val current = prefs(context).getStringSet(KEY_SLOTS, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        if (current.add(slotId)) {
            prefs(context).edit().putStringSet(KEY_SLOTS, current).apply()
        }
    }

    /** Creates and returns a fresh slot id for "Add account". */
    fun createSlot(context: Context): String {
        val slotId = Phase3Logic.nextSlotId(knownSlots(context))
        ensureSlotKnown(context, slotId)
        return slotId
    }

    fun forgetSlot(context: Context, slotId: String) {
        if (slotId == MAIN_SLOT) return
        val current = prefs(context).getStringSet(KEY_SLOTS, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        current.remove(slotId)
        val editor = prefs(context).edit().putStringSet(KEY_SLOTS, current)
        if (activeSlot(context) == slotId) editor.putString(KEY_ACTIVE_SLOT, MAIN_SLOT)
        if (backupTargetSlot(context) == slotId) {
            editor.putString(KEY_BACKUP_TARGET_SLOT, MAIN_SLOT)
        }
        editor.apply()
    }
}
