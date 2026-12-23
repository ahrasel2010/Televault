package app.televault.media

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import app.televault.core.Diagnostics
import app.televault.core.MediaKind
import app.televault.core.RestoreLogic
import app.televault.core.mediaKindOf
import app.televault.data.FileEntity
import java.io.File
import java.security.MessageDigest

/**
 * Saves a downloaded TeleVault file where the phone itself can see
 * it (1.0.4): photos to Pictures/TeleVault/<folder>, videos to
 * Movies/TeleVault/<folder>, everything else to
 * Download/TeleVault/<folder> — original name, original subfolder
 * path, original date. MediaStore insert + a media scan, so the
 * file shows in the gallery and the file manager at once.
 *
 * Duplicates are not copied twice: the saved-URI marker on the
 * index row is verified first, then a same name + same folder +
 * same size + same SHA-256 MediaStore entry counts as already
 * saved. A same-name different file gets "name (2).ext".
 */
object GallerySaver {

    data class SaveOutcome(
        val uri: String,
        /** e.g. "Pictures/TeleVault/Camera/IMG_1.jpg" */
        val displayPath: String,
        val alreadyThere: Boolean,
    )

    private fun collectionUri(kind: MediaKind): Uri = when {
        Build.VERSION.SDK_INT >= 29 -> when (kind) {
            MediaKind.Photo ->
                MediaStore.Images.Media.getContentUri(
                    MediaStore.VOLUME_EXTERNAL,
                )
            MediaKind.Video ->
                MediaStore.Video.Media.getContentUri(
                    MediaStore.VOLUME_EXTERNAL,
                )
            MediaKind.File ->
                MediaStore.Downloads.getContentUri(
                    MediaStore.VOLUME_EXTERNAL,
                )
        }
        kind == MediaKind.Photo -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        kind == MediaKind.Video -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else -> MediaStore.Files.getContentUri("external")
    }

