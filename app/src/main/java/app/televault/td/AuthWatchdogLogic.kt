package app.televault.td

/**
 * Pure rules for the auth watchdog (1.0.15).
 *
 * Before this, Starting / WaitTdlibParameters had no timeout at
 * all: if TDLib never progressed (slow network, a parameters
 * failure, a dead update collector) the app sat on
 * "Connecting… / Not connected / Loading account…" forever with
 * no error and no way out short of killing the app — exactly
 * what the user hit switching accounts on 2026-12-25.
 *
 * The rule now: connecting gets [TIMEOUT_MS]; on the first
 * timeout the client restarts itself once; on the second the
 * screen says so plainly and offers Retry. Never a silent hang.
 */
object AuthWatchdogLogic {
    const val TIMEOUT_MS = 30_000L
    const val MAX_AUTO_RETRIES = 1

    enum class Decision { Wait, AutoRetry, GiveUp }

    /** States where the client is still on its way to Ready. */
    fun isConnecting(state: AuthState): Boolean =
        state == AuthState.Starting ||
            state == AuthState.WaitTdlibParameters

    fun decide(
        elapsedMs: Long,
        autoRetriesUsed: Int,
        state: AuthState,
    ): Decision = when {
        !isConnecting(state) -> Decision.Wait
        elapsedMs < TIMEOUT_MS -> Decision.Wait
        autoRetriesUsed < MAX_AUTO_RETRIES -> Decision.AutoRetry
        else -> Decision.GiveUp
    }

    /** "Switching to <name>…" — never claim success before Ready. */
    fun switchingText(displayName: String?): String {
        val name = displayName?.takeIf { it.isNotBlank() }
        return if (name != null) {
            "Switching to $name…"
        } else {
            "Switching account…"
        }
    }

    fun switchedText(displayName: String?): String {
        val name = displayName?.takeIf { it.isNotBlank() }
        return if (name != null) "Switched to $name." else "Switched account."
    }

    /**
     * The connecting banner. Names the account being connected
     * to (the saved name, before GetMe returns) and, once the
     * watchdog has given up, says that instead of spinning.
     */
    fun connectingText(displayName: String?, stuck: Boolean): String {
        val name = displayName?.takeIf { it.isNotBlank() }
        return when {
            stuck && name != null ->
                "Could not connect to $name yet. Your saved files " +
                    "are below and open offline. Check your " +
                    "connection, then tap Retry."
            stuck ->
                "Could not connect yet. Your saved files are " +
                    "below and open offline. Check your " +
                    "connection, then tap Retry."
            name != null ->
                "Connecting to $name… showing your saved files. " +
                    "Downloaded files open offline; uploads and " +
                    "downloads wait for connection."
            else ->
                "Connecting… showing your saved files. " +
                    "Downloaded files open offline; uploads and " +
                    "downloads wait for connection."
        }
    }

    fun stuckError(displayName: String?): String {
        val name = displayName?.takeIf { it.isNotBlank() }
        return if (name != null) {
            "Connecting to $name is taking too long. Check your " +
                "connection, then tap Retry. Your files and login " +
                "are safe."
        } else {
            "Connecting is taking too long. Check your " +
                "connection, then tap Retry. Your files and login " +
                "are safe."
        }
    }

    /**
     * Profile card title before GetMe returns: the saved name of
     * the account being connected to, not a bare
     * "Telegram account / Loading account…".
     */
    fun profileTitle(meName: String?, storedName: String?): String =
        meName?.takeIf { it.isNotBlank() }
            ?: storedName?.takeIf { it.isNotBlank() }
            ?: "Telegram account"

    fun profileSubtitle(
        meName: String?,
        isPremium: Boolean?,
        stuck: Boolean,
    ): String = when {
        meName.isNullOrBlank() && stuck ->
            "Could not connect yet — tap Retry"
        meName.isNullOrBlank() -> "Connecting…"
        isPremium == true -> "Telegram Premium"
        else -> "Free account · 2 GB per file"
    }
}
