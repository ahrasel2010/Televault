package app.televault.vault

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** One uploaded part of a split Vault blob. */
data class VaultPartRef(
    val partIndex: Int,
    val totalParts: Int,
    val messageId: Long,
    val tdFileId: Int,
    val sizeBytes: Long,
    val sha256: String,
)

/**
 * Everything the app knows about one Vault file. This record only
 * ever exists encrypted: in Room as [app.televault.data.VaultItemEntity]
 * recordCipher and on Telegram inside the encrypted manifest. The
 * blob messages themselves carry only a code caption.
 */
data class VaultItemRecord(
    val itemId: String,
    val meta: VaultFileMeta,
    /** Size/hash of the encrypted blob (what Telegram holds). */
    val encryptedSize: Long,
    val encryptedSha256: String,
    /** Single-blob message; 0 when split into [parts]. */
    val messageId: Long = 0,
    val tdFileId: Int = 0,
    val parts: List<VaultPartRef> = emptyList(),
    /** Encrypted-thumbnail blob message, 0 when none. */
    val thumbMessageId: Long = 0,
    val thumbTdFileId: Int = 0,
    val thumbSha256: String = "",
    val trashedAtMs: Long = 0,
    val updatedAtMs: Long = 0,
    /** Where it came from: "phone", "televault" or "". */
    val sourceKind: String = "",
    val sourceChatId: Long = 0,
    val sourceMessageId: Long = 0,
) {
    val isSplit: Boolean get() = parts.isNotEmpty()
    val allMessageIds: List<Long>
        get() = (listOf(messageId) + parts.map { it.messageId } +
            listOf(thumbMessageId)).filter { it != 0L }
}

/**
 * Plaintext record codec (the output is always encrypted before it
 * is stored or uploaded). Line-based key=value with URL-encoded
 * strings, so it is unit-testable and version-tolerant.
 */
object VaultRecordCodec {
    private fun enc(s: String): String =
        URLEncoder.encode(s, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun dec(s: String?): String =
        s?.let {
            runCatching { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }
                .getOrDefault("")
        } ?: ""

    fun encode(record: VaultItemRecord): String {
        val m = record.meta
        val parts = record.parts.joinToString(",") {
            "${it.partIndex}:${it.totalParts}:${it.messageId}:" +
                "${it.tdFileId}:${it.sizeBytes}:${it.sha256}"
        }
        return listOf(
            "v=1",
            "id=${enc(record.itemId)}",
            "name=${enc(m.name)}",
            "mime=${enc(m.mimeType)}",
            "size=${m.sizeBytes}",
            "sha=${m.sha256}",
            "created=${m.createdAtMs}",
            "album=${enc(m.album)}",
            "rp=${enc(m.relativePath)}",
            "dur=${m.durationSeconds}",
            "orig=${enc(m.originalPath)}",
            "encSize=${record.encryptedSize}",
            "encSha=${record.encryptedSha256}",
            "msg=${record.messageId}",
            "file=${record.tdFileId}",
            "parts=$parts",
            "thumbMsg=${record.thumbMessageId}",
            "thumbFile=${record.thumbTdFileId}",
            "thumbSha=${record.thumbSha256}",
            "trashed=${record.trashedAtMs}",
            "updated=${record.updatedAtMs}",
            "src=${enc(record.sourceKind)}",
            "srcChat=${record.sourceChatId}",
            "srcMsg=${record.sourceMessageId}",
        ).joinToString("\n")
    }

    fun decode(text: String): VaultItemRecord? {
        val fields = HashMap<String, String>()
        for (line in text.lineSequence()) {
            val idx = line.indexOf('=')
            if (idx > 0) fields[line.substring(0, idx)] = line.substring(idx + 1)
        }
        val itemId = dec(fields["id"]).ifBlank { return null }
        val parts = fields["parts"].orEmpty()
            .split(",")
            .filter { it.isNotBlank() }
            .mapNotNull { token ->
                val p = token.split(":")
                if (p.size != 6) {
                    null
                } else {
                    VaultPartRef(
                        partIndex = p[0].toIntOrNull() ?: return@mapNotNull null,
                        totalParts = p[1].toIntOrNull() ?: return@mapNotNull null,
                        messageId = p[2].toLongOrNull() ?: return@mapNotNull null,
                        tdFileId = p[3].toIntOrNull() ?: return@mapNotNull null,
                        sizeBytes = p[4].toLongOrNull() ?: return@mapNotNull null,
                        sha256 = p[5],
                    )
                }
            }
        return VaultItemRecord(
            itemId = itemId,
            meta = VaultFileMeta(
                name = dec(fields["name"]).ifBlank { "file" },
                mimeType = dec(fields["mime"])
                    .ifBlank { "application/octet-stream" },
                sizeBytes = fields["size"]?.toLongOrNull() ?: 0,
                sha256 = fields["sha"].orEmpty(),
                createdAtMs = fields["created"]?.toLongOrNull() ?: 0,
                album = dec(fields["album"]),
                relativePath = dec(fields["rp"]),
                durationSeconds = fields["dur"]?.toIntOrNull() ?: 0,
                originalPath = dec(fields["orig"]),
            ),
            encryptedSize = fields["encSize"]?.toLongOrNull() ?: 0,
            encryptedSha256 = fields["encSha"].orEmpty(),
            messageId = fields["msg"]?.toLongOrNull() ?: 0,
            tdFileId = fields["file"]?.toIntOrNull() ?: 0,
            parts = parts,
            thumbMessageId = fields["thumbMsg"]?.toLongOrNull() ?: 0,
            thumbTdFileId = fields["thumbFile"]?.toIntOrNull() ?: 0,
            thumbSha256 = fields["thumbSha"].orEmpty(),
            trashedAtMs = fields["trashed"]?.toLongOrNull() ?: 0,
            updatedAtMs = fields["updated"]?.toLongOrNull() ?: 0,
            sourceKind = dec(fields["src"]),
            sourceChatId = fields["srcChat"]?.toLongOrNull() ?: 0,
            sourceMessageId = fields["srcMsg"]?.toLongOrNull() ?: 0,
        )
    }

    /** Manifest plaintext: records separated by a line of dashes. */
    fun encodeManifest(records: List<VaultItemRecord>): String =
        records.joinToString("\n---\n") { encode(it) }

    fun decodeManifest(text: String): List<VaultItemRecord> =
        text.split("\n---\n")
            .filter { it.isNotBlank() }
            .mapNotNull { decode(it) }
}

/** Vault key-header text message (wrapped keys are ciphertext). */
object VaultKeyHeader {
    const val PREFIX = "TVVAULT1"

    fun encode(wrappedPin: String, wrappedRecovery: String): String =
        "$PREFIX\npin=$wrappedPin\nrecovery=$wrappedRecovery"

    /** Returns (wrappedPin, wrappedRecovery) or null. */
    fun decode(text: String?): Pair<String, String>? {
        if (text.isNullOrBlank() || !text.startsWith(PREFIX)) return null
        var pin = ""
        var recovery = ""
        for (line in text.lineSequence().drop(1)) {
            when {
                line.startsWith("pin=") -> pin = line.removePrefix("pin=").trim()
                line.startsWith("recovery=") ->
                    recovery = line.removePrefix("recovery=").trim()
            }
        }
        return if (pin.isNotBlank()) pin to recovery else null
    }
}
