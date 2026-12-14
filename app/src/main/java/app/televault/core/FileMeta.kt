package app.televault.core

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Metadata stored in the Telegram message caption so the local index can be
 * rebuilt by scanning a channel (Restore All foundation, see plan section 3).
 *
 * Format (versioned, single line, caption-limit safe):
 *   MS1|name=<url-encoded>|size=<bytes>|sha256=<hex>|ts=<epoch seconds>|mime=<url-encoded>
 */
data class FileMeta(
    val name: String,
    val sizeBytes: Long,
    val sha256: String,
    val epochSeconds: Long,
    val mimeType: String,
) {
    fun encodeCaption(): String {
        fun enc(s: String): String =
            URLEncoder.encode(s, StandardCharsets.UTF_8.name()).replace("+", "%20")
        // Telegram captions are limited to 1024 chars; shorten the name field if needed.
        var shortName = name
        var caption = "MS1|name=${enc(shortName)}|size=$sizeBytes|sha256=$sha256|ts=$epochSeconds|mime=${enc(mimeType)}"
        // URL-encoding can expand multibyte names ~9x, so shrink until it fits.
        while (caption.length > CAPTION_LIMIT && shortName.isNotEmpty()) {
            shortName = shortName.dropLast(maxOf(1, shortName.length / 4))
            caption = "MS1|name=${enc(shortName)}|size=$sizeBytes|sha256=$sha256|ts=$epochSeconds|mime=${enc(mimeType)}"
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
            return FileMeta(name, size, sha, ts, mime)
        }
    }
}
