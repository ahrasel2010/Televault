package app.televault.core

/**
 * Multi-account groundwork (Phase 3 will add account switching).
 *
 * Phase 2 is single-account, but every Room row carries an accountId so
 * Phase 3 can separate state per account with a migration instead of a
 * rewrite. Until the Telegram user id is known, rows use [PLACEHOLDER];
 * Phase 3's migration fills those from the stored current account.
 *
 * Safety rule for now: if a different account logs in, the previous
 * account's local index/backup state is cleared before sync, so one
 * account's backup state can never act as dedup proof for another.
 * Nothing on Telegram is deleted; the new account restores its own
 * folders from its own Registry.
 */
object AccountLogic {
    const val PLACEHOLDER = "default"

    enum class SwitchDecision {
        /** No stored account yet (fresh install/upgrade): adopt current. */
        FirstRun,

        /** Same account as before: keep local state. */
        SameAccount,

        /** Different account: clear local index/backup state first. */
        DifferentAccount,
    }

    fun decide(storedAccountId: String?, currentAccountId: String): SwitchDecision =
        when {
            storedAccountId.isNullOrBlank() -> SwitchDecision.FirstRun
            storedAccountId == currentAccountId -> SwitchDecision.SameAccount
            else -> SwitchDecision.DifferentAccount
        }

    /** Row stamp: real Telegram user id when known, else placeholder. */
    fun stamp(userId: Long): String =
        if (userId > 0) userId.toString() else PLACEHOLDER
}
