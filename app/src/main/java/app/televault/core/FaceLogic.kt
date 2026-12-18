package app.televault.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.sqrt

/**
 * Phase 5 on-device face grouping: pure logic, no Android/ML types,
 * so clustering, correction tools and privacy scope are unit-testable.
 *
 * Embeddings come from MobileFaceNet (112x112 -> 128-d, mirror-averaged,
 * L2-normalised). Cosine similarity of two normalised embeddings is
 * their dot product. The auto-group threshold is deliberately
 * conservative: a wrong merge (two people in one group) is much harder
 * for the user to untangle than a split group, and the People screen
 * offers Merge for splits. Nothing here ever sends a photo anywhere.
 */
object FaceLogic {

    const val EMBEDDING_SIZE = 128

    /**
     * Minimum cosine similarity to a person's centroid for a new face
     * to join that person automatically. ArcFace-style embeddings put
     * same-person pairs mostly above ~0.45 and different people mostly
     * below ~0.35; 0.55 keeps false grouping rare at the cost of some
     * split groups the user can Merge.
     */
    const val MATCH_THRESHOLD = 0.55f

    /** Faces in the same photo/video closer than this are one face seen twice. */
    const val SAME_MEDIA_DEDUP_THRESHOLD = 0.80f

    /** Smallest face (px, on the decoded scan bitmap) worth embedding. */
    const val MIN_FACE_PX = 48

    fun normalize(v: FloatArray): FloatArray {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x
        val norm = sqrt(sum).toFloat()
        if (norm <= 0f || norm.isNaN()) return FloatArray(v.size)
        return FloatArray(v.size) { v[it] / norm }
    }

