package app.televault.core

/** A TeleVault folder: one private Telegram channel. */
data class FolderInfo(
    val chatId: Long,
    val name: String,
    val createdAtEpochSeconds: Long = 0,
    /**
     * "folder" (normal), "vault" or "decoy" (Phase 4). Vault channels
     * carry an innocuous random name and must never appear in the
     * Gallery/Search/folder list; the kind is how a new phone tells
     * them apart. Older registries have no kind -> "folder".
     */
    val kind: String = KIND_FOLDER,
) {
    companion object {
        const val KIND_FOLDER = "folder"
        const val KIND_VAULT = "vault"
        const val KIND_DECOY = "decoy"
    }
}

/**
 * Folder-list format stored as a message in the private Registry channel,
 * so a fresh login on a new phone can rediscover every folder.
 * Hand-rolled JSON (flat objects only) to stay unit-testable off-device.
 *
 *   TVREG1
 *   {"v":1,"folders":[{"chatId":-1001,"name":"Camera","createdAt":1767000000}]}
 */
object Registry {
    const val PREFIX = "TVREG1"
    const val CHANNEL_TITLE = "TeleVault Registry"

    fun encode(folders: List<FolderInfo>): String {
        val items = folders.joinToString(",") { f ->
            val kindPart = if (f.kind != FolderInfo.KIND_FOLDER) {
                ",\"kind\":${quote(f.kind)}"
            } else {
                ""
            }
            "{\"chatId\":${f.chatId},\"name\":${quote(f.name)}," +
                "\"createdAt\":${f.createdAtEpochSeconds}$kindPart}"
        }
        return "$PREFIX\n{\"v\":1,\"folders\":[$items]}"
    }

    fun decode(text: String?): List<FolderInfo>? {
        if (text.isNullOrBlank() || !text.startsWith(PREFIX)) return null
        val json = text.substring(PREFIX.length).trim()
        if (!json.contains("\"folders\"")) return null
        val folders = mutableListOf<FolderInfo>()
        // Each folder is a flat {...} object; names may contain escaped braces.
        var i = 0
        while (true) {
            val start = json.indexOf("{\"chatId\"", i)
            if (start < 0) break
            var depth = 0
            var inString = false
            var escaped = false
            var end = -1
            for (j in start until json.length) {
                val c = json[j]
                when {
                    escaped -> escaped = false
                    c == '\\' && inString -> escaped = true
                    c == '"' -> inString = !inString
                    !inString && c == '{' -> depth++
                    !inString && c == '}' -> {
                        depth--
                        if (depth == 0) {
                            end = j
                            break
                        }
                    }
                }
            }
            if (end < 0) return null
            val obj = json.substring(start, end + 1)
            val chatId = Regex("\"chatId\"\\s*:\\s*(-?\\d+)").find(obj)
                ?.groupValues?.get(1)?.toLongOrNull() ?: return null
            val name = extractString(obj, "name") ?: return null
            val createdAt = Regex("\"createdAt\"\\s*:\\s*(-?\\d+)").find(obj)
                ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val kind = extractString(obj, "kind")
                ?.takeIf {
                    it == FolderInfo.KIND_VAULT || it == FolderInfo.KIND_DECOY
                } ?: FolderInfo.KIND_FOLDER
            // Skip corrupt entries instead of inventing folders.
            if (chatId != 0L && name.isNotBlank() &&
                folders.none { it.chatId == chatId }
            ) {
                folders.add(FolderInfo(chatId, name, createdAt, kind))
            }
            i = end + 1
        }
        return folders
    }

    /**
     * What a registry sync may do, decided purely so it is testable:
     * [foldersToUpsert] into the local index, [localChatIdsToDelete]
     * from it, and whether the registry itself must be rewritten
     * (it still lists a deleted/dead folder, or misses a local one).
     */
    data class ReconcileResult(
        val foldersToUpsert: List<FolderInfo>,
        val localChatIdsToDelete: List<Long>,
        val registryNeedsRewrite: Boolean,
    )

