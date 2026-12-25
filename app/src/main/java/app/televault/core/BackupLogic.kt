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

    /**
     * When the next scheduled run becomes due. Never ran = due right
     * now (enabling Auto Backup must not wait a full interval for the
     * first run). The result may be in the past: that is exactly how
     * "overdue since …" is shown, instead of the old estimate that
     * clamped overdue to "about now" forever and hid a 9-day stall
     * behind a plausible-looking line (2026-12-24).
     */
    fun dueAtMs(schedule: BackupSchedule, lastRunFinishedMs: Long): Long =
        if (lastRunFinishedMs <= 0) 0L
        else lastRunFinishedMs + periodicIntervalMs(schedule)

    fun isDue(schedule: BackupSchedule, lastRunFinishedMs: Long, nowMs: Long): Boolean =
        nowMs >= dueAtMs(schedule, lastRunFinishedMs)

    /**
     * Whether to enqueue a backup run for one account slot, given
     * what is already queued for that slot ([queuedManual]: null =
     * nothing queued, false = an automatic/due run, true = a manual
     * "Back up now"). Automatic checks never stack duplicates, and
     * a manual tap is never dropped behind a merely-queued due run
     * (that run may be waiting for charging, which manual bypasses)
     * — but a second manual tap while one is already queued adds
     * nothing. Runs for DIFFERENT accounts always queue: they run
     * one after another, never in parallel, never into the wrong
     * account.
     */
    fun shouldQueueBackup(queuedManual: Boolean?, manual: Boolean): Boolean =
        when {
            queuedManual == null -> true
            manual && !queuedManual -> true
            else -> false
        }

    /** Why a due backup cannot start yet. Empty = conditions are met. */
    enum class BackupWait {
        Paused, Wifi, MobileData, AnyNetwork, Charging,
    }

    /**
     * The user's own network/charging choices, checked against the
     * phone's current state. This never relaxes a choice: Wi-Fi only
     * stays Wi-Fi only, it just names the blocker so the screen can
     * say "waiting for Wi-Fi" instead of "about now".
     */
    fun waitingFor(
        network: BackupNetwork,
        chargingOnly: Boolean,
        paused: Boolean,
        isWifi: Boolean,
        isMobile: Boolean,
        isCharging: Boolean,
    ): List<BackupWait> {
        val waits = ArrayList<BackupWait>()
        if (paused) waits += BackupWait.Paused
        if (!networkAllowed(network, isWifi, isMobile)) {
            waits += when (network) {
                BackupNetwork.WifiOnly -> BackupWait.Wifi
                BackupNetwork.MobileOnly -> BackupWait.MobileData
                BackupNetwork.Any -> BackupWait.AnyNetwork
            }
        }
        if (chargingOnly && !isCharging) waits += BackupWait.Charging
        return waits
    }

    /** Human label for one blocker, for the status line. */
    fun waitLabel(wait: BackupWait): String = when (wait) {
        BackupWait.Paused -> "you to resume it (paused)"
        BackupWait.Wifi -> "Wi-Fi"
        BackupWait.MobileData -> "mobile data (Wi-Fi is connected instead)"
        BackupWait.AnyNetwork -> "an internet connection"
        BackupWait.Charging -> "charging"
    }

    /**
     * Minimum gap between automatic due-check attempts. A worker that
     * fails fast (TDLib not ready, scan failed) must not be re-enqueued
     * by every app open in a tight loop; the watchdog re-checks hourly
     * and the constrained due-work fires the moment conditions clear.
     */
    const val MIN_AUTO_ATTEMPT_GAP_MS = 30L * 60 * 1000

    fun autoAttemptAllowed(lastAttemptMs: Long, nowMs: Long): Boolean =
        lastAttemptMs <= 0 || nowMs - lastAttemptMs >= MIN_AUTO_ATTEMPT_GAP_MS

    /**
     * Remaining files to show before a run has scanned. Room only
     * learns about a ticked folder's files during a run, so right
     * after ticking "WhatsApp Video (1 item)" the screen said
     * Remaining: 0 (2026-12-25). Estimate from the ticked folders'
     * item counts minus what is already backed up; the run's own
     * dedup scan replaces this with the exact number.
     */
    fun remainingEstimate(pending: Int, done: Int, selectedItems: Int): Int =
        maxOf(pending, (selectedItems - done).coerceAtLeast(0))

    /** What the Auto Backup status line should say (1.0.12). */
    enum class BackupStatusKind {
        Paused, NoFolders, DueNow, Waiting, NextDue, ImmediatelyUpToDate,
    }

    /**
     * "Immediately" must never show a future clock time as if the
     * user had to wait for it: with files remaining it is due now
     * (or waiting for its named condition); with nothing remaining
     * it is up to date and new files are picked up as they appear.
     * A run that backed up nothing because no folder was ticked
     * does not move the due time at all (worker side), so this
     * stays DueNow until a real run finishes.
     */
    fun statusKind(
        schedule: BackupSchedule,
        paused: Boolean,
        foldersSelected: Int,
        remaining: Int,
        due: Boolean,
        waits: List<BackupWait>,
    ): BackupStatusKind = when {
        paused -> BackupStatusKind.Paused
        foldersSelected <= 0 -> BackupStatusKind.NoFolders
        schedule == BackupSchedule.Immediately && remaining > 0 ->
            if (waits.isEmpty()) {
                BackupStatusKind.DueNow
            } else {
                BackupStatusKind.Waiting
            }
        schedule == BackupSchedule.Immediately ->
            BackupStatusKind.ImmediatelyUpToDate
        due && waits.isEmpty() -> BackupStatusKind.DueNow
        due -> BackupStatusKind.Waiting
        else -> BackupStatusKind.NextDue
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

    // ---- Junk filtering (app resources, icons, caches) ----

    /**
     * Photos smaller than this are not backed up by default. Real photos
     * and screenshots are far bigger; sub-10 KB "photos" in MediaStore are
     * almost always app icons, notification glyphs, stickers or thumbnails
     * that some app leaked into the media database. Videos are exempt (a
     * short clip can legitimately be small, and video icons do not exist).
     * The user can opt back in from Settings ("Include very small photos").
     */
    const val MIN_PHOTO_BYTES = 10L * 1024

    /**
     * Android resource directory names. A MediaStore item living under one
     * of these (plain or with qualifiers, e.g. "drawable-hdpi-v4",
     * "mipmap-xxxhdpi", "values-v21", "layout-land") is part of an app's
     * UI, never a user photo. "res" is the parent of all of them.
     */
    private val RESOURCE_DIR_NAMES = setOf(
        "drawable", "mipmap", "layout", "values", "raw", "res",
    )

    /**
     * Resource dirs whose plain name is also a plausible user folder
     * ("Color", "Font", "Menu"…): only the qualified Android forms
     * ("color-night", "xml-v26", …) count as junk.
     */
    private val QUALIFIED_ONLY_RESOURCE_DIRS = setOf(
        "menu", "anim", "animator", "color", "font", "xml",
        "transition", "interpolator", "navigation",
    )

    /** Plain names that are junk even without qualifiers. */
    private val JUNK_DIR_NAMES = setOf(
        "assets", "cache", "caches", "thumbnails", "thumbnail",
        "app_cache", "image_cache", "disk_cache",
    )

    private fun pathSegments(path: String?): List<String> =
        (path ?: "")
            .replace('\\', '/')
            .split('/')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it != "." }

    private val ANDROID_QUALIFIERS = setOf(
        "land", "port", "night", "notnight", "ldpi", "mdpi", "hdpi",
        "xhdpi", "xxhdpi", "xxxhdpi", "nodpi", "anydpi", "tvdpi",
        "small", "normal", "large", "xlarge", "long", "notlong",
        "round", "notround", "car", "desk", "television", "appliance",
        "watch", "vrheadset", "ldltr", "ldrtl",
    )

    private fun isAndroidQualifier(chunk: String): Boolean =
        chunk in ANDROID_QUALIFIERS ||
            chunk.matches(Regex("v\\d+")) ||
            chunk.matches(Regex("(sw|w|h)\\d+dp")) ||
            chunk.matches(Regex("\\d+dpi")) ||
            chunk.matches(Regex("mcc\\d+")) ||
            chunk.matches(Regex("mnc\\d+")) ||
            // Language/region qualifiers: en, bn, en-rUS handled by
            // first chunk being a 2-3 letter language code ONLY for
            // values/menu style dirs is ambiguous; require the full
            // segment to have a second chunk for those (checked by
            // caller via segment shape) — plain "values-en" is junk,
            // "raw-photos" is not because "photos" is not a code.
            chunk.matches(Regex("[a-z]{2,3}"))

    private fun isJunkSegment(segment: String): Boolean {
        // Hidden folders (.thumbnails, .cache, .trashed, …) are app-private.
        if (segment.startsWith(".")) return true
        if (segment in JUNK_DIR_NAMES) return true
        if (segment.endsWith("_cache") || segment.endsWith("-cache")) return true
        // Resource dirs: "drawable" or qualified "drawable-hdpi-v4".
        // The qualifier must be a real Android qualifier, so a user
        // folder like "raw-photos-2024" or "layout-ideas" still backs
        // up; only leaked resource dirs are excluded.
        val base = segment.substringBefore('-')
        val firstQualifier = segment.removePrefix("$base-").substringBefore('-')
        val qualified = segment != base && isAndroidQualifier(firstQualifier)
        if (base in RESOURCE_DIR_NAMES && (segment == base || qualified)) return true
        if (base in QUALIFIED_ONLY_RESOURCE_DIRS && qualified) return true
        return false
    }

    /**
     * True when a MediaStore item's location marks it as app junk rather
     * than a user photo/video. Both the relative path and the bucket
     * (source folder) name are checked, because either can be missing
     * depending on Android version. Note "Android/media/…" is NOT junk:
     * WhatsApp/Telegram media lives there. Only "Android/data" and
     * "Android/obb" (app-private storage) are excluded.
     */
    fun isJunkSourcePath(relativePath: String?, bucketName: String?): Boolean {
        val segments = pathSegments(relativePath)
        if (segments.any { isJunkSegment(it) }) return true
        for (i in 0 until segments.size - 1) {
            if (segments[i] == "android" &&
                (segments[i + 1] == "data" || segments[i + 1] == "obb")
            ) {
                return true
            }
        }
        // Bucket name alone (e.g. "drawable-hdpi-v4") when no path is known.
        val bucketSegments = pathSegments(bucketName)
        if (bucketSegments.any { isJunkSegment(it) }) return true
        return false
    }

    /**
     * Final gate for one scanned item: junk locations never back up, and
     * tiny photos are skipped unless the user opted in. [relativePath] may
     * be null for rows queued by older versions; bucket + size still catch
     * the leaked-icon case.
     */
    fun shouldBackUp(
        relativePath: String?,
        bucketName: String?,
        kind: MediaKind,
        sizeBytes: Long,
        includeSmallPhotos: Boolean = false,
    ): Boolean {
        if (sizeBytes <= 0) return false
        if (isJunkSourcePath(relativePath, bucketName)) return false
        if (kind == MediaKind.Photo && !includeSmallPhotos && sizeBytes < MIN_PHOTO_BYTES) {
            return false
        }
        return true
    }

    // ---- Source folder selection ----

    /** Stable key for one source folder: volume + bucket + kind. */
    fun sourceFolderKey(volume: String, bucketId: Long, kind: MediaKind): String =
        "$volume|$bucketId|${kind.name}"

    /** Default is selected; only folders the user unticked are excluded. */
    /**
     * A source folder backs up when the user has not unticked it AND,
     * once the known-folder list exists, it is a folder the user has
     * seen before. Brand-new folders (a new app creating a media
     * folder after "Select none") stay OFF until ticked in Settings:
     * nothing new uploads without the user's say-so.
     * [knownKeys] null = list not initialised yet (first run: every
     * current folder counts as known).
     */
    fun isSourceFolderSelected(
        folderKey: String,
        excludedKeys: Set<String>,
        knownKeys: Set<String>? = null,
    ): Boolean =
        folderKey !in excludedKeys &&
            (knownKeys == null || folderKey in knownKeys)

    /** One scanned item, reduced to what folder grouping needs. */
    data class SourceFolderItem(
        val folderKey: String,
        val bucketName: String,
        val kind: MediaKind,
        val sizeBytes: Long,
    )

    /** One row of the Settings folder picker. */
    data class SourceFolderSummary(
        val folderKey: String,
        val bucketName: String,
        val kind: MediaKind,
        val itemCount: Int,
        val totalBytes: Long,
    )

    /**
     * Groups scanned items into source folders for the picker, biggest
     * folders first (Camera/Screenshots/WhatsApp on top), name as tiebreak.
     * Junk must already be filtered out by the caller, so junk folders
     * never appear in the list at all.
     */
    fun summarizeSourceFolders(items: List<SourceFolderItem>): List<SourceFolderSummary> =
        items.groupBy { it.folderKey }
            .map { (key, group) ->
                SourceFolderSummary(
                    folderKey = key,
                    bucketName = group.first().bucketName,
                    kind = group.first().kind,
                    itemCount = group.size,
                    totalBytes = group.sumOf { it.sizeBytes },
                )
            }
            .sortedWith(
                compareByDescending<SourceFolderSummary> { it.itemCount }
                    .thenBy { it.bucketName.lowercase() }
                    .thenBy { it.kind.name },
            )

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

    /**
     * Whether a 'deleted' tombstone (user trashed/permanently deleted
     * this content from the Gallery) blocks Auto Backup from putting
     * it back. [tombstoneFolderChatIds] are the folders the tombstone
     * rows point at (0 = folder unknown). Rules:
     * - Tombstone for the target folder (or unknown folder): always
     *   blocks, including the copy-existing-into-folder path — the
     *   user deleted that folder's copy on purpose.
     * - Tombstone only for other folders: blocks a fresh upload when
     *   no live copy exists anywhere (deleting the only copy must not
     *   be undone by the next backup run), but does not block adding
     *   a live copy to a new source folder.
     * Restoring from Trash clears the tombstone, so a restored file
     * backs up normally again.
     */
    fun tombstoneBlocks(
        tombstoneFolderChatIds: Collection<Long>,
        targetChatId: Long,
        liveCopyExists: Boolean,
    ): Boolean {
        if (tombstoneFolderChatIds.isEmpty()) return false
        if (tombstoneFolderChatIds.any { it == 0L || it == targetChatId }) {
            return true
        }
        return !liveCopyExists
    }

    /**
     * Whether a DONE backup row still proves a backup: the target
     * folder must still exist and a complete, non-trashed indexed
     * file with the item's hash must still be present. A DONE row
     * alone proves nothing (folder/message may have been deleted in
     * Telegram since); when this returns false the item is requeued.
     */
    fun doneStillValid(
        itemFolderChatId: Long,
        knownFolderChatIds: Set<Long>,
        hashInIndex: Boolean,
    ): Boolean {
        if (!hashInIndex) return false
        if (itemFolderChatId != 0L && itemFolderChatId !in knownFolderChatIds) {
            return false
        }
        return true
    }

    /**
     * Pre-queue dedup gate (0.5.2): a pending item whose hash is
     * already known AND already present in its target folder's
     * freshly scanned Telegram index is done — it must not enter
     * the queue count at all. This is what stops an update /
     * re-enable from showing "4623 to back up" when 2000+ are
     * already on Telegram: those count as already backed up, not
     * as work. Hash present only in a DIFFERENT folder does not
     * pass here; the worker's copy-to-folder path handles that.
     * Unknown target folder (0) never passes: nothing is proven.
     */
    fun alreadyInTargetFolder(
        sha256: String?,
        targetChatId: Long,
        hashesInTargetFolder: Set<String>,
    ): Boolean =
        !sha256.isNullOrBlank() && targetChatId != 0L &&
            sha256 in hashesInTargetFolder

    /**
     * Guard for DONE re-verification: if a large share of DONE rows
     * suddenly "lost" their Telegram copy in a folder that still
     * exists, the index scan is incomplete — requeueing them all
     * is exactly how duplicates get uploaded. In that case keep
     * the DONE rows (the per-item hash gate still protects any
     * genuinely pending file) and let the next full scan decide.
     * A handful of missing copies is real (user deleted messages)
     * and requeues normally. Folder-gone rows are not counted
     * here; recreating a deleted folder is legitimate.
     */
    fun indexLooksIncomplete(doneCount: Int, missingHashCount: Int): Boolean {
        if (missingHashCount <= 20) return false
        if (doneCount <= 0) return false
        return missingHashCount * 4 > doneCount
    }

    /** One indexed Telegram file, for duplicate-copy detection. */
    data class IndexedCopy(
        val chatId: Long,
        val messageId: Long,
        val sha256: String,
        val trashed: Boolean,
        val complete: Boolean,
    )

    /**
     * Extra copies of the same content in the SAME folder (the
     * duplicate-upload accident): keep the earliest message, every
     * later complete, non-trashed copy with the same hash is an
     * extra the user may remove. Same hash in different folders is
     * intentional (source-folder copies) and never an extra.
     * Blank hashes prove nothing and are ignored.
     */
    fun duplicateExtras(copies: List<IndexedCopy>): List<IndexedCopy> =
        copies
            .filter { it.sha256.isNotBlank() && !it.trashed && it.complete }
            .groupBy { it.chatId to it.sha256 }
            .values
            .flatMap { group ->
                group.sortedBy { it.messageId }.drop(1)
            }

    /** Telegram's per-file limit: 2 GB free, 4 GB Premium. */
    fun maxUploadBytes(isPremium: Boolean): Long =
        if (isPremium) 4_000_000_000L else 2_000_000_000L

    fun isTooLarge(sizeBytes: Long, isPremium: Boolean): Boolean =
        sizeBytes > maxUploadBytes(isPremium)
}
