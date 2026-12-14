package app.televault.td

import android.content.Context
import android.os.Build
import app.televault.core.AccountLogic
import app.televault.core.Diagnostics
import app.televault.core.FileMeta
import app.televault.core.Hashing
import app.televault.core.Redactor
import app.televault.core.SpeedMeter
import app.televault.core.FolderInfo
import app.televault.BuildConfig
import app.televault.core.PartMeta
import app.televault.core.Registry
import app.televault.core.SplitLogic
import app.televault.core.TransferLogic
import app.televault.data.AccountScope
import app.televault.data.ApiCredentials
import app.televault.data.FileEntity
import app.televault.data.FilePartEntity
import app.televault.data.FolderEntity
import app.televault.data.IndexDb
import app.televault.data.SecretStore
import app.televault.media.Thumbnails
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File

data class MeInfo(val displayName: String, val isPremium: Boolean, val userId: Long = 0)

data class TestChat(val chatId: Long, val title: String)

enum class TransferPhase {
    Idle, Preparing, Uploading, Paused, RateLimited, Sending, Sent, Downloading, Verifying, Done, Failed, Cancelled,
}

data class TransferState(
    val phase: TransferPhase = TransferPhase.Idle,
    val fileName: String = "",
    val totalBytes: Long = 0,
    val doneBytes: Long = 0,
    val speedBps: Long = 0,
    val message: String = "",
    val retryableUpload: Boolean = false,
) {
    val fraction: Float
        get() = if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
}

data class UploadedFile(
    val chatId: Long,
    val messageId: Long,
    val fileId: Int,
    val meta: FileMeta,
)

/**
 * Phase 0 scope: login, one private test channel, one-file upload/download proof.
 * Phase 1 grows folders/gallery on top of this layer; keep TDLib types inside td/.
 */
