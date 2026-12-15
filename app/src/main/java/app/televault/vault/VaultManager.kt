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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    /**
     * A freshly created Recovery Key waiting to be shown to the user.
     * Held here, not in a composable: setup flips [state] to Unlocked,
     * which removes the setup screen from composition — a key kept in
     * that screen's local state was lost before its dialog could show
     * (the 0.4.0 bug where no Recovery Key ever appeared). The Vault
     * tab shows this as a mandatory save dialog over any state until
     * [consumePendingRecoveryKey] is called. Never persisted.
     */
    private val _pendingRecoveryKey = MutableStateFlow<String?>(null)
    val pendingRecoveryKey: StateFlow<String?> =
        _pendingRecoveryKey.asStateFlow()

    fun consumePendingRecoveryKey() {
        _pendingRecoveryKey.value = null
    }

    private var masterKey: ByteArray? = null
    private var activeKind: String = FolderInfo.KIND_VAULT
    /** Account the unlocked session belongs to (snapshot at unlock). */
    @Volatile private var sessionAccountId: String? = null
    /** True when this session was opened with the Recovery Key. */
    @Volatile private var unlockedViaRecovery = false
    /** Serializes setup/unlock/PIN-change (no double Argon2 races). */
    private val authMutex = Mutex()
    /** Serializes item mutations (trash/rename/delete publish). */
    private val itemMutex = Mutex()
    /** Open decryptors, closed on lock so playback cannot continue. */
    private val activeDecryptors =
        java.util.Collections.synchronizedSet(mutableSetOf<VaultDecryptor>())
    /** Records that failed to decode; blocks manifest overwrite. */
    @Volatile private var decodeFailures = 0
    /** Deletion tombstones for the active Vault (itemId -> deletedAt). */
    @Volatile private var tombstones: Map<String, Long> = emptyMap()
    @Volatile private var lastActivityMs = System.currentTimeMillis()


    private fun accountId(): String {
        sessionAccountId?.let { return it }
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

    private fun wrongPinCount(): Int =
        prefs.getInt("wrong_pin_${accountId()}", 0)

    private fun recordWrongPin(): Int {
        val next = wrongPinCount() + 1
        prefs.edit().putInt("wrong_pin_${accountId()}", next).apply()
        return next
    }

    private fun clearWrongPins() {
        prefs.edit().remove("wrong_pin_${accountId()}").apply()
    }

    /** Growing delay after repeated wrong PINs (brute-force brake). */
    private suspend fun wrongPinDelay() {
        val count = wrongPinCount()
        if (count >= 5) {
            kotlinx.coroutines.delay(
                minOf((count - 4) * 5_000L, 60_000L),
            )
        }
    }

    /** Auto-lock timeout in minutes (0 = never). */
    var autoLockMinutes: Int
        get() = prefs.getInt("auto_lock_min", 5)
        set(value) = prefs.edit().putInt("auto_lock_min", value).apply()

    fun checkAutoLock() {
        // Never auto-lock out from under an open system picker /
        // document viewer (see beginExternalFlow).
        if (System.currentTimeMillis() < externalGraceUntilMs) return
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
                // An unlock may have completed while we were loading;
                // never stomp Unlocked back to Locked/NotSetup.
                if (_state.value is VaultState.Unlocked) return@launch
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
                if (_state.value !is VaultState.Unlocked) {
                    val hasDecoy = (_state.value as? VaultState.Locked)
                        ?.hasDecoy ?: false
                    _state.value = VaultState.Locked(
                        hasDecoy = hasDecoy, error = it.message,
                    )
                }
            }
        }
    }

    /**
     * Wrapped keys come from the key-header message. Also re-syncs
     * when local keys exist, so a PIN/Recovery-Key rotation done on
     * another phone takes effect here (old PIN/key stop working).
     * Offline/history failure keeps the local copy.
     */
    private suspend fun ensureWrappedKeys(vault: VaultEntity): VaultEntity {
        val history = runCatching { repository.vaultHistory(vault.chatId) }
            .getOrDefault(emptyList())
        if (history.isEmpty()) return vault
        val preferred = history.firstOrNull {
            it.messageId == vault.keyMessageId &&
                VaultKeyHeader.decode(it.text) != null
        } ?: history.firstOrNull { VaultKeyHeader.decode(it.text) != null }
            ?: return vault
        val header = VaultKeyHeader.decode(preferred.text) ?: return vault
        if (header.first == vault.wrappedPin &&
            header.second == vault.wrappedRecovery &&
            preferred.messageId == vault.keyMessageId
        ) {
            return vault
        }
        val updated = vault.copy(
            keyMessageId = preferred.messageId,
            wrappedPin = header.first,
            wrappedRecovery = header.second,
        )
        dao.upsertVault(updated)
        return updated
    }

    /**
     * External-flow grace: opening the system file picker, a
     * permission dialog or another app to view a document sends
     * this app to the background, which normally locks the Vault
     * (MainActivity.onStop). Without grace the picker return landed
     * on a locked Vault and the import silently failed — it looked
     * like the app had kicked the user out. UI calls
     * [beginExternalFlow] right before launching and
     * [endExternalFlow] in the result callback; background lock is
     * skipped for up to [EXTERNAL_GRACE_MS] so a picker abandoned
     * to the home screen still locks soon after.
     */
    @Volatile private var externalGraceUntilMs = 0L

    /** Serializes manifest uploads (concurrent import/export/rename). */
    private val manifestMutex = Mutex()

    fun beginExternalFlow() {
        externalGraceUntilMs = System.currentTimeMillis() + EXTERNAL_GRACE_MS
        touch()
    }

    fun endExternalFlow() {
        externalGraceUntilMs = 0L
        touch()
    }

    /** Background lock, respecting an in-flight external picker. */
    fun lockOnBackground() {
        if (System.currentTimeMillis() < externalGraceUntilMs) return
        lock()
    }

    fun lock() {
        masterKey?.fill(0)
        masterKey = null
        sessionAccountId = null
        unlockedViaRecovery = false
        externalGraceUntilMs = 0L
        // A Recovery Key dialog must not survive into the locked
        // screen; a lost key can be regenerated in Vault Settings.
        _pendingRecoveryKey.value = null
        synchronized(activeDecryptors) {
            activeDecryptors.forEach { runCatching { it.close() } }
            activeDecryptors.clear()
        }
        // Plaintext temp files must not outlive the unlocked session.
        runCatching { File(context.cacheDir, "vault-open").deleteRecursively() }
        runCatching { File(context.cacheDir, "vault-import").deleteRecursively() }
        scope.launch {
            val vaults = runCatching { dao.vaultsForAccount(accountId()) }
                .getOrDefault(emptyList())
            // A fast re-unlock may have finished meanwhile.
            if (_state.value is VaultState.Unlocked && masterKey != null) {
                return@launch
            }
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
    private fun requireValidPin(pin: String) {
        require(pin.length in 4..12 && pin.all { it.isDigit() }) {
            "PIN must be 4-12 digits"
        }
    }

    suspend fun setupVault(pin: String): String = authMutex.withLock {
        requireValidPin(pin)
        // Never overwrite an existing Vault: that would orphan its
        // channel and every file in it.
        require(
            dao.vaultForAccount(accountId(), FolderInfo.KIND_VAULT) == null,
        ) { "Vault already exists — unlock it instead" }
        val recoveryKey = VaultCrypto.generateRecoveryKey()
        createVault(FolderInfo.KIND_VAULT, pin, recoveryKey)
        // createVault already switched state to Unlocked; park the key
        // where the UI overlay will show it over the unlocked Vault.
        _pendingRecoveryKey.value = recoveryKey
        recoveryKey
    }

    /** Creates the decoy Vault (real Vault must be unlocked). */
    suspend fun setupDecoy(pin: String) = authMutex.withLock {
        val unlocked = _state.value as? VaultState.Unlocked
            ?: throw IllegalStateException("Unlock the Vault first")
        require(!unlocked.isDecoy) { "Already in the decoy Vault" }
        requireValidPin(pin)
        require(
            dao.vaultForAccount(accountId(), FolderInfo.KIND_DECOY) == null,
        ) { "Decoy Vault already exists" }
        // The decoy PIN must not open the real Vault.
        val real = dao.vaultForAccount(accountId(), FolderInfo.KIND_VAULT)
            ?.let { ensureWrappedKeys(it) }
        if (real != null && real.wrappedPin.isNotBlank()) {
            val opensReal = withContext(Dispatchers.Default) {
                runCatching {
                    VaultCrypto.unwrapMasterKey(real.wrappedPin, pin)
                }.isSuccess
            }
            require(!opensReal) { "Decoy PIN must be different from the Vault PIN" }
        }
        val recoveryKey = VaultCrypto.generateRecoveryKey()
        createVault(FolderInfo.KIND_DECOY, pin, recoveryKey, unlockAfter = false)
        _pendingRecoveryKey.value = recoveryKey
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
                sessionAccountId = accountId()
                unlockedViaRecovery = false
                clearWrongPins()
                touch()
                _state.value = VaultState.Unlocked(kind, emptyList())
            }
        } finally {
            master.fill(0)
        }
    }

    /** Tries the real PIN first, then the decoy PIN. */
    suspend fun unlock(pin: String): Boolean = authMutex.withLock {
        if (_state.value is VaultState.Unlocked) return@withLock true
        wrongPinDelay()
        val vaults = dao.vaultsForAccount(accountId())
        for (kind in listOf(FolderInfo.KIND_VAULT, FolderInfo.KIND_DECOY)) {
            val vault = vaults.firstOrNull { it.kind == kind } ?: continue
            val withKeys = runCatching { ensureWrappedKeys(vault) }
                .getOrDefault(vault)
            if (withKeys.wrappedPin.isBlank()) continue
            val master = withContext(Dispatchers.Default) {
                runCatching {
                    VaultCrypto.unwrapMasterKey(withKeys.wrappedPin, pin)
                }.getOrNull()
            }
            if (master != null) {
                return@withLock finishUnlock(kind, master, viaRecovery = false)
            }
        }
        val count = recordWrongPin()
        if (count >= 3) maybeIntruderSelfie()
        _state.value = VaultState.Locked(
            hasDecoy = vaults.any { it.kind == FolderInfo.KIND_DECOY },
            error = "Wrong PIN",
        )
        false
    }

    /** Recovery-Key unlock; tries the real Vault, then the decoy. */
    suspend fun unlockWithRecovery(recoveryKey: String): Boolean =
        authMutex.withLock {
            if (_state.value is VaultState.Unlocked) return@withLock true
            wrongPinDelay()
            val vaults = dao.vaultsForAccount(accountId())
            for (kind in listOf(FolderInfo.KIND_VAULT, FolderInfo.KIND_DECOY)) {
                val vault = vaults.firstOrNull { it.kind == kind } ?: continue
                val withKeys = runCatching { ensureWrappedKeys(vault) }
                    .getOrDefault(vault)
                if (withKeys.wrappedRecovery.isBlank()) continue
                val master = withContext(Dispatchers.Default) {
                    runCatching {
                        VaultCrypto.unwrapMasterKey(
                            withKeys.wrappedRecovery,
                            VaultCrypto.normalizeRecoveryKey(recoveryKey),
                        )
                    }.getOrNull()
                }
                if (master != null) {
                    val ok = finishUnlock(kind, master, viaRecovery = true)
                    if (ok) {
                        setMessage(
                            "Unlocked with Recovery Key. Set a new PIN " +
                                "in Vault settings.",
                        )
                    }
                    return@withLock ok
                }
            }
            recordWrongPin()
            _state.value = VaultState.Locked(
                hasDecoy = vaults.any { it.kind == FolderInfo.KIND_DECOY },
                error = "Wrong Recovery Key",
            )
            false
        }

    /**
     * Atomically enters the unlocked session; on any failure the
     * master key is wiped and the Vault stays Locked with an error.
     */
    private suspend fun finishUnlock(
        kind: String,
        master: ByteArray,
        viaRecovery: Boolean,
    ): Boolean {
        masterKey = master
        activeKind = kind
        sessionAccountId = accountId()
        unlockedViaRecovery = viaRecovery
        return try {
            loadItems(kind)
            if (_state.value !is VaultState.Unlocked) {
                throw IllegalStateException("Vault load failed")
            }
            clearWrongPins()
            touch()
            true
        } catch (e: Exception) {
            master.fill(0)
            masterKey = null
            sessionAccountId = null
            unlockedViaRecovery = false
            _state.value = VaultState.Locked(
                hasDecoy = runCatching {
                    dao.vaultsForAccount(accountId())
                        .any { it.kind == FolderInfo.KIND_DECOY }
                }.getOrDefault(false),
                error = "Could not open Vault: ${e.message}",
            )
            false
        }
    }

    /**
     * Changes the PIN of the currently unlocked Vault. The current
     * PIN must be re-entered, except in a Recovery-Key session
     * (where the PIN is by definition forgotten).
     */
    suspend fun changePin(currentPin: String, newPin: String) =
        authMutex.withLock {
            requireValidPin(newPin)
            val master = masterKey
                ?: throw IllegalStateException("Vault is locked")
            val vault = dao.vaultForAccount(accountId(), activeKind)
                ?.let { ensureWrappedKeys(it) }
                ?: throw IllegalStateException("Vault not found")
            if (!unlockedViaRecovery) {
                val unwrapped = withContext(Dispatchers.Default) {
                    runCatching {
                        VaultCrypto.unwrapMasterKey(
                            vault.wrappedPin, currentPin,
                        )
                    }.getOrNull()
                }
                val ok = unwrapped != null && unwrapped.contentEquals(master)
                unwrapped?.fill(0)
                require(ok) { "Current PIN is wrong" }
            }
            // The new PIN must not also open the other (real/decoy)
            // Vault: unlock tries the real PIN first, so a collision
            // would silently make the decoy unreachable.
            val otherKind = if (activeKind == FolderInfo.KIND_VAULT) {
                FolderInfo.KIND_DECOY
            } else {
                FolderInfo.KIND_VAULT
            }
            val other = dao.vaultForAccount(accountId(), otherKind)
                ?.let { ensureWrappedKeys(it) }
            if (other != null && other.wrappedPin.isNotBlank()) {
                val opensOther = withContext(Dispatchers.Default) {
                    runCatching {
                        VaultCrypto.unwrapMasterKey(other.wrappedPin, newPin)
                    }.isSuccess
                }
                require(!opensOther) {
                    "This PIN is already used by the other Vault"
                }
            }
            require(vault.wrappedRecovery.isNotBlank()) {
                "Recovery Key header missing; cannot change PIN safely"
            }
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
            unlockedViaRecovery = false
            setMessage("PIN changed.")
        }

    /**
     * Creates a NEW Recovery Key for the currently unlocked Vault,
     * after re-entering the current PIN. The old Recovery Key stops
     * working immediately (its wrapped copy is replaced in the
     * key-header message and locally). This is also the rescue path
     * for a key that was never seen/saved at setup: the current key
     * itself can never be shown again, it is not stored anywhere.
     * The new key is parked in [pendingRecoveryKey] for the
     * mandatory save dialog and also returned.
     */
    suspend fun regenerateRecoveryKey(currentPin: String): String {
        val master = masterKey ?: throw IllegalStateException("Vault is locked")
        val vault = dao.vaultForAccount(accountId(), activeKind)
            ?: throw IllegalStateException("Vault not found")
        val withKeys = ensureWrappedKeys(vault)
        val unwrapped = withContext(Dispatchers.Default) {
            runCatching {
                VaultCrypto.unwrapMasterKey(withKeys.wrappedPin, currentPin)
            }.getOrNull()
        }
        val pinOk = unwrapped != null && unwrapped.contentEquals(master)
        unwrapped?.fill(0)
        require(pinOk) { "Wrong PIN" }
        val recoveryKey = VaultCrypto.generateRecoveryKey()
        val wrappedRecovery = withContext(Dispatchers.Default) {
            VaultCrypto.wrapMasterKey(
                master, VaultCrypto.normalizeRecoveryKey(recoveryKey),
            )
        }
        val keyMessageId = repository.sendVaultText(
            vault.chatId,
            VaultKeyHeader.encode(withKeys.wrappedPin, wrappedRecovery),
            editMessageId = vault.keyMessageId,
        )
        dao.upsertVault(
            vault.copy(
                keyMessageId = keyMessageId,
                wrappedPin = withKeys.wrappedPin,
                wrappedRecovery = wrappedRecovery,
            ),
        )
        _pendingRecoveryKey.value = recoveryKey
        setMessage("New Recovery Key created. The old one no longer works.")
        return recoveryKey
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

    private fun manifestDirtyKey() =
        "manifest_dirty_${accountId()}_$activeKind"

    private suspend fun loadItems(kind: String) {
        val masterAtStart = masterKey
        val entities = dao.vaultItems(accountId(), kind)
        val local = entities.mapNotNull { decodeRecord(it) }
        decodeFailures = entities.size - local.size
        var items = local
        // Manifest is the cross-phone truth; merge by itemId, newest
        // wins, tombstones delete.
        runCatching { syncFromManifest(kind, local) }
            .onSuccess { merged -> if (merged != null) items = merged }
            .onFailure {
                Diagnostics.log("vault", "manifest sync failed: ${it.message}")
            }
        // Locked (or re-unlocked as another Vault) while syncing:
        // do not resurrect an Unlocked state without its master key.
        if (masterKey == null || masterKey !== masterAtStart) return
        _state.value = VaultState.Unlocked(
            kind = kind,
            items = items.sortedByDescending { it.meta.createdAtMs },
        )
        // A previous manifest push failed (offline): retry now that
        // we are unlocked and have merged the remote manifest.
        if (prefs.getBoolean(manifestDirtyKey(), false)) {
            scope.launch { runCatching { pushManifest() } }
        }
    }

    /** Remote manifest records + tombstones, or null when none. */
    private suspend fun fetchRemoteManifest(
        kind: String,
    ): Pair<List<VaultItemRecord>, Map<String, Long>>? {
        val master = masterKey ?: return null
        val vault = dao.vaultForAccount(accountId(), kind) ?: return null
        val history = repository.vaultHistory(vault.chatId)
        val manifestMessage = history.firstOrNull {
            it.messageId == vault.manifestMessageId &&
                it.caption?.startsWith(CAPTION_MANIFEST) == true &&
                it.tdFileId != 0
        } ?: history.firstOrNull {
            it.caption?.startsWith(CAPTION_MANIFEST) == true && it.tdFileId != 0
        } ?: return null
        val blob = repository.downloadVaultBlob(manifestMessage.tdFileId)
            ?: return null
        if (blob.length() > 64L * 1024 * 1024) return null
        val plain = withContext(Dispatchers.IO) {
            VaultCrypto.decryptBytes(blob.readBytes(), master, aad = AAD_MANIFEST)
        }
        val text = String(plain, Charsets.UTF_8)
        val records = VaultRecordCodec.decodeManifest(text)
        val chunks = text.split("\n---\n").count {
            it.isNotBlank() && !it.trimStart().startsWith("tomb=")
        }
        if (chunks > records.size) {
            decodeFailures += chunks - records.size
        }
        if (vault.manifestMessageId != manifestMessage.messageId) {
            dao.upsertVault(
                vault.copy(manifestMessageId = manifestMessage.messageId),
            )
        }
        return records to VaultRecordCodec.decodeTombstones(text)
    }

    private suspend fun syncFromManifest(
        kind: String,
        local: List<VaultItemRecord>,
    ): List<VaultItemRecord>? {
        val (remote, remoteTombstones) = fetchRemoteManifest(kind)
            ?: return null
        val cutoff = System.currentTimeMillis() - 90L * 24 * 3600 * 1000
        tombstones = (tombstones + remoteTombstones)
            .filterValues { it >= cutoff }
        val pendingIds = dao.vaultItems(accountId(), kind)
            .filter { it.pending }.map { it.itemId }.toSet()
        val byId = LinkedHashMap<String, VaultItemRecord>()
        local.forEach { byId[it.itemId] = it }
        remote.forEach { record ->
            val existing = byId[record.itemId]
            if (existing == null || record.updatedAtMs >= existing.updatedAtMs) {
                byId[record.itemId] = record
            }
        }
        // Tombstoned items are deleted everywhere, including locally.
        val merged = byId.values.filter { record ->
            val deletedAt = tombstones[record.itemId]
            deletedAt == null || record.updatedAtMs > deletedAt
        }
        val removedIds = byId.keys - merged.map { it.itemId }.toSet()
        removedIds.forEach { id ->
            dao.deleteVaultItem(accountId(), kind, id)
            dao.deleteVaultParts(accountId(), kind, id)
        }
        merged.forEach { record ->
            dao.upsertVaultItem(
                VaultItemEntity(
                    accountId = accountId(),
                    kind = kind,
                    itemId = record.itemId,
                    recordCipher = recordCipher(record),
                    trashedAtMs = record.trashedAtMs,
                    pending = record.itemId in pendingIds,
                    updatedAtMs = record.updatedAtMs,
                ),
            )
        }
        return merged
    }

    /**
     * Uploads the encrypted manifest. Merges the remote manifest
     * first so an offline/partial local state can never overwrite
     * records it has not seen; failures set a persistent dirty flag
     * retried on the next unlock.
     */
    private suspend fun pushManifest() = manifestMutex.withLock {
        val master = masterKey ?: return@withLock
        val unlocked = _state.value as? VaultState.Unlocked ?: return@withLock
        if (decodeFailures > 0) {
            // A corrupt record must not be silently dropped from the
            // manifest by overwriting it.
            prefs.edit().putBoolean(manifestDirtyKey(), true).apply()
            throw IllegalStateException(
                "Manifest not updated: $decodeFailures record(s) unreadable",
            )
        }
        val vault = dao.vaultForAccount(accountId(), activeKind)
            ?: return@withLock
        var records = unlocked.items
        runCatching { fetchRemoteManifest(activeKind) }
            .getOrNull()?.let { (remote, remoteTombstones) ->
                val cutoff = System.currentTimeMillis() -
                    90L * 24 * 3600 * 1000
                tombstones = (tombstones + remoteTombstones)
                    .filterValues { it >= cutoff }
                val byId = LinkedHashMap<String, VaultItemRecord>()
                remote.forEach { byId[it.itemId] = it }
                records.forEach { record ->
                    val existing = byId[record.itemId]
                    if (existing == null ||
                        record.updatedAtMs >= existing.updatedAtMs
                    ) {
                        byId[record.itemId] = record
                    }
                }
                records = byId.values.filter { record ->
                    val deletedAt = tombstones[record.itemId]
                    deletedAt == null || record.updatedAtMs > deletedAt
                }
                publishItems(records)
            }
        val plain = VaultRecordCodec.encodeManifest(records, tombstones)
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
            prefs.edit().remove(manifestDirtyKey()).apply()
        } catch (e: Exception) {
            prefs.edit().putBoolean(manifestDirtyKey(), true).apply()
            throw e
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
        if (masterKey == null) {
            // Locked while picking (grace expired): never touch the
            // sources, they stay exactly where they were.
            Diagnostics.log("vault", "import skipped: Vault locked")
            return
        }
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
        if (files.isEmpty() || masterKey == null) return
        scope.launch {
            setBusy(true, "Encrypting and uploading to Vault…")
            var ok = 0
            var failed = 0
            var notDeleted = 0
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
                    if (!runCatching { prepared.deleteAfter() }
                            .getOrDefault(false)
                    ) {
                        notDeleted++
                    }
                } else {
                    failed++
                }
            }
            setBusy(false)
            setMessage(
                "$ok file(s) moved into the Vault." +
                    (if (failed > 0) " $failed failed (kept outside)." else "") +
                    (if (notDeleted > 0) {
                        " $notDeleted original(s) could not be deleted."
                    } else {
                        ""
                    }),
            )
        }
    }

    /** Moves TeleVault Gallery files into the Vault (original removed). */
    fun importTeleVaultFiles(entities: List<FileEntity>, album: String) {
        if (entities.isEmpty() || masterKey == null) return
        scope.launch {
            setBusy(true, "Encrypting and uploading to Vault…")
            var ok = 0
            var failed = 0
            var notDeleted = 0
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
                        val deleted = runCatching {
                            repository.deleteFiles(listOf(entity))
                        }.getOrDefault(0)
                        source.delete()
                        deleted > 0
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
                    if (!runCatching { prepared.deleteAfter() }
                            .getOrDefault(false)
                    ) {
                        notDeleted++
                    }
                } else {
                    failed++
                    source.delete()
                }
            }
            setBusy(false)
            setMessage(
                "$ok file(s) moved into the Vault." +
                    (if (failed > 0) " $failed failed (kept in Gallery)." else "") +
                    (if (notDeleted > 0) {
                        " $notDeleted still in Gallery — delete manually."
                    } else {
                        ""
                    }),
            )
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
            try {
            val input = resolver.openInputStream(uri)
                ?: return@withContext null
            input.use { ins ->
                copy.outputStream().use { out -> ins.copyTo(out) }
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
            } catch (e: Exception) {
                // Plaintext copy must not linger on failure.
                copy.delete()
                throw e
            }
        }

    private fun prepareLocal(
        source: File,
        album: String,
        deleteSource: Boolean,
    ): PreparedSource? {
        if (!source.isFile) return null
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
        // Blob+record are safely stored; a manifest hiccup (offline)
        // must not report failure and invite a duplicate re-import.
        runCatching { pushManifest() }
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
            if (existing != null &&
                existing.totalParts == plan.size &&
                existing.partSizeBytes == part.length &&
                existing.messageId != 0L
            ) {
                refs += VaultPartRef(
                    part.index, plan.size, existing.messageId,
                    existing.tdFileId, existing.partSizeBytes,
                    existing.sha256,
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
                    sha256 = created.second,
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
        if (masterKey == null) return
        scope.launch {
            setBusy(true, "Resuming Vault upload…")
            try {
                val vault = dao.vaultForAccount(accountId(), activeKind)
                val encrypted = File(
                    File(context.filesDir, "vault-pending"),
                    "$activeKind-${record.itemId}.bin",
                )
                if (vault == null || !encrypted.exists()) {
                    setMessage("Pending file is missing; import it again.")
                    return@launch
                }
                val uploaded = uploadEncryptedBlob(
                    record, encrypted, vault.chatId,
                )
                if (uploaded == null) {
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
                setMessage("Vault upload finished.")
            } catch (e: Exception) {
                setMessage("Resume failed: ${e.message ?: "unknown error"}")
            } finally {
                setBusy(false)
            }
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
            val plainThumb = try {
                withContext(Dispatchers.IO) { generated.file.readBytes() }
            } finally {
                generated.file.delete()
            }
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
                    updatedAtMs = System.currentTimeMillis(),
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
        val target = File(
            dir, "${accountId()}-$activeKind-${record.itemId}.bin",
        )
        runCatching {
            val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
            dir.listFiles()?.forEach {
                if (it != target && it.lastModified() < cutoff) it.delete()
            }
        }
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
        val dir = File(
            File(context.cacheDir, "vault-open"), record.itemId,
        ).apply { mkdirs() }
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
        }.onFailure { target.delete() }.getOrNull()
    }

    /**
     * Moves/copies a file OUT of the Vault. Decrypts to its original
     * path when possible, else Pictures/TeleVault (media) or
     * Download/TeleVault. With [removeFromVault] the encrypted blob
     * is deleted only after the plain file is safely written and
     * hash-verified.
     */
    fun exportItem(record: VaultItemRecord, removeFromVault: Boolean) {
        if (masterKey == null) return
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
            val temp = File(target.parentFile, ".${target.name}.tmp")
            try {
                encrypted.inputStream().use { input ->
                    temp.outputStream().use { out ->
                        VaultCrypto.decryptStream(input, out, master)
                    }
                }
                val sha = Hashing.sha256Hex(temp)
                check(sha.equals(record.meta.sha256, true)) {
                    "decrypted file hash mismatch"
                }
                if (record.meta.createdAtMs > 0) {
                    temp.setLastModified(record.meta.createdAtMs)
                }
                check(temp.renameTo(target)) { "could not write file" }
            } finally {
                temp.delete()
            }
        }
        MediaScannerConnection.scanFile(
            context, arrayOf(target.absolutePath),
            arrayOf(record.meta.mimeType), null,
        )
        if (removeFromVault) {
            deleteRecordEverywhere(record)
            runCatching { pushManifest() }
            return "Moved out to ${target.parentFile?.name}/${target.name}"
        }
        return "Exported a copy to ${target.parentFile?.name}/${target.name}"
    }

    private fun exportTarget(record: VaultItemRecord): File {
        val original = record.meta.originalPath
        if (original.isNotBlank()) {
            val file = File(original)
            val parent = file.parentFile
            val storageRoot = runCatching {
                @Suppress("DEPRECATION")
                Environment.getExternalStorageDirectory().canonicalPath
            }.getOrNull()
            val parentCanonical = runCatching { parent?.canonicalPath }
                .getOrNull()
            if (parent != null && storageRoot != null &&
                parentCanonical != null &&
                (parentCanonical == storageRoot ||
                    parentCanonical.startsWith("$storageRoot/")) &&
                (parent.exists() || parent.mkdirs()) &&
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
        val safeName = record.meta.name
            .replace(Regex("[/\\]"), "_").ifBlank { "file" }
        var candidate = File(dir, safeName)
        var counter = 1
        while (candidate.exists()) {
            val stem = safeName.substringBeforeLast(".", safeName)
            val ext = safeName.substringAfterLast(".", "")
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
        if (masterKey == null) return
        scope.launch {
          itemMutex.withLock {
          runCatching {
            val targets = records.filter { !isPending(it) }
            val now = System.currentTimeMillis()
            val updated = currentItems().map { item ->
                if (targets.any { it.itemId == item.itemId }) {
                    item.copy(
                        trashedAtMs = if (trashed) now else 0,
                        updatedAtMs = now,
                    )
                } else {
                    item
                }
            }
            updated.filter { item ->
                targets.any { it.itemId == item.itemId }
            }.forEach { persistRecord(it, pending = isPending(it)) }
            publishItems(updated)
            runCatching { pushManifest() }
            setMessage(
                if (trashed) {
                    "${targets.size} file(s) moved to Vault Trash."
                } else {
                    "${targets.size} file(s) restored."
                },
            )
          }
          }
        }
    }

    private suspend fun isPending(record: VaultItemRecord): Boolean =
        record.messageId == 0L && record.parts.isEmpty()

    /** Permanent delete: blobs, thumbnail, record, pending file. */
    fun deletePermanently(records: List<VaultItemRecord>) {
        if (masterKey == null) return
        scope.launch {
          itemMutex.withLock {
            setBusy(true, "Deleting…")
            var deleted = 0
            var failed = 0
            for (record in records) {
                if (runCatching { deleteRecordEverywhere(record) }.isSuccess) {
                    deleted++
                    tombstones = tombstones +
                        (record.itemId to System.currentTimeMillis())
                } else {
                    failed++
                }
            }
            val manifestOk = runCatching { pushManifest() }.isSuccess
            setBusy(false)
            setMessage(
                buildString {
                    append("$deleted file(s) deleted permanently.")
                    if (failed > 0) append(" $failed could not be deleted.")
                    if (!manifestOk) {
                        append(" Sync will retry on next unlock.")
                    }
                },
            )
          }
        }
    }

    private suspend fun deleteRecordEverywhere(record: VaultItemRecord) {
        val vault = dao.vaultForAccount(accountId(), activeKind)
        // Pending split uploads keep part message IDs only in DAO rows.
        val partMessageIds = dao.vaultParts(
            accountId(), activeKind, record.itemId,
        ).map { it.messageId }
        val messageIds = (record.allMessageIds + partMessageIds)
            .distinct().filter { it != 0L }
        if (vault != null && messageIds.isNotEmpty()) {
            repository.deleteVaultMessages(vault.chatId, messageIds)
        }
        dao.deleteVaultItem(accountId(), activeKind, record.itemId)
        dao.deleteVaultParts(accountId(), activeKind, record.itemId)
        File(
            File(context.filesDir, "vault-pending"),
            "$activeKind-${record.itemId}.bin",
        ).delete()
        File(
            File(context.cacheDir, "vault-enc"),
            "${accountId()}-$activeKind-${record.itemId}.bin",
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
        if (masterKey == null) return
        scope.launch {
          itemMutex.withLock {
          runCatching {
            if (currentItems().none { it.itemId == record.itemId }) {
                return@runCatching
            }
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
        }
    }

    // ---- fingerprint ----

    private fun biometricAlias(kind: String) =
        "televault-vault-bio-${accountId()}-$kind"

    private fun biometricPref(kind: String) =
        "bio_wrap_${accountId()}_$kind"

    private fun biometricAliasPref(kind: String) =
        "bio_alias_${accountId()}_$kind"

    private fun storedBiometricAlias(kind: String): String =
        prefs.getString(biometricAliasPref(kind), null)
            ?: biometricAlias(kind)

    @Volatile private var pendingBiometricAlias: String? = null

    fun biometricEnabled(kind: String = FolderInfo.KIND_VAULT): Boolean =
        prefs.getString(biometricPref(kind), null) != null

    /**
     * Cipher for enabling fingerprint unlock of the current Vault.
     * The UI runs BiometricPrompt with this CryptoObject, then calls
     * [storeBiometricWrap]. Null when unavailable.
     */
    fun biometricEncryptCipher(): Cipher? = runCatching {
        // Generate under a pending alias: cancelling the prompt must
        // not destroy the key of an existing fingerprint wrap.
        val alias = biometricAlias(activeKind) + "-pending"
        pendingBiometricAlias = alias
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
        )
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                alias,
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
        val alias = pendingBiometricAlias ?: return false
        return runCatching {
            val wrapped = cipher.iv + cipher.doFinal(master)
            val oldAlias = storedBiometricAlias(activeKind)
            prefs.edit()
                .putString(
                    biometricPref(activeKind),
                    Base64.encodeToString(wrapped, Base64.NO_WRAP),
                )
                .putString(biometricAliasPref(activeKind), alias)
                .apply()
            if (oldAlias != alias) {
                runCatching {
                    val keyStore = KeyStore.getInstance("AndroidKeyStore")
                    keyStore.load(null)
                    keyStore.deleteEntry(oldAlias)
                }
            }
            pendingBiometricAlias = null
            setMessage("Fingerprint unlock is on for this Vault.")
            true
        }.getOrDefault(false)
    }

    fun disableBiometric() {
        val alias = storedBiometricAlias(activeKind)
        prefs.edit()
            .remove(biometricPref(activeKind))
            .remove(biometricAliasPref(activeKind))
            .apply()
        runCatching {
            val keyStore = KeyStore.getInstance("AndroidKeyStore")
            keyStore.load(null)
            keyStore.deleteEntry(alias)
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
                val key = keyStore.getKey(storedBiometricAlias(kind), null)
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

    suspend fun unlockWithBiometric(
        kind: String,
        cipher: Cipher,
    ): Boolean = authMutex.withLock {
        if (_state.value is VaultState.Unlocked) return@withLock true
        val stored = prefs.getString(biometricPref(kind), null)
            ?: return@withLock false
        val blob = runCatching {
            Base64.decode(stored, Base64.NO_WRAP)
        }.getOrNull()
        if (blob == null || blob.size <= 12) {
            prefs.edit().remove(biometricPref(kind)).apply()
            return@withLock false
        }
        val master = runCatching {
            cipher.doFinal(blob.copyOfRange(12, blob.size))
        }.getOrNull()
        if (master == null || master.size != 32) {
            // Enrollment changed / key invalidated / stale wrap:
            // clear the slot, PIN still works.
            master?.fill(0)
            prefs.edit().remove(biometricPref(kind)).apply()
            return@withLock false
        }
        finishUnlock(kind, master, viaRecovery = false)
    }

    // ---- intruder selfie ----

    var intruderEnabled: Boolean
        get() = prefs.getBoolean("intruder_${accountId()}", false)
        set(value) = prefs.edit()
            .putBoolean("intruder_${accountId()}", value).apply()

    private fun maybeIntruderSelfie() {
        if (wrongPinCount() < 3 || !intruderEnabled) return
        if (context.checkSelfPermission(android.Manifest.permission.CAMERA) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        IntruderCamera.captureFrontJpeg(context) { jpeg ->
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
        val unlocked = _state.value as? VaultState.Unlocked ?: return
        if (unlocked.isDecoy) return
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
        val decryptor = runCatching {
            withContext(Dispatchers.IO) { VaultDecryptor(encrypted, master) }
        }.getOrNull() ?: return null
        if (masterKey !== master) {
            runCatching { decryptor.close() }
            return null
        }
        activeDecryptors += decryptor
        return decryptor
    }

    /** Full-size photo decrypted in memory (sampled for huge images). */
    suspend fun decryptPhotoBitmap(record: VaultItemRecord): Bitmap? {
        val decryptor = openDecryptor(record) ?: return null
        return runCatching {
            withContext(Dispatchers.IO) {
                decryptor.use { dec ->
                    // Whole-file in memory: refuse absurd sizes
                    // instead of OOM-crashing the viewer.
                    if (dec.length > 100L * 1024 * 1024) {
                        return@withContext null
                    }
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
        const val EXTERNAL_GRACE_MS = 10 * 60_000L
        const val CAPTION_ITEM = "tvv1:item:"
        const val CAPTION_PART = "tvv1:part:"
        const val CAPTION_THUMB = "tvv1:thumb:"
        const val CAPTION_MANIFEST = "tvv1:manifest"
        private const val AAD_MANIFEST = "manifest"
        private const val INTRUDER_ALIAS = "televault-intruder"
    }
}
