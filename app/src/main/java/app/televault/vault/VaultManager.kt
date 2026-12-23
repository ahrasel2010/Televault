package app.televault.vault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.content.ContentValues
import android.os.Build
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
import app.televault.media.AudioPlayback
import app.televault.media.Thumbnails
import app.televault.td.TelegramRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
        _pendingRecoveryIsDecoy.value = false
    }

    /** True when [pendingRecoveryKey] belongs to the decoy Vault. */
    private val _pendingRecoveryIsDecoy = MutableStateFlow(false)
    val pendingRecoveryIsDecoy: StateFlow<Boolean> =
        _pendingRecoveryIsDecoy.asStateFlow()

    private fun parkPendingRecoveryKey(key: String, isDecoy: Boolean) {
        _pendingRecoveryIsDecoy.value = isDecoy
        _pendingRecoveryKey.value = key
    }

    @Volatile private var masterKey: ByteArray? = null
    @Volatile private var activeKind: String = FolderInfo.KIND_VAULT
    /** Account the unlocked session belongs to (snapshot at unlock). */
    @Volatile private var sessionAccountId: String? = null
    /** True when this session was opened with the Recovery Key. */
    @Volatile private var unlockedViaRecovery = false
    /** Serializes setup/unlock/PIN-change (no double Argon2 races). */
    private val authMutex = Mutex()
    /** Serializes item mutations (trash/rename/delete publish). */
    private val itemMutex = Mutex()
    /** Serializes import/export/resume batches against each other. */
    private val transferMutex = Mutex()
    /**
     * Serializes Vault blob uploads. The repository reports the last
     * upload through a shared slot, so two concurrent Vault uploads
     * could cross-report; a concurrent Gallery upload can then only
     * make a Vault upload report failure (pending/resume), never
     * attach the wrong message to a record.
     */
    private val uploadMutex = Mutex()
    /** Serializes encrypted-blob downloads into the shared cache. */
    private val downloadMutex = Mutex()
    private val historyMutex = Mutex()
    /** Open decryptors, closed on lock so playback cannot continue. */
    private val activeDecryptors =
        java.util.Collections.synchronizedSet(mutableSetOf<VaultDecryptor>())
    /**
     * Records that failed to decode; blocks manifest overwrite.
     * Local and manifest counts are kept apart so re-fetching the
     * manifest does not double-count, and scoped to one Vault kind.
     */
    @Volatile private var localDecodeFailures = 0
    @Volatile private var manifestDecodeFailures = 0
    @Volatile private var decodeKind: String? = null
    private val decodeFailures: Int
        get() = localDecodeFailures + manifestDecodeFailures
    /** Last manifest-sync failure, surfaced in import/op results. */
    @Volatile private var lastManifestError: String? = null
    /** Deletion tombstones for the active Vault (itemId -> deletedAt). */
    @Volatile private var tombstones: Map<String, Long> = emptyMap()
    @Volatile private var tombstoneScope: Pair<String, String>? = null
    @Volatile private var lastActivityMs = System.currentTimeMillis()
    /**
     * Bumped by every lock(). Auth/rotation/item ops capture it at
     * entry and abort before committing if it changed, so an unlock
     * finishing after the app was backgrounded (or a PIN rotation
     * racing a lock) can never leave/enter an Unlocked session.
     */
    private val lockGeneration = AtomicLong(0)
    @Volatile private var backgrounded = false
    /**
     * Master-key users. lock() detaches the key immediately but only
     * zeroes the array once no auth/rotation/crypto op is using it;
     * zeroing it mid-rotation would wrap a zeroed key, and zeroing
     * it mid-encrypt would silently corrupt the blob.
     */
    private val masterLock = Any()
    private val masterUsers = AtomicInteger(0)
    private val parkedWipes = ArrayList<ByteArray>()
    /** Cached channel history for tdFileId remapping (per scope). */
    @Volatile private var historyCacheKey: String? = null
    @Volatile private var historyCacheAtMs = 0L
    @Volatile private var historyCache: List<TelegramRepository.VaultMessage> =
        emptyList()

    /** Identity of one unlocked session, captured at op start. */
    private data class Session(
        val accountId: String,
        val kind: String,
        val generation: Long,
    )

    init {
        // Plaintext temp files from a killed previous process must
        // not survive startup.
        cleanupPlaintextTemps()
        // Auto-lock + account-switch lock run in the manager, not in
        // the Vault tab: leaving the tab must not disable them.
        scope.launch {
            while (true) {
                delay(15_000)
                runCatching { checkAutoLock() }
            }
        }
    }

    private fun cleanupPlaintextTemps() {
        runCatching { File(context.cacheDir, "vault-open").deleteRecursively() }
        runCatching { File(context.cacheDir, "vault-import").deleteRecursively() }
        runCatching { File(context.cacheDir, "vault-thumb").deleteRecursively() }
    }

    /** Acquires the master key; pair with [releaseMaster]. */
    private fun acquireMaster(): ByteArray? = synchronized(masterLock) {
        val master = masterKey ?: return@synchronized null
        masterUsers.incrementAndGet()
        master
    }

    private fun releaseMaster() {
        synchronized(masterLock) {
            if (masterUsers.decrementAndGet() <= 0) {
                masterUsers.set(0)
                parkedWipes.forEach { it.fill(0) }
                parkedWipes.clear()
            }
        }
    }

    private inline fun <T> withMaster(block: (ByteArray) -> T): T? {
        val master = acquireMaster() ?: return null
        return try {
            block(master)
        } finally {
            releaseMaster()
        }
    }

    private suspend fun <T> withMasterSuspend(
        block: suspend (ByteArray) -> T,
    ): T? {
        val master = acquireMaster() ?: return null
        return try {
            block(master)
        } finally {
            releaseMaster()
        }
    }

    /**
     * Captures the current session, or null when locked / when the
     * Telegram account changed under the session (which also locks:
     * Vault rows, channels and keys are per-account and must never
     * be acted on from another account's login).
     */
    private fun captureSession(): Session? {
        if (masterKey == null) return null
        val account = sessionAccountId ?: return null
        if (!stampMatches(account)) {
            // Includes a placeholder session meeting a real login:
            // rows adopt into the real account on the next unlock.
            Diagnostics.log("vault", "account changed; locking Vault")
            lock()
            return null
        }
        return Session(account, activeKind, lockGeneration.get())
    }

    /**
     * True when the live Telegram stamp agrees with [account].
     * "default" stamp means the user id is not known yet (startup):
     * it does not invalidate a real-account session, but a real
     * stamp never matches a placeholder or different account.
     */
    private fun stampMatches(account: String): Boolean {
        val stamp = repository.accountStamp()
        return stamp == account ||
            (stamp == "default" && account != "default")
    }

    private fun sessionValid(session: Session): Boolean =
        masterKey != null &&
            session.generation == lockGeneration.get() &&
            sessionAccountId == session.accountId &&
            activeKind == session.kind &&
            stampMatches(session.accountId)

    // ---- persisted tombstones (scoped per account + kind) ----

    private fun tombstonePrefKey(account: String, kind: String) =
        "tombstones_${account}_$kind"

    private fun loadPersistedTombstones(
        account: String,
        kind: String,
    ): Map<String, Long> {
        val text = prefs.getString(tombstonePrefKey(account, kind), null)
            ?: return emptyMap()
        return VaultRecordCodec.decodeTombstones(text)
    }

    private fun savePersistedTombstones(
        account: String,
        kind: String,
        map: Map<String, Long>,
    ) {
        val cutoff = System.currentTimeMillis() - 90L * 24 * 3600 * 1000
        val pruned = map.filterValues { it >= cutoff }
        if (pruned.isEmpty()) {
            prefs.edit().remove(tombstonePrefKey(account, kind)).apply()
        } else {
            prefs.edit().putString(
                tombstonePrefKey(account, kind),
                VaultRecordCodec.encodeManifest(emptyList(), pruned),
            ).apply()
        }
    }

    /** Persisted + in-memory tombstones for one scope, merged. */
    private fun tombstonesFor(
        account: String,
        kind: String,
    ): Map<String, Long> {
        val cutoff = System.currentTimeMillis() - 90L * 24 * 3600 * 1000
        val inMemory =
            if (tombstoneScope == account to kind) tombstones else emptyMap()
        val merged = VaultSyncLogic.mergeTombstones(
            loadPersistedTombstones(account, kind), inMemory, cutoff,
        )
        tombstones = merged
        tombstoneScope = account to kind
        return merged
    }

    private fun recordTombstones(
        account: String,
        kind: String,
        additions: Map<String, Long>,
    ): Map<String, Long> {
        val cutoff = System.currentTimeMillis() - 90L * 24 * 3600 * 1000
        val merged = VaultSyncLogic.mergeTombstones(
            tombstonesFor(account, kind), additions, cutoff,
        )
        tombstones = merged
        tombstoneScope = account to kind
        savePersistedTombstones(account, kind, merged)
        return merged
    }

    private fun manifestWarning(): String {
        val parts = ArrayList<String>()
        if (decodeFailures > 0) {
            parts += "$decodeFailures Vault record(s) could not be " +
                "read; manifest sync is paused so nothing is " +
                "overwritten."
        }
        lastManifestError?.let {
            parts += "Manifest sync failed ($it); it will retry " +
                "on next unlock."
        }
        return if (parts.isEmpty()) "" else " " + parts.joinToString(" ")
    }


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

    /**
     * Auto-lock timeout in minutes: -1 = Immediately (locks when
     * the app backgrounds or the Vault tab is left; an open system
     * picker is exempt via external-flow grace), 0 = never,
     * otherwise idle minutes.
     */
    var autoLockMinutes: Int
        get() = prefs.getInt("auto_lock_min", 5)
        set(value) = prefs.edit().putInt("auto_lock_min", value).apply()

    /**
     * Screenshot policy for one Vault kind: blocked (FLAG_SECURE)
     * unless the user turned "Allow screenshots" on in that Vault's
     * own Settings. Stored per account AND per kind, default
     * blocked, so the decoy Vault has its own separate setting and
     * opening it never reveals (or inherits) the real Vault's
     * choice. Only read/written while that kind is unlocked, when
     * [accountId] is the session account. Setup/unlock/recovery
     * screens ignore this and stay blocked always (UI enforces).
     */
    fun allowScreenshots(kind: String): Boolean =
        prefs.getBoolean("allow_screenshots_${accountId()}_$kind", false)

    fun setAllowScreenshots(kind: String, allow: Boolean) {
        prefs.edit()
            .putBoolean("allow_screenshots_${accountId()}_$kind", allow)
            .apply()
        Diagnostics.log(
            "vault",
            "screenshots ${if (allow) "allowed" else "blocked"} " +
                "for kind=$kind",
        )
    }

    fun checkAutoLock() {
        // Account switched / logged out under an unlocked session:
        // lock regardless of the idle timeout or external grace.
        val session = sessionAccountId
        if (masterKey != null && session != null && !stampMatches(session)) {
            lock()
            return
        }
        // Never auto-lock out from under an open system picker /
        // document viewer (see beginExternalFlow).
        if (System.currentTimeMillis() < externalGraceUntilMs) return
        // Backgrounded past the grace window (picker abandoned to
        // Home, or a failed launch the user walked away from):
        // lock whatever the idle setting is, even "Never".
        if (backgrounded && _state.value is VaultState.Unlocked) {
            lock()
            return
        }
        val timeout = autoLockMinutes
        val current = _state.value
        // A running transfer is activity: idle auto-lock must not
        // kill a large upload/download mid-batch (background lock
        // above still applies the moment the app leaves).
        if (timeout > 0 && current is VaultState.Unlocked &&
            !current.busy &&
            System.currentTimeMillis() - lastActivityMs > timeout * 60_000L
        ) {
            lock()
        }
    }

    /**
     * Adopts Vault rows stamped with the placeholder account
     * ("default", written before the Telegram user id was known)
     * into the real account, mirroring the folder/file adoption.
     * Only when the stored account agrees with the live one, so a
     * different account logging in never inherits them. The DAO has
     * no adopt-placeholder query for the Vault tables, so rows are
     * copied through the existing upserts.
     */
    private suspend fun adoptPlaceholderVaultRows(account: String) {
        if (account == "default") return
        val stored = AccountScope.storedAccountId(context)
        if (!stored.isNullOrBlank() && stored != account) return
        val placeholder = dao.vaultsForAccount("default")
        if (placeholder.isEmpty()) return
        val existing = dao.vaultsForAccount(account)
        var adoptedAny = false
        for (vault in placeholder) {
            if (existing.any { it.kind == vault.kind }) continue
            dao.upsertVault(vault.copy(accountId = account))
            adoptedAny = true
            for (item in dao.vaultItems("default", vault.kind)) {
                dao.upsertVaultItem(item.copy(accountId = account))
                for (part in dao.vaultParts(
                    "default", vault.kind, item.itemId,
                )) {
                    dao.upsertVaultPart(part.copy(accountId = account))
                }
            }
            // Scoped prefs follow the rows.
            val oldTombs = loadPersistedTombstones("default", vault.kind)
            if (oldTombs.isNotEmpty() &&
                loadPersistedTombstones(account, vault.kind).isEmpty()
            ) {
                savePersistedTombstones(account, vault.kind, oldTombs)
            }
        }
        if (adoptedAny) {
            dao.deleteVaultItemsForAccount("default")
            dao.deleteVaultPartsForAccount("default")
            dao.deleteVaultsForAccount("default")
            Diagnostics.log("vault", "adopted placeholder Vault rows")
        }
    }

    // ---- lifecycle ----

    /**
     * Discovers Vault channels (Registry) and sets Locked/NotSetup.
     * NotSetup is only shown after a successful Registry load with
     * no Vault row: showing setup on a failed/stale check would let
     * the user create a duplicate Vault and orphan the real one.
     * NOTE: ensureFoldersLoaded() caches after the first load, so a
     * Vault created on another phone after this login is not seen
     * until the repository gains a forced Registry re-sync API;
     * setupVault() re-checks the same way before creating.
     */
    fun refresh() {
        backgrounded = false
        if (_state.value is VaultState.Unlocked) return
        // Plaintext temps from a killed import/viewer session.
        if (!transferMutex.isLocked) cleanupPlaintextTemps()
        scope.launch {
            runCatching {
                repository.ensureFoldersLoaded()
                adoptPlaceholderVaultRows(accountId())
                // An unlock may have completed while we were loading;
                // never stomp Unlocked back to Locked/NotSetup.
                if (_state.value is VaultState.Unlocked) return@launch
                val vaults = dao.vaultsForAccount(accountId())
                val real = vaults.firstOrNull { it.kind == FolderInfo.KIND_VAULT }
                val hasDecoy = vaults.any { it.kind == FolderInfo.KIND_DECOY }
                when {
                    real != null -> {
                        ensureWrappedKeys(real)
                        // Heal a Registry persist that failed at setup.
                        if (repository.accountStamp() == accountId()) {
                            runCatching { repository.persistRegistryNow() }
                        }
                        _state.value = VaultState.Locked(hasDecoy = hasDecoy)
                    }
                    hasDecoy -> {
                        // Decoy without the real Vault means the
                        // Registry load is partial/stale. Never offer
                        // setup here (duplicate Vault risk).
                        _state.value = VaultState.Locked(
                            hasDecoy = true,
                            error = "Vault channel not found yet. " +
                                "Check the connection and tap " +
                                "\"Check again\" — do not create a " +
                                "new Vault.",
                        )
                    }
                    else -> _state.value = VaultState.NotSetup
                }
            }.onFailure {
                Diagnostics.log("vault", "refresh failed: ${it.message}")
                if (_state.value !is VaultState.Unlocked) {
                    val hasDecoy = (_state.value as? VaultState.Locked)
                        ?.hasDecoy ?: false
                    _state.value = VaultState.Locked(
                        hasDecoy = hasDecoy,
                        error = "Could not check for an existing " +
                            "Vault (${it.message}). Tap \"Check " +
                            "again\" when back online.",
                    )
                }
            }
        }
    }

    /**
     * Wrapped keys come from the NEWEST key-header message in the
     * channel. The stored keyMessageId is only a hint: rotation may
     * have fallen back to sending a fresh header message, and
     * preferring the stored id would resurrect the old PIN/Recovery
     * Key. Re-syncs even when local keys exist, so a rotation done
     * on another phone takes effect here. Offline/history failure
     * keeps the local copy unless [strict] (rotation must not edit
     * a header it could not read first).
     */
    private suspend fun ensureWrappedKeys(
        vault: VaultEntity,
        strict: Boolean = false,
    ): VaultEntity {
        val history = if (strict) {
            repository.vaultHistory(vault.chatId)
        } else {
            runCatching { repository.vaultHistory(vault.chatId) }
                .getOrDefault(emptyList())
        }
        cacheHistory(vault.accountId, vault.kind, vault.chatId, history)
        val (ref, header) = VaultSyncLogic.newestKeyHeader(
            history.map { it.toRef() },
        ) ?: return vault
        if (header.first == vault.wrappedPin &&
            header.second == vault.wrappedRecovery &&
            ref.messageId == vault.keyMessageId
        ) {
            return vault
        }
        val updated = vault.copy(
            keyMessageId = ref.messageId,
            wrappedPin = header.first,
            wrappedRecovery = header.second,
        )
        dao.upsertVault(updated)
        return updated
    }

    private fun TelegramRepository.VaultMessage.toRef() = VaultHistoryRef(
        messageId = messageId,
        caption = caption,
        text = text,
        tdFileId = tdFileId,
        dateEpochSeconds = dateEpochSeconds,
    )

    private fun historyKey(account: String, kind: String, chatId: Long) =
        "$account|$kind|$chatId"

    private fun cacheHistory(
        account: String,
        kind: String,
        chatId: Long,
        history: List<TelegramRepository.VaultMessage>,
    ) {
        if (history.isEmpty()) return
        historyCacheKey = historyKey(account, kind, chatId)
        historyCacheAtMs = System.currentTimeMillis()
        historyCache = history
    }

    /**
     * Channel history for tdFileId remapping: cached for a few
     * minutes so a thumbnail grid does not refetch per cell, forced
     * fresh after a failed download.
     */
    private suspend fun historyFor(
        session: Session,
        force: Boolean = false,
    ): List<TelegramRepository.VaultMessage> {
        val vault = dao.vaultForAccount(session.accountId, session.kind)
            ?: return emptyList()
        val key = historyKey(session.accountId, session.kind, vault.chatId)
        if (!force && historyCacheKey == key &&
            System.currentTimeMillis() - historyCacheAtMs < 5 * 60_000L
        ) {
            return historyCache
        }
        return historyMutex.withLock {
            if (!force && historyCacheKey == key &&
                System.currentTimeMillis() - historyCacheAtMs < 5 * 60_000L
            ) {
                return@withLock historyCache
            }
            val fresh = runCatching { repository.vaultHistory(vault.chatId) }
                .getOrNull()
            if (fresh != null) {
                cacheHistory(session.accountId, session.kind, vault.chatId, fresh)
                fresh
            } else if (historyCacheKey == key) {
                historyCache
            } else {
                emptyList()
            }
        }
    }

    /**
     * Remaps tdFileIds from channel history (new-phone restore:
     * stored tdFileIds belong to the other phone's TDLib database)
     * and persists/publishes the corrected record.
     */
    private suspend fun remapRecord(
        record: VaultItemRecord,
        session: Session,
        force: Boolean = false,
    ): VaultItemRecord {
        val history = historyFor(session, force)
        if (history.isEmpty()) return record
        val remapped = VaultSyncLogic.remapTdFileIds(
            record, history.map { it.toRef() },
            CAPTION_ITEM, CAPTION_PART, CAPTION_THUMB,
        )
        if (remapped == record) return record
        if (sessionValid(session)) {
            val pending = dao.vaultItems(session.accountId, session.kind)
                .firstOrNull { it.itemId == record.itemId }?.pending
                ?: VaultSyncLogic.isPending(remapped)
            persistRecord(remapped, pending, session)
            publishItems(
                currentItems().map {
                    if (it.itemId == record.itemId) remapped else it
                },
            )
        }
        return remapped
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

    /**
     * The external launch threw before any picker appeared. Keep a
     * short grace instead of clearing it: the backgrounding that
     * follows a failed launch must not lock the Vault and throw
     * the user onto the PIN screen (0.4.2 phone test). The next
     * foregrounding ends the grace via [onForeground].
     */
    fun failExternalFlow() {
        externalGraceUntilMs =
            app.televault.core.externalGraceAfterFailure(
                System.currentTimeMillis(),
            )
        touch()
    }

    /** Background lock, respecting an in-flight external picker. */
    fun lockOnBackground() {
        // Record backgrounding even inside grace, so checkAutoLock
        // can lock once the grace expires if the user never came
        // back (picker abandoned to Home). Returning to the
        // foreground clears this in onForeground.
        backgrounded = true
        if (System.currentTimeMillis() < externalGraceUntilMs) return
        lock()
    }

    /** Immediately auto-lock is selected (see [autoLockMinutes]). */
    val autoLockImmediately: Boolean get() = autoLockMinutes < 0

    /**
     * App returned to the foreground (UI lifecycle ON_RESUME). Ends
     * any external-flow grace: the document viewer / picker is back,
     * so the next backgrounding must lock normally instead of
     * riding the leftover grace window.
     */
    fun onForeground() {
        backgrounded = false
        if (externalGraceUntilMs > 0L) {
            endExternalFlow()
        } else {
            touch()
        }
        checkAutoLock()
    }

    /**
     * Locks immediately: session detached, decryptors closed,
     * plaintext temps deleted, and [lockGeneration] bumped so any
     * in-flight unlock/rotation/item op aborts before committing.
     * The master-key array itself is zeroed at once unless an
     * auth/rotation/crypto op is still using it, in which case
     * zeroing is deferred until that op releases it (it will abort
     * on the generation check). A pending Recovery Key is kept
     * until the user saves it or regenerates: losing it on lock
     * could lock the user out of a fresh Vault forever. Also the
     * entry point for account remove/reset wiring.
     */
    fun lock() {
        val generation = lockGeneration.incrementAndGet()
        synchronized(masterLock) {
            val master = masterKey
            masterKey = null
            if (master != null) {
                if (masterUsers.get() <= 0) {
                    master.fill(0)
                } else {
                    parkedWipes += master
                }
            }
        }
        sessionAccountId = null
        unlockedViaRecovery = false
        externalGraceUntilMs = 0L
        tombstones = emptyMap()
        tombstoneScope = null
        localDecodeFailures = 0
        manifestDecodeFailures = 0
        decodeKind = null
        historyCacheKey = null
        historyCache = emptyList()
        synchronized(activeDecryptors) {
            activeDecryptors.forEach { runCatching { it.close() } }
            activeDecryptors.clear()
        }
        // Plaintext temp files must not outlive the unlocked session,
        // and neither may audio playing from one (the open file
        // would keep playing after deletion, title in notification).
        if (AudioPlayback.state.value.tracks.any {
                it.uri.contains("vault-open")
            }
        ) {
            AudioPlayback.stop(context)
        }
        cleanupPlaintextTemps()
        scope.launch {
            val vaults = runCatching { dao.vaultsForAccount(accountId()) }
                .getOrDefault(emptyList())
            // A fast re-unlock may have finished meanwhile.
            if (generation != lockGeneration.get()) return@launch
            if (_state.value is VaultState.Unlocked && masterKey != null) {
                return@launch
            }
            _state.value = if (vaults.any { it.kind == FolderInfo.KIND_VAULT }) {
                VaultState.Locked(
                    hasDecoy = vaults.any { it.kind == FolderInfo.KIND_DECOY },
                )
            } else if (vaults.any { it.kind == FolderInfo.KIND_DECOY }) {
                VaultState.Locked(
                    hasDecoy = true,
                    error = "Vault channel not found yet. Check the " +
                        "connection and tap \"Check again\".",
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
        // 4-digit PINs stay valid (existing Vaults); the UI pushes
        // for 6+ on setup/change.
        require(pin.length in 4..12 && pin.all { it.isDigit() }) {
            "PIN must be 4-12 digits"
        }
    }

    private fun requireForeground() {
        check(!backgrounded) { "Vault is locked in the background" }
    }

    suspend fun setupVault(pin: String): String {
        val generation = lockGeneration.get()
        return authMutex.withLock {
            requireValidPin(pin)
            requireForeground()
            check(generation == lockGeneration.get()) {
                "Vault was locked; try again"
            }
            // Re-check the Registry/rows right before creating: a
            // Vault created on another phone must never be duplicated
            // (that orphans its channel and every file in it). A
            // failed Registry load aborts setup instead of guessing.
            // (ensureFoldersLoaded caches; a forced Registry re-sync
            // API in the repository is still needed for a Vault
            // created after this login — see refresh().)
            repository.ensureFoldersLoaded()
            val account = accountId()
            adoptPlaceholderVaultRows(account)
            val existing = dao.vaultsForAccount(account)
            require(existing.isEmpty()) {
                "Vault already exists — unlock it instead"
            }
            val recoveryKey = VaultCrypto.generateRecoveryKey()
            createVault(
                FolderInfo.KIND_VAULT, pin, recoveryKey,
                account = account, generation = generation,
            )
            // Park the key where the UI overlay shows it over any
            // state; it survives a lock until saved/regenerated.
            parkPendingRecoveryKey(recoveryKey, isDecoy = false)
            if (_state.value !is VaultState.Unlocked) {
                // Locked/backgrounded during setup: the Vault now
                // exists, so never fall back to the setup screen.
                _state.value = VaultState.Locked(hasDecoy = false)
            }
            recoveryKey
        }
    }

    /** Creates the decoy Vault (real Vault must be unlocked). */
    suspend fun setupDecoy(pin: String) {
        val generation = lockGeneration.get()
        authMutex.withLock {
            val session = captureSession()
                ?: throw IllegalStateException("Unlock the Vault first")
            val unlocked = _state.value as? VaultState.Unlocked
                ?: throw IllegalStateException("Unlock the Vault first")
            require(!unlocked.isDecoy) { "Already in the decoy Vault" }
            requireValidPin(pin)
            require(
                dao.vaultForAccount(session.accountId, FolderInfo.KIND_DECOY) == null,
            ) { "Decoy Vault already exists" }
            // The decoy PIN must not open the real Vault.
            val real = dao.vaultForAccount(
                session.accountId, FolderInfo.KIND_VAULT,
            )?.let { ensureWrappedKeys(it) }
            if (real != null && real.wrappedPin.isNotBlank()) {
                val opensReal = withContext(Dispatchers.Default) {
                    runCatching {
                        VaultCrypto.unwrapMasterKey(real.wrappedPin, pin)
                    }.isSuccess
                }
                require(!opensReal) {
                    "Decoy PIN must be different from the Vault PIN"
                }
            }
            check(generation == lockGeneration.get() && sessionValid(session)) {
                "Vault was locked; decoy not created"
            }
            val recoveryKey = VaultCrypto.generateRecoveryKey()
            createVault(
                FolderInfo.KIND_DECOY, pin, recoveryKey,
                unlockAfter = false,
                account = session.accountId, generation = generation,
            )
            parkPendingRecoveryKey(recoveryKey, isDecoy = true)
            if (sessionValid(session)) {
                setMessage("Decoy Vault created. Its PIN opens an empty Vault.")
            }
        }
    }

    private suspend fun createVault(
        kind: String,
        pin: String,
        recoveryKey: String,
        unlockAfter: Boolean = true,
        account: String,
        generation: Long,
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
                    accountId = account,
                    kind = kind,
                    chatId = chatId,
                    keyMessageId = keyMessageId,
                    wrappedPin = wrappedPin,
                    wrappedRecovery = wrappedRecovery,
                    createdAtMs = System.currentTimeMillis(),
                ),
            )
            // Only persist the Registry from the account that owns
            // the new Vault; a mid-setup account switch must not
            // write this channel into another account's Registry.
            // refresh() heals a skipped persist on the next entry.
            if (repository.accountStamp() == account) {
                runCatching { repository.persistRegistryNow() }
            }
            // Enter the session only if no lock/background/account
            // change intervened; the Vault exists either way and the
            // Recovery Key dialog still shows on return.
            if (unlockAfter && generation == lockGeneration.get() &&
                !backgrounded && repository.accountStamp() == account
            ) {
                synchronized(masterLock) { masterKey = master.copyOf() }
                activeKind = kind
                sessionAccountId = account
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
    suspend fun unlock(pin: String): Boolean {
        val generation = lockGeneration.get()
        return authMutex.withLock {
            if (_state.value is VaultState.Unlocked) return@withLock true
            // A lock that intervened while queued (backgrounding)
            // cancels this attempt; it must not unlock in background.
            if (generation != lockGeneration.get() || backgrounded) {
                return@withLock false
            }
            wrongPinDelay()
            if (generation != lockGeneration.get() || backgrounded) {
                return@withLock false
            }
            val account = accountId()
            adoptPlaceholderVaultRows(account)
            val vaults = dao.vaultsForAccount(account)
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
                    return@withLock finishUnlock(
                        kind, master, viaRecovery = false,
                        account = account, generation = generation,
                    )
                }
                if (generation != lockGeneration.get() || backgrounded) {
                    return@withLock false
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
    }

    /** Recovery-Key unlock; tries the real Vault, then the decoy. */
    suspend fun unlockWithRecovery(recoveryKey: String): Boolean {
        val generation = lockGeneration.get()
        return authMutex.withLock {
            if (_state.value is VaultState.Unlocked) return@withLock true
            if (generation != lockGeneration.get() || backgrounded) {
                return@withLock false
            }
            wrongPinDelay()
            if (generation != lockGeneration.get() || backgrounded) {
                return@withLock false
            }
            val account = accountId()
            adoptPlaceholderVaultRows(account)
            val vaults = dao.vaultsForAccount(account)
            // A mistyped key fails its checksum before any unwrap
            // attempt: say so plainly and do not count it as a
            // wrong try (no growing delay for a copying mistake).
            val normalizedKey = runCatching {
                VaultCrypto.normalizeRecoveryKey(recoveryKey)
            }.getOrNull()
            if (normalizedKey == null) {
                _state.value = VaultState.Locked(
                    hasDecoy = vaults.any {
                        it.kind == FolderInfo.KIND_DECOY
                    },
                    error = "That Recovery Key looks mistyped — " +
                        "check each group and try again.",
                )
                return@withLock false
            }
            for (kind in listOf(FolderInfo.KIND_VAULT, FolderInfo.KIND_DECOY)) {
                val vault = vaults.firstOrNull { it.kind == kind } ?: continue
                val withKeys = runCatching { ensureWrappedKeys(vault) }
                    .getOrDefault(vault)
                if (withKeys.wrappedRecovery.isBlank()) continue
                val master = withContext(Dispatchers.Default) {
                    runCatching {
                        VaultCrypto.unwrapMasterKey(
                            withKeys.wrappedRecovery,
                            normalizedKey,
                        )
                    }.getOrNull()
                }
                if (master != null) {
                    val ok = finishUnlock(
                        kind, master, viaRecovery = true,
                        account = account, generation = generation,
                    )
                    if (ok) {
                        setMessage(
                            "Unlocked with Recovery Key. Set a new PIN " +
                                "in Vault settings.",
                        )
                    }
                    return@withLock ok
                }
                if (generation != lockGeneration.get() || backgrounded) {
                    return@withLock false
                }
            }
            recordWrongPin()
            _state.value = VaultState.Locked(
                hasDecoy = vaults.any { it.kind == FolderInfo.KIND_DECOY },
                error = "Wrong Recovery Key",
            )
            false
        }
    }

    /**
     * Atomically enters the unlocked session; on any failure (or a
     * lock/background/account change during the load) the master
     * key is wiped and the Vault stays Locked.
     */
    private suspend fun finishUnlock(
        kind: String,
        master: ByteArray,
        viaRecovery: Boolean,
        account: String,
        generation: Long,
    ): Boolean {
        if (generation != lockGeneration.get() || backgrounded ||
            !stampMatches(account)
        ) {
            master.fill(0)
            return false
        }
        synchronized(masterLock) { masterKey = master }
        activeKind = kind
        sessionAccountId = account
        unlockedViaRecovery = viaRecovery
        val session = Session(account, kind, generation)
        return try {
            loadItems(session)
            if (_state.value !is VaultState.Unlocked ||
                !sessionValid(session) || backgrounded
            ) {
                throw IllegalStateException("Vault load failed")
            }
            clearWrongPins()
            touch()
            true
        } catch (e: Exception) {
            synchronized(masterLock) {
                if (masterKey === master) {
                    masterKey = null
                    if (masterUsers.get() <= 0) {
                        master.fill(0)
                    } else {
                        parkedWipes += master
                    }
                } else {
                    // lock() already detached it; it is wiped there
                    // or parked until its users release it.
                    if (master !in parkedWipes && masterUsers.get() <= 0) {
                        master.fill(0)
                    }
                }
            }
            if (sessionAccountId == account && activeKind == kind) {
                sessionAccountId = null
                unlockedViaRecovery = false
            }
            // Do not stomp a newer session/state.
            if (generation == lockGeneration.get() &&
                _state.value !is VaultState.Unlocked
            ) {
                _state.value = VaultState.Locked(
                    hasDecoy = runCatching {
                        dao.vaultsForAccount(account)
                            .any { it.kind == FolderInfo.KIND_DECOY }
                    }.getOrDefault(false),
                    error = "Could not open Vault: ${e.message}",
                )
            } else if (_state.value is VaultState.Unlocked &&
                masterKey == null
            ) {
                // Locked during load: loadItems may have published
                // Unlocked just before the lock landed.
                _state.value = VaultState.Locked(
                    hasDecoy = runCatching {
                        dao.vaultsForAccount(account)
                            .any { it.kind == FolderInfo.KIND_DECOY }
                    }.getOrDefault(false),
                )
            }
            false
        }
    }

    /**
     * Changes the PIN of the currently unlocked Vault. The current
     * PIN must be re-entered, except in a Recovery-Key session
     * (where the PIN is by definition forgotten). Aborts without
     * committing if the Vault locks/backgrounds or the account
     * changes mid-rotation; the master key is held via
     * [acquireMaster] so a racing lock cannot zero it in use.
     */
    suspend fun changePin(currentPin: String, newPin: String) {
        val generation = lockGeneration.get()
        authMutex.withLock {
            requireValidPin(newPin)
            requireForeground()
            val session = captureSession()
                ?: throw IllegalStateException("Vault is locked")
            check(session.generation == generation) {
                "Vault was locked; PIN not changed"
            }
            val master = acquireMaster()
                ?: throw IllegalStateException("Vault is locked")
            try {
                val vault = dao.vaultForAccount(session.accountId, session.kind)
                    ?.let { ensureWrappedKeys(it, strict = true) }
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
                // The new PIN must not also open the other
                // (real/decoy) Vault: unlock tries the real PIN
                // first, so a collision would silently make the
                // decoy unreachable.
                val otherKind = if (session.kind == FolderInfo.KIND_VAULT) {
                    FolderInfo.KIND_DECOY
                } else {
                    FolderInfo.KIND_VAULT
                }
                val other = dao.vaultForAccount(session.accountId, otherKind)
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
                // Last check before committing the rotation.
                check(sessionValid(session) && !backgrounded) {
                    "Vault was locked; PIN not changed"
                }
                val keyMessageId = repository.sendVaultText(
                    vault.chatId,
                    VaultKeyHeader.encode(wrappedPin, vault.wrappedRecovery),
                    editMessageId = vault.keyMessageId,
                )
                // Remote header is committed; always mirror locally
                // for consistency even if a lock landed during send.
                dao.upsertVault(
                    vault.copy(
                        keyMessageId = keyMessageId, wrappedPin = wrappedPin,
                    ),
                )
                if (sessionValid(session)) {
                    unlockedViaRecovery = false
                    setMessage("PIN changed.")
                }
            } finally {
                releaseMaster()
            }
        }
    }

    /**
     * Creates a NEW Recovery Key for the currently unlocked Vault,
     * after re-entering the current PIN, under [authMutex] like
     * every other rotation. The old Recovery Key stops working
     * immediately. The new key is parked in [pendingRecoveryKey]
     * (kept across a lock until saved) and also returned.
     */
    suspend fun regenerateRecoveryKey(currentPin: String): String {
        val generation = lockGeneration.get()
        return authMutex.withLock {
            requireForeground()
            val session = captureSession()
                ?: throw IllegalStateException("Vault is locked")
            check(session.generation == generation) {
                "Vault was locked; Recovery Key not changed"
            }
            val master = acquireMaster()
                ?: throw IllegalStateException("Vault is locked")
            try {
                val vault = dao.vaultForAccount(session.accountId, session.kind)
                    ?: throw IllegalStateException("Vault not found")
                val withKeys = ensureWrappedKeys(vault, strict = true)
                val unwrapped = withContext(Dispatchers.Default) {
                    runCatching {
                        VaultCrypto.unwrapMasterKey(
                            withKeys.wrappedPin, currentPin,
                        )
                    }.getOrNull()
                }
                val pinOk = unwrapped != null &&
                    unwrapped.contentEquals(master)
                unwrapped?.fill(0)
                require(pinOk) { "Wrong PIN" }
                val recoveryKey = VaultCrypto.generateRecoveryKey()
                val wrappedRecovery = withContext(Dispatchers.Default) {
                    VaultCrypto.wrapMasterKey(
                        master,
                        VaultCrypto.normalizeRecoveryKey(recoveryKey),
                    )
                }
                check(sessionValid(session) && !backgrounded) {
                    "Vault was locked; Recovery Key not changed"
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
                parkPendingRecoveryKey(
                    recoveryKey,
                    isDecoy = session.kind == FolderInfo.KIND_DECOY,
                )
                if (sessionValid(session)) {
                    setMessage(
                        "New Recovery Key created. The old one no " +
                            "longer works.",
                    )
                }
                recoveryKey
            } finally {
                releaseMaster()
            }
        }
    }

    // ---- item loading / manifest sync ----

    private fun recordCipher(record: VaultItemRecord): String =
        withMaster { master -> recordCipher(record, master) }
            ?: throw IllegalStateException("Vault is locked")

    private fun recordCipher(
        record: VaultItemRecord,
        master: ByteArray,
    ): String {
        val blob = VaultCrypto.encryptBytes(
            VaultRecordCodec.encode(record).toByteArray(Charsets.UTF_8),
            master,
            aad = "record:${record.itemId}",
        )
        return Base64.encodeToString(blob, Base64.NO_WRAP)
    }

    private fun decodeRecord(
        entity: VaultItemEntity,
        master: ByteArray,
    ): VaultItemRecord? = runCatching {
        val plain = VaultCrypto.decryptBytes(
            Base64.decode(entity.recordCipher, Base64.NO_WRAP),
            master,
            aad = "record:${entity.itemId}",
        )
        VaultRecordCodec.decode(String(plain, Charsets.UTF_8))
    }.getOrNull()

    private fun manifestDirtyKey(account: String, kind: String) =
        "manifest_dirty_${account}_$kind"

    private fun markManifestDirty(session: Session) {
        prefs.edit()
            .putBoolean(manifestDirtyKey(session.accountId, session.kind), true)
            .apply()
    }

    /** Vault blob upload, serialized against other Vault uploads. */
    private suspend fun uploadBlob(
        file: File,
        chatId: Long,
        caption: String,
    ) = uploadMutex.withLock {
        repository.uploadVaultBlob(file, chatId, caption)
    }

    private suspend fun loadItems(session: Session) {
        decodeKind = session.kind
        localDecodeFailures = 0
        manifestDecodeFailures = 0
        lastManifestError = null
        val entities = dao.vaultItems(session.accountId, session.kind)
        val pendingIds = entities.filter { it.pending }
            .map { it.itemId }.toSet()
        val local = withMasterSuspend { master ->
            withContext(Dispatchers.Default) {
                entities.mapNotNull { decodeRecord(it, master) }
            }
        } ?: throw IllegalStateException("Vault is locked")
        localDecodeFailures = entities.size - local.size
        // Persisted tombstones apply even when the manifest cannot
        // be fetched: a moved-out/deleted file must not ghost back.
        var items = local.filter {
            it.itemId !in tombstonesFor(session.accountId, session.kind)
        }
        var syncError: String? = null
        // Manifest is the cross-phone truth; merge by itemId, newest
        // wins, tombstones always delete.
        runCatching { syncFromManifest(session, local, pendingIds) }
            .onSuccess { merged -> if (merged != null) items = merged }
            .onFailure {
                Diagnostics.log("vault", "manifest sync failed: ${it.message}")
                syncError = it.message
                lastManifestError = it.message
            }
        if (!sessionValid(session) || backgrounded) {
            throw IllegalStateException("Vault was locked while opening")
        }
        // New-phone restore: stored tdFileIds are from the other
        // phone's TDLib database. Remap every record from channel
        // history now (one fetch, cached) and persist corrections,
        // so download/thumbnail/export work immediately.
        items = runCatching {
            val history = historyFor(session)
            if (history.isEmpty()) {
                items
            } else {
                val refs = history.map { it.toRef() }
                items.map { record ->
                    val remapped = VaultSyncLogic.remapTdFileIds(
                        record, refs,
                        CAPTION_ITEM, CAPTION_PART, CAPTION_THUMB,
                    )
                    if (remapped != record && sessionValid(session)) {
                        persistRecord(
                            remapped, record.itemId in pendingIds, session,
                        )
                    }
                    remapped
                }
            }
        }.getOrDefault(items)
        if (!sessionValid(session) || backgrounded) {
            throw IllegalStateException("Vault was locked while opening")
        }
        val warnings = ArrayList<String>()
        if (decodeFailures > 0) {
            warnings += "$decodeFailures Vault record(s) could not " +
                "be read. Manifest sync is paused so nothing is " +
                "overwritten; your files are still in the Vault " +
                "channel."
        }
        if (syncError != null) {
            warnings += "Could not sync the Vault manifest " +
                "($syncError). Showing this phone's copy; sync " +
                "retries on next unlock."
        }
        _state.value = VaultState.Unlocked(
            kind = session.kind,
            items = items.sortedByDescending { it.meta.createdAtMs },
            message = warnings.joinToString(" ").ifBlank { null },
        )
        // A previous manifest push failed (offline): retry now that
        // we are unlocked and have merged the remote manifest.
        if (prefs.getBoolean(
                manifestDirtyKey(session.accountId, session.kind), false,
            ) && decodeFailures == 0
        ) {
            scope.launch {
                runCatching { pushManifest(session) }
                    .onFailure {
                        if (sessionValid(session)) {
                            setMessage(
                                "Manifest sync failed: ${it.message}. " +
                                    "It will retry on next unlock.",
                                session,
                            )
                        }
                    }
            }
        }
    }

    /**
     * Remote manifest records + tombstones from the NEWEST manifest
     * message, or null only when history was read successfully and
     * no manifest exists yet. Any fetch/download/decrypt failure
     * throws: callers must not treat "could not read" as "empty"
     * and overwrite the remote manifest.
     */
    private suspend fun fetchRemoteManifest(
        session: Session,
    ): Pair<List<VaultItemRecord>, Map<String, Long>>? {
        val vault = dao.vaultForAccount(session.accountId, session.kind)
            ?: return null
        val history = repository.vaultHistory(vault.chatId)
        cacheHistory(session.accountId, session.kind, vault.chatId, history)
        val manifestMessage = VaultSyncLogic.newestManifest(
            history.map { it.toRef() }, CAPTION_MANIFEST,
        ) ?: return null
        val blob = repository.downloadVaultBlob(manifestMessage.tdFileId)
            ?: throw IllegalStateException("manifest download failed")
        if (blob.length() > 64L * 1024 * 1024) {
            throw IllegalStateException("manifest is too large")
        }
        val plain = withMasterSuspend { master ->
            withContext(Dispatchers.IO) {
                VaultCrypto.decryptBytes(
                    blob.readBytes(), master, aad = AAD_MANIFEST,
                )
            }
        } ?: throw IllegalStateException("Vault is locked")
        val text = String(plain, Charsets.UTF_8)
        val records = VaultRecordCodec.decodeManifest(text)
        val chunks = text.split("\n---\n").count {
            it.isNotBlank() && !it.trimStart().startsWith("tomb=")
        }
        if (decodeKind == session.kind) {
            manifestDecodeFailures = (chunks - records.size).coerceAtLeast(0)
        }
        if (vault.manifestMessageId != manifestMessage.messageId) {
            dao.upsertVault(
                vault.copy(manifestMessageId = manifestMessage.messageId),
            )
        }
        return records to VaultRecordCodec.decodeTombstones(text)
    }

    private suspend fun syncFromManifest(
        session: Session,
        local: List<VaultItemRecord>,
        pendingIds: Set<String>,
    ): List<VaultItemRecord>? {
        val (remote, remoteTombstones) = fetchRemoteManifest(session)
            ?: return null
        val allTombstones = recordTombstones(
            session.accountId, session.kind, remoteTombstones,
        )
        val merged = VaultSyncLogic.mergeRecords(
            local, remote, allTombstones, pendingIds,
        )
        val mergedIds = merged.map { it.itemId }.toSet()
        (local.map { it.itemId }.toSet() - mergedIds).forEach { id ->
            dao.deleteVaultItem(session.accountId, session.kind, id)
            dao.deleteVaultParts(session.accountId, session.kind, id)
        }
        if (sessionValid(session)) {
            merged.forEach { record ->
                persistRecord(record, record.itemId in pendingIds, session)
            }
        }
        return merged
    }

    /**
     * Uploads the encrypted manifest. Merges the remote manifest
     * first so an offline/partial local state can never overwrite
     * records it has not seen; if the remote manifest cannot be
     * read, the push aborts (dirty flag set, retried on next
     * unlock) instead of overwriting it. Pending uploads are never
     * published. Failures surface via [lastManifestError] and the
     * thrown exception, never silently.
     */
    private suspend fun pushManifest(session: Session) =
        manifestMutex.withLock {
            if (!sessionValid(session)) {
                markManifestDirty(session)
                lastManifestError = "Vault locked before sync"
                throw IllegalStateException(
                    "Manifest sync pending: Vault locked",
                )
            }
            if (decodeFailures > 0) {
                // A corrupt record must not be silently dropped
                // from the manifest by overwriting it.
                markManifestDirty(session)
                lastManifestError =
                    "$decodeFailures record(s) unreadable"
                throw IllegalStateException(
                    "Manifest not updated: $decodeFailures " +
                        "record(s) unreadable",
                )
            }
            val vault = dao.vaultForAccount(session.accountId, session.kind)
                ?: throw IllegalStateException("Vault not found")
            try {
                val pendingIds = dao.vaultItems(
                    session.accountId, session.kind,
                ).filter { it.pending }.map { it.itemId }.toSet()
                var records = currentItems()
                // Throws on fetch failure: no overwrite, see above.
                val remote = fetchRemoteManifest(session)
                val allTombstones = if (remote != null) {
                    recordTombstones(
                        session.accountId, session.kind, remote.second,
                    )
                } else {
                    tombstonesFor(session.accountId, session.kind)
                }
                if (remote != null) {
                    records = VaultSyncLogic.mergeRecords(
                        records, remote.first, allTombstones, pendingIds,
                    )
                    if (sessionValid(session)) {
                        publishItems(records, session)
                    }
                } else {
                    records = records.filter {
                        it.itemId !in allTombstones
                    }
                }
                val publishable = VaultSyncLogic.manifestRecords(
                    records, pendingIds,
                )
                check(sessionValid(session)) {
                    "Vault was locked; manifest sync pending"
                }
                val plain = VaultRecordCodec.encodeManifest(
                    publishable, allTombstones,
                ).toByteArray(Charsets.UTF_8)
                val blob = withMaster { master ->
                    VaultCrypto.encryptBytes(plain, master, aad = AAD_MANIFEST)
                } ?: throw IllegalStateException("Vault is locked")
                val temp = File(
                    File(context.cacheDir, "vault-upload").apply { mkdirs() },
                    "${UUID.randomUUID()}.bin",
                )
                try {
                    withContext(Dispatchers.IO) { temp.writeBytes(blob) }
                    check(sessionValid(session)) {
                        "Vault was locked; manifest sync pending"
                    }
                    val uploaded = uploadBlob(
                        temp, vault.chatId, CAPTION_MANIFEST,
                    ) ?: throw IllegalStateException("Manifest upload failed")
                    val oldManifest = vault.manifestMessageId
                    // Mirror the new manifest id locally even if a
                    // lock landed during upload (consistency); only
                    // delete the old message from the owning account.
                    val latest = dao.vaultForAccount(
                        session.accountId, session.kind,
                    ) ?: vault
                    dao.upsertVault(
                        latest.copy(manifestMessageId = uploaded.messageId),
                    )
                    if (oldManifest != 0L &&
                        oldManifest != uploaded.messageId &&
                        repository.accountStamp() == session.accountId
                    ) {
                        runCatching {
                            repository.deleteVaultMessages(
                                vault.chatId, listOf(oldManifest),
                            )
                        }
                    }
                    prefs.edit().remove(
                        manifestDirtyKey(session.accountId, session.kind),
                    ).apply()
                    lastManifestError = null
                    historyCacheKey = null
                } finally {
                    temp.delete()
                }
            } catch (e: Exception) {
                markManifestDirty(session)
                lastManifestError = e.message ?: "unknown error"
                throw e
            }
        }

    private fun setBusy(
        busy: Boolean,
        message: String? = null,
        session: Session? = null,
    ) {
        if (session != null && !sessionValid(session)) return
        val current = _state.value as? VaultState.Unlocked ?: return
        if (session != null && current.kind != session.kind) return
        _state.value = current.copy(
            busy = busy, message = message ?: current.message,
        )
    }

    private fun setMessage(message: String, session: Session? = null) {
        if (session != null && !sessionValid(session)) return
        val current = _state.value as? VaultState.Unlocked ?: return
        if (session != null && current.kind != session.kind) return
        _state.value = current.copy(message = message)
    }

    private fun publishItems(
        items: List<VaultItemRecord>,
        session: Session? = null,
    ) {
        if (session != null && !sessionValid(session)) return
        val current = _state.value as? VaultState.Unlocked ?: return
        if (session != null && current.kind != session.kind) return
        _state.value = current.copy(
            items = items.sortedByDescending { it.meta.createdAtMs },
        )
    }

    private suspend fun persistRecord(
        record: VaultItemRecord,
        pending: Boolean,
        session: Session,
        master: ByteArray? = null,
    ) {
        dao.upsertVaultItem(
            VaultItemEntity(
                accountId = session.accountId,
                kind = session.kind,
                itemId = record.itemId,
                recordCipher = if (master != null) {
                    recordCipher(record, master)
                } else {
                    recordCipher(record)
                },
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

    /**
     * Imports phone files picked by Uri; deletes the source after
     * success. Batches are serialized with export/resume
     * ([transferMutex]) and bound to the session captured here: a
     * lock or account switch mid-batch keeps remaining sources
     * untouched outside the Vault.
     */
    fun importUris(uris: List<Uri>, album: String) {
        if (uris.isEmpty()) return
        val session = captureSession()
        if (session == null) {
            // Locked while picking (grace expired): never touch the
            // sources, they stay exactly where they were.
            Diagnostics.log("vault", "import skipped: Vault locked")
            return
        }
        scope.launch {
            transferMutex.withLock {
                touch()
                setBusy(true, "Encrypting and uploading to Vault…", session)
                var ok = 0
                var failed = 0
                var notDeleted = 0
                for (uri in uris) {
                    if (!sessionValid(session)) {
                        failed++
                        continue
                    }
                    val prepared = runCatching { prepareUri(uri, album) }
                        .getOrNull()
                    if (prepared == null) {
                        failed++
                        continue
                    }
                    val imported = runCatching {
                        importPrepared(prepared, session)
                    }.getOrDefault(false)
                    if (imported) {
                        ok++
                        if (!sessionValid(session) ||
                            !runCatching { prepared.deleteAfter() }
                                .getOrDefault(false)
                        ) {
                            notDeleted++
                        }
                    } else {
                        failed++
                    }
                    if (prepared.cleanupPlainCopy) prepared.file.delete()
                }
                setBusy(false, session = session)
                setMessage(
                    buildString {
                        append("$ok file(s) moved into the Vault.")
                        if (failed > 0) append(" $failed failed (kept outside).")
                        if (notDeleted > 0) {
                            append(
                                " $notDeleted original(s) could not be " +
                                    "deleted from the phone — delete " +
                                    "them manually.",
                            )
                        }
                        append(manifestWarning())
                    },
                    session,
                )
                touch()
            }
        }
    }

    /** Imports local files (file manager); deletes source after success. */
    fun importLocalFiles(files: List<File>, album: String) {
        if (files.isEmpty()) return
        val session = captureSession() ?: return
        scope.launch {
            transferMutex.withLock {
                touch()
                setBusy(true, "Encrypting and uploading to Vault…", session)
                var ok = 0
                var failed = 0
                var notDeleted = 0
                for (source in files) {
                    if (!sessionValid(session)) {
                        failed++
                        continue
                    }
                    val prepared = runCatching {
                        prepareLocal(source, album, deleteSource = true)
                    }.getOrNull()
                    if (prepared == null) {
                        failed++
                        continue
                    }
                    if (runCatching {
                            importPrepared(prepared, session)
                        }.getOrDefault(false)
                    ) {
                        ok++
                        if (!sessionValid(session) ||
                            !runCatching { prepared.deleteAfter() }
                                .getOrDefault(false)
                        ) {
                            notDeleted++
                        }
                    } else {
                        failed++
                    }
                }
                setBusy(false, session = session)
                setMessage(
                    "$ok file(s) moved into the Vault." +
                        (if (failed > 0) {
                            " $failed failed (kept outside)."
                        } else {
                            ""
                        }) +
                        (if (notDeleted > 0) {
                            " $notDeleted original(s) could not be deleted."
                        } else {
                            ""
                        }) + manifestWarning(),
                    session,
                )
                touch()
            }
        }
    }

    /** Moves TeleVault Gallery files into the Vault (original removed). */
    fun importTeleVaultFiles(entities: List<FileEntity>, album: String) {
        if (entities.isEmpty()) return
        val session = captureSession() ?: return
        scope.launch {
            transferMutex.withLock {
                touch()
                setBusy(true, "Encrypting and uploading to Vault…", session)
                var ok = 0
                var failed = 0
                var notDeleted = 0
                for (entity in entities) {
                    if (!sessionValid(session)) {
                        failed++
                        continue
                    }
                    val path = runCatching {
                        repository.downloadToLocal(
                            entity, reason = "Moving to Vault",
                        )
                    }.getOrNull()
                    if (path == null) {
                        failed++
                        continue
                    }
                    val source = File(path)
                    // Hash/probe on IO, never the caller's thread.
                    val meta = withContext(Dispatchers.IO) {
                        VaultFileMeta(
                            name = entity.name,
                            mimeType = entity.mimeType,
                            // Hash the downloaded bytes themselves:
                            // the index hash can be blank/stale.
                            sizeBytes = source.length(),
                            sha256 = Hashing.sha256Hex(source),
                            createdAtMs = entity.epochSeconds * 1000,
                            album = album,
                            relativePath = entity.relativePath,
                            durationSeconds = entity.durationSeconds,
                        )
                    }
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
                                prepared, session,
                                sourceKind = "televault",
                                sourceChatId = entity.chatId,
                                sourceMessageId = entity.messageId,
                            )
                        }.getOrDefault(false)
                    ) {
                        ok++
                        if (!sessionValid(session) ||
                            !runCatching { prepared.deleteAfter() }
                                .getOrDefault(false)
                        ) {
                            notDeleted++
                        }
                    } else {
                        failed++
                        source.delete()
                    }
                }
                setBusy(false, session = session)
                setMessage(
                    "$ok file(s) moved into the Vault." +
                        (if (failed > 0) {
                            " $failed failed (kept in Gallery)."
                        } else {
                            ""
                        }) +
                        (if (notDeleted > 0) {
                            " $notDeleted still in Gallery — delete manually."
                        } else {
                            ""
                        }) + manifestWarning(),
                    session,
                )
                touch()
            }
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
            val takenAtMs = queryTakenAtMs(uri)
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
                        createdAtMs = takenAtMs.takeIf { it > 0 }
                            ?: System.currentTimeMillis(),
                        album = album.ifBlank { bucket },
                        originalPath = originalPath,
                        durationSeconds = durationOf(copy, mime, name),
                    ),
                    deleteAfter = {
                        // MediaStore delete may need user consent on
                        // some phones; All files access path delete
                        // is the fallback. Report honestly if both fail.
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

    /** Hash + media probe on IO (was hashing on the main thread). */
    private suspend fun prepareLocal(
        source: File,
        album: String,
        deleteSource: Boolean,
    ): PreparedSource? = withContext(Dispatchers.IO) {
        if (!source.isFile) return@withContext null
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(
                source.extension.lowercase(),
            ) ?: "application/octet-stream"
        PreparedSource(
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

    /** Original capture time from MediaStore, 0 when unknown. */
    private fun queryTakenAtMs(uri: Uri): Long = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(
                MediaStore.MediaColumns.DATE_TAKEN,
                MediaStore.MediaColumns.DATE_MODIFIED,
            ),
            null, null, null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use 0L
            val taken = if (cursor.isNull(0)) 0L else cursor.getLong(0)
            if (taken > 0) {
                taken
            } else {
                val modified =
                    if (cursor.isNull(1)) 0L else cursor.getLong(1)
                if (modified > 0) modified * 1000 else 0L
            }
        } ?: 0L
    }.getOrDefault(0L)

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
     * returns true, so a failed upload never loses the file. The
     * master key is held for the whole op so a racing lock cannot
     * zero it mid-encrypt; a lock before upload aborts with the
     * pending record kept for Resume.
     */
    private suspend fun importPrepared(
        prepared: PreparedSource,
        session: Session,
        sourceKind: String = "phone",
        sourceChatId: Long = 0,
        sourceMessageId: Long = 0,
    ): Boolean {
        if (!sessionValid(session)) return false
        val master = acquireMaster() ?: return false
        try {
            val vault = dao.vaultForAccount(session.accountId, session.kind)
                ?: return false
            val itemId = UUID.randomUUID().toString()
            val pendingDir = File(context.filesDir, "vault-pending")
                .apply { mkdirs() }
            val encrypted = File(pendingDir, "${session.kind}-$itemId.bin")
            withContext(Dispatchers.IO) {
                prepared.file.inputStream().use { input ->
                    encrypted.outputStream().use { output ->
                        VaultCrypto.encryptStream(
                            input, output, master, prepared.meta,
                        )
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
            // Pending record first: a kill mid-upload leaves a
            // resumable item instead of an orphan blob. Pending
            // records are never published to the manifest.
            persistRecord(record, pending = true, session, master)
            publishItems(currentItems() + record, session)
            if (!sessionValid(session)) return false
            val uploaded = uploadEncryptedBlob(
                record, encrypted, vault.chatId, session,
            )
            if (uploaded == null) {
                setMessage(
                    "Upload paused/failed — \"${prepared.meta.name}\" " +
                        "is kept as a pending Vault item; tap Resume " +
                        "to finish.",
                    session,
                )
                return false
            }
            record = uploaded
            // Deleted (tombstoned) while uploading: do not resurrect.
            if (record.itemId in
                tombstonesFor(session.accountId, session.kind)
            ) {
                encrypted.delete()
                return false
            }
            // Encrypted thumbnail (best effort; never blocks import).
            if (sessionValid(session)) {
                record = uploadThumbnail(record, prepared, session)
            }
            // Preserve a trash/rename that landed during upload.
            currentItems().firstOrNull { it.itemId == record.itemId }
                ?.let { current ->
                    record = record.copy(
                        meta = record.meta.copy(
                            name = current.meta.name,
                            album = current.meta.album,
                        ),
                        trashedAtMs = current.trashedAtMs,
                    )
                }
            // Blob is safely stored; mirror the completed record
            // even if a lock landed during upload, and mark the
            // manifest dirty so the next unlock publishes it.
            persistRecord(record, pending = false, session, master)
            dao.deleteVaultParts(session.accountId, session.kind, itemId)
            markManifestDirty(session)
            publishItems(
                currentItems().map { if (it.itemId == itemId) record else it },
                session,
            )
            // A manifest hiccup (offline) must not report failure
            // and invite a duplicate re-import; it is surfaced in
            // the batch result via manifestWarning().
            if (sessionValid(session)) {
                runCatching { pushManifest(session) }
            }
            encrypted.delete()
            touch()
            return true
        } finally {
            releaseMaster()
        }
    }

    private fun currentItems(): List<VaultItemRecord> =
        (_state.value as? VaultState.Unlocked)?.items ?: emptyList()

    /** Single blob or split parts; returns the completed record. */
    private suspend fun uploadEncryptedBlob(
        record: VaultItemRecord,
        encrypted: File,
        chatId: Long,
        session: Session,
    ): VaultItemRecord? {
        val threshold = repository.splitThresholdBytes
        if (encrypted.length() <= threshold) {
            if (!sessionValid(session)) return null
            val uploaded = uploadBlob(
                encrypted, chatId, "$CAPTION_ITEM${record.itemId}",
            ) ?: return null
            historyCacheKey = null
            return record.copy(
                messageId = uploaded.messageId,
                tdFileId = uploaded.fileId,
                parts = emptyList(),
                updatedAtMs = System.currentTimeMillis(),
            )
        }
        val plan = SplitLogic.plan(encrypted.length(), threshold)
        val doneParts = dao.vaultParts(
            session.accountId, session.kind, record.itemId,
        ).associateBy { it.partIndex }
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
            if (!sessionValid(session)) return null
            val partFile = File(
                File(context.cacheDir, "vault-parts").apply { mkdirs() },
                "${record.itemId}-${part.index}-${UUID.randomUUID()}.bin",
            )
            val created = withContext(Dispatchers.IO) {
                repository.createPartFileFrom(encrypted, part, partFile)
            } ?: run {
                partFile.delete()
                return null
            }
            val uploaded = uploadBlob(
                partFile, chatId,
                "$CAPTION_PART${record.itemId}:${part.index}/${plan.size}",
            )
            partFile.delete()
            if (uploaded == null) return null
            historyCacheKey = null
            dao.upsertVaultPart(
                VaultPartEntity(
                    accountId = session.accountId,
                    kind = session.kind,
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
        val session = captureSession() ?: return
        scope.launch {
            transferMutex.withLock {
                touch()
                setBusy(true, "Resuming Vault upload…", session)
                try {
                    if (!sessionValid(session)) {
                        setMessage("Vault locked; resume cancelled.", session)
                        return@withLock
                    }
                    val vault = dao.vaultForAccount(
                        session.accountId, session.kind,
                    )
                    val encrypted = File(
                        File(context.filesDir, "vault-pending"),
                        "${session.kind}-${record.itemId}.bin",
                    )
                    if (vault == null || !encrypted.exists()) {
                        setMessage(
                            "Pending file is missing; import it again.",
                            session,
                        )
                        return@withLock
                    }
                    val uploaded = uploadEncryptedBlob(
                        record, encrypted, vault.chatId, session,
                    )
                    if (uploaded == null) {
                        setMessage(
                            "Resume did not finish; tap Resume again.",
                            session,
                        )
                        return@withLock
                    }
                    if (uploaded.itemId in
                        tombstonesFor(session.accountId, session.kind)
                    ) {
                        encrypted.delete()
                        setMessage(
                            "Pending item was deleted; upload discarded.",
                            session,
                        )
                        return@withLock
                    }
                    var completed = currentItems()
                        .firstOrNull { it.itemId == uploaded.itemId }
                        ?.let { current ->
                            uploaded.copy(
                                meta = uploaded.meta.copy(
                                    name = current.meta.name,
                                    album = current.meta.album,
                                ),
                                trashedAtMs = current.trashedAtMs,
                            )
                        } ?: uploaded
                    // A resumed item never got its encrypted
                    // thumbnail (that step runs after upload in a
                    // normal import). Generate it from the original
                    // if it is still on the phone, so the grid does
                    // not show a placeholder forever.
                    val original = File(completed.meta.originalPath)
                    if (completed.thumbMessageId == 0L &&
                        completed.meta.originalPath.isNotBlank() &&
                        original.isFile
                    ) {
                        completed = uploadThumbnail(
                            completed,
                            PreparedSource(
                                file = original,
                                meta = completed.meta,
                                deleteAfter = { false },
                                cleanupPlainCopy = false,
                            ),
                            session,
                        )
                    }
                    val master = acquireMaster()
                    try {
                        persistRecord(
                            completed, pending = false, session, master,
                        )
                    } finally {
                        if (master != null) releaseMaster()
                    }
                    dao.deleteVaultParts(
                        session.accountId, session.kind, record.itemId,
                    )
                    markManifestDirty(session)
                    publishItems(
                        currentItems().map {
                            if (it.itemId == record.itemId) completed else it
                        },
                        session,
                    )
                    if (sessionValid(session)) {
                        runCatching { pushManifest(session) }
                    }
                    encrypted.delete()
                    setMessage(
                        "Vault upload finished." +
                            if (completed.meta.originalPath.isNotBlank() &&
                                File(completed.meta.originalPath).isFile
                            ) {
                                " The original is still outside " +
                                    "the Vault — delete it yourself " +
                                    "if you want it only in the Vault."
                            } else {
                                ""
                            } + manifestWarning(),
                        session,
                    )
                } catch (e: Exception) {
                    setMessage(
                        "Resume failed: ${e.message ?: "unknown error"}",
                        session,
                    )
                } finally {
                    setBusy(false, session = session)
                    touch()
                }
            }
        }
    }

    private suspend fun uploadThumbnail(
        record: VaultItemRecord,
        prepared: PreparedSource,
        session: Session,
    ): VaultItemRecord {
        val kind = mediaKindOf(record.meta.mimeType, record.meta.name)
        if (kind == MediaKind.File) return record
        return runCatching {
            val generated = withContext(Dispatchers.IO) {
                Thumbnails.generate(
                    context, prepared.file, record.meta.sha256,
                    record.meta.mimeType, record.meta.name,
                    outputFile = File(
                        File(context.cacheDir, "vault-thumb")
                            .apply { mkdirs() },
                        "${UUID.randomUUID()}.jpg",
                    ),
                )
            } ?: return record
            val plainThumb = try {
                withContext(Dispatchers.IO) { generated.file.readBytes() }
            } finally {
                generated.file.delete()
            }
            val blob = withMaster { master ->
                VaultCrypto.encryptBytes(
                    plainThumb, master, aad = "thumb:${record.itemId}",
                )
            } ?: return record
            val temp = File(
                File(context.cacheDir, "vault-upload").apply { mkdirs() },
                "${UUID.randomUUID()}.bin",
            )
            try {
                withContext(Dispatchers.IO) { temp.writeBytes(blob) }
                val vault = dao.vaultForAccount(
                    session.accountId, session.kind,
                ) ?: return record
                if (!sessionValid(session)) return record
                val uploaded = uploadBlob(
                    temp, vault.chatId, "$CAPTION_THUMB${record.itemId}",
                ) ?: return record
                historyCacheKey = null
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
     * against the blob hash. tdFileIds are remapped from channel
     * history first (new-phone restore), with a forced re-remap and
     * one retry if the download still fails. Serialized so two
     * viewers/exports never write the same cache file at once.
     * Plain content is never written for photo/video viewing.
     */
    suspend fun encryptedLocalCopy(record: VaultItemRecord): File? {
        val session = captureSession() ?: return null
        return runCatching {
            downloadMutex.withLock {
                encryptedLocalCopyLocked(record, session)
            }
        }.getOrNull()
    }

    private suspend fun encryptedLocalCopyLocked(
        recordIn: VaultItemRecord,
        session: Session,
    ): File? {
        var record = remapRecord(recordIn, session)
        val dir = File(context.cacheDir, "vault-enc").apply { mkdirs() }
        val target = File(
            dir,
            "${session.accountId}-${session.kind}-${record.itemId}.bin",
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
        suspend fun downloadOnce(rec: VaultItemRecord): File? {
            if (!rec.isSplit) {
                if (rec.tdFileId == 0) return null
                val blob = repository.downloadVaultBlob(
                    rec.tdFileId, rec.encryptedSha256,
                ) ?: return null
                // Unique temp then rename: a killed copy must not
                // leave a truncated file at the cache path.
                val temp = File(dir, ".${target.name}.${UUID.randomUUID()}.tmp")
                try {
                    withContext(Dispatchers.IO) {
                        blob.inputStream().use { input ->
                            temp.outputStream().use { out ->
                                input.copyTo(out)
                            }
                        }
                    }
                    if (!temp.renameTo(target)) {
                        withContext(Dispatchers.IO) {
                            temp.copyTo(target, overwrite = true)
                        }
                    }
                } finally {
                    temp.delete()
                }
                return target
            }
            val parts = rec.parts.sortedBy { it.partIndex }
            if (parts.size != (parts.firstOrNull()?.totalParts ?: 0)) {
                return null
            }
            val partFiles = ArrayList<File>()
            for (part in parts) {
                if (part.tdFileId == 0) return null
                val blob = repository.downloadVaultBlob(
                    part.tdFileId, part.sha256,
                ) ?: return null
                partFiles += blob
            }
            val temp = File(dir, ".${target.name}.${UUID.randomUUID()}.tmp")
            try {
                withContext(Dispatchers.IO) {
                    temp.outputStream().use { out ->
                        for (partFile in partFiles) {
                            partFile.inputStream().use { input ->
                                input.copyTo(out)
                            }
                        }
                    }
                }
                val ok = withContext(Dispatchers.IO) {
                    temp.length() == rec.encryptedSize &&
                        Hashing.sha256Hex(temp)
                            .equals(rec.encryptedSha256, true)
                }
                if (!ok) return null
                if (!temp.renameTo(target)) {
                    withContext(Dispatchers.IO) {
                        temp.copyTo(target, overwrite = true)
                    }
                }
            } finally {
                temp.delete()
            }
            return target
        }
        downloadOnce(record)?.let { return it }
        // Stale tdFileId (other phone / re-upload): force a fresh
        // history remap and retry once if anything changed.
        val remapped = remapRecord(record, session, force = true)
        if (remapped != record) {
            record = remapped
            return downloadOnce(record)
        }
        return null
    }

    private val thumbBackfillInFlight =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())
    // One backfill at a time: a grid full of old items must not
    // download/decrypt dozens of files at once.
    private val thumbBackfillMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Decrypted thumbnail bitmap, or null (documents / not ready).
     * Old items without an encrypted thumbnail get one backfilled
     * while unlocked (1.0.0): decrypt to temp, generate, encrypt,
     * upload, persist — so the grid stops showing "Photo"
     * placeholders. Plain temp/thumb files are deleted after.
     */
    suspend fun thumbnail(recordIn: VaultItemRecord): Bitmap? {
        val session = captureSession() ?: return null
        return runCatching {
            var record = remapRecord(recordIn, session)
            if (record.thumbTdFileId == 0) {
                val kind = mediaKindOf(record.meta.mimeType, record.meta.name)
                val pending = record.messageId == 0L && record.parts.isEmpty()
                if (kind == MediaKind.File || pending ||
                    record.meta.sizeBytes > 500L * 1024 * 1024 ||
                    !thumbBackfillInFlight.add(record.itemId)
                ) {
                    return@runCatching null
                }
                if (!thumbBackfillMutex.tryLock()) {
                    thumbBackfillInFlight.remove(record.itemId)
                    return@runCatching null
                }
                try {
                    val temp = decryptToTemp(record)
                        ?: return@runCatching null
                    try {
                        val updated = uploadThumbnail(
                            record,
                            PreparedSource(
                                file = temp,
                                meta = record.meta,
                                deleteAfter = { false },
                                cleanupPlainCopy = false,
                            ),
                            session,
                        )
                        if (updated.thumbMessageId == 0L) {
                            return@runCatching null
                        }
                        val master = acquireMaster()
                        try {
                            persistRecord(
                                updated, pending = false, session, master,
                            )
                        } finally {
                            if (master != null) releaseMaster()
                        }
                        publishItems(
                            currentItems().map {
                                if (it.itemId == updated.itemId) {
                                    updated
                                } else {
                                    it
                                }
                            },
                            session,
                        )
                        markManifestDirty(session)
                        if (sessionValid(session)) {
                            runCatching { pushManifest(session) }
                        }
                        record = updated
                    } finally {
                        temp.delete()
                    }
                } finally {
                    thumbBackfillMutex.unlock()
                    thumbBackfillInFlight.remove(record.itemId)
                }
            }
            var blob = repository.downloadVaultBlob(
                record.thumbTdFileId, record.thumbSha256,
            )
            if (blob == null) {
                val remapped = remapRecord(record, session, force = true)
                if (remapped != record && remapped.thumbTdFileId != 0) {
                    record = remapped
                    blob = repository.downloadVaultBlob(
                        record.thumbTdFileId, record.thumbSha256,
                    )
                }
            }
            val file = blob ?: return@runCatching null
            if (!sessionValid(session)) return@runCatching null
            withMasterSuspend { master ->
                withContext(Dispatchers.IO) {
                    val plain = VaultCrypto.decryptBytes(
                        file.readBytes(), master,
                        aad = "thumb:${record.itemId}",
                    )
                    BitmapFactory.decodeByteArray(plain, 0, plain.size)
                }
            }
        }.getOrNull()
    }

    /**
     * Decrypts to a short-lived cache file for opening a document in
     * another app. Deleted on lock; the other app may keep its own
     * copy, which the UI warns about. Unique path per open so two
     * opens never share a plaintext file.
     */
    suspend fun decryptToTemp(record: VaultItemRecord): File? {
        val session = captureSession() ?: return null
        return runCatching {
            val encrypted = encryptedLocalCopy(record)
                ?: return@runCatching null
            val dir = File(
                File(context.cacheDir, "vault-open"), record.itemId,
            ).apply { mkdirs() }
            val safeName = record.meta.name.replace(Regex("[/\\\\]"), "_")
            val target = File(dir, "${UUID.randomUUID()}-$safeName")
            val result = try {
                withMasterSuspend { master ->
                    withContext(Dispatchers.IO) {
                        encrypted.inputStream().use { input ->
                            target.outputStream().use { out ->
                                VaultCrypto.decryptStream(
                                    input, out, master,
                                )
                            }
                        }
                    }
                    target
                }
            } catch (e: Exception) {
                // Never leave a partial plaintext file behind.
                target.delete()
                throw e
            }
            if (result == null || !sessionValid(session)) {
                target.delete()
                return@runCatching null
            }
            touch()
            result
        }.getOrNull()
    }

    /**
     * Moves/copies a file OUT of the Vault. Decrypts to its original
     * path when possible, else Pictures/TeleVault (media) or
     * Download/TeleVault. With [removeFromVault] the encrypted blob
     * is deleted (and tombstoned, so no phone resurrects it) only
     * after the plain file is safely written and hash-verified.
     * Exports are serialized with imports/resume.
     */
    fun exportItem(record: VaultItemRecord, removeFromVault: Boolean) {
        val session = captureSession() ?: return
        if (VaultSyncLogic.isPending(record)) {
            setMessage(
                "\"${record.meta.name}\" is still uploading — resume " +
                    "it or delete it from Trash first.",
                session,
            )
            return
        }
        scope.launch {
            transferMutex.withLock {
                touch()
                setBusy(true, "Decrypting…", session)
                val result = runCatching {
                    exportItemNow(record, removeFromVault, session)
                }
                setBusy(false, session = session)
                setMessage(
                    result.getOrElse {
                        "Export failed: ${it.message ?: "unknown error"}"
                    },
                    session,
                )
                touch()
            }
        }
    }

    private suspend fun exportItemNow(
        recordIn: VaultItemRecord,
        removeFromVault: Boolean,
        session: Session,
    ): String {
        check(sessionValid(session)) { "Vault is locked" }
        val record = remapRecord(recordIn, session)
        val encrypted = encryptedLocalCopy(record)
            ?: throw IllegalStateException("download failed")
        val target = withContext(Dispatchers.IO) { exportTarget(record) }
        val master = acquireMaster()
            ?: throw IllegalStateException("Vault is locked")
        var exportedDisplay = "${target.parentFile?.name}/${target.name}"
        try {
            val directOk = runCatching {
            withContext(Dispatchers.IO) {
                target.parentFile?.mkdirs()
                val temp = File(
                    target.parentFile,
                    ".${target.name}.${UUID.randomUUID()}.tmp",
                )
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
            }.isSuccess
            if (!directOk) {
                // No All-files access (or the folder is not
                // writable): export through MediaStore instead of
                // failing the move-out outright.
                exportedDisplay = exportViaMediaStore(
                    record, encrypted, master,
                ) ?: throw IllegalStateException(
                    "could not write file — allow All files " +
                        "access for TeleVault and try again",
                )
            }
        } finally {
            releaseMaster()
        }
        if (exportedDisplay.startsWith("TeleVault/") ||
            File(target.absolutePath).exists()
        ) {
            MediaScannerConnection.scanFile(
                context, arrayOf(target.absolutePath),
                arrayOf(record.meta.mimeType), null,
            )
        }
        if (removeFromVault) {
            // Move-out is a deletion as far as every other phone is
            // concerned: deleteRecordEverywhere tombstones it
            // (persisted) before the manifest push, so a stale
            // manifest/local index cannot resurrect a ghost.
            check(sessionValid(session)) {
                "Vault locked after export; file is both outside " +
                    "and in the Vault — delete the Vault copy " +
                    "manually if wanted"
            }
            itemMutex.withLock { deleteRecordEverywhere(record, session) }
            runCatching { pushManifest(session) }
            return "Moved out to $exportedDisplay" +
                manifestWarning()
        }
        return "Exported a copy to $exportedDisplay"
    }

    /**
     * MediaStore export fallback (no All-files access needed):
     * decrypt to a private temp, hash-verify, then insert into
     * Pictures/TeleVault, Movies/TeleVault or Download/TeleVault.
     * Returns the display path, or null on failure. The temp plain
     * file is always deleted.
     */
    private suspend fun exportViaMediaStore(
        record: VaultItemRecord,
        encrypted: File,
        master: ByteArray,
    ): String? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return@withContext null
        }
        val dir = File(context.cacheDir, "vault-export")
            .apply { mkdirs() }
        val temp = File(dir, "${UUID.randomUUID()}.tmp")
        try {
            encrypted.inputStream().use { input ->
                temp.outputStream().use { out ->
                    VaultCrypto.decryptStream(input, out, master)
                }
            }
            val sha = Hashing.sha256Hex(temp)
            if (!sha.equals(record.meta.sha256, true)) {
                return@withContext null
            }
            val kind = mediaKindOf(record.meta.mimeType, record.meta.name)
            val (collection, relativePath) = when (kind) {
                MediaKind.Photo ->
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI to
                        "${Environment.DIRECTORY_PICTURES}/TeleVault"
                MediaKind.Video ->
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI to
                        "${Environment.DIRECTORY_MOVIES}/TeleVault"
                MediaKind.File ->
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI to
                        "${Environment.DIRECTORY_DOWNLOADS}/TeleVault"
            }
            val safeName = record.meta.name
                .replace(Regex("[/\\\\]"), "_").ifBlank { "file" }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, record.meta.mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (record.meta.createdAtMs > 0) {
                    put(
                        MediaStore.MediaColumns.DATE_TAKEN,
                        record.meta.createdAtMs,
                    )
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values)
                ?: return@withContext null
            try {
                val out = resolver.openOutputStream(uri)
                    ?: return@withContext null
                out.use { o -> temp.inputStream().use { it.copyTo(o) } }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                return@withContext null
            }
            "TeleVault/$safeName"
        } catch (e: Exception) {
            Diagnostics.log(
                "vault", "MediaStore export failed: ${e.message}",
            )
            null
        } finally {
            temp.delete()
        }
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

    /**
     * Trash/restore, including pending items (a stuck pending item
     * must be trashable, then deletable from Trash). Pending state
     * is preserved from the DAO flag, not just the record shape.
     */
    fun setTrashed(records: List<VaultItemRecord>, trashed: Boolean) {
        val session = captureSession() ?: return
        scope.launch {
            itemMutex.withLock {
                touch()
                runCatching {
                    check(sessionValid(session)) { "Vault is locked" }
                    val targetIds = records.map { it.itemId }.toSet()
                    val pendingIds = dao.vaultItems(
                        session.accountId, session.kind,
                    ).filter { it.pending }.map { it.itemId }.toSet()
                    val now = System.currentTimeMillis()
                    val updated = currentItems().map { item ->
                        if (item.itemId in targetIds) {
                            item.copy(
                                trashedAtMs = if (trashed) now else 0,
                                updatedAtMs = now,
                            )
                        } else {
                            item
                        }
                    }
                    val changed = updated.filter { it.itemId in targetIds }
                    changed.forEach {
                        persistRecord(
                            it, it.itemId in pendingIds, session,
                        )
                    }
                    if (changed.isNotEmpty()) markManifestDirty(session)
                    publishItems(updated, session)
                    if (changed.isNotEmpty()) {
                        runCatching { pushManifest(session) }
                    }
                    setMessage(
                        (if (trashed) {
                            "${changed.size} file(s) moved to Vault Trash."
                        } else {
                            "${changed.size} file(s) restored."
                        }) + manifestWarning(),
                        session,
                    )
                }.onFailure {
                    setMessage(
                        "Trash update failed: ${it.message}", session,
                    )
                }
                touch()
            }
        }
    }

    /** Permanent delete: blobs, thumbnail, record, pending file. */
    fun deletePermanently(records: List<VaultItemRecord>) {
        val session = captureSession() ?: return
        scope.launch {
            itemMutex.withLock {
                touch()
                setBusy(true, "Deleting…", session)
                var deleted = 0
                var failed = 0
                for (record in records) {
                    if (!sessionValid(session)) {
                        failed++
                        continue
                    }
                    if (runCatching {
                            deleteRecordEverywhere(record, session)
                        }.isSuccess
                    ) {
                        deleted++
                    } else {
                        failed++
                    }
                }
                val manifestOk = if (deleted > 0) {
                    runCatching { pushManifest(session) }.isSuccess
                } else {
                    true
                }
                setBusy(false, session = session)
                setMessage(
                    buildString {
                        append("$deleted file(s) deleted permanently.")
                        if (failed > 0) {
                            append(" $failed could not be deleted.")
                        }
                        if (!manifestOk) {
                            append(" Sync will retry on next unlock.")
                        }
                        append(manifestWarning())
                    },
                    session,
                )
                touch()
            }
        }
    }

    /**
     * Deletes one record everywhere and records a persisted
     * tombstone (scoped to account+kind) BEFORE returning, so the
     * manifest merge on any phone drops it instead of resurrecting
     * it — including move-out deletes and pending items that a
     * legacy manifest may have published.
     */
    private suspend fun deleteRecordEverywhere(
        record: VaultItemRecord,
        session: Session,
    ) {
        check(sessionValid(session)) { "Vault is locked" }
        val vault = dao.vaultForAccount(session.accountId, session.kind)
        // Pending split uploads keep part message IDs only in DAO rows.
        val partMessageIds = dao.vaultParts(
            session.accountId, session.kind, record.itemId,
        ).map { it.messageId }
        val messageIds = (record.allMessageIds + partMessageIds)
            .distinct().filter { it != 0L }
        if (vault != null && messageIds.isNotEmpty()) {
            repository.deleteVaultMessages(vault.chatId, messageIds)
            historyCacheKey = null
        }
        recordTombstones(
            session.accountId, session.kind,
            mapOf(record.itemId to System.currentTimeMillis()),
        )
        markManifestDirty(session)
        dao.deleteVaultItem(session.accountId, session.kind, record.itemId)
        dao.deleteVaultParts(session.accountId, session.kind, record.itemId)
        File(
            File(context.filesDir, "vault-pending"),
            "${session.kind}-${record.itemId}.bin",
        ).delete()
        File(
            File(context.cacheDir, "vault-enc"),
            "${session.accountId}-${session.kind}-${record.itemId}.bin",
        ).delete()
        publishItems(
            currentItems().filter { it.itemId != record.itemId }, session,
        )
    }

    /** Vault Trash older than 30 days is purged on unlock. */
    fun purgeExpiredTrash() {
        val unlocked = _state.value as? VaultState.Unlocked ?: return
        val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        val expired = unlocked.trashedItems.filter { it.trashedAtMs < cutoff }
        if (expired.isNotEmpty()) deletePermanently(expired)
    }

    fun rename(record: VaultItemRecord, newName: String, newAlbum: String) {
        val session = captureSession() ?: return
        scope.launch {
            itemMutex.withLock {
                touch()
                runCatching {
                    check(sessionValid(session)) { "Vault is locked" }
                    val current = currentItems()
                        .firstOrNull { it.itemId == record.itemId }
                        ?: return@runCatching
                    val pendingIds = dao.vaultItems(
                        session.accountId, session.kind,
                    ).filter { it.pending }.map { it.itemId }.toSet()
                    val updated = current.copy(
                        meta = current.meta.copy(
                            name = newName.ifBlank { current.meta.name },
                            album = newAlbum,
                        ),
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    persistRecord(
                        updated, updated.itemId in pendingIds, session,
                    )
                    markManifestDirty(session)
                    publishItems(
                        currentItems().map {
                            if (it.itemId == record.itemId) updated else it
                        },
                        session,
                    )
                    runCatching { pushManifest(session) }
                    setMessage("Updated." + manifestWarning(), session)
                }.onFailure {
                    setMessage("Update failed: ${it.message}", session)
                }
                touch()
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
        val session = captureSession() ?: return@runCatching null
        // Generate under a pending alias: cancelling the prompt must
        // not destroy the key of an existing fingerprint wrap.
        val alias = biometricAlias(session.kind) + "-pending"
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
        val session = captureSession() ?: return false
        val alias = pendingBiometricAlias ?: return false
        return runCatching {
            val wrapped = withMaster { master ->
                cipher.iv + cipher.doFinal(master)
            } ?: return@runCatching false
            if (!sessionValid(session)) return@runCatching false
            val oldAlias = storedBiometricAlias(session.kind)
            prefs.edit()
                .putString(
                    biometricPref(session.kind),
                    Base64.encodeToString(wrapped, Base64.NO_WRAP),
                )
                .putString(biometricAliasPref(session.kind), alias)
                .apply()
            if (oldAlias != alias) {
                runCatching {
                    val keyStore = KeyStore.getInstance("AndroidKeyStore")
                    keyStore.load(null)
                    keyStore.deleteEntry(oldAlias)
                }
            }
            pendingBiometricAlias = null
            setMessage("Fingerprint unlock is on for this Vault.", session)
            true
        }.getOrDefault(false)
    }

    fun disableBiometric() {
        val session = captureSession() ?: return
        val alias = storedBiometricAlias(session.kind)
        prefs.edit()
            .remove(biometricPref(session.kind))
            .remove(biometricAliasPref(session.kind))
            .apply()
        runCatching {
            val keyStore = KeyStore.getInstance("AndroidKeyStore")
            keyStore.load(null)
            keyStore.deleteEntry(alias)
        }
        setMessage("Fingerprint unlock is off.", session)
    }

    /**
     * Ciphers for fingerprint unlock, real Vault first then decoy.
     * Both are returned so the UI can try the decoy when the real
     * wrap fails — otherwise enabling fingerprint on both made the
     * decoy fingerprint unreachable. UI prompts per entry, then
     * calls [unlockWithBiometric].
     */
    fun biometricDecryptCiphers(): List<Pair<String, Cipher>> {
        val out = ArrayList<Pair<String, Cipher>>()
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
            out += kind to cipher
        }
        return out
    }

    /** First fingerprint cipher (real Vault preferred), if any. */
    fun biometricDecryptCipher(): Pair<String, Cipher>? =
        biometricDecryptCiphers().firstOrNull()

    suspend fun unlockWithBiometric(
        kind: String,
        cipher: Cipher,
    ): Boolean {
        val generation = lockGeneration.get()
        return authMutex.withLock {
            if (_state.value is VaultState.Unlocked) return@withLock true
            if (generation != lockGeneration.get() || backgrounded) {
                return@withLock false
            }
            val account = accountId()
            adoptPlaceholderVaultRows(account)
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
            finishUnlock(
                kind, master, viaRecovery = false,
                account = account, generation = generation,
            )
        }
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
        val session = captureSession() ?: return emptyList()
        if (session.kind == FolderInfo.KIND_DECOY) return emptyList()
        val unlocked = _state.value as? VaultState.Unlocked ?: return emptyList()
        if (unlocked.isDecoy) return emptyList()
        return runCatching { intruderDir().listFiles() }.getOrNull()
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
        val session = captureSession() ?: return
        if (session.kind == FolderInfo.KIND_DECOY) return
        val unlocked = _state.value as? VaultState.Unlocked ?: return
        if (unlocked.isDecoy) return
        intruderDir().listFiles()?.forEach { it.delete() }
        setMessage("Intruder photos deleted.", session)
    }

    /**
     * Random-access decryptor over the local encrypted copy, for
     * streaming-decrypt video playback. No plaintext file is made.
     * Caller closes it.
     */
    suspend fun openDecryptor(record: VaultItemRecord): VaultDecryptor? {
        val session = captureSession() ?: return null
        return runCatching {
            val encrypted = encryptedLocalCopy(record)
                ?: return@runCatching null
            val decryptor = withMasterSuspend { master ->
                withContext(Dispatchers.IO) {
                    VaultDecryptor(encrypted, master)
                }
            } ?: return@runCatching null
            if (!sessionValid(session)) {
                runCatching { decryptor.close() }
                return@runCatching null
            }
            activeDecryptors += decryptor
            touch()
            decryptor
        }.getOrNull()
    }

    /** Full-size photo decrypted in memory (sampled for huge images). */
    suspend fun decryptPhotoBitmap(record: VaultItemRecord): Bitmap? {
        return runCatching {
            val decryptor = openDecryptor(record)
                ?: return@runCatching null
            touch()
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