    /** True when [uriString] still exists with the expected size. */
    fun verifySaved(
        context: Context,
        uriString: String?,
        expectedSize: Long,
    ): Boolean {
        if (uriString.isNullOrBlank()) return false
        val uri = runCatching { Uri.parse(uriString) }.getOrNull()
            ?: return false
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.SIZE),
                null, null, null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val size = cursor.getLong(0)
                expectedSize <= 0 || size == expectedSize
            } ?: false
        }.getOrDefault(false)
    }

    private data class Existing(
        val uri: Uri,
        val size: Long,
    )

    /** MediaStore entries with exactly this name in this folder. */
    private fun findByName(
        context: Context,
        kind: MediaKind,
        name: String,
        relativeDir: String,
    ): List<Existing> {
        if (Build.VERSION.SDK_INT < 29) {
            val file = File(
                Environment.getExternalStorageDirectory(),
                "$relativeDir/$name",
            )
            return if (file.exists()) {
                listOf(Existing(Uri.fromFile(file), file.length()))
            } else {
                emptyList()
            }
        }
        val out = mutableListOf<Existing>()
        runCatching {
            context.contentResolver.query(
                collectionUri(kind),
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.SIZE,
                ),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                    "(${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR " +
                    "${MediaStore.MediaColumns.RELATIVE_PATH} = ?)",
                arrayOf(name, relativeDir, "$relativeDir/"),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    out += Existing(
                        ContentUris.withAppendedId(
                            collectionUri(kind), cursor.getLong(0),
                        ),
                        cursor.getLong(1),
                    )
                }
            }
        }.onFailure {
            Diagnostics.log(
                "gallery-save",
                "duplicate check failed for '$name': ${it.message}",
            )
        }
        return out
    }

    private fun hashMatches(
        context: Context,
        uri: Uri,
        sha256: String,
    ): Boolean {
        if (sha256.isBlank()) return true
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            val input = if (uri.scheme == "file") {
                File(uri.path ?: return@runCatching false).inputStream()
            } else {
                context.contentResolver.openInputStream(uri)
                    ?: return@runCatching false
            }
            input.use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") {
                "%02x".format(it.toInt() and 0xFF)
            }.equals(sha256, ignoreCase = true)
        }.getOrDefault(false)
    }

    /**
     * Copies [source] to its public phone folder. Throws with a
     * readable message on failure; a half-written MediaStore entry
     * is removed so no broken file is left in the gallery.
     */
    fun save(
        context: Context,
        source: File,
        entity: FileEntity,
        folderName: String?,
    ): SaveOutcome {
        val kind = mediaKindOf(entity.mimeType, entity.name)
        val relativeDir = RestoreLogic.relativeDirFor(
            kind, folderName, entity.relativePath,
        )
        val safeName = RestoreLogic.sanitizeSegment(entity.name)
            .ifBlank { "file" }
        // Marker from an earlier save: verify, don't copy again.
        if (verifySaved(context, entity.savedUri, entity.sizeBytes)) {
            return SaveOutcome(
                entity.savedUri!!,
                "$relativeDir/$safeName",
                alreadyThere = true,
            )
        }
        // Same name in the same folder: identical content counts as
        // already saved; different content takes the next free name.
        var chosenName = safeName
        var suffix = 1
        while (true) {
            val existing = findByName(context, kind, chosenName, relativeDir)
            val identical = existing.firstOrNull {
                (entity.sizeBytes <= 0 || it.size == entity.sizeBytes) &&
                    hashMatches(context, it.uri, entity.sha256)
            }
            if (identical != null) {
                return SaveOutcome(
                    identical.uri.toString(),
                    "$relativeDir/$chosenName",
                    alreadyThere = true,
                )
            }
            if (existing.isEmpty() || suffix > 50) break
            suffix++
            val dot = safeName.lastIndexOf('.')
            chosenName = if (dot > 0) {
                safeName.substring(0, dot) + " ($suffix)" +
                    safeName.substring(dot)
            } else {
                "$safeName ($suffix)"
            }
        }
        val mime = RestoreLogic.mimeFor(entity.name, entity.mimeType)
        return if (Build.VERSION.SDK_INT >= 29) {
            saveViaMediaStore(
                context, source, entity, kind, relativeDir,
                chosenName, mime,
            )
        } else {
            saveViaPublicDir(
                context, source, entity, relativeDir, chosenName,
            )
        }
    }

    private fun saveViaMediaStore(
        context: Context,
        source: File,
        entity: FileEntity,
        kind: MediaKind,
        relativeDir: String,
        name: String,
        mime: String,
    ): SaveOutcome {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (entity.epochSeconds > 0) {
                put(
                    MediaStore.MediaColumns.DATE_MODIFIED,
                    entity.epochSeconds,
                )
                if (kind != MediaKind.File) {
                    put(
                        MediaStore.MediaColumns.DATE_TAKEN,
                        entity.epochSeconds * 1000,
                    )
                }
            }
        }
        val uri = resolver.insert(collectionUri(kind), values)
            ?: throw IllegalStateException(
                "The phone would not create '$name' in $relativeDir.",
            )
        try {
            val written = resolver.openOutputStream(uri)?.use { out ->
                source.inputStream().use { it.copyTo(out) }
            } ?: throw IllegalStateException(
                "Could not write '$name' to $relativeDir.",
            )
            if (written != source.length()) {
                throw IllegalStateException(
                    "Copy of '$name' was incomplete " +
                        "($written of ${source.length()} bytes).",
                )
            }
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
                if (entity.epochSeconds > 0) {
                    put(
                        MediaStore.MediaColumns.DATE_MODIFIED,
                        entity.epochSeconds,
                    )
                }
            }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        // Belt and braces: ask the media scanner to index the real
        // path too, so file managers that read the filesystem and
        // galleries that read MediaStore both see it immediately.
        val realPath = File(
            Environment.getExternalStorageDirectory(),
            "$relativeDir/$name",
        ).absolutePath
        runCatching {
            MediaScannerConnection.scanFile(
                context, arrayOf(realPath), arrayOf(mime), null,
            )
        }
        Diagnostics.log(
            "gallery-save", "saved '$name' to $relativeDir",
        )
        return SaveOutcome(uri.toString(), "$relativeDir/$name", false)
    }

    private fun saveViaPublicDir(
        context: Context,
        source: File,
        entity: FileEntity,
        relativeDir: String,
        name: String,
    ): SaveOutcome {
        val dir = File(
            Environment.getExternalStorageDirectory(), relativeDir,
        )
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException(
                "Could not create $relativeDir on this phone. " +
                    "Check the storage permission.",
            )
        }
        val target = File(dir, name)
        source.inputStream().use { input ->
            target.outputStream().use { input.copyTo(it) }
        }
        if (target.length() != source.length()) {
            runCatching { target.delete() }
            throw IllegalStateException(
                "Copy of '$name' was incomplete.",
            )
        }
        if (entity.epochSeconds > 0) {
            runCatching {
                target.setLastModified(entity.epochSeconds * 1000)
            }
        }
        runCatching {
            MediaScannerConnection.scanFile(
                context, arrayOf(target.absolutePath), null, null,
            )
        }
        return SaveOutcome(
            Uri.fromFile(target).toString(),
            "$relativeDir/$name",
            alreadyThere = false,
        )
    }
}
