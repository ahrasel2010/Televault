package app.televault.core

import java.io.File
import java.util.Locale

/**
 * Pure Phase 3 decisions: search matching, dashboard maths, Trash
 * retention, local file-manager safety and multi-account directory
 * naming. Android/TDLib-free so every rule is unit-tested.
 */
object Phase3Logic {

    // ---- Search ----

    data class SearchQuery(
        val text: String = "",
        val folderChatId: Long? = null,
        val kind: MediaKind? = null,
        val fromEpochSeconds: Long = 0,
        val toEpochSeconds: Long = Long.MAX_VALUE,
        val minSizeBytes: Long = 0,
        val maxSizeBytes: Long = Long.MAX_VALUE,
    )

    /**
     * Offline index search: every word in [SearchQuery.text] must appear
     * in the file name or its folder name (case-insensitive), and the
     * folder/kind/date/size filters must all hold.
     */
    fun matchesSearch(
        name: String,
        folderName: String,
        mimeType: String,
        epochSeconds: Long,
        sizeBytes: Long,
        folderChatId: Long,
        query: SearchQuery,
    ): Boolean {
        if (query.folderChatId != null && query.folderChatId != folderChatId) return false
        if (query.kind != null && mediaKindOf(mimeType, name) != query.kind) return false
        if (epochSeconds < query.fromEpochSeconds) return false
        if (epochSeconds > query.toEpochSeconds) return false
        if (sizeBytes < query.minSizeBytes || sizeBytes > query.maxSizeBytes) return false
        val words = query.text.trim().lowercase(Locale.ROOT)
            .split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val haystack = (name + " " + folderName).lowercase(Locale.ROOT)
        return words.all { it in haystack }
    }

    // ---- Dashboard ----

    /** "12.34 GB" style total for the dashboard headline. */
    fun formatGb(bytes: Long): String {
        if (bytes < 0) return "0 GB"
        val gb = bytes / 1_000_000_000.0
        return if (gb >= 100) {
            String.format(Locale.US, "%.0f GB", gb)
        } else {
            String.format(Locale.US, "%.2f GB", gb)
        }
    }

    data class KindTotals(val count: Int = 0, val bytes: Long = 0)

    /** Photos/Videos/Files totals from (mime, name, size) triples. */
    fun kindTotals(items: List<Triple<String, String, Long>>): Map<MediaKind, KindTotals> {
        val out = mutableMapOf<MediaKind, KindTotals>()
        for ((mime, name, size) in items) {
            val kind = mediaKindOf(mime, name)
            val prev = out[kind] ?: KindTotals()
            out[kind] = KindTotals(prev.count + 1, prev.bytes + size.coerceAtLeast(0))
        }
        return out
    }

    /** True when [epochSeconds] falls in the same month as [nowEpochSeconds] (UTC-free: caller passes local month bounds). */
    fun inRange(epochSeconds: Long, fromInclusive: Long, toExclusive: Long): Boolean =
        epochSeconds in fromInclusive until toExclusive

    // ---- Trash ----

    const val TRASH_RETENTION_MS = 30L * 24 * 60 * 60 * 1000

    /** Whole days left before a trashed file is permanently deleted. */
    fun trashDaysLeft(trashedAtMs: Long, nowMs: Long): Int {
        if (trashedAtMs <= 0) return 30
        val leftMs = trashedAtMs + TRASH_RETENTION_MS - nowMs
        if (leftMs <= 0) return 0
        return ((leftMs + 24L * 60 * 60 * 1000 - 1) / (24L * 60 * 60 * 1000)).toInt()
    }

    fun trashExpired(trashedAtMs: Long, nowMs: Long): Boolean =
        trashedAtMs > 0 && nowMs - trashedAtMs >= TRASH_RETENTION_MS

    /** Short "days left" label shown on Trash gallery cells. */
    fun trashDaysLabel(trashedAtMs: Long, nowMs: Long): String =
        when (val days = trashDaysLeft(trashedAtMs, nowMs)) {
            0 -> "Deleting soon"
            1 -> "1 day left"
            else -> "$days days left"
        }

    // ---- Local file manager ----

    /**
     * Paths where delete/move deserves an extra warning: Android app
     * data, system-looking trees and the storage root itself.
     */
    fun isDangerousPath(path: String): Boolean {
        val p = path.replace('\\', '/').lowercase(Locale.ROOT)
        if (p == "/storage/emulated/0" || p == "/sdcard") return true
        val dangerous = listOf(
            "/android/data", "/android/obb", "/android/media/.thumbnails",
            "/system", "/vendor", "/proc", "/dev",
        )
        return dangerous.any { p == it || p.contains("$it/") || p.endsWith(it) }
    }

