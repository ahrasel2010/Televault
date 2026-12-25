package app.televault.core

import java.io.File

/**
 * Pure gallery / picker decisions, kept Android-free so the rules that
 * decide what the user sees are unit-testable. (0.2.2: a video that was
 * uploaded and sent did not appear in the Videos tab; these helpers pin
 * down the filter, the scan-replace guard and the folder-picker rules.)
 */
object GalleryLogic {

    /** Minimal shape the gallery filter needs; FileEntity adapts to it. */
    data class GalleryItem(
        val chatId: Long,
        val name: String,
        val mimeType: String,
    )

    /**
     * What the Gallery grid shows for a folder filter + kind tab.
     * A null [folderChatId] means "All folders": every folder's files
     * are candidates, so a file uploaded into any folder still shows.
     */
    fun <T> visible(
        items: List<T>,
        folderChatId: Long?,
        kind: MediaKind,
        chatIdOf: (T) -> Long,
        nameOf: (T) -> String,
        mimeOf: (T) -> String,
    ): List<T> = items.filter {
        (folderChatId == null || chatIdOf(it) == folderChatId) &&
            mediaKindOf(mimeOf(it), nameOf(it)) == kind
    }

    // ---- Cloud back navigation (1.0.10) ----

    /** What one Back press in Cloud does, in priority order. */
    enum class CloudBackAction {
        /** Selection open: Back only clears it. */
        ClearSelection,
        /** Entered from Folders/dashboard: Back returns there. */
        ReturnToOrigin,
        /** Folder picked by chip inside Cloud: Back shows All. */
        ShowAllFolders,
        /** Plain All view: Back leaves Cloud (parent handler). */
        LeaveCloud,
    }

    /**
     * 1.0.10: opening a folder from the Folders grid landed in
     * Cloud with only a folder filter, so Back cleared the filter
     * and dumped the user into All folders instead of returning
     * to the Folders grid they came from. The entry origin is now
     * remembered: origin entry backs out to that screen, a chip
     * pick inside Cloud backs out to All, and selection always
     * closes first. (An open viewer is a dialog with its own
     * Back handler, so it closes before this is consulted.)
     */
    fun cloudBackAction(
        hasSelection: Boolean,
        folderChatId: Long?,
        returnTab: Int?,
    ): CloudBackAction = when {
        hasSelection -> CloudBackAction.ClearSelection
        returnTab != null -> CloudBackAction.ReturnToOrigin
        folderChatId != null -> CloudBackAction.ShowAllFolders
        else -> CloudBackAction.LeaveCloud
    }

    // ---- Offline files sections (1.0.9) ----

    /**
     * Offline files tabs: everything, then images, videos and
     * documents apart — the three kinds never mix in their own
     * section, and All is the only mixed view.
     */
    enum class OfflineSection(val label: String, val kind: MediaKind?) {
        All("All", null),
        Images("Images", MediaKind.Photo),
        Videos("Videos", MediaKind.Video),
        Documents("Documents", MediaKind.File),
    }

    /** Files belonging to one offline [section], order preserved. */
    fun <T> offlineSection(
        items: List<T>,
        section: OfflineSection,
        nameOf: (T) -> String,
        mimeOf: (T) -> String,
    ): List<T> {
        val kind = section.kind ?: return items
        return items.filter { mediaKindOf(mimeOf(it), nameOf(it)) == kind }
    }

    /** Count per offline section, for the tab labels. */
    fun <T> offlineSectionCounts(
        items: List<T>,
        nameOf: (T) -> String,
        mimeOf: (T) -> String,
    ): Map<OfflineSection, Int> =
        OfflineSection.entries.associateWith { section ->
            offlineSection(items, section, nameOf, mimeOf).size
        }

    /**
     * Whether a folder rescan may replace the local index rows.
     *
     * A scan that finds nothing while the index already has files is
     * almost certainly a transient failure (history not loaded yet,
     * network hiccup, chat not opened) — replacing would make every
     * file in the folder vanish from the Gallery until the next scan.
     * Keep the old rows instead; a genuinely emptied folder is handled
     * by explicit delete. Scans merge (union) and never shrink the
     * index: history can return incomplete, and a partial replace
     * silently deletes files from the Gallery. Only an empty index
     * may be "replaced" outright.
     */
    fun shouldReplaceIndex(existingCount: Int, foundCount: Int): Boolean =
        existingCount == 0

    // ---- Auto refresh on app open / foreground (0.5.3) ----

    /**
     * Minimum gap between automatic foreground rescans. Returning
     * from the system picker or a permission dialog also resumes
     * the app, and rescanning every folder on each of those would
     * hammer Telegram for nothing.
     */
    const val AUTO_REFRESH_MIN_INTERVAL_MS = 60_000L

    /**
     * Shorter gap for retrying a stale index. Still a gap: a
     * folder that permanently fails to scan must not turn every
     * picker/permission resume into a full history rescan.
     */
    const val AUTO_REFRESH_STALE_RETRY_MS = 15_000L

