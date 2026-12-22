package app.televault.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import app.televault.core.Diagnostics
import app.televault.core.MediaKind
import app.televault.core.mediaKindOf
import java.io.File
import java.io.FileOutputStream

/**
 * Local thumbnails for Gallery.
 *
 * Why this exists: files upload as Telegram *documents* (original bytes,
 * no compression), and Telegram does not generate thumbnails for
 * documents the way it does for video/photo messages. So the app makes
 * its own small JPEG at upload time, sends it as the document thumbnail
 * (so a rescan / new phone gets it back from Telegram), and also keeps a
 * local copy named by content hash: filesDir/thumbnails/<sha256>.jpg.
 * The hash name means the index can lose thumbPath (rescan, restore)
 * and the thumbnail is still found deterministically, with no download.
 */
object Thumbnails {

    private const val MAX_DIMENSION = 512
    private const val JPEG_QUALITY = 80

    fun thumbnailFile(context: Context, sha256: String): File =
        File(File(context.filesDir, "thumbnails").apply { mkdirs() }, "$sha256.jpg")

    /** Existing local thumbnail for this content, if one was generated. */
    fun existing(context: Context, sha256: String): File? {
        if (sha256.isBlank()) return null
        return thumbnailFile(context, sha256).takeIf { it.exists() && it.length() > 0 }
    }

    data class Generated(val file: File, val width: Int, val height: Int)

    /**
     * Generates (or returns the existing) thumbnail for [source].
     * Returns null for non-media files or when decoding fails — a missing
     * thumbnail must never fail an upload or a download.
     */
    fun generate(
        context: Context,
        source: File,
        sha256: String,
        mimeType: String,
        name: String,
        // Vault passes a private cache path: a Vault thumbnail
        // must never land in the shared Cloud thumb cache.
        outputFile: File? = null,
    ): Generated? {
        if (sha256.isBlank() || !source.exists()) return null
        if (outputFile == null) existing(context, sha256)?.let { file ->
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                return Generated(file, bounds.outWidth, bounds.outHeight)
            }
        }
        val bitmap = try {
            when (mediaKindOf(mimeType, name)) {
                MediaKind.Video -> videoFrame(source)
                MediaKind.Photo -> photoBitmap(source)
                MediaKind.File -> null
            }
        } catch (e: Exception) {
            Diagnostics.log("thumb", "thumbnail decode failed for '$name': ${e.message}")
            null
        } ?: return null
        return try {
            val scaled = scaleDown(bitmap)
            val out = outputFile ?: thumbnailFile(context, sha256)
            out.parentFile?.mkdirs()
            FileOutputStream(out).use { stream ->
                scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
            }
            Generated(out, scaled.width, scaled.height)
        } catch (e: Exception) {
            Diagnostics.log("thumb", "thumbnail save failed for '$name': ${e.message}")
            null
        }
    }

    /**
     * Same as [generate] but reading through a content Uri (Auto Backup
     * split files are never copied whole, so the frame must come from
     * the MediaStore original).
     */
    fun generateFromUri(
        context: Context,
        uri: Uri,
        sha256: String,
        mimeType: String,
        name: String,
    ): Generated? {
        if (sha256.isBlank()) return null
        existing(context, sha256)?.let { file ->
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                return Generated(file, bounds.outWidth, bounds.outHeight)
            }
        }
        val bitmap = try {
            when (mediaKindOf(mimeType, name)) {
                MediaKind.Video -> {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, uri)
                        val durationMs = retriever
                            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                            ?.toLongOrNull() ?: 0L
                        val atMs = when {
                            durationMs <= 0 -> 0L
                            durationMs < 2_000 -> durationMs / 2
                            else -> minOf(1_000L, durationMs / 10).coerceAtLeast(500L)
                        }
                        scaledFrame(retriever, atMs * 1000)
                            ?: scaledFrame(retriever, 0)
                    } finally {
                        runCatching { retriever.release() }
                    }
                }
                MediaKind.Photo -> photoBitmapFromUri(context, uri)
                MediaKind.File -> null
            }
        } catch (e: Exception) {
            Diagnostics.log("thumb", "uri thumbnail failed for '$name': ${e.message}")
            null
        } ?: return null
        return try {
            val scaled = scaleDown(bitmap)
            val out = thumbnailFile(context, sha256)
            FileOutputStream(out).use { stream ->
                scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
            }
            Generated(out, scaled.width, scaled.height)
        } catch (e: Exception) {
            Diagnostics.log("thumb", "uri thumbnail save failed for '$name': ${e.message}")
            null
        }
    }

    /** Video duration in whole seconds from a content Uri, 0 if unknown. */
    fun durationSeconds(context: Context, uri: Uri): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val ms = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            (ms / 1000).toInt()
        } catch (e: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Video duration in whole seconds, 0 when unknown. */
    fun durationSeconds(source: File): Int {
        if (!source.exists()) return 0
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(source.absolutePath)
            val ms = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            (ms / 1000).toInt()
        } catch (e: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun videoFrame(source: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(source.absolutePath)
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            // A frame ~1s in (or 10% for long videos) avoids black intros.
            val atMs = when {
                durationMs <= 0 -> 0L
                durationMs < 2_000 -> durationMs / 2
                else -> minOf(1_000L, durationMs / 10).coerceAtLeast(500L)
            }
            var frame = scaledFrame(retriever, atMs * 1000)
            if (frame == null && atMs != 0L) {
                frame = scaledFrame(retriever, 0)
            }
            // getFrameAtTime already applies rotation metadata on most
            // devices; nothing more to do here.
            return frame
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Frame already scaled to thumbnail size. Decoding a full 4K frame
     * just to shrink it wastes memory and can stall/OOM on the phone.
     */
    private fun scaledFrame(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? {
        if (Build.VERSION.SDK_INT >= 27) {
            runCatching {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    MAX_DIMENSION,
                    MAX_DIMENSION,
                )
            }.getOrNull()?.let { return it }
        }
        return retriever.getFrameAtTime(
            timeUs,
            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
        )
    }

    /** Sampled decode from a Uri; never loads a full-size photo. */
    private fun photoBitmapFromUri(context: Context, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_DIMENSION &&
            bounds.outHeight / (sample * 2) >= MAX_DIMENSION
        ) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        }
    }

    private fun photoBitmap(source: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_DIMENSION &&
            bounds.outHeight / (sample * 2) >= MAX_DIMENSION
        ) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeFile(source.absolutePath, options) ?: return null
        return applyExifRotation(source, bitmap)
    }

    private fun applyExifRotation(source: File, bitmap: Bitmap): Bitmap {
        val orientation = try {
            ExifInterface(source.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> return bitmap
        }
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun scaleDown(bitmap: Bitmap): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= MAX_DIMENSION) return bitmap
        val ratio = MAX_DIMENSION.toFloat() / longest
        val width = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val height = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }
}
