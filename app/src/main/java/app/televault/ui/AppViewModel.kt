package app.televault.ui

import android.app.Application
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.televault.backup.BackupPermissions
import app.televault.backup.BackupProgress
import app.televault.backup.BackupProgressState
import app.televault.backup.BackupScheduler
import app.televault.backup.MediaScanner
import app.televault.backup.MediaAccess
import app.televault.core.BackupLogic
import app.televault.core.BackupNetwork
import app.televault.core.BackupConfigSync
import app.televault.core.BackupSchedule
import app.televault.core.Phase3Logic
import app.televault.core.RestoreDestination
import app.televault.core.TransferLogic
import app.televault.core.Diagnostics
import app.televault.core.FileMeta
import app.televault.core.Hashing
import app.televault.core.MediaKind
import app.televault.core.mediaKindOf
import app.televault.core.sourceFolderNameFromDocumentId
import app.televault.core.sourceFolderNameFromParentPath
import app.televault.core.uploadFolderGroupKey
import app.televault.core.uploadFolderNameFor
import app.televault.data.AccountInfo
import app.televault.data.AccountScope
import app.televault.data.AccountStore
import app.televault.data.ApiCredentials
import app.televault.data.BackupCounts
import app.televault.data.BackupSettings
import app.televault.data.BackupSettingsStore
import app.televault.data.CredentialResolver
import app.televault.data.FileEntity
import app.televault.data.FaceEntity
import app.televault.data.FolderEntity
import app.televault.data.PersonEntity
import app.televault.data.IndexDb
import app.televault.data.SecretStore
import app.televault.face.PeopleRepository
import app.televault.media.Thumbnails
import app.televault.td.RepositoryProvider
import app.televault.td.TelegramRepository
import app.televault.td.TransferPhase
import app.televault.td.TransferState
import app.televault.vault.VaultManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Where the active Telegram API credentials came from. */
typealias ApiSource = app.televault.data.ApiSource

class AppViewModel(app: Application) : AndroidViewModel(app) {
    // Credentials of the active account slot; swapped on account switch.
    private var secretStore = SecretStore(app, AccountStore.activeSlot(app))
    private val db = IndexDb.get(app)

    // Shared with the Auto Backup worker: one TDLib client per process.
    val repository: TelegramRepository = RepositoryProvider.get(app)

    /** Phase 4 Private Vault (per-account, encrypted). */
    val vault: VaultManager = VaultManager(app, repository, viewModelScope, db)

    /** Long operations (file-manager copy/delete) outlive tab switches. */
    val operationScope: kotlinx.coroutines.CoroutineScope
        get() = viewModelScope

    // File-manager operation state lives here, not in the tab's
    // composition: switching tabs mid-copy/delete must not orphan the
    // progress dialog or its Cancel button, and a second operation
    // cannot start while one is running.
    data class FmOperationState(
        val title: String,
        val currentName: String = "",
        val doneBytes: Long = 0,
        val totalBytes: Long = 0,
        val doneCount: Int = 0,
        val totalCount: Int = 0,
    )

    private val _fmOperation = MutableStateFlow<FmOperationState?>(null)
    val fmOperation: StateFlow<FmOperationState?> = _fmOperation.asStateFlow()
    private var fmOperationJob: Job? = null

    /** Claims the single FM operation slot; false if one is running. */
    @Synchronized
    fun tryStartFmOperation(title: String, totalCount: Int): Boolean {
        if (_fmOperation.value != null) return false
        _fmOperation.value = FmOperationState(title = title, totalCount = totalCount)
        return true
    }

    @Synchronized
    fun registerFmOperationJob(job: Job) {
        fmOperationJob = job
    }

    fun updateFmOperation(state: FmOperationState) {
        if (_fmOperation.value != null) _fmOperation.value = state
    }

    @Synchronized
    fun finishFmOperation(job: Job? = null) {
        if (job != null && fmOperationJob != null && fmOperationJob !== job) return
        fmOperationJob = null
        _fmOperation.value = null
    }

    fun cancelFmOperation() {
        fmOperationJob?.cancel()
    }

    // True while Vault screens are visible: MainActivity sets
    // FLAG_SECURE so screenshots/recents thumbnails are blocked.
    private val _secureScreen = MutableStateFlow(false)
    val secureScreen: StateFlow<Boolean> = _secureScreen.asStateFlow()

    fun setSecureScreen(secure: Boolean) {
        _secureScreen.value = secure
    }

    private val embeddedCredentials: ApiCredentials? = CredentialResolver.embedded

    private fun resolveCredentials(): Pair<ApiCredentials?, ApiSource> =
        CredentialResolver.resolve(secretStore)

    private val _apiSource = MutableStateFlow(resolveCredentials().second)
    val apiSource: StateFlow<ApiSource> = _apiSource.asStateFlow()

    private val _hasCredentials = MutableStateFlow(resolveCredentials().first != null)
    val hasCredentials: StateFlow<Boolean> = _hasCredentials.asStateFlow()

    private val _setupError = MutableStateFlow<String?>(null)
    val setupError: StateFlow<String?> = _setupError.asStateFlow()

    private val _preparing = MutableStateFlow(false)
    val preparing: StateFlow<Boolean> = _preparing.asStateFlow()