    /**
     * Whether coming to the foreground should start a background
     * folder + index rescan. The scan used to run once per login
     * only, so with the process kept alive (HyperOS) reopening the
     * app showed the stale index until a manual Refresh / rescan.
     *
     * Never while a refresh is already running (no duplicate scans).
     * A busy transfer/backup does NOT cancel the request (0.5.4):
     * the repository keeps it pending and runs it when the transfer
     * ends, so a long backup cannot swallow every app-open refresh.
     * Likewise a request that arrives before login/connection is
     * pending, not dropped. This function only answers the throttle
     * question; [lastAutoRefreshMs] 0 (first open in this process)
     * always refreshes, so the throttle can never skip first open.
     */
    fun shouldAutoRefresh(
        nowMs: Long,
        lastAutoRefreshMs: Long,
        indexFresh: Boolean,
        alreadyRunning: Boolean,
        force: Boolean = false,
    ): Boolean {
        if (alreadyRunning) return false
        // 0.5.7: a real return from the background (or cold
        // start / login) always rescans. The throttle only
        // covers quick resumes (picker / permission dialog);
        // applying it to app opens is how refreshes vanished
        // silently for three builds.
        if (force) return true
        if (lastAutoRefreshMs == 0L) return true
        val gap = if (indexFresh) {
            AUTO_REFRESH_MIN_INTERVAL_MS
        } else {
            AUTO_REFRESH_STALE_RETRY_MS
        }
        return nowMs - lastAutoRefreshMs >= gap
    }

    /**
     * 1.0.7: a refresh scan competing with a running backup/upload
     * for the same connection timed out folder by folder and ended
     * as a "Refresh incomplete" warning while nothing was actually
     * wrong (4416-file index, manual backup uploading). The scan is
     * deferred instead — queued visibly, run when the transfer
     * ends. A PAUSED backup/transfer does not block: it may stay
     * paused for days, and the refresh must not queue behind it.
     */
    fun refreshDeferredForTransfer(
        backupRunning: Boolean,
        backupPaused: Boolean,
        transferActive: Boolean,
    ): Boolean = (backupRunning && !backupPaused) || transferActive

    /** Calm queued wording while a backup/transfer holds the scan. */
    const val REFRESH_DEFERRED_STATUS =
        "Refresh queued \u2014 will run after backup"

    /**
     * Short incomplete wording with the real reason, so a genuine
     * failure says why and still offers tap-to-retry. Kept short
     * enough to wrap in its own in-flow row without covering the
     * greeting/avatar (the old overlay pill did).
     */
    fun refreshIncompleteStatus(reason: String?): String {
        val clean = reason?.trim()?.trimEnd('.')?.take(60)
        return if (clean.isNullOrBlank()) {
            "Refresh incomplete \u2014 showing last scan. Tap to retry"
        } else {
            "Refresh incomplete ($clean) \u2014 showing last scan. " +
                "Tap to retry"
        }
    }

    /** How much of a folder's history a scan reads (1.0.1). */
    enum class FolderScanMode { FULL, INCREMENTAL }

    /**
     * 1.0.0 re-walked every folder's whole history on every cold
     * start: 22 folders / 3000+ files, stall retries at each
     * folder's end, and an incomplete walk retried the WHOLE scan
     * — the "Refreshing…" pill sat there for many minutes. Auto
     * refresh now reads only messages newer than the newest one
     * already indexed; the full walk is for first scan (empty
     * index / nothing known yet), manual Refresh / rescan, and
     * Auto Backup's dedup rescan, which must not trust a partial
     * index. The index merges and never shrinks either way.
     */
    fun folderScanMode(
        manualFull: Boolean,
        knownNewestMessageId: Long,
        indexedFiles: Int,
    ): FolderScanMode =
        if (manualFull || knownNewestMessageId <= 0L || indexedFiles == 0) {
            FolderScanMode.FULL
        } else {
            FolderScanMode.INCREMENTAL
        }

    /**
     * Incremental walk stop rule: once a page contains a message
     * at or below the known-newest boundary, everything older is
     * already indexed. Message ids grow with time inside a chat,
     * so newer-than-boundary is exactly the not-yet-indexed tail.
     */
    fun incrementalBoundaryReached(
        pageMessageIds: List<Long>,
        knownNewestMessageId: Long,
    ): Boolean =
        knownNewestMessageId > 0L &&
            pageMessageIds.any { it <= knownNewestMessageId }

    // ---- Folder picker (Upload folder) ----

    /** Folders people usually mean, shown first in the picker. */
    val KNOWN_FOLDERS = listOf(
        "DCIM", "Pictures", "Movies", "Download", "Downloads",
        "Documents", "Music", "WhatsApp", "Telegram",
    )

    /** Hidden (dot) folders never show in the picker. */
    fun isHiddenFolder(name: String): Boolean = name.startsWith(".")

    /**
     * Picker order: known media folders first (in [KNOWN_FOLDERS]
     * order), then the rest alphabetically. Hidden folders excluded.
     */
    fun sortPickerFolders(dirs: List<File>): List<File> {
        val visible = dirs.filter { !isHiddenFolder(it.name) }
        val knownRank = KNOWN_FOLDERS.withIndex()
            .associate { (index, name) -> name.lowercase() to index }
        return visible.sortedWith(
            compareBy(
                { knownRank[it.name.lowercase()] ?: Int.MAX_VALUE },
                { it.name.lowercase() },
            ),
        )
    }

    /** True when [dir] is the storage root itself (upload blocked). */
    fun isStorageRoot(dir: File, storageRoot: File): Boolean =
        dir.absolutePath == storageRoot.absolutePath

    /**
     * Folder uploads above this many files need an explicit extra
     * confirmation showing the count — one wrong tap must not queue
     * thousands of files.
     */
    const val LARGE_FOLDER_FILE_COUNT = 200

    fun needsLargeFolderConfirmation(fileCount: Int): Boolean =
        fileCount > LARGE_FOLDER_FILE_COUNT
}
