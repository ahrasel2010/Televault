package app.televault.core

/**
 * Pure decisions for the upload flow, kept Android/TDLib-free so they can be
 * unit-tested. The repository wires these to real TDLib updates.
 */
object TransferLogic {
    /** How many times a flood-waited step is retried automatically. */
    const val MAX_FLOOD_RETRIES = 3

    /** No uploaded-byte progress for this long => the upload is declared stalled. */
    const val STALL_TIMEOUT_MS = 120_000L

    /**
     * Whether a preliminary upload can be sent as a message now.
     *
     * TDLib never marks a preliminary upload as completed: per its docs,
     * "the upload will not be completed until the file is sent in a message",
     * so remote.isUploadingCompleted stays false and uploadedSize reaching
     * the file size is the real signal. Waiting for isUploadingCompleted
     * alone hangs forever at 100% (seen in Phase 0 phone testing).
     */
    fun readyToSend(uploadedBytes: Long, totalBytes: Long, isUploadingCompleted: Boolean): Boolean =
        isUploadingCompleted || (totalBytes > 0 && uploadedBytes >= totalBytes)

    /** Seconds from a FLOOD_WAIT_x error message, or null if it is not one. */
    fun floodWaitSeconds(message: String?): Int? =
        Regex("FLOOD_WAIT_(\\d+)").find(message ?: "")?.groupValues?.get(1)?.toIntOrNull()

    /**
     * Delay before retry number [attempt] (1-based) after a flood wait:
     * Telegram's own wait plus a growing margin, so retries never hammer.
     */
    fun retryDelaySeconds(floodWaitSeconds: Int, attempt: Int): Int =
        floodWaitSeconds + minOf(30, 5 * attempt.coerceAtLeast(1))

    fun isStalled(lastProgressAtMs: Long, nowMs: Long, timeoutMs: Long = STALL_TIMEOUT_MS): Boolean =
        lastProgressAtMs > 0 && nowMs - lastProgressAtMs >= timeoutMs
}