    /**
     * Reconciles the local folder list with the Registry without
     * resurrecting deleted folders: registry entries whose chatId is
     * [tombstonedChatIds] (deleted on this device, registry rewrite
     * may have failed) or [deadChatIds] (channel no longer exists in
     * Telegram) are dropped everywhere. Local-only folders (created
     * here, registry persist failed) are kept and flag a rewrite —
     * deleting them would orphan a live channel. Vault/decoy entries
     * are not folders and are ignored here.
     */
    fun reconcile(
        local: List<FolderInfo>,
        registry: List<FolderInfo>,
        tombstonedChatIds: Set<Long>,
        deadChatIds: Set<Long>,
    ): ReconcileResult {
        val excluded = tombstonedChatIds + deadChatIds
        val registryFolders = registry.filter {
            it.kind == FolderInfo.KIND_FOLDER && it.chatId !in excluded
        }
        val localFolders = local.filter {
            it.kind == FolderInfo.KIND_FOLDER && it.chatId !in excluded
        }
        val toDelete = local
            .filter { it.kind == FolderInfo.KIND_FOLDER && it.chatId in excluded }
            .map { it.chatId }
        val registryIds = registryFolders.map { it.chatId }.toSet()
        val localOnly = localFolders.filter { it.chatId !in registryIds }
        val registryStale = registry.any {
            it.kind == FolderInfo.KIND_FOLDER && it.chatId in excluded
        }
        return ReconcileResult(
            foldersToUpsert = registryFolders,
            localChatIdsToDelete = toDelete,
            registryNeedsRewrite = registryStale || localOnly.isNotEmpty(),
        )
    }

    /**
     * The folder list a Registry write must contain: local folders
     * win (freshest names), registry folders the local index does
     * not know are preserved (a persist before the first sync must
     * not wipe them) unless tombstoned/dead, and vault/decoy
     * entries are preserved even when the local vault rows are
     * missing (fresh login, reset of local rows) — losing them
     * would make the Vault undiscoverable on a new phone. A local
     * vault row for a kind replaces the registry entry of that kind.
     */
    fun mergeForPersist(
        localFolders: List<FolderInfo>,
        localVaults: List<FolderInfo>,
        existingRegistry: List<FolderInfo>,
        tombstonedChatIds: Set<Long> = emptySet(),
    ): List<FolderInfo> {
        val localIds = localFolders.map { it.chatId }.toSet()
        val preservedFolders = existingRegistry.filter {
            it.kind == FolderInfo.KIND_FOLDER &&
                it.chatId !in localIds &&
                it.chatId !in tombstonedChatIds
        }
        val localVaultKinds = localVaults.map { it.kind }.toSet()
        val preservedVaults = existingRegistry.filter {
            it.kind != FolderInfo.KIND_FOLDER && it.kind !in localVaultKinds
        }
        return localFolders + preservedFolders + localVaults + preservedVaults
    }

    private fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    private fun extractString(obj: String, key: String): String? {
        val keyIdx = obj.indexOf("\"$key\"")
        if (keyIdx < 0) return null
        var i = obj.indexOf(':', keyIdx)
        if (i < 0) return null
        i++
        while (i < obj.length && obj[i].isWhitespace()) i++
        if (i >= obj.length || obj[i] != '"') return null
        i++
        val sb = StringBuilder()
        while (i < obj.length) {
            val c = obj[i]
            when {
                c == '\\' && i + 1 < obj.length -> {
                    when (val n = obj[i + 1]) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            val hex = obj.substring(i + 2, minOf(i + 6, obj.length))
                            val code = hex.toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> sb.append(n)
                    }
                    i += 2
                }
                c == '"' -> return sb.toString()
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return null
    }
}

/** Which gallery tab a file belongs to. Photos/Videos/Files never mix. */
enum class MediaKind { Photo, Video, File }

fun mediaKindOf(mimeType: String, name: String): MediaKind {
    val mime = mimeType.trim().lowercase()
    if (mime.startsWith("image/")) return MediaKind.Photo
    if (mime.startsWith("video/")) return MediaKind.Video
    // Mime is often missing/generic (application/octet-stream) for
    // documents, so the extension decides. A video must never fall
    // into Files just because its mime was generic.
    val ext = name.trim().substringAfterLast('.', "").trim().lowercase()
    return when (ext) {
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp",
        "avif", "tif", "tiff" -> MediaKind.Photo
        "mp4", "m4v", "mkv", "mov", "webm", "3gp", "3gpp", "avi",
        "mpg", "mpeg", "ts", "wmv", "flv" -> MediaKind.Video
        else -> MediaKind.File
    }
}
