package app.televault.vault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.televault.core.Diagnostics
import app.televault.core.FolderInfo
import app.televault.core.Hashing
import app.televault.core.SplitLogic
import app.televault.core.mediaKindOf
import app.televault.core.MediaKind
import app.televault.data.AccountScope
import app.televault.data.FileEntity
import app.televault.data.IndexDb
import app.televault.data.VaultEntity
import app.televault.data.VaultItemEntity
import app.televault.data.VaultPartEntity
import app.televault.media.Thumbnails
import app.televault.td.TelegramRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** What the Vault tab shows. */
sealed interface VaultState {
    data object Loading : VaultState
    data object NotSetup : VaultState
    data class Locked(val hasDecoy: Boolean, val error: String? = null) : VaultState
    data class Unlocked(
        val kind: String,
        val items: List<VaultItemRecord>,
        val busy: Boolean = false,
        val message: String? = null,
    ) : VaultState {
        val liveItems: List<VaultItemRecord>
            get() = items.filter { it.trashedAtMs == 0L }
        val trashedItems: List<VaultItemRecord>
            get() = items.filter { it.trashedAtMs > 0L }
        val totalBytes: Long get() = liveItems.sumOf { it.meta.sizeBytes }
        val isDecoy: Boolean get() = kind == FolderInfo.KIND_DECOY
    }
}

/**
 * Phase 4 Private Vault.
 *
 * Files are encrypted on the phone (AES-256-GCM chunked, per-file
 * key wrapped by a master key; master key wrapped by an Argon2id
 * KEK from the PIN and by the Recovery Key) and uploaded as opaque
 * .bin blobs to a private Vault channel with a random-looking
 * title. Telegram sees no names, no thumbnails, no metadata: the
 * record list itself is an encrypted manifest blob in the same
 * channel, and the local Room rows hold only encrypted records.
 *
 * The decoy Vault is a fully separate channel/master key opened by
 * a different PIN. Vaults are per Telegram account.
 */