    /** Cosine similarity; inputs need not be normalised. 0 on bad input. */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i]
            na += a[i].toDouble() * a[i]
            nb += b[i].toDouble() * b[i]
        }
        if (na <= 0.0 || nb <= 0.0) return 0f
        return (dot / (sqrt(na) * sqrt(nb))).toFloat().coerceIn(-1f, 1f)
    }

    /** Mean of embeddings, re-normalised. Empty list -> zero vector. */
    fun centroid(embeddings: List<FloatArray>): FloatArray {
        if (embeddings.isEmpty()) return FloatArray(EMBEDDING_SIZE)
        val size = embeddings.first().size
        val sum = DoubleArray(size)
        var used = 0
        for (e in embeddings) {
            if (e.size != size) continue
            for (i in 0 until size) sum[i] += e[i]
            used++
        }
        if (used == 0) return FloatArray(size)
        return normalize(FloatArray(size) { (sum[it] / used).toFloat() })
    }

    data class PersonCentroid(val personId: String, val centroid: FloatArray)

    /**
     * Which existing person a new face belongs to, or null for a new
     * person. Best centroid wins, but only at/above [MATCH_THRESHOLD];
     * ties keep the first (stable order from the caller).
     */
    fun assignPerson(
        embedding: FloatArray,
        people: List<PersonCentroid>,
        threshold: Float = MATCH_THRESHOLD,
    ): String? {
        var bestId: String? = null
        var bestScore = threshold
        for (person in people) {
            val score = cosine(embedding, person.centroid)
            if (score >= bestScore) {
                // >= so an exact-threshold match joins; strictly greater
                // would be needed to replace an earlier equal best, so
                // only replace when clearly better or first match.
                if (bestId == null || score > bestScore) {
                    bestId = person.personId
                    bestScore = score
                }
            }
        }
        return bestId
    }

    /** True when [embedding] duplicates a face already kept for this media. */
    fun isDuplicateInMedia(
        embedding: FloatArray,
        existingInMedia: List<FloatArray>,
        threshold: Float = SAME_MEDIA_DEDUP_THRESHOLD,
    ): Boolean = existingInMedia.any { cosine(embedding, it) >= threshold }

    // ---- Embedding storage codec (Room BLOB) ----

    fun encodeEmbedding(embedding: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(embedding.size * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        for (x in embedding) buffer.putFloat(x)
        return buffer.array()
    }

    fun decodeEmbedding(bytes: ByteArray?): FloatArray {
        if (bytes == null || bytes.size % 4 != 0) return FloatArray(0)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { buffer.getFloat(it * 4) }
    }

    // ---- Scan scope / privacy ----

    /**
     * Vault photos must never be face-scanned. By design the scan only
     * reads MediaStore, and Vault files live in app-private storage /
     * encrypted on Telegram, so they are not in MediaStore at all.
     * This predicate is the second line of defence: anything that
     * looks like app-private, Vault, cache or thumbnail storage is
     * excluded even if some other app copied it into a media folder.
     */
    fun isScannablePath(relativePath: String?, bucketName: String?): Boolean {
        val path = (relativePath ?: "").lowercase(Locale.ROOT)
            .replace('\\', '/').trim('/')
        val bucket = (bucketName ?: "").lowercase(Locale.ROOT).trim()
        if (path.isEmpty() && bucket.isEmpty()) return true
        val segments = path.split('/').filter { it.isNotEmpty() }
        val blockedSegments = setOf(
            "vault", "vault-open", "vault-import", "vault-export",
            "vault-enc", "vault-parts", "vault-pending", "vault-upload",
            "intruder", ".thumbnails", "cache", "caches",
        )
        if (segments.any { it in blockedSegments }) return false
        // App-private dirs leaked into a media collection.
        if ("android/data/app.televault" in path) return false
        if (bucket in blockedSegments) return false
        if (bucket == "app.televault") return false
        return true
    }

    /**
     * Incremental scan decision: scan only media that is new or whose
     * size/modified stamp changed since the last completed scan.
     * A previously failed item is retried (its stamp is not trusted).
     */
    fun needsScan(
        scannedSizeBytes: Long?,
        scannedDateModifiedSeconds: Long?,
        scannedOk: Boolean,
        sizeBytes: Long,
        dateModifiedSeconds: Long,
    ): Boolean {
        if (scannedSizeBytes == null || scannedDateModifiedSeconds == null) return true
        if (!scannedOk) return true
        return scannedSizeBytes != sizeBytes ||
            scannedDateModifiedSeconds != dateModifiedSeconds
    }

    // ---- Correction tools (merge / remove / hide) ----

    data class FaceRef(
        val faceId: String,
        val personId: String,
        val mediaKey: String,
        val excluded: Boolean = false,
    )

    /**
     * Merge [sourceId] into [targetId]: every live face of the source
     * moves to the target. Excluded (user-removed) faces stay excluded
     * and unassigned, so a merge never resurrects a removed photo.
     * Returns the updated face list; the caller deletes the source
     * person row and recomputes the target centroid.
     */
    fun mergeFaces(
        faces: List<FaceRef>,
        sourceId: String,
        targetId: String,
    ): List<FaceRef> {
        if (sourceId == targetId) return faces
        return faces.map { face ->
            when {
                face.excluded -> face
                face.personId == sourceId -> face.copy(personId = targetId)
                else -> face
            }
        }
    }

    /**
     * Remove one wrong photo from a person: the face becomes excluded
     * and unassigned, so later scans of the same media do not put it
     * back. Other faces of the same group photo (other people) are
     * untouched.
     */
    fun removeFace(faces: List<FaceRef>, faceId: String): List<FaceRef> =
        faces.map { face ->
            if (face.faceId == faceId) {
                face.copy(personId = "", excluded = true)
            } else {
                face
            }
        }

    /** Media keys a person appears in (group photos count for everyone). */
    fun mediaKeysForPerson(faces: List<FaceRef>, personId: String): Set<String> =
        faces.filter { !it.excluded && it.personId == personId }
            .map { it.mediaKey }.toSet()

    // ---- Search by name ----

    /**
     * Does [query] name this person? Every query word must appear in
     * the person's name (case-insensitive), matching how file search
     * treats words. Blank names never match.
     */
    fun nameMatchesQuery(personName: String, query: String): Boolean {
        val name = personName.trim().lowercase(Locale.ROOT)
        if (name.isEmpty()) return false
        val words = query.trim().lowercase(Locale.ROOT)
            .split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        return words.all { it in name }
    }

    /** Cover face: the largest, sharpest-looking face wins. */
    fun pickCoverFaceId(candidates: List<Pair<String, Float>>): String? =
        candidates.maxByOrNull { it.second }?.first
}
