package app.televault.ui

import android.app.Application
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.televault.BuildConfig
import app.televault.core.Diagnostics
import app.televault.core.FileMeta
import app.televault.core.Hashing
import app.televault.data.ApiCredentials
import app.televault.data.FileEntity
import app.televault.data.FolderEntity
import app.televault.data.IndexDb
import app.televault.data.SecretStore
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
enum class ApiSource { Embedded, Own, None }

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val secretStore = SecretStore(app)
    private val db = IndexDb.get(app)
    val repository = TelegramRepository(app, secretStore, viewModelScope, db)

    private val embeddedCredentials: ApiCredentials? =
        if (BuildConfig.EMBEDDED_API_ID > 0 &&
            ApiCredentials.validate(
                BuildConfig.EMBEDDED_API_ID.toString(), BuildConfig.EMBEDDED_API_HASH,
            ) == null
        ) {
            ApiCredentials(BuildConfig.EMBEDDED_API_ID, BuildConfig.EMBEDDED_API_HASH.lowercase())
        } else {
            null
        }

    private fun resolveCredentials(): Pair<ApiCredentials?, ApiSource> {
        val own = secretStore.loadCredentials()
        return when {
            secretStore.useOwnApi && own != null -> own to ApiSource.Own
            embeddedCredentials != null -> embeddedCredentials to ApiSource.Embedded
            own != null -> own to ApiSource.Own
            else -> null to ApiSource.None
        }
    }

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
        Diagnostics.log("app", "TeleVault Phase 1 started (api source=${_apiSource.value})")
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

    /** Copies picked files into app cache (streaming), hashes, queues upload. */
    fun onFilesPicked(uris: List<Uri>, folderChatId: Long) {
        if (_preparing.value || uris.isEmpty()) return
        _preparing.value = true
        viewModelScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    uris.mapNotNull { prepareFile(it) }
                }
                if (prepared.isEmpty()) {
                    Diagnostics.log("upload", "could not read picked files")
                    return@launch
                }
                prepared.forEach { (_, meta) ->
                    Diagnostics.log(
                        "upload",
                        "picked '${meta.name}' size=${meta.sizeBytes} sha256=${meta.sha256.take(16)}…",
                    )
                }
                repository.enqueueUploads(prepared, folderChatId)
            } finally {
                _preparing.value = false
            }
        }
    }

    private fun prepareFile(uri: Uri): Pair<File, FileMeta>? {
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
        )
        return dest to meta
    }

    /** Downloads (if needed) and returns local path; fills video duration. */
    suspend fun ensureDownloaded(entity: FileEntity): String? {
        val path = repository.downloadToLocal(entity, thumbnail = false) ?: return null
        if (entity.durationSeconds == 0 && entity.mimeType.startsWith("video/")) {
            val seconds = withContext(Dispatchers.IO) {
                runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(path)
                        val ms = retriever.extractMetadata(
                            MediaMetadataRetriever.METADATA_KEY_DURATION,
                        )?.toLongOrNull() ?: 0L
                        (ms / 1000).toInt()
                    } finally {
                        retriever.release()
                    }
                }.getOrDefault(0)
            }
            if (seconds > 0) {
                db.dao().setDuration(entity.chatId, entity.messageId, seconds)
            }
        }
        return path
    }

    suspend fun ensureThumbnail(entity: FileEntity): String? {
        entity.thumbPath?.let { if (File(it).exists()) return it }
        if (entity.thumbTdFileId != 0) {
            repository.downloadToLocal(entity, thumbnail = true)?.let { return it }
        }
        // Photos can use the downloaded original as their own thumbnail.
        if (entity.mimeType.startsWith("image/")) {
            entity.localPath?.let { if (File(it).exists()) return it }
        }
        return null
    }

    val transfer: StateFlow<TransferState> get() = repository.transfer

    fun isTransferActive(): Boolean = when (repository.transfer.value.phase) {
        TransferPhase.Uploading, TransferPhase.Sending, TransferPhase.RateLimited,
        TransferPhase.Downloading,
        TransferPhase.Verifying, TransferPhase.Preparing -> true
        else -> false
    }
}
