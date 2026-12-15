package app.televault.core

import java.io.File

/**
 * Pure logic for the local file manager (Phase 3 remainder, ships with the
 * Phase 4 build). No Android imports: everything here is unit-testable on
 * the JVM. The Compose screen in ui/FileManagerScreen.kt does the actual
 * file IO on a background dispatcher and asks this object for decisions.
 */
object FileManagerLogic {

    /** One row in a folder listing, decoupled from java.io.File. */
    data class Entry(
        val name: String,
        val path: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
        val lastModifiedMillis: Long,
    )

    enum class SortMode { NAME, NEWEST, OLDEST, LARGEST }

    // -----------------------------------------------------------------
    // Listing: hidden filter, search, sort
    // -----------------------------------------------------------------

    /** Dot-files/dot-folders (".thumbnails", ".nomedia" style names). */
    fun isHiddenName(name: String): Boolean =
        name.length > 1 && name.startsWith(".")

    /**
     * Drops hidden entries unless [showHidden], then keeps entries whose
     * name contains every whitespace-separated word of [query]
     * (case-insensitive). An empty query matches everything.
     */
    fun filterEntries(
        entries: List<Entry>,
        showHidden: Boolean,
        query: String,
    ): List<Entry> {
        val words = query.trim().lowercase()
            .split(Regex("\\s+")).filter { it.isNotEmpty() }
        return entries.filter { entry ->
            (showHidden || !isHiddenName(entry.name)) &&
                words.all { entry.name.lowercase().contains(it) }
        }
    }

    /**
     * Folders always come before files (every mode); inside each group the
     * [mode] ordering applies, with name as the stable tie-breaker.
     */
    fun sortEntries(entries: List<Entry>, mode: SortMode): List<Entry> {
        val byName = compareBy<Entry> { it.name.lowercase() }
        val withinGroup = when (mode) {
            SortMode.NAME -> byName
            SortMode.NEWEST ->
                compareByDescending<Entry> { it.lastModifiedMillis }.then(byName)
            SortMode.OLDEST ->
                compareBy<Entry> { it.lastModifiedMillis }.then(byName)
            SortMode.LARGEST ->
                compareByDescending<Entry> { it.sizeBytes }.then(byName)
        }
        return entries.sortedWith(
            compareByDescending<Entry> { it.isDirectory }.then(withinGroup),
        )
    }

    // -----------------------------------------------------------------
    // Names
    // -----------------------------------------------------------------

    /**
     * A name that does not collide with [existing] (compared
     * case-insensitively, because shared storage is effectively
     * case-insensitive). "photo.jpg" -> "photo (1).jpg" -> "photo (2).jpg";
     * a name without an extension gets the suffix at the end
     * ("Download" -> "Download (1)"), and a leading-dot name keeps its dot
     * (".nomedia" -> ".nomedia (1)").
     */
    fun uniqueName(existing: Set<String>, name: String): String {
        val taken = existing.mapTo(HashSet()) { it.lowercase() }
        if (name.lowercase() !in taken) return name
        val dot = name.lastIndexOf('.')
        val base: String
        val ext: String
        if (dot > 0) {
            base = name.substring(0, dot)
            ext = name.substring(dot) // includes the dot
        } else {
            base = name
            ext = ""
        }
        var n = 1
        while (true) {
            val candidate = "$base ($n)$ext"
            if (candidate.lowercase() !in taken) return candidate
            n++
        }
    }

