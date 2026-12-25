package app.televault.core

/**
 * Pure decisions for the upload flow, kept Android/TDLib-free so they can be
 * unit-tested. The repository wires these to real TDLib updates.
 */
object TransferLogic {

    /**
     * Who owns the live download banner (1.0.13). One banner slot is
     * shared by Restore, the offline-sync job, folder-offline and
     * single viewer/offline downloads, identified by the reason
     * line. A job that ends must clear ITS banner — the Restore
     * banner once stayed on screen after "Restore complete"
     * because per-file downloads deliberately do not clear it
     * mid-job and the job itself never did — but must not clear a
     * banner another job has since put up.
     */
    enum class BannerOwner { Restore, OfflineSync, FolderOffline, Other }

    fun bannerOwnerOf(reason: String?): BannerOwner = when {
        reason == null -> BannerOwner.Other
        reason == "Restore download" -> BannerOwner.Restore
        reason.startsWith("Folder '") &&
            reason.contains("for offline use") ->
            BannerOwner.FolderOffline
        reason.startsWith("For offline use") ->
            BannerOwner.OfflineSync
        else -> BannerOwner.Other
    }

    /** True when the banner currently up belongs to [owner]. */
    fun shouldClearBanner(
        currentReason: String?,
        owner: BannerOwner,
    ): Boolean = currentReason != null &&
        bannerOwnerOf(currentReason) == owner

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

    /**
     * Seconds to wait from a rate-limit error, or null if it is not one.
     * Telegram phrases it two ways: "FLOOD_WAIT_842" (MTProto) and
     * "Too Many Requests: retry after 842" (429, seen when deleting
     * channels after Auto Backup created many in a short time).
     */
    fun floodWaitSeconds(message: String?): Int? {
        val text = message ?: return null
        Regex("FLOOD_WAIT_(\\d+)").find(text)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        if (text.contains("Too Many Requests", ignoreCase = true) ||
            text.contains("429")
        ) {
            return Regex("retry after (\\d+)", RegexOption.IGNORE_CASE)
                .find(text)?.groupValues?.get(1)?.toIntOrNull()
        }
        return null
    }

    /** Minimum gap between channel create/delete operations. */
    const val CHANNEL_OP_THROTTLE_MS = 3_000L

    /** How long a queued channel operation keeps auto-retrying. */
    const val MAX_CHANNEL_OP_RETRIES = 10

    /** Human wait: "45 seconds" / "about 14 minutes". */
    fun formatWait(seconds: Int): String = when {
        seconds < 60 -> "$seconds seconds"
        seconds < 120 -> "about 1 minute"
        else -> "about ${(seconds + 30) / 60} minutes"
    }

    /** Countdown clock "14:02" for status lines. */
    fun formatCountdown(seconds: Int): String {
        val safe = seconds.coerceAtLeast(0)
        return "%d:%02d".format(safe / 60, safe % 60)
    }

    /**
     * Friendly bilingual rate-limit explanation. [action] is what will
     * happen automatically, e.g. "Deleting 'drawable-hdpi-v4 (Photos)'".
     */
    fun floodWaitMessage(action: String, seconds: Int): String =
        "Telegram limit reached (too many folders created/deleted in a " +
            "short time). $action will retry automatically in " +
            "${formatWait(seconds)} — you do not need to tap again. " +
            "টেলিগ্রামের সীমা পূর্ণ হয়েছে; ${formatWait(seconds)} পর " +
            "নিজে থেকেই আবার চেষ্টা হবে, আবার চাপতে হবে না।"

    /**
     * Delay before retry number [attempt] (1-based) after a flood wait:
     * Telegram's own wait plus a growing margin, so retries never hammer.
     */
    fun retryDelaySeconds(floodWaitSeconds: Int, attempt: Int): Int =
        floodWaitSeconds + minOf(30, 5 * attempt.coerceAtLeast(1))

    /**
     * Minimum gap between progress updates pushed to the UI. TDLib can
     * report many small files' progress far faster than the eye needs;
     * updating the transfer card on every tick recomposes it constantly
     * and (with the old variable-height card) made the whole screen
     * jump. ~4 updates/sec still looks live.
     */
    const val PROGRESS_UI_INTERVAL_MS = 250L