class VaultManager(
    private val context: Context,
    private val repository: TelegramRepository,
    private val scope: CoroutineScope,
    private val db: IndexDb = IndexDb.get(context),
) {
    private val dao get() = db.dao()
    private val prefs = context.getSharedPreferences(
        "televault_vault", Context.MODE_PRIVATE,
    )

    private val _state = MutableStateFlow<VaultState>(VaultState.Loading)
    val state: StateFlow<VaultState> = _state.asStateFlow()

    private var masterKey: ByteArray? = null
    private var activeKind: String = FolderInfo.KIND_VAULT
    private var wrongPinCount = 0
    @Volatile private var lastActivityMs = System.currentTimeMillis()

    private fun accountId(): String {
        val stamp = repository.accountStamp()
        return if (stamp != "default") {
            stamp
        } else {
            AccountScope.storedAccountId(context) ?: stamp
        }
    }

    fun touch() {
        lastActivityMs = System.currentTimeMillis()
    }

    /** Auto-lock timeout in minutes (0 = never). */
    var autoLockMinutes: Int
        get() = prefs.getInt("auto_lock_min", 5)
        set(value) = prefs.edit().putInt("auto_lock_min", value).apply()

    fun checkAutoLock() {
        val timeout = autoLockMinutes
        if (timeout > 0 && _state.value is VaultState.Unlocked &&
            System.currentTimeMillis() - lastActivityMs > timeout * 60_000L
        ) {
            lock()
        }
    }

    // ---- lifecycle ----

    /** Discovers Vault channels (Registry) and sets Locked/NotSetup. */
    fun refresh() {
        if (_state.value is VaultState.Unlocked) return
        scope.launch {
            runCatching {
                repository.ensureFoldersLoaded()
                val vaults = dao.vaultsForAccount(accountId())
                val real = vaults.firstOrNull { it.kind == FolderInfo.KIND_VAULT }
                if (real == null) {
                    _state.value = VaultState.NotSetup
                } else {
                    ensureWrappedKeys(real)
                    _state.value = VaultState.Locked(
                        hasDecoy = vaults.any { it.kind == FolderInfo.KIND_DECOY },
                    )
                }
            }.onFailure {
                Diagnostics.log("vault", "refresh failed: ${it.message}")
                _state.value = VaultState.Locked(hasDecoy = false, error = it.message)
            }
        }
    }

    /** On a new phone the wrapped keys come from the key-header message. */
    private suspend fun ensureWrappedKeys(vault: VaultEntity): VaultEntity {
        if (vault.wrappedPin.isNotBlank()) return vault
        val history = repository.vaultHistory(vault.chatId)
        for (message in history) {
            val header = VaultKeyHeader.decode(message.text) ?: continue
            val updated = vault.copy(
                keyMessageId = message.messageId,
                wrappedPin = header.first,
                wrappedRecovery = header.second,
            )
            dao.upsertVault(updated)
            return updated
        }
        return vault
    }

    fun lock() {
        masterKey?.fill(0)
        masterKey = null
        wrongPinCount = 0
        // Plaintext temp files must not outlive the unlocked session.
        runCatching { File(context.cacheDir, "vault-open").deleteRecursively() }
        scope.launch {
            val vaults = runCatching { dao.vaultsForAccount(accountId()) }
                .getOrDefault(emptyList())
            _state.value = if (vaults.any { it.kind == FolderInfo.KIND_VAULT }) {
                VaultState.Locked(
                    hasDecoy = vaults.any { it.kind == FolderInfo.KIND_DECOY },
                )
            } else {
                VaultState.NotSetup
            }
        }
    }

    val isUnlocked: Boolean get() = _state.value is VaultState.Unlocked

    /** Vault size for the Dashboard; null while locked (hidden). */
    val unlockedTotalBytes: Long?
        get() = (_state.value as? VaultState.Unlocked)?.totalBytes

    // ---- setup / unlock ----

    /**
     * Creates the real Vault. Returns the Recovery Key to show the
     * user ONCE (it is never stored in plaintext anywhere).
     */
    suspend fun setupVault(pin: String): String {
        require(pin.length >= 4) { "PIN must be at least 4 digits" }
        val recoveryKey = VaultCrypto.generateRecoveryKey()
        createVault(FolderInfo.KIND_VAULT, pin, recoveryKey)
        return recoveryKey
    }

    /** Creates the decoy Vault (real Vault must be unlocked). */
    suspend fun setupDecoy(pin: String) {
        val unlocked = _state.value as? VaultState.Unlocked
            ?: throw IllegalStateException("Unlock the Vault first")
        require(!unlocked.isDecoy) { "Already in the decoy Vault" }
        require(pin.length >= 4) { "PIN must be at least 4 digits" }
        // The decoy PIN must not open the real Vault.
        val real = dao.vaultForAccount(accountId(), FolderInfo.KIND_VAULT)
        if (real != null && real.wrappedPin.isNotBlank()) {
            val opensReal = runCatching {
                VaultCrypto.unwrapMasterKey(real.wrappedPin, pin)
            }.isSuccess
            require(!opensReal) { "Decoy PIN must be different from the Vault PIN" }
        }
        val recoveryKey = VaultCrypto.generateRecoveryKey()
        createVault(FolderInfo.KIND_DECOY, pin, recoveryKey, unlockAfter = false)
        setMessage("Decoy Vault created. Its PIN opens an empty Vault.")
    }

    private suspend fun createVault(
        kind: String,
        pin: String,
        recoveryKey: String,
        unlockAfter: Boolean = true,
    ) {
        val chatId = repository.createVaultChannel()
        val master = VaultCrypto.newMasterKey()
        try {
            val wrappedPin = withContext(Dispatchers.Default) {
                VaultCrypto.wrapMasterKey(master, pin)
            }
            val wrappedRecovery = withContext(Dispatchers.Default) {
                VaultCrypto.wrapMasterKey(
                    master, VaultCrypto.normalizeRecoveryKey(recoveryKey),
                )
            }
            val keyMessageId = repository.sendVaultText(
                chatId, VaultKeyHeader.encode(wrappedPin, wrappedRecovery),
            )
            dao.upsertVault(
                VaultEntity(
                    accountId = accountId(),
                    kind = kind,
                    chatId = chatId,
                    keyMessageId = keyMessageId,
                    wrappedPin = wrappedPin,
                    wrappedRecovery = wrappedRecovery,
                    createdAtMs = System.currentTimeMillis(),
                ),
            )
            repository.persistRegistryNow()
            if (unlockAfter) {
                masterKey = master.copyOf()
                activeKind = kind
                wrongPinCount = 0
                touch()
                _state.value = VaultState.Unlocked(kind, emptyList())
            }
        } finally {
            master.fill(0)
        }
    }

    /** Tries the real PIN first, then the decoy PIN. */
    suspend fun unlock(pin: String): Boolean {
        val vaults = dao.vaultsForAccount(accountId())
        for (kind in listOf(FolderInfo.KIND_VAULT, FolderInfo.KIND_DECOY)) {
            val vault = vaults.firstOrNull { it.kind == kind } ?: continue
            val withKeys = ensureWrappedKeys(vault)
            if (withKeys.wrappedPin.isBlank()) continue
            val master = withContext(Dispatchers.Default) {
                runCatching {
                    VaultCrypto.unwrapMasterKey(withKeys.wrappedPin, pin)
                }.getOrNull()
            }
            if (master != null) {
                masterKey = master
                activeKind = kind
                wrongPinCount = 0
                touch()
                loadItems(kind)
                return true
            }
        }
        wrongPinCount++
        maybeIntruderSelfie()
        _state.value = VaultState.Locked(
            hasDecoy = vaults.any { it.kind == FolderInfo.KIND_DECOY },
            error = "Wrong PIN",
        )
        return false
    }

    /** Recovery-Key unlock of the real Vault (forgot PIN path). */
    suspend fun unlockWithRecovery(recoveryKey: String): Boolean {
        val vault = dao.vaultForAccount(accountId(), FolderInfo.KIND_VAULT)
            ?: return false
        val withKeys = ensureWrappedKeys(vault)
        if (withKeys.wrappedRecovery.isBlank()) return false
        val master = withContext(Dispatchers.Default) {
            runCatching {
                VaultCrypto.unwrapMasterKey(
                    withKeys.wrappedRecovery,
                    VaultCrypto.normalizeRecoveryKey(recoveryKey),
                )
            }.getOrNull()
        } ?: run {
            _state.value = VaultState.Locked(
                hasDecoy = dao.vaultsForAccount(accountId())
                    .any { it.kind == FolderInfo.KIND_DECOY },
                error = "Wrong Recovery Key",
            )
            return false
        }
        masterKey = master
        activeKind = FolderInfo.KIND_VAULT
        wrongPinCount = 0
        touch()
        loadItems(FolderInfo.KIND_VAULT)
        setMessage("Unlocked with Recovery Key. Set a new PIN in Vault settings.")
        return true
    }

    /** Changes the PIN of the currently unlocked Vault. */
    suspend fun changePin(newPin: String) {
        require(newPin.length >= 4) { "PIN must be at least 4 digits" }
        val master = masterKey ?: throw IllegalStateException("Vault is locked")
        val vault = dao.vaultForAccount(accountId(), activeKind)
            ?: throw IllegalStateException("Vault not found")
        val wrappedPin = withContext(Dispatchers.Default) {
            VaultCrypto.wrapMasterKey(master, newPin)
        }
        val keyMessageId = repository.sendVaultText(
            vault.chatId,
            VaultKeyHeader.encode(wrappedPin, vault.wrappedRecovery),
            editMessageId = vault.keyMessageId,
        )
        dao.upsertVault(
            vault.copy(keyMessageId = keyMessageId, wrappedPin = wrappedPin),
        )
        setMessage("PIN changed.")
    }

    // ---- item loading / manifest sync ----

    private fun recordCipher(record: VaultItemRecord): String {
        val master = masterKey ?: throw IllegalStateException("Vault is locked")
        val blob = VaultCrypto.encryptBytes(
            VaultRecordCodec.encode(record).toByteArray(Charsets.UTF_8),
            master,
            aad = "record:${record.itemId}",
        )
        return Base64.encodeToString(blob, Base64.NO_WRAP)
    }

    private fun decodeRecord(entity: VaultItemEntity): VaultItemRecord? {
        val master = masterKey ?: return null
        return runCatching {
            val plain = VaultCrypto.decryptBytes(
                Base64.decode(entity.recordCipher, Base64.NO_WRAP),
                master,
                aad = "record:${entity.itemId}",
            )
            VaultRecordCodec.decode(String(plain, Charsets.UTF_8))
        }.getOrNull()
    }

    private suspend fun loadItems(kind: String) {
        val local = dao.vaultItems(accountId(), kind)
            .mapNotNull { decodeRecord(it) }
        var items = local
        // Manifest is the cross-phone truth; merge by itemId, newest wins.
        runCatching { syncFromManifest(kind, local) }
            .onSuccess { merged -> if (merged != null) items = merged }
            .onFailure {
                Diagnostics.log("vault", "manifest sync failed: ${it.message}")
            }
        _state.value = VaultState.Unlocked(
            kind = kind,
            items = items.sortedByDescending { it.meta.createdAtMs },
        )
    }

    private suspend fun syncFromManifest(
        kind: String,
        local: List<VaultItemRecord>,
    ): List<VaultItemRecord>? {
        val master = masterKey ?: return null
        val vault = dao.vaultForAccount(accountId(), kind) ?: return null
        val history = repository.vaultHistory(vault.chatId)
        val manifestMessage = history.firstOrNull {
            it.caption?.startsWith(CAPTION_MANIFEST) == true && it.tdFileId != 0
        } ?: return null
        val blob = repository.downloadVaultBlob(manifestMessage.tdFileId)
            ?: return null
        val plain = withContext(Dispatchers.IO) {
            VaultCrypto.decryptBytes(blob.readBytes(), master, aad = AAD_MANIFEST)
        }
        val remote = VaultRecordCodec.decodeManifest(String(plain, Charsets.UTF_8))
        val byId = LinkedHashMap<String, VaultItemRecord>()
        local.forEach { byId[it.itemId] = it }
        remote.forEach { record ->
            val existing = byId[record.itemId]
            if (existing == null || record.updatedAtMs >= existing.updatedAtMs) {
                byId[record.itemId] = record
            }
        }
        val merged = byId.values.toList()
        // Persist merged records locally (encrypted) for offline unlock.
        merged.forEach { record ->
            dao.upsertVaultItem(
                VaultItemEntity(
                    accountId = accountId(),
                    kind = kind,
                    itemId = record.itemId,
                    recordCipher = recordCipher(record),
                    trashedAtMs = record.trashedAtMs,
                    pending = false,
                    updatedAtMs = record.updatedAtMs,
                ),
            )
        }
        if (vault.manifestMessageId != manifestMessage.messageId) {
            dao.upsertVault(
                vault.copy(manifestMessageId = manifestMessage.messageId),
            )
        }
        return merged
    }

    /** Uploads the encrypted manifest; old manifest message is deleted. */
    private suspend fun pushManifest() {
        val master = masterKey ?: return
        val unlocked = _state.value as? VaultState.Unlocked ?: return
        val vault = dao.vaultForAccount(accountId(), activeKind) ?: return
        val records = unlocked.items
        val plain = VaultRecordCodec.encodeManifest(records)
            .toByteArray(Charsets.UTF_8)
        val blob = VaultCrypto.encryptBytes(plain, master, aad = AAD_MANIFEST)
        val temp = File(
            File(context.cacheDir, "vault-upload").apply { mkdirs() },
            "${UUID.randomUUID()}.bin",
        )
        try {
            withContext(Dispatchers.IO) { temp.writeBytes(blob) }
            val uploaded = repository.uploadVaultBlob(
                temp, vault.chatId, CAPTION_MANIFEST,
            ) ?: throw IllegalStateException("Manifest upload failed")
            val oldManifest = vault.manifestMessageId
            dao.upsertVault(vault.copy(manifestMessageId = uploaded.messageId))
            if (oldManifest != 0L && oldManifest != uploaded.messageId) {
                runCatching {
                    repository.deleteVaultMessages(vault.chatId, listOf(oldManifest))
                }
            }
        } finally {
            temp.delete()
        }
    }

    private fun setBusy(busy: Boolean, message: String? = null) {
        val current = _state.value as? VaultState.Unlocked ?: return
        _state.value = current.copy(busy = busy, message = message ?: current.message)
    }

    private fun setMessage(message: String) {
        val current = _state.value as? VaultState.Unlocked ?: return
        _state.value = current.copy(message = message)
    }

    private fun publishItems(items: List<VaultItemRecord>) {
        val current = _state.value as? VaultState.Unlocked ?: return
        _state.value = current.copy(
            items = items.sortedByDescending { it.meta.createdAtMs },
        )
    }

    private suspend fun persistRecord(record: VaultItemRecord, pending: Boolean) {
        dao.upsertVaultItem(
            VaultItemEntity(
                accountId = accountId(),
                kind = activeKind,
                itemId = record.itemId,
                recordCipher = recordCipher(record),
                trashedAtMs = record.trashedAtMs,
                pending = pending,
                updatedAtMs = record.updatedAtMs,
            ),
        )
    }

    // ---- import ----

    private data class PreparedSource(
        val file: File,
        val meta: VaultFileMeta,
        val deleteAfter: suspend () -> Boolean,
        val cleanupPlainCopy: Boolean,
    )

    /** Imports phone files picked by Uri; deletes the source after success. */
    fun importUris(uris: List<Uri>, album: String) {
        if (uris.isEmpty()) return
        scope.launch {
            setBusy(true, "Encrypting and uploading to Vault…")
            var ok = 0
            var failed = 0
            var notDeleted = 0
            for (uri in uris) {
                val prepared = runCatching { prepareUri(uri, album) }.getOrNull()
                if (prepared == null) {
                    failed++
                    continue
                }
                val imported = runCatching { importPrepared(prepared) }
                    .getOrDefault(false)
                if (imported) {
                    ok++
                    if (!runCatching { prepared.deleteAfter() }
                            .getOrDefault(false)
                    ) {
                        notDeleted++
                    }
                } else {
                    failed++
                }
                if (prepared.cleanupPlainCopy) prepared.file.delete()
            }
            setBusy(false)
            setMessage(
                buildString {
                    append("$ok file(s) moved into the Vault.")
                    if (failed > 0) append(" $failed failed (kept outside).")
                    if (notDeleted > 0) {
                        append(
                            " $notDeleted original(s) could not be deleted " +
                                "from the phone — delete them manually.",
                        )
                    }
                },
            )
        }
    }

    /** Imports local files (file manager); deletes source after success. */
    fun importLocalFiles(files: List<File>, album: String) {
        if (files.isEmpty()) return
        scope.launch {
            setBusy(true, "Encrypting and uploading to Vault…")
            var ok = 0
            var failed = 0
            for (source in files) {
                val prepared = runCatching {
                    prepareLocal(source, album, deleteSource = true)
                }.getOrNull()
                if (prepared == null) {
                    failed++
                    continue
                }
                if (runCatching { importPrepared(prepared) }.getOrDefault(false)) {
                    ok++
                    runCatching { prepared.deleteAfter() }
                } else {
                    failed++
                }
            }
            setBusy(false)
            setMessage("$ok file(s) moved into the Vault." +
                if (failed > 0) " $failed failed (kept outside)." else "")
        }
    }

    /** Moves TeleVault Gallery files into the Vault (original removed). */
    fun importTeleVaultFiles(entities: List<FileEntity>, album: String) {
        if (entities.isEmpty()) return
        scope.launch {
            setBusy(true, "Encrypting and uploading to Vault…")
            var ok = 0
            var failed = 0
            for (entity in entities) {
                val path = runCatching {
                    repository.downloadToLocal(entity)
                }.getOrNull()
                if (path == null) {
                    failed++
                    continue
                }
                val source = File(path)
                val meta = VaultFileMeta(
                    name = entity.name,
                    mimeType = entity.mimeType,
                    // Hash the downloaded bytes themselves: the index
                    // hash can be blank/stale and encryption verifies.
                    sizeBytes = source.length(),
                    sha256 = withContext(Dispatchers.IO) {
                        Hashing.sha256Hex(source)
                    },
                    createdAtMs = entity.epochSeconds * 1000,
                    album = album,
                    relativePath = entity.relativePath,
                    durationSeconds = entity.durationSeconds,
                )
                val prepared = PreparedSource(
                    file = source,
                    meta = meta,
                    deleteAfter = {
                        repository.deleteFiles(listOf(entity))
                        source.delete()
                        true
                    },
                    cleanupPlainCopy = false,
                )
                if (runCatching {
                        importPrepared(
                            prepared,
                            sourceKind = "televault",
                            sourceChatId = entity.chatId,
                            sourceMessageId = entity.messageId,
                        )
                    }.getOrDefault(false)
                ) {
                    ok++
                    runCatching { prepared.deleteAfter() }
                } else {
                    failed++
                }
            }
            setBusy(false)
            setMessage("$ok file(s) moved into the Vault." +
                if (failed > 0) " $failed failed (kept in Gallery)." else "")
        }
    }

    private suspend fun prepareUri(uri: Uri, album: String): PreparedSource? =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            var name = "file"
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.let { name = it }
                }
            }
            val mime = resolver.getType(uri) ?: "application/octet-stream"
            val originalPath = queryMediaPath(uri)
            val bucket = queryBucket(uri)
            val dir = File(context.cacheDir, "vault-import").apply { mkdirs() }
            val copy = File(dir, "${UUID.randomUUID()}.tmp")
            val input = resolver.openInputStream(uri) ?: return@withContext null
            input.use { ins ->
                copy.outputStream().use { out -> ins.copyTo(out) }
            }
            if (copy.length() <= 0) {
                copy.delete()
                return@withContext null
            }
            PreparedSource(
                file = copy,
                meta = VaultFileMeta(
                    name = name,
                    mimeType = mime,
                    sizeBytes = copy.length(),
                    sha256 = Hashing.sha256Hex(copy),
                    createdAtMs = System.currentTimeMillis(),
                    album = album.ifBlank { bucket },
                    originalPath = originalPath,
                    durationSeconds = durationOf(copy, mime, name),
                ),
                deleteAfter = {
                    // MediaStore delete may need user consent on some
                    // phones; All files access path delete is the
                    // fallback. Report honestly if both fail.
                    val byResolver = runCatching {
                        resolver.delete(uri, null, null) > 0
                    }.getOrDefault(false)
                    byResolver || (originalPath.isNotBlank() &&
                        File(originalPath).delete())
                },
                cleanupPlainCopy = true,
            )
        }

    private fun prepareLocal(
        source: File,
        album: String,
        deleteSource: Boolean,
    ): PreparedSource? {
        if (!source.isFile || source.length() <= 0) return null
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(
                source.extension.lowercase(),
            ) ?: "application/octet-stream"
        return PreparedSource(
            file = source,
            meta = VaultFileMeta(
                name = source.name,
                mimeType = mime,
                sizeBytes = source.length(),
                sha256 = Hashing.sha256Hex(source),
                createdAtMs = source.lastModified()
                    .takeIf { it > 0 } ?: System.currentTimeMillis(),
                album = album.ifBlank { source.parentFile?.name ?: "" },
                originalPath = source.absolutePath,
                durationSeconds = durationOf(source, mime, source.name),
            ),
            deleteAfter = { if (deleteSource) source.delete() else true },
            cleanupPlainCopy = false,
        )
    }

    private fun queryMediaPath(uri: Uri): String = runCatching {
        context.contentResolver.query(
            uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        } ?: ""
    }.getOrDefault("")

    private fun queryBucket(uri: Uri): String = runCatching {
        context.contentResolver.query(
            uri, arrayOf(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME),
            null, null, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        } ?: ""
    }.getOrDefault("")

    private fun durationOf(file: File, mime: String, name: String): Int {
        if (mediaKindOf(mime, name) != MediaKind.Video) return 0
        return runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                (retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION,
                )?.toLongOrNull() ?: 0L).let { (it / 1000).toInt() }
            } finally {
                retriever.release()
            }
        }.getOrDefault(0)
    }

    /**
     * Encrypt -> upload blob (+ encrypted thumbnail) -> record ->
     * manifest. The source is deleted by the caller ONLY after this
     * returns true, so a failed upload never loses the file.
     */
    private suspend fun importPrepared(
        prepared: PreparedSource,
        sourceKind: String = "phone",
        sourceChatId: Long = 0,
        sourceMessageId: Long = 0,
    ): Boolean {
        val master = masterKey ?: return false
        val vault = dao.vaultForAccount(accountId(), activeKind) ?: return false
        val itemId = UUID.randomUUID().toString()
        val pendingDir = File(context.filesDir, "vault-pending")
            .apply { mkdirs() }
        val encrypted = File(pendingDir, "$activeKind-$itemId.bin")
        withContext(Dispatchers.IO) {
            prepared.file.inputStream().use { input ->
                encrypted.outputStream().use { output ->
                    VaultCrypto.encryptStream(input, output, master, prepared.meta)
                }
            }
        }
        val encryptedSha = withContext(Dispatchers.IO) {
            Hashing.sha256Hex(encrypted)
        }
        var record = VaultItemRecord(
            itemId = itemId,
            meta = prepared.meta,
            encryptedSize = encrypted.length(),
            encryptedSha256 = encryptedSha,
            updatedAtMs = System.currentTimeMillis(),
            sourceKind = sourceKind,
            sourceChatId = sourceChatId,
            sourceMessageId = sourceMessageId,
        )
        // Pending record first: a kill mid-upload leaves a resumable
        // item instead of an orphan blob.
        persistRecord(record, pending = true)
        publishItems(currentItems() + record)
        val uploaded = uploadEncryptedBlob(record, encrypted, vault.chatId)
        if (uploaded == null) {
            setMessage(
                "Upload paused/failed — \"${prepared.meta.name}\" is kept " +
                    "as a pending Vault item; tap Resume to finish.",
            )
            return false
        }
        record = uploaded
        // Encrypted thumbnail (best effort; never blocks the import).
        record = uploadThumbnail(record, prepared)
        persistRecord(record, pending = false)
        dao.deleteVaultParts(accountId(), activeKind, itemId)
        publishItems(
            currentItems().map { if (it.itemId == itemId) record else it },
        )
        pushManifest()
        encrypted.delete()
        touch()
        return true
    }

    private fun currentItems(): List<VaultItemRecord> =
        (_state.value as? VaultState.Unlocked)?.items ?: emptyList()

    /** Single blob or split parts; returns the completed record. */
    private suspend fun uploadEncryptedBlob(
        record: VaultItemRecord,
        encrypted: File,
        chatId: Long,
    ): VaultItemRecord? {
        val threshold = repository.splitThresholdBytes
        if (encrypted.length() <= threshold) {
            val uploaded = repository.uploadVaultBlob(
                encrypted, chatId, "$CAPTION_ITEM${record.itemId}",
            ) ?: return null
            return record.copy(
                messageId = uploaded.messageId,
                tdFileId = uploaded.fileId,
                parts = emptyList(),
                updatedAtMs = System.currentTimeMillis(),
            )
        }
        val plan = SplitLogic.plan(encrypted.length(), threshold)
        val doneParts = dao.vaultParts(accountId(), activeKind, record.itemId)
            .associateBy { it.partIndex }
        val refs = ArrayList<VaultPartRef>()
        for (part in plan) {
            val existing = doneParts[part.index]
            if (existing != null) {
                refs += VaultPartRef(
                    part.index, plan.size, existing.messageId,
                    existing.tdFileId, existing.partSizeBytes, "",
                )
                continue
            }
            val partFile = File(
                File(context.cacheDir, "vault-parts").apply { mkdirs() },
                "${record.itemId}-${part.index}.bin",
            )
            val created = withContext(Dispatchers.IO) {
                repository.createPartFileFrom(encrypted, part, partFile)
            } ?: return null
            val uploaded = repository.uploadVaultBlob(
                partFile, chatId,
                "$CAPTION_PART${record.itemId}:${part.index}/${plan.size}",
            )
            partFile.delete()
            if (uploaded == null) return null
            dao.upsertVaultPart(
                VaultPartEntity(
                    accountId = accountId(),
                    kind = activeKind,
                    itemId = record.itemId,
                    partIndex = part.index,
                    totalParts = plan.size,
                    messageId = uploaded.messageId,
                    tdFileId = uploaded.fileId,
                    partSizeBytes = part.length,
                ),
            )
            refs += VaultPartRef(
                part.index, plan.size, uploaded.messageId,
                uploaded.fileId, part.length, created.second,
            )
        }
        return record.copy(
            messageId = 0,
            tdFileId = 0,
            parts = refs.sortedBy { it.partIndex },
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    /** Resumes a pending (interrupted) import. */
    fun resumePending(record: VaultItemRecord) {
        scope.launch {
            setBusy(true, "Resuming Vault upload…")
            val vault = dao.vaultForAccount(accountId(), activeKind)
            val encrypted = File(
                File(context.filesDir, "vault-pending"),
                "$activeKind-${record.itemId}.bin",
            )
            if (vault == null || !encrypted.exists()) {
                setBusy(false)
                setMessage("Pending file is missing; import it again.")
                return@launch
            }
            val uploaded = uploadEncryptedBlob(record, encrypted, vault.chatId)
            if (uploaded == null) {
                setBusy(false)
                setMessage("Resume did not finish; tap Resume again.")
                return@launch
            }
            persistRecord(uploaded, pending = false)
            dao.deleteVaultParts(accountId(), activeKind, record.itemId)
            publishItems(
                currentItems().map {
                    if (it.itemId == record.itemId) uploaded else it
                },
            )
            runCatching { pushManifest() }
            encrypted.delete()
            setBusy(false)
            setMessage("Vault upload finished.")
        }
    }

    private suspend fun uploadThumbnail(
        record: VaultItemRecord,
        prepared: PreparedSource,
    ): VaultItemRecord {
        val master = masterKey ?: return record
        val kind = mediaKindOf(record.meta.mimeType, record.meta.name)
        if (kind == MediaKind.File) return record
        return runCatching {
            val generated = withContext(Dispatchers.IO) {
                Thumbnails.generate(
                    context, prepared.file, record.meta.sha256,
                    record.meta.mimeType, record.meta.name,
                )
            } ?: return record
            val plainThumb = withContext(Dispatchers.IO) {
                generated.file.readBytes()
            }
            // The plain thumbnail cache copy must not linger: it is a
            // picture of a Vault file outside the Vault.
            generated.file.delete()
            val blob = VaultCrypto.encryptBytes(
                plainThumb, master, aad = "thumb:${record.itemId}",
            )
            val temp = File(
                File(context.cacheDir, "vault-upload").apply { mkdirs() },
                "${UUID.randomUUID()}.bin",
            )
            try {
                withContext(Dispatchers.IO) { temp.writeBytes(blob) }
                val vault = dao.vaultForAccount(accountId(), activeKind)
                    ?: return record
                val uploaded = repository.uploadVaultBlob(
                    temp, vault.chatId, "$CAPTION_THUMB${record.itemId}",
                ) ?: return record
                record.copy(
                    thumbMessageId = uploaded.messageId,
                    thumbTdFileId = uploaded.fileId,
                    thumbSha256 = withContext(Dispatchers.IO) {
                        Hashing.sha256Hex(temp)
                    },
                )
            } finally {
                temp.delete()
            }
        }.getOrDefault(record)
    }

    // ---- download / open / export ----

    /**
     * Local copy of the encrypted blob (joined when split), verified
     * against the blob hash. Caller deletes it when done. The plain
     * content is never written for photo/video viewing.
     */
    suspend fun encryptedLocalCopy(record: VaultItemRecord): File? {
        val dir = File(context.cacheDir, "vault-enc").apply { mkdirs() }
        val target = File(dir, "${record.itemId}.bin")
        if (target.exists() && target.length() == record.encryptedSize) {
            val ok = withContext(Dispatchers.IO) {
                Hashing.sha256Hex(target)
                    .equals(record.encryptedSha256, true)
            }
            if (ok) return target
            target.delete()
        }
        if (!record.isSplit) {
            val blob = repository.downloadVaultBlob(
                record.tdFileId, record.encryptedSha256,
            ) ?: return null
            withContext(Dispatchers.IO) {
                blob.inputStream().use { input ->
                    target.outputStream().use { out -> input.copyTo(out) }
                }
            }
            return target
        }
        val parts = record.parts.sortedBy { it.partIndex }
        if (parts.size != (parts.firstOrNull()?.totalParts ?: 0)) return null
        val partFiles = ArrayList<File>()
        for (part in parts) {
            val blob = repository.downloadVaultBlob(part.tdFileId, part.sha256)
                ?: return null
            partFiles += blob
        }
        withContext(Dispatchers.IO) {
            target.outputStream().use { out ->
                for (partFile in partFiles) {
                    partFile.inputStream().use { input -> input.copyTo(out) }
                }
            }
        }
        val ok = withContext(Dispatchers.IO) {
            target.length() == record.encryptedSize &&
                Hashing.sha256Hex(target).equals(record.encryptedSha256, true)
        }
        if (!ok) {
            target.delete()
            return null
        }
        return target
    }

    /** Decrypted thumbnail bitmap, or null (documents / not ready). */
    suspend fun thumbnail(record: VaultItemRecord): Bitmap? {
        val master = masterKey ?: return null
        if (record.thumbTdFileId == 0) return null
        val blob = repository.downloadVaultBlob(
            record.thumbTdFileId, record.thumbSha256,
        ) ?: return null
        return runCatching {
            val plain = withContext(Dispatchers.IO) {
                VaultCrypto.decryptBytes(
                    blob.readBytes(), master, aad = "thumb:${record.itemId}",
                )
            }
            BitmapFactory.decodeByteArray(plain, 0, plain.size)
        }.getOrNull()
    }

    /**
     * Decrypts to a short-lived cache file for opening a document in
     * another app. Deleted on lock; the other app may keep its own
     * copy, which the UI warns about.
     */
    suspend fun decryptToTemp(record: VaultItemRecord): File? {
        val master = masterKey ?: return null
        val encrypted = encryptedLocalCopy(record) ?: return null
        val dir = File(context.cacheDir, "vault-open").apply { mkdirs() }
        val safeName = record.meta.name.replace(Regex("[/\\\\]"), "_")
        val target = File(dir, safeName)
        return runCatching {
            withContext(Dispatchers.IO) {
                encrypted.inputStream().use { input ->
                    target.outputStream().use { out ->
                        VaultCrypto.decryptStream(input, out, master)
                    }
                }
            }
            touch()
            target
        }.getOrNull()
    }

    /**
     * Moves/copies a file OUT of the Vault. Decrypts to its original
     * path when possible, else Pictures/TeleVault (media) or
     * Download/TeleVault. With [removeFromVault] the encrypted blob
     * is deleted only after the plain file is safely written and
     * hash-verified.
     */
    fun exportItem(record: VaultItemRecord, removeFromVault: Boolean) {
        scope.launch {
            setBusy(true, "Decrypting…")
            val result = runCatching {
                exportItemNow(record, removeFromVault)
            }
            setBusy(false)
            setMessage(
                result.getOrElse {
                    "Export failed: ${it.message ?: "unknown error"}"
                },
            )
        }
    }

    private suspend fun exportItemNow(
        record: VaultItemRecord,
        removeFromVault: Boolean,
    ): String {
        val master = masterKey ?: throw IllegalStateException("Vault is locked")
        val encrypted = encryptedLocalCopy(record)
            ?: throw IllegalStateException("download failed")
        val target = exportTarget(record)
        withContext(Dispatchers.IO) {
            target.parentFile?.mkdirs()
            encrypted.inputStream().use { input ->
                target.outputStream().use { out ->
                    VaultCrypto.decryptStream(input, out, master)
                }
            }
            val sha = Hashing.sha256Hex(target)
            check(sha.equals(record.meta.sha256, true)) {
                "decrypted file hash mismatch"
            }
            if (record.meta.createdAtMs > 0) {
                target.setLastModified(record.meta.createdAtMs)
            }
        }
        MediaScannerConnection.scanFile(
            context, arrayOf(target.absolutePath),
            arrayOf(record.meta.mimeType), null,
        )
        if (removeFromVault) {
            deleteRecordEverywhere(record)
            pushManifest()
            return "Moved out to ${target.parentFile?.name}/${target.name}"
        }
        return "Exported a copy to ${target.parentFile?.name}/${target.name}"
    }

    private fun exportTarget(record: VaultItemRecord): File {
        val original = record.meta.originalPath
        if (original.isNotBlank()) {
            val file = File(original)
            val parent = file.parentFile
            if (parent != null && (parent.exists() || parent.mkdirs()) &&
                parent.canWrite() && !file.exists()
            ) {
                return file
            }
        }
        val kind = mediaKindOf(record.meta.mimeType, record.meta.name)
        val base = if (kind == MediaKind.File) {
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS,
            )
        } else {
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES,
            )
        }
        val dir = File(base, "TeleVault").apply { mkdirs() }
        var candidate = File(dir, record.meta.name)
        var counter = 1
        while (candidate.exists()) {
            val stem = record.meta.name.substringBeforeLast(".", record.meta.name)
            val ext = record.meta.name.substringAfterLast(".", "")
            candidate = File(
                dir,
                if (ext.isBlank()) "$stem ($counter)" else "$stem ($counter).$ext",
            )
            counter++
        }
        return candidate
    }

    // ---- trash / delete / rename ----

    fun setTrashed(records: List<VaultItemRecord>, trashed: Boolean) {
        scope.launch {
            val now = System.currentTimeMillis()
            val updated = currentItems().map { item ->
                if (records.any { it.itemId == item.itemId }) {
                    item.copy(
                        trashedAtMs = if (trashed) now else 0,
                        updatedAtMs = now,
                    )
                } else {
                    item
                }
            }
            updated.filter { item ->
                records.any { it.itemId == item.itemId }
            }.forEach { persistRecord(it, pending = isPending(it)) }
            publishItems(updated)
            runCatching { pushManifest() }
            setMessage(
                if (trashed) {
                    "${records.size} file(s) moved to Vault Trash."
                } else {
                    "${records.size} file(s) restored."
                },
            )
        }
    }

    private suspend fun isPending(record: VaultItemRecord): Boolean =
        record.messageId == 0L && record.parts.isEmpty()

    /** Permanent delete: blobs, thumbnail, record, pending file. */
    fun deletePermanently(records: List<VaultItemRecord>) {
        scope.launch {
            setBusy(true, "Deleting…")
            for (record in records) {
                runCatching { deleteRecordEverywhere(record) }
            }
            runCatching { pushManifest() }
            setBusy(false)
            setMessage("${records.size} file(s) deleted permanently.")
        }
    }

    private suspend fun deleteRecordEverywhere(record: VaultItemRecord) {
        val vault = dao.vaultForAccount(accountId(), activeKind)
        if (vault != null && record.allMessageIds.isNotEmpty()) {
            repository.deleteVaultMessages(vault.chatId, record.allMessageIds)
        }
        dao.deleteVaultItem(accountId(), activeKind, record.itemId)
        dao.deleteVaultParts(accountId(), activeKind, record.itemId)
        File(
            File(context.filesDir, "vault-pending"),
            "$activeKind-${record.itemId}.bin",
        ).delete()
        File(
            File(context.cacheDir, "vault-enc"), "${record.itemId}.bin",
        ).delete()
        publishItems(currentItems().filter { it.itemId != record.itemId })
    }

    /** Vault Trash older than 30 days is purged on unlock. */
    fun purgeExpiredTrash() {
        val unlocked = _state.value as? VaultState.Unlocked ?: return
        val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        val expired = unlocked.trashedItems.filter { it.trashedAtMs < cutoff }
        if (expired.isNotEmpty()) deletePermanently(expired)
    }

    fun rename(record: VaultItemRecord, newName: String, newAlbum: String) {
        scope.launch {
            val updated = record.copy(
                meta = record.meta.copy(
                    name = newName.ifBlank { record.meta.name },
                    album = newAlbum,
                ),
                updatedAtMs = System.currentTimeMillis(),
            )
            persistRecord(updated, pending = isPending(updated))
            publishItems(
                currentItems().map {
                    if (it.itemId == record.itemId) updated else it
                },
            )
            runCatching { pushManifest() }
            setMessage("Updated.")
        }
    }

    // ---- fingerprint ----

    private fun biometricAlias(kind: String) =
        "televault-vault-bio-${accountId()}-$kind"

    private fun biometricPref(kind: String) =
        "bio_wrap_${accountId()}_$kind"

    fun biometricEnabled(kind: String = FolderInfo.KIND_VAULT): Boolean =
        prefs.getString(biometricPref(kind), null) != null

    /**
     * Cipher for enabling fingerprint unlock of the current Vault.
     * The UI runs BiometricPrompt with this CryptoObject, then calls
     * [storeBiometricWrap]. Null when unavailable.
     */
    fun biometricEncryptCipher(): Cipher? = runCatching {
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
        )
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                biometricAlias(activeKind),
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true)
                .build(),
        )
        val key = keyGenerator.generateKey()
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key)
        }
    }.getOrNull()

    fun storeBiometricWrap(cipher: Cipher): Boolean {
        val master = masterKey ?: return false
        return runCatching {
            val wrapped = cipher.iv + cipher.doFinal(master)
            prefs.edit()
                .putString(
                    biometricPref(activeKind),
                    Base64.encodeToString(wrapped, Base64.NO_WRAP),
                )
                .apply()
            setMessage("Fingerprint unlock is on for this Vault.")
            true
        }.getOrDefault(false)
    }

    fun disableBiometric() {
        prefs.edit().remove(biometricPref(activeKind)).apply()
        runCatching {
            val keyStore = KeyStore.getInstance("AndroidKeyStore")
            keyStore.load(null)
            keyStore.deleteEntry(biometricAlias(activeKind))
        }
        setMessage("Fingerprint unlock is off.")
    }

    /**
     * Cipher for fingerprint unlock (real Vault first, then decoy).
     * Returns kind to cipher; UI prompts, then [unlockWithBiometric].
     */
    fun biometricDecryptCipher(): Pair<String, Cipher>? {
        for (kind in listOf(FolderInfo.KIND_VAULT, FolderInfo.KIND_DECOY)) {
            val stored = prefs.getString(biometricPref(kind), null) ?: continue
            val blob = runCatching {
                Base64.decode(stored, Base64.NO_WRAP)
            }.getOrNull() ?: continue
            if (blob.size <= 12) continue
            val cipher = runCatching {
                val keyStore = KeyStore.getInstance("AndroidKeyStore")
                keyStore.load(null)
                val key = keyStore.getKey(biometricAlias(kind), null)
                    as? SecretKey ?: return@runCatching null
                Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(
                        Cipher.DECRYPT_MODE, key,
                        GCMParameterSpec(128, blob.copyOfRange(0, 12)),
                    )
                }
            }.getOrNull() ?: continue
            return kind to cipher
        }
        return null
    }

    suspend fun unlockWithBiometric(kind: String, cipher: Cipher): Boolean {
        val stored = prefs.getString(biometricPref(kind), null) ?: return false
        val blob = Base64.decode(stored, Base64.NO_WRAP)
        val master = runCatching {
            cipher.doFinal(blob.copyOfRange(12, blob.size))
        }.getOrNull() ?: run {
            // Enrollment changed / key invalidated: clear the slot,
            // PIN still works.
            prefs.edit().remove(biometricPref(kind)).apply()
            return false
        }
        masterKey = master
        activeKind = kind
        wrongPinCount = 0
        touch()
        loadItems(kind)
        return true
    }

    // ---- intruder selfie ----

    var intruderEnabled: Boolean
        get() = prefs.getBoolean("intruder_${accountId()}", false)
        set(value) = prefs.edit()
            .putBoolean("intruder_${accountId()}", value).apply()

    private fun maybeIntruderSelfie() {
        if (wrongPinCount < 3 || !intruderEnabled) return
        if (context.checkSelfPermission(android.Manifest.permission.CAMERA) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        IntruderCamera.captureFrontPhoto(context) { jpeg ->
            if (jpeg != null) storeIntruderPhoto(jpeg)
        }
    }

    private fun intruderKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
        keyStore.load(null)
        (keyStore.getKey(INTRUDER_ALIAS, null) as? SecretKey)?.let { return it }
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
        )
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                INTRUDER_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return keyGenerator.generateKey()
    }

    private fun intruderDir(): File =
        File(context.filesDir, "intruder/${accountId()}").apply { mkdirs() }

    private fun storeIntruderPhoto(jpeg: ByteArray) {
        runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, intruderKey())
            val blob = cipher.iv + cipher.doFinal(jpeg)
            File(intruderDir(), "${System.currentTimeMillis()}.bin")
                .writeBytes(blob)
            // Keep only the newest 20.
            intruderDir().listFiles()?.sortedBy { it.name }
                ?.dropLast(20)?.forEach { it.delete() }
        }
    }

    /** Intruder photos (newest first) — real Vault only, never decoy. */
    fun intruderPhotos(): List<Pair<Long, Bitmap>> {
        val unlocked = _state.value as? VaultState.Unlocked ?: return emptyList()
        if (unlocked.isDecoy) return emptyList()
        return intruderDir().listFiles()
            ?.sortedByDescending { it.name }
            ?.mapNotNull { file ->
                runCatching {
                    val blob = file.readBytes()
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(
                        Cipher.DECRYPT_MODE, intruderKey(),
                        GCMParameterSpec(128, blob.copyOfRange(0, 12)),
                    )
                    val jpeg = cipher.doFinal(blob.copyOfRange(12, blob.size))
                    val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                    val at = file.nameWithoutExtension.toLongOrNull() ?: 0L
                    if (bitmap != null) at to bitmap else null
                }.getOrNull()
            }
            ?: emptyList()
    }

    fun deleteIntruderPhotos() {
        intruderDir().listFiles()?.forEach { it.delete() }
        setMessage("Intruder photos deleted.")
    }

    /**
     * Random-access decryptor over the local encrypted copy, for
     * streaming-decrypt video playback. No plaintext file is made.
     * Caller closes it.
     */
    suspend fun openDecryptor(record: VaultItemRecord): VaultDecryptor? {
        val master = masterKey ?: return null
        val encrypted = encryptedLocalCopy(record) ?: return null
        return runCatching {
            withContext(Dispatchers.IO) { VaultDecryptor(encrypted, master) }
        }.getOrNull()
    }

    /** Full-size photo decrypted in memory (sampled for huge images). */
    suspend fun decryptPhotoBitmap(record: VaultItemRecord): Bitmap? {
        val decryptor = openDecryptor(record) ?: return null
        return runCatching {
            withContext(Dispatchers.IO) {
                decryptor.use { dec ->
                    val bytes = ByteArray(dec.length.toInt())
                    var read = 0
                    while (read < bytes.size) {
                        val n = dec.readAt(
                            read.toLong(), bytes, read, bytes.size - read,
                        )
                        if (n <= 0) break
                        read += n
                    }
                    val bounds = BitmapFactory.Options()
                        .apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, read, bounds)
                    var sample = 1
                    while (bounds.outWidth / sample > 2048 ||
                        bounds.outHeight / sample > 2048
                    ) {
                        sample *= 2
                    }
                    BitmapFactory.decodeByteArray(
                        bytes, 0, read,
                        BitmapFactory.Options().apply { inSampleSize = sample },
                    )
                }
            }
        }.getOrNull()
    }

    companion object {
        const val CAPTION_ITEM = "tvv1:item:"
        const val CAPTION_PART = "tvv1:part:"
        const val CAPTION_THUMB = "tvv1:thumb:"
        const val CAPTION_MANIFEST = "tvv1:manifest"
        private const val AAD_MANIFEST = "manifest"
        private const val INTRUDER_ALIAS = "televault-intruder"
    }
}