    /** Folders first, then files, each alphabetical (case-insensitive). */
    fun sortLocalEntries(entries: List<File>): List<File> =
        entries.sortedWith(
            compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }),
        )

    /**
     * A name that does not collide with [existing]: "a.txt" -> "a (1).txt"
     * -> "a (2).txt". Extensionless names get " (1)" appended.
     */
    fun uniqueName(existing: Set<String>, wanted: String): String {
        if (wanted !in existing) return wanted
        val dot = wanted.lastIndexOf('.')
        val base = if (dot > 0) wanted.substring(0, dot) else wanted
        val ext = if (dot > 0) wanted.substring(dot) else ""
        var n = 1
        while (true) {
            val candidate = "$base ($n)$ext"
            if (candidate !in existing) return candidate
            n++
        }
    }

    // ---- Download file names (path traversal safety) ----

    /**
     * Turns an untrusted file name (Telegram caption / message file
     * name, another user's shared file) into a single safe path
     * segment: directory parts, "..", drive/UNC prefixes, control
     * characters and leading dots are stripped, so joining the result
     * onto a download directory can never escape it. Unicode letters
     * (e.g. Bangla names) are kept. The extension survives truncation.
     * UI download/share code must use this (or [safeChildFile]) for
     * every name that came from Telegram.
     */
    fun sanitizeDownloadName(rawName: String?): String {
        var name = (rawName ?: "")
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), "_")
            .trim()
            .trimStart('.')
            .trim()
        if (name.isBlank() || name == "." || name == "..") return "file"
        // Windows-reserved / separator leftovers inside the segment.
        name = name.replace(Regex("[:*?\"<>|]"), "_")
        val maxChars = 120
        if (name.length > maxChars) {
            val dot = name.lastIndexOf('.')
            val ext = if (dot > 0 && name.length - dot <= 16) {
                name.substring(dot)
            } else {
                ""
            }
            name = name.substring(0, maxChars - ext.length).trimEnd('.', ' ') + ext
        }
        return name.ifBlank { "file" }
    }

    /**
     * [rawName] sanitised and joined onto [dir], or null when the
     * result would not be a direct child of [dir] (defence in depth:
     * canonical-path check on top of [sanitizeDownloadName]).
     */
    fun safeChildFile(dir: File, rawName: String?): File? {
        val child = File(dir, sanitizeDownloadName(rawName))
        val parent = runCatching { dir.canonicalFile }.getOrNull() ?: return null
        val canonical = runCatching { child.canonicalFile }.getOrNull() ?: return null
        return if (canonical.parentFile == parent) child else null
    }

    // ---- Multi-account ----

    /**
     * Directory name for an account slot's TDLib database. Slot ids are
     * generated by the app ("slot1", "slot2", …); anything unexpected is
     * sanitised so a stored value can never escape filesDir.
     */
    fun accountDirName(slotId: String): String {
        val clean = slotId.lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .take(40)
        return "tdlib-" + clean.ifBlank { "main" }
    }

    fun accountFilesDirName(slotId: String): String =
        accountDirName(slotId) + "-files"

    /** Next free slot id given the existing ones ("slot1" is the original account). */
    fun nextSlotId(existing: Collection<String>): String {
        var n = 2
        while ("slot$n" in existing) n++
        return "slot$n"
    }

    /**
     * Slots in numeric order (slot2 before slot10). There is no
     * artificial account limit — 10, 20 or more accounts must list,
     * switch and back up independently; plain lexicographic sort
     * put slot10 second and made long lists confusing.
     */
    fun sortedSlots(slots: Collection<String>): List<String> =
        slots.distinct().sortedWith(
            compareBy(
                { it.removePrefix("slot").toIntOrNull() ?: Int.MAX_VALUE },
                { it },
            ),
        )

    /**
     * Slots that hold the SAME Telegram user id as another slot
     * (the same account added twice). Blank ids (never logged in)
     * never count. Duplicate slots must not run Auto Backup: two
     * configs uploading into one account would double-upload and
     * fight over the same folders.
     */
    fun duplicateSlots(userIdBySlot: Map<String, String>): Set<String> {
        val byUser = userIdBySlot.entries
            .filter { it.value.isNotBlank() }
            .groupBy({ it.value }, { it.key })
        return byUser.values.filter { it.size > 1 }.flatten().toSet()
    }
}
