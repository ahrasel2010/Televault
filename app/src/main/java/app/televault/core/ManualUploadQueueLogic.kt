package app.televault.core

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * One persisted manual-upload queue entry (1.0.14). Before this the
 * manual queue lived only in memory: closing/killing the app during
 * a Telegram flood wait (or any long upload) lost every queued file
 * and the user had to pick them again. Entries now survive in
 * SharedPreferences (see ManualUploadQueueStore) and a WorkManager
 * worker finishes them, so a flood wait can be waited out with the
 * app closed.
 *
 * [started] marks an entry whose upload was already attempted: on
 * resume such an entry is checked against a fresh folder scan
 * before re-uploading, so a file that actually landed on Telegram
 * just before a kill is recognised instead of duplicated.
 */
data class ManualUploadEntry(
    val id: String,
    val filePath: String,
    val meta: FileMeta,
    val chatId: Long,
    val slotId: String,
    val accountId: String,
    val enqueuedAtMs: Long,
    val started: Boolean = false,
)

/** Pure encode/decode for persisted manual-upload entries. */
object ManualUploadQueueLogic {

    private fun enc(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
            .replace("+", "%20")

    private fun dec(value: String): String =
        runCatching {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        }.getOrDefault(value)

    /**
     * One entry per line, tab-separated, free-text fields
     * URL-encoded so names/paths with tabs or newlines survive.
     */
    fun encode(entries: List<ManualUploadEntry>): String =
        entries.joinToString("\n") { entry ->
            listOf(
                enc(entry.id),
                enc(entry.filePath),
                enc(entry.meta.name),
                entry.meta.sizeBytes.toString(),
                enc(entry.meta.sha256),
                entry.meta.epochSeconds.toString(),
                enc(entry.meta.mimeType),
                entry.meta.durationSeconds.toString(),
                enc(entry.meta.relativePath),
                entry.chatId.toString(),
                enc(entry.slotId),
                enc(entry.accountId),
                entry.enqueuedAtMs.toString(),
                if (entry.started) "1" else "0",
            ).joinToString("\t")
        }

    /** Malformed lines are dropped, never crash the queue. */
    fun decode(raw: String?): List<ManualUploadEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lines().mapNotNull { line ->
            if (line.isBlank()) return@mapNotNull null
            val parts = line.split("\t")
            if (parts.size < 14) return@mapNotNull null
            val size = parts[3].toLongOrNull() ?: return@mapNotNull null
            val chatId = parts[9].toLongOrNull() ?: return@mapNotNull null
            if (size <= 0 || chatId == 0L) return@mapNotNull null
            ManualUploadEntry(
                id = dec(parts[0]),
                filePath = dec(parts[1]),
                meta = FileMeta(
                    name = dec(parts[2]),
                    sizeBytes = size,
                    sha256 = dec(parts[4]),
                    epochSeconds = parts[5].toLongOrNull() ?: 0L,
                    mimeType = dec(parts[6])
                        .ifBlank { "application/octet-stream" },
                    durationSeconds = parts[7].toIntOrNull() ?: 0,
                    relativePath = dec(parts[8]),
                ),
                chatId = chatId,
                slotId = dec(parts[10]),
                accountId = dec(parts[11]),
                enqueuedAtMs = parts[12].toLongOrNull() ?: 0L,
                started = parts[13] == "1",
            )
        }.filter { it.id.isNotBlank() && it.filePath.isNotBlank() }
    }

    /** Entries for one account slot, in queue order. */
    fun forSlot(
        entries: List<ManualUploadEntry>,
        slotId: String,
    ): List<ManualUploadEntry> = entries.filter { it.slotId == slotId }

    /**
     * True when [entry] may upload into the currently active
     * account. A placeholder account stamp (enqueued before the
     * user id was known) is accepted for its own slot; a real
     * different user id never is, so queued files can never land
     * in another account after a switch.
     */
    fun belongsToActiveAccount(
        entry: ManualUploadEntry,
        activeSlotId: String,
        activeAccountId: String,
    ): Boolean {
        if (entry.slotId != activeSlotId) return false
        if (entry.accountId.isBlank() ||
            entry.accountId == AccountLogic.PLACEHOLDER ||
            activeAccountId == AccountLogic.PLACEHOLDER
        ) {
            return true
        }
        return entry.accountId == activeAccountId
    }
}