    // Null until Room first emits: the UI must say "Loading…", never
    // "No videos yet", while the index is still being read after a
    // process restart (that flash looked like lost files).
    /**
     * Telegram user id whose rows the UI shows. Starts from the stored
     * account (offline index visible immediately), then follows login.
     */
    private val _accountStamp = MutableStateFlow(
        AccountScope.storedAccountId(app) ?: "default",
    )
    val accountStamp: StateFlow<String> = _accountStamp.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val folders: StateFlow<List<FolderEntity>?> = _accountStamp
        .flatMapLatest { db.dao().foldersFlowForAccount(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val files: StateFlow<List<FileEntity>?> = _accountStamp
        .flatMapLatest { db.dao().filesFlowForAccount(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val trashFiles: StateFlow<List<FileEntity>> = _accountStamp
        .flatMapLatest { db.dao().trashFlowForAccount(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // Phase 5 People: face groups for the current account. Null
    // until Room first emits (UI shows loading, not "no people").
    @OptIn(ExperimentalCoroutinesApi::class)
    val people: StateFlow<List<PersonEntity>?> = _accountStamp
        .flatMapLatest { db.dao().peopleFlowForAccount(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val faces: StateFlow<List<FaceEntity>?> = _accountStamp
        .flatMapLatest { db.dao().facesFlowForAccount(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val scannedMediaCount: StateFlow<Int> = _accountStamp
        .flatMapLatest { db.dao().scannedCountFlowForAccount(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    private val peopleRepository = PeopleRepository(db)

    fun renamePerson(personId: String, name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching<Unit> {
                peopleRepository.rename(_accountStamp.value, personId, name)
            }.onFailure { _notice.value = "Rename failed: ${it.message}" }
        }
    }

    fun setPersonHidden(personId: String, hidden: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching<Unit> {
                peopleRepository.setHidden(_accountStamp.value, personId, hidden)
            }.onFailure { _notice.value = "Could not update: ${it.message}" }
        }
    }

    fun mergePeople(sourceId: String, targetId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching<Unit> {
                peopleRepository.merge(_accountStamp.value, sourceId, targetId)
            }.onSuccess {
                _notice.value = "Groups merged."
            }.onFailure { _notice.value = "Merge failed: ${it.message}" }
        }
    }

    fun removeFaceFromPerson(face: FaceEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching<Unit> {
                peopleRepository.removeFace(_accountStamp.value, face)
            }.onSuccess {
                _notice.value = "Photo removed from this group."
            }.onFailure { _notice.value = "Remove failed: ${it.message}" }
        }
    }

    /** Backup rows for Search-by-person-name (mediaKey -> cloud file). */
    suspend fun backupItemsForSearch(): List<app.televault.data.BackupItemEntity> =
        withContext(Dispatchers.IO) {
            runCatching { db.dao().backupItemsForAccount(_accountStamp.value) }
                .getOrDefault(emptyList())
        }

    init {
        val startedAtMs = System.currentTimeMillis()
        Diagnostics.log(
            "app",
            "TeleVault started (api source=${_apiSource.value}, " +
                "cold-start account stamp=${_accountStamp.value})",
        )
        // Cold start must show the saved index at once (0.5.9):
        // if the stored stamp is missing/stale, seed it from the
        // accounts table for the active slot instead of waiting
        // for TDLib login + scan to reveal 3000 files.
        viewModelScope.launch {
            val slotId = AccountStore.activeSlot(app)
            val row = runCatching {
                db.dao().accounts().firstOrNull { it.slotId == slotId }
            }.getOrNull()
            val knownId = row?.userId?.takeIf { it.isNotBlank() }
            if (knownId != null && _accountStamp.value != knownId &&
                repository.me.value == null &&
                AccountStore.activeSlot(app) == slotId
            ) {
                Diagnostics.log(
                    "app",
                    "cold-start stamp seeded from accounts table: " +
                        "${_accountStamp.value} -> $knownId",
                )
                _accountStamp.value = knownId
            }
        }
        viewModelScope.launch {
            var loggedFirstIndex = false
            files.collect { list ->
                if (!loggedFirstIndex && list != null) {
                    loggedFirstIndex = true
                    Diagnostics.log(
                        "app",
                        "cold-start index visible: ${list.size} file(s) " +
                            "after ${System.currentTimeMillis() - startedAtMs}ms " +
                            "(stamp=${_accountStamp.value})",
                    )
                }
            }
        }
        viewModelScope.launch {
            repository.me.collect { me ->
                if (me != null && me.userId > 0) {
                    _accountStamp.value = me.userId.toString()
                }
            }
        }
        resolveCredentials().first?.let {
            repository.start(it, AccountStore.activeSlot(app))
        }
    }

    fun saveCredentials(apiIdText: String, apiHashText: String) {
        vault.lock()
        val error = ApiCredentials.validate(apiIdText, apiHashText)
        if (error != null) {
            _setupError.value = error
            return
        }
        _setupError.value = null
        val credentials = ApiCredentials.parse(apiIdText, apiHashText)
        secretStore.saveCredentials(credentials)
        secretStore.useOwnApi = true
        _apiSource.value = ApiSource.Own
        _hasCredentials.value = true
        Diagnostics.log("setup", "own api credentials saved (encrypted)")
        repository.start(credentials)
    }

    /**
     * Switching API credentials requires a fresh TDLib session (parameters are
     * fixed per database), so this wipes the local session and asks for login
     * again. Files/folders on Telegram are untouched.
     */
    fun switchToOwnApi(apiIdText: String, apiHashText: String) {
        val error = ApiCredentials.validate(apiIdText, apiHashText)
        if (error != null) {
            _setupError.value = error
            return
        }
        _setupError.value = null
        vault.lock()
        val credentials = ApiCredentials.parse(apiIdText, apiHashText)
        repository.resetEverything {
            secretStore.saveCredentials(credentials)
            secretStore.useOwnApi = true
            _apiSource.value = ApiSource.Own
            _hasCredentials.value = true
            repository.start(credentials)
        }
    }

    fun switchToEmbeddedApi() {
        val embedded = embeddedCredentials ?: return
        vault.lock()
        repository.resetEverything {
            secretStore.useOwnApi = false
            _apiSource.value = ApiSource.Embedded
            _hasCredentials.value = true
            repository.start(embedded)
        }
    }

    val hasEmbeddedApi: Boolean get() = embeddedCredentials != null

    /** After logout/close: fresh TDLib client with the resolved credentials. */
    fun restartClient() {
        resolveCredentials().first?.let { repository.start(it) }
    }

    /**
     * Wrong number / code never arrives: abandon this login attempt
     * and return to the phone-number step, keeping the saved
     * api_id/api_hash (Reset setup is the one that wipes them).
     */
    fun useDifferentNumber() {
        repository.restartLogin { restartClient() }
    }

    fun resetSetup() {
        vault.lock()
        repository.resetEverything {
            val (creds, source) = resolveCredentials()
            _apiSource.value = source
            _hasCredentials.value = creds != null
            _setupError.value = null
            if (creds != null) repository.start(creds)
        }
    }

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    // Optional Retry action attached to the current notice
    // (download failures): one message, one Retry button.
    private var noticeRetryAction: (() -> Unit)? = null
    private val _noticeHasRetry = MutableStateFlow(false)
    val noticeHasRetry: StateFlow<Boolean> = _noticeHasRetry.asStateFlow()

    fun clearNotice() {
        _notice.value = null
        noticeRetryAction = null
        _noticeHasRetry.value = false
    }

    fun retryNotice() {
        val action = noticeRetryAction
        clearNotice()
        action?.invoke()
    }

    fun showNoticeWithRetry(text: String, retry: () -> Unit) {
        noticeRetryAction = retry
        _noticeHasRetry.value = true
        _notice.value = text
    }

    fun showNotice(text: String) {
        noticeRetryAction = null
        _noticeHasRetry.value = false
        _notice.value = text
    }

    // -----------------------------------------------------------------
    // Source-folder upload routing: Upload opens the picker directly
    // and each picked file goes to the TeleVault folder named after
    // the phone folder it came from (created when missing; Photos
    // and Videos separate, "Download (Photos)" style). Several
    // source folders in one pick each get their own destination.
    // -----------------------------------------------------------------

    /** One picked file plus where it must land. */
    private class RoutedUpload(
        val folderName: String,
        /** False when the phone hid the source folder (SAF fallback). */
        val sourceKnown: Boolean,
        val prepare: suspend () -> Pair<File, FileMeta>?,
    )

    /**
     * Destination folder names Auto Backup already mapped, by
     * source-folder key. The picker shows these so its destination
     * preview matches where files will really land (including a
     * disambiguated "Camera (Photos) (2)" for an SD card).
     */
    suspend fun backupFolderNameByKey(): Map<String, String> =
        withContext(Dispatchers.IO) {
            runCatching {
                db.dao().backupFoldersForAccount(
                    repository.accountStamp(),
                ).associate { it.folderKey to it.folderName }
            }.getOrDefault(emptyMap())
        }

    /**
     * Photos/videos picked in the gallery picker. The destination is
     * the Auto Backup folder for that phone folder when a mapping
     * already exists (so an SD-card "Camera" that Auto Backup put in
     * "Camera (Photos) (2)" still lands there, not in the internal
     * Camera folder); otherwise the plain source-folder name rule.
     */
    private suspend fun routedFromMedia(
        items: List<app.televault.backup.ScannedMedia>,
    ): List<RoutedUpload> {
        if (items.isEmpty()) return emptyList()
        val mappings = backupFolderNameByKey()
        return items.map { item ->
            RoutedUpload(
                folderName = mappings[item.folderKey]
                    ?.takeIf { it.isNotBlank() }
                    ?: uploadFolderNameFor(item.bucketName, item.kind),
                sourceKnown = item.bucketName.isNotBlank(),
            ) {
                withContext(Dispatchers.IO) { prepareFile(item.uri) }
            }
        }
    }

    /**
     * Files picked by browsing the phone (in-app file picker / file
     * manager): the parent folder of each file is its source folder.
     */
    private fun routedFromLocal(files: List<File>): List<RoutedUpload> =
        files.map { file ->
            val source = sourceFolderNameFromParentPath(
                file.parentFile?.absolutePath,
            )
            RoutedUpload(
                folderName = uploadFolderNameFor(
                    source,
                    mediaKindOf("", file.name),
                ),
                sourceKnown = source != null,
            ) {
                withContext(Dispatchers.IO) {
                    prepareLocalFile(file, "")
                }
            }
        }

    /**
     * Files picked through the system (SAF) picker. The source
     * folder is read from the document id / MediaStore bucket when
     * the provider reveals it; when it does not, the file goes to
     * the "Uploaded …" fallback and the notice says so plainly.
     */
    private suspend fun routedFromSystem(
        uris: List<Uri>,
    ): List<RoutedUpload> = withContext(Dispatchers.IO) {
        uris.map { uri ->
            val (source, kind) = safSourceAndKind(uri)
            RoutedUpload(
                folderName = uploadFolderNameFor(source, kind),
                sourceKnown = source != null,
            ) {
                withContext(Dispatchers.IO) { prepareFile(uri) }
            }
        }
    }

    fun onMediaPickedForUpload(
        items: List<app.televault.backup.ScannedMedia>,
    ) = onMixedPickedForUpload(media = items)

    fun onLocalFilesPickedForUpload(files: List<File>) =
        onMixedPickedForUpload(localFiles = files)

    fun onSystemFilesPickedForUpload(uris: List<Uri>) =
        onMixedPickedForUpload(systemUris = uris)

    /**
     * One Upload pick can mix photos/videos marked in the gallery
     * picker with files ticked in the file browser (or chosen in
     * the system picker): everything routes together, grouped by
     * source folder, in a single batch — never two batches where
     * the second is refused because the first is uploading.
     */
    fun onMixedPickedForUpload(
        media: List<app.televault.backup.ScannedMedia> = emptyList(),
        localFiles: List<File> = emptyList(),
        systemUris: List<Uri> = emptyList(),
    ) {
        if (media.isEmpty() && localFiles.isEmpty() &&
            systemUris.isEmpty()
        ) {
            return
        }
        if (!beginRoutedUpload()) return
        viewModelScope.launch {
            try {
                uploadRouted(
                    routedFromMedia(media) +
                        routedFromLocal(localFiles) +
                        routedFromSystem(systemUris),
                )
            } finally {
                _preparing.value = false
            }
        }
    }

    /** Shared gate for routed uploads; sets preparing on success. */
    private fun beginRoutedUpload(): Boolean {
        if (_preparing.value) {
            _notice.value =
                "Another upload is being prepared. Wait for it, " +
                    "then pick the files again."
            return false
        }
        if (BackupProgress.state.value.running ||
            repository.isTransferBusy()
        ) {
            _notice.value =
                "Another upload is running (Auto Backup or manual). " +
                    "Wait for it, or pause/cancel it, then pick again."
            return false
        }
        _preparing.value = true
        return true
    }

    /**
     * Groups by destination folder and uploads group by group, in
     * pick order. ensureFolder is mutex-guarded in the repository,
     * and groups run one after another here, so two groups (or a
     * New-folder tap at the same moment) can never create duplicate
     * channels with the same name. The account is captured up front
     * and re-checked before every create/enqueue: a switch mid-pick
     * stops the rest instead of uploading into the wrong account.
     */
    private suspend fun uploadRouted(inputs: List<RoutedUpload>) {
        val slotAtStart = repository.activeSlot.value
        val stampAtStart = repository.accountStamp()
        fun accountUnchanged() =
            repository.activeSlot.value == slotAtStart &&
                repository.accountStamp() == stampAtStart

        val groups = LinkedHashMap<String, MutableList<RoutedUpload>>()
        for (input in inputs) {
            groups.getOrPut(uploadFolderGroupKey(input.folderName)) {
                mutableListOf()
            } += input
        }

        var queued = 0
        var duplicates = 0
        var unreadable = 0
        var unknownSource = 0
        val queuedByFolder = ArrayList<Pair<String, Int>>()
        val failedFolders = ArrayList<String>()
        var stoppedForAccountSwitch = false

        for ((_, group) in groups) {
            val folderName = group.first().folderName
            if (!accountUnchanged()) {
                stoppedForAccountSwitch = true
                break
            }
            val folder = runCatching {
                repository.ensureFolder(folderName)
            }.getOrElse { e ->
                Diagnostics.log(
                    "upload",
                    "ensureFolder '$folderName' failed: ${e.message}",
                )
                failedFolders += folderName
                null
            } ?: continue
            if (!accountUnchanged()) {
                stoppedForAccountSwitch = true
                break
            }
            val prepared = ArrayList<Pair<File, FileMeta>>()
            val unknownPaths = HashSet<String>()
            for (input in group) {
                val item = input.prepare()
                if (item == null) {
                    unreadable++
                } else {
                    prepared += item
                    if (!input.sourceKnown) {
                        unknownPaths += item.first.absolutePath
                    }
                }
            }
            if (prepared.isEmpty()) continue
            val (fresh, groupDuplicates) = withContext(Dispatchers.IO) {
                dedupForFolder(prepared, folder.chatId)
            }
            duplicates += groupDuplicates
            if (fresh.isEmpty()) continue
            if (!accountUnchanged()) {
                // Never enqueue a chat id from the previous account
                // under the new one; drop the temp copies.
                withContext(Dispatchers.IO) {
                    fresh.forEach { it.first.delete() }
                }
                stoppedForAccountSwitch = true
                break
            }
            repository.enqueueUploads(fresh, folder.chatId)
            queued += fresh.size
            // Only files that actually queued count for the
            // fallback notice; a skipped duplicate did not "go"
            // to the Uploaded folder.
            unknownSource += fresh.count {
                it.first.absolutePath in unknownPaths
            }
            queuedByFolder += folder.name to fresh.size
            Diagnostics.log(
                "upload",
                "routed ${fresh.size} file(s) into '${folder.name}'",
            )
        }

        _notice.value = buildString {
            when {
                queued > 0 -> {
                    append("Uploading $queued file(s) into ")
                    append(
                        queuedByFolder.joinToString(", ") {
                            "'${it.first}' (${it.second})"
                        },
                    )
                    append(".")
                }
                stoppedForAccountSwitch -> append(
                    "Account switched while preparing — nothing " +
                        "else was uploaded. Pick the files again.",
                )
                failedFolders.isNotEmpty() -> append(
                    "Could not create/open the TeleVault folder(s) " +
                        failedFolders.joinToString(", ") { "'$it'" } +
                        ". Check you are logged in, then try again.",
                )
                duplicates > 0 -> append(
                    "Already in TeleVault — nothing to upload.",
                )
                else -> append("Could not read the picked file(s).")
            }
            if (queued > 0 && duplicates > 0) {
                append(
                    " $duplicates already in their folder (skipped).",
                )
            }
            if (unreadable > 0 && queued > 0) {
                append(" $unreadable could not be read.")
            }
            if (failedFolders.isNotEmpty() && queued > 0) {
                append(
                    " Folder(s) " +
                        failedFolders.joinToString(", ") { "'$it'" } +
                        " could not be created/opened; those files " +
                        "were not uploaded.",
                )
            }
            if (stoppedForAccountSwitch && queued > 0) {
                append(
                    " Account switched mid-upload, so the rest " +
                        "was stopped — pick those files again.",
                )
            }
            if (unknownSource > 0 && queued > 0) {
                append(
                    " For $unknownSource file(s) the phone did not " +
                        "tell TeleVault the source folder, so they " +
                        "went to the 'Uploaded' folder.",
                )
            }
        }
    }

    /**
     * Source folder + kind for a SAF uri. IO only. The document id
     * is tried first (external-storage provider), then a MediaStore
     * bucket lookup on the uri itself; both may legitimately fail,
     * in which case the source is null and the caller falls back.
     */
    private fun safSourceAndKind(uri: Uri): Pair<String?, MediaKind> {
        val context = getApplication<Application>()
        var displayName = ""
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(
                        OpenableColumns.DISPLAY_NAME,
                    )
                    if (idx >= 0) {
                        displayName = cursor.getString(idx) ?: ""
                    }
                }
            }
        }
        val mime = runCatching {
            context.contentResolver.getType(uri)
        }.getOrNull() ?: ""
        val kind = mediaKindOf(mime, displayName)

        val documentId = runCatching {
            if (DocumentsContract.isDocumentUri(context, uri)) {
                DocumentsContract.getDocumentId(uri)
            } else {
                null
            }
        }.getOrNull()
        sourceFolderNameFromDocumentId(documentId)?.let {
            return it to kind
        }
        // MediaStore-style uri (or a provider that answers bucket
        // columns): bucket name, else last relative-path segment.
        val bucket = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf("bucket_display_name", "relative_path"),
                null, null, null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) {
                    null
                } else {
                    val bucketIdx = cursor.getColumnIndex(
                        "bucket_display_name",
                    )
                    val pathIdx = cursor.getColumnIndex("relative_path")
                    val bucketName = if (bucketIdx >= 0) {
                        cursor.getString(bucketIdx)
                    } else {
                        null
                    }
                    val relativePath = if (pathIdx >= 0) {
                        cursor.getString(pathIdx)
                    } else {
                        null
                    }
                    if (bucketName.isNullOrBlank() &&
                        relativePath.isNullOrBlank()
                    ) {
                        null
                    } else {
                        BackupLogic.bucketNameFrom(
                            bucketName, relativePath,
                        )
                    }
                }
            }
        }.getOrNull()
        return bucket?.takeIf { it.isNotBlank() } to kind
    }

    /**
     * Dedup for a manual upload into [folderChatId]. A file whose
     * content already lives in ANOTHER folder is copied/resent into
     * this folder (re-uploaded from the prepared temp file) instead of
     * being skipped; only a same-folder duplicate (or a repeat inside
     * this batch) is skipped. Skipped temp files are deleted here.
     * Runs on IO.
     */
    private suspend fun dedupForFolder(
        prepared: List<Pair<File, FileMeta>>,
        folderChatId: Long,
    ): Pair<List<Pair<File, FileMeta>>, Int> {
        val seenHashes = HashSet<String>()
        val freshList = ArrayList<Pair<File, FileMeta>>()
        var duplicateCount = 0
        for ((file, meta) in prepared) {
            Diagnostics.log(
                "upload",
                "picked '${meta.name}' size=${meta.sizeBytes} " +
                    "sha256=${meta.sha256.take(16)}…",
            )
            if (!seenHashes.add(meta.sha256)) {
                // Repeat inside this batch, same destination folder.
                duplicateCount++
                file.delete()
                continue
            }
            val existing = runCatching {
                db.dao().fileByHashForAccount(
                    repository.accountStamp(), meta.sha256,
                )
            }.getOrNull()
            if (existing != null && existing.chatId == folderChatId &&
                existing.trashedAtMs == 0L
            ) {
                duplicateCount++
                file.delete()
            } else {
                if (existing != null && existing.chatId != folderChatId) {
                    Diagnostics.log(
                        "upload",
                        "'${meta.name}' already in another folder; " +
                            "copying into this folder instead of skipping",
                    )
                }
                freshList += file to meta
            }
        }
        return freshList to duplicateCount
    }

    private fun prepareFile(uri: Uri, relativePath: String = ""): Pair<File, FileMeta>? {
        val context = getApplication<Application>()
        val resolver = context.contentResolver
        var dest: File? = null
        return try {
            var name = "file"
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) cursor.getString(nameIdx)?.let { name = it }
                }
            }
            // Display names are untrusted: strip any path segments so
            // the stored name can never escape a folder later.
            name = FmSafety.sanitizeFileName(name)
            val mime = resolver.getType(uri) ?: "application/octet-stream"
            val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)
                .ifBlank { "file" }
            val dir = File(context.cacheDir, "uploads").apply { mkdirs() }
            // Unique per file: same-millisecond picks with the same
            // name must not overwrite each other's temp copy.
            val target = File(dir, "${UUID.randomUUID()}-$safeName")
            dest = target
            val input = resolver.openInputStream(uri) ?: run {
                target.delete()
                return null
            }
            input.use { ins ->
                target.outputStream().use { out -> ins.copyTo(out, 256 * 1024) }
            }
            val hash = Hashing.sha256Hex(target)
            val meta = FileMeta(
                name = name,
                sizeBytes = target.length(),
                sha256 = hash,
                epochSeconds = System.currentTimeMillis() / 1000,
                mimeType = mime,
                relativePath = sanitizeRelativePath(relativePath),
            )
            target to meta
        } catch (e: Exception) {
            Diagnostics.log("upload", "could not prepare picked file: ${e.message}")
            dest?.delete()
            null
        }
    }

    /** Subfolder path for captions: plain segments only, no "..". */
    private fun sanitizeRelativePath(path: String): String =
        path.replace('\\', '/').split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .map { FmSafety.sanitizeFileName(it) }
            .joinToString("/")
            .take(300)

    /** Copies a local file (folder upload via All files access) + hashes. */
    private fun prepareLocalFile(source: File, relativePath: String): Pair<File, FileMeta>? {
        if (!source.isFile || !source.canRead()) return null
        val context = getApplication<Application>()
        val name = source.name.ifBlank { "file" }
        val extension = name.substringAfterLast('.', "").lowercase()
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)
            .ifBlank { "file" }
        val dir = File(context.cacheDir, "uploads").apply { mkdirs() }
        val dest = File(dir, "${UUID.randomUUID()}-$safeName")
        return try {
            source.inputStream().use { ins ->
                dest.outputStream().use { out -> ins.copyTo(out, 256 * 1024) }
            }
            val hash = Hashing.sha256Hex(dest)
            dest to FileMeta(
                name = name,
                sizeBytes = dest.length(),
                sha256 = hash,
                epochSeconds = (source.lastModified() / 1000)
                    .takeIf { it > 0 } ?: System.currentTimeMillis() / 1000,
                mimeType = mime,
                relativePath = sanitizeRelativePath(relativePath),
            )
        } catch (e: Exception) {
            Diagnostics.log("folder-upload", "could not read '$name': ${e.message}")
            dest.delete()
            null
        }
    }

    /**
     * Uploads a whole folder by direct path (All files access), including
     * subfolders, into a TeleVault folder of the same name. This is the
     * primary folder-upload path; the SAF picker remains as fallback.
     */
    fun onFolderPathPicked(root: File) = onFoldersPathPicked(listOf(root))

    /**
     * Uploads several folders one after another (file-manager
     * multi-select): every selected folder is queued, none is
     * silently dropped because the previous one is still preparing.
     */
    fun onFoldersPathPicked(roots: List<File>) {
        if (roots.isEmpty()) return
        if (_preparing.value) {
            _notice.value =
                "Another upload is being prepared. Wait for it, then " +
                    "pick the folder(s) again."
            return
        }
        if (BackupProgress.state.value.running || repository.isTransferBusy()) {
            _notice.value =
                "Another upload is running (Auto Backup or manual). " +
                    "Wait for it, or pause/cancel it in Settings, then pick the folder again."
            return
        }
        _preparing.value = true
        viewModelScope.launch {
            try {
                for (root in roots) {
                    uploadOneFolderPath(root)
                }
            } finally {
                _preparing.value = false
            }
        }
    }

    /**
     * Iterative folder walk for upload: never follows a symlinked
     * directory, visits each canonical directory once (symlink cycles
     * cannot loop), skips hidden subfolders, depth-capped. IO only.
     */
    private fun walkFolderForUpload(root: File): List<Pair<File, String>> {
        val out = ArrayList<Pair<File, String>>()
        val visited = HashSet<String>()
        val stack = ArrayDeque<Pair<File, Int>>()
        stack.addLast(root to 0)
        var guard = 0
        while (stack.isNotEmpty() && guard++ < 500_000) {
            val (dir, depth) = stack.removeLast()
            if (depth > 64) continue
            if (!visited.add(FmSafety.canonical(dir).path)) continue
            val children = runCatching { dir.listFiles() }.getOrNull()
                ?: continue
            for (child in children) {
                when {
                    FmSafety.isSymlink(child) -> {
                        // Linked files upload their target's content
                        // once; linked folders are never entered.
                        if (child.isFile) {
                            val rel = child.parentFile
                                ?.relativeToOrNull(root)?.path
                                ?.replace(File.separatorChar, '/') ?: ""
                            out += child to rel
                        }
                    }
                    child.isDirectory -> {
                        if (!child.name.startsWith(".")) {
                            stack.addLast(child to depth + 1)
                        }
                    }
                    child.isFile -> {
                        val rel = child.parentFile
                            ?.relativeToOrNull(root)?.path
                            ?.replace(File.separatorChar, '/') ?: ""
                        out += child to rel
                    }
                }
            }
        }
        return out
    }

    private suspend fun uploadOneFolderPath(root: File) {
        val context = getApplication<Application>()
        val files = withContext(Dispatchers.IO) { walkFolderForUpload(root) }
        val totalBytes = withContext(Dispatchers.IO) {
            files.sumOf { it.first.length() }
        }
        if (files.isEmpty()) {
            _notice.value = "'${root.name}' has no files to upload."
            return
        }
        if (totalBytes > context.cacheDir.usableSpace - 100_000_000L) {
            _notice.value =
                "Folder '${root.name}' is too large to prepare on this phone " +
                    "(${app.televault.core.formatBytes(totalBytes)}; " +
                    "not enough free space for the temporary copies). " +
                    "Upload it in smaller parts."
            return
        }
        val folderName = root.name.trim().take(80).ifBlank { "Uploaded folder" }
        val folder = runCatching { repository.ensureFolder(folderName) }
            .getOrElse {
                Diagnostics.log("folder-upload", "ensureFolder failed: ${it.message}")
                _notice.value = "Could not create/open the TeleVault folder. " +
                    "Check you are logged in, then try again."
                return
            }
        val prepared = ArrayList<Pair<File, FileMeta>>()
        var unreadable = 0
        for ((source, relativePath) in files) {
            val item = withContext(Dispatchers.IO) {
                prepareLocalFile(source, relativePath)
            }
            if (item == null) unreadable++ else prepared += item
        }
        val (fresh, duplicates) = withContext(Dispatchers.IO) {
            dedupForFolder(prepared, folder.chatId)
        }
        if (fresh.isNotEmpty()) {
            repository.enqueueUploads(fresh, folder.chatId)
        }
        _notice.value = buildString {
            append(
                "${fresh.size} file(s) from '${root.name}' queued " +
                    "into folder '${folder.name}'.",
            )
            if (duplicates > 0) {
                append(" $duplicates already in that folder (skipped).")
            }
            if (unreadable > 0) {
                append(" $unreadable could not be read.")
            }
        }
    }

    /**
     * Uploads a whole picked folder (SAF tree, subfolders included) into
     * a TeleVault folder of the same name (created or reused). Same
     * dedup/split/pause rules as manual upload; subfolder path rides in
     * caption metadata (rp=) and shows in Details.
     */
    fun onFolderPicked(treeUri: Uri) {
        if (_preparing.value) return
        if (BackupProgress.state.value.running || repository.isTransferBusy()) {
            _notice.value =
                "Another upload is running (Auto Backup or manual). " +
                    "Wait for it, or pause/cancel it in Settings, then pick the folder again."
            return
        }
        _preparing.value = true
        viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                // Keep access if the upload is interrupted and retried.
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        treeUri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                val picked = withContext(Dispatchers.IO) {
                    FolderPicker.walk(context, treeUri)
                }
                if (picked == null || picked.files.isEmpty()) {
                    _notice.value = "That folder has no files to upload."
                    return@launch
                }
                val totalBytes = picked.files.sumOf { it.sizeBytes }
                if (totalBytes > 0 &&
                    totalBytes > context.cacheDir.usableSpace - 100_000_000L
                ) {
                    _notice.value =
                        "Folder is too large to prepare on this phone " +
                            "(${app.televault.core.formatBytes(totalBytes)}; " +
                            "not enough free space for the temporary copies). " +
                            "Upload it in smaller parts."
                    return@launch
                }
                val folder = runCatching {
                    repository.ensureFolder(picked.name.trim().take(80).ifBlank { "Uploaded folder" })
                }.getOrElse {
                    Diagnostics.log("folder-upload", "ensureFolder failed: ${it.message}")
                    _notice.value = "Could not create/open the TeleVault folder. " +
                        "Check you are logged in, then try again."
                    return@launch
                }
                val preparedAll = ArrayList<Pair<File, FileMeta>>()
                var unreadable = 0
                for (pickedFile in picked.files) {
                    val prepared = withContext(Dispatchers.IO) {
                        prepareFile(pickedFile.uri, pickedFile.relativePath)
                    }
                    if (prepared == null) unreadable++ else preparedAll += prepared
                }
                val (fresh, duplicates) = withContext(Dispatchers.IO) {
                    dedupForFolder(preparedAll, folder.chatId)
                }
                if (fresh.isNotEmpty()) {
                    repository.enqueueUploads(fresh, folder.chatId)
                }
                _notice.value = buildString {
                    append(
                        "${fresh.size} file(s) from '${picked.name}' queued " +
                            "into folder '${folder.name}'.",
                    )
                    if (duplicates > 0) {
                        append(" $duplicates already in that folder (skipped).")
                    }
                    if (unreadable > 0) {
                        append(" $unreadable could not be read.")
                    }
                }
            } finally {
                _preparing.value = false
            }
        }
    }

    /** Gallery delete goes to Trash (30 days), not permanent. */
    fun deleteFiles(entities: List<FileEntity>) = trashFiles(entities)

    fun trashFiles(entities: List<FileEntity>) {
        if (entities.isEmpty()) return
        viewModelScope.launch {
            runCatching { repository.trashFiles(entities) }
                .onSuccess {
                    _notice.value =
                        "${entities.size} file(s) moved to Trash (kept 30 days)."
                }
                .onFailure {
                    Diagnostics.log("trash", "trash failed: ${it.message}")
                    _notice.value = "Could not move to Trash: ${it.message}"
                }
        }
    }

    fun restoreFromTrash(entities: List<FileEntity>) {
        if (entities.isEmpty()) return
        viewModelScope.launch {
            runCatching { repository.restoreFromTrash(entities) }
                .onSuccess { _notice.value = "${entities.size} file(s) restored." }
                .onFailure { _notice.value = "Restore failed: ${it.message}" }
        }
    }

    fun deletePermanently(entities: List<FileEntity>) {
        if (entities.isEmpty()) return
        viewModelScope.launch {
            runCatching { repository.deleteFiles(entities) }
                .onSuccess { count ->
                    _notice.value = "$count file(s) deleted permanently."
                }
                .onFailure {
                    Diagnostics.log("trash", "permanent delete failed: ${it.message}")
                    _notice.value = "Delete failed: ${it.message}"
                }
        }
    }

    fun emptyTrash() {
        val current = trashFiles.value
        if (current.isEmpty()) return
        deletePermanently(current)
    }

    fun renameFile(entity: FileEntity, newName: String) {
        viewModelScope.launch {
            runCatching { repository.renameFile(entity, newName) }
                .onSuccess { _notice.value = "Renamed to '${newName.trim()}'." }
                .onFailure {
                    Diagnostics.log("gallery", "rename failed: ${it.message}")
                    _notice.value = "Rename failed: ${it.message}"
                }
        }
    }

    /**
     * Downloads (if needed) and returns local path. Also fills video
     * duration and generates the local thumbnail — this is how older
     * uploads (no server thumbnail) get one: after a single download it
     * is cached by hash and backfilled to Telegram best-effort.
     */
    suspend fun ensureDownloaded(entity: FileEntity): String? {
        val path = repository.downloadToLocal(
            entity, thumbnail = false, reason = "Opening file",
        ) ?: return null
        val context = getApplication<Application>()
        if (entity.durationSeconds == 0 && entity.mimeType.startsWith("video/")) {
            val seconds = withContext(Dispatchers.IO) {
                Thumbnails.durationSeconds(File(path))
            }
            if (seconds > 0) {
                db.dao().setDuration(entity.accountId, entity.chatId, entity.messageId, seconds)
            }
        }
        if (Thumbnails.existing(context, entity.sha256) == null) {
            val generated = withContext(Dispatchers.IO) {
                Thumbnails.generate(
                    context, File(path), entity.sha256, entity.mimeType, entity.name,
                )
            }
            if (generated != null) {
                db.dao().setThumbPath(
                    entity.accountId, entity.chatId, entity.messageId, generated.file.absolutePath,
                )
                if (entity.thumbTdFileId == 0) {
                    repository.backfillThumbnail(entity, generated.file)
                }
            }
        }
        return path
    }

    // Files whose phone-original lookup already failed this process:
    // grid cells recompose often and must not rescan MediaStore each time.
    private val thumbnailLookupMissed =
        java.util.Collections.synchronizedSet(HashSet<String>())

    // Server-thumbnail downloads that already failed this process.
    // Without this, every grid recompose retried the download and
    // TDLib logged "Need to redownload file ... Can't find real
    // file path" over and over for stale thumbnail file ids.
    private val thumbnailDownloadMissed =
        java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * Thumbnail for a gallery cell, cheapest source first:
     * local cache -> Telegram server thumbnail -> phone original
     * (matched by name+size, generated locally, backfilled to
     * Telegram) -> downloaded copy. Older uploads have no server
     * thumbnail; when the original is still on the phone this fills
     * it in with no download at all. All disk work runs on IO —
     * gallery cells call this from composition.
     */
    suspend fun ensureThumbnail(entity: FileEntity): String? =
        withContext(Dispatchers.IO) { ensureThumbnailOnIo(entity) }

    private suspend fun ensureThumbnailOnIo(entity: FileEntity): String? {
        entity.thumbPath?.let { if (File(it).exists()) return it }
        val context = getApplication<Application>()
        // Local hash-named cache: survives rescan/index loss, no download.
        Thumbnails.existing(context, entity.sha256)?.let {
            db.dao().setThumbPath(entity.accountId, entity.chatId, entity.messageId, it.absolutePath)
            return it.absolutePath
        }
        // Server thumbnail (attached at upload since 0.2.1).
        val thumbKey = entity.sha256.ifBlank {
            "${entity.chatId}:${entity.messageId}"
        }
        if (entity.thumbTdFileId != 0 &&
            thumbKey !in thumbnailDownloadMissed
        ) {
            val downloaded =
                repository.downloadToLocal(entity, thumbnail = true)
            if (downloaded == null) {
                thumbnailDownloadMissed += thumbKey
            } else {
                // Copy into the hash-named cache: TDLib's own file
                // cache gets purged, and then every grid visit
                // redownloaded the same thumbnail again.
                if (entity.sha256.isNotBlank()) {
                    runCatching {
                        val cached =
                            Thumbnails.thumbnailFile(context, entity.sha256)
                        if (cached.absolutePath != downloaded) {
                            File(downloaded).copyTo(cached, overwrite = true)
                        }
                        db.dao().setThumbPath(
                            entity.accountId, entity.chatId,
                            entity.messageId, cached.absolutePath,
                        )
                        return cached.absolutePath
                    }
                }
                return downloaded
            }
        }
        // Original already downloaded to this phone.
        entity.localPath?.takeIf { File(it).exists() }?.let { local ->
            val generated = Thumbnails.generate(
                context, File(local), entity.sha256, entity.mimeType, entity.name,
            )
            if (generated != null) {
                db.dao().setThumbPath(
                    entity.accountId, entity.chatId, entity.messageId, generated.file.absolutePath,
                )
                fillDuration(entity, Thumbnails.durationSeconds(File(local)))
                return generated.file.absolutePath
            }
            // Photos can use the downloaded original as their own thumbnail.
            if (entity.mimeType.startsWith("image/")) return local
        }
        // Phone original still in the gallery (older upload, never
        // downloaded): match by name+size, generate + backfill.
        val kind = app.televault.core.mediaKindOf(entity.mimeType, entity.name)
        val lookupKey = entity.sha256.ifBlank { "${entity.chatId}:${entity.messageId}" }
        if (kind != app.televault.core.MediaKind.File &&
            lookupKey !in thumbnailLookupMissed
        ) {
            val originalUri = MediaScanner.findOriginal(
                context, entity.name, entity.sizeBytes, kind,
            )
            if (originalUri == null) {
                thumbnailLookupMissed += lookupKey
            } else {
                val generated = Thumbnails.generateFromUri(
                    context, originalUri, entity.sha256, entity.mimeType, entity.name,
                )
                if (generated != null) {
                    db.dao().setThumbPath(
                        entity.accountId, entity.chatId, entity.messageId, generated.file.absolutePath,
                    )
                    if (kind == app.televault.core.MediaKind.Video) {
                        fillDuration(
                            entity,
                            Thumbnails.durationSeconds(context, originalUri),
                        )
                    }
                    if (entity.thumbTdFileId == 0) {
                        // Best-effort: future rescans/new phones get it
                        // from Telegram. Never blocks the grid.
                        viewModelScope.launch {
                            runCatching {
                                repository.backfillThumbnail(entity, generated.file)
                            }
                        }
                    }
                    return generated.file.absolutePath
                }
                thumbnailLookupMissed += lookupKey
            }
        }
        // Nothing local: thumbnail appears after the first download
        // (ensureDownloaded generates + backfills it). Downloading
        // whole videos just for grid thumbnails would burn data.
        return null
    }

    private suspend fun fillDuration(entity: FileEntity, seconds: Int) {
        if (entity.durationSeconds == 0 &&
            entity.mimeType.startsWith("video/") && seconds > 0
        ) {
            db.dao().setDuration(entity.accountId, entity.chatId, entity.messageId, seconds)
        }
    }

    // ---- Gallery-style media picker (Upload) ----

    /** Phone photos/videos for the picker; null while loading. */
    private val _phoneMedia =
        MutableStateFlow<List<app.televault.backup.ScannedMedia>?>(null)
    val phoneMedia: StateFlow<List<app.televault.backup.ScannedMedia>?> =
        _phoneMedia.asStateFlow()

    fun loadPhoneMedia() {
        val context = getApplication<Application>()
        if (BackupPermissions.mediaAccess(context) == MediaAccess.None) {
            _phoneMedia.value = emptyList()
            return
        }
        _phoneMedia.value = null
        viewModelScope.launch {
            _phoneMedia.value = withContext(Dispatchers.IO) {
                runCatching {
                    MediaScanner.scan(context, includeSmallPhotos = true)
                        .sortedByDescending {
                            maxOf(it.dateTakenMs, it.dateModifiedSeconds * 1000)
                        }
                }.getOrElse {
                    Diagnostics.log("picker", "phone media scan failed: ${it.message}")
                    emptyList()
                }
            }
        }
    }

    /** Hides a finished transfer card (auto-dismiss / close button). */
    fun dismissTransfer() = repository.dismissTransfer()

    // ---- Auto Backup (Phase 2) ----

    // Per-account Auto Backup (1.0.11): the settings store follows
    // the ACTIVE account. Switching account rebinds it, so the
    // screen always shows (and edits) the account you are in —
    // never another account's config or counts.
    private var backupSettingsStore = BackupSettingsStore.get(app)
    private val _backupSettings =
        MutableStateFlow(backupSettingsStore.settings.value)
    val backupSettings: StateFlow<BackupSettings> = _backupSettings.asStateFlow()
    private var backupSettingsJob: Job? = null

    private fun rebindBackupSettingsStore() {
        val slotId = AccountStore.activeSlot(getApplication())
        backupSettingsStore =
            BackupSettingsStore.get(getApplication(), slotId)
        backupSettingsJob?.cancel()
        backupSettingsJob = viewModelScope.launch {
            backupSettingsStore.settings.collect { _backupSettings.value = it }
        }
        backupSettingsStore.refresh()
    }

    init {
        rebindBackupSettingsStore()
        viewModelScope.launch {
            repository.activeSlot.collect { slotId ->
                if (slotId != backupSettingsStore.slotId) {
                    _duplicateCount.value = null
                    rebindBackupSettingsStore()
                    refreshSourceFolders()
                }
            }
        }
        viewModelScope.launch {
            repository.duplicateAccountWarning.collect { warning ->
                if (warning != null) _notice.value = warning
            }
        }
    }
    val backupProgress: StateFlow<BackupProgressState> = BackupProgress.state
    @OptIn(ExperimentalCoroutinesApi::class)
    val backupCounts: StateFlow<BackupCounts> = combine(
        db.dao().accountsFlow(), repository.activeSlot, _accountStamp,
    ) { accounts, activeSlot, stamp ->
        // Counts belong to the account on screen. A new account
        // shows its own zero, never the previous account's totals.
        accounts.firstOrNull { it.slotId == activeSlot }?.userId
            ?.takeIf { it.isNotBlank() }
            ?: if (activeSlot == AccountStore.MAIN_SLOT) {
                stamp
            } else {
                "pending:$activeSlot"
            }
    }.flatMapLatest { db.dao().backupCountsFlowForAccount(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, BackupCounts())

    fun refreshBackupSettings() {
        rebindBackupSettingsStore()
    }

    // Source folders for the Settings picker (junk folders never listed).
    private val _sourceFolders =
        MutableStateFlow<List<BackupLogic.SourceFolderSummary>>(emptyList())
    val sourceFolders: StateFlow<List<BackupLogic.SourceFolderSummary>> =
        _sourceFolders.asStateFlow()
    private val _sourceFoldersLoading = MutableStateFlow(false)
    val sourceFoldersLoading: StateFlow<Boolean> = _sourceFoldersLoading.asStateFlow()

    fun refreshSourceFolders() {
        if (_sourceFoldersLoading.value) return
        val context = getApplication<Application>()
        if (BackupPermissions.mediaAccess(context) == MediaAccess.None) {
            _sourceFolders.value = emptyList()
            return
        }
        _sourceFoldersLoading.value = true
        viewModelScope.launch {
            try {
                val includeSmall = backupSettingsStore.refresh().includeSmallPhotos
                _sourceFolders.value = withContext(Dispatchers.IO) {
                    MediaScanner.scanSourceFolders(context, includeSmall)
                }
                // Folder selection restored from the Registry
                // before permission existed: apply it now, keeping
                // the restored timestamp (not a new local change).
                val pending =
                    backupSettingsStore.refresh().pendingSelectedFolderNames
                if (pending != null && _sourceFolders.value.isNotEmpty()) {
                    val (known, excluded) =
                        BackupConfigSync
                            .selectionForPhone(pending, _sourceFolders.value)
                    val applied = backupSettingsStore.update {
                        it.copy(
                            knownSourceFolders = known,
                            excludedSourceFolders = excluded,
                            pendingSelectedFolderNames = null,
                        )
                    }
                    if (applied.enabled) {
                        BackupScheduler.apply(
                            context, backupSettingsStore.slotId, applied,
                            resetTimer = false,
                        )
                        BackupScheduler.checkDue(
                            context, backupSettingsStore.slotId,
                            source = "config-restore-folders",
                        )
                    }
                }
                if (backupSettingsStore.refresh().knownSourceFolders == null) {
                    val listed = _sourceFolders.value.map { it.folderKey }.toSet()
                    backupSettingsStore.update {
                        it.copy(
                            knownSourceFolders = listed,
                            // Fresh account: nothing ticked until
                            // the user ticks it, so enabling backup
                            // never uploads the whole phone into a
                            // new account unasked. An account that
                            // already ran keeps its selection.
                            excludedSourceFolders = if (
                                it.lastRunFinishedMs == 0L &&
                                !it.enabled &&
                                it.excludedSourceFolders.isEmpty()
                            ) {
                                listed
                            } else {
                                it.excludedSourceFolders
                            },
                        )
                    }
                }
            } catch (e: Exception) {
                Diagnostics.log("backup", "source folder scan failed: ${e.message}")
            } finally {
                _sourceFoldersLoading.value = false
            }
        }
    }

    private var configSyncJob: Job? = null

    /**
     * A user config change: stamp it (Registry sync last-writer
     * wins) and push this account's config to its Registry,
     * debounced so ticking many folders sends one message edit.
     */
    private fun onBackupConfigChanged() {
        backupSettingsStore.update {
            it.copy(
                configUpdatedAtMs = System.currentTimeMillis(),
                // The user just acted: an earlier empty/failed
                // attempt's gap and stale outcome ("No folders
                // ticked") must not block or outlive the fix.
                lastAttemptMs = 0,
                lastAttemptOutcome = "",
            )
        }
        val slotId = backupSettingsStore.slotId
        configSyncJob?.cancel()
        configSyncJob = viewModelScope.launch {
            delay(3_000)
            if (repository.activeSlot.value == slotId) {
                runCatching { repository.saveBackupConfigToRegistry() }
                    .onFailure {
                        Diagnostics.log(
                            "backup",
                            "config save to Registry failed: ${it.message}",
                        )
                    }
            }
        }
    }

    fun setSourceFolderEnabled(folderKey: String, enabled: Boolean) {
        val updated = backupSettingsStore.update { settings ->
            settings.copy(
                excludedSourceFolders = if (enabled) {
                    settings.excludedSourceFolders - folderKey
                } else {
                    settings.excludedSourceFolders + folderKey
                },
                // Ticking a folder also marks it known, so new
                // folders can be opted in from Settings.
                knownSourceFolders =
                    (settings.knownSourceFolders ?: emptySet()) + folderKey,
            )
        }
        // Ticking a folder starts this account's backup right
        // away, whatever the schedule (its own network/charging
        // choices still apply): the user just asked for this
        // folder, an earlier empty run must not make it wait.
        onBackupConfigChanged()
        if (enabled && updated.enabled && !updated.paused) {
            BackupScheduler.backUpNow(
                getApplication(), backupSettingsStore.slotId,
                manual = false, userTriggered = true,
            )
        }
    }

    fun setAllSourceFoldersEnabled(enabled: Boolean) {
        val listed = _sourceFolders.value.map { it.folderKey }.toSet()
        val updated = backupSettingsStore.update { settings ->
            settings.copy(
                excludedSourceFolders = if (enabled) {
                    emptySet()
                } else {
                    listed
                },
                knownSourceFolders =
                    (settings.knownSourceFolders ?: emptySet()) + listed,
            )
        }
        onBackupConfigChanged()
        if (enabled && updated.enabled && !updated.paused) {
            BackupScheduler.backUpNow(
                getApplication(), backupSettingsStore.slotId,
                manual = false, userTriggered = true,
            )
        }
    }

    fun setIncludeSmallPhotos(include: Boolean) {
        backupSettingsStore.update { it.copy(includeSmallPhotos = include) }
        onBackupConfigChanged()
        refreshSourceFolders()
    }

    fun setBackupEnabled(enabled: Boolean) {
        if (enabled && isActiveAccountDuplicate()) {
            _notice.value =
                "This Telegram account is added twice. Remove the " +
                    "duplicate in Settings > Accounts first; Auto " +
                    "Backup will not run for a duplicate account."
            return
        }
        val settings = backupSettingsStore.update { it.copy(enabled = enabled) }
        onBackupConfigChanged()
        if (enabled) {
            BackupScheduler.apply(
                getApplication(), backupSettingsStore.slotId, settings,
                resetTimer = true,
            )
            if (!settings.paused) {
                BackupScheduler.backUpNow(
                    getApplication(), backupSettingsStore.slotId,
                    manual = false, userTriggered = true,
                )
            }
        } else {
            BackupScheduler.cancelAll(
                getApplication(), backupSettingsStore.slotId,
            )
            val progress = BackupProgress.state.value
            if (repository.isBackupTransferActive() &&
                (progress.slotId == backupSettingsStore.slotId ||
                    progress.slotId.isBlank())
            ) {
                repository.cancelUpload()
            }
        }
    }

    fun setBackupSchedule(schedule: BackupSchedule) {
        val settings = backupSettingsStore.update { it.copy(schedule = schedule) }
        onBackupConfigChanged()
        if (settings.enabled) {
            // Re-plan first: apply() drops the old queued run, so
            // kicking before it would cancel the fresh run too.
            BackupScheduler.apply(
                getApplication(), backupSettingsStore.slotId, settings,
                resetTimer = true,
            )
        }
        if (settings.enabled && schedule == BackupSchedule.Immediately &&
            !settings.paused
        ) {
            BackupScheduler.backUpNow(
                getApplication(), backupSettingsStore.slotId,
                manual = false, userTriggered = true,
            )
        }
    }

    fun setBackupNetwork(network: BackupNetwork) {
        val settings = backupSettingsStore.update { it.copy(network = network) }
        onBackupConfigChanged()
        if (settings.enabled) {
            BackupScheduler.apply(
                getApplication(), backupSettingsStore.slotId, settings,
                resetTimer = true,
            )
            // The new network choice may unblock a waiting backup
            // right now; do not make it wait for the next due time.
            if (!settings.paused) {
                BackupScheduler.backUpNow(
                    getApplication(), backupSettingsStore.slotId,
                    manual = false, userTriggered = true,
                )
            }
        }
    }

    fun setBackupChargingOnly(chargingOnly: Boolean) {
        val settings = backupSettingsStore.update { it.copy(chargingOnly = chargingOnly) }
        onBackupConfigChanged()
        if (settings.enabled) {
            BackupScheduler.apply(
                getApplication(), backupSettingsStore.slotId, settings,
                resetTimer = true,
            )
            if (!settings.paused) {
                BackupScheduler.backUpNow(
                    getApplication(), backupSettingsStore.slotId,
                    manual = false, userTriggered = true,
                )
            }
        }
    }

    fun backUpNow() {
        val context = getApplication<Application>()
        if (BackupPermissions.mediaAccess(context) == MediaAccess.None) {
            _notice.value =
                "Grant photo/video permission first (Settings > Auto Backup), " +
                    "then tap Back up now."
            return
        }
        if (isActiveAccountDuplicate()) {
            _notice.value =
                "This Telegram account is added twice. Remove the " +
                    "duplicate in Settings > Accounts first; Auto " +
                    "Backup will not run for a duplicate account."
            return
        }
        val settings = backupSettingsStore.refresh()
        val (isWifi, isMobile) = BackupScheduler.currentTransports(context)
        val networkOk =
            BackupLogic.networkAllowed(settings.network, isWifi, isMobile)
        // Manual run for THIS account. A stale queued run is
        // replaced, never allowed to swallow the tap; the notice
        // names what it is actually waiting for.
        val result = BackupScheduler.backUpNow(
            context, backupSettingsStore.slotId, manual = true,
        )
        _notice.value = when (result) {
            BackupScheduler.QueueResult.AlreadyRunning ->
                "Backup for this account is already running."
            BackupScheduler.QueueResult.BehindOtherAccount ->
                "Another account's backup is running; this " +
                    "account's backup is queued right after it" +
                    if (networkOk) {
                        "."
                    } else {
                        " and also waits for " +
                            "${settings.network.label.lowercase()}."
                    }
            BackupScheduler.QueueResult.Queued,
            BackupScheduler.QueueResult.AlreadyQueued,
            BackupScheduler.QueueResult.Disabled,
            -> if (networkOk) {
                "Backup queued for this account — it starts by " +
                    "itself and progress shows here."
            } else {
                "Backup queued for this account, waiting for " +
                    "${settings.network.label.lowercase()}; it " +
                    "starts by itself when that is available."
            }
        }
    }

    /** True when the active slot duplicates another slot's account. */
    private fun isActiveAccountDuplicate(): Boolean =
        accounts.value.firstOrNull { it.isActive }?.isDuplicate == true

    /** Settings store of the running backup, else the active account. */
    private fun runningBackupStore(): BackupSettingsStore {
        val progress = BackupProgress.state.value
        return if (progress.running && progress.slotId.isNotBlank()) {
            BackupSettingsStore.get(getApplication(), progress.slotId)
        } else {
            backupSettingsStore
        }
    }

    fun pauseBackup() {
        runningBackupStore().update { it.copy(paused = true) }
        BackupProgress.pauseRequested.set(true)
        BackupProgress.update { it.copy(paused = true) }
        // Only the backup's own transfer pauses; a manual upload
        // running at the same time is never touched.
        if (repository.isBackupTransferActive()) repository.pauseUpload()
    }

    fun resumeBackup() {
        val store = runningBackupStore()
        store.update { it.copy(paused = false) }
        BackupProgress.pauseRequested.set(false)
        BackupProgress.update { it.copy(paused = false) }
        if (repository.isBackupTransferActive() ||
            repository.transfer.value.phase == TransferPhase.Paused
        ) {
            repository.resumeUpload()
        }
        // If no run is active (paused across a restart), kick one.
        if (!BackupProgress.state.value.running &&
            store.refresh().enabled
        ) {
            BackupScheduler.backUpNow(
                getApplication(), store.slotId, manual = true,
            )
        }
    }

    fun cancelBackup() {
        val store = runningBackupStore()
        store.update { it.copy(paused = false) }
        BackupProgress.cancelRequested.set(true)
        BackupProgress.pauseRequested.set(false)
        // Cancel also stops a pending flood-wait wake-up: it is
        // the continuation of the run being cancelled (1.0.14).
        BackupScheduler.cancelFloodWake(getApplication(), store.slotId)
        if (repository.isBackupTransferActive()) repository.cancelUpload()
    }

    // ---- Duplicate copies on Telegram (0.5.2 cleanup) ----

    /** null = not checked yet; otherwise extra same-folder copies. */
    private val _duplicateCount = MutableStateFlow<Int?>(null)
    val duplicateCount: StateFlow<Int?> = _duplicateCount.asStateFlow()
    private val _duplicateBusy = MutableStateFlow(false)
    val duplicateBusy: StateFlow<Boolean> = _duplicateBusy.asStateFlow()

    /** Fresh Telegram scan, then count duplicate extra copies. */
    fun checkDuplicates() {
        if (_duplicateBusy.value) return
        _duplicateBusy.value = true
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                repository.forceRescanAllFolders()
                repository.duplicateCopies().size
            }.onSuccess { count ->
                _duplicateCount.value = count
                _notice.value = if (count == 0) {
                    "No duplicate copies on Telegram."
                } else {
                    "$count duplicate cop${if (count == 1) "y" else "ies"} " +
                        "found on Telegram. One copy of each file is kept."
                }
            }.onFailure {
                _notice.value = "Duplicate check failed: ${it.message}"
            }
            _duplicateBusy.value = false
        }
    }

    /** User-confirmed removal of duplicate extras; keeps one copy. */
    fun removeDuplicates() {
        if (_duplicateBusy.value) return
        _duplicateBusy.value = true
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val extras = repository.duplicateCopies()
                repository.deleteDuplicateCopies(extras)
            }.onSuccess { removed ->
                _duplicateCount.value = repository.duplicateCopies().size
                _notice.value =
                    "Removed $removed duplicate cop${if (removed == 1) "y" else "ies"}. " +
                        "One copy of each file remains on Telegram."
            }.onFailure {
                _notice.value = "Duplicate removal failed: ${it.message}"
            }
            _duplicateBusy.value = false
        }
    }

    val transfer: StateFlow<TransferState> get() = repository.transfer

    fun isTransferActive(): Boolean = when (repository.transfer.value.phase) {
        TransferPhase.Uploading, TransferPhase.Sending, TransferPhase.RateLimited,
        TransferPhase.Downloading,
        TransferPhase.Verifying, TransferPhase.Preparing -> true
        else -> false
    }
    // ---- Phase 3: accounts, share, offline, covers, Restore All ----

    val accounts: StateFlow<List<AccountInfo>> = combine(
        db.dao().accountsFlow(), repository.activeSlot, repository.me,
        _backupSettings,
    ) { rows, activeSlot, me, _ ->
        val context = getApplication<Application>()
        // Numeric order, no account limit: slot10 lists after slot9.
        val slots = Phase3Logic.sortedSlots(
            AccountStore.knownSlots(context) + rows.map { it.slotId },
        )
        val duplicates = Phase3Logic.duplicateSlots(
            rows.associate { it.slotId to it.userId },
        )
        slots.map { slotId ->
            val row = rows.firstOrNull { it.slotId == slotId }
            val backup = BackupSettingsStore.get(context, slotId).refresh()
            AccountInfo(
                slotId = slotId,
                userId = row?.userId ?: "",
                displayName = when {
                    slotId == activeSlot && me != null -> me.displayName
                    !row?.displayName.isNullOrBlank() -> row!!.displayName
                    slotId == AccountStore.MAIN_SLOT -> "Main account"
                    else -> "Account ${slotId.removePrefix("slot")}"
                },
                isActive = slotId == activeSlot,
                isDuplicate = slotId in duplicates,
                backupEnabled = backup.enabled,
                backupScheduleLabel = backup.schedule.label,
                hasCredentials = CredentialResolver.resolve(
                    SecretStore(context, slotId),
                ).first != null,
            )
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val restoreProgress: StateFlow<String?> get() = repository.restoreProgress
    val restoreState: StateFlow<app.televault.core.RestoreState?>
        get() = repository.restoreState

    private fun credentialsForSlot(slotId: String): ApiCredentials? =
        CredentialResolver.resolve(SecretStore(getApplication(), slotId)).first

    /** Adds an account with its own api_id/api_hash and switches to it for login. */
    fun addAccount(apiId: String, apiHash: String) {
        val error = ApiCredentials.validate(apiId, apiHash)
        if (error != null) {
            _notice.value = error
            return
        }
        val context = getApplication<Application>()
        val slotId = AccountStore.createSlot(context)
        val credentials = ApiCredentials.parse(apiId, apiHash)
        SecretStore(context, slotId).apply {
            saveCredentials(credentials)
            useOwnApi = true
        }
        viewModelScope.launch {
            runCatching {
                db.dao().upsertAccount(
                    app.televault.data.AccountEntity(
                        slotId = slotId,
                        addedAtMs = System.currentTimeMillis(),
                    ),
                )
            }
            switchAccount(slotId)
        }
    }

    fun switchAccount(slotId: String) {
        // Double-tap guard (1.0.15): one switch at a time, and
        // not while the current client is still connecting.
        if (repository.switching.value) return
        vault.lock()
        val credentials = credentialsForSlot(slotId)
        if (credentials == null) {
            _notice.value = "That account has no API keys saved."
            return
        }
        val targetName = accounts.value
            .firstOrNull { it.slotId == slotId }?.displayName.orEmpty()
        _notice.value =
            app.televault.td.AuthWatchdogLogic.switchingText(targetName)
        viewModelScope.launch {
            val ok = runCatching {
                repository.switchAccount(slotId, credentials, targetName)
            }.getOrDefault(false)
            if (ok) {
                secretStore = SecretStore(getApplication(), slotId)
                _apiSource.value = ApiSource.Own
                _hasCredentials.value = true
                // Until login completes, show that account's saved index.
                val row = runCatching {
                    db.dao().accounts().firstOrNull { it.slotId == slotId }
                }.getOrNull()
                // A slot that never logged in must not show the
                // main account's ("default") index.
                _accountStamp.value = row?.userId?.takeIf { it.isNotBlank() }
                    ?: if (slotId == AccountStore.MAIN_SLOT) {
                        "default"
                    } else {
                        "pending:$slotId"
                    }
                // "Switched" only when Ready actually arrives
                // (1.0.15) — before, it was announced while the
                // new client was still Connecting, or hung.
                var waitedMs = 0L
                while (waitedMs < 150_000L) {
                    val state = repository.authState.value
                    if (state == app.televault.td.AuthState.Ready) {
                        _notice.value = app.televault.td
                            .AuthWatchdogLogic.switchedText(targetName)
                        break
                    }
                    if (repository.authStuck.value ||
                        (state != app.televault.td.AuthState.Starting &&
                            state != app.televault.td.AuthState
                                .WaitTdlibParameters)
                    ) {
                        // Login step or stuck: the screen itself
                        // says what is needed; drop the notice.
                        _notice.value = null
                        break
                    }
                    kotlinx.coroutines.delay(500)
                    waitedMs += 500
                }
            } else {
                _notice.value = "Could not switch account right now."
            }
        }
    }

    /**
     * Removes an account from this phone: local session, credentials and
     * index rows go; files on Telegram stay. The main account cannot be
     * removed (use Reset setup for that).
     */
    fun removeAccount(slotId: String) {
        val context = getApplication<Application>()
        if (slotId == AccountStore.MAIN_SLOT) {
            _notice.value = "The main account cannot be removed here."
            return
        }
        vault.lock()
        viewModelScope.launch {
            if (repository.activeSlot.value == slotId) {
                val mainCreds = credentialsForSlot(AccountStore.MAIN_SLOT)
                if (mainCreds == null) {
                    _notice.value =
                        "Cannot remove the active account: the main " +
                            "account has no API keys to switch back to. " +
                            "Switch accounts first, then remove."
                    return@launch
                }
                val switched = runCatching {
                    repository.switchAccount(AccountStore.MAIN_SLOT, mainCreds)
                }.getOrDefault(false)
                if (!switched) {
                    // Abort: deleting the still-active account's
                    // session/credentials under the running client
                    // would corrupt the login state.
                    _notice.value =
                        "Could not switch away from that account, so " +
                            "it was NOT removed. Try again in a moment."
                    return@launch
                }
                secretStore = SecretStore(context, AccountStore.MAIN_SLOT)
                val mainRow = runCatching {
                    db.dao().accounts()
                        .firstOrNull { it.slotId == AccountStore.MAIN_SLOT }
                }.getOrNull()
                _accountStamp.value =
                    mainRow?.userId?.takeIf { it.isNotBlank() } ?: "default"
            }
            // Stop only this account's backup work; every other
            // account's config/schedule/queue stays untouched.
            runCatching { BackupScheduler.cancelAll(context, slotId) }
            val row = runCatching {
                db.dao().accounts().firstOrNull { it.slotId == slotId }
            }.getOrNull()
            withContext(Dispatchers.IO) {
                File(
                    context.filesDir,
                    Phase3Logic.accountDirName(slotId),
                ).deleteRecursively()
                File(
                    context.filesDir,
                    Phase3Logic.accountFilesDirName(slotId),
                ).deleteRecursively()
            }
            SecretStore(context, slotId).clearAll()
            // Clear that account's Auto Backup settings too, so a
            // later account reusing the slot does not inherit an
            // enabled backup schedule/folder choices.
            runCatching {
                BackupSettingsStore.get(context, slotId)
                    .update { BackupSettings() }
            }
            runCatching {
                val userId = row?.userId ?: ""
                if (userId.isNotBlank()) {
                    db.dao().deleteFilesForAccount(userId)
                    db.dao().deleteFoldersForAccount(userId)
                    db.dao().deleteFilePartsForAccount(userId)
                    db.dao().deleteBackupItemsForAccount(userId)
                    db.dao().deleteBackupFoldersForAccount(userId)
                    db.dao().deleteBackupPartsForAccount(userId)
                    // Local Vault rows only; the encrypted Vault
                    // channel on Telegram is untouched.
                    db.dao().deleteVaultsForAccount(userId)
                    db.dao().deleteVaultItemsForAccount(userId)
                    db.dao().deleteVaultPartsForAccount(userId)
                    // People groups are local-only face data for
                    // that account; remove them with the account.
                    db.dao().deletePeopleForAccount(userId)
                    db.dao().deleteFacesForAccount(userId)
                    db.dao().deleteScannedMediaForAccount(userId)
                }
                db.dao().deleteAccount(slotId)
            }
            AccountStore.forgetSlot(context, slotId)
            rebindBackupSettingsStore()
            runCatching { BackupScheduler.refresh(context) }
            _notice.value =
                "Account removed from this phone. Its Telegram files are untouched."
        }
    }

    fun restoreAll(
        downloadAll: Boolean,
        destination: RestoreDestination =
            RestoreDestination.Gallery,
    ) {
        viewModelScope.launch {
            runCatching { repository.restoreAll(downloadAll, destination) }
                .onFailure { _notice.value = "Restore failed: ${it.message}" }
        }
    }

    fun pauseRestore() = repository.pauseRestore()
    fun resumeRestore() = repository.resumeRestore()
    fun cancelRestore() = repository.cancelRestore()

    /** "Save to gallery" for one file; notice names the folder. */
    fun saveToGallery(file: FileEntity) {
        val folderName = folders.value
            ?.firstOrNull { it.chatId == file.chatId }?.name
        _notice.value = "Saving '${file.name}' to the phone…"
        viewModelScope.launch {
            runCatching { repository.saveFileToPhone(file, folderName) }
                .onSuccess { _notice.value = it }
                .onFailure {
                    _notice.value = "Save failed: ${it.message}"
                }
        }
    }

    fun freeSpaceBytes(): Long = runCatching {
        android.os.StatFs(
            android.os.Environment.getExternalStorageDirectory().absolutePath,
        ).availableBytes
    }.getOrDefault(0L)

    fun setFolderCover(folder: FolderEntity, file: FileEntity) {
        viewModelScope.launch {
            runCatching {
                val thumb = ensureThumbnail(file)
                db.dao().setFolderCover(
                    folder.accountId, folder.chatId, file.messageId, thumb,
                )
            }.onSuccess { _notice.value = "Folder cover updated." }
                .onFailure { _notice.value = "Cover failed: ${it.message}" }
        }
    }

    fun clearFolderCover(folder: FolderEntity) {
        viewModelScope.launch {
            runCatching {
                db.dao().setFolderCover(folder.accountId, folder.chatId, 0, null)
            }
        }
    }

    fun setFileOffline(file: FileEntity, offline: Boolean) {
        viewModelScope.launch {
            runCatching { repository.setFileOffline(file, offline) }
                .onSuccess { ok ->
                    when {
                        ok && offline -> showNotice(
                            "'${file.name}' is available offline.",
                        )
                        ok -> showNotice(
                            "Offline copy of '${file.name}' removed.",
                        )
                        offline &&
                            repository.lastDownloadStoppedByUser ->
                            showNotice(
                                repository.lastDownloadError
                                    ?: "Download paused.",
                            )
                        offline -> showNoticeWithRetry(
                            TransferLogic
                                .downloadFailureMessage(
                                    file.name,
                                    repository.lastDownloadError,
                                    offlineMarked = true,
                                ),
                        ) { setFileOffline(file, true) }
                        else -> showNotice(
                            "Could not remove the offline copy " +
                                "of '${file.name}'.",
                        )
                    }
                }
                .onFailure {
                    showNoticeWithRetry(
                        TransferLogic
                            .downloadFailureMessage(
                                file.name, it.message,
                                offlineMarked = offline,
                            ),
                    ) { setFileOffline(file, offline) }
                }
        }
    }

    /**
     * Bulk "Delete" in Offline files (1.0.9): removes only the
     * phone copies, one summary notice at the end instead of one
     * per file. The Telegram copies are never touched.
     */
    fun removeOfflineCopies(files: List<FileEntity>) {
        if (files.isEmpty()) return
        viewModelScope.launch {
            var removed = 0
            var failed = 0
            for (file in files) {
                val ok = runCatching {
                    repository.setFileOffline(file, false)
                }.getOrDefault(false)
                if (ok) removed++ else failed++
            }
            _notice.value = buildString {
                append(
                    "Removed $removed offline " +
                        if (removed == 1) "copy" else "copies",
                )
                append(" from this phone. The Telegram copies stay.")
                if (failed > 0) {
                    append(" $failed could not be removed.")
                }
            }
        }
    }

    /** Bulk Save to gallery/Download with one summary notice. */
    fun saveFilesToGallery(files: List<FileEntity>) {
        if (files.isEmpty()) return
        _notice.value = "Saving ${files.size} file(s) to the phone…"
        viewModelScope.launch {
            var saved = 0
            var failed = 0
            for (file in files) {
                val folderName = folders.value
                    ?.firstOrNull { it.chatId == file.chatId }?.name
                val ok = runCatching {
                    repository.saveFileToPhone(file, folderName)
                }.isSuccess
                if (ok) saved++ else failed++
            }
            _notice.value = buildString {
                append("Saved $saved file(s) to the phone")
                append(" (gallery / Download folders).")
                if (failed > 0) append(" $failed failed.")
            }
        }
    }

    fun setFolderOffline(folder: FolderEntity, offline: Boolean) {
        viewModelScope.launch {
            runCatching { repository.setFolderOffline(folder, offline) }
                .onSuccess { failures ->
                    _notice.value = when {
                        failures > 0 && offline ->
                            "$failures file(s) in '${folder.name}' " +
                                "could not be downloaded for offline " +
                                "use. They stay marked offline; " +
                                "TeleVault will ask before " +
                                "downloading them in the background " +
                                "(Settings → Offline downloads)."
                        failures > 0 ->
                            "$failures offline copy(ies) in " +
                                "'${folder.name}' could not be removed."
                        offline -> "'${folder.name}' is available offline."
                        else -> "'${folder.name}' offline copy removed."
                    }
                }
                .onFailure { _notice.value = "Offline failed: ${it.message}" }
        }
    }

    // Errors propagate: the dialog must never claim "no contacts"
    // or "only you" when the lookup actually failed.
    suspend fun searchContacts(query: String): List<app.televault.td.ShareTarget> =
        repository.searchContacts(query)

    fun shareFilesToUser(files: List<FileEntity>, userId: Long) {
        if (files.isEmpty()) return
        viewModelScope.launch {
            runCatching { repository.shareFilesToUser(files, userId) }
                .onSuccess { count ->
                    _notice.value = if (count >= files.size) {
                        "$count file(s) shared on Telegram."
                    } else {
                        "$count of ${files.size} file(s) shared on " +
                            "Telegram. The rest could not be sent."
                    }
                }
                .onFailure { _notice.value = "Share failed: ${it.message}" }
        }
    }

    suspend fun folderInviteLink(folder: FolderEntity): String? =
        runCatching { repository.folderInviteLink(folder) }
            .onFailure { _notice.value = "Invite link failed: ${it.message}" }
            .getOrNull()

    suspend fun revokeFolderInvite(folder: FolderEntity, link: String): Boolean =
        repository.revokeFolderInvite(folder, link)

    suspend fun listFolderMembers(
        folder: FolderEntity,
    ): List<app.televault.td.FolderMember> =
        repository.listFolderMembers(folder)

    fun addFolderMember(folder: FolderEntity, userId: Long, canPost: Boolean) {
        viewModelScope.launch {
            runCatching { repository.addFolderMember(folder, userId, canPost) }
                .onSuccess { _notice.value = "Member added to '${folder.name}'." }
                .onFailure { _notice.value = "Add member failed: ${it.message}" }
        }
    }

    fun removeFolderMember(folder: FolderEntity, userId: Long) {
        viewModelScope.launch {
            runCatching { repository.removeFolderMember(folder, userId) }
                .onSuccess { _notice.value = "Access removed." }
                .onFailure { _notice.value = "Remove failed: ${it.message}" }
        }
    }

    /** Uploads local files chosen in the file manager into a folder. */
    fun onLocalFilesPicked(files: List<File>, folderChatId: Long) {
        if (files.isEmpty()) return
        if (_preparing.value) {
            _notice.value = "Another upload is being prepared. Wait for it."
            return
        }
        if (BackupProgress.state.value.running || repository.isTransferBusy()) {
            _notice.value = "Another upload is running. Wait for it to finish."
            return
        }
        _preparing.value = true
        viewModelScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    files.mapNotNull { prepareLocalFile(it, "") }
                }
                if (prepared.isEmpty()) {
                    _notice.value = "Those files could not be read."
                    return@launch
                }
                // Same-folder duplicates skip; content that lives in
                // another folder is copied into this one.
                val (fresh, duplicates) = withContext(Dispatchers.IO) {
                    dedupForFolder(prepared, folderChatId)
                }
                if (fresh.isEmpty()) {
                    _notice.value =
                        "Already in this folder — nothing to upload."
                } else {
                    repository.enqueueUploads(fresh, folderChatId)
                    _notice.value = buildString {
                        append("Uploading ${fresh.size} file(s)…")
                        if (duplicates > 0) {
                            append(" $duplicates already in this folder.")
                        }
                    }
                }
            } finally {
                _preparing.value = false
            }
        }
    }

    /** Downloads a TeleVault file into a local folder (file manager). */
    fun downloadFileToFolder(file: FileEntity, dir: File) {
        viewModelScope.launch {
            val path = runCatching { ensureDownloaded(file) }.getOrNull()
            if (path == null) {
                showNoticeWithRetry(
                    TransferLogic
                        .downloadFailureMessage(
                            file.name, repository.lastDownloadError,
                            offlineMarked = false,
                        ),
                ) { downloadFileToFolder(file, dir) }
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    dir.mkdirs()
                    // The stored name is untrusted: sanitize it so it
                    // can never contain a path or ".." escape, pick a
                    // case-insensitively unique name (broken symlinks
                    // count as taken), write to a temp sibling and
                    // rename into place so a failure never leaves a
                    // truncated file under the real name.
                    val safeName = FmSafety.sanitizeFileName(file.name)
                    val existing = dir.list()?.toList() ?: emptyList()
                    val name = FmSafety.uniqueName(existing, safeName)
                    val dest = File(dir, name)
                    require(
                        FmSafety.canonical(dest.parentFile ?: dir).path ==
                            FmSafety.canonical(dir).path,
                    ) { "destination escapes the chosen folder" }
                    val temp = File(dir, ".tvdl-${UUID.randomUUID()}")
                    try {
                        File(path).inputStream().use { input ->
                            temp.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                        if (FmSafety.lexists(dest)) {
                            // Something appeared under that name while
                            // copying; never overwrite it silently.
                            val retryName = FmSafety.uniqueName(
                                dir.list()?.toList() ?: emptyList(), safeName,
                            )
                            val retryDest = File(dir, retryName)
                            check(temp.renameTo(retryDest)) {
                                "could not move the downloaded file into place"
                            }
                            retryDest
                        } else {
                            check(temp.renameTo(dest)) {
                                "could not move the downloaded file into place"
                            }
                            dest
                        }
                    } catch (e: Exception) {
                        temp.delete()
                        throw e
                    }
                }
            }
            _notice.value = result.fold(
                onSuccess = { "Saved to ${it.absolutePath}" },
                onFailure = { "Save failed: ${it.message}" },
            )
        }
    }

}
