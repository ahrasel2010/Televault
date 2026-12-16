package app.televault.core

import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Split upload for files larger than Telegram's per-file limit.
 *
 * A big file is uploaded as several part messages in the same folder
 * channel. Every part caption carries the whole file's identity
 * (original SHA-256 = group id, name, total size, part number/count and
 * the part's own SHA-256), so a fresh phone can rescan the channel,
 * recognise the parts, show ONE gallery item, and join the parts back
 * into the exact original file (verified by the original SHA-256).
 */
object SplitLogic {
    /**
     * Files up to this size upload as a single message. 1.9 GB stays
     * safely below Telegram's 2 GB free-account limit (and below the
     * 4 GB Premium limit), so parts are uploadable on any account.
     * A build-time override exists for testing the split path with small
     * files; release/CI builds never set it (see app/build.gradle.kts).
     */
    const val DEFAULT_THRESHOLD_BYTES = 1_900_000_000L

    fun needsSplit(sizeBytes: Long, thresholdBytes: Long = DEFAULT_THRESHOLD_BYTES): Boolean =
        sizeBytes > thresholdBytes

    data class PartPlan(val index: Int, val offset: Long, val length: Long)

    /** Part layout for [sizeBytes]: every part <= threshold, in order. */
    fun plan(sizeBytes: Long, thresholdBytes: Long = DEFAULT_THRESHOLD_BYTES): List<PartPlan> {
        require(sizeBytes > 0) { "size must be positive" }
        require(thresholdBytes > 0) { "threshold must be positive" }
        if (sizeBytes <= thresholdBytes) return listOf(PartPlan(1, 0, sizeBytes))
        val parts = ArrayList<PartPlan>()
        var offset = 0L
        var index = 1
        while (offset < sizeBytes) {
            val length = minOf(thresholdBytes, sizeBytes - offset)
            parts += PartPlan(index, offset, length)
            offset += length
            index++
        }
        return parts
    }

    /** True only for the exact index set 1..[totalParts] (no gaps/extras). */
    fun isExactPartSet(indices: Collection<Int>, totalParts: Int): Boolean =
        totalParts >= 1 && indices.toSet() == (1..totalParts).toSet()

    /** One part message as seen by a rescan, for generation selection. */
    data class PartCandidate(
        val partIndex: Int,
        val totalParts: Int,
        val totalSizeBytes: Long,
        val partSizeBytes: Long,
        val messageId: Long,
    )

    /**
     * Picks ONE consistent generation of a split group. The same file
     * uploaded twice with different split thresholds leaves two
     * generations (e.g. parts=2 and parts=3) under one group hash;
     * merging them produced a Franken-group with wrong partCount.
     * A generation is (totalParts, totalSizeBytes). Preference:
     * complete exact 1..N generations first (part sizes summing to
     * the total), then the generation with the most distinct parts,
     * then the newest message. Returns the chosen generation's
     * candidates, one per part index (earliest message wins).
     */
    fun selectGeneration(candidates: List<PartCandidate>): List<PartCandidate> {
        if (candidates.isEmpty()) return emptyList()
        val generations = candidates
            .filter { it.totalParts >= 1 && it.partIndex in 1..it.totalParts }
            .groupBy { it.totalParts to it.totalSizeBytes }
        if (generations.isEmpty()) return emptyList()
        fun deduped(list: List<PartCandidate>): List<PartCandidate> =
            list.groupBy { it.partIndex }
                .mapValues { (_, dupes) -> dupes.minByOrNull { it.messageId }!! }
                .values.sortedBy { it.partIndex }
        fun isComplete(list: List<PartCandidate>): Boolean {
            val parts = deduped(list)
            return isExactPartSet(parts.map { it.partIndex }, parts.first().totalParts) &&
                (parts.first().totalSizeBytes <= 0 ||
                    parts.sumOf { it.partSizeBytes } == parts.first().totalSizeBytes)
        }
        val ranked = generations.values.sortedWith(
            compareByDescending<List<PartCandidate>> { isComplete(it) }
                .thenByDescending { deduped(it).size }
                .thenByDescending { list -> list.maxOf { it.messageId } },
        )
        return deduped(ranked.first())
    }

    fun partFileName(originalName: String, index: Int, totalParts: Int): String =
        "$originalName.part$index-of-$totalParts"

    /**
     * Joins [partFiles] in order into [output], streaming (never loads a
     * whole part into RAM), then verifies the original SHA-256. On any
     * mismatch the joined file is deleted and false returned: a corrupt
     * restore must never be handed to the user as if it were the original.
     */
    fun joinAndVerify(partFiles: List<File>, output: File, expectedSha256: String): Boolean {
        output.parentFile?.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            output.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                for (part in partFiles) {
                    part.inputStream().use { ins ->
                        while (true) {
                            val read = ins.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            output.delete()
            return false
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            output.delete()
            return false
        }
        return true
    }

    /** SHA-256 of a byte range of [input] already positioned at its start. */
    fun sha256Hex(input: InputStream): String = Hashing.sha256Hex(input)
}

/**
 * Caption metadata for one part message.
 * Format: MS1P|group=<orig sha256>|part=<i>|parts=<n>|name=<enc>|
 *         size=<total bytes>|sha256=<orig sha256>|psha256=<part sha256>|
 *         psize=<part bytes>|ts=<epoch>|mime=<enc>
 * The name shrinks until the caption fits Telegram's 1024-char limit,
 * same as FileMeta.
 */
data class PartMeta(
    val groupSha256: String,
    val partIndex: Int,
    val totalParts: Int,
    val name: String,
    val totalSizeBytes: Long,
    val sha256: String,
    val partSha256: String,
    val partSizeBytes: Long,
    val epochSeconds: Long,
    val mimeType: String,
    /** Whole-file video duration in seconds, 0 when unknown. */
    val durationSeconds: Int = 0,
    /** Path inside an uploaded folder, empty for single files. */
    val relativePath: String = "",
    /** Trash marker (epoch ms, 0 = live), on every part. tr=. */
    val trashedAtMs: Long = 0,
) {
    fun encodeCaption(): String {
        fun enc(s: String): String =
            URLEncoder.encode(s, StandardCharsets.UTF_8.name()).replace("+", "%20")
        var shortName = name
        var shortPath = relativePath
        fun build(): String =
            "MS1P|group=$groupSha256|part=$partIndex|parts=$totalParts" +
                "|name=${enc(shortName)}|size=$totalSizeBytes|sha256=$sha256" +
                "|psha256=$partSha256|psize=$partSizeBytes|ts=$epochSeconds" +
                "|mime=${enc(mimeType)}" +
                (if (durationSeconds > 0) "|dur=$durationSeconds" else "") +
                (if (shortPath.isNotBlank()) "|rp=${enc(shortPath)}" else "") +
                (if (trashedAtMs > 0) "|tr=$trashedAtMs" else "")
        var caption = build()
        while (caption.length > FileMeta.CAPTION_LIMIT && shortPath.isNotEmpty()) {
            shortPath = shortPath.dropLast(maxOf(1, shortPath.length / 4))
            caption = build()
        }
        while (caption.length > FileMeta.CAPTION_LIMIT && shortName.length > 1) {
            shortName = shortName.dropLast(maxOf(1, shortName.length / 4))
            caption = build()
        }
        return caption
    }

    companion object {
        fun decodeCaption(caption: String?): PartMeta? {
            if (caption.isNullOrBlank() || !caption.startsWith("MS1P|")) return null
            val fields = HashMap<String, String>()
            for (part in caption.split("|").drop(1)) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                fields[part.substring(0, idx)] = part.substring(idx + 1)
            }
            fun dec(s: String?): String? =
                s?.let { runCatching { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }.getOrNull() }
            val hex = Regex("[0-9a-f]{64}")
            val group = fields["group"]?.lowercase() ?: return null
            val sha = fields["sha256"]?.lowercase() ?: return null
            val partSha = fields["psha256"]?.lowercase() ?: return null
            if (!hex.matches(group) || !hex.matches(sha) || !hex.matches(partSha)) return null
            val partIndex = fields["part"]?.toIntOrNull() ?: return null
            val totalParts = fields["parts"]?.toIntOrNull() ?: return null
            if (partIndex < 1 || totalParts < 1 || partIndex > totalParts) return null
            val name = dec(fields["name"]) ?: return null
            val size = fields["size"]?.toLongOrNull() ?: return null
            val partSize = fields["psize"]?.toLongOrNull() ?: return null
            if (size <= 0 || partSize <= 0) return null
            return PartMeta(
                groupSha256 = group,
                partIndex = partIndex,
                totalParts = totalParts,
                name = name,
                totalSizeBytes = size,
                sha256 = sha,
                partSha256 = partSha,
                partSizeBytes = partSize,
                epochSeconds = fields["ts"]?.toLongOrNull() ?: 0L,
                mimeType = dec(fields["mime"]) ?: "application/octet-stream",
                durationSeconds = fields["dur"]?.toIntOrNull()?.takeIf { it > 0 } ?: 0,
                relativePath = dec(fields["rp"]) ?: "",
                trashedAtMs = fields["tr"]?.toLongOrNull()
                    ?.takeIf { it > 0 } ?: 0L,
            )
        }
    }
}
