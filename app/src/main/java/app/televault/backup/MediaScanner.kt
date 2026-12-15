package app.televault.backup

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import app.televault.core.BackupLogic
import app.televault.core.Diagnostics
import app.televault.core.MediaKind

/** One photo/video found on the phone, before it is merged into Room. */
data class ScannedMedia(
    val mediaId: Long,
    val volume: String,
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateModifiedSeconds: Long,
    val dateTakenMs: Long,
    val bucketId: Long,
    val bucketName: String,
    val kind: MediaKind,
    /** MediaStore RELATIVE_PATH (or derived from DATA pre-API 29). */
    val relativePath: String? = null,
) {
    /** Stable identity across runs: volume + MediaStore id. */
    val mediaKey: String get() = "$volume:$mediaId"

    /** Mapping key for the target folder: volume + bucket + kind. */
    val folderKey: String get() = BackupLogic.sourceFolderKey(volume, bucketId, kind)
}

/**
 * Reads photos and videos from MediaStore (Camera, Screenshots, WhatsApp,
 * downloads, SD card, …). Photos and Videos are scanned separately and
 * never mixed. With Android 14 limited access this simply returns the
 * selected items — no special handling, no crash.
 *
 * Junk is filtered here, before anything reaches Room or Telegram: app
 * resource folders (drawable-*, mipmap-*, …), assets/cache/hidden folders,
 * Android/data and Android/obb, and (unless the user opted in) photos
 * under [BackupLogic.MIN_PHOTO_BYTES] — leaked app icons/thumbnails.
 * See [BackupLogic.shouldBackUp] for the exact rules.
 */
object MediaScanner {

    /**
     * Scan outcome. [complete] is false when any MediaStore query
     * failed: callers must not treat missing items as deleted
     * (ghost-row cleanup on a failed scan deleted the whole queue).
     */
    data class ScanResult(val items: List<ScannedMedia>, val complete: Boolean)

    fun scan(context: Context, includeSmallPhotos: Boolean = false): List<ScannedMedia> =
        scanResult(context, includeSmallPhotos).items

    fun scanResult(
        context: Context,
        includeSmallPhotos: Boolean = false,
    ): ScanResult {
        val all = ArrayList<ScannedMedia>()
        var complete = true
        for (kind in listOf(MediaKind.Photo, MediaKind.Video)) {
            val (items, kindComplete) = scanKind(context, kind)
            all += items
            if (!kindComplete) complete = false
        }
        val out = all.filter {
            BackupLogic.shouldBackUp(
                relativePath = it.relativePath,
                bucketName = it.bucketName,
                kind = it.kind,
                sizeBytes = it.sizeBytes,
                includeSmallPhotos = includeSmallPhotos,
            )
        }
        val skipped = all.size - out.size
        Diagnostics.log(
            "backup",
            "MediaStore scan: ${out.size} photo(s)/video(s)" +
                (if (skipped > 0) " ($skipped junk/tiny item(s) skipped)" else "") +
                if (complete) "" else " (INCOMPLETE: a query failed)",
        )
        return ScanResult(out, complete)
    }

    /**
     * Source folders for the Settings picker, with item counts. Junk
     * folders never appear: the same filter as the backup scan applies.
     */
    fun scanSourceFolders(
        context: Context,
        includeSmallPhotos: Boolean = false,
    ): List<BackupLogic.SourceFolderSummary> =
        BackupLogic.summarizeSourceFolders(
            scan(context, includeSmallPhotos).map {
                BackupLogic.SourceFolderItem(
                    folderKey = it.folderKey,
                    bucketName = it.bucketName,
                    kind = it.kind,
                    sizeBytes = it.sizeBytes,
                )
            },
        )

