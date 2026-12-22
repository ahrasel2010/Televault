package app.televault.data

import android.content.Context
import app.televault.core.AccountLogic

/**
 * Which Telegram account the local state belongs to. Phase 3 turns this
 * into a list of accounts (each with its own TDLib database directory,
 * credentials, registry ids, settings and Room rows filtered by
 * accountId); Phase 2 stores the single current account.
 */
object AccountScope {
    private const val PREFS = "televault_account"
    private const val KEY_CURRENT_ACCOUNT = "current_account_id"

    fun storedAccountId(context: Context): String? =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CURRENT_ACCOUNT, null)

    fun setCurrentAccountId(context: Context, accountId: String) {
        // commit(), not apply(): cold start reads this to show the
        // saved index immediately; an async write lost to a process
        // kill left the stamp at "default" and the index invisible
        // until login + scan finished (0.5.9 bug).
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_CURRENT_ACCOUNT, accountId).commit()
    }

    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    /** Stamp for new Room rows. */
    fun currentStamp(context: Context): String =
        storedAccountId(context)?.takeIf { it.isNotBlank() } ?: AccountLogic.PLACEHOLDER
}