    /** Names the file manager accepts for rename / new folder. */
    fun isValidName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return false
        // Filesystem limit is 255 BYTES; a long Bangla/CJK name can
        // pass a character check and still fail to create.
        if (trimmed.toByteArray(Charsets.UTF_8).size > 255) return false
        if (trimmed.endsWith(".")) return false
        return trimmed.none { it in "/\\:*?\"<>|" || it.code < 0x20 }
    }

    /** Lowercase extension without the dot, "" when there is none. */
    fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return ""
        return name.substring(dot + 1).lowercase()
    }

    /**
     * MIME type for opening a file with another app. A small built-in map
     * (no Android MimeTypeMap, so this stays JVM-testable); unknown types
     * fall back to application/octet-stream so Android still offers a
     * chooser instead of failing.
     */
    fun mimeTypeFor(name: String): String = when (extensionOf(name)) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "heic", "heif" -> "image/heic"
        "svg" -> "image/svg+xml"
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "3gp" -> "video/3gpp"
        "mp3" -> "audio/mpeg"
        "m4a", "aac" -> "audio/mp4"
        "ogg", "opus" -> "audio/ogg"
        "wav" -> "audio/wav"
        "flac" -> "audio/flac"
        "amr" -> "audio/amr"
        "pdf" -> "application/pdf"
        "txt", "log" -> "text/plain"
        "md" -> "text/markdown"
        "csv" -> "text/csv"
        "json" -> "application/json"
        "xml" -> "text/xml"
        "html", "htm" -> "text/html"
        "doc" -> "application/msword"
        "docx" ->
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xls" -> "application/vnd.ms-excel"
        "xlsx" ->
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "ppt" -> "application/vnd.ms-powerpoint"
        "pptx" ->
            "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "zip" -> "application/zip"
        "rar" -> "application/vnd.rar"
        "7z" -> "application/x-7z-compressed"
        "tar" -> "application/x-tar"
        "gz" -> "application/gzip"
        "apk" -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }

    // -----------------------------------------------------------------
    // Sensitive paths (extra delete warning)
    // -----------------------------------------------------------------

    /**
     * True for places where deleting can break apps or the system:
     * Android/data, Android/obb and Android/media (other apps' private
     * storage), the storage root itself, and system trees. The UI shows an
     * extra warning before deleting anything at or under such a path.
     * Browsing them is still allowed.
     */
    fun isSensitivePath(path: String): Boolean {
        val p = normalizePath(path).lowercase()
        if (p == "/" || p == "/storage" || p == "/sdcard" ||
            p == "/mnt/sdcard"
        ) {
            return true
        }
        // A whole volume root: /storage/emulated/0, /storage/1234-ABCD (SD).
        if (Regex("^/storage/[^/]+(/[^/]+)?$").matches(p) &&
            (p.startsWith("/storage/emulated") || p.count { it == '/' } == 2)
        ) {
            return true
        }
        // The Android folder at a storage root holds every app's data
        // (/storage/emulated/0/Android, /storage/1234-ABCD/Android).
        // A user's own "Android" folder deeper down is not sensitive.
        val parts = p.split('/').filter { it.isNotEmpty() }
        if (parts.lastOrNull() == "android" && parts.firstOrNull() == "storage" &&
            (parts.size == 3 || (parts.size == 4 && parts[1] == "emulated"))
        ) {
            return true
        }
        val systemRoots = listOf(
            "/system", "/vendor", "/product", "/proc", "/sys", "/dev",
            "/data", "/cache", "/etc", "/apex", "/odm", "/oem",
        )
        if (systemRoots.any { p == it || p.startsWith("$it/") }) return true
        // Other apps' private areas, wherever the storage root is:
        // .../Android/data/..., .../Android/obb/..., .../Android/media/...
        val segments = p.split('/')
        for (i in 0 until segments.size - 1) {
            if (segments[i] == "android" &&
                segments[i + 1] in setOf("data", "obb", "media")
            ) {
                return true
            }
        }
        return false
    }

    // -----------------------------------------------------------------
    // Paste safety
    // -----------------------------------------------------------------

    /**
     * Normalizes a path for comparison: forward slashes, no duplicate or
     * trailing slashes, "." and ".." resolved textually. Case is kept;
     * callers that need case-insensitivity lowercase the result.
     */
    fun normalizePath(path: String): String {
        val absolute = path.startsWith("/") || path.startsWith("\\")
        val out = ArrayDeque<String>()
        for (segment in path.replace('\\', '/').split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (out.isNotEmpty()) out.removeLast()
                else -> out.addLast(segment)
            }
        }
        val joined = out.joinToString("/")
        return if (absolute) "/$joined" else joined.ifEmpty { "." }
    }

    /** True when [childPath] equals [parentPath] or sits inside it. */
    fun isSameOrInside(childPath: String, parentPath: String): Boolean {
        val child = normalizePath(childPath).lowercase()
        val parent = normalizePath(parentPath).lowercase()
        if (parent == "/") return child.startsWith("/")
        return child == parent || child.startsWith("$parent/")
    }

    /**
     * False when pasting [sourcePath] into [destDirPath] would put a
     * folder inside itself (or onto itself) — the classic recursive-copy
     * trap. Pasting into the source's own parent folder is allowed here;
     * the UI turns that into a unique-named copy, or a no-op for cut.
     */
    fun canPasteInto(sourcePath: String, destDirPath: String): Boolean =
        !isSameOrInside(destDirPath, sourcePath)

    fun canPasteInto(source: File, destDir: File): Boolean =
        canPasteInto(source.absolutePath, destDir.absolutePath)

    // -----------------------------------------------------------------
    // Folder-upload walk (symlink-cycle safe)
    // -----------------------------------------------------------------

    /** One file found by [walkFilesNoCycles], with its path under the root. */
    data class WalkedFile(val file: File, val relativePath: String)

    /**
     * Every regular file under [root], recursively, without ever
     * following a symlink cycle: directories are visited once by
     * canonical path, and symlinked directories are not descended
     * into at all (a link back to a parent made walkTopDown loop /
     * re-upload the same tree forever). Symlinked files are included
     * once, by their link path. Unreadable directories are skipped.
     * Folder-upload UI code must use this instead of walkTopDown.
     */
    fun walkFilesNoCycles(root: File, maxFiles: Int = 100_000): List<WalkedFile> {
        if (!root.isDirectory) return emptyList()
        val rootCanonical = runCatching { root.canonicalFile }.getOrNull()
            ?: return emptyList()
        val visitedDirs = HashSet<String>()
        val out = ArrayList<WalkedFile>()
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        visitedDirs += rootCanonical.path
        while (stack.isNotEmpty() && out.size < maxFiles) {
            val dir = stack.removeLast()
            val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (child in children.sortedBy { it.name.lowercase() }) {
                if (out.size >= maxFiles) break
                val isSymlink = runCatching {
                    java.nio.file.Files.isSymbolicLink(child.toPath())
                }.getOrDefault(false)
                when {
                    child.isDirectory -> {
                        if (isSymlink) continue
                        val canonical = runCatching { child.canonicalFile.path }
                            .getOrNull() ?: continue
                        if (visitedDirs.add(canonical)) stack.addLast(child)
                    }
                    child.isFile -> {
                        val relative = runCatching {
                            child.absoluteFile.relativeTo(root.absoluteFile).path
                                .replace('\\', '/')
                        }.getOrDefault(child.name)
                        out += WalkedFile(child, relative)
                    }
                }
            }
        }
        return out.sortedBy { it.relativePath.lowercase() }
    }

    // -----------------------------------------------------------------
    // Formatting
    // -----------------------------------------------------------------

    /** "0 B", "512 B", "1.5 KB", "2.0 GB" — same style as formatBytes. */
    fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = -1
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return String.format(java.util.Locale.US, "%.1f %s", value, units[unit])
    }
}
