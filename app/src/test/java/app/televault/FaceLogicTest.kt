package app.televault

import app.televault.core.FaceLogic
import app.televault.data.IndexDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Phase 5 People logic: clustering threshold, correction tools,
 * search-by-name, Vault exclusion, incremental scan and the additive
 * Room migration. Device-only parts (ML Kit detection, TFLite
 * embedding, real photos) are covered by docs/PHASE5_TEST.md.
 */
class FaceLogicTest {

    /** Unit vector at [degrees] in the first two dimensions. */
    private fun vec(degrees: Double): FloatArray {
        val rad = Math.toRadians(degrees)
        val v = FloatArray(FaceLogic.EMBEDDING_SIZE)
        v[0] = cos(rad).toFloat()
        v[1] = sin(rad).toFloat()
        return FaceLogic.normalize(v)
    }

    @Test
    fun cosineAndNormalize() {
        assertEquals(1f, FaceLogic.cosine(vec(0.0), vec(0.0)), 0.001f)
        assertEquals(0f, FaceLogic.cosine(vec(0.0), vec(90.0)), 0.001f)
        assertEquals(-1f, FaceLogic.cosine(vec(0.0), vec(180.0)), 0.001f)
        assertEquals(0f, FaceLogic.cosine(FloatArray(0), vec(0.0)), 0f)
        val zero = FaceLogic.normalize(FloatArray(FaceLogic.EMBEDDING_SIZE))
        assertTrue(zero.all { it == 0f })
    }

    @Test
    fun embeddingCodecRoundTrips() {
        val original = vec(37.0)
        val decoded = FaceLogic.decodeEmbedding(FaceLogic.encodeEmbedding(original))
        assertEquals(original.size, decoded.size)
        for (i in original.indices) {
            assertEquals(original[i], decoded[i], 0.0001f)
        }
        assertEquals(0, FaceLogic.decodeEmbedding(null).size)
        assertEquals(0, FaceLogic.decodeEmbedding(byteArrayOf(1, 2, 3)).size)
    }

    @Test
    fun samePersonJoinsDifferentPersonDoesNot() {
        val alice = FaceLogic.PersonCentroid("alice", vec(0.0))
        // cos(20°) ≈ 0.94: clearly the same person.
        assertEquals(
            "alice",
            FaceLogic.assignPerson(vec(20.0), listOf(alice)),
        )
        // cos(80°) ≈ 0.17: a different person -> new group, never a
        // forced merge into the only existing group.
        assertNull(FaceLogic.assignPerson(vec(80.0), listOf(alice)))
        // No people yet -> new group.
        assertNull(FaceLogic.assignPerson(vec(0.0), emptyList()))
    }

    @Test
    fun thresholdIsConservative() {
        val alice = FaceLogic.PersonCentroid("alice", vec(0.0))
        // cos(50°) ≈ 0.64 joins; cos(60°) = 0.50 does not. The gap
        // favours split groups (fixable with Merge) over wrong groups.
        assertEquals("alice", FaceLogic.assignPerson(vec(50.0), listOf(alice)))
        assertNull(FaceLogic.assignPerson(vec(60.0), listOf(alice)))
        assertTrue(FaceLogic.MATCH_THRESHOLD >= 0.5f)
    }

    @Test
    fun bestCentroidWins() {
        val alice = FaceLogic.PersonCentroid("alice", vec(0.0))
        val bob = FaceLogic.PersonCentroid("bob", vec(40.0))
        assertEquals(
            "bob",
            FaceLogic.assignPerson(vec(35.0), listOf(alice, bob)),
        )
        assertEquals(
            "alice",
            FaceLogic.assignPerson(vec(5.0), listOf(alice, bob)),
        )
    }

    @Test
    fun groupPhotoBelongsToEveryPersonInIt() {
        val faces = listOf(
            FaceLogic.FaceRef("f1", "alice", "photo1"),
            FaceLogic.FaceRef("f2", "bob", "photo1"),
            FaceLogic.FaceRef("f3", "alice", "photo2"),
        )
        assertEquals(
            setOf("photo1", "photo2"),
            FaceLogic.mediaKeysForPerson(faces, "alice"),
        )
        assertEquals(
            setOf("photo1"),
            FaceLogic.mediaKeysForPerson(faces, "bob"),
        )
    }

    @Test
    fun mergeMovesFacesButNeverResurrectsRemoved() {
        val faces = listOf(
            FaceLogic.FaceRef("f1", "alice2", "photo1"),
            FaceLogic.FaceRef("f2", "", "photo2", excluded = true),
            FaceLogic.FaceRef("f3", "bob", "photo3"),
        )
        val merged = FaceLogic.mergeFaces(faces, "alice2", "alice")
        assertEquals("alice", merged[0].personId)
        assertTrue(merged[1].excluded)
        assertEquals("", merged[1].personId)
        assertEquals("bob", merged[2].personId)
        // Merging a group into itself is a no-op.
        assertEquals(faces, FaceLogic.mergeFaces(faces, "bob", "bob"))
    }