    /**
     * Whether a progress tick should be shown now. [force] is for the
     * final/ready tick (100%, download completed): it is never dropped,
     * so the card always reaches the true end state. A never-shown
     * transfer ([lastShownAtMs] <= 0) shows immediately. Clock going
     * backwards also shows, rather than freezing the card.
     */
    fun shouldEmitProgressUi(
        nowMs: Long,
        lastShownAtMs: Long,
        force: Boolean,
        intervalMs: Long = PROGRESS_UI_INTERVAL_MS,
    ): Boolean =
        force || lastShownAtMs <= 0 || nowMs < lastShownAtMs ||
            nowMs - lastShownAtMs >= intervalMs

    fun isStalled(lastProgressAtMs: Long, nowMs: Long, timeoutMs: Long = STALL_TIMEOUT_MS): Boolean =
        lastProgressAtMs > 0 && nowMs - lastProgressAtMs >= timeoutMs

    /**
     * Honest download-failure wording (1.0.2): name the real reason
     * when TDLib gave one, never blame "connection" by default, and
     * only promise automatic retry for offline-marked files (those
     * really do retry on login / connection restore).
     */
    fun downloadFailureMessage(
        name: String,
        reason: String?,
        offlineMarked: Boolean,
    ): String = buildString {
        append("Could not download '$name'")
        if (offlineMarked) append(" for offline use")
        append(".")
        if (!reason.isNullOrBlank()) append(" $reason")
        if (offlineMarked) {
            append(" It stays marked offline; TeleVault will " +
                "ask before downloading it in the background " +
                "(Settings → Offline downloads).")
        }
    }

    /** "Downloading 'x.jpg' — 3.2 MB of 6.6 MB (48%)" progress line. */
    fun downloadProgressMessage(
        name: String,
        downloadedBytes: Long,
        totalBytes: Long,
    ): String {
        if (totalBytes <= 0) return "Downloading '$name'…"
        val pct = (downloadedBytes.coerceIn(0, totalBytes) * 100 /
            totalBytes).toInt()
        return "Downloading '$name' — ${formatBytes(downloadedBytes)} " +
            "of ${formatBytes(totalBytes)} ($pct%)"
    }

    /**
     * Free space a download needs before it starts (1.0.8). A split
     * file's parts and the joined output coexist during the join, so
     * it needs roughly twice its size; the viewer warns with this
     * number BEFORE the tap instead of failing silently after GBs.
     */
    fun downloadNeededBytes(sizeBytes: Long, partCount: Int): Long =
        if (sizeBytes <= 0) 0
        else if (partCount > 1) sizeBytes * 2 + 100_000_000L
        else sizeBytes

    /** Overall bytes done for a split download, clamped to the total. */
    fun splitDoneBytes(
        completedPartsBytes: Long,
        currentPartDownloadedBytes: Long,
        totalBytes: Long,
    ): Long {
        val done = completedPartsBytes.coerceAtLeast(0) +
            currentPartDownloadedBytes.coerceAtLeast(0)
        return if (totalBytes > 0) done.coerceAtMost(totalBytes) else done
    }

    /**
     * In-viewer progress line (1.0.8): "Part 2 of 4 · 1.2 GB of
     * 5.4 GB (22%) · 8.0 MB/s". The part segment is omitted for a
     * single-part file and the speed segment when unknown, so the
     * line never shows a made-up number.
     */
    fun downloadProgressLabel(
        partIndex: Int,
        partCount: Int,
        doneBytes: Long,
        totalBytes: Long,
        speedBps: Long,
    ): String = buildString {
        if (partCount > 1) {
            append("Part ${partIndex.coerceIn(1, partCount)} of $partCount · ")
        }
        if (totalBytes > 0) {
            val pct = (doneBytes.coerceIn(0, totalBytes) * 100 /
                totalBytes).toInt()
            append("${formatBytes(doneBytes)} of " +
                "${formatBytes(totalBytes)} ($pct%)")
        } else {
            append(formatBytes(doneBytes))
        }
        if (speedBps > 0) append(" · ${formatSpeed(speedBps)}")
    }
}
