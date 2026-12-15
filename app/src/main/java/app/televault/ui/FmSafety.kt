package app.televault.ui

import java.io.File
import java.nio.file.Files

/**
 * Pure java.io safety helpers for the file manager / download-here.
 * Kept Android-free so the symlink and name rules are unit-testable.
 */
internal object FmSafety {

    fun isSymlink(file: File): Boolean = runCatching {
        Files.isSymbolicLink(file.toPath())
    }.getOrDefault(false)

    /** True for a real entry AND for a broken symlink (exists() is false). */
    fun lexists(file: File): Boolean = file.exists() || isSymlink(file)

    /** Canonical file (symlinks resolved), absolute fallback. */
    fun canonical(file: File): File = runCatching { file.canonicalFile }
        .getOrElse { file.absoluteFile }

    /** True when [child] canonical path equals or sits inside [parent]. */
    fun isSameOrInside(child: File, parent: File): Boolean {
        val childPath = canonical(child).path
        val parentPath = canonical(parent).path
        if (parentPath == File.separator) {
            return childPath.startsWith(File.separator)
        }
        return childPath == parentPath ||
            childPath.startsWith(parentPath + File.separator)
    }

    /**
     * Canonical paste guard: pasting [source] into [destDir] is refused
     * when the destination directory is the source itself or inside it,
     * after resolving symlinks on BOTH sides. This stops a symlinked
     * folder pointing back into the source from nesting copies forever
     * (the plain absolute-path check in FileManagerLogic cannot see it).
     */
    fun canPasteInto(source: File, destDir: File): Boolean =
        !isSameOrInside(destDir, source)

    /**
     * Turns an untrusted display/file name (Telegram caption, document
     * provider) into a plain file name safe to place inside a chosen
     * folder: no path separators, no "..", never absolute, no control
     * or shell-hostile characters, length-capped in UTF-8 bytes with
     * the extension preserved where possible.
     */
    fun sanitizeFileName(raw: String?): String {
        var name = (raw ?: "")
            .replace('\\', '/')
            .substringAfterLast('/')
            .trim()
        name = name.filter { it.code >= 0x20 && it !in ":*?\"<>|" }
            .trim()
            .trimEnd('.')
            .trim()
        if (name.isEmpty() || name == "." || name == "..") return "file"
        // A leading-dot name is a hidden file on Android; keep the name
        // visible so the user can find what they downloaded.
        name = name.trimStart('.').trim()
        if (name.isEmpty()) return "file"
        return capUtf8Bytes(name, 200)
    }

    private fun capUtf8Bytes(name: String, maxBytes: Int): String {
        if (name.toByteArray(Charsets.UTF_8).size <= maxBytes) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && name.length - dot <= 16) {
            name.substring(dot)
        } else {
            ""
        }
        val base = if (ext.isEmpty()) name else name.substring(0, dot)
        val budget = maxBytes - ext.toByteArray(Charsets.UTF_8).size
        val out = StringBuilder()
        var used = 0
        for (ch in base) {
            val size = ch.toString().toByteArray(Charsets.UTF_8).size
            if (used + size > budget) break
            out.append(ch)
            used += size
        }
        val trimmed = out.toString().trimEnd('.', ' ')
        return (trimmed.ifEmpty { "file" }) + ext
    }

    /**
     * Case-insensitive unique name against [existing] (shared storage
     * is effectively case-insensitive): "a.txt" -> "a (1).txt".
     */
    fun uniqueName(existing: Collection<String>, wanted: String): String {
        val taken = existing.mapTo(HashSet()) { it.lowercase() }
        if (wanted.lowercase() !in taken) return wanted
        val dot = wanted.lastIndexOf('.')
        val base = if (dot > 0) wanted.substring(0, dot) else wanted
        val ext = if (dot > 0) wanted.substring(dot) else ""
        var n = 1
        while (true) {
            val candidate = "$base ($n)$ext"
            if (candidate.lowercase() !in taken) return candidate
            n++
        }
    }
}
