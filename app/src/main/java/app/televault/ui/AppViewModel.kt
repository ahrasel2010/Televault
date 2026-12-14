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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Where the active Telegram API credentials came from. */
typealias ApiSource = app.televault.data.ApiSource

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val secretStore = SecretStore(app)
    private val db = IndexDb.get(app)

    // Shared with the Auto Backup worker: one TDLib client per process.
    val repository: TelegramRepository = RepositoryProvider.get(app)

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

    val folders: StateFlow<List<FolderEntity>> = db.dao().foldersFlow()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val files: StateFlow<List<FileEntity>> = db.dao().filesFlow()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        Diagnostics.log("app", "TeleVault Phase 2 started (api source=${_apiSource.value})")
        resolveCredentials().first?.let { repository.start(it) }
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
                val seenHashes = HashSet<String>()
                val fresh = ArrayList<Pair<File, FileMeta>>()
                var duplicates = 0
                for ((file, meta) in prepared) {
                    Diagnostics.log(
                        "upload",
                        "picked '${meta.name}' size=${meta.sizeBytes} sha256=${meta.sha256.take(16)}…",
                    )
                    if (!seenHashes.add(meta.sha256) ||
                        db.dao().countByHash(meta.sha256) > 0
                    ) {
                        duplicates++
                        file.delete()
                    } else {
                        fresh += file to meta
                    }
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
                if (files.isEmpty()) {
                    _notice.value = "That folder has no files to upload."
                    return@launch
                }
                val totalBytes = files.sumOf { it.first.length() }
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
                        db.dao().countByHash(meta.sha256) > 0
                    ) {
                        duplicates++
                        file.delete()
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
                        db.dao().countByHash(meta.sha256) > 0
                    ) {
                        duplicates++
                        file.delete()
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

    /** Gallery delete (permanent; no Trash until Phase 3). */
    fun deleteFiles(entities: List<FileEntity>) {
        if (entities.isEmpty()) return
        viewModelScope.launch {
            runCatching { repository.deleteFiles(entities) }
                .onSuccess { count ->
                    _notice.value = "$count file(s) deleted permanently."
                }
                .onFailure {
                    Diagnostics.log("gallery", "delete failed: ${it.message}")
                    _notice.value = "Delete failed: ${it.message}"
                }
        }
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

    suspend fun ensureThumbnail(entity: FileEntity): String? {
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
        // Original already on this phone: generate without downloading.
        entity.localPath?.takeIf { File(it).exists() }?.let { local ->
            val generated = withContext(Dispatchers.IO) {
                Thumbnails.generate(
                    context, File(local), entity.sha256, entity.mimeType, entity.name,
                )
            }
            if (generated != null) {
                db.dao().setThumbPath(
                    entity.chatId, entity.messageId, generated.file.absolutePath,
                )
                if (entity.durationSeconds == 0 &&
                    entity.mimeType.startsWith("video/")
                ) {
                    val seconds = withContext(Dispatchers.IO) {
                        Thumbnails.durationSeconds(File(local))
                    }
                    if (seconds > 0) {
                        db.dao().setDuration(entity.chatId, entity.messageId, seconds)
                    }
                }
                return generated.file.absolutePath
            }
            // Photos can use the downloaded original as their own thumbnail.
            if (entity.mimeType.startsWith("image/")) return local
        }
        // Older upload, nothing local: thumbnail appears after the first
        // download (ensureDownloaded generates + backfills it). Downloading
        // whole videos just for grid thumbnails would burn data/storage.
        return null
    }

    // ---- Auto Backup (Phase 2) ----

    private val backupSettingsStore = BackupSettingsStore.get(app)
    val backupSettings: StateFlow<BackupSettings> = backupSettingsStore.settings
    val backupProgress: StateFlow<BackupProgressState> = BackupProgress.state
    val backupCounts: StateFlow<BackupCounts> = db.dao().backupCountsFlow()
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
            )
        }
    }

    fun setAllSourceFoldersEnabled(enabled: Boolean) {
        backupSettingsStore.update { settings ->
            settings.copy(
                excludedSourceFolders = if (enabled) {
                    emptySet()
                } else {
                    _sourceFolders.value.map { it.folderKey }.toSet()
                },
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
            if (BackupProgress.state.value.running) repository.cancelUpload()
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
        BackupProgress.pauseRequested.set(true)
        BackupProgress.update { it.copy(paused = true) }
        repository.pauseUpload()
    }

    fun resumeBackup() {
        BackupProgress.pauseRequested.set(false)
        BackupProgress.update { it.copy(paused = false) }
        repository.resumeUpload()
    }

    fun cancelBackup() {
        BackupProgress.cancelRequested.set(true)
        BackupProgress.pauseRequested.set(false)
        repository.cancelUpload()
    }

    val transfer: StateFlow<TransferState> get() = repository.transfer

    fun isTransferActive(): Boolean = when (repository.transfer.value.phase) {
        TransferPhase.Uploading, TransferPhase.Sending, TransferPhase.RateLimited,
        TransferPhase.Downloading,
        TransferPhase.Verifying, TransferPhase.Preparing -> true
        else -> false
    }
}