class TelegramRepository(
    private val context: Context,
    private val secretStore: SecretStore,
    private val scope: CoroutineScope,
    private val db: IndexDb = IndexDb.get(context),
) {
    private var client: TdClient? = null
    private var credentials: ApiCredentials? = null
    private var updatesJob: Job? = null

    private val _authState = MutableStateFlow<AuthState>(AuthState.Starting)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private val _connection = MutableStateFlow("Not connected")
    val connection: StateFlow<String> = _connection.asStateFlow()

    private val _me = MutableStateFlow<MeInfo?>(null)
    val me: StateFlow<MeInfo?> = _me.asStateFlow()

    private val _testChat = MutableStateFlow<TestChat?>(null)
    val testChat: StateFlow<TestChat?> = _testChat.asStateFlow()

    private val _transfer = MutableStateFlow(TransferState())
    val transfer: StateFlow<TransferState> = _transfer.asStateFlow()

    private val _lastUpload = MutableStateFlow<UploadedFile?>(null)
    val lastUpload: StateFlow<UploadedFile?> = _lastUpload.asStateFlow()

    private val _fatalError = MutableStateFlow<String?>(null)
    val fatalError: StateFlow<String?> = _fatalError.asStateFlow()

    /**
     * Channel create/delete queue status (throttle + flood-wait countdown),
     * shown in the UI so the user never has to guess or tap again.
     */
    private val _channelOpStatus = MutableStateFlow<String?>(null)
    val channelOpStatus: StateFlow<String?> = _channelOpStatus.asStateFlow()

    private data class ChannelOp(val delete: Boolean, val chatId: Long, val name: String)
    private val channelOpQueue = ArrayDeque<ChannelOp>()
    private var channelOpProcessing = false
    private var lastChannelOpAtMs = 0L

    // Current upload bookkeeping (single transfer at a time in Phase 0).
    private var uploadLocalFile: File? = null
    private var uploadMeta: FileMeta? = null
    private var uploadFileId: Int = 0
    private var sendingMessageId: Long = 0
    private val speedMeter = SpeedMeter()

    // Upload-flow guards: a generation counter invalidates stale jobs after
    // pause/cancel/restart, sendTriggered prevents duplicate sends when both
    // an UpdateFile and the watchdog poll see 100% at the same time.
    private var uploadGeneration = 0
    private var sendTriggered = false
    private var floodAttempts = 0
    private var watchdogJob: Job? = null
    private var retryJob: Job? = null
    private var lastProgressBytes = -1L
    private var lastProgressAtMs = 0L
    private var readyHandled = false
    private var verifying = false
    private var uploadChatId: Long = 0
    private var currentOnDone: ((Boolean) -> Unit)? = null
    // Split-upload part currently in flight: caption override + whether
    // handleSent should index it as a gallery file (parts must not).
    private var currentCaptionOverride: String? = null
    private var currentIndexOnSent: Boolean = true
    // Thumbnail/duration for the upload in flight. Documents get no
    // server-generated thumbnail from Telegram, so we generate a small
    // JPEG locally and attach it as the document thumbnail.
    private var currentThumbnailFile: File? = null
    private var currentDurationSeconds: Int = 0
    // True when a coroutine (Auto Backup / split part) is suspended in
    // uploadAndAwait: terminal failure must wake it, not wait for a
    // manual Retry tap that may never come in the background.
    private var currentAwaited: Boolean = false

    private fun failAwaited() {
        if (!currentAwaited) return
        currentAwaited = false
        val done = currentOnDone
        currentOnDone = null
        done?.invoke(false)
    }
    private val uploadQueue = ArrayDeque<Triple<File, FileMeta, Long>>()
    private var queueProcessing = false
    val dao get() = db.dao()

    val isStarted: Boolean get() = client != null

    fun start(creds: ApiCredentials) {
        if (client != null) return
        credentials = creds
        _fatalError.value = null
        _authState.value = AuthState.Starting
        try {
            // Capture TDLib warnings/errors into diagnostics (redacted). Verbosity 2 = warnings.
            Client.setLogMessageHandler(2) { level, message ->
                Diagnostics.log("tdlib-log", "level=$level $message")
            }
            val created = TdClient.create()
            client = created
            readyHandled = false
            Diagnostics.log("auth", "TDLib client created, waiting for parameters state")
            updatesJob = scope.launch { created.updates.collect { onUpdate(it) } }
            created.sendAsync(TdApi.SetLogVerbosityLevel(2))
        } catch (e: UnsatisfiedLinkError) {
            Diagnostics.log("auth", "Native library libtdjni.so missing: ${e.message}")
            _fatalError.value =
                "Native TDLib library is missing in this APK. " +
                    "Use the APK built by GitHub Actions (it contains libtdjni.so)."
        } catch (e: Throwable) {
            Diagnostics.log("auth", "Failed to create TDLib client: ${e.message}")
            _fatalError.value = "Could not start TDLib: ${e.message}"
        }
    }

    private fun requireClient(): TdClient =
        client ?: throw IllegalStateException("TDLib client not started")

    private suspend fun onUpdate(update: TdApi.Update) {
        when (update) {
            is TdApi.UpdateAuthorizationState -> {
                val mapped = AuthStateMapper.map(update.authorizationState)
                Diagnostics.log("auth", "state -> ${mapped.javaClass.simpleName}")
                _authState.value = mapped
                when (mapped) {
                    AuthState.WaitTdlibParameters -> sendParameters()
                    // Async: folder sync/scan must never block the update
                    // stream (upload progress updates queue behind it).
                    AuthState.Ready -> scope.launch { onReady() }
                    AuthState.Closed -> onClosed()
                    else -> Unit
                }
            }
            is TdApi.UpdateConnectionState -> {
                _connection.value = when (update.state) {
                    is TdApi.ConnectionStateReady -> "Connected"
                    is TdApi.ConnectionStateConnecting -> "Connecting…"
                    is TdApi.ConnectionStateConnectingToProxy -> "Connecting to proxy…"
                    is TdApi.ConnectionStateUpdating -> "Updating…"
                    is TdApi.ConnectionStateWaitingForNetwork -> "Waiting for network"
                    else -> update.state.javaClass.simpleName
                }
            }
            is TdApi.UpdateFile -> onFileUpdate(update.file)
            is TdApi.UpdateMessageSendSucceeded -> {
                if (update.oldMessageId == sendingMessageId && sendingMessageId != 0L &&
                    _transfer.value.phase == TransferPhase.Sending
                ) {
                    handleSent(update.message)
                }
            }
            is TdApi.UpdateMessageSendFailed -> {
                if (update.oldMessageId == sendingMessageId && sendingMessageId != 0L) {
                    sendingMessageId = 0
                    val err = update.error
                    Diagnostics.log("upload", "send failed [${err.code}] ${err.message}")
                    val flood = TransferLogic.floodWaitSeconds(err.message)
                    val chat = _testChat.value
                    val meta = uploadMeta
                    if (flood != null && chat != null && meta != null &&
                        floodAttempts < TransferLogic.MAX_FLOOD_RETRIES
                    ) {
                        scheduleFloodRetry(flood, uploadGeneration) {
                            sendUploadedMessage(chat.chatId, uploadFileId, meta, uploadGeneration)
                        }
                    } else {
                        _transfer.update {
                            it.copy(
                                phase = TransferPhase.Failed,
                                speedBps = 0,
                                message = "Send failed [${err.code}] ${err.message}",
                                retryableUpload = true,
                            )
                        }
                        failAwaited()
                    }
                }
            }
            else -> Unit
        }
    }

    private suspend fun sendParameters() {
        val creds = credentials ?: return
        // Phase 3 multi-account: this becomes tdlib/<accountId> per
        // account (existing dir renamed on first multi-account launch,
        // so the current session survives). Phase 2 keeps one directory.
        val dbDir = File(context.filesDir, "tdlib").apply { mkdirs() }
        val filesDir = File(context.filesDir, "tdlib-files").apply { mkdirs() }
        try {
            requireClient().send(
                TdApi.SetTdlibParameters(
                    false,
                    dbDir.absolutePath,
                    filesDir.absolutePath,
                    secretStore.databaseEncryptionKey(),
                    true, // useFileDatabase
                    true, // useChatInfoDatabase
                    true, // useMessageDatabase
                    false, // useSecretChats
                    creds.apiId,
                    creds.apiHash,
                    "en",
                    Build.MODEL ?: "Android",
                    "Android ${Build.VERSION.RELEASE}",
                    APP_VERSION,
                ),
            )
            Diagnostics.log("auth", "TDLib parameters sent (api_id accepted locally)")
        } catch (e: TdException) {
            Diagnostics.log("auth", "SetTdlibParameters failed: ${e.message}")
            _fatalError.value =
                "Telegram rejected the setup: ${e.message}. " +
                    "Check api_id/api_hash, then reset setup and try again."
        }
    }

    private suspend fun onReady() {
        if (readyHandled) return
        readyHandled = true
        _fatalError.value = null
        try {
            val me = requireClient().send(TdApi.GetMe())
            _me.value = MeInfo(
                displayName = listOfNotNull(me.firstName, me.lastName)
                    .filter { it.isNotBlank() }.joinToString(" "),
                isPremium = me.isPremium,
                userId = me.id,
            )
            handleAccountScope(me.id)
            Diagnostics.log(
                "auth",
                "logged in as ${_me.value?.displayName}, premium=${me.isPremium}",
            )
            findOrCreateTestChat()
            ensureFoldersLoaded()
            // Gallery index refresh; Auto Backup does not wait for this
            // unless the local index is empty (fresh restore).
            scope.launch {
                runCatching { ensureFoldersScanned() }
                    .onFailure { Diagnostics.log("folders", "scan failed: ${it.message}") }
            }
        } catch (e: Exception) {
            Diagnostics.log("auth", "post-login setup failed: ${e.message}")
        }
    }

    private fun onClosed() {
        // Client is dead after Closed; a fresh one is needed for the next login.
        updatesJob?.cancel()
        updatesJob = null
        client = null
        _me.value = null
        _testChat.value = null
        foldersLoaded = false
        foldersScanned = false
        _connection.value = "Not connected"
        Diagnostics.log("auth", "client closed; ready for a fresh login")
    }

    // ---- Login actions (called from UI) ----

    fun submitPhoneNumber(phone: String) {
        _fatalError.value = null
        scope.launch {
            try {
                Diagnostics.log("auth", "submitting phone ${Redactor.maskPhone(phone)}")
                requireClient().send(
                    TdApi.SetAuthenticationPhoneNumber(
                        phone.trim(),
                        TdApi.PhoneNumberAuthenticationSettings(
                            false, false, false, false, false, null, emptyArray(),
                        ),
                    ),
                )
            } catch (e: TdException) {
                Diagnostics.log("auth", "phone submit failed: ${e.message}")
                _fatalError.value = friendlyAuthError(e)
            } catch (e: Exception) {
                Diagnostics.log("auth", "phone submit failed: ${e.message}")
                _fatalError.value = "Could not submit phone number: ${e.message}"
            }
        }
    }

    fun submitCode(code: String) {
        _fatalError.value = null
        scope.launch {
            try {
                requireClient().send(TdApi.CheckAuthenticationCode(code.trim()))
                Diagnostics.log("auth", "code accepted")
            } catch (e: TdException) {
                Diagnostics.log("auth", "code check failed: ${e.message}")
                _fatalError.value = friendlyAuthError(e)
            } catch (e: Exception) {
                Diagnostics.log("auth", "code check failed: ${e.message}")
                _fatalError.value = "Telegram error: ${e.message}"
            }
        }
    }

    fun resendCode() {
        scope.launch {
            try {
                requireClient().send(TdApi.ResendAuthenticationCode(null))
                Diagnostics.log("auth", "code resend requested")
            } catch (e: TdException) {
                Diagnostics.log("auth", "resend failed: ${e.message}")
                _fatalError.value = friendlyAuthError(e)
            } catch (e: Exception) {
                Diagnostics.log("auth", "resend failed: ${e.message}")
                _fatalError.value = "Telegram error: ${e.message}"
            }
        }
    }

    fun submitPassword(password: String) {
        _fatalError.value = null
        scope.launch {
            try {
                requireClient().send(TdApi.CheckAuthenticationPassword(password))
                Diagnostics.log("auth", "2FA password accepted")
            } catch (e: TdException) {
                Diagnostics.log("auth", "password check failed: ${e.message}")
                _fatalError.value = friendlyAuthError(e)
            } catch (e: Exception) {
                Diagnostics.log("auth", "password check failed: ${e.message}")
                _fatalError.value = "Telegram error: ${e.message}"
            }
        }
    }

    fun logOut() {
        scope.launch {
            try {
                Diagnostics.log("auth", "logging out")
                requireClient().send(TdApi.LogOut())
            } catch (e: Exception) {
                Diagnostics.log("auth", "logout failed: ${e.message}")
            }
        }
    }

    /** Close client and wipe session + credentials so setup can start over. */
    fun resetEverything(onDone: () -> Unit) {
        scope.launch {
            val c = client
            if (c != null) {
                runCatching { c.send(TdApi.Close()) }
                // Wait briefly for Closed so files are released before deleting.
                withTimeoutOrNull(5_000) {
                    _authState.first { it == AuthState.Closed }
                }
            }
            withContext(Dispatchers.IO) {
                File(context.filesDir, "tdlib").deleteRecursively()
                File(context.filesDir, "tdlib-files").deleteRecursively()
                File(context.cacheDir, "uploads").deleteRecursively()
            }
            runCatching {
                dao.clearFiles(); dao.clearFolders()
                // Backup state belongs to the old account/session.
                dao.clearBackupItems(); dao.clearBackupFolders(); dao.clearBackupParts()
            }
            foldersLoaded = false
            foldersScanned = false
            secretStore.clearAll()
            AccountScope.clear(context)
            credentials = null
            _authState.value = AuthState.Starting
            _lastUpload.value = null
            _transfer.value = TransferState()
            Diagnostics.log("auth", "setup reset complete")
            onDone()
        }
    }

    private fun friendlyAuthError(e: TdException): String = when {
        e.floodWaitSeconds != null ->
            "Telegram rate limit: wait ${e.floodWaitSeconds} seconds, then try again. (${e.message})"
        e.message?.contains("PHONE_NUMBER_INVALID") == true ->
            "Invalid phone number. Use full international format, e.g. +8801XXXXXXXXX."
        e.message?.contains("PHONE_CODE_INVALID") == true ->
            "Wrong code. Check the code in Telegram/SMS and try again."
        e.message?.contains("PHONE_CODE_EXPIRED") == true ->
            "Code expired. Tap Resend code."
        e.message?.contains("PASSWORD_HASH_INVALID") == true ->
            "Wrong 2FA password."
        e.message?.contains("API_ID_INVALID") == true ->
            "api_id/api_hash rejected by Telegram. Reset setup and re-check them at my.telegram.org."
        else -> "Telegram error: ${e.message}"
    }

    /** Stamp for new Room rows: current account id or placeholder. */
    fun accountStamp(): String = AccountLogic.stamp(_me.value?.userId ?: 0)

    /**
     * Single-account safety until Phase 3 multi-account: if a different
     * Telegram account logs in, clear the previous account's local
     * index/backup state first, so its dedup/folder state can never be
     * used for the new account. Telegram-side files are untouched; the
     * new account restores from its own Registry.
     */
    private suspend fun handleAccountScope(userId: Long) {
        val current = userId.toString()
        when (AccountLogic.decide(AccountScope.storedAccountId(context), current)) {
            AccountLogic.SwitchDecision.FirstRun ->
                AccountScope.setCurrentAccountId(context, current)
            AccountLogic.SwitchDecision.SameAccount -> Unit
            AccountLogic.SwitchDecision.DifferentAccount -> {
                Diagnostics.log(
                    "auth",
                    "different account logged in; clearing previous local " +
                        "index/backup state (Telegram files untouched)",
                )
                runCatching {
                    dao.clearFiles(); dao.clearFolders()
                    dao.clearBackupItems(); dao.clearBackupFolders()
                    dao.clearBackupParts()
                }
                secretStore.clearAccountScopedIds()
                foldersLoaded = false
                foldersScanned = false
                AccountScope.setCurrentAccountId(context, current)
            }
        }
    }

    // ---- Test channel ----

    suspend fun findOrCreateTestChat() {
        val c = requireClient()
        // 1) Previously stored chat id.
        val storedId = secretStore.testChatId
        if (storedId != 0L) {
            val chat = runCatching { c.send(TdApi.GetChat(storedId)) }.getOrNull()
            if (chat != null && chat.title == TEST_CHANNEL_TITLE) {
                _testChat.value = TestChat(chat.id, chat.title)
                Diagnostics.log("channel", "reusing stored test channel id=${chat.id}")
                return
            }
        }
        // 2) Search already-known chats by exact title.
        val chats = runCatching { c.send(TdApi.GetChats(TdApi.ChatListMain(), 200)) }.getOrNull()
        if (chats != null) {
            for (chatId in chats.chatIds) {
                val chat = runCatching { c.send(TdApi.GetChat(chatId)) }.getOrNull() ?: continue
                if (chat.title == TEST_CHANNEL_TITLE) {
                    secretStore.testChatId = chat.id
                    _testChat.value = TestChat(chat.id, chat.title)
                    Diagnostics.log("channel", "found existing test channel id=${chat.id}")
                    return
                }
            }
        }
        // 2b) Title search among known chats (covers reinstall with stored id lost).
        val searched = runCatching {
            c.send(TdApi.SearchChats(TEST_CHANNEL_TITLE, null, 20))
        }.getOrNull()
        if (searched != null) {
            for (chatId in searched.chatIds) {
                val chat = runCatching { c.send(TdApi.GetChat(chatId)) }.getOrNull() ?: continue
                if (chat.title == TEST_CHANNEL_TITLE) {
                    secretStore.testChatId = chat.id
                    _testChat.value = TestChat(chat.id, chat.title)
                    Diagnostics.log("channel", "found test channel via search id=${chat.id}")
                    return
                }
            }
        }
        // 3) Create it: private channel (no username => private).
        val created = c.send(
            TdApi.CreateNewSupergroupChat(
                TEST_CHANNEL_TITLE,
                false, // isForum
                true, // isChannel
                "TeleVault Phase 0 test channel. Safe to delete.",
                null,
                0,
                false,
            ),
        )
        secretStore.testChatId = created.id
        _testChat.value = TestChat(created.id, created.title)
        Diagnostics.log("channel", "created private test channel id=${created.id}")
    }

    // ---- Upload / download proof ----

    /**
     * [localFile] is an app-cache copy of the picked file; [meta] already contains its hash.
     * Uploads as document (no compression) with metadata caption.
     */
    /** True while a transfer owns the single upload slot. */
    fun isTransferBusy(): Boolean = _transfer.value.phase in setOf(
        TransferPhase.Preparing, TransferPhase.Uploading, TransferPhase.Paused,
        TransferPhase.RateLimited, TransferPhase.Sending, TransferPhase.Downloading,
        TransferPhase.Verifying,
    )

    fun startUpload(
        localFile: File,
        meta: FileMeta,
        targetChatId: Long = _testChat.value?.chatId ?: 0,
        onDone: ((Boolean) -> Unit)? = null,
        captionOverride: String? = null,
        indexOnSent: Boolean = true,
        awaited: Boolean = false,
        thumbnailFile: File? = null,
        durationSeconds: Int = 0,
    ): Boolean {
        if (isTransferBusy()) {
            // One transfer at a time (manual queue vs Auto Backup): never
            // hijack the running upload's state. Caller may retry later.
            Diagnostics.log("upload", "startUpload rejected: another transfer is active")
            onDone?.invoke(false)
            return false
        }
        if (targetChatId == 0L) {
            _transfer.value = TransferState(
                phase = TransferPhase.Failed,
                message = "Folder not ready yet.",
            )
            onDone?.invoke(false)
            return false
        }
        uploadChatId = targetChatId
        currentOnDone = onDone
        currentCaptionOverride = captionOverride
        currentIndexOnSent = indexOnSent
        currentAwaited = awaited
        currentThumbnailFile = thumbnailFile
        currentDurationSeconds = durationSeconds
        uploadLocalFile = localFile
        uploadMeta = meta
        uploadGeneration++
        sendTriggered = false
        floodAttempts = 0
        lastProgressBytes = -1
        lastProgressAtMs = System.currentTimeMillis()
        watchdogJob?.cancel()
        retryJob?.cancel()
        speedMeter.reset()
        _transfer.value = TransferState(
            phase = TransferPhase.Uploading,
            fileName = meta.name,
            totalBytes = meta.sizeBytes,
            message = "Uploading… keep the app open. You can pause and resume to test.",
        )
        val generation = uploadGeneration
        scope.launch { preliminaryUpload(targetChatId, generation) }
        return true
    }

    enum class UploadOutcome { Success, Failed, Busy, Cancelled }

    /**
     * Suspends until one file is uploaded and sent (Auto Backup path).
     * Waits for the single transfer slot instead of fighting a manual
     * upload. If the calling coroutine is cancelled (WorkManager stopped
     * the worker), the preliminary upload is paused, not cancelled, so
     * bytes already on the server are kept for the next run.
     */
    suspend fun uploadAndAwait(
        localFile: File,
        meta: FileMeta,
        chatId: Long,
        captionOverride: String? = null,
        indexOnSent: Boolean = true,
        thumbnailFile: File? = null,
        durationSeconds: Int = 0,
    ): UploadOutcome {
        // Wait for a manual transfer to finish, but not forever: a paused
        // manual upload must not hold the backup worker (and its
        // foreground service) hostage. Busy => caller retries later.
        val waitDeadline = System.currentTimeMillis() + BUSY_WAIT_TIMEOUT_MS
        while (isTransferBusy()) {
            if (System.currentTimeMillis() > waitDeadline) return UploadOutcome.Busy
            delay(2_000)
        }
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                if (_transfer.value.phase == TransferPhase.Uploading ||
                    _transfer.value.phase == TransferPhase.RateLimited
                ) {
                    pauseUpload()
                }
            }
            val accepted = startUpload(
                localFile, meta, chatId,
                onDone = { success ->
                    if (cont.isActive) {
                        cont.resume(
                            if (success) UploadOutcome.Success else UploadOutcome.Failed,
                        )
                    }
                },
                captionOverride = captionOverride,
                indexOnSent = indexOnSent,
                awaited = true,
                thumbnailFile = thumbnailFile,
                durationSeconds = durationSeconds,
            )
            if (!accepted && cont.isActive) cont.resume(UploadOutcome.Busy)
        }
    }

    /**
     * Re-sends a file that is already on Telegram (by TDLib file id) into
     * another folder, without uploading any bytes. Used when Auto Backup
     * finds the same content in a second source folder: dedup by hash,
     * but the file still appears in that folder too.
     */
    suspend fun sendExistingFileAndAwait(
        tdFileId: Int,
        meta: FileMeta,
        chatId: Long,
        captionOverride: String? = null,
        indexOnSent: Boolean = true,
        thumbnailFile: File? = null,
    ): UploadOutcome {
        val waitDeadline = System.currentTimeMillis() + BUSY_WAIT_TIMEOUT_MS
        while (isTransferBusy()) {
            if (System.currentTimeMillis() > waitDeadline) return UploadOutcome.Busy
            delay(2_000)
        }
        return suspendCancellableCoroutine { cont ->
            uploadChatId = chatId
            uploadLocalFile = null
            uploadMeta = meta
            uploadFileId = tdFileId
            currentCaptionOverride = captionOverride
            currentIndexOnSent = indexOnSent
            currentThumbnailFile = thumbnailFile
            currentDurationSeconds = meta.durationSeconds
            currentAwaited = true
            uploadGeneration++
            sendTriggered = true
            floodAttempts = 0
            val generation = uploadGeneration
            currentOnDone = { success ->
                if (cont.isActive) {
                    cont.resume(
                        if (success) UploadOutcome.Success else UploadOutcome.Failed,
                    )
                }
            }
            _transfer.value = TransferState(
                phase = TransferPhase.Sending,
                fileName = meta.name,
                totalBytes = meta.sizeBytes,
                doneBytes = meta.sizeBytes,
                message = "Already on Telegram; adding to this folder…",
            )
            scope.launch { sendUploadedMessage(chatId, tdFileId, meta, generation) }
        }
    }

    /** Split threshold for this build (see SplitLogic / build.gradle.kts). */
    val splitThresholdBytes: Long
        get() = BuildConfig.SPLIT_THRESHOLD_BYTES
            .takeIf { it >= 1_048_576L } ?: SplitLogic.DEFAULT_THRESHOLD_BYTES

    /**
     * Uploads a large file part by part into one folder channel.
     * [alreadyDoneParts] are skipped (resume after kill); [createPartFile]
     * materialises one part (file + its SHA-256) at a time so storage only
     * ever holds one part; [onPartDone] persists progress after each part.
     * Pause/resume works inside the current part via the normal transfer
     * controls; [shouldStop] is checked between parts for cancel.
     */
    suspend fun uploadSplitParts(
        meta: FileMeta,
        chatId: Long,
        alreadyDoneParts: Set<Int>,
        createPartFile: suspend (SplitLogic.PartPlan) -> Pair<File, String>?,
        onPartDone: suspend (SplitLogic.PartPlan, Long, String) -> Unit,
        shouldStop: () -> Boolean = { false },
        onPartStarted: (SplitLogic.PartPlan, Int) -> Unit = { _, _ -> },
        thumbnailFile: File? = null,
    ): UploadOutcome {
        val plan = SplitLogic.plan(meta.sizeBytes, splitThresholdBytes)
        Diagnostics.log(
            "upload",
            "split upload '${meta.name}': ${plan.size} part(s), " +
                "${alreadyDoneParts.size} already done",
        )
        for (part in plan) {
            if (part.index in alreadyDoneParts) continue
            if (shouldStop()) return UploadOutcome.Cancelled
            onPartStarted(part, plan.size)
            val (partFile, partSha) = createPartFile(part)
                ?: return UploadOutcome.Failed
            val partMeta = PartMeta(
                groupSha256 = meta.sha256,
                partIndex = part.index,
                totalParts = plan.size,
                name = meta.name,
                totalSizeBytes = meta.sizeBytes,
                sha256 = meta.sha256,
                partSha256 = partSha,
                partSizeBytes = part.length,
                epochSeconds = meta.epochSeconds,
                mimeType = meta.mimeType,
                durationSeconds = meta.durationSeconds,
                relativePath = meta.relativePath,
            )
            val partFileMeta = FileMeta(
                name = SplitLogic.partFileName(meta.name, part.index, plan.size),
                sizeBytes = part.length,
                sha256 = partSha,
                epochSeconds = meta.epochSeconds,
                mimeType = meta.mimeType,
            )
            when (val outcome = uploadAndAwait(
                partFile, partFileMeta, chatId,
                captionOverride = partMeta.encodeCaption(),
                indexOnSent = false,
                // Every part carries the thumbnail: whichever part the
                // rescan sees, the group gets a thumbnail. ~30 KB next to
                // a ~1.9 GB part is negligible, and resume-safe.
                thumbnailFile = thumbnailFile,
                durationSeconds = meta.durationSeconds,
            )) {
                UploadOutcome.Success -> {
                    val messageId = _lastUpload.value
                        ?.takeIf { it.meta.sha256 == partSha }?.messageId ?: 0
                    onPartDone(part, messageId, partSha)
                    partFile.delete()
                }
                else -> return outcome // part file kept for resume
            }
        }
        // Index the completed group as one gallery item.
        runCatching { scanFolder(chatId) }
            .onFailure { Diagnostics.log("upload", "post-split scan failed: ${it.message}") }
        return UploadOutcome.Success
    }

    /** Streams one byte-range of [source] into [dest], hashing as it goes. */
    fun createPartFileFrom(
        source: File,
        plan: SplitLogic.PartPlan,
        dest: File,
    ): Pair<File, String>? {
        if (dest.exists() && dest.length() == plan.length) {
            return dest to Hashing.sha256Hex(dest)
        }
        return try {
            dest.parentFile?.mkdirs()
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            source.inputStream().use { ins ->
                var toSkip = plan.offset
                while (toSkip > 0) {
                    val skipped = ins.skip(toSkip)
                    if (skipped <= 0) {
                        if (ins.read() < 0) break
                        toSkip--
                    } else {
                        toSkip -= skipped
                    }
                }
                dest.outputStream().use { out ->
                    val buffer = ByteArray(256 * 1024)
                    var remaining = plan.length
                    while (remaining > 0) {
                        val read = ins.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        remaining -= read
                    }
                    if (remaining > 0) return null
                }
            }
            dest to digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            Diagnostics.log("upload", "part file creation failed: ${e.message}")
            null
        }
    }

    /** Waits for a usable session; returns the state reached (or last seen). */
    suspend fun awaitAuthReady(timeoutMs: Long): AuthState {
        if (_authState.value == AuthState.Ready) return AuthState.Ready
        return withTimeoutOrNull(timeoutMs) {
            _authState.first {
                it == AuthState.Ready ||
                    it == AuthState.WaitPhoneNumber ||
                    it is AuthState.WaitCode ||
                    it is AuthState.WaitPassword ||
                    it is AuthState.Unsupported ||
                    it == AuthState.Closed
            }
        } ?: _authState.value
    }

    private suspend fun preliminaryUpload(chatId: Long, generation: Int) {
        val file = uploadLocalFile ?: return
        val meta = uploadMeta ?: return
        try {
            if (currentThumbnailFile == null && currentCaptionOverride == null) {
                // Whole-file upload (manual or Auto Backup): make the
                // thumbnail + duration now, while the local copy exists.
                val generated = withContext(Dispatchers.IO) {
                    Thumbnails.generate(context, file, meta.sha256, meta.mimeType, meta.name)
                }
                if (generation != uploadGeneration) return
                if (generated != null) currentThumbnailFile = generated.file
                if (currentDurationSeconds <= 0 &&
                    meta.mimeType.startsWith("video/")
                ) {
                    val seconds = withContext(Dispatchers.IO) {
                        Thumbnails.durationSeconds(file)
                    }
                    if (generation != uploadGeneration) return
                    if (seconds > 0) {
                        currentDurationSeconds = seconds
                        // Caption carries dur= so a rescan restores the badge.
                        uploadMeta = meta.copy(durationSeconds = seconds)
                    }
                }
            }
            val startedAt = System.currentTimeMillis()
            val tdFile = requireClient().send(
                TdApi.PreliminaryUploadFile(
                    TdApi.InputFileLocal(file.absolutePath),
                    TdApi.FileTypeDocument(),
                    32,
                ),
            )
            if (generation != uploadGeneration) return
            uploadFileId = tdFile.id
            val already = tdFile.remote?.uploadedSize ?: 0
            Diagnostics.log(
                "upload",
                "preliminary upload id=${tdFile.id}, already uploaded=$already/${meta.sizeBytes} bytes",
            )
            // Re-check: the completion update may have raced past us before
            // uploadFileId was assigned.
            val fresh = runCatching { requireClient().send(TdApi.GetFile(tdFile.id)) }
                .getOrNull() ?: tdFile
            if (generation != uploadGeneration) return
            val freshUploaded = fresh.remote?.uploadedSize ?: already
            if (TransferLogic.readyToSend(
                    freshUploaded, meta.sizeBytes, fresh.remote?.isUploadingCompleted == true,
                )
            ) {
                onUploadProgress(chatId, fresh, generation)
            } else {
                _transfer.update {
                    it.copy(
                        phase = TransferPhase.Uploading,
                        doneBytes = already,
                        message = if (already > 0) {
                            "Resumed from ${already} bytes already on server."
                        } else {
                            "Uploading…"
                        },
                    )
                }
                Diagnostics.log("upload", "upload started in ${System.currentTimeMillis() - startedAt} ms")
                startWatchdog(chatId, generation)
            }
        } catch (e: TdException) {
            if (generation != uploadGeneration) return
            Diagnostics.log("upload", "preliminary upload failed: ${e.message}")
            val flood = e.floodWaitSeconds
            if (flood != null && floodAttempts < TransferLogic.MAX_FLOOD_RETRIES) {
                scheduleFloodRetry(flood, generation) { preliminaryUpload(chatId, generation) }
            } else {
                _transfer.update {
                    it.copy(phase = TransferPhase.Failed, speedBps = 0,
                        message = "Upload failed: ${e.message}", retryableUpload = true)
                }
                failAwaited()
            }
        }
    }

    /**
     * Polls GetFile while uploading. UpdateFile alone is not a reliable
     * completion signal for preliminary uploads (see TransferLogic), and a
     * dropped update would otherwise hang the UI at "Uploading…" forever.
     * Also declares a stall when no bytes move for TransferLogic.STALL_TIMEOUT_MS.
     */
    private fun startWatchdog(chatId: Long, generation: Int) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (generation == uploadGeneration &&
                _transfer.value.phase == TransferPhase.Uploading
            ) {
                delay(3_000)
                if (generation != uploadGeneration ||
                    _transfer.value.phase != TransferPhase.Uploading
                ) break
                val fileId = uploadFileId
                if (fileId == 0) continue
                val file = runCatching { requireClient().send(TdApi.GetFile(fileId)) }
                    .getOrNull() ?: continue
                onUploadProgress(chatId, file, generation)
                if (_transfer.value.phase == TransferPhase.Uploading &&
                    TransferLogic.isStalled(lastProgressAtMs, System.currentTimeMillis())
                ) {
                    Diagnostics.log(
                        "upload",
                        "stalled: no progress for ${TransferLogic.STALL_TIMEOUT_MS / 1000}s " +
                            "at ${_transfer.value.doneBytes}/${_transfer.value.totalBytes} bytes",
                    )
                    runCatching {
                        requireClient().send(TdApi.CancelPreliminaryUploadFile(fileId))
                    }
                    _transfer.update {
                        it.copy(
                            phase = TransferPhase.Failed,
                            speedBps = 0,
                            message = "Upload stalled (no progress for " +
                                "${TransferLogic.STALL_TIMEOUT_MS / 1000} seconds). " +
                                "Check the connection, then tap Retry upload — " +
                                "bytes already on the server are kept.",
                            retryableUpload = true,
                        )
                    }
                    failAwaited()
                    break
                }
            }
        }
    }

    /** Shared progress handling for UpdateFile and watchdog polls. */
    private fun onUploadProgress(chatId: Long, file: TdApi.File, generation: Int) {
        if (generation != uploadGeneration) return
        if (_transfer.value.phase != TransferPhase.Uploading) return
        val meta = uploadMeta ?: return
        val done = file.remote?.uploadedSize ?: 0
        val now = System.currentTimeMillis()
        if (done != lastProgressBytes) {
            lastProgressBytes = done
            lastProgressAtMs = now
        }
        val speed = speedMeter.add(now, done)
        val ready = TransferLogic.readyToSend(
            done, meta.sizeBytes, file.remote?.isUploadingCompleted == true,
        )
        _transfer.update {
            it.copy(
                doneBytes = done,
                speedBps = if (ready) 0 else speed,
                message = if (ready) "Upload complete, sending message…" else it.message,
            )
        }
        if (ready && !sendTriggered) {
            sendTriggered = true
            watchdogJob?.cancel()
            Diagnostics.log(
                "upload",
                "ready to send: uploaded=$done/${meta.sizeBytes} " +
                    "isUploadingCompleted=${file.remote?.isUploadingCompleted}",
            )
            scope.launch { sendUploadedMessage(chatId, file.id, meta, generation) }
        }
    }

    /**
     * Shows a visible countdown and retries [action] after Telegram's flood
     * wait plus backoff. Bounded by TransferLogic.MAX_FLOOD_RETRIES at the
     * call sites; after that the caller surfaces a Failed state with Retry.
     */
    private fun scheduleFloodRetry(
        floodWaitSeconds: Int,
        generation: Int,
        action: suspend () -> Unit,
    ) {
        floodAttempts++
        val attempt = floodAttempts
        val waitSeconds = TransferLogic.retryDelaySeconds(floodWaitSeconds, attempt)
        Diagnostics.log(
            "upload",
            "flood wait ${floodWaitSeconds}s; retry $attempt/${TransferLogic.MAX_FLOOD_RETRIES} " +
                "in ${waitSeconds}s",
        )
        watchdogJob?.cancel()
        retryJob?.cancel()
        retryJob = scope.launch {
            for (remaining in waitSeconds downTo 1) {
                if (generation != uploadGeneration) return@launch
                _transfer.update {
                    it.copy(
                        phase = TransferPhase.RateLimited,
                        speedBps = 0,
                        message = "Telegram rate limit — retrying in ${remaining}s " +
                            "(attempt $attempt/${TransferLogic.MAX_FLOOD_RETRIES}). " +
                            "Keep the app open.",
                    )
                }
                delay(1_000)
            }
            if (generation != uploadGeneration) return@launch
            _transfer.update {
                it.copy(phase = TransferPhase.Uploading, message = "Retrying…")
            }
            action()
        }
    }

    fun pauseUpload() {
        val fileId = uploadFileId
        if (fileId == 0) return
        // Only an in-flight upload can pause; pausing between files (or a
        // finished transfer) would corrupt the visible state.
        if (_transfer.value.phase != TransferPhase.Uploading &&
            _transfer.value.phase != TransferPhase.RateLimited
        ) return
        uploadGeneration++
        watchdogJob?.cancel()
        retryJob?.cancel()
        // State first: a late UpdateFile must not trigger a send after pausing.
        _transfer.update {
            it.copy(
                phase = TransferPhase.Paused,
                speedBps = 0,
                message = "Paused at ${it.doneBytes} bytes. Resume re-checks server progress.",
            )
        }
        scope.launch {
            runCatching { requireClient().send(TdApi.CancelPreliminaryUploadFile(fileId)) }
            Diagnostics.log("upload", "paused fileId=$fileId")
        }
    }

    fun resumeUpload() {
        if (_transfer.value.phase != TransferPhase.Paused &&
            !(_transfer.value.phase == TransferPhase.Failed &&
                _transfer.value.retryableUpload)
        ) return
        val chatId = if (uploadChatId != 0L) uploadChatId else _testChat.value?.chatId ?: return
        uploadGeneration++
        sendTriggered = false
        floodAttempts = 0
        lastProgressBytes = -1
        lastProgressAtMs = System.currentTimeMillis()
        watchdogJob?.cancel()
        retryJob?.cancel()
        speedMeter.reset()
        _transfer.update {
            it.copy(phase = TransferPhase.Uploading, message = "Resuming…", retryableUpload = false)
        }
        val generation = uploadGeneration
        scope.launch { preliminaryUpload(chatId, generation) }
    }

    fun cancelUpload() {
        val fileId = uploadFileId
        uploadGeneration++
        watchdogJob?.cancel()
        retryJob?.cancel()
        sendingMessageId = 0
        uploadQueue.clear()
        queueProcessing = false
        val done = currentOnDone
        currentOnDone = null
        currentAwaited = false
        _transfer.update {
            it.copy(phase = TransferPhase.Cancelled, speedBps = 0, message = "Upload cancelled.")
        }
        done?.invoke(false)
        scope.launch {
            if (fileId != 0) {
                runCatching { requireClient().send(TdApi.CancelPreliminaryUploadFile(fileId)) }
            }
            Diagnostics.log("upload", "cancelled")
        }
    }

    /** Local JPEG as a TDLib document thumbnail, or null when none. */
    private fun inputThumbnail(): TdApi.InputThumbnail? {
        val file = currentThumbnailFile?.takeIf { it.exists() && it.length() > 0 }
            ?: return null
        val bounds = android.graphics.BitmapFactory.Options()
            .apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
        val width = bounds.outWidth.takeIf { it > 0 } ?: 320
        val height = bounds.outHeight.takeIf { it > 0 } ?: 240
        return TdApi.InputThumbnail(TdApi.InputFileLocal(file.absolutePath), width, height)
    }

    private suspend fun sendUploadedMessage(chatId: Long, fileId: Int, meta: FileMeta, generation: Int) {
        _transfer.update {
            it.copy(phase = TransferPhase.Sending, doneBytes = it.totalBytes, speedBps = 0,
                message = "Upload complete, sending message…")
        }
        try {
            val caption = currentCaptionOverride ?: meta.encodeCaption()
            val message = requireClient().send(
                TdApi.SendMessage(
                    chatId,
                    null,
                    null,
                    TdApi.MessageSendOptions(
                        null, true, false, false, false, 0, false, null, 0, 0, false,
                    ),
                    null,
                    TdApi.InputMessageDocument(
                        TdApi.InputDocument(
                            TdApi.InputFileId(fileId),
                            inputThumbnail(),
                            true,
                        ),
                        TdApi.FormattedText(caption, emptyArray()),
                    ),
                ),
            )
            sendingMessageId = message.id
            Diagnostics.log("upload", "send requested, temporary message id=${message.id}")
            // Never sit in "Sending…" forever: if neither success nor failure
            // arrives, surface a retryable failure. (A late success after this
            // can duplicate the message in the test channel; Phase 1 dedups
            // by caption hash.)
            scope.launch {
                delay(SEND_TIMEOUT_MS)
                if (generation == uploadGeneration &&
                    _transfer.value.phase == TransferPhase.Sending &&
                    sendingMessageId == message.id
                ) {
                    sendingMessageId = 0
                    Diagnostics.log("upload", "send timed out after ${SEND_TIMEOUT_MS / 1000}s")
                    _transfer.update {
                        it.copy(
                            phase = TransferPhase.Failed,
                            speedBps = 0,
                            message = "Sending timed out. Tap Retry upload to try again.",
                            retryableUpload = true,
                        )
                    }
                    failAwaited()
                }
            }
            // If TDLib already marked it sent (fast path), the update may have raced us;
            // check sendingState directly.
            if (message.sendingState == null) {
                handleSent(message)
            }
        } catch (e: TdException) {
            if (generation != uploadGeneration) return
            Diagnostics.log("upload", "send failed: ${e.message}")
            val flood = e.floodWaitSeconds
            if (flood != null && floodAttempts < TransferLogic.MAX_FLOOD_RETRIES) {
                scheduleFloodRetry(flood, generation) {
                    sendUploadedMessage(chatId, fileId, meta, generation)
                }
            } else {
                _transfer.update {
                    it.copy(phase = TransferPhase.Failed,
                        message = "Send failed: ${e.message}", retryableUpload = true)
                }
                failAwaited()
            }
        }
    }

    /** Downloads the last uploaded file fresh (local copy deleted first) and verifies SHA-256. */
    fun downloadAndVerify() {
        val uploaded = _lastUpload.value ?: return
        speedMeter.reset()
        _transfer.value = TransferState(
            phase = TransferPhase.Downloading,
            fileName = uploaded.meta.name,
            totalBytes = uploaded.meta.sizeBytes,
            message = "Deleting local copy, then downloading from Telegram…",
        )
        scope.launch {
            try {
                val c = requireClient()
                // Re-fetch the message so we use the server-side file id, not a stale one.
                val message = c.send(TdApi.GetMessage(uploaded.chatId, uploaded.messageId))
                val doc = (message.content as? TdApi.MessageDocument)?.document
                    ?: throw IllegalStateException("Message is not a document")
                val captionMeta = FileMeta.decodeCaption(
                    (message.content as TdApi.MessageDocument).caption?.text,
                )
                Diagnostics.log(
                    "download",
                    "caption metadata ${if (captionMeta != null) "parsed OK" else "MISSING/invalid"}",
                )
                val fileId = doc.document.id
                runCatching { c.send(TdApi.DeleteFile(fileId)) }
                val file = c.send(TdApi.DownloadFile(fileId, 32, 0, 0, false))
                uploadFileId = file.id // reuse progress tracking in onFileUpdate
                Diagnostics.log("download", "download started fileId=${file.id}")
                val fresh = runCatching { c.send(TdApi.GetFile(file.id)) }.getOrNull() ?: file
                if (fresh.local?.isDownloadingCompleted == true) {
                    verifyDownloaded(fresh, uploaded.meta)
                }
            } catch (e: Exception) {
                Diagnostics.log("download", "failed: ${e.message}")
                _transfer.update {
                    it.copy(phase = TransferPhase.Failed, speedBps = 0,
                        message = "Download failed: ${e.message}")
                }
            }
        }
    }

    private fun onFileUpdate(file: TdApi.File) {
        if (file.id != uploadFileId || uploadFileId == 0) return
        val state = _transfer.value
        when (state.phase) {
            TransferPhase.Uploading -> {
                val chatId = if (uploadChatId != 0L) uploadChatId else _testChat.value?.chatId
                if (chatId != null) onUploadProgress(chatId, file, uploadGeneration)
            }
            TransferPhase.Downloading -> {
                val done = file.local?.downloadedSize ?: 0
                val speed = speedMeter.add(System.currentTimeMillis(), done)
                _transfer.update { it.copy(doneBytes = done, speedBps = speed) }
                if (file.local?.isDownloadingCompleted == true) {
                    val meta = _lastUpload.value?.meta
                    if (meta != null) scope.launch { verifyDownloaded(file, meta) }
                }
            }
            else -> Unit
        }
    }

    private suspend fun verifyDownloaded(file: TdApi.File, meta: FileMeta) {
        if (verifying) return
        verifying = true
        try {
            verifyDownloadedInner(file, meta)
        } finally {
            verifying = false
        }
    }

    private suspend fun verifyDownloadedInner(file: TdApi.File, meta: FileMeta) {
        _transfer.update {
            it.copy(phase = TransferPhase.Verifying, speedBps = 0,
                doneBytes = it.totalBytes, message = "Downloaded. Verifying SHA-256…")
        }
        val path = file.local?.path
        if (path.isNullOrEmpty()) {
            _transfer.update {
                it.copy(phase = TransferPhase.Failed, message = "Download finished but no local path.")
            }
            return
        }
        val actual = withContext(Dispatchers.IO) { Hashing.sha256Hex(File(path)) }
        val ok = actual.equals(meta.sha256, ignoreCase = true)
        Diagnostics.log(
            "download",
            "sha256 ${if (ok) "MATCH" else "MISMATCH"} expected=${meta.sha256.take(16)}… actual=${actual.take(16)}…",
        )
        _transfer.update {
            it.copy(
                phase = if (ok) TransferPhase.Done else TransferPhase.Failed,
                message = if (ok) {
                    "Verified: downloaded file is byte-for-byte identical (SHA-256 match)."
                } else {
                    "SHA-256 MISMATCH — file corrupted. See diagnostics."
                },
            )
        }
    }

    // ---- Phase 1: folders, registry, gallery index, upload queue ----

    private fun handleSent(message: TdApi.Message) {
        val doc = (message.content as? TdApi.MessageDocument)?.document
        val meta = uploadMeta
        if (doc != null && meta != null) {
            _lastUpload.value = UploadedFile(
                chatId = message.chatId,
                messageId = message.id,
                fileId = doc.document.id,
                meta = meta,
            )
            if (currentIndexOnSent) scope.launch {
                runCatching {
                    dao.upsertFile(
                        FileEntity(
                            chatId = message.chatId,
                            messageId = message.id,
                            name = meta.name,
                            sizeBytes = meta.sizeBytes,
                            sha256 = meta.sha256,
                            mimeType = meta.mimeType,
                            epochSeconds = meta.epochSeconds,
                            tdFileId = doc.document.id,
                            thumbTdFileId = doc.thumbnail?.file?.id ?: 0,
                            localPath = uploadLocalFile?.absolutePath,
                            thumbPath = currentThumbnailFile?.absolutePath,
                            durationSeconds = currentDurationSeconds
                                .takeIf { it > 0 } ?: meta.durationSeconds,
                            relativePath = meta.relativePath,
                            accountId = accountStamp(),
                        ),
                    )
                }
            }
        }
        sendingMessageId = 0
        val remaining = uploadQueue.size
        _transfer.update {
            it.copy(
                phase = TransferPhase.Sent,
                doneBytes = it.totalBytes,
                speedBps = 0,
                message = if (remaining > 0) {
                    "Sent. $remaining file(s) left in queue."
                } else {
                    "Uploaded and sent."
                },
            )
        }
        Diagnostics.log("upload", "message sent, id=${message.id}")
        val done = currentOnDone
        currentOnDone = null
        currentAwaited = false
        done?.invoke(true)
    }

    /** Queues files for sequential upload into one folder. */
    fun enqueueUploads(files: List<Pair<File, FileMeta>>, chatId: Long) {
        files.forEach { (file, meta) -> uploadQueue.addLast(Triple(file, meta, chatId)) }
        Diagnostics.log("upload", "queued ${files.size} file(s), queue=${uploadQueue.size}")
        if (!queueProcessing) processNextInQueue()
    }

    private fun processNextInQueue() {
        val next = uploadQueue.removeFirstOrNull()
        if (next == null) {
            queueProcessing = false
            return
        }
        queueProcessing = true
        val (file, meta, chatId) = next
        scope.launch {
            val outcome = if (SplitLogic.needsSplit(meta.sizeBytes, splitThresholdBytes)) {
                // Resume an interrupted manual split: parts already in the
                // channel (found by rescan) are not uploaded again.
                runCatching { scanFolder(chatId) }
                val alreadyDone = dao.fileParts(chatId, meta.sha256)
                    .map { it.partIndex }.toSet()
                // Thumbnail/duration come from the whole original: part
                // files are byte ranges and cannot be decoded as video.
                val thumb = withContext(Dispatchers.IO) {
                    Thumbnails.generate(context, file, meta.sha256, meta.mimeType, meta.name)
                }
                val duration = if (meta.mimeType.startsWith("video/")) {
                    withContext(Dispatchers.IO) { Thumbnails.durationSeconds(file) }
                } else {
                    0
                }
                uploadSplitParts(
                    meta = meta.copy(
                        durationSeconds = duration.takeIf { it > 0 }
                            ?: meta.durationSeconds,
                    ),
                    chatId = chatId,
                    alreadyDoneParts = alreadyDone,
                    createPartFile = { part ->
                        withContext(Dispatchers.IO) {
                            val dir = File(context.cacheDir, "uploads").apply { mkdirs() }
                            createPartFileFrom(
                                file, part,
                                File(dir, "${meta.sha256.take(12)}-part${part.index}"),
                            )
                        }
                    },
                    onPartDone = { _, _, _ -> },
                    thumbnailFile = thumb?.file,
                )
            } else {
                uploadAndAwait(file, meta, chatId)
            }
            if (outcome == UploadOutcome.Success) {
                processNextInQueue()
            } else {
                // Stop the queue on failure/cancel; user can re-pick files.
                uploadQueue.clear()
                queueProcessing = false
            }
        }
    }

    private val foldersMutex = Mutex()
    private val folderCreateMutex = Mutex()
    @Volatile private var foldersLoaded = false
    @Volatile private var foldersScanned = false

    fun refreshFolders() {
        foldersScanned = false
        scope.launch { runCatching { ensureFoldersScanned() }
            .onFailure { Diagnostics.log("folders", "sync failed: ${it.message}") } }
    }

    /** Registry -> Room folder list (no history scan). Safe to call often. */
    suspend fun ensureFoldersLoaded() {
        if (foldersLoaded) return
        foldersMutex.withLock {
            if (foldersLoaded) return
            syncFolders(scan = false)
            foldersLoaded = true
        }
        resumePendingChannelOps()
    }

    /** Folder list + full history scan into the local index, once per login. */
    suspend fun ensureFoldersScanned() {
        ensureFoldersLoaded()
        if (foldersScanned) return
        foldersMutex.withLock {
            if (foldersScanned) return
            dao.folders().forEach { folder ->
                runCatching { scanFolder(folder.chatId) }
                    .onFailure {
                        Diagnostics.log("folders", "scan ${folder.name} failed: ${it.message}")
                    }
            }
            foldersScanned = true
        }
    }

    /**
     * Returns the folder with [name], creating its private channel if
     * needed (Auto Backup source folders). Serialized so two runs can
     * never create duplicate channels for the same name. A folder whose
     * channel was deleted in Telegram is recreated under the same name.
     */
    suspend fun ensureFolder(name: String): FolderEntity {
        ensureFoldersLoaded()
        return folderCreateMutex.withLock {
            val existing = dao.folders().firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (existing != null) {
                val chat = runCatching { requireClient().send(TdApi.GetChat(existing.chatId)) }
                val missing = chat.exceptionOrNull()?.message
                    ?.contains("Chat not found", ignoreCase = true) == true
                if (!missing) return@withLock existing
                Diagnostics.log("folders", "folder '$name' channel gone; recreating")
                dao.deleteFilesInFolder(existing.chatId)
                dao.deleteFilePartsInFolder(existing.chatId)
                dao.deleteBackupPartsInFolder(existing.chatId)
                dao.deleteBackupItemsInFolder(existing.chatId)
                dao.deleteBackupFolderMapping(existing.chatId)
                dao.deleteFolder(existing.chatId)
            }
            createFolderInternal(name)
        }
    }

    /**
     * Discovers folders from the Registry channel (creating it on first use),
     * mirrors them into Room, then scans each folder into the local index.
     * This is what makes a fresh login on a new phone restore everything.
     */
    private suspend fun syncFolders(scan: Boolean) {
        val registryChatId = ensureRegistryChat()
        val fromRegistry = loadRegistryFolders(registryChatId)
        if (fromRegistry != null) {
            fromRegistry.forEach { f ->
                dao.upsertFolder(FolderEntity(f.chatId, f.name, f.createdAtEpochSeconds, accountStamp()))
            }
            Diagnostics.log("folders", "registry loaded: ${fromRegistry.size} folder(s)")
        }
        // Adopt the Phase 0 test channel as a folder so its files show up.
        val testChatId = secretStore.testChatId
        if (testChatId != 0L && dao.folders().none { it.chatId == testChatId }) {
            dao.upsertFolder(FolderEntity(testChatId, "Phase0 Test", 0, accountStamp()))
            persistRegistryFromDb()
        }
        var folders = dao.folders()
        if (folders.isEmpty()) {
            val created = createFolderInternal("My Files")
            folders = listOf(created)
        }
        if (scan) {
            folders.forEach { folder ->
                runCatching { scanFolder(folder.chatId) }
                    .onFailure {
                        Diagnostics.log("folders", "scan ${folder.name} failed: ${it.message}")
                    }
            }
        }
    }

    private suspend fun findChatByTitle(title: String): TdApi.Chat? {
        val c = requireClient()
        val searched = runCatching { c.send(TdApi.SearchChats(title, null, 20)) }.getOrNull()
        if (searched != null) {
            for (chatId in searched.chatIds) {
                val chat = runCatching { c.send(TdApi.GetChat(chatId)) }.getOrNull() ?: continue
                if (chat.title == title) return chat
            }
        }
        return null
    }

    /**
     * Spaces channel create/delete operations out. Auto Backup creating
     * many folder channels in a burst is what triggered Telegram's 429
     * ("retry after 842") when the user then tried to delete a folder.
     */
    private suspend fun throttleChannelOp() {
        val waitMs = lastChannelOpAtMs + TransferLogic.CHANNEL_OP_THROTTLE_MS -
            System.currentTimeMillis()
        if (waitMs > 0) delay(waitMs)
        lastChannelOpAtMs = System.currentTimeMillis()
    }

    private suspend fun createPrivateChannel(title: String, description: String): TdApi.Chat {
        throttleChannelOp()
        return requireClient().send(
            TdApi.CreateNewSupergroupChat(title, false, true, description, null, 0, false),
        )
    }

    private suspend fun ensureRegistryChat(): Long {
        val c = requireClient()
        val stored = secretStore.registryChatId
        if (stored != 0L) {
            val chat = runCatching { c.send(TdApi.GetChat(stored)) }.getOrNull()
            if (chat != null && chat.title == Registry.CHANNEL_TITLE) return stored
        }
        findChatByTitle(Registry.CHANNEL_TITLE)?.let {
            secretStore.registryChatId = it.id
            return it.id
        }
        val created = createPrivateChannel(
            Registry.CHANNEL_TITLE,
            "TeleVault folder registry. Do not delete: it lets a new phone find your folders.",
        )
        secretStore.registryChatId = created.id
        secretStore.registryMessageId = 0
        Diagnostics.log("folders", "created registry channel id=${created.id}")
        saveRegistry(emptyList(), created.id)
        return created.id
    }

    private suspend fun loadRegistryFolders(registryChatId: Long): List<FolderInfo>? {
        val c = requireClient()
        var fromMessageId = 0L
        repeat(5) {
            val history = runCatching {
                c.send(TdApi.GetChatHistory(registryChatId, fromMessageId, 0, 50, false))
            }.getOrNull() ?: return null
            if (history.messages.isEmpty()) return null
            for (message in history.messages) {
                val text = (message.content as? TdApi.MessageText)?.text?.text
                val decoded = Registry.decode(text)
                if (decoded != null) {
                    secretStore.registryMessageId = message.id
                    return decoded
                }
            }
            fromMessageId = history.messages.last().id
        }
        return null
    }

    private suspend fun saveRegistry(folders: List<FolderInfo>, registryChatId: Long) {
        val c = requireClient()
        val text = Registry.encode(folders)
        val content = TdApi.InputMessageText(
            TdApi.FormattedText(text, emptyArray()), null, true,
        )
        val messageId = secretStore.registryMessageId
        if (messageId != 0L) {
            val edited = runCatching {
                c.send(TdApi.EditMessageText(registryChatId, messageId, null, content))
            }.getOrNull()
            if (edited != null) return
        }
        val sent = c.send(
            TdApi.SendMessage(registryChatId, null, null, null, null, content),
        )
        secretStore.registryMessageId = sent.id
    }

    private suspend fun persistRegistryFromDb() {
        val registryChatId = ensureRegistryChat()
        val folders = dao.folders().map {
            FolderInfo(it.chatId, it.name, it.createdAtEpochSeconds)
        }
        saveRegistry(folders, registryChatId)
    }

    private suspend fun createFolderInternal(
        name: String,
        retryOnFlood: Boolean = true,
    ): FolderEntity {
        var attempt = 0
        var createdChat: TdApi.Chat? = null
        while (createdChat == null) {
            try {
                createdChat = createPrivateChannel(name, "TeleVault folder: $name")
            } catch (e: TdException) {
                val flood = e.floodWaitSeconds ?: throw e
                attempt++
                if (!retryOnFlood) throw e // queue processor waits it out
                if (flood > 90 || attempt > TransferLogic.MAX_FLOOD_RETRIES) {
                    // Long limit: surface a friendly message; Auto Backup
                    // retries on its next run, folder upload tells the user.
                    throw IllegalStateException(
                        TransferLogic.floodWaitMessage(
                            "Creating folder '$name'", flood,
                        ),
                    )
                }
                waitWithCountdown("Creating folder '$name'", flood)
            }
        }
        val chat = createdChat
        val entity = FolderEntity(
            chatId = chat.id,
            name = name,
            createdAtEpochSeconds = System.currentTimeMillis() / 1000,
            accountId = accountStamp(),
        )
        dao.upsertFolder(entity)
        persistRegistryFromDb()
        Diagnostics.log("folders", "created folder '$name' id=${chat.id}")
        return entity
    }

    /** Waits out a flood limit, ticking the UI status down each second. */
    private suspend fun waitWithCountdown(action: String, floodSeconds: Int) {
        val total = TransferLogic.retryDelaySeconds(floodSeconds, 1)
        Diagnostics.log("folders", "flood wait ${floodSeconds}s before: $action")
        var remaining = total
        while (remaining > 0) {
            _channelOpStatus.value =
                TransferLogic.floodWaitMessage(action, floodSeconds) +
                    " (${TransferLogic.formatCountdown(remaining)})"
            delay(1_000)
            remaining--
        }
        _channelOpStatus.value = "$action…"
    }

    private val channelOpPrefs
        get() = context.getSharedPreferences("televault_channel_ops", Context.MODE_PRIVATE)

    private fun persistChannelOp(op: ChannelOp) {
        val prefs = channelOpPrefs
        if (op.delete) {
            val current = prefs.getStringSet("pending_deletes", emptySet())
                ?.toMutableSet() ?: mutableSetOf()
            current += op.chatId.toString()
            prefs.edit().putStringSet("pending_deletes", current).apply()
        } else {
            val current = prefs.getStringSet("pending_creates", emptySet())
                ?.toMutableSet() ?: mutableSetOf()
            current += op.name
            prefs.edit().putStringSet("pending_creates", current).apply()
        }
    }

    private fun unpersistChannelOp(op: ChannelOp) {
        val prefs = channelOpPrefs
        if (op.delete) {
            val current = prefs.getStringSet("pending_deletes", emptySet())
                ?.toMutableSet() ?: mutableSetOf()
            current -= op.chatId.toString()
            prefs.edit().putStringSet("pending_deletes", current).apply()
        } else {
            val current = prefs.getStringSet("pending_creates", emptySet())
                ?.toMutableSet() ?: mutableSetOf()
            current -= op.name
            prefs.edit().putStringSet("pending_creates", current).apply()
        }
    }

    /** Re-queues channel ops persisted before an app kill/restart. */
    fun resumePendingChannelOps() {
        val prefs = channelOpPrefs
        val deletes = prefs.getStringSet("pending_deletes", emptySet()) ?: emptySet()
        val creates = prefs.getStringSet("pending_creates", emptySet()) ?: emptySet()
        if (deletes.isEmpty() && creates.isEmpty()) return
        synchronized(channelOpQueue) {
            deletes.forEach { id ->
                id.toLongOrNull()?.let { chatId ->
                    if (channelOpQueue.none { it.delete && it.chatId == chatId }) {
                        channelOpQueue.addLast(ChannelOp(true, chatId, ""))
                    }
                }
            }
            creates.forEach { name ->
                if (channelOpQueue.none { !it.delete && it.name == name }) {
                    channelOpQueue.addLast(ChannelOp(false, 0, name))
                }
            }
        }
        Diagnostics.log(
            "folders",
            "resuming ${deletes.size} pending delete(s), ${creates.size} pending create(s)",
        )
        processChannelOps()
    }

    private fun enqueueChannelOp(op: ChannelOp) {
        synchronized(channelOpQueue) {
            if (channelOpQueue.any {
                    it.delete == op.delete && it.chatId == op.chatId && it.name == op.name
                }
            ) {
                return
            }
            channelOpQueue.addLast(op)
        }
        persistChannelOp(op)
        processChannelOps()
    }

    /**
     * Sequential channel create/delete queue: one at a time, throttled,
     * flood-wait retried automatically with a countdown. The user taps
     * Delete once — even a 14-minute Telegram limit resolves itself.
     */
    private fun processChannelOps() {
        synchronized(channelOpQueue) {
            if (channelOpProcessing) return
            channelOpProcessing = true
        }
        scope.launch {
            try {
                while (true) {
                    val op = synchronized(channelOpQueue) {
                        channelOpQueue.firstOrNull()
                    } ?: break
                    val label = if (op.delete) {
                        val name = dao.folders()
                            .firstOrNull { it.chatId == op.chatId }?.name
                        if (name != null) "Deleting folder '$name'" else "Deleting folder"
                    } else {
                        "Creating folder '${op.name}'"
                    }
                    var attempt = 0
                    var done = false
                    while (!done) {
                        try {
                            _channelOpStatus.value = "$label…"
                            if (op.delete) {
                                deleteFolderNow(op.chatId)
                            } else {
                                createFolderInternal(op.name, retryOnFlood = false)
                            }
                            done = true
                        } catch (e: TdException) {
                            val flood = e.floodWaitSeconds
                            attempt++
                            if (flood == null ||
                                attempt > TransferLogic.MAX_CHANNEL_OP_RETRIES
                            ) {
                                Diagnostics.log(
                                    "folders", "$label failed: ${e.message}",
                                )
                                _fatalError.value = if (flood != null) {
                                    TransferLogic.floodWaitMessage(label, flood)
                                } else {
                                    "$label failed: ${e.message}"
                                }
                                done = true
                            } else {
                                waitWithCountdown(label, flood)
                            }
                        } catch (e: Exception) {
                            // e.g. client not started yet: keep the op
                            // persisted and stop; resumePendingChannelOps
                            // runs again after login/folder load.
                            Diagnostics.log(
                                "folders", "$label deferred: ${e.message}",
                            )
                            _channelOpStatus.value =
                                "$label is queued and will run automatically."
                            return@launch
                        }
                    }
                    synchronized(channelOpQueue) { channelOpQueue.remove(op) }
                    unpersistChannelOp(op)
                }
                _channelOpStatus.value = null
            } finally {
                synchronized(channelOpQueue) { channelOpProcessing = false }
            }
        }
    }

    fun createFolder(name: String) {
        val clean = name.trim().take(80)
        if (clean.isEmpty()) return
        enqueueChannelOp(ChannelOp(delete = false, chatId = 0, name = clean))
    }

    fun renameFolder(chatId: Long, newName: String) {
        val clean = newName.trim().take(80)
        if (clean.isEmpty()) return
        scope.launch {
            runCatching {
                var attempt = 0
                while (true) {
                    try {
                        throttleChannelOp()
                        requireClient().send(TdApi.SetChatTitle(chatId, clean))
                        break
                    } catch (e: TdException) {
                        val flood = e.floodWaitSeconds ?: throw e
                        attempt++
                        if (attempt > TransferLogic.MAX_CHANNEL_OP_RETRIES) throw e
                        waitWithCountdown("Renaming folder to '$clean'", flood)
                    }
                }
                val existing = dao.folders().firstOrNull { it.chatId == chatId }
                dao.upsertFolder(
                    FolderEntity(chatId, clean, existing?.createdAtEpochSeconds ?: 0, accountStamp()),
                )
                // Auto Backup mapping must follow, or the next run would
                // recreate a folder under the old name.
                dao.updateBackupFolderName(chatId, clean)
                dao.updateBackupItemFolderName(chatId, clean)
                persistRegistryFromDb()
            }.onFailure {
                Diagnostics.log("folders", "rename failed: ${it.message}")
                val flood = (it as? TdException)?.floodWaitSeconds
                _fatalError.value = if (flood != null) {
                    TransferLogic.floodWaitMessage("Renaming folder", flood)
                } else {
                    "Could not rename folder: ${it.message}"
                }
                _channelOpStatus.value = null
            }
        }
    }

    /**
     * Queues a folder delete. Sequential + throttled + flood-wait
     * auto-retry (see processChannelOps): deleting several junk folders
     * one after another no longer trips Telegram's 429, and if it does,
     * the queue waits it out with a countdown instead of failing.
     */
    fun deleteFolder(chatId: Long) {
        enqueueChannelOp(ChannelOp(delete = true, chatId = chatId, name = ""))
    }

    private suspend fun deleteFolderNow(chatId: Long) {
        throttleChannelOp()
        requireClient().send(TdApi.DeleteChat(chatId))
        dao.deleteFilesInFolder(chatId)
        dao.deleteFilePartsInFolder(chatId)
        // Backup queue/mapping for this folder go too: counts stay
        // true, and if the source folder is still ticked the next
        // backup recreates the folder and re-uploads. To remove a
        // backup folder for good, untick its source folder first.
        dao.deleteBackupPartsInFolder(chatId)
        dao.deleteBackupItemsInFolder(chatId)
        dao.deleteBackupFolderMapping(chatId)
        dao.deleteFolder(chatId)
        persistRegistryFromDb()
        Diagnostics.log("folders", "deleted folder id=$chatId")
    }

    /** Rebuilds one folder's index by scanning its channel history. */
    suspend fun scanFolder(chatId: Long) {
        val c = requireClient()
        val existing = dao.filesInFolder(chatId)
        val existingByMessage = existing.associateBy { it.messageId }
        val existingByHash = existing.filter { it.sha256.isNotBlank() }
            .associateBy { it.sha256 }
        val found = mutableListOf<FileEntity>()
        val partMessages = mutableListOf<Triple<PartMeta, TdApi.Message, TdApi.Document>>()
        var fromMessageId = 0L
        while (true) {
            val history = c.send(TdApi.GetChatHistory(chatId, fromMessageId, 0, 100, false))
            if (history.messages.isEmpty()) break
            for (message in history.messages) {
                val doc = (message.content as? TdApi.MessageDocument) ?: continue
                val partMeta = PartMeta.decodeCaption(doc.caption?.text)
                if (partMeta != null) {
                    partMessages += Triple(partMeta, message, doc.document)
                    continue
                }
                val captionMeta = FileMeta.decodeCaption(doc.caption?.text)
                val prev = existingByMessage[message.id]
                found.add(
                    FileEntity(
                        chatId = chatId,
                        messageId = message.id,
                        name = captionMeta?.name ?: doc.document.fileName ?: "file",
                        sizeBytes = captionMeta?.sizeBytes ?: doc.document.document.size,
                        sha256 = captionMeta?.sha256 ?: "",
                        mimeType = captionMeta?.mimeType
                            ?: doc.document.mimeType ?: "application/octet-stream",
                        epochSeconds = captionMeta?.epochSeconds ?: message.date.toLong(),
                        tdFileId = doc.document.document.id,
                        thumbTdFileId = doc.document.thumbnail?.file?.id ?: 0,
                        localPath = prev?.localPath,
                        thumbPath = prev?.thumbPath?.takeIf { File(it).exists() }
                            ?: Thumbnails.existing(context, captionMeta?.sha256 ?: "")
                                ?.absolutePath,
                        durationSeconds = captionMeta?.durationSeconds
                            ?.takeIf { it > 0 } ?: prev?.durationSeconds ?: 0,
                        relativePath = captionMeta?.relativePath
                            ?: prev?.relativePath ?: "",
                        accountId = accountStamp(),
                    ),
                )
            }
            val lastId = history.messages.last().id
            if (lastId == fromMessageId) break
            fromMessageId = lastId
            if (history.messages.size < 2) break
        }
        // Split groups: many part messages, ONE gallery item. Duplicate
        // part messages (kill between send and Room update) collapse to
        // the earliest message per part index.
        val fileParts = mutableListOf<FilePartEntity>()
        for ((groupSha, group) in partMessages.groupBy { it.first.groupSha256 }) {
            val totalParts = group.maxOf { it.first.totalParts }
            val byIndex = group.groupBy { it.first.partIndex }
                .mapValues { (_, dupes) -> dupes.minByOrNull { it.second.id }!! }
            val representative = byIndex[1] ?: byIndex.values.minByOrNull { it.first.partIndex }!!
            val meta = representative.first
            val prev = existingByHash[groupSha]
                ?: existingByMessage[representative.second.id]
            found.add(
                FileEntity(
                    chatId = chatId,
                    messageId = representative.second.id,
                    name = meta.name,
                    sizeBytes = meta.totalSizeBytes,
                    sha256 = meta.sha256,
                    mimeType = meta.mimeType,
                    epochSeconds = meta.epochSeconds,
                    tdFileId = representative.third.document.id,
                    thumbTdFileId = byIndex.values
                        .firstNotNullOfOrNull { it.third.thumbnail?.file?.id } ?: 0,
                    localPath = prev?.localPath,
                    thumbPath = prev?.thumbPath?.takeIf { File(it).exists() }
                        ?: Thumbnails.existing(context, groupSha)?.absolutePath,
                    durationSeconds = meta.durationSeconds.takeIf { it > 0 }
                        ?: prev?.durationSeconds ?: 0,
                    relativePath = meta.relativePath.ifBlank {
                        prev?.relativePath ?: ""
                    },
                    partCount = totalParts,
                    partsPresent = byIndex.size,
                    accountId = accountStamp(),
                ),
            )
            byIndex.values.forEach { (partMeta, message, document) ->
                fileParts += FilePartEntity(
                    chatId = chatId,
                    groupSha256 = groupSha,
                    partIndex = partMeta.partIndex,
                    totalParts = totalParts,
                    messageId = message.id,
                    tdFileId = document.document.id,
                    partSizeBytes = partMeta.partSizeBytes,
                    partSha256 = partMeta.partSha256,
                )
            }
            if (byIndex.size < totalParts) {
                Diagnostics.log(
                    "folders",
                    "split group '${meta.name}' incomplete: ${byIndex.size}/$totalParts parts",
                )
            }
        }
        dao.deleteFilesInFolder(chatId)
        if (found.isNotEmpty()) dao.upsertFiles(found)
        dao.deleteFilePartsInFolder(chatId)
        if (fileParts.isNotEmpty()) dao.upsertFileParts(fileParts)
        Diagnostics.log("folders", "scanned folder $chatId: ${found.size} file(s)")
    }


    /**
     * Permanently deletes files from Telegram + the local index. Split
     * files lose every part message. There is no Trash yet (Phase 3):
     * the UI confirmation must say this cannot be undone. Backed-up
     * files get a 'deleted' tombstone so Auto Backup does not resurrect
     * a file the user deliberately deleted.
     * Returns how many files were deleted.
     */
    suspend fun deleteFiles(entities: List<FileEntity>): Int {
        if (entities.isEmpty()) return 0
        val client = requireClient()
        var deleted = 0
        for ((chatId, group) in entities.groupBy { it.chatId }) {
            val messageIds = ArrayList<Long>()
            for (entity in group) {
                if (entity.partCount > 1) {
                    val parts = dao.fileParts(chatId, entity.sha256)
                    if (parts.isNotEmpty()) {
                        messageIds += parts.map { it.messageId }
                    } else {
                        messageIds += entity.messageId
                    }
                } else {
                    messageIds += entity.messageId
                }
            }
            try {
                client.send(
                    TdApi.DeleteMessages(
                        chatId,
                        messageIds.distinct().toLongArray(),
                        true,
                    ),
                )
            } catch (e: TdException) {
                val flood = e.floodWaitSeconds ?: throw e
                throw IllegalStateException(
                    TransferLogic.floodWaitMessage("Deleting these files", flood),
                )
            }
            for (entity in group) {
                dao.deleteFile(chatId, entity.messageId)
                if (entity.partCount > 1) {
                    dao.deleteFilePartsForGroup(chatId, entity.sha256)
                }
                if (entity.sha256.isNotBlank()) {
                    dao.markBackupDeletedByHash(entity.sha256, chatId)
                }
                deleted++
            }
            Diagnostics.log(
                "gallery",
                "deleted ${group.size} file(s) (${messageIds.size} message(s)) from folder $chatId",
            )
        }
        return deleted
    }

    /**
     * Renames a file: caption metadata on Telegram (every part for split
     * files) + the local index, so a rescan keeps the new name.
     */
    suspend fun renameFile(entity: FileEntity, newName: String) {
        val clean = newName.trim().take(200)
        require(clean.isNotEmpty()) { "Name must not be empty" }
        val client = requireClient()
        if (entity.partCount > 1) {
            val parts = dao.fileParts(entity.chatId, entity.sha256)
                .distinctBy { it.partIndex }
            require(parts.isNotEmpty()) { "Split parts not found in index" }
            for (part in parts) {
                val partMeta = PartMeta(
                    groupSha256 = entity.sha256,
                    partIndex = part.partIndex,
                    totalParts = entity.partCount,
                    name = clean,
                    totalSizeBytes = entity.sizeBytes,
                    sha256 = entity.sha256,
                    partSha256 = part.partSha256,
                    partSizeBytes = part.partSizeBytes,
                    epochSeconds = entity.epochSeconds,
                    mimeType = entity.mimeType,
                    durationSeconds = entity.durationSeconds,
                    relativePath = entity.relativePath,
                )
                client.send(
                    TdApi.EditMessageCaption(
                        entity.chatId,
                        part.messageId,
                        null,
                        TdApi.FormattedText(partMeta.encodeCaption(), emptyArray()),
                        false,
                    ),
                )
            }
        } else {
            val meta = FileMeta(
                name = clean,
                sizeBytes = entity.sizeBytes,
                sha256 = entity.sha256,
                epochSeconds = entity.epochSeconds,
                mimeType = entity.mimeType,
                durationSeconds = entity.durationSeconds,
                relativePath = entity.relativePath,
            )
            client.send(
                TdApi.EditMessageCaption(
                    entity.chatId,
                    entity.messageId,
                    null,
                    TdApi.FormattedText(meta.encodeCaption(), emptyArray()),
                    false,
                ),
            )
        }
        dao.renameFile(entity.chatId, entity.messageId, clean)
        Diagnostics.log("gallery", "renamed '${entity.name}' to '$clean'")
    }

    /**
     * Best-effort: attach a locally generated thumbnail to an older
     * message that has none on the server (uploaded before thumbnails
     * existed), by editing its media with the same file + caption.
     * Failure is harmless: the local thumbnail cache still works.
     */
    suspend fun backfillThumbnail(entity: FileEntity, thumbnailFile: File) {
        if (entity.thumbTdFileId != 0 || entity.tdFileId == 0) return
        if (entity.partCount > 1) return // part messages keep local thumb
        val bounds = android.graphics.BitmapFactory.Options()
            .apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(thumbnailFile.absolutePath, bounds)
        val width = bounds.outWidth.takeIf { it > 0 } ?: return
        val height = bounds.outHeight.takeIf { it > 0 } ?: return
        val meta = FileMeta(
            name = entity.name,
            sizeBytes = entity.sizeBytes,
            sha256 = entity.sha256,
            epochSeconds = entity.epochSeconds,
            mimeType = entity.mimeType,
            durationSeconds = entity.durationSeconds,
            relativePath = entity.relativePath,
        )
        runCatching {
            requireClient().send(
                TdApi.EditMessageMedia(
                    entity.chatId,
                    entity.messageId,
                    null,
                    TdApi.InputMessageDocument(
                        TdApi.InputDocument(
                            TdApi.InputFileId(entity.tdFileId),
                            TdApi.InputThumbnail(
                                TdApi.InputFileLocal(thumbnailFile.absolutePath),
                                width,
                                height,
                            ),
                            true,
                        ),
                        TdApi.FormattedText(meta.encodeCaption(), emptyArray()),
                    ),
                ),
            )
            Diagnostics.log("thumb", "backfilled server thumbnail for '${entity.name}'")
        }.onFailure {
            Diagnostics.log("thumb", "thumbnail backfill failed: ${it.message}")
        }
    }

    /**
     * Downloads a split file: every part, joined in order, original
     * SHA-256 verified. Returns null (and deletes the joined file) on
     * any mismatch or missing part — never a corrupt "original".
     */
    private suspend fun downloadSplitToLocal(entity: FileEntity): String? {
        entity.localPath?.let {
            if (File(it).exists() && File(it).length() == entity.sizeBytes) return it
        }
        val parts = dao.fileParts(entity.chatId, entity.sha256)
            .distinctBy { it.partIndex }
            .sortedBy { it.partIndex }
        if (parts.size < entity.partCount) {
            Diagnostics.log(
                "download",
                "split file '${entity.name}' incomplete: ${parts.size}/${entity.partCount} parts",
            )
            return null
        }
        val needed = entity.sizeBytes + (parts.maxOfOrNull { it.partSizeBytes } ?: 0)
        if (context.filesDir.usableSpace < needed) {
            Diagnostics.log(
                "download",
                "not enough storage to restore '${entity.name}': " +
                    "need ~$needed bytes free",
            )
            return null
        }
        val partFiles = ArrayList<File>()
        for (part in parts) {
            val file = requireClient().send(
                TdApi.DownloadFile(part.tdFileId, 16, 0, 0, true),
            )
            val path = file.local?.path
            if (path.isNullOrEmpty() || file.local?.isDownloadingCompleted != true) {
                Diagnostics.log("download", "part ${part.partIndex} download incomplete")
                return null
            }
            partFiles += File(path)
        }
        val safeName = entity.name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100)
            .ifBlank { "file" }
        val output = File(
            File(context.filesDir, "downloads").apply { mkdirs() },
            "${entity.sha256.take(12)}-$safeName",
        )
        val ok = withContext(Dispatchers.IO) {
            SplitLogic.joinAndVerify(partFiles, output, entity.sha256)
        }
        // Part copies are TDLib-managed; delete them either way so a
        // retry re-downloads fresh and storage is not held twice.
        parts.forEach { part ->
            runCatching { requireClient().send(TdApi.DeleteFile(part.tdFileId)) }
        }
        if (!ok) {
            Diagnostics.log(
                "download",
                "split join SHA-256 MISMATCH for '${entity.name}'; joined file deleted",
            )
            return null
        }
        dao.setLocalPath(entity.chatId, entity.messageId, output.absolutePath)
        Diagnostics.log("download", "split file restored and verified: '${entity.name}'")
        return output.absolutePath
    }

    /** Downloads a file (or its thumbnail) and returns the local path. */
    suspend fun downloadToLocal(entity: FileEntity, thumbnail: Boolean = false): String? {
        if (!thumbnail && entity.partCount > 1) return downloadSplitToLocal(entity)
        val fileId = if (thumbnail) entity.thumbTdFileId else entity.tdFileId
        if (fileId == 0) return null
        val existingPath = if (thumbnail) entity.thumbPath else entity.localPath
        if (!existingPath.isNullOrEmpty() && File(existingPath).exists()) return existingPath
        val file = requireClient().send(TdApi.DownloadFile(fileId, 16, 0, 0, true))
        val path = file.local?.path
        if (path.isNullOrEmpty() || file.local?.isDownloadingCompleted != true) return null
        if (thumbnail) {
            dao.setThumbPath(entity.chatId, entity.messageId, path)
        } else {
            dao.setLocalPath(entity.chatId, entity.messageId, path)
        }
        return path
    }


    companion object {
        const val TEST_CHANNEL_TITLE = "TeleVault: Phase0 Test"
        const val APP_VERSION = "0.2.1-phase2"
        const val SEND_TIMEOUT_MS = 300_000L
        const val BUSY_WAIT_TIMEOUT_MS = 30 * 60_000L
    }
}
