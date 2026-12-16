package app.televault.core

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Metadata stored in the Telegram message caption so the local index can be
 * rebuilt by scanning a channel (Restore All foundation, see plan section 3).
 *
 * Format (versioned, single line, caption-limit safe):
 *   MS1|name=<url-encoded>|size=<bytes>|sha256=<hex>|ts=<epoch seconds>|mime=<url-encoded>[|dur=<seconds>]
 * dur is optional (video duration for the Gallery badge after a rescan);
 * older captions without it still decode, with duration 0.
 */
data class FileMeta(
    val name: String,
    val sizeBytes: Long,
    val sha256: String,
    val epochSeconds: Long,
    val mimeType: String,
    /** Video duration in seconds, 0 when unknown/not a video. */
    val durationSeconds: Int = 0,
    /**
     * Path inside an uploaded folder ("sub/inner/file.txt" relative part
     * is "sub/inner"), empty for single-file uploads. Caption field rp=.
     */
    val relativePath: String = "",
    /** Trash marker (epoch ms, 0 = live). Caption field tr=. */
    val trashedAtMs: Long = 0,
) {
    fun encodeCaption(): String {
        fun enc(s: String): String =
            URLEncoder.encode(s, StandardCharsets.UTF_8.name()).replace("+", "%20")
        // Telegram captions are limited to 1024 chars; shorten the name field if needed.
        var shortName = name
        var shortPath = relativePath
        val durPart = if (durationSeconds > 0) "|dur=$durationSeconds" else ""
        fun build(): String {
            val rpPart = if (shortPath.isNotBlank()) "|rp=${enc(shortPath)}" else ""
            val trPart = if (trashedAtMs > 0) "|tr=$trashedAtMs" else ""
            return "MS1|name=${enc(shortName)}|size=$sizeBytes|sha256=$sha256" +
                "|ts=$epochSeconds|mime=${enc(mimeType)}$durPart$rpPart$trPart"
        }
        var caption = build()
        // URL-encoding can expand multibyte text ~9x. Shrink the path
        // first (deep folders), then the name, until it always fits:
        // an over-limit caption is rejected by Telegram AFTER the
        // bytes uploaded.
        while (caption.length > CAPTION_LIMIT && shortPath.isNotEmpty()) {
            shortPath = shortPath.dropLast(maxOf(1, shortPath.length / 4))
            caption = build()
        }
        while (caption.length > CAPTION_LIMIT && shortName.length > 1) {
            shortName = shortName.dropLast(maxOf(1, shortName.length / 4))
            caption = build()
        }
        return caption
    }

    companion object {
        const val CAPTION_LIMIT = 1024

        fun decodeCaption(caption: String?): FileMeta? {
            if (caption.isNullOrBlank() || !caption.startsWith("MS1|")) return null
            val fields = HashMap<String, String>()
            for (part in caption.split("|").drop(1)) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                fields[part.substring(0, idx)] = part.substring(idx + 1)
            }
            fun dec(s: String?): String? =
                s?.let { runCatching { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }.getOrNull() }
            val name = dec(fields["name"]) ?: return null
            val size = fields["size"]?.toLongOrNull() ?: return null
            val sha = fields["sha256"]?.lowercase() ?: return null
            if (!Regex("[0-9a-f]{64}").matches(sha)) return null
            val ts = fields["ts"]?.toLongOrNull() ?: 0L
            val mime = dec(fields["mime"]) ?: "application/octet-stream"
            val dur = fields["dur"]?.toIntOrNull()?.takeIf { it > 0 } ?: 0
            val tr = fields["tr"]?.toLongOrNull()?.takeIf { it > 0 } ?: 0L
            return FileMeta(name, size, sha, ts, mime, dur, dec(fields["rp"]) ?: "", tr)
        }
    }
}
