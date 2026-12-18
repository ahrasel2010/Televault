package app.televault.core

/**
 * Mime types for ActivityResultContracts.OpenMultipleDocuments when
 * any file may be chosen: an EMPTY array.
 *
 * Passing arrayOf("star/star") puts "star/star" inside EXTRA_MIME_TYPES,
 * which HyperOS's DocumentsUI rejects with
 * IllegalArgumentException — the picker never opens (seen on the
 * user's Xiaomi 13, TeleVault 0.4.2 Vault "Add documents"). The
 * OpenAnyDocuments contract strips EXTRA_MIME_TYPES entirely and
 * leaves the plain any-file type "star/star".
 */
fun documentPickerMimeTypes(): Array<String> = emptyArray()

/** Short grace kept after an external launch fails (see below). */
const val EXTERNAL_FLOW_FAILURE_GRACE_MS = 20_000L

/**
 * Grace expiry after a picker/permission launch throws.
 *
 * Clearing the grace at once (the old behaviour) let the
 * backgrounding that follows a failed launch reach
 * lockOnBackground with no grace left, so the Vault locked and
 * threw the user onto the PIN screen next to the error notice.
 * Keeping a short grace covers that stray onStop; the next
 * ON_RESUME (onForeground) ends it. If the user really left,
 * checkAutoLock locks once the grace expires while backgrounded,
 * whatever the idle auto-lock setting is.
 */
fun externalGraceAfterFailure(nowMs: Long): Long =
    nowMs + EXTERNAL_FLOW_FAILURE_GRACE_MS

// ---------------------------------------------------------------------
// Source-folder upload routing (owner's rule, 0.5.0 fix build):
// Upload opens the picker directly — no "upload to which folder?"
// dialog first. A picked file goes to the TeleVault folder named
// after the phone folder it was picked from, created when missing.
// Photos and Videos keep the Auto Backup separation rule, so a photo
// from Download lands in "Download (Photos)" and a video from the
// same phone folder in "Download (Videos)"; other files keep the
// plain folder name ("Documents" -> "Documents"). Files picked from
// several phone folders in one go each go to their own folder.
// ---------------------------------------------------------------------

/**
 * TeleVault destination folder name for one picked file.
 * [sourceFolderName] is the phone folder the file came from
 * (MediaStore bucket, local parent folder, or a folder parsed out
 * of a SAF document id); null/blank means the phone did not tell us
 * (some SAF providers hide it) and the file falls back to an
 * "Uploaded …" folder — the caller must say so in the UI, never
 * silently pretend the source folder was known.
 */
fun uploadFolderNameFor(sourceFolderName: String?, kind: MediaKind): String {
    val source = sourceFolderName?.trim().orEmpty()
    if (source.isBlank()) {
        return when (kind) {
            MediaKind.Photo -> "Uploaded (Photos)"
            MediaKind.Video -> "Uploaded (Videos)"
            MediaKind.File -> "Uploaded files"
        }
    }
    return when (kind) {
        // Same naming Auto Backup uses, so a manual upload and the
        // automatic backup of the same phone folder share one
        // TeleVault folder instead of making twins.
        MediaKind.Photo, MediaKind.Video ->
            BackupLogic.folderNameFor(source, kind)
        MediaKind.File ->
            BackupLogic.cleanBucketName(source).take(80).trim()
                .ifBlank { "Uploaded files" }
    }
}

/** Grouping key for destinations: "Download" and "download" are one folder. */
fun uploadFolderGroupKey(folderName: String): String =
    folderName.trim().lowercase()

private val VOLUME_ID = Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")

/**
 * Phone folder name from a local parent directory path, e.g.
 * "/storage/emulated/0/Download" -> "Download" and the storage root
 * "/storage/emulated/0" -> "Internal storage" (never the raw "0").
 * An SD-card root ("/storage/1234-5678") is "SD card". Null when
 * there is no usable folder ("/", blank).
 */
fun sourceFolderNameFromParentPath(parentPath: String?): String? {
    val segments = (parentPath ?: "")
        .replace('\\', '/')
        .split('/')
        .map { it.trim() }
        .filter { it.isNotEmpty() && it != "." }
    if (segments.isEmpty()) return null
    val last = segments.last()
    return when {
        last == "0" && segments.getOrNull(segments.size - 2) == "emulated" ->
            "Internal storage"
        last.matches(VOLUME_ID) &&
            segments.getOrNull(segments.size - 2) == "storage" -> "SD card"
        else -> last
    }
}

/**
 * Phone folder name from a SAF document id
 * (DocumentsContract.getDocumentId), or null when the provider does
 * not reveal a folder:
 *  - "primary:Download/a.pdf"        -> "Download"
 *  - "primary:DCIM/Camera/a.jpg"     -> "Camera"
 *  - "primary:a.pdf"                 -> "Internal storage"
 *  - "home:Documents/a.pdf"          -> "Documents"
 *  - "home:a.pdf"                    -> "Documents" (home IS Documents)
 *  - "1234-5678:Download/a.pdf"      -> "Download" (SD card)
 *  - "1234-5678:a.pdf"               -> "SD card"
 *  - "raw:/storage/emulated/0/Download/a.pdf" -> "Download"
 *  - "msf:123", "image:123", …       -> null (folder hidden)
 */
fun sourceFolderNameFromDocumentId(documentId: String?): String? {
    val id = documentId?.trim().orEmpty()
    val colon = id.indexOf(':')
    if (colon <= 0) return null
    val volume = id.substring(0, colon)
    val path = id.substring(colon + 1).replace('\\', '/')
    if (volume == "raw") {
        val parent = path.substringBeforeLast('/', "")
        return sourceFolderNameFromParentPath(parent)
    }
    // Providers whose ids are opaque numbers hide the folder.
    if (volume !in setOf("primary", "home") && !volume.matches(VOLUME_ID)) {
        return null
    }
    val segments = path.split('/').map { it.trim() }
        .filter { it.isNotEmpty() && it != "." }
    // Last segment is the file itself; the folder is its parent.
    if (segments.size >= 2) return segments[segments.size - 2]
    return when (volume) {
        "primary" -> "Internal storage"
        "home" -> "Documents"
        else -> "SD card"
    }
}
