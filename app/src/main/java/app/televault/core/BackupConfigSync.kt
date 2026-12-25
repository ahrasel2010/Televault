package app.televault.core

/**
 * Per-account Auto Backup configuration stored as its own message
 * (TVCFG1) in the account's Registry channel, so logging in on a
 * new phone with the same api_id/api_hash + Telegram account
 * restores the backup settings too — no re-ticking folders.
 *
 * Folder selection is stored by source-folder NAME + kind
 * ("WhatsApp|Photo"), never by MediaStore bucket id: bucket ids
 * differ per phone. Local-only state is deliberately NOT synced:
 * last/next run, attempt outcome, counts, paused, permissions and
 * battery/autostart switches belong to the phone, not the account.
 * Vault PIN/Recovery are never part of this.
 */
data class BackupConfigSnapshot(
    val enabled: Boolean,
    val schedule: BackupSchedule,
    val network: BackupNetwork,
    val chargingOnly: Boolean,
    val includeSmallPhotos: Boolean,
    /** Selected source folders as "bucketName|Kind". */
    val selectedFolderNames: Set<String>,
    /** When the user last changed this config (last writer wins). */
    val updatedAtMs: Long,
)

object BackupConfigSync {
    const val PREFIX = "TVCFG1"

    fun folderNameKey(bucketName: String, kind: MediaKind): String =
        "$bucketName|${kind.name}"

    fun encode(snapshot: BackupConfigSnapshot): String {
        val names = snapshot.selectedFolderNames.sorted()
            .joinToString(",") { quote(it) }
        return "$PREFIX\n{\"v\":1,\"enabled\":${snapshot.enabled}," +
            "\"schedule\":${quote(snapshot.schedule.name)}," +
            "\"network\":${quote(snapshot.network.name)}," +
            "\"chargingOnly\":${snapshot.chargingOnly}," +
            "\"includeSmallPhotos\":${snapshot.includeSmallPhotos}," +
            "\"updatedAt\":${snapshot.updatedAtMs}," +
            "\"folders\":[$names]}"
    }

    fun decode(text: String?): BackupConfigSnapshot? {
        if (text.isNullOrBlank() || !text.startsWith(PREFIX)) return null
        val json = text.substring(PREFIX.length).trim()
        if (!json.contains("\"folders\"")) return null
        fun bool(key: String): Boolean? =
            Regex("\"$key\"\\s*:\\s*(true|false)").find(json)
                ?.groupValues?.get(1)?.toBooleanStrictOrNull()
        val enabled = bool("enabled") ?: return null
        val schedule = extractString(json, "schedule")
            ?.let { runCatching { BackupSchedule.valueOf(it) }.getOrNull() }
            ?: return null
        val network = extractString(json, "network")
            ?.let { runCatching { BackupNetwork.valueOf(it) }.getOrNull() }
            ?: return null
        val updatedAt = Regex("\"updatedAt\"\\s*:\\s*(\\d+)").find(json)
            ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val foldersStart = json.indexOf("\"folders\"")
        val arrayStart = json.indexOf('[', foldersStart)
        val arrayEnd = json.lastIndexOf(']')
        if (arrayStart < 0 || arrayEnd < arrayStart) return null
        val names = extractAllStrings(json.substring(arrayStart, arrayEnd + 1))
            ?: return null
        return BackupConfigSnapshot(
            enabled = enabled,
            schedule = schedule,
            network = network,
            chargingOnly = bool("chargingOnly") ?: true,
            includeSmallPhotos = bool("includeSmallPhotos") ?: false,
            selectedFolderNames = names.toSet(),
            updatedAtMs = updatedAt,
        )
    }

    /**
     * Whether the Registry copy should replace the local config.
     * A fresh phone/account (never configured locally:
     * [localConfigured] false) always adopts the Registry copy.
     * Otherwise last writer wins by [BackupConfigSnapshot.updatedAtMs],
     * so an empty default on a new phone can never wipe the real
     * config, and a deliberate change on either phone propagates.
     */
    fun shouldRestore(
        localConfigured: Boolean,
        localUpdatedAtMs: Long,
        remote: BackupConfigSnapshot?,
    ): Boolean {
        if (remote == null) return false
        if (!localConfigured) return true
        return remote.updatedAtMs > localUpdatedAtMs
    }

    /** Whether the local config should be pushed to the Registry. */
    fun shouldPush(
        localConfigured: Boolean,
        localUpdatedAtMs: Long,
        remote: BackupConfigSnapshot?,
    ): Boolean {
        if (!localConfigured) return false
        if (remote == null) return true
        return localUpdatedAtMs > remote.updatedAtMs
    }

    /**
     * Maps restored folder names onto this phone's source folders.
     * Returns (knownKeys, excludedKeys): every folder on this phone
     * is known, and only name+kind matches stay ticked. Folders
     * that exist only on the old phone simply do not appear.
     */
    fun selectionForPhone(
        selectedFolderNames: Set<String>,
        phoneFolders: List<BackupLogic.SourceFolderSummary>,
    ): Pair<Set<String>, Set<String>> {
        val known = phoneFolders.map { it.folderKey }.toSet()
        val excluded = phoneFolders
            .filter {
                folderNameKey(it.bucketName, it.kind) !in selectedFolderNames
            }
            .map { it.folderKey }
            .toSet()
        return known to excluded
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
                else -> if (c.code < 0x20) {
                    sb.append("\\u%04x".format(c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        return sb.append('"').toString()
    }

    private fun extractString(json: String, key: String): String? {
        val keyIdx = json.indexOf("\"$key\"")
        if (keyIdx < 0) return null
        var i = json.indexOf(':', keyIdx)
        if (i < 0) return null
        i++
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != '"') return null
        return parseString(json, i)?.first
    }

    private fun extractAllStrings(array: String): List<String>? {
        val out = mutableListOf<String>()
        var i = 0
        while (i < array.length) {
            if (array[i] == '"') {
                val (value, next) = parseString(array, i) ?: return null
                out += value
                i = next
            } else {
                i++
            }
        }
        return out
    }

    /** Parses a JSON string at [start] (the opening quote). */
    private fun parseString(s: String, start: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var i = start + 1
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length -> {
                    when (val n = s[i + 1]) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            val hex = s.substring(i + 2, minOf(i + 6, s.length))
                            val code = hex.toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> sb.append(n)
                    }
                    i += 2
                }
                c == '"' -> return sb.toString() to (i + 1)
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return null
    }
}
