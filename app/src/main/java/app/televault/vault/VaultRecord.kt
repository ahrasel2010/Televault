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
        // Reject corrupt records instead of silently mangling them
        // (negative sizes/times made items vanish from both lists).
        val sizeBytes = fields["size"]?.toLongOrNull() ?: return null
        val encryptedSize = fields["encSize"]?.toLongOrNull() ?: return null
        val trashedAt = fields["trashed"]?.toLongOrNull() ?: 0
        val updatedAt = fields["updated"]?.toLongOrNull() ?: 0
        if (sizeBytes < 0 || encryptedSize < 0 || trashedAt < 0 ||
            updatedAt < 0
        ) {
            return null
        }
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
        if (parts.isNotEmpty()) {
            val total = parts.first().totalParts
            val indices = parts.map { it.partIndex }
            if (total <= 0 || parts.any { it.totalParts != total } ||
                indices.distinct().size != indices.size ||
                indices.any { it < 1 || it > total } ||
                parts.any { it.sizeBytes < 0 || it.messageId < 0 }
            ) {
                return null
            }
        }
        return VaultItemRecord(
            itemId = itemId,
            meta = VaultFileMeta(
                name = dec(fields["name"]).ifBlank { "file" },
                mimeType = dec(fields["mime"])
                    .ifBlank { "application/octet-stream" },
                sizeBytes = sizeBytes,
                sha256 = fields["sha"].orEmpty(),
                createdAtMs = fields["created"]?.toLongOrNull() ?: 0,
                album = dec(fields["album"]),
                relativePath = dec(fields["rp"]),
                durationSeconds = fields["dur"]?.toIntOrNull() ?: 0,
                originalPath = dec(fields["orig"]),
            ),
            encryptedSize = encryptedSize,
            encryptedSha256 = fields["encSha"].orEmpty(),
            messageId = fields["msg"]?.toLongOrNull() ?: 0,
            tdFileId = fields["file"]?.toIntOrNull() ?: 0,
            parts = parts,
            thumbMessageId = fields["thumbMsg"]?.toLongOrNull() ?: 0,
            thumbTdFileId = fields["thumbFile"]?.toIntOrNull() ?: 0,
            thumbSha256 = fields["thumbSha"].orEmpty(),
            trashedAtMs = trashedAt,
            updatedAtMs = updatedAt,
            sourceKind = dec(fields["src"]),
            sourceChatId = fields["srcChat"]?.toLongOrNull() ?: 0,
            sourceMessageId = fields["srcMsg"]?.toLongOrNull() ?: 0,
        )
    }

    /**
     * Manifest plaintext: records separated by a line of dashes,
     * plus deletion tombstones ("tomb=<id>@<deletedAtMs>") so a file
     * permanently deleted on one phone does not resurrect from
     * another phone's local index on the next sync.
     */
    fun encodeManifest(
        records: List<VaultItemRecord>,
        tombstones: Map<String, Long> = emptyMap(),
    ): String {
        val body = records.joinToString("\n---\n") { encode(it) }
        if (tombstones.isEmpty()) return body
        val tombs = tombstones.entries
            .sortedBy { it.key }
            .joinToString("\n") { "tomb=${enc(it.key)}@${it.value}" }
        return if (body.isBlank()) tombs else "$body\n---\n$tombs"
    }

    fun decodeManifest(text: String): List<VaultItemRecord> =
        text.split("\n---\n")
            .filter { it.isNotBlank() && !it.trimStart().startsWith("tomb=") }
            .mapNotNull { decode(it) }

    fun decodeTombstones(text: String): Map<String, Long> =
        text.lineSequence()
            .filter { it.startsWith("tomb=") }
            .mapNotNull { line ->
                val rest = line.removePrefix("tomb=")
                val at = rest.lastIndexOf('@')
                if (at <= 0) {
                    null
                } else {
                    val id = dec(rest.substring(0, at))
                    val ts = rest.substring(at + 1).toLongOrNull()
                    if (id.isBlank() || ts == null || ts < 0) null else id to ts
                }
            }
            .toMap()
}

