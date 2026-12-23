package app.televault.core

/**
 * Restore + download (1.0.4): where restored files land and how the
 * job reports itself. Pure logic, unit-tested.
 *
 * The user's requirement: restored files must be reachable directly
 * from the phone — gallery and file manager — not only inside the
 * app. So [RestoreDestination.Gallery] is the default: photos to
 * Pictures/TeleVault/<folder>, videos to Movies/TeleVault/<folder>,
 * everything else to Download/TeleVault/<folder>, keeping the
 * original name and subfolder path. App-offline (private copy only)
 * stays as the alternative choice.
 */
enum class RestoreDestination {
    Gallery,
    AppOffline,
}

enum class RestorePhase {
    Scanning,
    Downloading,
    Paused,
    Finished,
    Cancelled,
    Failed,
}

/** Live restore job state; kept in the repository so leaving and
 * returning to the screen still shows progress and the controls. */
data class RestoreState(
    val phase: RestorePhase,
    val message: String,
    val destination: RestoreDestination = RestoreDestination.Gallery,
    val downloadAll: Boolean = false,
    val totalFiles: Int = 0,
    val doneFiles: Int = 0,
    val skippedFiles: Int = 0,
    val failedFiles: Int = 0,
    val totalBytes: Long = 0,
    val doneBytes: Long = 0,
    val currentName: String = "",
) {
    val isRunning: Boolean
        get() = phase == RestorePhase.Scanning ||
            phase == RestorePhase.Downloading ||
            phase == RestorePhase.Paused

    /** Files fully dealt with (saved + already-there + failed). */
    val handledFiles: Int get() = doneFiles + skippedFiles + failedFiles

    val fraction: Float
        get() = when {
            totalFiles > 0 ->
                (handledFiles.toFloat() / totalFiles).coerceIn(0f, 1f)
            phase == RestorePhase.Finished -> 1f
            else -> 0f
        }

    val percent: Int get() = (fraction * 100).toInt()
}

object RestoreLogic {

    /** One path segment made safe for MediaStore / the filesystem. */
    fun sanitizeSegment(raw: String): String {
        val cleaned = raw.trim()
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .trim('.', ' ')
        return cleaned.ifBlank { "TeleVault" }.take(120)
    }

    /**
     * Public relative directory for a restored file, e.g.
     * "Pictures/TeleVault/Camera" or "Download/TeleVault/Docs/sub".
     * This is what the gallery album / file-manager folder is named.
     */
    fun relativeDirFor(
        kind: MediaKind,
        folderName: String?,
        relativePath: String,
    ): String {
        val root = when (kind) {
            MediaKind.Photo -> "Pictures/TeleVault"
            MediaKind.Video -> "Movies/TeleVault"
            MediaKind.File -> "Download/TeleVault"
        }
        val folder = sanitizeSegment(folderName ?: "TeleVault")
        val sub = relativePath.split('/', '\\')
            .map { it.trim() }
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .joinToString("/") { sanitizeSegment(it) }
        return listOf(root, folder, sub)
            .filter { it.isNotBlank() }
            .joinToString("/")
    }

    /** Human destination shown before/after restore. */
    fun destinationLabel(destination: RestoreDestination): String =
        when (destination) {
            RestoreDestination.Gallery ->
                "Gallery + phone folders (Pictures/TeleVault, " +
                    "Movies/TeleVault, Download/TeleVault)"
            RestoreDestination.AppOffline ->
                "Inside TeleVault only (Offline files)"
        }

    /** "name (2).ext" style unique name for a same-name conflict. */
    fun uniqueName(name: String, taken: Set<String>): String {
        if (name !in taken) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 2
        while ("$base ($i)$ext" in taken) i++
        return "$base ($i)$ext"
    }

    /** MIME from the stored type, else from the extension. */
    fun mimeFor(name: String, storedMime: String): String {
        val mime = storedMime.trim().lowercase()
        if (mime.contains('/') && mime != "application/octet-stream") {
            return mime
        }
        return when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "bmp" -> "image/bmp"
            "avif" -> "image/avif"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            "avi" -> "video/x-msvideo"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "txt" -> "text/plain"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument" +
                ".wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument" +
                ".spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument" +
                ".presentationml.presentation"
            "apk" -> "application/vnd.android.package-archive"
            else -> mime.ifBlank { "application/octet-stream" }
        }
    }

    /**
     * Offline-list membership (1.0.4): a file counts when it is
     * marked offline OR a local copy path is recorded. Restore
     * downloads used to set only the path, so restored files were
     * on the phone but invisible in Offline files while the
     * dashboard (path-based) counted them.
     */
    fun isOfflineAvailable(offline: Boolean, localPath: String?): Boolean =
        offline || !localPath.isNullOrBlank()

    /** Honest end-of-restore summary with counts and destination. */
    fun summary(
        cancelled: Boolean,
        destination: RestoreDestination,
        total: Int,
        saved: Int,
        skipped: Int,
        failed: Int,
        scanFailures: Int,
    ): String {
        val where = when (destination) {
            RestoreDestination.Gallery ->
                "Photos are in Pictures/TeleVault, videos in " +
                    "Movies/TeleVault and other files in " +
                    "Download/TeleVault — open them from the " +
                    "gallery or file manager."
            RestoreDestination.AppOffline ->
                "Files are inside TeleVault (Offline files)."
        }
        val head = if (cancelled) {
            "Restore cancelled. $saved of $total file(s) saved" +
                (if (skipped > 0) ", $skipped already there" else "") +
                ". Run Restore again to continue — finished files " +
                "are skipped."
        } else {
            "Restore complete: $saved file(s) saved" +
                (if (skipped > 0) ", $skipped already there (skipped)" else "") +
                (if (failed > 0) ", $failed failed" else "") +
                " of $total."
        }
        val scan = if (scanFailures > 0) {
            " $scanFailures folder(s) could not be scanned."
        } else {
            ""
        }
        val retry = if (!cancelled && failed > 0) {
            " Run Restore again to retry the failed ones."
        } else {
            ""
        }
        return "$head $where$scan$retry"
    }
}
