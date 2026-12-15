package app.televault.ui

import android.app.Application
import android.net.Uri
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
import app.televault.core.BackupSchedule
import app.televault.core.Diagnostics
import app.televault.core.FileMeta
import app.televault.core.Hashing
import app.televault.data.AccountInfo
import app.televault.data.AccountScope
import app.televault.data.AccountStore
import app.televault.data.ApiCredentials
import app.televault.data.BackupCounts
import app.televault.data.BackupSettings
import app.televault.data.BackupSettingsStore
import app.televault.data.CredentialResolver
import app.televault.data.FileEntity
import app.televault.data.FolderEntity
import app.televault.data.IndexDb
import app.televault.data.SecretStore
import app.televault.media.Thumbnails
import app.televault.td.RepositoryProvider
import app.televault.td.TelegramRepository
import app.televault.td.TransferPhase
import app.televault.td.TransferState
import app.televault.vault.VaultManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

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

    init {
        Diagnostics.log("app", "TeleVault Phase 3 started (api source=${_apiSource.value})")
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

    fun resetSetup() {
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

    fun clearNotice() {
        _notice.value = null
    }

    fun showNotice(text: String) {
        _notice.value = text
    }

    /** Copies picked files into app cache (streaming), hashes, queues upload. */
    fun onFilesPicked(uris: List<Uri>, folderChatId: Long) {
        if (_preparing.value || uris.isEmpty()) return
        if (BackupProgress.state.value.running || repository.isTransferBusy()) {
            _notice.value =
                "Another upload is running (Auto Backup or manual). " +
                    "Wait for it, or pause/cancel it in Settings, then pick files again."
            return
        }
        _preparing.value = true
        viewModelScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    uris.mapNotNull { prepareFile(it) }
                }
                if (prepared.isEmpty()) {
                    Diagnostics.log("upload", "could not read picked files")
                    _notice.value = "Could not read the picked file(s)."
                    return@launch
                }
                // Dedup by SHA-256 against everything already on Telegram
                // (manual uploads and Auto Backup share the index), and
                // within the picked batch itself.
                // Dedup + temp-file deletes are disk work: keep them
                // off the main thread (viewModelScope is Main).
                val (fresh, duplicates) = withContext(Dispatchers.IO) {
                    val seenHashes = HashSet<String>()
                    val freshList = ArrayList<Pair<File, FileMeta>>()
                    var duplicateCount = 0
                    for ((file, meta) in prepared) {
                        Diagnostics.log(
                            "upload",
                            "picked '${meta.name}' size=${meta.sizeBytes} sha256=${meta.sha256.take(16)}…",
                        )
                        if (!seenHashes.add(meta.sha256) ||
                            db.dao().countByHashForAccount(repository.accountStamp(), meta.sha256) > 0
                        ) {
                            duplicateCount++
                            file.delete()
                        } else {
                            freshList += file to meta
                        }
                    }
                    freshList to duplicateCount
                }
                if (duplicates > 0) {
                    _notice.value =
                        "$duplicates file(s) skipped: already on Telegram (same content)."
                }
                if (fresh.isNotEmpty()) repository.enqueueUploads(fresh, folderChatId)
            } finally {
                _preparing.value = false
            }
        }
    }

    private fun prepareFile(uri: Uri, relativePath: String = ""): Pair<File, FileMeta>? {
        val context = getApplication<Application>()
        val resolver = context.contentResolver
        var name = "file"
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0) cursor.getString(nameIdx)?.let { name = it }
            }
        }
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)
            .ifBlank { "file" }
        val dir = File(context.cacheDir, "uploads").apply { mkdirs() }
        val dest = File(dir, "${System.currentTimeMillis()}-$safeName")
        val input = resolver.openInputStream(uri) ?: return null
        input.use { ins ->
            dest.outputStream().use { out -> ins.copyTo(out, 256 * 1024) }
        }
        val hash = Hashing.sha256Hex(dest)
        val meta = FileMeta(
            name = name,
            sizeBytes = dest.length(),
            sha256 = hash,
            epochSeconds = System.currentTimeMillis() / 1000,
            mimeType = mime,
            relativePath = relativePath,
        )
        return dest to meta
    }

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
        val dest = File(dir, "${System.currentTimeMillis()}-$safeName")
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
                relativePath = relativePath,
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
    fun onFolderPathPicked(root: File) {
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
                val files = withContext(Dispatchers.IO) {
                    root.walkTopDown()
                        .onEnter { dir -> dir == root || !dir.name.startsWith(".") }
                        .filter { it.isFile }
                        .map { file ->
                            val rel = file.parentFile
                                ?.relativeToOrNull(root)?.path
                                ?.replace(File.separatorChar, '/') ?: ""
                            file to rel
                        }
                        .toList()
                }
                val totalBytes = withContext(Dispatchers.IO) {
                    files.sumOf { it.first.length() }
                }
                if (files.isEmpty()) {
                    _notice.value = "That folder has no files to upload."
                    return@launch
                }
                if (totalBytes > context.cacheDir.usableSpace - 100_000_000L) {
                    _notice.value =
                        "Folder is too large to prepare on this phone " +
                            "(${app.televault.core.formatBytes(totalBytes)}; " +
                            "not enough free space for the temporary copies). " +
                            "Upload it in smaller parts."
                    return@launch
                }
                val folderName = root.name.trim().take(80).ifBlank { "Uploaded folder" }
                val folder = runCatching { repository.ensureFolder(folderName) }
                    .getOrElse {
                        Diagnostics.log("folder-upload", "ensureFolder failed: ${it.message}")
                        _notice.value = "Could not create/open the TeleVault folder. " +
                            "Check you are logged in, then try again."
                        return@launch
                    }
                val seenHashes = HashSet<String>()
                val fresh = ArrayList<Pair<File, FileMeta>>()
                var duplicates = 0
                var unreadable = 0
                for ((source, relativePath) in files) {
                    val prepared = withContext(Dispatchers.IO) {
                        prepareLocalFile(source, relativePath)
                    }
                    if (prepared == null) {
                        unreadable++
                        continue
                    }
                    val (file, meta) = prepared
                    if (!seenHashes.add(meta.sha256) ||
                        db.dao().countByHashForAccount(repository.accountStamp(), meta.sha256) > 0
                    ) {
                        duplicates++
                        withContext(Dispatchers.IO) { file.delete() }
                    } else {
                        fresh += file to meta
                    }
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
                        append(" $duplicates already on Telegram (skipped).")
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
                val seenHashes = HashSet<String>()
                val fresh = ArrayList<Pair<File, FileMeta>>()
                var duplicates = 0
                var unreadable = 0
                for (pickedFile in picked.files) {
                    val prepared = withContext(Dispatchers.IO) {
                        prepareFile(pickedFile.uri, pickedFile.relativePath)
                    }
                    if (prepared == null) {
                        unreadable++
                        continue
                    }
                    val (file, meta) = prepared
                    if (!seenHashes.add(meta.sha256) ||
                        db.dao().countByHashForAccount(repository.accountStamp(), meta.sha256) > 0
                    ) {
                        duplicates++
                        withContext(Dispatchers.IO) { file.delete() }
                    } else {
                        fresh += file to meta
                    }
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
                        append(" $duplicates already on Telegram (skipped).")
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
        val path = repository.downloadToLocal(entity, thumbnail = false) ?: return null
        val context = getApplication<Application>()
        if (entity.durationSeconds == 0 && entity.mimeType.startsWith("video/")) {
            val seconds = withContext(Dispatchers.IO) {
                Thumbnails.durationSeconds(File(path))
            }
            if (seconds > 0) {
                db.dao().setDuration(entity.chatId, entity.messageId, seconds)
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
                    entity.chatId, entity.messageId, generated.file.absolutePath,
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
            db.dao().setThumbPath(entity.chatId, entity.messageId, it.absolutePath)
            return it.absolutePath
        }
        // Server thumbnail (attached at upload since 0.2.1).
        if (entity.thumbTdFileId != 0) {
            repository.downloadToLocal(entity, thumbnail = true)?.let { return it }
        }
        // Original already downloaded to this phone.
        entity.localPath?.takeIf { File(it).exists() }?.let { local ->
            val generated = Thumbnails.generate(
                context, File(local), entity.sha256, entity.mimeType, entity.name,
            )
            if (generated != null) {
                db.dao().setThumbPath(
                    entity.chatId, entity.messageId, generated.file.absolutePath,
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
                        entity.chatId, entity.messageId, generated.file.absolutePath,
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
            db.dao().setDuration(entity.chatId, entity.messageId, seconds)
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

    private val backupSettingsStore = BackupSettingsStore.get(app)
    val backupSettings: StateFlow<BackupSettings> = backupSettingsStore.settings
    val backupProgress: StateFlow<BackupProgressState> = BackupProgress.state
    @OptIn(ExperimentalCoroutinesApi::class)
    val backupCounts: StateFlow<BackupCounts> = combine(
        db.dao().accountsFlow(), _accountStamp,
    ) { accounts, stamp ->
        val targetSlot = AccountStore.backupTargetSlot(getApplication())
        accounts.firstOrNull { it.slotId == targetSlot }?.userId
            ?.takeIf { it.isNotBlank() } ?: stamp
    }.flatMapLatest { db.dao().backupCountsFlowForAccount(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, BackupCounts())

    fun refreshBackupSettings() {
        backupSettingsStore.refresh()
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
                if (backupSettingsStore.refresh().knownSourceFolders == null) {
                    val listed = _sourceFolders.value.map { it.folderKey }.toSet()
                    backupSettingsStore.update {
                        it.copy(knownSourceFolders = listed)
                    }
                }
            } catch (e: Exception) {
                Diagnostics.log("backup", "source folder scan failed: ${e.message}")
            } finally {
                _sourceFoldersLoading.value = false
            }
        }
    }

    fun setSourceFolderEnabled(folderKey: String, enabled: Boolean) {
        backupSettingsStore.update { settings ->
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
    }

    fun setAllSourceFoldersEnabled(enabled: Boolean) {
        val listed = _sourceFolders.value.map { it.folderKey }.toSet()
        backupSettingsStore.update { settings ->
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
    }

    fun setIncludeSmallPhotos(include: Boolean) {
        backupSettingsStore.update { it.copy(includeSmallPhotos = include) }
        refreshSourceFolders()
    }

    fun setBackupEnabled(enabled: Boolean) {
        val settings = backupSettingsStore.update { it.copy(enabled = enabled) }
        if (enabled) {
            BackupScheduler.apply(getApplication(), settings, resetTimer = true)
        } else {
            BackupScheduler.cancelAll(getApplication())
            if (repository.isBackupTransferActive()) repository.cancelUpload()
        }
    }

    fun setBackupSchedule(schedule: BackupSchedule) {
        val settings = backupSettingsStore.update { it.copy(schedule = schedule) }
        if (settings.enabled) {
            BackupScheduler.apply(getApplication(), settings, resetTimer = true)
        }
    }

    fun setBackupNetwork(network: BackupNetwork) {
        val settings = backupSettingsStore.update { it.copy(network = network) }
        if (settings.enabled) {
            BackupScheduler.apply(getApplication(), settings, resetTimer = true)
        }
    }

    fun setBackupChargingOnly(chargingOnly: Boolean) {
        val settings = backupSettingsStore.update { it.copy(chargingOnly = chargingOnly) }
        if (settings.enabled) {
            BackupScheduler.apply(getApplication(), settings, resetTimer = true)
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
        val settings = backupSettingsStore.refresh()
        val (isWifi, isMobile) = BackupScheduler.currentTransports(context)
        if (!BackupLogic.networkAllowed(settings.network, isWifi, isMobile)) {
            _notice.value =
                "Backup is set to ${settings.network.label.lowercase()}; it will " +
                    "start automatically when that network is available."
        }
        BackupScheduler.backUpNow(context, manual = true)
    }

    fun pauseBackup() {
        backupSettingsStore.update { it.copy(paused = true) }
        BackupProgress.pauseRequested.set(true)
        BackupProgress.update { it.copy(paused = true) }
        // Only the backup's own transfer pauses; a manual upload
        // running at the same time is never touched.
        if (repository.isBackupTransferActive()) repository.pauseUpload()
    }

    fun resumeBackup() {
        backupSettingsStore.update { it.copy(paused = false) }
        BackupProgress.pauseRequested.set(false)
        BackupProgress.update { it.copy(paused = false) }
        if (repository.isBackupTransferActive() ||
            repository.transfer.value.phase == TransferPhase.Paused
        ) {
            repository.resumeUpload()
        }
        // If no run is active (paused across a restart), kick one.
        if (!BackupProgress.state.value.running &&
            backupSettingsStore.refresh().enabled
        ) {
            BackupScheduler.backUpNow(getApplication(), manual = true)
        }
    }

    fun cancelBackup() {
        backupSettingsStore.update { it.copy(paused = false) }
        BackupProgress.cancelRequested.set(true)
        BackupProgress.pauseRequested.set(false)
        if (repository.isBackupTransferActive()) repository.cancelUpload()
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
    ) { rows, activeSlot, me ->
        val context = getApplication<Application>()
        val targetSlot = AccountStore.backupTargetSlot(context)
        val slots = (AccountStore.knownSlots(context) + rows.map { it.slotId })
            .distinct().sorted()
        slots.map { slotId ->
            val row = rows.firstOrNull { it.slotId == slotId }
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
                isBackupTarget = slotId == targetSlot,
                hasCredentials = CredentialResolver.resolve(
                    SecretStore(context, slotId),
                ).first != null,
            )
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val restoreProgress: StateFlow<String?> get() = repository.restoreProgress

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
        vault.lock()
        val credentials = credentialsForSlot(slotId)
        if (credentials == null) {
            _notice.value = "That account has no API keys saved."
            return
        }
        viewModelScope.launch {
            val ok = runCatching { repository.switchAccount(slotId, credentials) }
                .getOrDefault(false)
            if (ok) {
                secretStore = SecretStore(getApplication(), slotId)
                _apiSource.value = ApiSource.Own
                _hasCredentials.value = true
                // Until login completes, show that account's saved index.
                val row = runCatching {
                    db.dao().accounts().firstOrNull { it.slotId == slotId }
                }.getOrNull()
                _accountStamp.value = row?.userId?.takeIf { it.isNotBlank() }
                    ?: "default"
                _notice.value = "Switched account."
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
        viewModelScope.launch {
            if (repository.activeSlot.value == slotId) {
                val mainCreds = credentialsForSlot(AccountStore.MAIN_SLOT)
                if (mainCreds != null) {
                    repository.switchAccount(AccountStore.MAIN_SLOT, mainCreds)
                    secretStore = SecretStore(context, AccountStore.MAIN_SLOT)
                } else {
                    repository.closeClient()
                }
            }
            val row = runCatching {
                db.dao().accounts().firstOrNull { it.slotId == slotId }
            }.getOrNull()
            withContext(Dispatchers.IO) {
                File(
                    context.filesDir,
                    app.televault.core.Phase3Logic.accountDirName(slotId),
                ).deleteRecursively()
                File(
                    context.filesDir,
                    app.televault.core.Phase3Logic.accountFilesDirName(slotId),
                ).deleteRecursively()
            }
            SecretStore(context, slotId).clearAll()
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
                }
                db.dao().deleteAccount(slotId)
            }
            AccountStore.forgetSlot(context, slotId)
            _notice.value =
                "Account removed from this phone. Its Telegram files are untouched."
        }
    }

    fun setBackupTarget(slotId: String) {
        val context = getApplication<Application>()
        AccountStore.setBackupTargetSlot(context, slotId)
        viewModelScope.launch {
            runCatching { db.dao().setBackupTarget(slotId) }
            BackupScheduler.refresh(context)
            _notice.value = "Auto Backup will upload into that account."
        }
    }

    fun restoreAll(downloadAll: Boolean) {
        viewModelScope.launch {
            runCatching { repository.restoreAll(downloadAll) }
                .onFailure { _notice.value = "Restore failed: ${it.message}" }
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
                .onSuccess {
                    _notice.value = if (offline) {
                        "'${file.name}' is available offline."
                    } else {
                        "Offline copy of '${file.name}' removed."
                    }
                }
                .onFailure { _notice.value = "Offline failed: ${it.message}" }
        }
    }

    fun setFolderOffline(folder: FolderEntity, offline: Boolean) {
        viewModelScope.launch {
            runCatching { repository.setFolderOffline(folder, offline) }
                .onSuccess {
                    _notice.value = if (offline) {
                        "'${folder.name}' is available offline."
                    } else {
                        "'${folder.name}' offline copy removed."
                    }
                }
                .onFailure { _notice.value = "Offline failed: ${it.message}" }
        }
    }

    suspend fun searchContacts(query: String): List<app.televault.td.ShareTarget> =
        runCatching { repository.searchContacts(query) }.getOrDefault(emptyList())

    fun shareFilesToUser(files: List<FileEntity>, userId: Long) {
        if (files.isEmpty()) return
        viewModelScope.launch {
            runCatching { repository.shareFilesToUser(files, userId) }
                .onSuccess { count -> _notice.value = "$count file(s) shared on Telegram." }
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
        runCatching { repository.listFolderMembers(folder) }
            .onFailure { _notice.value = "Members failed: ${it.message}" }
            .getOrDefault(emptyList())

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
        if (files.isEmpty() || _preparing.value) return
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
                val fresh = withContext(Dispatchers.IO) {
                    prepared.filter { (_, meta) ->
                        db.dao().countByHashForAccount(
                            repository.accountStamp(), meta.sha256,
                        ) == 0
                    }
                }
                if (fresh.isEmpty()) {
                    _notice.value = "Already in TeleVault — nothing to upload."
                } else {
                    repository.enqueueUploads(fresh, folderChatId)
                    _notice.value = "Uploading ${fresh.size} file(s)…"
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
                _notice.value = "Download failed. Check connection and try again."
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    dir.mkdirs()
                    val existing = dir.list()?.toSet() ?: emptySet()
                    val name = app.televault.core.Phase3Logic
                        .uniqueName(existing, file.name)
                    val dest = File(dir, name)
                    File(path).inputStream().use { input ->
                        dest.outputStream().use { output -> input.copyTo(output) }
                    }
                    dest
                }
            }
            _notice.value = result.fold(
                onSuccess = { "Saved to ${it.absolutePath}" },
                onFailure = { "Save failed: ${it.message}" },
            )
        }
    }

}