/** Vault key-header text message (wrapped keys are ciphertext). */
object VaultKeyHeader {
    const val PREFIX = "TVVAULT1"

    fun encode(wrappedPin: String, wrappedRecovery: String): String =
        "$PREFIX\npin=$wrappedPin\nrecovery=$wrappedRecovery"

    /** Returns (wrappedPin, wrappedRecovery) or null. */
    fun decode(text: String?): Pair<String, String>? {
        if (text.isNullOrBlank()) return null
        val lines = text.lineSequence().toList()
        if (lines.firstOrNull()?.trim() != PREFIX) return null
        var pin: String? = null
        var recovery: String? = null
        for (line in lines.drop(1)) {
            when {
                line.startsWith("pin=") -> {
                    if (pin != null) return null
                    pin = line.removePrefix("pin=").trim()
                }
                line.startsWith("recovery=") -> {
                    if (recovery != null) return null
                    recovery = line.removePrefix("recovery=").trim()
                }
            }
        }
        return if (!pin.isNullOrBlank() && !recovery.isNullOrBlank()) {
            pin to recovery
        } else {
            null
        }
    }
}

/** One Vault-channel message as seen in history (transport-neutral). */
data class VaultHistoryRef(
    val messageId: Long,
    val caption: String?,
    val text: String?,
    val tdFileId: Int,
    val dateEpochSeconds: Long = 0,
)

/**
 * Pure sync decisions for the Vault manifest / key header / history
 * remapping, kept Android-free so they are unit-testable.
 *
 * Rules that matter for correctness across phones:
 *  - The NEWEST key-header / manifest message wins. A stored
 *    message id is only a hint: PIN/Recovery-Key rotation may have
 *    sent a fresh header message (edit fallback) and manifest pushes
 *    always send a fresh message, so preferring the stored id can
 *    resurrect stale wrapped keys or a stale manifest.
 *  - A tombstone always wins over a record with the same id, even
 *    one with a newer updatedAtMs: item ids are random UUIDs that
 *    are never reused, so a "newer" copy can only be a stale phone
 *    renaming/trashing a file another phone already deleted (or
 *    moved out). Letting updatedAtMs win resurrects ghost files.
 *  - Pending (not-yet-uploaded) records are never published to the
 *    manifest and a pending-looking remote record is ignored by
 *    other phones (legacy manifests may contain them).
 *  - tdFileId values are local to one phone's TDLib database. On a
 *    new phone they must be remapped from channel history, matched
 *    by messageId first and by the code caption as a fallback.
 */
object VaultSyncLogic {

    /** Newest first: send date, then message id as tie-breaker. */
    fun newestFirst(history: List<VaultHistoryRef>): List<VaultHistoryRef> =
        history.sortedWith(
            compareByDescending<VaultHistoryRef> { it.dateEpochSeconds }
                .thenByDescending { it.messageId },
        )

    /** Newest decodable key header in history, or null. */
    fun newestKeyHeader(
        history: List<VaultHistoryRef>,
    ): Pair<VaultHistoryRef, Pair<String, String>>? {
        for (ref in newestFirst(history)) {
            val header = VaultKeyHeader.decode(ref.text)
            if (header != null) return ref to header
        }
        return null
    }

    /** Newest manifest blob message in history, or null. */
    fun newestManifest(
        history: List<VaultHistoryRef>,
        captionPrefix: String,
    ): VaultHistoryRef? = newestFirst(history).firstOrNull {
        it.caption?.startsWith(captionPrefix) == true && it.tdFileId != 0
    }

    /** True while the blob upload has not completed. */
    fun isPending(record: VaultItemRecord): Boolean =
        record.messageId == 0L && record.parts.isEmpty()

    /**
     * Records that may be published to the manifest: everything
     * except pending uploads (by shape or by the local pending flag).
     */
    fun manifestRecords(
        records: List<VaultItemRecord>,
        pendingIds: Set<String> = emptySet(),
    ): List<VaultItemRecord> =
        records.filter { !isPending(it) && it.itemId !in pendingIds }

