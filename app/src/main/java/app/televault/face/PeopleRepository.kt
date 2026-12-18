package app.televault.face

import app.televault.core.Diagnostics
import app.televault.core.FaceLogic
import app.televault.data.FaceEntity
import app.televault.data.IndexDb
import app.televault.data.PersonEntity
import java.util.UUID

/**
 * People group corrections + centroid bookkeeping. All operations are
 * account-scoped and keep the user's name/hidden choices: a scan never
 * renames or unhides a person, and merge/remove never resurrect an
 * excluded (user-removed) face.
 */
class PeopleRepository(private val db: IndexDb) {

    suspend fun rename(accountId: String, personId: String, name: String) {
        db.dao().renamePerson(
            accountId, personId, name.trim(), System.currentTimeMillis(),
        )
        Diagnostics.log("people", "person renamed")
    }

    suspend fun setHidden(accountId: String, personId: String, hidden: Boolean) {
        db.dao().setPersonHidden(
            accountId, personId, hidden, System.currentTimeMillis(),
        )
    }

    /**
     * Merge [sourceId] into [targetId]. The target keeps its name
     * (or adopts the source's name if it has none), faces move, the
     * source row is deleted and the target centroid/cover recomputed.
     */
    suspend fun merge(accountId: String, sourceId: String, targetId: String) {
        if (sourceId == targetId) return
        val dao = db.dao()
        val people = dao.peopleForAccount(accountId)
        val source = people.firstOrNull { it.personId == sourceId } ?: return
        val target = people.firstOrNull { it.personId == targetId } ?: return
        dao.moveFacesToPerson(accountId, sourceId, targetId)
        dao.deletePerson(accountId, sourceId)
        if (target.name.isBlank() && source.name.isNotBlank()) {
            dao.renamePerson(
                accountId, targetId, source.name, System.currentTimeMillis(),
            )
        }
        refreshPerson(accountId, targetId)
        Diagnostics.log("people", "merged two people groups")
    }

    /** Remove one wrong face from its group (kept excluded forever). */
    suspend fun removeFace(accountId: String, face: FaceEntity) {
        db.dao().excludeFace(accountId, face.faceId)
        if (face.personId.isNotBlank()) {
            refreshPerson(accountId, face.personId)
        }
        Diagnostics.log("people", "removed a wrong photo from a group")
    }

    /**
     * Recomputes a person's centroid, face count and cover from its
     * live faces. A person left with no faces is deleted (its name
     * went with the last photo; keeping an empty group would confuse).
     */
    suspend fun refreshPerson(accountId: String, personId: String) {
        val dao = db.dao()
        val person = dao.peopleForAccount(accountId)
            .firstOrNull { it.personId == personId } ?: return
        val faces = dao.facesForPerson(accountId, personId)
        if (faces.isEmpty()) {
            dao.deletePerson(accountId, personId)
            return
        }
        val embeddings = faces.mapNotNull { face ->
            FaceLogic.decodeEmbedding(face.embedding)
                .takeIf { it.size == FaceLogic.EMBEDDING_SIZE }
        }
        val coverId = FaceLogic.pickCoverFaceId(
            faces.map { it.faceId to it.quality },
        ) ?: ""
        dao.upsertPerson(
            person.copy(
                centroid = FaceLogic.encodeEmbedding(
                    FaceLogic.centroid(embeddings),
                ),
                faceCount = faces.size,
                coverFaceId = coverId,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun refreshPeople(accountId: String, personIds: Collection<String>) {
        for (personId in personIds.toSet()) {
            if (personId.isNotBlank()) refreshPerson(accountId, personId)
        }
    }

    companion object {
        fun newPersonId(): String = "person-" + UUID.randomUUID().toString()
        fun newFaceId(): String = "face-" + UUID.randomUUID().toString()
    }
}
