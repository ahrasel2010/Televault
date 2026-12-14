package app.televault.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.televault.core.Diagnostics
import app.televault.core.FileMeta
import app.televault.core.Hashing
import app.televault.data.ApiCredentials
import app.televault.data.SecretStore
import app.televault.td.TelegramRepository
import app.televault.td.TransferPhase
import app.televault.td.TransferState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val secretStore = SecretStore(app)
    val repository = TelegramRepository(app, secretStore, viewModelScope)

    private val _hasCredentials = MutableStateFlow(secretStore.loadCredentials() != null)
    val hasCredentials: StateFlow<Boolean> = _hasCredentials.asStateFlow()

    private val _setupError = MutableStateFlow<String?>(null)
    val setupError: StateFlow<String?> = _setupError.asStateFlow()

    private val _preparing = MutableStateFlow(false)
    val preparing: StateFlow<Boolean> = _preparing.asStateFlow()

    init {
        Diagnostics.log("app", "TeleVault Phase 0 started")
        secretStore.loadCredentials()?.let { repository.start(it) }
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
        _hasCredentials.value = true
        Diagnostics.log("setup", "api credentials saved (encrypted)")
        repository.start(credentials)
    }

    /** After logout/close: fresh TDLib client with the stored credentials. */
    fun restartClient() {
        secretStore.loadCredentials()?.let { repository.start(it) }
    }

    fun resetSetup() {
        repository.resetEverything {
            _hasCredentials.value = false
            _setupError.value = null
        }
    }

    /** Copies the picked file into app cache (streaming), hashes it, then starts upload. */
    fun onFilePicked(uri: Uri) {
        if (_preparing.value) return
        _preparing.value = true
        viewModelScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) { prepareFile(uri) }
                if (prepared == null) {
                    Diagnostics.log("upload", "could not read picked file")
                    return@launch
                }
                val (file, meta) = prepared
                Diagnostics.log(
                    "upload",
                    "picked '${meta.name}' size=${meta.sizeBytes} sha256=${meta.sha256.take(16)}…",
                )
                repository.startUpload(file, meta)
            } finally {
                _preparing.value = false
            }
        }
    }

    private fun prepareFile(uri: Uri): Pair<File, FileMeta>? {
        val context = getApplication<Application>()
        val resolver = context.contentResolver
        var name = "file"
        var size = -1L
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) cursor.getString(nameIdx)?.let { name = it }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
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
        if (size < 0) size = dest.length()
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

    val transfer: StateFlow<TransferState> get() = repository.transfer

    fun isTransferActive(): Boolean = when (repository.transfer.value.phase) {
        TransferPhase.Uploading, TransferPhase.Sending, TransferPhase.RateLimited,
        TransferPhase.Downloading,
        TransferPhase.Verifying, TransferPhase.Preparing -> true
        else -> false
    }
}