    @Test
    fun removeFaceExcludesOnlyThatFace() {
        val faces = listOf(
            FaceLogic.FaceRef("f1", "alice", "photo1"),
            FaceLogic.FaceRef("f2", "bob", "photo1"),
        )
        val after = FaceLogic.removeFace(faces, "f1")
        assertTrue(after[0].excluded)
        assertEquals("", after[0].personId)
        // The other person in the same group photo is untouched.
        assertFalse(after[1].excluded)
        assertEquals(setOf("photo1"), FaceLogic.mediaKeysForPerson(after, "bob"))
        assertTrue(FaceLogic.mediaKeysForPerson(after, "alice").isEmpty())
    }

    @Test
    fun duplicateFaceInSameMediaIsSkipped() {
        val existing = listOf(vec(0.0))
        // Same face in the next video frame.
        assertTrue(FaceLogic.isDuplicateInMedia(vec(10.0), existing))
        // A second, different person in the same photo/video.
        assertFalse(FaceLogic.isDuplicateInMedia(vec(70.0), existing))
    }

    @Test
    fun vaultAndPrivatePathsAreNeverScanned() {
        // Normal camera/gallery folders scan fine.
        assertTrue(FaceLogic.isScannablePath("DCIM/Camera", "Camera"))
        assertTrue(FaceLogic.isScannablePath("Pictures/WhatsApp", "WhatsApp"))
        assertTrue(FaceLogic.isScannablePath(null, null))
        // Vault / app-private / cache storage never scans, even if a
        // copy somehow landed in a media collection.
        assertFalse(FaceLogic.isScannablePath("vault-open", "vault-open"))
        assertFalse(FaceLogic.isScannablePath("Pictures/vault", "vault"))
        assertFalse(
            FaceLogic.isScannablePath(
                "Android/data/app.televault/cache", "cache",
            ),
        )
        assertFalse(FaceLogic.isScannablePath("DCIM/.thumbnails", ".thumbnails"))
        assertFalse(FaceLogic.isScannablePath(null, "intruder"))
        assertFalse(FaceLogic.isScannablePath("Download/vault-export", "Download"))
    }

    @Test
    fun incrementalScanOnlyNewOrChanged() {
        // Never scanned.
        assertTrue(FaceLogic.needsScan(null, null, false, 100, 10))
        // Unchanged and done: skip.
        assertFalse(FaceLogic.needsScan(100, 10, true, 100, 10))
        // Size changed (edited/replaced): rescan.
        assertTrue(FaceLogic.needsScan(100, 10, true, 200, 10))
        // Modified stamp changed: rescan.
        assertTrue(FaceLogic.needsScan(100, 10, true, 100, 11))
        // Previous attempt failed: retry even if stamps match.
        assertTrue(FaceLogic.needsScan(100, 10, false, 100, 10))
    }

    @Test
    fun searchByPersonName() {
        assertTrue(FaceLogic.nameMatchesQuery("Rasel Ahmed", "rasel"))
        assertTrue(FaceLogic.nameMatchesQuery("Rasel Ahmed", "AHMED rasel"))
        assertTrue(FaceLogic.nameMatchesQuery("আলী", "আলী"))
        assertFalse(FaceLogic.nameMatchesQuery("Rasel Ahmed", "bob"))
        assertFalse(FaceLogic.nameMatchesQuery("Rasel Ahmed", "rasel bob"))
        // Unnamed groups and blank queries never match.
        assertFalse(FaceLogic.nameMatchesQuery("", "rasel"))
        assertFalse(FaceLogic.nameMatchesQuery("Rasel", ""))
        assertFalse(FaceLogic.nameMatchesQuery("Rasel", "   "))
    }

    @Test
    fun coverPicksHighestQualityFace() {
        assertEquals(
            "big",
            FaceLogic.pickCoverFaceId(
                listOf("small" to 0.01f, "big" to 0.20f, "mid" to 0.05f),
            ),
        )
        assertNull(FaceLogic.pickCoverFaceId(emptyList()))
    }

    @Test
    fun centroidOfSimilarFacesStaysClose() {
        val centroid = FaceLogic.centroid(listOf(vec(-10.0), vec(0.0), vec(10.0)))
        assertTrue(FaceLogic.cosine(centroid, vec(0.0)) > 0.98f)
        assertTrue(FaceLogic.centroid(emptyList()).all { it == 0f })
    }

    @Test
    fun migration6To7IsAdditiveOnly() {
        assertEquals(6, IndexDb.MIGRATION_6_7.startVersion)
        assertEquals(7, IndexDb.MIGRATION_6_7.endVersion)
        val sql = IndexDb.MIGRATION_6_7_SQL
        assertTrue(sql.any { it.contains("CREATE TABLE IF NOT EXISTS `people`") })
        assertTrue(sql.any { it.contains("CREATE TABLE IF NOT EXISTS `faces`") })
        assertTrue(
            sql.any { it.contains("CREATE TABLE IF NOT EXISTS `scanned_media`") },
        )
        // No existing table is dropped or altered: index, backup
        // state and Vault rows survive the upgrade untouched.
        for (statement in sql) {
            val upper = statement.uppercase()
            assertFalse("destructive SQL: $statement", upper.contains("DROP"))
            assertFalse("destructive SQL: $statement", upper.contains("ALTER"))
            assertFalse("destructive SQL: $statement", upper.contains("DELETE"))
        }
    }
}
