package app.televault.face

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import app.televault.backup.BackupPermissions
import app.televault.backup.MediaAccess
import app.televault.backup.MediaScanner
import app.televault.backup.ScannedMedia
import app.televault.core.Diagnostics
import app.televault.core.FaceLogic
import app.televault.core.MediaKind
import app.televault.data.AccountScope
import app.televault.data.FaceEntity
import app.televault.data.IndexDb
import app.televault.data.PersonEntity
import app.televault.data.ScannedMediaEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield

/**
 * One People face-scan run: MediaStore photos/videos -> ML Kit
 * detection -> MobileFaceNet embedding -> cosine grouping into
 * people, all on this phone. Photos are never uploaded for this.
 *
 * Incremental + resumable: scanned_media rows record every finished
 * item, so only new/changed media is processed and a paused, killed
 * or constraint-interrupted scan continues where it stopped. Vault
 * media cannot be scanned: it is not in MediaStore (app-private /
 * encrypted on Telegram), and [FaceLogic.isScannablePath] excludes
 * anything Vault-like as a second line of defence.
 */
class FaceScanWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    private val full: Boolean
        get() = inputData.getBoolean(FaceScanScheduler.INPUT_FULL, false)

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo(FaceScanProgress.state.value)

    private fun foregroundInfo(state: FaceScanState): ForegroundInfo {
        val notification =
            FaceScanNotifications.progressNotification(applicationContext, state)
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(
                FaceScanNotifications.PROGRESS_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(
                FaceScanNotifications.PROGRESS_NOTIFICATION_ID, notification,
            )
        }
    }

    override suspend fun doWork(): Result {
        if (!FaceScanProgress.tryAcquireRun()) {
            Diagnostics.log("people", "another face scan is active; retrying later")
            return Result.retry()
        }
        FaceScanProgress.cancelRequested.set(false)
        FaceScanProgress.pauseRequested.set(false)
        FaceScanProgress.update {
            FaceScanState(running = true, message = "Preparing People scan…")
        }
        try {
            return runScan()
        } catch (e: CancellationException) {
            // Constraints lost (charger/Wi-Fi gone) or user cancelled:
            // finished items are in Room, the next run resumes.
            Diagnostics.log("people", "scan interrupted; progress kept in Room")
            throw e
        } catch (e: Exception) {
            Diagnostics.log("people", "scan failed: ${e.message}")
            FaceScanProgress.update {
                it.copy(
                    blocked = true,
                    message = "People scan hit a problem: ${e.message ?: "unknown"}. " +
                        "Tap Scan to try again.",
                )
            }
            return Result.retry()
        } finally {
            FaceScanProgress.update { it.copy(running = false, paused = false) }
            FaceScanNotifications.clearProgress(applicationContext)
            FaceScanProgress.releaseRun()
        }
    }

    private suspend fun runScan(): Result {
        val context = applicationContext
        runCatching { setForeground(foregroundInfo(FaceScanProgress.state.value)) }
            .onFailure {
                Diagnostics.log("people", "setForeground refused: ${it.message}")
                FaceScanNotifications.showProgress(context, FaceScanProgress.state.value)
            }

        if (BackupPermissions.mediaAccess(context) == MediaAccess.None) {
            val summary = "People scan needs photo/video permission. " +
                "Grant it on the People screen, then tap Scan."
            Diagnostics.log("people", summary)
            FaceScanPrefs.setLastSummary(context, summary)
            FaceScanProgress.update {
                it.copy(blocked = true, message = summary)
            }
            // Success, not retry: retrying without permission would
            // loop forever. The user re-starts from the People screen.
            return Result.success()
        }

        val accountId = AccountScope.currentStamp(context)
        val db = IndexDb.get(context)
        val dao = db.dao()
        val repository = PeopleRepository(db)

        val scan = MediaScanner.scanResult(context)
        if (!scan.complete && scan.items.isEmpty()) {
            val summary = "People scan could not read your photos. " +
                "Check the photo permission and tap Scan again."
            FaceScanProgress.update { it.copy(blocked = true, message = summary) }
            FaceScanPrefs.setLastSummary(context, summary)
            return Result.success()
        }
        val candidates = scan.items.filter { item ->
            (item.kind == MediaKind.Photo || item.kind == MediaKind.Video) &&
                FaceLogic.isScannablePath(item.relativePath, item.bucketName)
        }
        val scannedByKey = dao.scannedMediaForAccount(accountId)
            .associateBy { it.mediaKey }
        val todo = candidates.filter { item ->
            val row = scannedByKey[item.mediaKey]
            FaceLogic.needsScan(
                scannedSizeBytes = row?.sizeBytes,
                scannedDateModifiedSeconds = row?.dateModifiedSeconds,
                scannedOk = row?.state == "done",
                sizeBytes = item.sizeBytes,
                dateModifiedSeconds = item.dateModifiedSeconds,
            )
        }
        Diagnostics.log(
            "people",
            "face scan: ${candidates.size} photo(s)/video(s), " +
                "${todo.size} new/changed to scan (full=$full)",
        )
        if (todo.isEmpty()) {
            val summary = "People is up to date — no new photos to scan."
            FaceScanProgress.update { it.copy(message = summary, blocked = false) }
            FaceScanPrefs.setLastSummary(context, summary)
            return Result.success()
        }

        // Centroid cache for assignment; updated as people are created
        // or gain faces, persisted per item, refreshed exactly at end.
        val peopleById = LinkedHashMap<String, PersonEntity>()
        dao.peopleForAccount(accountId).forEach { peopleById[it.personId] = it }
        val touchedPeople = LinkedHashSet<String>()
        var facesFound = 0
        var finished = 0

        FaceScanProgress.update {
            it.copy(
                totalToDo = todo.size, finishedThisRun = 0,
                facesFoundThisRun = 0, blocked = false,
                message = "Scanning photos on this phone…",
            )
        }

        val engine = FaceEngine(context)
        try {
            for (item in todo) {
                if (AccountScope.currentStamp(context) != accountId) {
                    // Account switched mid-scan: stop rather than keep
                    // writing this account's groups in the background.
                    val summary = "People scan stopped: account changed. " +
                        "Tap Scan to continue."
                    FaceScanProgress.update { it.copy(message = summary) }
                    FaceScanPrefs.setLastSummary(context, summary)
                    repository.refreshPeople(accountId, touchedPeople)
                    return Result.success()
                }
                if (FaceScanProgress.cancelRequested.get() || isStopped) {
                    val summary = "People scan stopped at $finished of " +
                        "${todo.size}. Tap Scan to continue where it left off."
                    FaceScanProgress.update { it.copy(message = summary) }
                    FaceScanPrefs.setLastSummary(context, summary)
                    repository.refreshPeople(accountId, touchedPeople)
                    return Result.success()
                }
                while (FaceScanProgress.pauseRequested.get() &&
                    !FaceScanProgress.cancelRequested.get() && !isStopped
                ) {
                    FaceScanProgress.update {
                        it.copy(paused = true, message = "People scan paused.")
                    }
                    FaceScanNotifications.showProgress(
                        context, FaceScanProgress.state.value,
                    )
                    delay(1_000)
                }
                FaceScanProgress.update { it.copy(paused = false) }

                facesFound += scanOneItem(
                    engine, db, accountId, item, peopleById, touchedPeople,
                )
                finished++
                FaceScanProgress.update {
                    it.copy(
                        finishedThisRun = finished,
                        facesFoundThisRun = facesFound,
                        message = "Scanning photos on this phone…",
                    )
                }
                if (finished % 10 == 0 || finished == todo.size) {
                    FaceScanNotifications.showProgress(
                        context, FaceScanProgress.state.value,
                    )
                    runCatching {
                        setProgress(
                            androidx.work.workDataOf(
                                "done" to finished, "total" to todo.size,
                            ),
                        )
                    }
                }
                // Yield between items so a long scan does not pin a
                // core flat-out (heat); detection itself is the work.
                yield()
            }
        } finally {
            engine.close()
        }

        repository.refreshPeople(accountId, touchedPeople)
        val peopleCount = dao.peopleForAccount(accountId).count { !it.hidden }
        val summary = "People scan done: $finished photo(s)/video(s) scanned, " +
            "$facesFound face(s) grouped into $peopleCount people group(s)."
        Diagnostics.log("people", summary)
        FaceScanProgress.update { it.copy(message = summary, blocked = false) }
        FaceScanPrefs.setLastSummary(context, summary)
        if (full) FaceScanNotifications.showDone(context, summary)
        return Result.success()
    }

    /**
     * Scans one photo/video and stores its faces. Returns how many
     * faces were grouped. A failure records a "failed" scanned row
     * (retried next run) instead of aborting the whole scan.
     */
    private suspend fun scanOneItem(
        engine: FaceEngine,
        db: IndexDb,
        accountId: String,
        item: ScannedMedia,
        peopleById: LinkedHashMap<String, PersonEntity>,
        touchedPeople: MutableSet<String>,
    ): Int {
        val dao = db.dao()
        val now = System.currentTimeMillis()
        return try {
            // Reload people per item: a Merge/Rename/Hide done on the
            // People screen mid-scan must win over this run's cache,
            // or a new face could land in a just-merged-away group.
            // Centroids are persisted after every face, so reloading
            // loses nothing.
            peopleById.clear()
            dao.peopleForAccount(accountId)
                .forEach { peopleById[it.personId] = it }
            val detected = engine.detect(item.uri, item.kind)
            // Faces the user removed from this media stay removed:
            // a re-scan must not resurrect them.
            val existing = dao.facesForMedia(accountId, item.mediaKey)
            val excludedEmbeddings = existing.filter { it.excluded }
                .mapNotNull { face ->
                    FaceLogic.decodeEmbedding(face.embedding)
                        .takeIf { it.size == FaceLogic.EMBEDDING_SIZE }
                }
            // Changed media: replace its live faces with fresh ones.
            // Person names/hidden survive on the person rows. People
            // who lose a face this way are refreshed at the end too,
            // so counts/centroids never keep a deleted face.
            existing.filter { !it.excluded && it.personId.isNotBlank() }
                .forEach { touchedPeople += it.personId }
            dao.deleteLiveFacesForMedia(accountId, item.mediaKey)

            val keptEmbeddings = ArrayList<FloatArray>()
            var grouped = 0
            for (face in detected) {
                if (FaceLogic.isDuplicateInMedia(face.embedding, keptEmbeddings)) {
                    continue
                }
                if (FaceLogic.isDuplicateInMedia(
                        face.embedding, excludedEmbeddings,
                    )
                ) {
                    continue
                }
                keptEmbeddings += face.embedding

                val centroids = peopleById.values.mapNotNull { person ->
                    val centroid = FaceLogic.decodeEmbedding(person.centroid)
                    if (centroid.size == FaceLogic.EMBEDDING_SIZE) {
                        FaceLogic.PersonCentroid(person.personId, centroid)
                    } else {
                        null
                    }
                }
                val personId = FaceLogic.assignPerson(face.embedding, centroids)
                    ?: createPerson(dao, accountId, face.embedding, peopleById)
                dao.upsertFace(
                    FaceEntity(
                        faceId = PeopleRepository.newFaceId(),
                        accountId = accountId,
                        personId = personId,
                        mediaKey = item.mediaKey,
                        uri = item.uri.toString(),
                        displayName = item.displayName,
                        kind = item.kind.name,
                        bboxLeft = face.left,
                        bboxTop = face.top,
                        bboxRight = face.right,
                        bboxBottom = face.bottom,
                        embedding = FaceLogic.encodeEmbedding(face.embedding),
                        quality = face.quality,
                        dateTakenMs = item.dateTakenMs,
                        excluded = false,
                        createdAtMs = now,
                    ),
                )
                // Keep the cached centroid moving toward the new face
                // so later photos in this run match the fuller group.
                peopleById[personId]?.let { person ->
                    val oldCentroid = FaceLogic.decodeEmbedding(person.centroid)
                    val newCentroid = if (
                        oldCentroid.size == FaceLogic.EMBEDDING_SIZE &&
                        person.faceCount > 0
                    ) {
                        FaceLogic.normalize(
                            FloatArray(FaceLogic.EMBEDDING_SIZE) { i ->
                                (oldCentroid[i] * person.faceCount +
                                    face.embedding[i]) / (person.faceCount + 1)
                            },
                        )
                    } else {
                        face.embedding
                    }
                    val updated = person.copy(
                        centroid = FaceLogic.encodeEmbedding(newCentroid),
                        faceCount = person.faceCount + 1,
                        updatedAtMs = now,
                    )
                    peopleById[personId] = updated
                    dao.upsertPerson(updated)
                }
                touchedPeople += personId
                grouped++
            }
            dao.upsertScannedMedia(
                ScannedMediaEntity(
                    mediaKey = item.mediaKey,
                    accountId = accountId,
                    uri = item.uri.toString(),
                    displayName = item.displayName,
                    kind = item.kind.name,
                    sizeBytes = item.sizeBytes,
                    dateModifiedSeconds = item.dateModifiedSeconds,
                    dateTakenMs = item.dateTakenMs,
                    faceCount = grouped,
                    state = "done",
                    scannedAtMs = now,
                ),
            )
            grouped
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Diagnostics.log(
                "people",
                "scan failed for '${item.displayName}': ${e.message}",
            )
            runCatching {
                dao.upsertScannedMedia(
                    ScannedMediaEntity(
                        mediaKey = item.mediaKey,
                        accountId = accountId,
                        uri = item.uri.toString(),
                        displayName = item.displayName,
                        kind = item.kind.name,
                        sizeBytes = item.sizeBytes,
                        dateModifiedSeconds = item.dateModifiedSeconds,
                        dateTakenMs = item.dateTakenMs,
                        faceCount = 0,
                        state = "failed",
                        scannedAtMs = now,
                    ),
                )
            }
            0
        }
    }

    private suspend fun createPerson(
        dao: app.televault.data.IndexDao,
        accountId: String,
        embedding: FloatArray,
        peopleById: LinkedHashMap<String, PersonEntity>,
    ): String {
        val now = System.currentTimeMillis()
        val person = PersonEntity(
            personId = PeopleRepository.newPersonId(),
            accountId = accountId,
            name = "",
            hidden = false,
            coverFaceId = "",
            centroid = FaceLogic.encodeEmbedding(embedding),
            faceCount = 0,
            createdAtMs = now,
            updatedAtMs = now,
        )
        dao.upsertPerson(person)
        peopleById[person.personId] = person
        return person.personId
    }
}
