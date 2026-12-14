package app.televault.core

/**
 * Pure Auto Backup decisions (Phase 2): schedule, network policy, folder
 * naming and deduplication. Android/WorkManager/TDLib-free so every rule is
 * unit-tested; the worker and UI only wire these to real system state.
 */

enum class BackupSchedule(val label: String) {
    Immediately("Immediately"),
    Daily("Daily"),
    Every2Days("Every 2 days"),
    Every3Days("Every 3 days"),
    Weekly("Weekly"),
    Monthly("Monthly"),
}

enum class BackupNetwork(val label: String) {
    WifiOnly("Wi-Fi only"),
    MobileOnly("Mobile data only"),
    Any("Wi-Fi or mobile data"),
}

object BackupLogic {
    /** WorkManager periodic work cannot run more often than every 15 minutes. */
    const val MIN_PERIODIC_MS = 15L * 60 * 1000
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /**
     * How often the periodic backup check runs for [schedule].
     * "Immediately" is a 15-minute periodic backstop (WorkManager's minimum)
     * plus a MediaStore content observer while the app process is alive;
     * Android gives no way to wake a killed app the instant a photo appears.
     * "Monthly" is 30 days: WorkManager intervals are durations, not calendar
     * months, and a drifting day-of-month is fine for a backup.
     */
    fun periodicIntervalMs(schedule: BackupSchedule): Long = when (schedule) {
        BackupSchedule.Immediately -> MIN_PERIODIC_MS
        BackupSchedule.Daily -> DAY_MS
        BackupSchedule.Every2Days -> 2 * DAY_MS
        BackupSchedule.Every3Days -> 3 * DAY_MS
        BackupSchedule.Weekly -> 7 * DAY_MS
        BackupSchedule.Monthly -> 30 * DAY_MS
    }

    /**
     * Flex window at the end of each period during which the run may start.
     * A wide flex lets WorkManager pick a moment when Wi-Fi/charging
     * constraints hold instead of missing the whole period. Zero for the
     * 15-minute "Immediately" check (flex must be smaller than the period).
     */
    fun flexIntervalMs(schedule: BackupSchedule): Long {
        val interval = periodicIntervalMs(schedule)
        if (interval <= MIN_PERIODIC_MS) return 0
        return minOf(interval / 4, 6L * 60 * 60 * 1000)
    }

    /** Rough "next backup" estimate for the UI; WorkManager decides the real moment. */
    fun nextBackupEstimateMs(
        schedule: BackupSchedule,
        lastRunFinishedMs: Long,
        nowMs: Long,
    ): Long {
        // Never ran: first periodic window ends one interval after enabling.
        if (lastRunFinishedMs <= 0) return nowMs + periodicIntervalMs(schedule)
        val next = lastRunFinishedMs + periodicIntervalMs(schedule)
        // Overdue (constraints were not met): it runs at the next good window.
        return maxOf(next, nowMs)
    }

    /**
     * Whether the current network satisfies the user's choice.
     * [isWifi] = Wi-Fi/Ethernet transport, [isMobile] = cellular transport.
     * WorkManager has no "cellular only" constraint, so the worker checks
     * this itself and retries later when the wrong network is active.
     * A VPN rides on top of a transport; callers pass the underlying
     * transports, so VPN-over-Wi-Fi still counts as Wi-Fi.
     */
    fun networkAllowed(policy: BackupNetwork, isWifi: Boolean, isMobile: Boolean): Boolean =
        when (policy) {
            BackupNetwork.WifiOnly -> isWifi
            BackupNetwork.MobileOnly -> isMobile && !isWifi
            BackupNetwork.Any -> isWifi || isMobile
        }

    // ---- Folder naming ----

    private val RESERVED_NAMES = setOf(
        Registry.CHANNEL_TITLE.lowercase(),
        "televault registry",
    )

    /**
     * Turns a MediaStore bucket (source folder) name into a safe TeleVault
     * folder name. Photos and Videos always get separate folders, even when
     * they come from the same source folder ("Camera (Photos)" /
     * "Camera (Videos)"), so the two kinds never mix.
     */
    fun folderNameFor(bucketName: String?, kind: MediaKind): String {
        val clean = cleanBucketName(bucketName)
        val suffix = when (kind) {
            MediaKind.Photo -> " (Photos)"
            MediaKind.Video -> " (Videos)"
            MediaKind.File -> " (Files)"
        }
        return (clean + suffix).take(80).trim()
    }