    /** Merges tombstone maps (newest deletion time wins), pruned. */
    fun mergeTombstones(
        a: Map<String, Long>,
        b: Map<String, Long>,
        cutoffMs: Long,
    ): Map<String, Long> {
        val out = HashMap<String, Long>()
        // NOTE: iterate both maps' entries — `a + b` would let b's
        // older timestamp overwrite a's newer one for the same id.
        for ((id, at) in a.entries + b.entries) {
            val prev = out[id]
            if (prev == null || at > prev) out[id] = at
        }
        return out.filterValues { it >= cutoffMs }
    }

    /**
     * Merges local + remote manifest records. Newest updatedAtMs
     * wins per id, tombstoned ids are dropped unconditionally, and
     * pending-looking remote records are dropped unless they are
     * this phone's own pending item.
     */
    fun mergeRecords(
        local: List<VaultItemRecord>,
        remote: List<VaultItemRecord>,
        tombstones: Map<String, Long>,
        localPendingIds: Set<String> = emptySet(),
    ): List<VaultItemRecord> {
        val byId = LinkedHashMap<String, VaultItemRecord>()
        local.forEach { byId[it.itemId] = it }
        remote.forEach { record ->
            if (isPending(record) && record.itemId !in localPendingIds) {
                return@forEach
            }
            val existing = byId[record.itemId]
            if (existing == null ||
                record.updatedAtMs >= existing.updatedAtMs
            ) {
                // Never let a remote copy clear this phone's pending
                // state by replacing the record wholesale when the
                // local one is still uploading and newer-or-equal
                // handling above already decided; a completed remote
                // copy (same id) means the upload did finish.
                byId[record.itemId] = record
            }
        }
        return byId.values.filter { it.itemId !in tombstones }
    }

    /**
     * Rewrites tdFileId fields from channel history. Matches by
     * messageId first, then by code caption (newest match). Returns
     * the record unchanged when history has nothing better.
     */
    fun remapTdFileIds(
        record: VaultItemRecord,
        history: List<VaultHistoryRef>,
        itemCaptionPrefix: String,
        partCaptionPrefix: String,
        thumbCaptionPrefix: String,
    ): VaultItemRecord {
        if (history.isEmpty()) return record
        val sorted = newestFirst(history)
        fun byMessageOrCaption(
            messageId: Long,
            caption: String,
        ): VaultHistoryRef? {
            if (messageId != 0L) {
                sorted.firstOrNull {
                    it.messageId == messageId && it.tdFileId != 0
                }?.let { return it }
            }
            return sorted.firstOrNull {
                it.caption == caption && it.tdFileId != 0
            }
        }
        var out = record
        if (!record.isSplit && record.messageId != 0L) {
            byMessageOrCaption(
                record.messageId, "$itemCaptionPrefix${record.itemId}",
            )?.let { ref ->
                out = out.copy(
                    messageId = ref.messageId, tdFileId = ref.tdFileId,
                )
            }
        }
        if (record.parts.isNotEmpty()) {
            val total = record.parts.first().totalParts
            out = out.copy(
                parts = record.parts.map { part ->
                    val ref = byMessageOrCaption(
                        part.messageId,
                        "$partCaptionPrefix${record.itemId}:" +
                            "${part.partIndex}/$total",
                    )
                    if (ref == null) {
                        part
                    } else {
                        part.copy(
                            messageId = ref.messageId,
                            tdFileId = ref.tdFileId,
                        )
                    }
                },
            )
        }
        if (record.thumbMessageId != 0L) {
            byMessageOrCaption(
                record.thumbMessageId,
                "$thumbCaptionPrefix${record.itemId}",
            )?.let { ref ->
                out = out.copy(
                    thumbMessageId = ref.messageId,
                    thumbTdFileId = ref.tdFileId,
                )
            }
        }
        return out
    }
}
