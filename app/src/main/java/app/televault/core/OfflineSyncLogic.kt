package app.televault.core

/**
 * Offline-copy sync policy (1.0.5).
 *
 * Before this, syncOfflineFiles silently downloaded every
 * offline-marked file whose local copy was missing the moment the
 * connection returned — on mobile data, whatever the size (a
 * 337.7 MB video started by itself after the 1.0.4 update, with a
 * progress banner that gave no reason and no way to stop it).
 *
 * Now a background offline download needs either Wi-Fi (the
 * default mode) or the user's explicit consent after seeing how
 * many files and how many bytes are waiting. Mobile data is never
 * used silently.
 */
enum class OfflineSyncMode(val label: String, val description: String) {
    WifiOnly(
        "Wi-Fi only",
        "Offline copies download automatically on Wi-Fi. " +
            "On mobile data TeleVault asks first, showing the size.",
    ),
    Ask(
        "Ask every time",
        "TeleVault asks before downloading offline copies, " +
            "on any network.",
    ),
    Off(
        "Off",
        "Offline copies never download in the background. " +
            "Files you mark offline still download when you tap.",
    ),
}

enum class OfflineSyncAction {
    /** Start downloading now (Wi-Fi, or the user just consented). */
    Download,

    /** Show the pending count + size and wait for consent. */
    AskUser,

    /** No usable network right now; check again when it returns. */
    WaitForNetwork,

    /** The user switched background offline downloads off. */
    Disabled,

    /** Nothing is waiting. */
    NothingPending,
}

/** Offline-marked files whose local copy is missing or incomplete. */
data class OfflinePending(
    val count: Int = 0,
    val totalBytes: Long = 0,
)

object OfflineSyncLogic {

    fun pendingOf(sizesBytes: List<Long>): OfflinePending =
        OfflinePending(
            count = sizesBytes.size,
            totalBytes = sizesBytes.sumOf { it.coerceAtLeast(0) },
        )

    /**
     * What a background offline-sync trigger may do. Explicit user
     * consent ("Download now") is handled by the caller and always
     * downloads; this decides only the silent paths, and mobile
     * data is never one of them.
     */
    fun decide(
        mode: OfflineSyncMode,
        isWifi: Boolean,
        isMobile: Boolean,
        pendingCount: Int,
    ): OfflineSyncAction = when {
        pendingCount <= 0 -> OfflineSyncAction.NothingPending
        mode == OfflineSyncMode.Off -> OfflineSyncAction.Disabled
        !isWifi && !isMobile -> OfflineSyncAction.WaitForNetwork
        mode == OfflineSyncMode.Ask -> OfflineSyncAction.AskUser
        // WifiOnly: Wi-Fi may proceed (banner shows why, with
        // Pause/Cancel); mobile data needs consent with the size.
        isWifi -> OfflineSyncAction.Download
        else -> OfflineSyncAction.AskUser
    }

    /** Consent prompt: how much is waiting, and on what network. */
    fun promptMessage(pending: OfflinePending, onMobile: Boolean): String {
        val files = if (pending.count == 1) {
            "1 offline file"
        } else {
            "${pending.count} offline files"
        }
        val network = if (onMobile) {
            " You're on mobile data."
        } else {
            ""
        }
        return "$files (${formatBytes(pending.totalBytes)}) " +
            "waiting to download for offline use.$network"
    }

    /** Honest end-of-run line when some files could not download. */
    fun failureMessage(failed: Int, total: Int): String =
        "$failed of $total offline file(s) could not be " +
            "downloaded. They stay marked offline."
}