    /**
     * Finds the phone original of an already-uploaded file by exact
     * name + size, so its thumbnail/duration can be generated locally
     * without downloading (older uploads have no server thumbnail).
     * Returns the content Uri, or null when the original is gone.
     */
    fun findOriginal(
        context: Context,
        name: String,
        sizeBytes: Long,
        kind: MediaKind,
    ): Uri? {
        if (name.isBlank() || sizeBytes <= 0) return null
        val collection = collectionUri(kind)
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection =
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "${MediaStore.MediaColumns.SIZE} = ?"
        return try {
            context.contentResolver.query(
                collection,
                projection,
                selection,
                arrayOf(name, sizeBytes.toString()),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    ContentUris.withAppendedId(collection, cursor.getLong(0))
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Diagnostics.log("thumb", "original lookup failed for '$name': ${e.message}")
            null
        }
    }

    private fun collectionUri(kind: MediaKind): Uri = when {
        Build.VERSION.SDK_INT >= 29 -> when (kind) {
            MediaKind.Video ->
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            else -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        }
        kind == MediaKind.Video -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    }

    private fun scanKind(
        context: Context,
        kind: MediaKind,
    ): Pair<List<ScannedMedia>, Boolean> {
        // Column names are identical strings for Images/Video; use the
        // shared MediaColumns constants via Images (they match Video's).
        val projection = mutableListOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.BUCKET_ID,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
        )
        if (Build.VERSION.SDK_INT >= 29) {
            projection += MediaStore.MediaColumns.RELATIVE_PATH
            projection += MediaStore.MediaColumns.VOLUME_NAME
        } else {
            // Pre-scoped-storage: derive the folder path from DATA so the
            // junk filter still sees drawable-*/cache/etc. segments.
            @Suppress("DEPRECATION")
            projection += MediaStore.Images.Media.DATA
        }
        // Skip files still being written / in the trash: they are not
        // stable backup candidates yet. Columns exist from API 29/30,
        // but the selection strings are just column names, so building
        // them conditionally keeps older Androids safe.
        val selectionParts = mutableListOf("${MediaStore.Images.Media.SIZE} > 0")
        if (Build.VERSION.SDK_INT >= 29) selectionParts += "is_pending = 0"
        if (Build.VERSION.SDK_INT >= 30) selectionParts += "is_trashed = 0"

        val collection = collectionUri(kind)
        val results = ArrayList<ScannedMedia>()
        var complete = true
        try {
            val cursor = context.contentResolver.query(
                collection,
                projection.toTypedArray(),
                selectionParts.joinToString(" AND "),
                null,
                "${MediaStore.Images.Media.DATE_TAKEN} ASC",
            )
            if (cursor == null) {
                complete = false
            } else cursor.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)
                val modifiedIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
                val takenIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
                val bucketIdIdx = cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_ID)
                val bucketNameIdx =
                    cursor.getColumnIndex(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val pathIdx = if (Build.VERSION.SDK_INT >= 29) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                } else {
                    -1
                }
                val volumeIdx = if (Build.VERSION.SDK_INT >= 29) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME)
                } else {
                    -1
                }
                @Suppress("DEPRECATION")
                val dataIdx = if (Build.VERSION.SDK_INT < 29) {
                    cursor.getColumnIndex(MediaStore.Images.Media.DATA)
                } else {
                    -1
                }
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIdx)
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0
                    if (size <= 0) continue
                    val relativePath = when {
                        pathIdx >= 0 -> cursor.getString(pathIdx)
                        dataIdx >= 0 -> cursor.getString(dataIdx)
                            ?.substringBeforeLast('/', "")
                            ?.takeIf { it.isNotBlank() }
                        else -> null
                    }
                    val bucketName = bucketNameFrom(
                        bucketDisplayName = if (bucketNameIdx >= 0) {
                            cursor.getString(bucketNameIdx)
                        } else {
                            null
                        },
                        relativePath = relativePath,
                    )
                    val volume = (if (volumeIdx >= 0) cursor.getString(volumeIdx) else null)
                        ?.takeIf { it.isNotBlank() } ?: "external"
                    val taken = if (takenIdx >= 0) cursor.getLong(takenIdx) else 0
                    val modified = if (modifiedIdx >= 0) cursor.getLong(modifiedIdx) else 0
                    results += ScannedMedia(
                        mediaId = id,
                        volume = volume,
                        uri = ContentUris.withAppendedId(collection, id),
                        displayName = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)
                            ?.takeIf { it.isNotBlank() } ?: "file-$id",
                        mimeType = (if (mimeIdx >= 0) cursor.getString(mimeIdx) else null)
                            ?.takeIf { it.isNotBlank() }
                            ?: if (kind == MediaKind.Video) "video/mp4" else "image/jpeg",
                        sizeBytes = size,
                        dateModifiedSeconds = modified,
                        dateTakenMs = if (taken > 0) taken else modified * 1000,
                        bucketId = if (bucketIdIdx >= 0) cursor.getLong(bucketIdIdx) else 0,
                        bucketName = bucketName,
                        kind = kind,
                        relativePath = relativePath,
                    )
                }
            }
        } catch (e: SecurityException) {
            // Permission revoked between check and query: incomplete,
            // not "everything was deleted".
            complete = false
            Diagnostics.log("backup", "MediaStore scan denied (${kind.name}): ${e.message}")
        } catch (e: Exception) {
            complete = false
            Diagnostics.log("backup", "MediaStore scan failed (${kind.name}): ${e.message}")
        }
        return results to complete
    }

    fun bucketNameFrom(bucketDisplayName: String?, relativePath: String?): String =
        app.televault.core.BackupLogic.bucketNameFrom(bucketDisplayName, relativePath)
}
