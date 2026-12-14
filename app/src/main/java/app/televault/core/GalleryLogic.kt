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

    /**
     * Whether a folder rescan may replace the local index rows.
     *
     * A scan that finds nothing while the index already has files is
     * almost certainly a transient failure (history not loaded yet,
     * network hiccup, chat not opened) — replacing would make every
     * file in the folder vanish from the Gallery until the next scan.
     * Keep the old rows instead; a genuinely emptied folder is handled
     * by explicit delete, and the next successful scan still replaces.
     */
    fun shouldReplaceIndex(existingCount: Int, foundCount: Int): Boolean =
        foundCount > 0 || existingCount == 0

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
