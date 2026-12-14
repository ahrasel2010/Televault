package app.televault.td

import android.content.Context
import android.os.Build
import app.televault.core.Diagnostics
import app.televault.core.FileMeta
import app.televault.core.Hashing
import app.televault.core.Redactor
import app.televault.core.SpeedMeter
import app.televault.core.TransferLogic
import app.televault.data.ApiCredentials
import app.televault.data.SecretStore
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File

data class MeInfo(val displayName: String, val isPremium: Boolean)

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
                    AuthState.Ready -> onReady()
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
                    val message = update.message
                    val doc = (message.content as? TdApi.MessageDocument)?.document
                    val meta = uploadMeta
                    if (doc != null && meta != null) {
                        _lastUpload.value = UploadedFile(
                            chatId = message.chatId,
                            messageId = message.id,
                            fileId = doc.document.id,
                            meta = meta,
                        )
                    }
                    sendingMessageId = 0
                    _transfer.update {
                        it.copy(
                            phase = TransferPhase.Sent,
                            doneBytes = it.totalBytes,
                            speedBps = 0,
                            message = "Uploaded and sent. Now download it back to verify.",
                        )
                    }
                    Diagnostics.log("upload", "message sent, id=${message.id}")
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
                    }
                }
            }
            else -> Unit
        }
    }

    private suspend fun sendParameters() {
        val creds = credentials ?: return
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
            )
            Diagnostics.log(
                "auth",
                "logged in as ${_me.value?.displayName}, premium=${me.isPremium}",
            )
            findOrCreateTestChat()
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
            secretStore.clearAll()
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
    fun startUpload(localFile: File, meta: FileMeta) {
        val chat = _testChat.value
        if (chat == null) {
            _transfer.value = TransferState(
                phase = TransferPhase.Failed,
                message = "Test channel not ready yet.",
            )
            return
        }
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
        scope.launch { preliminaryUpload(chat.chatId, generation) }
    }

    private suspend fun preliminaryUpload(chatId: Long, generation: Int) {
        val file = uploadLocalFile ?: return
        val meta = uploadMeta ?: return
        try {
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
        val chat = _testChat.value ?: return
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
        scope.launch { preliminaryUpload(chat.chatId, generation) }
    }

    fun cancelUpload() {
        val fileId = uploadFileId
        uploadGeneration++
        watchdogJob?.cancel()
        retryJob?.cancel()
        sendingMessageId = 0
        _transfer.update {
            it.copy(phase = TransferPhase.Cancelled, speedBps = 0, message = "Upload cancelled.")
        }
        scope.launch {
            if (fileId != 0) {
                runCatching { requireClient().send(TdApi.CancelPreliminaryUploadFile(fileId)) }
            }
            Diagnostics.log("upload", "cancelled")
        }
    }

    private suspend fun sendUploadedMessage(chatId: Long, fileId: Int, meta: FileMeta, generation: Int) {
        _transfer.update {
            it.copy(phase = TransferPhase.Sending, doneBytes = it.totalBytes, speedBps = 0,
                message = "Upload complete, sending message…")
        }
        try {
            val caption = meta.encodeCaption()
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
                        TdApi.InputDocument(TdApi.InputFileId(fileId), null, true),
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
                }
            }
            // If TDLib already marked it sent (fast path), the update may have raced us;
            // check sendingState directly.
            if (message.sendingState == null) {
                val doc = (message.content as? TdApi.MessageDocument)?.document
                if (doc != null) {
                    _lastUpload.value = UploadedFile(chatId, message.id, doc.document.id, meta)
                    sendingMessageId = 0
                    _transfer.update {
                        it.copy(phase = TransferPhase.Sent,
                            message = "Uploaded and sent. Now download it back to verify.")
                    }
                }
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
                val chat = _testChat.value
                if (chat != null) onUploadProgress(chat.chatId, file, uploadGeneration)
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

    companion object {
        const val TEST_CHANNEL_TITLE = "TeleVault: Phase0 Test"
        const val APP_VERSION = "0.0.1-phase0"
        const val SEND_TIMEOUT_MS = 300_000L
    }
}