    fun cleanBucketName(bucketName: String?): String {
        var name = (bucketName ?: "")
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.', ' ')
        // A bucket literally named like our registry must never be adopted.
        if (name.lowercase() in RESERVED_NAMES) name = "$name (phone)"
        if (name.isBlank()) name = "Other"
        return name.take(64).trim()
    }

    /**
     * Picks a folder name for a new bucket that does not collide with
     * [takenNames] (other buckets' folders, compared case-insensitively).
     * The first bucket keeps the plain name; later same-named buckets
     * (e.g. "Camera" on internal storage and on an SD card) get " (2)",
     * " (3)", … The chosen name is stored in the mapping table, so it
     * stays stable across runs.
     */
    fun disambiguateFolderName(desired: String, takenNames: Collection<String>): String {
        val taken = takenNames.map { it.lowercase() }.toSet()
        if (desired.lowercase() !in taken) return desired
        var n = 2
        while (true) {
            val candidate = "$desired ($n)"
            if (candidate.lowercase() !in taken) return candidate
            n++
        }
    }

    /**
     * Source folder name for a MediaStore item: bucket name when present,
     * else the last relative-path segment ("DCIM/Camera/" -> "Camera",
     * ".../WhatsApp/Media/WhatsApp Images/" -> "WhatsApp Images").
     */
    fun bucketNameFrom(bucketDisplayName: String?, relativePath: String?): String {
        bucketDisplayName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val segments = (relativePath ?: "")
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return segments.lastOrNull() ?: "Other"
    }

    // ---- Deduplication ----

    enum class DedupDecision {
        /** Already backed up and unchanged: skip without hashing. */
        SkipUnchanged,

        /** New or changed item: hash it, then check [hashAlreadyKnown]. */
        NeedsHash,

        /** Hash matches a file already on Telegram: mark done, do not upload. */
        SkipDuplicateHash,

        /** Hash is new: upload it. */
        Upload,
    }

    /**
     * First dedup gate, before any hashing: an item whose MediaStore id,
     * size and modified time all match the backed-up record is unchanged,
     * so re-hashing it (expensive for big videos) is pointless.
     */
    fun decideBeforeHash(
        previouslyDone: Boolean,
        previousSizeBytes: Long,
        previousDateModifiedSeconds: Long,
        currentSizeBytes: Long,
        currentDateModifiedSeconds: Long,
    ): DedupDecision =
        if (previouslyDone &&
            previousSizeBytes == currentSizeBytes &&
            previousDateModifiedSeconds == currentDateModifiedSeconds &&
            currentSizeBytes > 0
        ) {
            DedupDecision.SkipUnchanged
        } else {
            DedupDecision.NeedsHash
        }

    /**
     * Second gate, after hashing: covers a MediaStore id change (file
     * moved/copied, new phone scan), a duplicate copy in another folder,
     * and files the user already uploaded manually — the hash is the
     * identity, not the id or the name.
     */
    fun decideAfterHash(hashAlreadyKnown: Boolean): DedupDecision =
        if (hashAlreadyKnown) DedupDecision.SkipDuplicateHash else DedupDecision.Upload

    /**
     * Same content already on Telegram, but in a different folder than
     * this item's source folder (e.g. a Camera photo copied into
     * WhatsApp): bytes must not upload again, yet the file should still
     * appear in its source folder. The worker therefore re-sends the
     * existing Telegram file into the target folder (no byte upload).
     * Same folder, or unknown location: nothing to copy.
     */
    fun copyToFolderNeeded(existingChatId: Long, targetChatId: Long): Boolean =
        existingChatId != 0L && targetChatId != 0L && existingChatId != targetChatId

    /** Telegram's per-file limit: 2 GB free, 4 GB Premium. */
    fun maxUploadBytes(isPremium: Boolean): Long =
        if (isPremium) 4_000_000_000L else 2_000_000_000L

    fun isTooLarge(sizeBytes: Long, isPremium: Boolean): Boolean =
        sizeBytes > maxUploadBytes(isPremium)
}
