package app.televault.td

import android.content.Context
import android.os.Build
import app.televault.core.AccountLogic
import app.televault.core.BackupConfigSnapshot
import app.televault.core.BackupConfigSync
import app.televault.core.BackupLogic
import app.televault.core.Diagnostics
import app.televault.core.FileMeta
import app.televault.core.GalleryLogic
import app.televault.core.Hashing
import app.televault.core.ManualUploadEntry
import app.televault.core.ManualUploadQueueLogic
import app.televault.core.OfflinePending
import app.televault.core.OfflineSyncAction
import app.televault.core.OfflineSyncLogic
import app.televault.core.OfflineSyncMode
import app.televault.core.Redactor
import app.televault.core.SpeedMeter
import app.televault.core.FolderInfo
import app.televault.BuildConfig
import app.televault.core.PartMeta
import app.televault.core.Phase3Logic
import app.televault.core.Registry
import app.televault.core.RestoreDestination
import app.televault.core.RestoreLogic
import app.televault.core.RestorePhase
import app.televault.core.RestoreState
import app.televault.core.formatBytes
import app.televault.core.SplitLogic
import app.televault.core.TransferLogic
import app.televault.data.AccountEntity
import app.televault.data.AccountScope
import app.televault.data.AccountStore
import app.televault.data.ApiCredentials
import app.televault.data.FileEntity
import app.televault.data.FilePartEntity
import app.televault.data.FolderEntity
import app.televault.data.IndexDb
import app.televault.data.ManualUploadQueueStore
import app.televault.data.OfflineSyncSettingsStore
import app.televault.data.SecretStore
import app.televault.backup.BackupNotifications
import app.televault.backup.BackupProgress
import app.televault.backup.BackupScheduler
import app.televault.backup.ManualUploadScheduler
import app.televault.media.GallerySaver
import app.televault.media.Thumbnails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File

data class MeInfo(
    val displayName: String,
    val isPremium: Boolean,
    val userId: Long = 0,
    val username: String = "",
    /** Masked only (Redactor.maskPhone); never the raw number. */
    val phoneMasked: String = "",
    /** Local path of the downloaded small profile photo, if any. */
    val profilePhotoPath: String? = null,
)

data class TestChat(val chatId: Long, val title: String)

/**
 * A flood wait was interrupted by the user's Pause/Cancel (only
 * thrown where the caller can honour it, e.g. Auto Backup folder
 * creation). The queue item stays pending; nothing is lost.
 */
class FloodWaitInterruptedException :
    Exception("Flood wait interrupted by pause/cancel")

/** A Telegram contact the user can share a file with. */
data class ShareTarget(val userId: Long, val displayName: String, val username: String)

/** One member of a shared folder channel. */
data class FolderMember(val userId: Long, val displayName: String, val role: String)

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
    /** Files still waiting in the upload queue behind this transfer. */
    val queueRemaining: Int = 0,
    /**
     * Epoch ms when a Telegram flood wait ends and this transfer
     * continues by itself (1.0.14), 0 when not rate-limited.
     */
    val floodResumeAtMs: Long = 0,
) {
    /** Finished states the UI may auto-dismiss / close. */
    val isTerminal: Boolean
        get() = phase == TransferPhase.Sent || phase == TransferPhase.Done ||
            phase == TransferPhase.Failed || phase == TransferPhase.Cancelled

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
 * Live full-file download banner (1.0.5): progress text plus WHY
 * the file is downloading and Pause/Cancel controls. Before this
 * the banner was a bare progress line — when a 337.7 MB video
 * started downloading itself over mobile data there was no reason
 * shown and no way to stop it.
 */
data class DownloadBanner(
    val text: String,
    val reason: String,
    val paused: Boolean = false,
)

/**
 * Structured state of the current full-file download (1.0.8), so the
 * viewer itself can show part x/N, overall bytes, percent, speed
 * and Pause/Resume/Cancel. Before this the only progress lived in
 * the main-screen banner — which the full-screen viewer dialog
 * covers — so tapping Download on a 5.4 GB split file looked like
 * nothing happened at all.
 */
enum class ActiveDownloadPhase {
    Preparing, Downloading, Paused, Joining, Done, Failed, Cancelled,
}

data class ActiveDownloadState(
    val chatId: Long,
    val messageId: Long,
    val fileName: String,
    val phase: ActiveDownloadPhase,
    val partIndex: Int = 1,
    val partCount: Int = 1,
    val doneBytes: Long = 0,
    val totalBytes: Long = 0,
    val speedBps: Long = 0,
    val message: String = "",
    val savedPath: String? = null,
) {
    val fraction: Float
        get() = if (totalBytes > 0) {
            (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
        } else {
            0f
        }
    val isRunning: Boolean
        get() = phase == ActiveDownloadPhase.Preparing ||
            phase == ActiveDownloadPhase.Downloading ||
            phase == ActiveDownloadPhase.Joining
}

/**
 * Consent prompt for background offline downloads: how many files
 * and bytes are waiting. Shown instead of silently using mobile
 * data (or any network in Ask mode).
 */
data class OfflineSyncPrompt(
    val pending: OfflinePending,
    val message: String,
)

/**
 * Phase 0 scope: login, one private test channel, one-file upload/download proof.
 * Phase 1 grows folders/gallery on top of this layer; keep TDLib types inside td/.
 */
class TelegramRepository(
    private val context: Context,
    // Per-account: swapped when the active account slot changes.
    private var secretStore: SecretStore,
    private val scope: CoroutineScope,
    private val db: IndexDb = IndexDb.get(context),
) {
    private var client: TdClient? = null
    private var credentials: ApiCredentials? = null

    /**
     * One-shot callback for "use a different number": after LogOut
     * destroys the half-finished session and the client reaches
     * Closed, the caller restarts login with the same API keys.
     * Without this the only way out of a wrong number was Reset
     * setup, which also wipes the saved api_id/api_hash.
     */
    @Volatile private var pendingLoginRestart: (() -> Unit)? = null

    /** Account slot the running TDLib client belongs to. */
    private val _activeSlot = MutableStateFlow(AccountStore.activeSlot(context))
    val activeSlot: StateFlow<String> = _activeSlot.asStateFlow()

    /** Restore All progress text for the UI, null when idle. */
    private val _restoreProgress = MutableStateFlow<String?>(null)
    val restoreProgress: StateFlow<String?> = _restoreProgress.asStateFlow()

    /**
     * Full restore job state (1.0.4): phase, counts, bytes and the
     * Pause/Resume/Cancel controls read this. It lives here, not in
     * a screen, so leaving Restore and coming back still shows the
     * running job; the finished summary stays until the next run.
     */
    private val _restoreState = MutableStateFlow<RestoreState?>(null)
    val restoreState: StateFlow<RestoreState?> =
        _restoreState.asStateFlow()
    @Volatile private var restorePauseRequested = false
    @Volatile private var restoreCancelRequested = false
    /** True only while restore itself is inside a download, so
     * pause/cancel interrupting that download never touches a
     * viewer/offline download the user started separately. */
    @Volatile private var restoreDownloading = false

    fun pauseRestore() {
        if (_restoreState.value?.isRunning == true) {
            restorePauseRequested = true
        }
    }

    fun resumeRestore() {
        restorePauseRequested = false
    }

    fun cancelRestore() {
        if (_restoreState.value?.isRunning == true) {
            restoreCancelRequested = true
            restorePauseRequested = false
        }
    }

    private fun setRestoreState(state: RestoreState?) {
        _restoreState.value = state
        _restoreProgress.value = state?.message
    }
    private var updatesJob: Job? = null

    private val _authState = MutableStateFlow<AuthState>(AuthState.Starting)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    private val _connection = MutableStateFlow("Not connected")
    val connection: StateFlow<String> = _connection.asStateFlow()

    /** True when TDLib reports a live connection (offline otherwise). */
    val isConnected: Boolean get() = _connection.value == "Connected"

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

    // ---- Account switch / auth watchdog (1.0.15) ----
    // Before this, Starting/WaitTdlibParameters could hang
    // forever with no error and no Retry (the 2026-12-25
    // switch screenshot), a parameters failure killed the
    // update collector silently, a double-tap switch raced
    // on mutable globals, and "Switched account." was shown
    // before Ready. Now: one switch at a time under a mutex,
    // every client carries a generation so a dead client's
    // updates can never touch the new one, parameters use
    // captured slot/credentials, and a watchdog restarts the
    // client once then surfaces a visible error + Retry.
    private val switchMutex = Mutex()
    @Volatile private var clientGeneration = 0
    @Volatile private var closedSignal: CompletableDeferred<Unit>? = null
    @Volatile private var closedSignalGeneration = -1
    private var authWatchdogJob: Job? = null
    @Volatile private var authAutoRetriesUsed = 0

    /** True only while a switch close+start is in flight. */
    private val _switching = MutableStateFlow(false)
    val switching: StateFlow<Boolean> = _switching.asStateFlow()

    /**
     * Saved name of the account being connected to, until
     * Ready/GetMe replaces it. Null on a plain cold start.
     */
    private val _switchTargetName = MutableStateFlow<String?>(null)
    val switchTargetName: StateFlow<String?> =
        _switchTargetName.asStateFlow()

    /** Watchdog gave up: show the error and a Retry button. */
    private val _authStuck = MutableStateFlow(false)
    val authStuck: StateFlow<Boolean> = _authStuck.asStateFlow()

    /**
     * Set when the logged-in Telegram account already exists in
     * another slot (same account added twice). The UI warns and
     * Auto Backup refuses to run for duplicate slots; nothing is
     * deleted automatically.
     */
    private val _duplicateAccountWarning = MutableStateFlow<String?>(null)
    val duplicateAccountWarning: StateFlow<String?> =
        _duplicateAccountWarning.asStateFlow()

    /**
     * Live full-file download banner: progress ("Downloading
     * 'x.jpg' — 3.2 MB of 6.6 MB (48%)"), the reason it is
     * downloading, and Pause/Cancel. Null when idle. Before 1.0.2
     * an offline/viewer download showed nothing for up to the 90 s
     * stall timeout, then two duplicate error cards; before 1.0.5
     * it showed progress with no reason and no way to stop it.
     */
    private val _downloadBanner = MutableStateFlow<DownloadBanner?>(null)
    val downloadBanner: StateFlow<DownloadBanner?> =
        _downloadBanner.asStateFlow()

    /**
     * Clears the download banner only if it still belongs to
     * [owner] (1.0.13). Every job that puts the banner up calls
     * this when it ends — finished, failed or cancelled — so the
     * last file's name never stays on screen, and one job ending
     * never wipes another job's live banner.
     */
    private fun clearDownloadBanner(
        owner: TransferLogic.BannerOwner,
    ) {
        if (TransferLogic.shouldClearBanner(
                _downloadBanner.value?.reason, owner,
            )
        ) {
            _downloadBanner.value = null
        }
    }

    /** Structured download state for the in-viewer progress UI. */
    private val _activeDownload =
        MutableStateFlow<ActiveDownloadState?>(null)
    val activeDownload: StateFlow<ActiveDownloadState?> =
        _activeDownload.asStateFlow()
    private val downloadSpeedMeter = SpeedMeter()

    private fun updateActiveDownload(
        transform: (ActiveDownloadState) -> ActiveDownloadState,
    ) {
        _activeDownload.update { current ->
            current?.let(transform)
        }
    }

    /** Real reason the last full download failed, for honest UI. */
    @Volatile var lastDownloadError: String? = null
        private set

    /** True when the last download ended because the user paused
     * or cancelled it, so callers do not report it as a failure. */
    @Volatile var lastDownloadStoppedByUser: Boolean = false
        private set

    // One download per file at a time: viewer + offline + folder
    // sync tapping the same file used to race, and one stall-cancel
    // killed the other's download too.
    private val downloadMutexes =
        java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private fun downloadMutex(key: String): Mutex =
        downloadMutexes.getOrPut(key) { Mutex() }

    // ---- Background offline-copy sync (1.0.5) ----
    // Never silent on mobile data: Wi-Fi only by default, otherwise
    // a consent prompt with the pending count + size. The banner
    // Pause/Cancel controls work for this job and for single
    // viewer/offline downloads alike.
    val offlineSyncSettings: OfflineSyncSettingsStore =
        OfflineSyncSettingsStore.get(context)
    private val _offlineSyncPrompt =
        MutableStateFlow<OfflineSyncPrompt?>(null)
    val offlineSyncPrompt: StateFlow<OfflineSyncPrompt?> =
        _offlineSyncPrompt.asStateFlow()
    private val _offlinePending =
        MutableStateFlow<OfflinePending?>(null)
    val offlinePending: StateFlow<OfflinePending?> =
        _offlinePending.asStateFlow()
    @Volatile private var offlineSyncRunning = false
    @Volatile private var offlineSyncPauseRequested = false
    @Volatile private var offlineSyncCancelRequested = false
    /** Pending signature the user already said Later/Cancel to, so
     * a flapping connection does not re-prompt every minute. A
     * changed pending set prompts again. */
    @Volatile private var offlinePromptDismissedKey: String? = null

    // Active single-file download control (banner Pause/Cancel).
    @Volatile private var activeDownloadEntity: FileEntity? = null
    @Volatile private var activeDownloadReason: String = ""
    @Volatile private var downloadPauseRequested = false
    @Volatile private var downloadCancelRequested = false
    @Volatile private var pausedDownloadEntity: FileEntity? = null
    @Volatile private var pausedDownloadReason: String = ""

    /**
     * Banner Pause. Restore and the offline-sync job pause as
     * jobs (Resume continues where they stopped); a single
     * viewer/offline download stops and can be resumed from the
     * banner — TDLib keeps the partial file either way.
     */
    fun pauseActiveDownload() {
        when {
            restoreDownloading ||
                _restoreState.value?.isRunning == true -> pauseRestore()
            offlineSyncRunning -> {
                offlineSyncPauseRequested = true
                downloadPauseRequested = true
            }
            activeDownloadEntity != null -> {
                downloadPauseRequested = true
                // Instant visible answer in the viewer; the poll
                // loop confirms within half a second.
                updateActiveDownload {
                    it.copy(
                        phase = ActiveDownloadPhase.Paused,
                        speedBps = 0,
                        message = "Paused — tap Resume to continue.",
                    )
                }
            }
        }
    }

    fun resumeActiveDownload() {
        when {
            _restoreState.value?.phase == RestorePhase.Paused ||
                restorePauseRequested ->
                resumeRestore()
            offlineSyncRunning -> {
                offlineSyncPauseRequested = false
                downloadPauseRequested = false
            }
            else -> {
                val entity = pausedDownloadEntity ?: return
                val reason = pausedDownloadReason
                pausedDownloadEntity = null
                downloadPauseRequested = false
                downloadCancelRequested = false
                scope.launch {
                    runCatching {
                        downloadToLocal(entity, reason = reason)
                    }
                }
            }
        }
    }

    fun cancelActiveDownload() {
        when {
            restoreDownloading ||
                _restoreState.value?.isRunning == true -> cancelRestore()
            offlineSyncRunning -> {
                offlineSyncCancelRequested = true
                offlineSyncPauseRequested = false
                downloadCancelRequested = true
            }
            pausedDownloadEntity != null -> {
                pausedDownloadEntity = null
                downloadPauseRequested = false
                if (_downloadBanner.value?.reason ==
                    pausedDownloadReason
                ) {
                    _downloadBanner.value = null
                }
                updateActiveDownload {
                    it.copy(
                        phase = ActiveDownloadPhase.Cancelled,
                        speedBps = 0,
                        message = "Download cancelled. " +
                            "What already arrived stays on the phone.",
                    )
                }
            }
            activeDownloadEntity != null -> {
                downloadCancelRequested = true
                updateActiveDownload {
                    it.copy(
                        phase = ActiveDownloadPhase.Cancelled,
                        speedBps = 0,
                        message = "Cancelling…",
                    )
                }
            }
        }
    }

    /**
     * Channel create/delete queue status (throttle + flood-wait countdown),
     * shown in the UI so the user never has to guess or tap again.
     */
    private val _channelOpStatus = MutableStateFlow<String?>(null)
    val channelOpStatus: StateFlow<String?> = _channelOpStatus.asStateFlow()

    /**
     * A pending channel create/delete, stamped with the account that
     * asked for it. Ops must never execute against a different
     * account after a switch: they stay persisted for their own
     * slot and resume when that account is active again.
     */
    private data class ChannelOp(
        val delete: Boolean,
        val chatId: Long,
        val name: String,
        val slotId: String,
        val userId: String,
    )
    private val channelOpQueue = ArrayDeque<ChannelOp>()
    private var channelOpProcessing = false
    private var channelOpJob: Job? = null
    private var lastChannelOpAtMs = 0L

    // Current upload bookkeeping (single transfer at a time in Phase 0).
    private var uploadLocalFile: File? = null
    private var uploadMeta: FileMeta? = null
    private var uploadFileId: Int = 0
    private var sendingMessageId: Long = 0
    // UpdateMessageSendSucceeded can arrive before SendMessage returns
    // (so sendingMessageId is not set yet); stash it and match after.
    private var earlySentMessage: TdApi.Message? = null
    private var earlySentOldId: Long = 0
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
    // Last time a progress tick was pushed to the UI state. Progress
    // ticks are throttled to ~4/sec (TransferLogic.PROGRESS_UI_INTERVAL_MS)
    // so a queue of small files cannot recompose the transfer card
    // constantly; the watchdog's lastProgressAtMs above still updates
    // on every tick. Final/ready ticks always go through.
    private var lastProgressUiAtMs = 0L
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
    // Who owns the single transfer slot. Pause/cancel from Auto
    // Backup must never kill a manual upload (and vice versa).
    enum class TransferOwner { Manual, Backup }
    @Volatile private var currentTransferOwner: TransferOwner = TransferOwner.Manual
    fun isBackupTransferActive(): Boolean =
        currentTransferOwner == TransferOwner.Backup && isTransferBusy()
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
    /**
     * Manual upload queue (1.0.14): persisted in
     * ManualUploadQueueStore and processed by ManualUploadWorker,
     * so closing/killing the app during a flood wait loses
     * nothing. This set only tracks which slots a worker in THIS
     * process is processing right now.
     */
    private val manualQueueProcessingSlots = mutableSetOf<String>()
    private val manualQueueLock = Any()

    fun isManualQueueProcessing(slotId: String): Boolean =
        synchronized(manualQueueLock) { slotId in manualQueueProcessingSlots }

    /** True while the single transfer slot holds a manual upload. */
    fun isManualTransferActive(): Boolean =
        currentTransferOwner == TransferOwner.Manual && isTransferBusy()

    /** Guards check-and-set of the single transfer slot. */
    private val transferLock = Any()
    val dao get() = db.dao()

    val isStarted: Boolean get() = client != null

    fun start(
        creds: ApiCredentials,
        slotId: String = _activeSlot.value,
        displayName: String? = null,
    ) {
        if (client != null) {
            // A stuck client must never block recovery: start()
            // on the same slot is a retry request, not a no-op.
            if (_authStuck.value && slotId == _activeSlot.value) {
                retryConnection()
            }
            return
        }
        startInternal(creds, slotId, displayName, resetAutoRetry = true)
    }

    private fun startInternal(
        creds: ApiCredentials,
        slotId: String,
        displayName: String?,
        resetAutoRetry: Boolean,
    ): Boolean {
        _activeSlot.value = slotId
        if (secretStore.slotId != slotId) secretStore = SecretStore(context, slotId)
        val store = secretStore
        credentials = creds
        if (displayName != null) _switchTargetName.value = displayName
        if (resetAutoRetry) authAutoRetriesUsed = 0
        _authStuck.value = false
        _fatalError.value = null
        _authState.value = AuthState.Starting
        val generation = ++clientGeneration
        closedSignal = CompletableDeferred()
        closedSignalGeneration = generation
        return try {
            // Capture TDLib warnings/errors into diagnostics (redacted). Verbosity 2 = warnings.
            Client.setLogMessageHandler(2) { level, message ->
                Diagnostics.log("tdlib-log", "level=$level $message")
            }
            val created = TdClient.create()
            client = created
            readyHandled = false
            Diagnostics.log(
                "auth",
                "TDLib client created (gen=$generation slot=$slotId), " +
                    "waiting for parameters state",
            )
            updatesJob = scope.launch {
                created.updates.collect { update ->
                    // One bad update must never kill the collector:
                    // before 1.0.15 a non-TdException inside
                    // sendParameters silently ended all auth
                    // updates and the app hung on "Connecting…".
                    try {
                        onUpdate(update, generation, slotId, creds, store, created)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Diagnostics.log(
                            "auth",
                            "update handling failed " +
                                "(${update.javaClass.simpleName}): ${e.message}",
                        )
                        if (generation == clientGeneration &&
                            AuthWatchdogLogic.isConnecting(_authState.value)
                        ) {
                            _authStuck.value = true
                            _fatalError.value =
                                "Telegram setup hit a problem: " +
                                    "${e.message ?: e.javaClass.simpleName}. " +
                                    "Tap Retry."
                        }
                    }
                }
            }
            created.sendAsync(TdApi.SetLogVerbosityLevel(2))
            startAuthWatchdog(generation, slotId, creds, displayName)
            true
        } catch (e: UnsatisfiedLinkError) {
            Diagnostics.log("auth", "Native library libtdjni.so missing: ${e.message}")
            client = null
            _authStuck.value = true
            _fatalError.value =
                "Native TDLib library is missing in this APK. " +
                    "Use the APK built by GitHub Actions (it contains libtdjni.so)."
            false
        } catch (e: Throwable) {
            Diagnostics.log("auth", "Failed to create TDLib client: ${e.message}")
            client = null
            _authStuck.value = true
            _fatalError.value =
                "Could not start TDLib: ${e.message}. Tap Retry."
            false
        }
    }

    /**
     * Connecting gets a deadline (1.0.15): one automatic client
     * restart, then a visible error with a Retry button. The
     * state/elapsed/retry count go to diagnostics so a hang is
     * never again a mystery screenshot.
     */
    private fun startAuthWatchdog(
        generation: Int,
        slotId: String,
        creds: ApiCredentials,
        displayName: String?,
    ) {
        authWatchdogJob?.cancel()
        val startedAtMs = System.currentTimeMillis()
        authWatchdogJob = scope.launch {
            delay(AuthWatchdogLogic.TIMEOUT_MS)
            if (generation != clientGeneration) return@launch
            val state = _authState.value
            val elapsed = System.currentTimeMillis() - startedAtMs
            when (
                AuthWatchdogLogic.decide(elapsed, authAutoRetriesUsed, state)
            ) {
                AuthWatchdogLogic.Decision.Wait -> Unit
                AuthWatchdogLogic.Decision.AutoRetry -> {
                    authAutoRetriesUsed++
                    Diagnostics.log(
                        "auth",
                        "watchdog: still ${state.javaClass.simpleName} " +
                            "after ${elapsed}ms (gen=$generation " +
                            "slot=$slotId); auto-restarting client once",
                    )
                    restartClientInternal(generation, slotId, creds, displayName)
                }
                AuthWatchdogLogic.Decision.GiveUp -> {
                    Diagnostics.log(
                        "auth",
                        "watchdog: giving up, still " +
                            "${state.javaClass.simpleName} after " +
                            "${elapsed}ms (gen=$generation slot=$slotId " +
                            "autoRetries=$authAutoRetriesUsed); " +
                            "showing Retry",
                    )
                    _authStuck.value = true
                    _fatalError.value = AuthWatchdogLogic.stuckError(
                        _switchTargetName.value,
                    )
                }
            }
        }
    }

    /** Close + fresh client for the same slot, serialized. */
    private suspend fun restartClientInternal(
        generation: Int,
        slotId: String,
        creds: ApiCredentials,
        displayName: String?,
    ) {
        switchMutex.withLock {
            // Someone else (a switch, a manual retry) may have
            // already replaced this client while we waited.
            if (generation != clientGeneration) return
            if (slotId != _activeSlot.value) return
            if (_authState.value == AuthState.Ready) return
            closeClientInternal(clearTarget = false)
            startInternal(
                creds, slotId, displayName, resetAutoRetry = false,
            )
        }
    }

    /**
     * The Retry button (1.0.15): restarts the current slot's
     * client from any connecting/stuck state. No-op when Ready
     * or when no credentials are known yet.
     */
    fun retryConnection() {
        val creds = credentials ?: return
        val slotId = _activeSlot.value
        val name = _switchTargetName.value
        scope.launch {
            switchMutex.withLock {
                if (slotId != _activeSlot.value) return@withLock
                if (_authState.value == AuthState.Ready &&
                    !_authStuck.value
                ) {
                    return@withLock
                }
                Diagnostics.log(
                    "auth",
                    "manual Retry tapped (slot=$slotId " +
                        "state=${_authState.value.javaClass.simpleName})",
                )
                authAutoRetriesUsed = 0
                closeClientInternal(clearTarget = false)
                startInternal(
                    creds, slotId, name, resetAutoRetry = true,
                )
            }
        }
    }

    private fun requireClient(): TdClient =
        client ?: throw IllegalStateException("TDLib client not started")

    private suspend fun onUpdate(
        update: TdApi.Update,
        generation: Int,
        slotId: String,
        creds: ApiCredentials,
        store: SecretStore,
        source: TdClient,
    ) {
        // A closed/replaced client's late updates must never
        // touch the new account's state (1.0.15 generation
        // guard). Closed still releases whoever is waiting for
        // this client to die, even if it is already stale.
        if (generation != clientGeneration) {
            if (update is TdApi.UpdateAuthorizationState &&
                update.authorizationState is TdApi.AuthorizationStateClosed &&
                closedSignalGeneration == generation
            ) {
                // Only this client's own signal: a very late
                // Closed from an older client must not release
                // a later close-wait for the new client.
                closedSignal?.complete(Unit)
            }
            return
        }
        when (update) {
            is TdApi.UpdateAuthorizationState -> {
                val mapped = AuthStateMapper.map(update.authorizationState)
                Diagnostics.log("auth", "state -> ${mapped.javaClass.simpleName}")
                _authState.value = mapped
                when (mapped) {
                    AuthState.WaitTdlibParameters ->
                        sendParameters(generation, slotId, creds, store, source)
                    // Async: folder sync/scan must never block the update
                    // stream (upload progress updates queue behind it).
                    AuthState.Ready -> {
                        authWatchdogJob?.cancel()
                        _authStuck.value = false
                        scope.launch { onReady(generation) }
                    }
                    AuthState.Closed -> {
                        closedSignal?.complete(Unit)
                        onClosed(generation)
                    }
                    else -> {
                        // Any real progress ends the watchdog:
                        // waiting for a code/password is the
                        // user's move, not a hang.
                        if (!AuthWatchdogLogic.isConnecting(mapped)) {
                            authWatchdogJob?.cancel()
                            _authStuck.value = false
                        }
                    }
                }
            }
            is TdApi.UpdateConnectionState -> {
                val wasConnected = _connection.value == "Connected"
                _connection.value = when (update.state) {
                    is TdApi.ConnectionStateReady -> "Connected"
                    is TdApi.ConnectionStateConnecting -> "Connecting…"
                    is TdApi.ConnectionStateConnectingToProxy -> "Connecting to proxy…"
                    is TdApi.ConnectionStateUpdating -> "Updating…"
                    is TdApi.ConnectionStateWaitingForNetwork -> "Waiting for network"
                    else -> update.state.javaClass.simpleName
                }
                // Connection back: run any refresh that was
                // requested while Connecting/Updating/offline.
                // 0.5.3 only did this for a stale index, so with a
                // fresh-flagged index the app-open request that
                // arrived during "Updating…" was lost for good.
                // Pending/throttle logic inside decides.
                if (!wasConnected && _connection.value == "Connected") {
                    autoRefreshOnForeground(source = "connection")
                    // Offline-marked files really do retry when the
                    // connection returns (before 1.0.2 the banner
                    // promised this but sync only ran at login).
                    scope.launch { runCatching { syncOfflineFiles() } }
                }
            }
            is TdApi.UpdateFile -> onFileUpdate(update.file)
            is TdApi.UpdateMessageSendSucceeded -> {
                if (update.oldMessageId == sendingMessageId && sendingMessageId != 0L &&
                    _transfer.value.phase == TransferPhase.Sending
                ) {
                    handleSent(update.message)
                } else if (_transfer.value.phase == TransferPhase.Sending) {
                    // SendMessage has not returned yet, so we do not know
                    // the temporary id to match against. Stash it;
                    // sendUploadedMessage checks right after it returns.
                    // Dropping this update left uploads unindexed.
                    earlySentMessage = update.message
                    earlySentOldId = update.oldMessageId
                }
            }
            is TdApi.UpdateMessageSendFailed -> {
                if (update.oldMessageId == sendingMessageId && sendingMessageId != 0L) {
                    sendingMessageId = 0
                    val err = update.error
                    Diagnostics.log("upload", "send failed [${err.code}] ${err.message}")
                    val flood = TransferLogic.floodWaitSeconds(err.message)
                    // Retry into the folder this upload belongs to —
                    // never the Phase0 test channel.
                    val targetChatId = uploadChatId
                    val meta = uploadMeta
                    if (flood != null && targetChatId != 0L && meta != null) {
                        // No retry cap (1.0.14): wait it out, however
                        // many times Telegram asks, until it sends
                        // or the user pauses/cancels.
                        scheduleFloodRetry(flood, uploadGeneration) {
                            sendUploadedMessage(
                                targetChatId, uploadFileId, meta, uploadGeneration,
                            )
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

    private suspend fun sendParameters(
        generation: Int,
        slotId: String,
        creds: ApiCredentials,
        store: SecretStore,
        source: TdClient,
    ) {
        // Captured slot/credentials/store (1.0.15): reading the
        // mutable globals here let a fast second switch point
        // this client at the wrong account's directory.
        if (generation != clientGeneration) return
        // Per-account TDLib directory. The original account's Phase 0-2
        // directory ("tdlib") is renamed on first Phase 3 launch so the
        // existing session survives the update — no re-login.
        val dbDir = File(context.filesDir, Phase3Logic.accountDirName(slotId))
        val filesDir = File(context.filesDir, Phase3Logic.accountFilesDirName(slotId))
        try {
            if (slotId == AccountStore.MAIN_SLOT) {
                val legacyDb = File(context.filesDir, "tdlib")
                if (legacyDb.exists() && !dbDir.exists()) {
                    runCatching { legacyDb.renameTo(dbDir) }
                        .onFailure {
                            Diagnostics.log("auth", "tdlib dir migration failed: ${it.message}")
                        }
                }
                val legacyFiles = File(context.filesDir, "tdlib-files")
                if (legacyFiles.exists() && !filesDir.exists()) {
                    runCatching { legacyFiles.renameTo(filesDir) }
                }
            }
            dbDir.mkdirs()
            filesDir.mkdirs()
            source.send(
                TdApi.SetTdlibParameters(
                    false,
                    dbDir.absolutePath,
                    filesDir.absolutePath,
                    store.databaseEncryptionKey(),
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: TdException) {
            Diagnostics.log("auth", "SetTdlibParameters failed: ${e.message}")
            if (generation == clientGeneration) {
                _authStuck.value = true
                _fatalError.value =
                    "Telegram rejected the setup: ${e.message}. " +
                        "Check api_id/api_hash, then tap Retry or " +
                        "reset setup."
            }
        } catch (e: Throwable) {
            // Encryption key, directory, a dead client: before
            // 1.0.15 only TdException was caught, so anything
            // else killed the update collector and the app hung
            // on "Connecting…" with no error at all.
            Diagnostics.log(
                "auth",
                "SetTdlibParameters failed (${e.javaClass.simpleName}): " +
                    "${e.message}",
            )
            if (generation == clientGeneration) {
                _authStuck.value = true
                _fatalError.value =
                    "Telegram setup failed: " +
                        "${e.message ?: e.javaClass.simpleName}. Tap Retry."
            }
        }
    }

    private suspend fun onReady(generation: Int) {
        if (generation != clientGeneration) return
        if (readyHandled) return
        readyHandled = true
        _fatalError.value = null
        _authStuck.value = false
        try {
            val me = requireClient().send(TdApi.GetMe())
            if (generation != clientGeneration) return
            _me.value = MeInfo(
                displayName = listOfNotNull(me.firstName, me.lastName)
                    .filter { it.isNotBlank() }.joinToString(" "),
                isPremium = me.isPremium,
                userId = me.id,
                username = me.usernames?.activeUsernames
                    ?.firstOrNull().orEmpty(),
                phoneMasked = app.televault.core.Redactor
                    .maskPhone(me.phoneNumber ?: ""),
            )
            // Profile photo for the Home avatar; best-effort only,
            // the initial letter shows until/if it arrives.
            val photoFileId = me.profilePhoto?.small?.id ?: 0
            if (photoFileId != 0) {
                val myId = me.id
                scope.launch {
                    runCatching {
                        val file = downloadFileId(photoFileId)
                        val path = file?.local?.path
                        if (!path.isNullOrEmpty()) {
                            // Atomic: never put one account's photo
                            // on another account after a switch.
                            _me.update { cur ->
                                if (cur?.userId == myId) {
                                    cur.copy(profilePhotoPath = path)
                                } else {
                                    cur
                                }
                            }
                        }
                    }
                }
            }
            _switchTargetName.value = null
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
                // The login scan IS the auto refresh (0.5.7): same
                // visible indicator, same diagnostics, throttle
                // stamped only on success. The old separate scan
                // stamped the throttle even when it failed and
                // let the scheduler dismiss the queued foreground
                // request as "already satisfied" unseen.
                autoRefreshAndAwait(source = "login")
                // Trash retention + offline copies, once the index is fresh.
                runCatching { purgeExpiredTrash() }
                runCatching { syncOfflineFiles() }
            }
        } catch (e: Exception) {
            Diagnostics.log("auth", "post-login setup failed: ${e.message}")
            // Never leave the user staring at "Setting up your
            // folders…" with no reason.
            _fatalError.value =
                "Logged in, but folder setup failed: ${e.message} " +
                    "Check connection, then tap Refresh / rescan in Folders."
            readyHandled = false
        }
    }

    /**
     * Stops the channel-op processor and drops its in-memory queue.
     * Persisted ops survive (they resume for their own account);
     * only reset deletes persisted ops, and only its own slot's.
     */
    private fun cancelChannelOpProcessing() {
        channelOpJob?.cancel()
        channelOpJob = null
        synchronized(channelOpQueue) {
            channelOpQueue.clear()
            channelOpProcessing = false
        }
        _channelOpStatus.value = null
    }

    private fun onClosed(generation: Int) {
        if (generation != clientGeneration) return
        authWatchdogJob?.cancel()
        _authStuck.value = false
        // Client is dead after Closed; a fresh one is needed for the next login.
        updatesJob?.cancel()
        updatesJob = null
        client = null
        watchdogJob?.cancel()
        retryJob?.cancel()
        cancelAutoRefresh()
        cancelChannelOpProcessing()
        uploadGeneration++
        // The persisted manual queue is NOT cleared (1.0.14): it
        // resumes after the next login / worker wake-up.
        if (isTransferBusy()) {
            val queued = ManualUploadQueueStore
                .load(context, _activeSlot.value).size
            _transfer.value = TransferState(
                phase = TransferPhase.Failed,
                message = if (queued > 0) {
                    "Connection closed. $queued queued file(s) are " +
                        "kept and will upload after you log in again."
                } else {
                    "Connection closed. Log in again and retry."
                },
                retryableUpload = true,
                queueRemaining = queued,
            )
            failAwaited()
        }
        _me.value = null
        _testChat.value = null
        foldersLoaded = false
        foldersScanned = false
        _connection.value = "Not connected"
        Diagnostics.log("auth", "client closed; ready for a fresh login")
        val restart = pendingLoginRestart
        pendingLoginRestart = null
        restart?.invoke()
    }

    // ---- Login actions (called from UI) ----

    fun submitPhoneNumber(phone: String) {
        _fatalError.value = null
        val cleaned = phone.trim().replace(" ", "").replace("-", "")
        if (cleaned.count { it.isDigit() } < 7) {
            _fatalError.value =
                "Enter the full phone number in international format, " +
                    "e.g. +8801XXXXXXXXX."
            return
        }
        scope.launch {
            try {
                Diagnostics.log("auth", "submitting phone ${Redactor.maskPhone(phone)}")
                requireClient().send(
                    TdApi.SetAuthenticationPhoneNumber(
                        cleaned,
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
                _fatalError.value = AuthCodeLogic.friendlyError(e.message, null)
            }
        }
    }

    fun submitCode(code: String) {
        _fatalError.value = null
        if (code.isBlank()) {
            _fatalError.value = "Enter the code Telegram sent first."
            return
        }
        scope.launch {
            try {
                requireClient().send(TdApi.CheckAuthenticationCode(code.trim()))
                Diagnostics.log("auth", "code accepted")
            } catch (e: TdException) {
                Diagnostics.log("auth", "code check failed: ${e.message}")
                _fatalError.value = friendlyAuthError(e)
            } catch (e: Exception) {
                Diagnostics.log("auth", "code check failed: ${e.message}")
                _fatalError.value = AuthCodeLogic.friendlyError(e.message, null)
            }
        }
    }

    fun resendCode() {
        // Never ask Telegram for something it already told us it
        // will refuse: no next type means no resend exists, and
        // before the timeout it answers "[400] Authentication code
        // can't be resend" (the 1.0.2 screenshot on a friend's
        // phone). The UI hides/disables the button the same way;
        // this guard keeps the promise even if a tap slips through.
        val state = _authState.value as? AuthState.WaitCode
        if (state != null && state.nextCodeKind == null) {
            _fatalError.value =
                "Telegram did not offer another way to send the code. " +
                    AuthCodeLogic.destinationText(state.codeKind, state.phoneMasked) +
                    " If that number is wrong, use a different number below."
            return
        }
        if (state != null) {
            val remaining = AuthCodeLogic.remainingSeconds(
                state.resendAvailableAtMs, System.currentTimeMillis(),
            )
            if (remaining > 0) {
                _fatalError.value =
                    "Telegram won't send a new code yet — resend unlocks in " +
                        "${AuthCodeLogic.formatCountdown(remaining)}. " +
                        AuthCodeLogic.destinationText(state.codeKind, state.phoneMasked)
                return
            }
        }
        _fatalError.value = null
        scope.launch {
            try {
                requireClient().send(TdApi.ResendAuthenticationCode(null))
                Diagnostics.log("auth", "code resend requested")
                // A fresh code is on its way; an earlier Problem
                // (wrong/expired code) no longer applies.
                _fatalError.value = null
                // Success arrives as a fresh WaitCode state with the
                // new delivery method and countdown.
            } catch (e: TdException) {
                Diagnostics.log("auth", "resend failed: ${e.message}")
                _fatalError.value = friendlyAuthError(e)
            } catch (e: Exception) {
                Diagnostics.log("auth", "resend failed: ${e.message}")
                _fatalError.value = AuthCodeLogic.friendlyError(e.message, null)
            }
        }
    }

    /**
     * Abandon this login attempt (wrong number, code never arrives)
     * and go back to the phone-number step WITHOUT wiping the saved
     * api_id/api_hash. LogOut destroys the half-finished TDLib
     * session; onClosed then runs [onRestart] to start a fresh
     * client. If LogOut itself fails, Close is the fallback — the
     * restart still happens, though TDLib may then resume the same
     * code step instead of the number step.
     */
    fun restartLogin(onRestart: () -> Unit) {
        _fatalError.value = null
        pendingLoginRestart = onRestart
        scope.launch {
            try {
                Diagnostics.log("auth", "restarting login (different number)")
                requireClient().send(TdApi.LogOut())
            } catch (e: Exception) {
                Diagnostics.log("auth", "logout for restart failed: ${e.message}; closing")
                runCatching { requireClient().send(TdApi.Close()) }
                    .onFailure {
                        // No client to close: run the restart now so
                        // the user is never stranded on this screen.
                        val restart = pendingLoginRestart
                        pendingLoginRestart = null
                        restart?.invoke()
                    }
            }
        }
    }

    fun submitPassword(password: String) {
        _fatalError.value = null
        if (password.isEmpty()) {
            _fatalError.value = "Enter your two-step verification password first."
            return
        }
        scope.launch {
            try {
                requireClient().send(TdApi.CheckAuthenticationPassword(password))
                Diagnostics.log("auth", "2FA password accepted")
            } catch (e: TdException) {
                Diagnostics.log("auth", "password check failed: ${e.message}")
                _fatalError.value = friendlyAuthError(e)
            } catch (e: Exception) {
                Diagnostics.log("auth", "password check failed: ${e.message}")
                _fatalError.value = AuthCodeLogic.friendlyError(e.message, null)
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
        // Capture EVERYTHING account-scoped synchronously, before the
        // client closes: onClosed() nulls _me, so reading
        // accountStamp() afterwards yields the placeholder and the
        // account's rows were never deleted. The backup settings
        // touched must be the active slot's, not the backup
        // target's (they differ when resetting a non-target account).
        val slotId = _activeSlot.value
        val accountId = accountStamp()
        val storeToClear = secretStore
        // Synchronous: a queued auto refresh must not survive into
        // the wipe and re-queue against the next login.
        cancelAutoRefresh()
        _switching.value = false
        scope.launch {
            // Stop every piece of old-session work first: a flood
            // retry or pending channel op must never execute against
            // the next account/session.
            watchdogJob?.cancel()
            retryJob?.cancel()
            cancelAutoRefresh()
            cancelChannelOpProcessing()
            uploadGeneration++
            // Only this slot's manual queue goes; other accounts
            // keep theirs (1.0.14 persisted queue).
            runCatching {
                ManualUploadQueueStore.clearSlot(context, slotId)
                    .forEach { File(it.filePath).delete() }
                ManualUploadScheduler.cancelWake(context, slotId)
                BackupNotifications.clearManualUpload(context)
            }
            // Only this slot's persisted channel ops go; other
            // accounts keep theirs.
            runCatching { clearPersistedChannelOpsForSlot(slotId) }
            // Only THIS slot's backup stops; other accounts keep
            // their config, schedule and queued runs.
            runCatching {
                val store = app.televault.data.BackupSettingsStore
                    .get(context, slotId)
                store.update { it.copy(enabled = false, paused = false) }
                app.televault.backup.BackupScheduler
                    .cancelAll(context, slotId)
            }
            val c = client
            if (c != null) {
                val signal = closedSignal
                // The Close send itself gets a deadline too
                // (1.0.15): a hung send must not hang the reset.
                withTimeoutOrNull(3_000) {
                    runCatching { c.send(TdApi.Close()) }
                }
                // Wait briefly for Closed so files are released before deleting.
                withTimeoutOrNull(5_000) { signal?.await() }
                clientGeneration++
                authWatchdogJob?.cancel()
                _authStuck.value = false
                _switchTargetName.value = null
                // Even if Closed never arrived, drop the dead client:
                // start() refuses to create a new one while this is set,
                // which left the app stuck on "Starting" forever.
                updatesJob?.cancel()
                updatesJob = null
                client = null
            }
            // Only the captured slot is wiped; other accounts keep
            // their sessions, credentials and local rows.
            withContext(Dispatchers.IO) {
                File(context.filesDir, Phase3Logic.accountDirName(slotId))
                    .deleteRecursively()
                File(context.filesDir, Phase3Logic.accountFilesDirName(slotId))
                    .deleteRecursively()
                if (slotId == AccountStore.MAIN_SLOT) {
                    File(context.filesDir, "tdlib").deleteRecursively()
                    File(context.filesDir, "tdlib-files").deleteRecursively()
                }
                File(context.cacheDir, "uploads").deleteRecursively()
                File(context.cacheDir, "backup").deleteRecursively()
            }
            runCatching {
                // Placeholder rows are pre-login rows of this slot's
                // setup; they go too. Vault rows included: a reset
                // must not leave wrapped keys behind.
                for (id in setOf(accountId, AccountLogic.PLACEHOLDER)) {
                    dao.deleteFilesForAccount(id)
                    dao.deleteFoldersForAccount(id)
                    dao.deleteFilePartsForAccount(id)
                    dao.deleteBackupItemsForAccount(id)
                    dao.deleteBackupFoldersForAccount(id)
                    dao.deleteBackupPartsForAccount(id)
                    dao.deleteVaultsForAccount(id)
                    dao.deleteVaultItemsForAccount(id)
                    dao.deleteVaultPartsForAccount(id)
                }
                dao.deleteAccount(slotId)
            }
            foldersLoaded = false
            foldersScanned = false
            // Scan boundaries belong to the wiped account's index.
            runCatching {
                val editor = scanStatePrefs.edit()
                scanStatePrefs.all.keys
                    .filter { it.startsWith("$accountId:") }
                    .forEach { editor.remove(it) }
                editor.apply()
            }
            storeToClear.clearAll()
            _me.value = null
            credentials = null
            _authState.value = AuthState.Starting
            _lastUpload.value = null
            _transfer.value = TransferState()
            Diagnostics.log("auth", "setup reset complete")
            onDone()
        }
    }

    private fun friendlyAuthError(e: TdException): String =
        AuthCodeLogic.friendlyError(e.message, e.floodWaitSeconds)
    /** Stamp for new Room rows: current account id or placeholder. */
    fun accountStamp(): String = AccountLogic.stamp(_me.value?.userId ?: 0)

    /**
     * Phase 3 multi-account: rows are separated by accountId, so a
     * different account logging in no longer clears anything. We adopt
     * placeholder rows (stamped before the user id was known), record
     * the account in the accounts table, and — if this slot previously
     * held a *different* user (logout + login as someone else in the
     * same slot) — drop the slot's stored registry/test ids, which
     * belong to the old user. Telegram files are never touched.
     */
    private suspend fun handleAccountScope(userId: Long) {
        val current = userId.toString()
        val slotId = _activeSlot.value
        runCatching {
            val known = dao.accounts().firstOrNull { it.slotId == slotId }
            if (known != null && known.userId.isNotBlank() && known.userId != current) {
                Diagnostics.log(
                    "auth",
                    "slot $slotId changed user; clearing its registry/test ids",
                )
                secretStore.clearAccountScopedIds()
                foldersLoaded = false
                foldersScanned = false
            }
            dao.adoptPlaceholderFolders(current)
            dao.adoptPlaceholderFiles(current)
            dao.adoptPlaceholderFileParts(current)
            dao.adoptPlaceholderBackupItems(current)
            dao.adoptPlaceholderBackupFolders(current)
            dao.adoptPlaceholderBackupParts(current)
            dao.upsertAccount(
                AccountEntity(
                    slotId = slotId,
                    userId = current,
                    displayName = _me.value?.displayName ?: known?.displayName ?: "",
                    addedAtMs = known?.addedAtMs?.takeIf { it > 0 }
                        ?: System.currentTimeMillis(),
                    // Legacy column; backup is per-account since 1.0.11.
                    backupTarget = false,
                ),
            )
            val duplicateOf = dao.accounts().firstOrNull {
                it.slotId != slotId && it.userId == current
            }
            _duplicateAccountWarning.value = if (duplicateOf != null) {
                Diagnostics.log(
                    "auth",
                    "duplicate account: slot $slotId is the same " +
                        "Telegram account as ${duplicateOf.slotId}",
                )
                "This Telegram account is already added in TeleVault" +
                    (duplicateOf.displayName.takeIf { it.isNotBlank() }
                        ?.let { " as $it" } ?: "") +
                    ". Remove the duplicate in Settings > Accounts; " +
                    "Auto Backup will not run for a duplicate account."
            } else {
                null
            }
        }.onFailure {
            Diagnostics.log("auth", "account scope setup failed: ${it.message}")
        }
        AccountScope.setCurrentAccountId(context, current)
        AccountStore.ensureSlotKnown(context, slotId)
    }

    /**
     * Switches the running client to another account slot: closes the
     * current TDLib client (session stays on disk in its own directory),
     * then starts a fresh client with the slot's credentials/directory.
     * Returns false when a transfer/backup owns the client right now.
     */
    suspend fun switchAccount(
        slotId: String,
        creds: ApiCredentials,
        displayName: String = "",
    ): Boolean = switchMutex.withLock {
        // Serialized (1.0.15): a double-tap or a second switch
        // mid-flight queues here instead of racing the first
        // client's close/start on mutable globals.
        if (slotId == _activeSlot.value && client != null &&
            !_authStuck.value
        ) {
            return@withLock true
        }
        if (isTransferBusy() || isBackupTransferActive()) {
            _fatalError.value =
                "Wait for the current upload/backup to finish, then switch account."
            return@withLock false
        }
        _switching.value = true
        _switchTargetName.value =
            displayName.takeIf { it.isNotBlank() }
        try {
            closeClientInternal(clearTarget = false)
            AccountStore.setActiveSlot(context, slotId)
            _activeSlot.value = slotId
            secretStore = SecretStore(context, slotId)
            _authState.value = AuthState.Starting
            // Honest result: true only if a client really
            // started. Ready is announced separately, when it
            // actually happens — never here.
            startInternal(
                creds, slotId, _switchTargetName.value,
                resetAutoRetry = true,
            )
        } finally {
            _switching.value = false
        }
    }

    /** Closes the TDLib client without logging out (session persists). */
    suspend fun closeClient() {
        switchMutex.withLock { closeClientInternal(clearTarget = true) }
    }

    private suspend fun closeClientInternal(clearTarget: Boolean) {
        watchdogJob?.cancel()
        retryJob?.cancel()
        authWatchdogJob?.cancel()
        cancelAutoRefresh()
        cancelChannelOpProcessing()
        uploadGeneration++
        // Persisted manual queue survives a client close (1.0.14).
        val c = client
        if (c != null) {
            val signal = closedSignal
            // Invalidate the old client first: its late updates
            // (except Closed, which releases the wait below)
            // can no longer touch state.
            clientGeneration++
            // The Close send gets its own deadline (1.0.15):
            // before, a hung send hung the whole switch.
            withTimeoutOrNull(3_000) {
                runCatching { c.send(TdApi.Close()) }
            }
            withTimeoutOrNull(5_000) { signal?.await() }
            updatesJob?.cancel()
            updatesJob = null
            client = null
        }
        _me.value = null
        _testChat.value = null
        foldersLoaded = false
        foldersScanned = false
        _connection.value = "Not connected"
        _authStuck.value = false
        if (clearTarget) _switchTargetName.value = null
        readyHandled = false
    }

    /**
     * Closes a session a background backup started for another
     * account and points the in-memory slot back at the account
     * the UI last used, so opening the app never lands on the
     * backup account by surprise. Sessions on disk are untouched.
     */
    suspend fun closeBackupSession(restoreSlot: String) {
        switchMutex.withLock {
            closeClientInternal(clearTarget = true)
            _activeSlot.value = restoreSlot
            secretStore = SecretStore(context, restoreSlot)
            _duplicateAccountWarning.value = null
            _authState.value = AuthState.Starting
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
        owner: TransferOwner = TransferOwner.Manual,
    ): Boolean {
        // Check-and-set under one lock: two callers racing for the
        // single transfer slot must not both pass the busy check.
        val generation = synchronized(transferLock) {
            if (isTransferBusy()) {
                // One transfer at a time (manual queue vs Auto
                // Backup): never hijack the running upload's state.
                // onDone is NOT invoked for a busy rejection: the
                // caller distinguishes Busy from Failed by the
                // false return (invoking it marked backup items
                // failed instead of busy).
                Diagnostics.log(
                    "upload", "startUpload rejected: another transfer is active",
                )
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
            if (meta.sizeBytes <= 0) {
                _transfer.value = TransferState(
                    phase = TransferPhase.Failed,
                    fileName = meta.name,
                    message = "Empty (0-byte) files cannot be uploaded.",
                )
                onDone?.invoke(false)
                return false
            }
            uploadChatId = targetChatId
            currentTransferOwner = owner
            currentOnDone = onDone
            currentCaptionOverride = captionOverride
            currentIndexOnSent = indexOnSent
            currentAwaited = awaited
            currentThumbnailFile = thumbnailFile
            currentDurationSeconds = durationSeconds
            uploadLocalFile = localFile
            uploadMeta = meta
            // No stale ids from the previous transfer: pause/cancel
            // before PreliminaryUploadFile returns must not cancel
            // the previous file.
            uploadFileId = 0
            sendingMessageId = 0
            earlySentMessage = null
            earlySentOldId = 0
            uploadGeneration++
            sendTriggered = false
            // floodAttempts is NOT reset per file (1.0.14): the
            // backoff margin keeps growing across a queue while
            // Telegram keeps limiting, and resets on a success.
            lastProgressBytes = -1
            lastProgressAtMs = System.currentTimeMillis()
            lastProgressUiAtMs = 0L
            watchdogJob?.cancel()
            retryJob?.cancel()
            speedMeter.reset()
            _transfer.value = TransferState(
                phase = TransferPhase.Uploading,
                fileName = meta.name,
                totalBytes = meta.sizeBytes,
                message = "Uploading…",
                queueRemaining = queueRemainingBehindCurrent(),
            )
            uploadGeneration
        }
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
        owner: TransferOwner = TransferOwner.Manual,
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
                owner = owner,
            )
            if (!accepted && cont.isActive) {
                // Busy rejection leaves the running transfer's state
                // untouched; a validation failure set Failed above.
                cont.resume(
                    if (_transfer.value.phase == TransferPhase.Failed &&
                        !isTransferBusy()
                    ) {
                        UploadOutcome.Failed
                    } else {
                        UploadOutcome.Busy
                    },
                )
            }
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
        owner: TransferOwner = TransferOwner.Manual,
    ): UploadOutcome {
        val waitDeadline = System.currentTimeMillis() + BUSY_WAIT_TIMEOUT_MS
        while (isTransferBusy()) {
            if (System.currentTimeMillis() > waitDeadline) return UploadOutcome.Busy
            delay(2_000)
        }
        return suspendCancellableCoroutine { cont ->
            // Recheck busy atomically with claiming the slot: the
            // wait loop above races other callers, and claiming
            // without rechecking hijacked their transfer (and the
            // retry then hung waiting for a callback that belonged
            // to someone else).
            val generation = synchronized(transferLock) {
                if (isTransferBusy()) {
                    if (cont.isActive) cont.resume(UploadOutcome.Busy)
                    return@suspendCancellableCoroutine
                }
                currentTransferOwner = owner
                uploadChatId = chatId
                uploadLocalFile = null
                uploadMeta = meta
                uploadFileId = tdFileId
                sendingMessageId = 0
                earlySentMessage = null
                earlySentOldId = 0
                currentCaptionOverride = captionOverride
                currentIndexOnSent = indexOnSent
                currentThumbnailFile = thumbnailFile
                currentDurationSeconds = meta.durationSeconds
                currentAwaited = true
                uploadGeneration++
                sendTriggered = true
                currentOnDone = { success ->
                    if (cont.isActive) {
                        cont.resume(
                            if (success) UploadOutcome.Success
                            else UploadOutcome.Failed,
                        )
                    }
                }
                _transfer.value = TransferState(
                    phase = TransferPhase.Sending,
                    fileName = meta.name,
                    totalBytes = meta.sizeBytes,
                    doneBytes = meta.sizeBytes,
                    message = "Already on Telegram; adding to this folder…",
                    queueRemaining = queueRemainingBehindCurrent(),
                )
                uploadGeneration
            }
            cont.invokeOnCancellation {
                // Caller gone (worker stopped): free the slot instead
                // of leaving a Sending transfer nobody awaits.
                if (generation == uploadGeneration) {
                    uploadGeneration++
                    watchdogJob?.cancel()
                    retryJob?.cancel()
                    currentOnDone = null
                    currentAwaited = false
                    sendingMessageId = 0
                    _transfer.value = TransferState(
                        phase = TransferPhase.Cancelled,
                        fileName = meta.name,
                        message = "Cancelled.",
                    )
                }
            }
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
        owner: TransferOwner = TransferOwner.Manual,
    ): UploadOutcome {
        val plan = SplitLogic.plan(meta.sizeBytes, splitThresholdBytes)
        Diagnostics.log(
            "upload",
            "split upload '${meta.name}': ${plan.size} part(s), " +
                "${alreadyDoneParts.size} already done",
        )
        var sentParts = 0
        for (part in plan) {
            if (part.index in alreadyDoneParts) continue
            if (shouldStop()) return UploadOutcome.Cancelled
            if (sentParts > 0) {
                // Pacing between part sends (1.0.14): sequential
                // parts are still sequential messages to Telegram.
                var pacingLeft = TransferLogic.UPLOAD_PACING_MS
                while (pacingLeft > 0) {
                    if (shouldStop()) return UploadOutcome.Cancelled
                    val tick = minOf(250L, pacingLeft)
                    delay(tick)
                    pacingLeft -= tick
                }
            }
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
                owner = owner,
            )) {
                UploadOutcome.Success -> {
                    sentParts++
                    val messageId = _lastUpload.value
                        ?.takeIf { it.meta.sha256 == partSha }?.messageId ?: 0
                    onPartDone(part, messageId, partSha)
                    partFile.delete()
                }
                else -> return outcome // part file kept for resume
            }
        }
        // Index the completed group as one gallery item, and verify:
        // reporting success for a group the index cannot see whole is
        // how split files "disappear".
        runCatching {
            scanFolder(chatId, GalleryLogic.FolderScanMode.FULL)
        }.onFailure { Diagnostics.log("upload", "post-split scan failed: ${it.message}") }
        val indexedParts = runCatching {
            dao.fileParts(accountStamp(), chatId, meta.sha256)
                .filter { it.totalParts == plan.size }
                .map { it.partIndex }.toSet()
        }.getOrDefault(emptySet())
        return if (SplitLogic.isExactPartSet(indexedParts, plan.size)) {
            UploadOutcome.Success
        } else {
            Diagnostics.log(
                "upload",
                "split group '${meta.name}' indexed ${indexedParts.size}/${plan.size} parts",
            )
            UploadOutcome.Failed
        }
    }

    /** Streams one byte-range of [source] into [dest], hashing as it goes. */
    fun createPartFileFrom(
        source: File,
        plan: SplitLogic.PartPlan,
        dest: File,
    ): Pair<File, String>? {
        // Never reuse a cached part file on size alone: same-size
        // stale/corrupt bytes would upload under a caption hash
        // computed from the cache itself. Recreate from the source
        // (hashing as we go) so the part always matches the original.
        if (dest.exists()) dest.delete()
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
                // Bounded: a hung media retriever must never block
                // the upload itself (thumbnail is best-effort).
                val generated = withTimeoutOrNull(20_000) {
                    withContext(Dispatchers.IO) {
                        Thumbnails.generate(
                            context, file, meta.sha256, meta.mimeType, meta.name,
                        )
                    }
                }
                if (generation != uploadGeneration) return
                if (generated != null) currentThumbnailFile = generated.file
                if (currentDurationSeconds <= 0 &&
                    meta.mimeType.startsWith("video/")
                ) {
                    val seconds = withTimeoutOrNull(10_000) {
                        withContext(Dispatchers.IO) {
                            Thumbnails.durationSeconds(file)
                        }
                    } ?: 0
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
        } catch (e: Exception) {
            if (generation != uploadGeneration) return
            if (e is kotlinx.coroutines.CancellationException) throw e
            Diagnostics.log("upload", "preliminary upload failed: ${e.message}")
            val tdError = e as? TdException
            if (tdError == null) {
                _transfer.update {
                    it.copy(
                        phase = TransferPhase.Failed, speedBps = 0,
                        message = "Upload failed: ${e.message}",
                        retryableUpload = true,
                    )
                }
                failAwaited()
                return
            }
            val e2 = tdError
            val flood = e2.floodWaitSeconds
            if (flood != null) {
                scheduleFloodRetry(flood, generation) { preliminaryUpload(chatId, generation) }
            } else {
                _transfer.update {
                    it.copy(phase = TransferPhase.Failed, speedBps = 0,
                        message = "Upload failed: ${e2.message}", retryableUpload = true)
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
            var consecutiveFailures = 0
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
                    .getOrNull()
                if (file == null) {
                    // Client dead / logged out: do not loop forever
                    // holding the transfer slot busy.
                    consecutiveFailures++
                    if (consecutiveFailures >= 10) {
                        _transfer.update {
                            it.copy(
                                phase = TransferPhase.Failed,
                                speedBps = 0,
                                message = "Upload interrupted (connection lost). " +
                                    "Tap Retry upload after reconnecting.",
                                retryableUpload = true,
                            )
                        }
                        failAwaited()
                        break
                    }
                    continue
                }
                consecutiveFailures = 0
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
        // Throttle UI ticks to ~4/sec; the ready (100%) tick always
        // goes through so the card reaches the true end state. The
        // watchdog timestamps above already updated for this tick.
        if (TransferLogic.shouldEmitProgressUi(now, lastProgressUiAtMs, force = ready)) {
            lastProgressUiAtMs = now
            _transfer.update {
                it.copy(
                    doneBytes = done,
                    speedBps = if (ready) 0 else speed,
                    message = if (ready) "Upload complete, sending message…" else it.message,
                )
            }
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

    /** Files queued behind the current manual file (processor-maintained). */
    @Volatile private var manualQueueRemainingBehind: Int = 0

    /** Queue depth behind the current transfer, for honest status lines. */
    private fun queueRemainingBehindCurrent(): Int =
        when (currentTransferOwner) {
            TransferOwner.Backup -> {
                val progress = BackupProgress.state.value
                (progress.totalToDo - progress.finishedThisRun - 1)
                    .coerceAtLeast(0)
            }
            TransferOwner.Manual ->
                if (isManualQueueProcessing(_activeSlot.value)) {
                    manualQueueRemainingBehind.coerceAtLeast(0)
                } else {
                    ManualUploadQueueStore
                        .load(context, _activeSlot.value).size
                }
        }

    /** Clock time a flood wait ends, e.g. "3:45 PM" / "Fri 3:45 PM". */
    private fun floodClock(resumeAtMs: Long): String {
        val pattern = if (resumeAtMs - System.currentTimeMillis() >
            12 * 60 * 60_000L
        ) {
            "EEE h:mm a"
        } else {
            "h:mm a"
        }
        return java.text.SimpleDateFormat(pattern, java.util.Locale.US)
            .format(java.util.Date(resumeAtMs))
    }

    /**
     * True when closing the app during a flood wait is safe: Auto
     * Backup's queue is in Room and the manual queue is persisted,
     * and both get a WorkManager wake-up at the resume time. A
     * one-off upload (e.g. a Vault blob) has no persisted queue,
     * so its status honestly says to keep the app open.
     */
    private fun floodCanCloseApp(): Boolean =
        when (currentTransferOwner) {
            TransferOwner.Backup -> true
            TransferOwner.Manual -> ManualUploadQueueStore
                .load(context, _activeSlot.value).isNotEmpty()
        }

    /**
     * Schedules the WorkManager wake-up that finishes this job if
     * the app is closed/killed during the flood wait, under the
     * job's own conditions (backup network/charging; manual =
     * connected network). Cancelled when the job completes
     * in-process, so it never fires a second unscheduled pass.
     */
    private fun scheduleFloodWake(resumeAtMs: Long) {
        val delayMs = TransferLogic.floodWakeDelayMs(
            resumeAtMs, System.currentTimeMillis(),
        )
        runCatching {
            when (currentTransferOwner) {
                TransferOwner.Backup -> {
                    val progress = BackupProgress.state.value
                    val slotId = progress.slotId.ifBlank { _activeSlot.value }
                    BackupProgress.update {
                        it.copy(floodResumeAtMs = resumeAtMs)
                    }
                    BackupScheduler.scheduleFloodWake(
                        context, slotId, delayMs, progress.manual,
                    )
                }
                TransferOwner.Manual -> {
                    val slotId = _activeSlot.value
                    ManualUploadQueueStore.setFloodResumeAtMs(
                        context, slotId, resumeAtMs,
                    )
                    if (ManualUploadQueueStore
                            .load(context, slotId).isNotEmpty()
                    ) {
                        ManualUploadScheduler.scheduleWake(
                            context, slotId, delayMs,
                        )
                    }
                }
            }
        }.onFailure {
            Diagnostics.log("upload", "flood wake schedule failed: ${it.message}")
        }
    }

    /** Flood resolved/completed in-process: drop the wake-up. */
    private fun clearFloodWake() {
        runCatching {
            when (currentTransferOwner) {
                TransferOwner.Backup -> {
                    val slotId = BackupProgress.state.value.slotId
                        .ifBlank { _activeSlot.value }
                    BackupProgress.update { it.copy(floodResumeAtMs = 0) }
                    BackupScheduler.cancelFloodWake(context, slotId)
                }
                TransferOwner.Manual -> {
                    val slotId = _activeSlot.value
                    ManualUploadQueueStore.setFloodResumeAtMs(
                        context, slotId, 0L,
                    )
                    if (ManualUploadQueueStore
                            .load(context, slotId).isEmpty()
                    ) {
                        ManualUploadScheduler.cancelWake(context, slotId)
                    }
                }
            }
        }
    }

    /**
     * Waits out a Telegram flood limit and retries [action] by
     * itself (1.0.14): full Telegram wait plus growing backoff,
     * NO retry cap, a visible countdown with the resume clock
     * time on screen/notification, the queue behind it untouched,
     * and a WorkManager wake-up so closing/killing the app during
     * the wait still finishes the job. Pause/Cancel interrupt the
     * wait immediately (generation bump + retryJob cancel); the
     * wake-up then finds the paused/cancelled state and does
     * nothing. The user never has to tap Retry for a flood wait.
     */
    private fun scheduleFloodRetry(
        floodWaitSeconds: Int,
        generation: Int,
        action: suspend () -> Unit,
    ) {
        floodAttempts++
        val attempt = floodAttempts
        val waitSeconds = TransferLogic.retryDelaySeconds(
            floodWaitSeconds, attempt,
        )
        val resumeAtMs = TransferLogic.floodResumeAtMs(
            System.currentTimeMillis(), waitSeconds,
        )
        val queueRemaining = queueRemainingBehindCurrent()
        val canCloseApp = floodCanCloseApp()
        Diagnostics.log(
            "upload",
            "flood wait ${floodWaitSeconds}s; attempt $attempt " +
                "(no cap) resumes in ${waitSeconds}s at " +
                "${floodClock(resumeAtMs)}, queueRemaining=" +
                "$queueRemaining, owner=$currentTransferOwner",
        )
        scheduleFloodWake(resumeAtMs)
        watchdogJob?.cancel()
        retryJob?.cancel()
        retryJob = scope.launch {
            while (true) {
                if (generation != uploadGeneration) return@launch
                val remaining = TransferLogic.floodRemainingSeconds(
                    resumeAtMs, System.currentTimeMillis(),
                )
                if (remaining <= 0) break
                _transfer.update {
                    it.copy(
                        phase = TransferPhase.RateLimited,
                        speedBps = 0,
                        queueRemaining = queueRemainingBehindCurrent(),
                        floodResumeAtMs = resumeAtMs,
                        message = TransferLogic.floodUploadMessage(
                            remainingSeconds = remaining,
                            resumeClock = floodClock(resumeAtMs),
                            queueRemaining = queueRemainingBehindCurrent(),
                            canCloseApp = canCloseApp,
                        ),
                    )
                }
                delay(1_000)
            }
            if (generation != uploadGeneration) return@launch
            _transfer.update {
                it.copy(
                    phase = TransferPhase.Uploading,
                    floodResumeAtMs = 0,
                    message = "Continuing automatically…",
                )
            }
            action()
        }
    }

    fun pauseUpload() {
        // Only an in-flight upload can pause. Preparing (pacing /
        // queued between files) pauses through the job's own flag
        // (pauseManualUploads / BackupProgress.pauseRequested), so
        // Resume never re-uploads the previous file. A fileId of 0
        // (PreliminaryUploadFile not back yet) still pauses: the
        // generation bump stops the pending upload from
        // proceeding, instead of the pause being silently ignored.
        // RateLimited pauses too (1.0.14): the countdown stops and
        // the persisted queue + Pause choice survive a kill.
        if (_transfer.value.phase != TransferPhase.Uploading &&
            _transfer.value.phase != TransferPhase.RateLimited
        ) return
        val fileId = uploadFileId
        uploadGeneration++
        watchdogJob?.cancel()
        retryJob?.cancel()
        // State first: a late UpdateFile must not trigger a send after pausing.
        _transfer.update {
            it.copy(
                phase = TransferPhase.Paused,
                speedBps = 0,
                floodResumeAtMs = 0,
                message = "Paused. Resume continues from where it stopped; " +
                    "queued files stay queued.",
            )
        }
        if (fileId != 0) {
            scope.launch {
                runCatching {
                    requireClient().send(TdApi.CancelPreliminaryUploadFile(fileId))
                }
                Diagnostics.log("upload", "paused fileId=$fileId")
            }
        }
    }

    /**
     * Pauses the persisted manual queue for [slotId] (transfer
     * card / notification). Works during a flood wait and during
     * pacing between files; the choice is persisted, so a kill
     * or flood wake-up never resumes a queue the user paused.
     */
    fun pauseManualUploads(slotId: String = _activeSlot.value) {
        val queue = ManualUploadQueueStore.load(context, slotId)
        // Only a real queue gets the persisted Pause choice: a
        // one-off transfer (Vault blob) must not leave the next
        // manual queue paused before it starts.
        if (queue.isNotEmpty()) {
            ManualUploadQueueStore.setPaused(context, slotId, true)
        }
        if (slotId == _activeSlot.value &&
            currentTransferOwner == TransferOwner.Manual &&
            (_transfer.value.phase == TransferPhase.Uploading ||
                _transfer.value.phase == TransferPhase.RateLimited)
        ) {
            pauseUpload()
        } else if (slotId == _activeSlot.value && queue.isNotEmpty() &&
            !isBackupTransferActive()
        ) {
            _transfer.update {
                it.copy(
                    phase = TransferPhase.Paused,
                    speedBps = 0,
                    floodResumeAtMs = 0,
                    fileName = queue.first().meta.name,
                    totalBytes = queue.first().meta.sizeBytes,
                    queueRemaining = (queue.size - 1).coerceAtLeast(0),
                    message = "Paused — ${queue.size} file(s) queued. " +
                        "Tap Resume to continue.",
                )
            }
        }
        if (queue.isNotEmpty()) {
            BackupNotifications.showManualUpload(
                context, slotId,
                "TeleVault upload paused",
                "${queue.size} file(s) queued. Tap Resume to continue.",
                paused = true,
            )
        }
        Diagnostics.log("upload", "manual queue paused for $slotId")
    }

    /** Resumes a paused manual queue (card / notification). */
    fun resumeManualUploads(slotId: String = _activeSlot.value) {
        ManualUploadQueueStore.setPaused(context, slotId, false)
        if (slotId == _activeSlot.value &&
            currentTransferOwner == TransferOwner.Manual &&
            _transfer.value.phase == TransferPhase.Paused &&
            (currentAwaited ||
                ManualUploadQueueStore.load(context, slotId).isEmpty())
        ) {
            // Worker is suspended in uploadAndAwait: resume the
            // current file; the queue continues behind it. If a
            // flood limit is still in force Telegram will say so
            // again and the countdown restarts — no hammering.
            resumeUpload()
        } else {
            ManualUploadScheduler.enqueueRun(
                context, slotId,
                forceFresh = !isManualQueueProcessing(slotId),
            )
        }
        Diagnostics.log("upload", "manual queue resumed for $slotId")
    }

    /**
     * Cancels the whole persisted manual queue for [slotId]:
     * current file, every queued file, and the flood wake-up.
     * Queued copies are deleted so cancelled GBs do not linger.
     */
    fun cancelManualUploads(slotId: String = _activeSlot.value) {
        val entries = ManualUploadQueueStore.clearSlot(context, slotId)
        entries.forEach { runCatching { File(it.filePath).delete() } }
        ManualUploadScheduler.cancelWake(context, slotId)
        BackupNotifications.clearManualUpload(context)
        if (slotId == _activeSlot.value &&
            currentTransferOwner == TransferOwner.Manual &&
            isTransferBusy()
        ) {
            cancelUpload()
            _transfer.update {
                it.copy(
                    queueRemaining = 0,
                    floodResumeAtMs = 0,
                    message = if (entries.size > 1) {
                        "Upload cancelled. ${entries.size} queued " +
                            "file(s) were not uploaded."
                    } else {
                        "Upload cancelled."
                    },
                )
            }
        } else if (slotId == _activeSlot.value && entries.isNotEmpty() &&
            !isBackupTransferActive()
        ) {
            _transfer.value = TransferState(
                phase = TransferPhase.Cancelled,
                message = "Upload cancelled. ${entries.size} queued " +
                    "file(s) were not uploaded.",
            )
        }
        Diagnostics.log(
            "upload",
            "manual queue cancelled for $slotId (${entries.size} file(s))",
        )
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
        lastProgressUiAtMs = 0L
        watchdogJob?.cancel()
        retryJob?.cancel()
        speedMeter.reset()
        val generation = uploadGeneration
        val localFile = uploadLocalFile
        val meta = uploadMeta
        if (localFile == null && uploadFileId != 0 && meta != null) {
            // Copy-existing transfer (no local file): resuming must
            // re-send the existing Telegram file. preliminaryUpload
            // would return immediately and hang in "Uploading…".
            sendTriggered = true
            _transfer.update {
                it.copy(
                    phase = TransferPhase.Sending,
                    message = "Resuming…",
                    retryableUpload = false,
                    floodResumeAtMs = 0,
                )
            }
            scope.launch {
                sendUploadedMessage(chatId, uploadFileId, meta, generation)
            }
            return
        }
        _transfer.update {
            it.copy(
                phase = TransferPhase.Uploading,
                message = "Resuming…",
                retryableUpload = false,
                floodResumeAtMs = 0,
            )
        }
        scope.launch { preliminaryUpload(chatId, generation) }
    }

    /**
     * Cancels the current transfer only. The persisted manual
     * queue is cancelled through cancelManualUploads, Auto Backup
     * through its own flags — cancelling one job must never drop
     * the other's queue (1.0.14).
     */
    fun cancelUpload() {
        val fileId = uploadFileId
        uploadGeneration++
        watchdogJob?.cancel()
        retryJob?.cancel()
        sendingMessageId = 0
        val done = currentOnDone
        currentOnDone = null
        currentAwaited = false
        _transfer.update {
            it.copy(
                phase = TransferPhase.Cancelled,
                speedBps = 0,
                floodResumeAtMs = 0,
                message = "Upload cancelled.",
            )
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
        earlySentMessage = null
        earlySentOldId = 0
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
            // check sendingState directly, and the stashed early update.
            val early = earlySentMessage
            if (early != null && earlySentOldId == message.id) {
                earlySentMessage = null
                earlySentOldId = 0
                handleSent(early)
            } else if (message.sendingState == null) {
                handleSent(message)
            }
        } catch (e: Exception) {
            if (generation != uploadGeneration) return
            if (e is kotlinx.coroutines.CancellationException) throw e
            Diagnostics.log("upload", "send failed: ${e.message}")
            val flood = (e as? TdException)?.floodWaitSeconds
            if (flood != null) {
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
        lastProgressUiAtMs = 0L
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
                val media = mediaOf(message.content)
                    ?: throw IllegalStateException("Message has no media file")
                val captionMeta = FileMeta.decodeCaption(media.caption)
                Diagnostics.log(
                    "download",
                    "caption metadata ${if (captionMeta != null) "parsed OK" else "MISSING/invalid"}",
                )
                val fileId = media.file.id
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
                val now = System.currentTimeMillis()
                val speed = speedMeter.add(now, done)
                val completed = file.local?.isDownloadingCompleted == true
                // Same ~4/sec UI throttle as upload; the completed
                // tick always goes through (verify then sets 100%).
                if (TransferLogic.shouldEmitProgressUi(
                        now, lastProgressUiAtMs, force = completed,
                    )
                ) {
                    lastProgressUiAtMs = now
                    _transfer.update { it.copy(doneBytes = done, speedBps = speed) }
                }
                if (completed) {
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

    /**
     * One media file inside a message, whatever content type Telegram
     * stored it as. Uploads go out as documents, but Telegram may hand
     * a video back as MessageVideo (thumbnail/duration present), a
     * photo as MessagePhoto, etc. Indexing only MessageDocument made
     * a freshly uploaded video invisible in the Gallery AND in rescan
     * (0.2.1 phone test) — so every media type is recognised here.
     */
    private data class MessageMedia(
        val file: TdApi.File,
        val fileName: String,
        val mimeType: String,
        val thumbFileId: Int,
        val caption: String?,
        val durationSeconds: Int,
    )

    private fun mediaOf(content: TdApi.MessageContent): MessageMedia? = when (content) {
        is TdApi.MessageDocument -> MessageMedia(
            file = content.document.document,
            fileName = content.document.fileName ?: "file",
            mimeType = content.document.mimeType ?: "application/octet-stream",
            thumbFileId = content.document.thumbnail?.file?.id ?: 0,
            caption = content.caption?.text,
            durationSeconds = 0,
        )
        is TdApi.MessageVideo -> MessageMedia(
            file = content.video.video,
            fileName = content.video.fileName ?: "video.mp4",
            mimeType = content.video.mimeType ?: "video/mp4",
            thumbFileId = content.video.thumbnail?.file?.id ?: 0,
            caption = content.caption?.text,
            durationSeconds = content.video.duration,
        )
        is TdApi.MessageAnimation -> MessageMedia(
            file = content.animation.animation,
            fileName = content.animation.fileName ?: "animation.mp4",
            mimeType = content.animation.mimeType ?: "video/mp4",
            thumbFileId = content.animation.thumbnail?.file?.id ?: 0,
            caption = content.caption?.text,
            durationSeconds = content.animation.duration,
        )
        is TdApi.MessageAudio -> MessageMedia(
            file = content.audio.audio,
            fileName = content.audio.fileName ?: "audio",
            mimeType = content.audio.mimeType ?: "audio/mpeg",
            thumbFileId = content.audio.albumCoverThumbnail?.file?.id ?: 0,
            caption = content.caption?.text,
            durationSeconds = content.audio.duration,
        )
        is TdApi.MessagePhoto -> {
            val largest = content.photo.sizes.maxByOrNull { it.photo.size }
            largest?.let {
                MessageMedia(
                    file = it.photo,
                    fileName = "photo.jpg",
                    mimeType = "image/jpeg",
                    thumbFileId = 0,
                    caption = content.caption?.text,
                    durationSeconds = 0,
                )
            }
        }
        else -> null
    }

    private fun handleSent(message: TdApi.Message) {
        val media = mediaOf(message.content)
        val meta = uploadMeta
        sendingMessageId = 0
        // Index first, report success after: claiming "sent" before
        // the index row exists is how uploads looked lost, and Auto
        // Backup marking a file done before it is indexed breaks
        // dedup for the next copy of the same content.
        scope.launch {
            var indexed = false
            if (media != null && meta != null) {
                _lastUpload.value = UploadedFile(
                    chatId = message.chatId,
                    messageId = message.id,
                    fileId = media.file.id,
                    meta = meta,
                )
                if (currentIndexOnSent) {
                    val upserted = runCatching {
                        dao.upsertFile(
                            FileEntity(
                                chatId = message.chatId,
                                messageId = message.id,
                                name = meta.name,
                                sizeBytes = meta.sizeBytes,
                                sha256 = meta.sha256,
                                mimeType = meta.mimeType,
                                epochSeconds = meta.epochSeconds,
                                tdFileId = media.file.id,
                                thumbTdFileId = media.thumbFileId,
                                localPath = uploadLocalFile?.absolutePath,
                                thumbPath = currentThumbnailFile?.absolutePath,
                                durationSeconds = currentDurationSeconds
                                    .takeIf { it > 0 } ?: meta.durationSeconds,
                                relativePath = meta.relativePath,
                                accountId = accountStamp(),
                            ),
                        )
                    }
                    indexed = upserted.isSuccess
                    if (!indexed) {
                        Diagnostics.log(
                            "upload",
                            "index upsert failed " +
                                "(${upserted.exceptionOrNull()?.message}); rescanning",
                        )
                    }
                } else {
                    // Split part: indexed via rescan into file_parts.
                    indexed = true
                }
                ensureFolderKnown(message.chatId)
            } else {
                Diagnostics.log(
                    "upload",
                    "sent message content " +
                        "${message.content.javaClass.simpleName} not recognised " +
                        "(media=${media != null}, meta=${meta != null}); rescanning",
                )
            }
            if (!indexed) {
                // Last resort: rebuild from channel history and check
                // the message actually landed in the index. Only then
                // may anyone call this upload a success.
                runCatching {
                    scanFolder(
                        message.chatId,
                        GalleryLogic.FolderScanMode.FULL,
                    )
                }
                indexed = runCatching {
                    dao.filesInFolder(accountStamp(), message.chatId)
                        .any { it.messageId == message.id }
                }.getOrDefault(false)
            }
            val remaining = queueRemainingBehindCurrent()
            if (indexed) {
                // A success ends the flood streak: backoff resets
                // and the kill-insurance wake-up is dropped.
                floodAttempts = 0
                clearFloodWake()
            }
            _transfer.update {
                it.copy(
                    phase = if (indexed) TransferPhase.Sent else TransferPhase.Failed,
                    doneBytes = it.totalBytes,
                    speedBps = 0,
                    queueRemaining = remaining,
                    floodResumeAtMs = 0,
                    retryableUpload = !indexed,
                    message = when {
                        !indexed ->
                            "Uploaded to Telegram but could not be indexed. " +
                                "Tap Refresh / rescan in Folders; if it is " +
                                "still missing, upload again."
                        remaining > 0 -> "Sent. $remaining file(s) left in queue."
                        else -> "Uploaded and sent."
                    },
                )
            }
            Diagnostics.log(
                "upload",
                "message sent, id=${message.id}, indexed=$indexed",
            )
            val done = currentOnDone
            currentOnDone = null
            currentAwaited = false
            done?.invoke(indexed)
        }
    }

    /**
     * If an upload landed in a chat the folder list does not know
     * (folder deleted/recreated, registry drift), adopt it as a folder
     * so its files are visible and rescannable instead of orphaned.
     */
    private suspend fun ensureFolderKnown(chatId: Long) {
        runCatching {
            // Vault channels must never be adopted as folders.
            if (dao.vaultsForAccount(accountStamp()).any { it.chatId == chatId }) {
                return
            }
            if (dao.foldersForAccount(accountStamp()).any { it.chatId == chatId }) return
            val title = runCatching {
                requireClient().send(TdApi.GetChat(chatId)).title
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Recovered folder"
            Diagnostics.log("folders", "adopting unknown upload chat $chatId as '$title'")
            dao.upsertFolder(
                FolderEntity(
                    chatId = chatId,
                    name = title,
                    createdAtEpochSeconds = System.currentTimeMillis() / 1000,
                    accountId = accountStamp(),
                ),
            )
            persistRegistryFromDb()
        }
    }

    /**
     * Hides a finished transfer card. Active transfers (uploading,
     * paused, sending…) are never dismissed from under the user.
     */
    fun dismissTransfer() {
        val state = _transfer.value
        if (state.isTerminal) {
            _transfer.value = TransferState()
        }
    }

    /**
     * Queues files for sequential upload into one folder (1.0.14
     * persisted queue). Copies move out of cacheDir into
     * filesDir/manual-uploads so a cache clear cannot strand the
     * queue, entries persist per account, and a WorkManager
     * worker processes them one at a time with pacing between
     * files. Closing/killing the app — including during a
     * Telegram flood wait — loses nothing: the worker (or the
     * flood wake-up) finishes the queue by itself.
     */
    fun enqueueUploads(files: List<Pair<File, FileMeta>>, chatId: Long) {
        if (files.isEmpty()) return
        val slotId = _activeSlot.value
        val accountId = accountStamp()
        val dir = File(context.filesDir, "manual-uploads")
            .apply { mkdirs() }
        val now = System.currentTimeMillis()
        val entries = files.map { (file, meta) ->
            val id = java.util.UUID.randomUUID().toString()
            val safeName = meta.name
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .take(120).ifBlank { "file" }
            val dest = File(dir, "$id-$safeName")
            val stored = when {
                file.absolutePath == dest.absolutePath -> file
                runCatching { file.renameTo(dest) }.getOrDefault(false) &&
                    dest.exists() -> dest
                else -> file // rename failed: persist the cache path
            }
            ManualUploadEntry(
                id = id,
                filePath = stored.absolutePath,
                meta = meta,
                chatId = chatId,
                slotId = slotId,
                accountId = accountId,
                enqueuedAtMs = now,
            )
        }
        ManualUploadQueueStore.append(context, entries)
        val total = ManualUploadQueueStore.load(context, slotId).size
        Diagnostics.log(
            "upload",
            "queued ${entries.size} file(s) for $slotId, queue=$total",
        )
        if (!isTransferBusy() && !isBackupTransferActive()) {
            val paused = ManualUploadQueueStore.isPaused(context, slotId)
            _transfer.value = TransferState(
                phase = if (paused) {
                    TransferPhase.Paused
                } else {
                    TransferPhase.Preparing
                },
                fileName = entries.first().meta.name,
                totalBytes = entries.first().meta.sizeBytes,
                queueRemaining = (total - 1).coerceAtLeast(0),
                message = if (paused) {
                    "Paused — $total file(s) queued. Tap Resume to continue."
                } else {
                    "Queued $total file(s) — uploading one by one. " +
                        "You can close the app; the queue finishes by itself."
                },
            )
        }
        ManualUploadScheduler.enqueueRun(
            context, slotId,
            forceFresh = !isManualQueueProcessing(slotId),
        )
    }

    enum class ManualQueueOutcome {
        Done, Paused, Cancelled, Busy, WaitingAccount,
    }

    data class ManualQueueResult(
        val outcome: ManualQueueOutcome,
        val uploaded: Int = 0,
        val duplicates: Int = 0,
        val failed: Int = 0,
        val remaining: Int = 0,
        val summary: String = "",
    )

    /**
     * Processes the persisted manual queue for [slotId], one file
     * at a time (ManualUploadWorker calls this). Flood waits are
     * waited out inside the upload itself with no cap; pacing
     * separates files; Pause/Cancel work during waits and pacing;
     * a failure keeps the entry and the rest of the queue intact
     * for the worker's retry instead of dropping files. Started
     * entries are dedup-checked against a fresh scan on resume,
     * so a kill just after a send never duplicates the file.
     */
    suspend fun processManualUploadQueue(
        slotId: String,
    ): ManualQueueResult {
        synchronized(manualQueueLock) {
            if (slotId in manualQueueProcessingSlots) {
                return ManualQueueResult(
                    ManualQueueOutcome.Busy,
                    remaining = ManualUploadQueueStore
                        .load(context, slotId).size,
                )
            }
            manualQueueProcessingSlots += slotId
        }
        var uploaded = 0
        var duplicates = 0
        var failed = 0
        var lastFailure = ""
        try {
            while (true) {
                val queue = ManualUploadQueueStore.load(context, slotId)
                if (queue.isEmpty()) break
                val entry = queue.first()
                manualQueueRemainingBehind =
                    (queue.size - 1).coerceAtLeast(0)
                if (ManualUploadQueueStore.isPaused(context, slotId)) {
                    if (!isBackupTransferActive()) {
                        _transfer.update {
                            it.copy(
                                phase = TransferPhase.Paused,
                                speedBps = 0,
                                floodResumeAtMs = 0,
                                fileName = entry.meta.name,
                                totalBytes = entry.meta.sizeBytes,
                                queueRemaining = manualQueueRemainingBehind,
                                message = "Paused — ${queue.size} file(s) " +
                                    "queued. Tap Resume to continue.",
                            )
                        }
                    }
                    return ManualQueueResult(
                        ManualQueueOutcome.Paused, uploaded, duplicates,
                        failed, queue.size,
                        "Upload paused. ${queue.size} file(s) queued.",
                    )
                }
                if (!ManualUploadQueueLogic.belongsToActiveAccount(
                        entry, _activeSlot.value, accountStamp(),
                    )
                ) {
                    Diagnostics.log(
                        "upload",
                        "manual queue for $slotId waiting: active " +
                            "account is ${_activeSlot.value}",
                    )
                    return ManualQueueResult(
                        ManualQueueOutcome.WaitingAccount, uploaded,
                        duplicates, failed, queue.size,
                        "Upload waiting for its account.",
                    )
                }
                val file = File(entry.filePath)
                if (!file.exists() || file.length() <= 0L) {
                    // The copy is gone (cache cleared before 1.0.14
                    // moved copies, storage cleaned): drop only
                    // this entry, honestly, keep the rest.
                    ManualUploadQueueStore.remove(context, entry.id)
                    failed++
                    lastFailure = "'${entry.meta.name}' is no longer " +
                        "on the phone; pick it again to upload it."
                    Diagnostics.log(
                        "upload",
                        "manual queue entry missing on disk: " +
                            entry.meta.name,
                    )
                    continue
                }
                if (entry.started) {
                    // Attempted before a kill/restart: it may have
                    // landed on Telegram already. Fresh scan +
                    // hash check before any re-upload = no duplicate.
                    runCatching {
                        scanFolder(
                            entry.chatId,
                            GalleryLogic.FolderScanMode.FULL,
                        )
                    }
                    val alreadyThere = runCatching {
                        dao.filesInFolder(accountStamp(), entry.chatId)
                            .any { it.sha256 == entry.meta.sha256 }
                    }.getOrDefault(false)
                    if (alreadyThere) {
                        ManualUploadQueueStore.remove(context, entry.id)
                        duplicates++
                        Diagnostics.log(
                            "upload",
                            "manual queue resume: '${entry.meta.name}' " +
                                "already on Telegram, not duplicated",
                        )
                        continue
                    }
                }
                if (!entry.started) {
                    ManualUploadQueueStore.update(
                        context, entry.copy(started = true),
                    )
                }
                val outcome = try {
                    if (SplitLogic.needsSplit(
                            entry.meta.sizeBytes, splitThresholdBytes,
                        )
                    ) {
                        uploadManualSplitEntry(entry, file)
                    } else {
                        uploadAndAwait(
                            file, entry.meta, entry.chatId,
                            owner = TransferOwner.Manual,
                        )
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Diagnostics.log(
                        "upload",
                        "manual queue item '${entry.meta.name}' " +
                            "failed: ${e.message}",
                    )
                    lastFailure = "Upload failed: ${e.message}"
                    UploadOutcome.Failed
                }
                // Cancelled while uploading: the queue was cleared
                // under us; do not count it as a failure or retry.
                val stillQueued = ManualUploadQueueStore
                    .load(context, slotId).any { it.id == entry.id }
                if (!stillQueued) {
                    return ManualQueueResult(
                        ManualQueueOutcome.Cancelled, uploaded,
                        duplicates, failed,
                        ManualUploadQueueStore.load(context, slotId).size,
                        "Upload cancelled.",
                    )
                }
                when (outcome) {
                    UploadOutcome.Success -> {
                        ManualUploadQueueStore.remove(context, entry.id)
                        uploaded++
                    }
                    UploadOutcome.Busy -> {
                        return ManualQueueResult(
                            ManualQueueOutcome.Busy, uploaded,
                            duplicates, failed,
                            ManualUploadQueueStore
                                .load(context, slotId).size,
                            "Another upload is running; the queue " +
                                "continues after it.",
                        )
                    }
                    UploadOutcome.Cancelled -> {
                        if (ManualUploadQueueStore
                                .isPaused(context, slotId)
                        ) {
                            return ManualQueueResult(
                                ManualQueueOutcome.Paused, uploaded,
                                duplicates, failed,
                                ManualUploadQueueStore
                                    .load(context, slotId).size,
                                "Upload paused.",
                            )
                        }
                        return ManualQueueResult(
                            ManualQueueOutcome.Cancelled, uploaded,
                            duplicates, failed,
                            ManualUploadQueueStore
                                .load(context, slotId).size,
                            "Upload cancelled.",
                        )
                    }
                    UploadOutcome.Failed -> {
                        // Keep the entry AND the rest of the queue:
                        // the worker retries with backoff, and a
                        // flood wait never reaches here at all.
                        // Dropping queued files on one failure was
                        // the old behaviour the user rejected.
                        if (lastFailure.isBlank()) {
                            lastFailure = _transfer.value.message
                        }
                        val remaining = ManualUploadQueueStore
                            .load(context, slotId).size
                        if (!isBackupTransferActive()) {
                            _transfer.update {
                                it.copy(
                                    phase = TransferPhase.Preparing,
                                    speedBps = 0,
                                    floodResumeAtMs = 0,
                                    queueRemaining =
                                        (remaining - 1).coerceAtLeast(0),
                                    message = "$lastFailure " +
                                        "Will retry automatically; " +
                                        "$remaining file(s) stay queued. " +
                                        "Pause/Cancel still work.",
                                )
                            }
                        }
                        return ManualQueueResult(
                            ManualQueueOutcome.Busy, uploaded,
                            duplicates, failed, remaining,
                            "$lastFailure Will retry automatically.",
                        )
                    }
                }
                // Pacing between files (1.0.14), interruptible by
                // Pause/Cancel, only when another file follows.
                val nextQueue = ManualUploadQueueStore.load(context, slotId)
                if (nextQueue.isNotEmpty()) {
                    when (paceBeforeNextManualFile(slotId, nextQueue)) {
                        ManualQueueOutcome.Paused ->
                            return ManualQueueResult(
                                ManualQueueOutcome.Paused, uploaded,
                                duplicates, failed, nextQueue.size,
                                "Upload paused. ${nextQueue.size} " +
                                    "file(s) queued.",
                            )
                        ManualQueueOutcome.Cancelled ->
                            return ManualQueueResult(
                                ManualQueueOutcome.Cancelled, uploaded,
                                duplicates, failed,
                                ManualUploadQueueStore
                                    .load(context, slotId).size,
                                "Upload cancelled.",
                            )
                        else -> Unit
                    }
                }
            }
        } finally {
            synchronized(manualQueueLock) {
                manualQueueProcessingSlots -= slotId
            }
            manualQueueRemainingBehind = 0
        }
        val summary = buildString {
            if (uploaded > 0) append("Uploaded $uploaded file(s).")
            if (duplicates > 0) {
                if (isNotEmpty()) append(" ")
                append("$duplicates already on Telegram (skipped).")
            }
            if (failed > 0) {
                if (isNotEmpty()) append(" ")
                append("$failed file(s) could not be uploaded.")
                if (lastFailure.isNotBlank()) append(" $lastFailure")
            }
            if (isEmpty()) append("Nothing to upload.")
        }
        if (!isBackupTransferActive() &&
            slotId == _activeSlot.value
        ) {
            _transfer.update {
                it.copy(
                    phase = if (failed > 0 && uploaded == 0 &&
                        duplicates == 0
                    ) {
                        TransferPhase.Failed
                    } else {
                        TransferPhase.Sent
                    },
                    speedBps = 0,
                    queueRemaining = 0,
                    floodResumeAtMs = 0,
                    retryableUpload = false,
                    message = summary,
                )
            }
        }
        return ManualQueueResult(
            ManualQueueOutcome.Done, uploaded, duplicates, failed, 0,
            summary,
        )
    }

    /** Interruptible pacing gap before the next manual file. */
    private suspend fun paceBeforeNextManualFile(
        slotId: String,
        nextQueue: List<ManualUploadEntry>,
    ): ManualQueueOutcome {
        val next = nextQueue.first()
        if (!isBackupTransferActive()) {
            _transfer.value = TransferState(
                phase = TransferPhase.Preparing,
                fileName = next.meta.name,
                totalBytes = next.meta.sizeBytes,
                queueRemaining = (nextQueue.size - 1).coerceAtLeast(0),
                message = "Next file in a moment… " +
                    "${nextQueue.size} file(s) queued.",
            )
        }
        var leftMs = TransferLogic.UPLOAD_PACING_MS
        while (leftMs > 0) {
            if (ManualUploadQueueStore.isPaused(context, slotId)) {
                return ManualQueueOutcome.Paused
            }
            if (ManualUploadQueueStore.load(context, slotId)
                    .none { it.id == next.id }
            ) {
                return ManualQueueOutcome.Cancelled
            }
            val tick = minOf(250L, leftMs)
            delay(tick)
            leftMs -= tick
        }
        return ManualQueueOutcome.Done
    }

    /** Split path for one persisted manual entry (resume-safe). */
    private suspend fun uploadManualSplitEntry(
        entry: ManualUploadEntry,
        file: File,
    ): UploadOutcome {
        val meta = entry.meta
        val chatId = entry.chatId
        // Resume an interrupted manual split: parts already in the
        // channel (found by rescan) are not uploaded again.
        runCatching { scanFolder(chatId, GalleryLogic.FolderScanMode.FULL) }
        val alreadyDone = dao.fileParts(
            accountStamp(), chatId, meta.sha256,
        ).filter {
            it.totalParts ==
                SplitLogic.plan(meta.sizeBytes, splitThresholdBytes).size
        }.map { it.partIndex }.toSet()
        // Thumbnail/duration come from the whole original: part
        // files are byte ranges and cannot be decoded as video.
        val thumb = withTimeoutOrNull(20_000) {
            withContext(Dispatchers.IO) {
                Thumbnails.generate(
                    context, file, meta.sha256, meta.mimeType, meta.name,
                )
            }
        }
        val duration = if (meta.mimeType.startsWith("video/")) {
            withTimeoutOrNull(10_000) {
                withContext(Dispatchers.IO) {
                    Thumbnails.durationSeconds(file)
                }
            } ?: 0
        } else {
            0
        }
        return uploadSplitParts(
            meta = meta.copy(
                durationSeconds = duration.takeIf { it > 0 }
                    ?: meta.durationSeconds,
            ),
            chatId = chatId,
            alreadyDoneParts = alreadyDone,
            createPartFile = { part ->
                withContext(Dispatchers.IO) {
                    val dir = File(context.cacheDir, "uploads")
                        .apply { mkdirs() }
                    createPartFileFrom(
                        file, part,
                        File(dir, "${meta.sha256.take(12)}-part${part.index}"),
                    )
                }
            },
            onPartDone = { _, _, _ -> },
            shouldStop = {
                ManualUploadQueueStore.isPaused(context, entry.slotId) ||
                    ManualUploadQueueStore.load(context, entry.slotId)
                        .none { it.id == entry.id }
            },
            thumbnailFile = thumb?.file,
            owner = TransferOwner.Manual,
        )
    }

    private val foldersMutex = Mutex()
    private val folderCreateMutex = Mutex()
    @Volatile private var foldersLoaded = false
    @Volatile private var foldersScanned = false

    // Auto refresh (0.5.3 queue, 0.5.7 no-silent-path rewrite):
    // The user reported three builds in a row where opening the
    // app never refreshed and the "Refreshing…" indicator never
    // appeared. The old design had three paths that ended a
    // request with NO visible status: the 60s throttle skip in
    // autoRefreshOnForeground, coalescing into a scheduler that
    // then took the "already satisfied by recent scan" return,
    // and deferral behind transfer/backup/connection gates that
    // a long (or paused) backup could hold forever. 0.5.7 removes
    // every silent path:
    //  - every request sets the visible status immediately;
    //  - a real return from the background (or cold start, or
    //    login) forces a scan, bypassing the throttle;
    //  - transfer/backup/connection state no longer gates the
    //    scan — foldersMutex serializes it against the backup
    //    run's own rescan, and TDLib serves history reads while
    //    an upload runs;
    //  - the only wait left is login (Ready + me), shown as
    //    "Refresh queued… (waiting for login)";
    //  - success/failure both show briefly; failure stops with
    //    an honest incomplete pill (tap to retry) instead of a
    //    whole-scan retry loop (1.0.1), and every step is logged
    //    to Diagnostics so a failure carries its own cause.
    private val autoRefreshLock = Any()
    private var autoRefreshJob: Job? = null
    private var autoRefreshPending = false
    private var autoRefreshForce = false
    private var autoRefreshScanning = false
    // Bumped on every scheduler launch and every cancel: a stale
    // scheduler's finally must never clear the status or the
    // handle of its replacement.
    private var autoRefreshGeneration = 0
    @Volatile private var lastAutoRefreshMs = 0L
    @Volatile private var manualRefreshing = false
    // Callers waiting for the in-flight refresh to finish
    // (post-login trash purge / offline sync).
    private val autoRefreshWaiters =
        mutableListOf<kotlinx.coroutines.CompletableDeferred<Boolean>>()

    /**
     * Visible auto-refresh state for the UI overlay, null only
     * when nothing is queued, running, or just finished. The
     * user must be able to SEE that opening the app started a
     * scan — and see it finish.
     */
    private val _autoRefreshStatus = MutableStateFlow<String?>(null)
    val autoRefreshStatus: StateFlow<String?> =
        _autoRefreshStatus.asStateFlow()

    /** Stops a running/queued auto refresh (account switch/close/reset). */
    private fun cancelAutoRefresh() {
        val waiters: List<kotlinx.coroutines.CompletableDeferred<Boolean>>
        synchronized(autoRefreshLock) {
            autoRefreshGeneration++
            autoRefreshPending = false
            autoRefreshForce = false
            autoRefreshScanning = false
            autoRefreshJob?.cancel()
            autoRefreshJob = null
            lastAutoRefreshMs = 0L
            waiters = autoRefreshWaiters.toList()
            autoRefreshWaiters.clear()
        }
        _autoRefreshStatus.value = null
        waiters.forEach { it.complete(false) }
    }

    /**
     * 1.0.7: true while a backup/upload is actively using the
     * connection. A refresh scan then defers (calm queued status,
     * runs when the transfer ends) instead of timing out folder by
     * folder and warning "Refresh incomplete" during a healthy
     * backup. Paused work does not block the scan.
     */
    private fun refreshDeferredForTransfer(): Boolean {
        val backup = app.televault.backup.BackupProgress.state.value
        val transferActive = _transfer.value.phase in setOf(
            TransferPhase.Preparing, TransferPhase.Uploading,
            TransferPhase.RateLimited, TransferPhase.Sending,
            TransferPhase.Downloading, TransferPhase.Verifying,
        )
        return GalleryLogic.refreshDeferredForTransfer(
            backupRunning = backup.running,
            backupPaused = backup.paused,
            transferActive = transferActive,
        )
    }

    /** Launches the scheduler; caller must hold autoRefreshLock. */
    private fun launchAutoRefreshSchedulerLocked() {
        val generation = ++autoRefreshGeneration
        autoRefreshJob = scope.launch {
            autoRefreshScheduler(generation)
        }
    }

    /**
     * Records an auto-refresh request. ALWAYS sets the visible
     * status before returning — a request the user cannot see
     * is how three builds "never refreshed". [force] (cold
     * start, real return from background, login) bypasses the
     * 60s throttle; a quick resume (picker/permission dialog)
     * inside the throttle window shows "Files up to date"
     * instead of rescanning, but never silence.
     */
    fun autoRefreshOnForeground(
        force: Boolean = false,
        source: String = "foreground",
    ) {
        synchronized(autoRefreshLock) {
            autoRefreshPending = true
            if (force) autoRefreshForce = true
            if (!autoRefreshScanning) {
                _autoRefreshStatus.value = "Refresh queued\u2026"
            }
            Diagnostics.log(
                "folders",
                "auto refresh requested: source=$source force=$force " +
                    "auth=${_authState.value.javaClass.simpleName} " +
                    "connection=${_connection.value} " +
                    "transferBusy=${isTransferBusy()} " +
                    "backupRunning=${app.televault.backup.BackupProgress.state.value.running} " +
                    "foldersScanned=$foldersScanned " +
                    "lastScanAgeSec=" +
                    if (lastAutoRefreshMs == 0L) "never"
                    else "${(System.currentTimeMillis() - lastAutoRefreshMs) / 1000}",
            )
            if (autoRefreshJob?.isActive != true) {
                launchAutoRefreshSchedulerLocked()
            }
        }
    }

    /**
     * Forces a refresh and suspends until it finishes (true) or
     * gives up / is cancelled (false). Used after login so the
     * trash purge and offline sync run against the fresh index,
     * through the same visible path as a foreground refresh —
     * the old separate login scan stamped the throttle even on
     * failure and let the scheduler call the queued foreground
     * request "already satisfied" with no indicator at all.
     */
    suspend fun autoRefreshAndAwait(source: String): Boolean {
        val waiter = kotlinx.coroutines.CompletableDeferred<Boolean>()
        synchronized(autoRefreshLock) {
            autoRefreshWaiters += waiter
        }
        autoRefreshOnForeground(force = true, source = source)
        return waiter.await()
    }

    private fun completeAutoRefreshWaiters(ok: Boolean) {
        val waiters: List<kotlinx.coroutines.CompletableDeferred<Boolean>>
        synchronized(autoRefreshLock) {
            waiters = autoRefreshWaiters.toList()
            autoRefreshWaiters.clear()
        }
        waiters.forEach { it.complete(ok) }
    }

    /**
     * Runs pending auto refreshes until none are left. The only
     * gate is login; everything else (backup, transfer,
     * connection string, another scan holding foldersMutex) is
     * handled by serialization inside the scan, not by waiting
     * for a state that may never clear.
     */
    private suspend fun autoRefreshScheduler(generation: Int) {
        var failures = 0
        var deferredRetries = 0
        try {
            while (true) {
                val (pending, force) = synchronized(autoRefreshLock) {
                    autoRefreshPending to autoRefreshForce
                }
                if (!pending) return
                if (_authState.value != AuthState.Ready ||
                    _me.value == null
                ) {
                    _autoRefreshStatus.value =
                        "Refresh queued\u2026 (waiting for login)"
                    delay(1_000)
                    continue
                }
                val now = System.currentTimeMillis()
                if (!GalleryLogic.shouldAutoRefresh(
                        nowMs = now,
                        lastAutoRefreshMs = lastAutoRefreshMs,
                        indexFresh = foldersScanned,
                        alreadyRunning = false,
                        force = force,
                    )
                ) {
                    // Quick resume inside the throttle window with
                    // a fresh index: say so visibly, briefly,
                    // instead of the old silent skip.
                    synchronized(autoRefreshLock) {
                        autoRefreshPending = false
                        autoRefreshForce = false
                    }
                    Diagnostics.log(
                        "folders",
                        "auto refresh not needed: scanned " +
                            "${(now - lastAutoRefreshMs) / 1000}s ago, " +
                            "index fresh",
                    )
                    _autoRefreshStatus.value = "Files up to date \u2713"
                    completeAutoRefreshWaiters(true)
                    delay(1_500)
                    return
                }
                if (refreshDeferredForTransfer()) {
                    // 1.0.7: backup/transfer is using the
                    // connection. Keep the request pending with a
                    // calm queued status and re-check; the scan
                    // runs by itself when the transfer ends. No
                    // incomplete warning for a healthy backup.
                    _autoRefreshStatus.value =
                        GalleryLogic.REFRESH_DEFERRED_STATUS
                    delay(5_000)
                    continue
                }
                synchronized(autoRefreshLock) {
                    autoRefreshPending = false
                    autoRefreshForce = false
                    autoRefreshScanning = true
                }
                _autoRefreshStatus.value = "Refreshing\u2026"
                val startedAt = System.currentTimeMillis()
                Diagnostics.log(
                    "folders",
                    "auto refresh scan started (force=$force, " +
                        "connection=${_connection.value}, " +
                        "transferBusy=${isTransferBusy()}, " +
                        "backupRunning=" +
                        "${app.televault.backup.BackupProgress.state.value.running})",
                )
                try {
                    val (folderCount, fileCount) =
                        kotlinx.coroutines.withTimeout(
                            AUTO_REFRESH_SCAN_TIMEOUT_MS,
                        ) { autoRefreshFolders() }
                    lastAutoRefreshMs = System.currentTimeMillis()
                    failures = 0
                    Diagnostics.log(
                        "folders",
                        "auto refresh done: $folderCount folder(s), " +
                            "$fileCount file(s) in index, " +
                            "${System.currentTimeMillis() - startedAt}ms",
                    )
                    synchronized(autoRefreshLock) {
                        autoRefreshScanning = false
                    }
                    _autoRefreshStatus.value = "Refreshed \u2713"
                    completeAutoRefreshWaiters(true)
                    // Keep the proof on screen briefly, unless a
                    // new request already queued behind this scan.
                    delay(1_500)
                    val again = synchronized(autoRefreshLock) {
                        autoRefreshPending
                    }
                    if (!again) return
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    // 1.0.1: never retry the whole scan in a loop —
                    // that is what kept the pill up for many
                    // minutes on a 3000-file account. The index on
                    // screen is the last good scan; say so, offer
                    // tap-to-retry on the pill, and stop. The next
                    // app open refreshes again anyway.
                    failures++
                    synchronized(autoRefreshLock) {
                        autoRefreshScanning = false
                    }
                    Diagnostics.log(
                        "folders",
                        "auto refresh timed out after " +
                            "${System.currentTimeMillis() - startedAt}ms; " +
                            "showing last scan",
                    )
                    if (refreshDeferredForTransfer() &&
                        deferredRetries < 3
                    ) {
                        // Backup started mid-scan and starved it:
                        // not a failure. Re-queue calmly; the busy
                        // check above runs it after the backup.
                        deferredRetries++
                        synchronized(autoRefreshLock) {
                            autoRefreshPending = true
                            autoRefreshForce = true
                        }
                        _autoRefreshStatus.value =
                            GalleryLogic.REFRESH_DEFERRED_STATUS
                        continue
                    }
                    _autoRefreshStatus.value =
                        GalleryLogic.refreshIncompleteStatus("timed out")
                    completeAutoRefreshWaiters(false)
                    delay(8_000)
                    return
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    synchronized(autoRefreshLock) {
                        autoRefreshScanning = false
                    }
                    Diagnostics.log(
                        "folders",
                        "auto refresh incomplete after " +
                            "${System.currentTimeMillis() - startedAt}ms: " +
                            "${e.javaClass.simpleName}: ${e.message}",
                    )
                    if (refreshDeferredForTransfer() &&
                        deferredRetries < 3
                    ) {
                        deferredRetries++
                        synchronized(autoRefreshLock) {
                            autoRefreshPending = true
                            autoRefreshForce = true
                        }
                        _autoRefreshStatus.value =
                            GalleryLogic.REFRESH_DEFERRED_STATUS
                        continue
                    }
                    // Same honest stop as the timeout path: no
                    // whole-scan retry loop behind a stuck pill.
                    _autoRefreshStatus.value =
                        GalleryLogic.refreshIncompleteStatus(
                            e.message ?: e.javaClass.simpleName,
                        )
                    completeAutoRefreshWaiters(false)
                    delay(8_000)
                    return
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } finally {
            synchronized(autoRefreshLock) {
                if (generation == autoRefreshGeneration) {
                    autoRefreshScanning = false
                    if (autoRefreshPending) {
                        // A request landed while this scheduler was
                        // exiting; hand it to a fresh scheduler
                        // instead of leaving it queued forever.
                        launchAutoRefreshSchedulerLocked()
                    } else {
                        autoRefreshJob = null
                        if (!manualRefreshing) {
                            _autoRefreshStatus.value = null
                        }
                    }
                }
                // Stale generation (cancelled/replaced): touch
                // nothing — the replacement owns handle + status.
            }
        }
    }

    /**
     * Registry re-sync + full history rescan of every folder
     * into the Room index. Runs even while a backup/transfer is
     * active: foldersMutex serializes against the backup run's
     * own forceRescanAllFolders, per-folder scan mutexes
     * serialize same-folder scans, and replaceFolderIndex is a
     * single transaction. A file whose upload completes during
     * its folder's scan can lose its index row until the next
     * scan (the Telegram copy is untouched, and backup dedup
     * re-scans before deciding) — that trade is what makes
     * "open the app, see your files" work during a long backup
     * instead of queueing behind it forever.
     */
    private suspend fun autoRefreshFolders(): Pair<Int, Int> {
        val accountAtStart = accountStamp()
        var folderCount = 0
        var fileCount = 0
        foldersMutex.withLock {
            // Registry first: folders created elsewhere (or by a
            // backup run) must exist before their history scans.
            syncFolders(scan = false)
            val indexBefore = dao.filesForAccount(accountStamp()).size
            Diagnostics.log(
                "folders",
                "auto refresh index before scan: $indexBefore file(s)",
            )
            var allOk = true
            var incomplete = 0
            var slowestName = ""
            var slowestMs = 0L
            // Least-recently-attempted first: if the whole-scan
            // timeout cuts a run short, the folders it never
            // reached go first next time instead of starving.
            val folders = dao.foldersForAccount(accountStamp())
                .sortedBy { folder ->
                    scanStatePrefs.getLong(
                        "${accountStamp()}:${folder.chatId}:attemptMs",
                        0L,
                    )
                }
            folderCount = folders.size
            Diagnostics.log(
                "folders",
                "auto refresh scanning $folderCount folder(s) " +
                    "(incremental where indexed)",
            )
            folders.forEachIndexed { index, folder ->
                // Visible progress: the pill must show the scan
                // advancing folder by folder, not spin blind.
                _autoRefreshStatus.value =
                    "Refreshing\u2026 folder ${index + 1}/$folderCount"
                val folderStartedAt = System.currentTimeMillis()
                scanStatePrefs.edit().putLong(
                    "${accountStamp()}:${folder.chatId}:attemptMs",
                    folderStartedAt,
                ).apply()
                try {
                    kotlinx.coroutines.withTimeout(
                        AUTO_REFRESH_FOLDER_TIMEOUT_MS,
                    ) { scanFolder(folder.chatId) }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    // One stuck folder must not hold the other
                    // folders (or the pill) hostage. Its index
                    // rows stay as the last scan left them.
                    allOk = false
                    incomplete++
                    Diagnostics.log(
                        "folders",
                        "auto refresh folder ${folder.name} timed out " +
                            "after ${AUTO_REFRESH_FOLDER_TIMEOUT_MS}ms; " +
                            "keeping its last-scan index",
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    allOk = false
                    incomplete++
                    Diagnostics.log(
                        "folders",
                        "auto refresh scan ${folder.name} failed: " +
                            e.message,
                    )
                }
                val folderMs =
                    System.currentTimeMillis() - folderStartedAt
                if (folderMs > slowestMs) {
                    slowestMs = folderMs
                    slowestName = folder.name
                }
                Diagnostics.log(
                    "folders",
                    "auto refresh folder ${index + 1}/$folderCount " +
                        "${folder.name} took ${folderMs}ms",
                )
            }
            Diagnostics.log(
                "folders",
                "auto refresh slowest folder: $slowestName " +
                    "${slowestMs}ms, incomplete=$incomplete",
            )
            fileCount = dao.filesForAccount(accountStamp()).size
            Diagnostics.log(
                "folders",
                "auto refresh index after scan: $fileCount file(s) " +
                    "(before=$indexBefore)",
            )
            // Only claim freshness for the account we scanned: an
            // account switch mid-refresh reset these flags, and
            // setting them here would mark the NEW account loaded
            // without ever syncing it.
            if (accountStamp() == accountAtStart) {
                foldersLoaded = true
                foldersScanned = allOk
            }
            if (!allOk) {
                throw IllegalStateException(
                    "Some folders could not be scanned (connection?).",
                )
            }
        }
        resumePendingChannelOps()
        return folderCount to fileCount
    }

    fun refreshFolders() {
        // Manual refresh re-reads the Registry too, not only the
        // history of folders already known locally.
        foldersLoaded = false
        foldersScanned = false
        val accountAtStart = accountStamp()
        _autoRefreshStatus.value = "Refreshing\u2026"
        scope.launch {
            runCatching {
                manualRefreshing = true
                try {
                    ensureFoldersScanned(
                        onProgress = { done, total ->
                            _autoRefreshStatus.value =
                                "Refreshing\u2026 folder $done/$total"
                        },
                        force = true,
                    )
                } finally {
                    manualRefreshing = false
                }
            }
                .onSuccess {
                    if (accountStamp() == accountAtStart) {
                        lastAutoRefreshMs = System.currentTimeMillis()
                    }
                    _fatalError.value = null
                    _autoRefreshStatus.value = "Refreshed \u2713"
                    delay(1_500)
                    if (!synchronized(autoRefreshLock) {
                            autoRefreshPending || autoRefreshScanning
                        }
                    ) {
                        _autoRefreshStatus.value = null
                    }
                }
                .onFailure {
                    Diagnostics.log("folders", "sync failed: ${it.message}")
                    if (refreshDeferredForTransfer()) {
                        // Manual refresh starved by a running
                        // backup: queue it calmly instead of
                        // warning; it runs after the backup.
                        _autoRefreshStatus.value =
                            GalleryLogic.REFRESH_DEFERRED_STATUS
                        autoRefreshOnForeground(
                            force = true, source = "manual-deferred",
                        )
                        return@launch
                    }
                    _autoRefreshStatus.value =
                        GalleryLogic.refreshIncompleteStatus(
                            it.message ?: it.javaClass.simpleName,
                        )
                    delay(8_000)
                    if (!synchronized(autoRefreshLock) {
                            autoRefreshPending || autoRefreshScanning
                        }
                    ) {
                        _autoRefreshStatus.value = null
                    }
                }
        }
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

    /**
     * Folder list + FULL history scan into the local index.
     * Manual Refresh / rescan only (1.0.1): auto refresh is
     * incremental, so this is the path that also catches files
     * deleted or edited outside the app.
     */
    suspend fun ensureFoldersScanned(
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
        force: Boolean = false,
    ) {
        ensureFoldersLoaded()
        if (foldersScanned && !force) return
        val accountAtStart = accountStamp()
        foldersMutex.withLock {
            // Manual rescan must run FULL even if an auto
            // incremental scan just marked the index fresh.
            if (foldersScanned && !force) return
            var allOk = true
            val folders = dao.foldersForAccount(accountStamp())
            folders.forEachIndexed { index, folder ->
                onProgress?.invoke(index + 1, folders.size)
                runCatching {
                    scanFolder(
                        folder.chatId,
                        GalleryLogic.FolderScanMode.FULL,
                    )
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) {
                        throw it
                    }
                    allOk = false
                    Diagnostics.log("folders", "scan ${folder.name} failed: ${it.message}")
                }
            }
            // A failed scan (offline login) must not mark the index
            // fresh forever; next refresh retries. Account-guarded:
            // never mark a switched-to account as scanned.
            if (accountStamp() == accountAtStart) {
                foldersScanned = allOk
            }
            if (!allOk) {
                throw IllegalStateException(
                    "Some folders could not be scanned (connection?). " +
                        "Tap Refresh / rescan when back online.",
                )
            }
        }
    }

    /**
     * Full fresh history scan of every folder, ignoring the
     * once-per-process cache. Auto Backup runs this before any
     * dedup decision (0.5.2): the cached index can predate files
     * uploaded earlier in this process or in a previous version,
     * and deciding from it is how already-backed-up files got
     * queued (and uploaded) again after an update. Throws if any
     * folder fails to scan — the caller must stop, not upload
     * blind.
     */
    suspend fun forceRescanAllFolders() {
        ensureFoldersLoaded()
        foldersMutex.withLock {
            var allOk = true
            dao.foldersForAccount(accountStamp()).forEach { folder ->
                runCatching {
                    scanFolder(
                        folder.chatId,
                        GalleryLogic.FolderScanMode.FULL,
                    )
                }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) {
                        throw it
                    }
                    allOk = false
                    Diagnostics.log(
                        "folders",
                        "force rescan ${folder.name} failed: ${it.message}",
                    )
                }
            }
            foldersScanned = allOk
            if (!allOk) {
                throw IllegalStateException(
                    "Some folders could not be scanned (connection?). " +
                        "Tap Refresh / rescan when back online.",
                )
            }
        }
    }

    /**
     * Extra same-folder copies of identical content (duplicate
     * uploads), from the local index. Keeps the earliest copy;
     * see [BackupLogic.duplicateExtras]. Call after a rescan for
     * a truthful count.
     */
    suspend fun duplicateCopies(): List<FileEntity> {
        val accountId = accountStamp()
        val files = dao.filesForAccount(accountId)
        // Split-file extras are excluded: their part rows are
        // shared by hash with the kept copy, so they cannot be
        // removed safely (see deleteDuplicateCopies).
        val extras = BackupLogic.duplicateExtras(
            files.filter { it.partCount == 1 }.map {
                BackupLogic.IndexedCopy(
                    chatId = it.chatId,
                    messageId = it.messageId,
                    sha256 = it.sha256,
                    trashed = it.trashedAtMs != 0L,
                    complete = it.partsPresent >= it.partCount,
                )
            },
        ).map { it.chatId to it.messageId }.toSet()
        return files.filter { (it.chatId to it.messageId) in extras }
    }

    /**
     * Removes duplicate extra copies from Telegram + index. Unlike
     * a Gallery delete this writes NO backup tombstone: one copy
     * stays, so the content is still backed up and future backup
     * must keep recognising it. Split-file extras are skipped
     * (their part rows are shared by hash with the kept copy).
     * Returns how many extra copies were removed. Only ever
     * called from the user's explicit tap.
     */
    suspend fun deleteDuplicateCopies(extras: List<FileEntity>): Int {
        if (extras.isEmpty()) return 0
        val client = requireClient()
        val accountId = accountStamp()
        var removed = 0
        for ((chatId, group) in extras.groupBy { it.chatId }) {
            val messageIds = ArrayList<Long>()
            for (entity in group) {
                if (entity.accountId != accountId) continue
                if (entity.partCount > 1) {
                    // Split copies share file_parts rows by hash with
                    // the kept copy; deleting part messages safely
                    // needs generation tracking the index does not
                    // keep. Skip split extras rather than risk the
                    // kept copy — they are rare and harmless.
                    Diagnostics.log(
                        "folders",
                        "skipping split duplicate '${entity.name}' " +
                            "(kept for safety)",
                    )
                    continue
                } else {
                    messageIds += entity.messageId
                }
            }
            if (messageIds.isEmpty()) continue
            try {
                for (chunk in messageIds.distinct().chunked(100)) {
                    client.send(
                        TdApi.DeleteMessages(chatId, chunk.toLongArray(), true),
                    )
                }
            } catch (e: TdException) {
                Diagnostics.log(
                    "folders",
                    "duplicate cleanup in folder $chatId failed: ${e.message}",
                )
                continue
            }
            for (entity in group) {
                if (entity.messageId in messageIds) {
                    dao.deleteFile(accountId, chatId, entity.messageId)
                    removed++
                }
            }
        }
        if (removed > 0) {
            Diagnostics.log("folders", "removed $removed duplicate copie(s)")
            // Index truth after deletion: rescan touched folders.
            extras.map { it.chatId }.distinct().forEach { chatId ->
                runCatching { scanFolder(chatId) }
            }
        }
        return removed
    }

    /**
     * Returns the folder with [name], creating its private channel if
     * needed (Auto Backup source folders). Serialized so two runs can
     * never create duplicate channels for the same name. A folder whose
     * channel was deleted in Telegram is recreated under the same name.
     */
    /**
     * True only when the channel is really gone. GetChat alone can
     * say "Chat not found" for a valid channel TDLib has not loaded
     * yet (fresh login), so confirm via GetSupergroup, which
     * fetches from the server, before tombstoning anything.
     */
    private suspend fun isChatDead(chatId: Long): Boolean {
        val chatResult = runCatching { requireClient().send(TdApi.GetChat(chatId)) }
        if (chatResult.isSuccess) return false
        val message = chatResult.exceptionOrNull()?.message ?: return false
        if (!message.contains("Chat not found", ignoreCase = true)) return false
        val supergroupId = -chatId - 1_000_000_000_000L
        if (supergroupId <= 0) return true
        val groupResult = runCatching {
            requireClient().send(TdApi.GetSupergroup(supergroupId))
        }
        if (groupResult.isSuccess) return false
        val groupMessage = groupResult.exceptionOrNull()?.message ?: return false
        return groupMessage.contains("not found", ignoreCase = true) ||
            groupMessage.contains("CHANNEL_INVALID", ignoreCase = true) ||
            groupMessage.contains("supergroup not found", ignoreCase = true)
    }

    suspend fun ensureFolder(
        name: String,
        interruptibleByBackup: Boolean = false,
    ): FolderEntity {
        ensureFoldersLoaded()
        val accountId = accountStamp()
        val slotId = _activeSlot.value
        return folderCreateMutex.withLock {
            val existing = dao.foldersForAccount(accountId)
                .firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (existing != null) {
                if (!isChatDead(existing.chatId)) return@withLock existing
                Diagnostics.log("folders", "folder '$name' channel gone; recreating")
                // Tombstone the dead channel so a later registry
                // sync cannot resurrect it.
                recordFolderTombstone(existing.chatId, slotId, accountId)
                dao.deleteFilesInFolder(accountId, existing.chatId)
                dao.deleteFilePartsInFolder(accountId, existing.chatId)
                dao.deleteBackupPartsInFolder(accountId, existing.chatId)
                dao.deleteBackupItemsInFolder(accountId, existing.chatId)
                dao.deleteBackupFolderMapping(accountId, existing.chatId)
                dao.deleteFolder(accountId, existing.chatId)
            }
            createFolderInternalLocked(
                name, interruptibleByBackup = interruptibleByBackup,
            )
        }
    }

    // ---- Deleted-folder tombstones (registry resurrection guard) ----

    private val deletedFolderPrefs
        get() = context.getSharedPreferences(
            "televault_deleted_folders", Context.MODE_PRIVATE,
        )

    private fun tombstoneKey(slotId: String, userId: String) =
        "deleted_${slotId}_$userId"

    private fun tombstonedFolderChatIds(
        slotId: String = _activeSlot.value,
        userId: String = accountStamp(),
    ): Set<Long> =
        deletedFolderPrefs.getStringSet(tombstoneKey(slotId, userId), emptySet())
            ?.mapNotNull { it.toLongOrNull() }?.toSet() ?: emptySet()

    private fun recordFolderTombstone(
        chatId: Long,
        slotId: String = _activeSlot.value,
        userId: String = accountStamp(),
    ) {
        if (chatId == 0L) return
        val key = tombstoneKey(slotId, userId)
        val current = deletedFolderPrefs.getStringSet(key, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        if (current.add(chatId.toString())) {
            deletedFolderPrefs.edit().putStringSet(key, current).apply()
        }
    }

    /** Outcome of reading the Registry message. */
    private sealed class RegistryLoad {
        data class Found(val folders: List<FolderInfo>) : RegistryLoad()
        /** Registry channel exists but holds no messages at all. */
        object Empty : RegistryLoad()
        /**
         * A registry message exists but cannot be decoded (or is
         * beyond the history we read). The registry must NOT be
         * overwritten in this state: it may hold the only copy of
         * the folder list.
         */
        object Undecodable : RegistryLoad()
    }

    /**
     * Discovers folders from the Registry channel (creating it on first use),
     * mirrors them into Room, then scans each folder into the local index.
     * This is what makes a fresh login on a new phone restore everything.
     *
     * Reconcile rules (Registry.reconcile): deleted folders
     * (tombstoned on this device, or channel gone from Telegram)
     * are never resurrected from a stale registry; local-only
     * folders are kept and pushed back into the registry. An
     * undecodable registry aborts the sync instead of being
     * overwritten with an empty/"My Files" list.
     */
    private suspend fun syncFolders(scan: Boolean) {
        val accountId = accountStamp()
        val slotId = _activeSlot.value
        val registryChatId = ensureRegistryChat()
        val load = loadRegistry(registryChatId)
        if (load is RegistryLoad.Undecodable) {
            throw IllegalStateException(
                "Your TeleVault Registry could not be read, so folder " +
                    "sync stopped instead of overwriting it. Check " +
                    "connection and tap Refresh / rescan.",
            )
        }
        // Account switched while the Registry was loading: abort
        // before writing rows stamped with the old account from
        // the new account's client/registry.
        if (accountStamp() != accountId) {
            throw IllegalStateException(
                "account switched during folder sync",
            )
        }
        val fromRegistry = (load as? RegistryLoad.Found)?.folders
        if (fromRegistry != null) {
            val tombstoned = tombstonedFolderChatIds(slotId, accountId)
            // Channels deleted in Telegram (here or on another
            // phone) must not come back as dead folder rows. Only
            // an explicit "Chat not found" counts as dead; a
            // transient error keeps the folder.
            val dead = HashSet<Long>()
            for (f in fromRegistry.filter { it.kind == FolderInfo.KIND_FOLDER }) {
                if (f.chatId in tombstoned) continue
                if (isChatDead(f.chatId)) {
                    dead += f.chatId
                    recordFolderTombstone(f.chatId, slotId, accountId)
                }
            }
            // Phase 4: Vault/decoy channels are in the Registry so a
            // new phone finds them, but they are NOT folders: keep
            // them out of the folder table (Gallery/Search/Folders
            // must never see Vault blobs) and record them as vaults.
            fromRegistry.filter { it.kind != FolderInfo.KIND_FOLDER }
                .forEach { f ->
                    val prev = dao.vaultForAccount(accountId, f.kind)
                    dao.upsertVault(
                        app.televault.data.VaultEntity(
                            accountId = accountId,
                            kind = f.kind,
                            chatId = f.chatId,
                            keyMessageId = prev?.keyMessageId ?: 0,
                            manifestMessageId = prev?.manifestMessageId ?: 0,
                            wrappedPin = prev?.wrappedPin ?: "",
                            wrappedRecovery = prev?.wrappedRecovery ?: "",
                            createdAtMs = prev?.createdAtMs
                                ?: f.createdAtEpochSeconds * 1000,
                        ),
                    )
                    // In case an older build adopted it as a folder.
                    dao.deleteFolder(accountId, f.chatId)
                }
            val localFolders = dao.foldersForAccount(accountId).map {
                FolderInfo(it.chatId, it.name, it.createdAtEpochSeconds)
            }
            val reconciled = Registry.reconcile(
                local = localFolders,
                registry = fromRegistry,
                tombstonedChatIds = tombstoned,
                deadChatIds = dead,
            )
            for (chatId in reconciled.localChatIdsToDelete) {
                dao.deleteFilesInFolder(accountId, chatId)
                dao.deleteFilePartsInFolder(accountId, chatId)
                dao.deleteFolder(accountId, chatId)
            }
            val existingByChat = dao.foldersForAccount(accountId)
                .associateBy { it.chatId }
            reconciled.foldersToUpsert.forEach { f ->
                // Preserve local-only folder state (cover/offline/shared)
                // across registry syncs.
                val prev = existingByChat[f.chatId]
                dao.upsertFolder(
                    FolderEntity(
                        f.chatId, f.name, f.createdAtEpochSeconds, accountId,
                        coverMessageId = prev?.coverMessageId ?: 0,
                        coverThumbPath = prev?.coverThumbPath,
                        offline = prev?.offline ?: false,
                        shared = prev?.shared ?: false,
                    ),
                )
            }
            Diagnostics.log(
                "folders",
                "registry loaded: ${fromRegistry.size} folder(s), " +
                    "${dead.size} dead, ${tombstoned.size} tombstoned",
            )
            if (reconciled.registryNeedsRewrite) {
                runCatching { persistRegistryFromDb() }
                    .onFailure {
                        Diagnostics.log(
                            "folders", "registry rewrite failed: ${it.message}",
                        )
                    }
            }
        }
        // Per-account Auto Backup config rides in the Registry
        // channel (TVCFG1): a new phone login restores schedule/
        // network/charging/folder selection for THIS account.
        // Best-effort: config sync must never break folder sync.
        runCatching { syncBackupConfig(registryChatId, slotId, accountId) }
            .onFailure {
                Diagnostics.log(
                    "backup", "config sync failed: ${it.message}",
                )
            }
        // Adopt the Phase 0 test channel as a folder so its files show up.
        val testChatId = secretStore.testChatId
        if (testChatId != 0L &&
            dao.foldersForAccount(accountId).none { it.chatId == testChatId } &&
            testChatId !in tombstonedFolderChatIds(slotId, accountId)
        ) {
            dao.upsertFolder(FolderEntity(testChatId, "Phase0 Test", 0, accountId))
            persistRegistryFromDb()
        }
        var folders = dao.foldersForAccount(accountId)
        if (folders.isEmpty()) {
            // Only a genuinely empty registry (fresh account) gets a
            // starter folder. Undecodable already aborted above, and
            // a registry that lists folders reconciled to non-empty
            // local rows — creating "My Files" here and persisting
            // it would overwrite the real registry.
            val registryHasFolders = fromRegistry?.any {
                it.kind == FolderInfo.KIND_FOLDER
            } == true
            if (registryHasFolders) {
                throw IllegalStateException(
                    "Folder sync found folders in your Registry but " +
                        "could not load them. Tap Refresh / rescan.",
                )
            }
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
        // A failed search is NOT "chat does not exist": callers create
        // channels on null, and creating a second Registry on a
        // transient network error orphans the real folder list.
        val searched = c.send(TdApi.SearchChats(title, null, 20))
        for (chatId in searched.chatIds) {
            val chat = runCatching { c.send(TdApi.GetChat(chatId)) }.getOrNull() ?: continue
            if (chat.title == title) return chat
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
            val chatResult = runCatching { c.send(TdApi.GetChat(stored)) }
            val chat = chatResult.getOrNull()
            if (chat != null && chat.title == Registry.CHANNEL_TITLE) return stored
            val error = chatResult.exceptionOrNull()
            if (error != null &&
                error.message?.contains("Chat not found", ignoreCase = true) != true
            ) {
                // Transient failure: do not create a replacement
                // Registry and orphan the real one.
                throw IllegalStateException(
                    "Could not reach the TeleVault Registry (${error.message}). " +
                        "Check connection and tap Refresh / rescan.",
                )
            }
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

    private suspend fun loadRegistry(registryChatId: Long): RegistryLoad {
        val c = requireClient()
        var fromMessageId = 0L
        var sawAnyMessage = false
        repeat(5) {
            // History failure must abort the sync, not look like an
            // empty registry: proceeding would persist the (possibly
            // empty) local folder list over the real registry.
            val history = c.send(
                TdApi.GetChatHistory(registryChatId, fromMessageId, 0, 50, false),
            )
            if (history.messages.isEmpty()) {
                return if (sawAnyMessage) {
                    RegistryLoad.Undecodable
                } else {
                    RegistryLoad.Empty
                }
            }
            sawAnyMessage = true
            for (message in history.messages) {
                val text = (message.content as? TdApi.MessageText)?.text?.text
                // The NEWEST registry message is authoritative. If
                // it is corrupt, falling back to an older copy would
                // resurrect folders deleted since.
                if (text != null && text.startsWith(Registry.PREFIX)) {
                    val decoded = Registry.decode(text)
                        ?: return RegistryLoad.Undecodable
                    secretStore.registryMessageId = message.id
                    return RegistryLoad.Found(decoded)
                }
            }
            fromMessageId = history.messages.last().id
        }
        // Messages exist but no registry message in the last 250:
        // treat as unreadable rather than empty.
        return RegistryLoad.Undecodable
    }

    private suspend fun saveRegistry(folders: List<FolderInfo>, registryChatId: Long) {
        val c = requireClient()
        val text = Registry.encode(folders)
        if (text.length > 4096) {
            // Surfaced, never silent: the folder list no longer fits
            // one Telegram message, and pretending it saved would
            // lose folders on a new phone.
            val message = "Too many folders to store in the Registry " +
                "message (${folders.size} folders). Delete some " +
                "folders, then tap Refresh / rescan."
            _fatalError.value = message
            throw IllegalStateException(message)
        }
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

    private val registryMutex = Mutex()

    private suspend fun persistRegistryFromDb() {
        // Serialized: concurrent create/rename/delete must not write
        // stale snapshots over each other.
        registryMutex.withLock {
            val accountId = accountStamp()
            val registryChatId = ensureRegistryChat()
            val existing = when (val load = loadRegistry(registryChatId)) {
                is RegistryLoad.Found -> load.folders
                RegistryLoad.Empty -> emptyList()
                RegistryLoad.Undecodable -> throw IllegalStateException(
                    "Registry could not be read; not overwriting it.",
                )
            }
            val folders = dao.foldersForAccount(accountId).map {
                FolderInfo(it.chatId, it.name, it.createdAtEpochSeconds)
            }
            // Vault channels ride along (innocuous name, kind marker)
            // so a new phone can find and unlock the Vault.
            val vaults = dao.vaultsForAccount(accountId).map {
                FolderInfo(
                    chatId = it.chatId,
                    name = vaultChannelTitle(it.chatId),
                    createdAtEpochSeconds = it.createdAtMs / 1000,
                    kind = it.kind,
                )
            }
            // Merge with the existing registry: vault/decoy entries
            // survive even when local vault rows are missing, and
            // folders the local index has not loaded yet are not
            // wiped. Tombstoned (deleted) folders stay deleted.
            val merged = Registry.mergeForPersist(
                localFolders = folders,
                localVaults = vaults,
                existingRegistry = existing,
                tombstonedChatIds = tombstonedFolderChatIds(
                    _activeSlot.value, accountId,
                ),
            )
            saveRegistry(merged, registryChatId)
        }
    }

    // ---- Per-account Auto Backup config in the Registry ----

    private suspend fun loadBackupConfig(
        registryChatId: Long,
    ): BackupConfigSnapshot? {
        val c = requireClient()
        var fromMessageId = 0L
        repeat(5) {
            val history = c.send(
                TdApi.GetChatHistory(registryChatId, fromMessageId, 0, 50, false),
            )
            if (history.messages.isEmpty()) return null
            for (message in history.messages) {
                val text = (message.content as? TdApi.MessageText)?.text?.text
                if (text != null && text.startsWith(BackupConfigSync.PREFIX)) {
                    secretStore.registryConfigMessageId = message.id
                    return BackupConfigSync.decode(text)
                }
            }
            fromMessageId = history.messages.last().id
        }
        return null
    }

    private fun localBackupSnapshot(
        slotId: String,
    ): BackupConfigSnapshot? {
        val store = app.televault.data.BackupSettingsStore.get(context, slotId)
        val settings = store.refresh()
        if (!settings.isConfigured) return null
        // Selected folder names from this phone's scan; without a
        // scan (no permission) fall back to any pending restored
        // names so a push never wipes the selection to empty.
        val selectedNames = runCatching {
            app.televault.backup.MediaScanner
                .scanSourceFolders(context, settings.includeSmallPhotos)
                .filter {
                    BackupLogic.isSourceFolderSelected(
                        it.folderKey,
                        settings.excludedSourceFolders,
                        settings.knownSourceFolders,
                    )
                }
                .map {
                    BackupConfigSync.folderNameKey(it.bucketName, it.kind)
                }
                .toSet()
        }.getOrDefault(emptySet())
        return BackupConfigSnapshot(
            enabled = settings.enabled,
            schedule = settings.schedule,
            network = settings.network,
            chargingOnly = settings.chargingOnly,
            includeSmallPhotos = settings.includeSmallPhotos,
            selectedFolderNames = selectedNames.ifEmpty {
                settings.pendingSelectedFolderNames ?: emptySet()
            },
            updatedAtMs = settings.configUpdatedAtMs
                .takeIf { it > 0 } ?: System.currentTimeMillis(),
        )
    }

    private suspend fun saveBackupConfigMessage(
        registryChatId: Long,
        snapshot: BackupConfigSnapshot,
    ) {
        val c = requireClient()
        val text = BackupConfigSync.encode(snapshot)
        if (text.length > 4096) {
            Diagnostics.log(
                "backup",
                "backup config too large for one Registry message; " +
                    "folder selection stays local-only",
            )
            return
        }
        val content = TdApi.InputMessageText(
            TdApi.FormattedText(text, emptyArray()), null, true,
        )
        val messageId = secretStore.registryConfigMessageId
        if (messageId != 0L) {
            val edited = runCatching {
                c.send(TdApi.EditMessageText(registryChatId, messageId, null, content))
            }.getOrNull()
            if (edited != null) return
        }
        val sent = c.send(
            TdApi.SendMessage(registryChatId, null, null, null, null, content),
        )
        secretStore.registryConfigMessageId = sent.id
    }

    /**
     * Pushes the active account's backup config to its Registry.
     * Called (debounced) after the user changes backup settings.
     */
    suspend fun saveBackupConfigToRegistry() {
        if (_authState.value != AuthState.Ready) return
        val slotId = _activeSlot.value
        val snapshot = localBackupSnapshot(slotId) ?: return
        registryMutex.withLock {
            if (_activeSlot.value != slotId) return
            val registryChatId = ensureRegistryChat()
            saveBackupConfigMessage(registryChatId, snapshot)
            Diagnostics.log(
                "backup", "backup config saved to Registry for $slotId",
            )
        }
    }

    private suspend fun syncBackupConfig(
        registryChatId: Long,
        slotId: String,
        accountId: String,
    ) {
        val remote = loadBackupConfig(registryChatId)
        val store = app.televault.data.BackupSettingsStore.get(context, slotId)
        val local = store.refresh()
        when {
            BackupConfigSync.shouldRestore(
                local.isConfigured, local.configUpdatedAtMs, remote,
            ) -> {
                val snapshot = remote ?: return
                if (accountStamp() != accountId ||
                    _activeSlot.value != slotId
                ) {
                    return
                }
                // Map folder names onto this phone when a scan is
                // possible; otherwise keep them pending until the
                // folder list loads (permission granted).
                val phoneFolders = runCatching {
                    withContext(Dispatchers.IO) {
                        app.televault.backup.MediaScanner.scanSourceFolders(
                            context, snapshot.includeSmallPhotos,
                        )
                    }
                }.getOrDefault(emptyList())
                val applied = store.update { settings ->
                    val base = settings.copy(
                        enabled = snapshot.enabled,
                        schedule = snapshot.schedule,
                        network = snapshot.network,
                        chargingOnly = snapshot.chargingOnly,
                        includeSmallPhotos = snapshot.includeSmallPhotos,
                        configUpdatedAtMs = snapshot.updatedAtMs,
                    )
                    if (phoneFolders.isNotEmpty()) {
                        val (known, excluded) =
                            BackupConfigSync.selectionForPhone(
                                snapshot.selectedFolderNames, phoneFolders,
                            )
                        base.copy(
                            knownSourceFolders = known,
                            excludedSourceFolders = excluded,
                            pendingSelectedFolderNames = null,
                        )
                    } else {
                        base.copy(
                            pendingSelectedFolderNames =
                                snapshot.selectedFolderNames,
                        )
                    }
                }
                Diagnostics.log(
                    "backup",
                    "backup config restored from Registry for $slotId " +
                        "(enabled=${snapshot.enabled}, " +
                        "${snapshot.selectedFolderNames.size} folder(s))",
                )
                // Schedule under the restored choices; permission
                // and network/charging gates still apply, so a
                // restored ON switch uploads nothing until the
                // user grants photo permission on this phone.
                app.televault.backup.BackupScheduler.apply(
                    context, slotId, applied, resetTimer = false,
                )
                app.televault.backup.BackupScheduler
                    .checkDue(context, slotId, source = "config-restore")
            }
            BackupConfigSync.shouldPush(
                local.isConfigured, local.configUpdatedAtMs, remote,
            ) -> {
                val snapshot = localBackupSnapshot(slotId) ?: return
                if (accountStamp() != accountId ||
                    _activeSlot.value != slotId
                ) {
                    return
                }
                saveBackupConfigMessage(registryChatId, snapshot)
                Diagnostics.log(
                    "backup",
                    "local backup config pushed to Registry for $slotId",
                )
            }
        }
    }

    /**
     * Every folder creation goes through [folderCreateMutex] —
     * ensureFolder (upload routing, Auto Backup), the New-folder
     * queue and first-login setup alike — so two creators racing
     * with the same name can never make duplicate channels. The
     * existence re-check inside the lock then reuses the winner.
     */
    private suspend fun createFolderInternal(
        name: String,
        retryOnFlood: Boolean = true,
    ): FolderEntity = folderCreateMutex.withLock {
        createFolderInternalLocked(name, retryOnFlood)
    }

    /** Caller must hold [folderCreateMutex]. */
    private suspend fun createFolderInternalLocked(
        name: String,
        retryOnFlood: Boolean = true,
        interruptibleByBackup: Boolean = false,
    ): FolderEntity {
        // Capture the account: a switch mid-create must not stamp
        // the new channel into the other account's index/registry.
        val accountId = accountStamp()
        val slotId = _activeSlot.value
        // Idempotent: a retry after a partial failure (channel made,
        // registry persist failed, app killed) must reuse the folder,
        // never create a second channel with the same name.
        dao.foldersForAccount(accountId).firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?.let { existing ->
                runCatching { persistRegistryFromDb() }
                return existing
            }
        var attempt = 0
        var createdChat: TdApi.Chat? = null
        while (createdChat == null) {
            try {
                createdChat = createPrivateChannel(name, "TeleVault folder: $name")
            } catch (e: TdException) {
                val flood = e.floodWaitSeconds ?: throw e
                attempt++
                if (!retryOnFlood) throw e // queue processor waits it out
                // No cap, however long (1.0.14): Auto Backup /
                // manual upload folder creation waits the limit
                // out with a countdown instead of failing the
                // file after 90s / 3 tries. Backup Pause/Cancel
                // interrupts the wait; the item stays pending.
                waitWithCountdown(
                    "Creating folder '$name'", flood,
                    attempt = attempt,
                    interruptibleByBackup = interruptibleByBackup,
                )
            }
        }
        val chat = createdChat
        if (slotId != _activeSlot.value || accountId != accountStamp()) {
            // Channel was created in the previous account; do not
            // index or register it under the new one. It will be
            // rediscovered (or tombstoned as dead) on that account.
            throw IllegalStateException(
                "Account switched while creating folder '$name'; " +
                    "switch back and tap Refresh / rescan.",
            )
        }
        val entity = FolderEntity(
            chatId = chat.id,
            name = name,
            createdAtEpochSeconds = System.currentTimeMillis() / 1000,
            accountId = accountId,
        )
        dao.upsertFolder(entity)
        // Registry persist failure must not fail the create (the
        // folder exists); it retries on next sync/persist. Size
        // failures are already surfaced via _fatalError.
        runCatching { persistRegistryFromDb() }
            .onFailure {
                Diagnostics.log("folders", "registry persist failed: ${it.message}")
                if (it.message?.contains("Too many folders") == true) {
                    _fatalError.value = it.message
                }
            }
        Diagnostics.log("folders", "created folder '$name' id=${chat.id}")
        return entity
    }

    /**
     * Waits out a flood limit, ticking the UI status down each
     * second with the resume clock time (1.0.14). No cap: the
     * full Telegram wait plus growing backoff, however many
     * times it repeats. When Auto Backup is running, its screen/
     * notification mirror this countdown and a WorkManager
     * wake-up is scheduled so a kill during the wait still
     * finishes the backup; [interruptibleByBackup] lets backup
     * Pause/Cancel stop the wait at once (item stays pending).
     */
    private suspend fun waitWithCountdown(
        action: String,
        floodSeconds: Int,
        attempt: Int = 1,
        interruptibleByBackup: Boolean = false,
    ) {
        val total = TransferLogic.retryDelaySeconds(floodSeconds, attempt)
        val resumeAtMs = TransferLogic.floodResumeAtMs(
            System.currentTimeMillis(), total,
        )
        Diagnostics.log(
            "folders",
            "flood wait ${floodSeconds}s (attempt $attempt, no cap) " +
                "before: $action; resumes ${floodClock(resumeAtMs)}",
        )
        val backup = BackupProgress.state.value
        if (backup.running) {
            BackupProgress.update {
                it.copy(floodResumeAtMs = resumeAtMs)
            }
            runCatching {
                BackupScheduler.scheduleFloodWake(
                    context,
                    backup.slotId.ifBlank { _activeSlot.value },
                    TransferLogic.floodWakeDelayMs(
                        resumeAtMs, System.currentTimeMillis(),
                    ),
                    backup.manual,
                )
            }
        }
        while (true) {
            if (interruptibleByBackup && backup.running &&
                (BackupProgress.pauseRequested.get() ||
                    BackupProgress.cancelRequested.get())
            ) {
                _channelOpStatus.value = null
                throw FloodWaitInterruptedException()
            }
            val remaining = TransferLogic.floodRemainingSeconds(
                resumeAtMs, System.currentTimeMillis(),
            )
            if (remaining <= 0) break
            _channelOpStatus.value =
                TransferLogic.floodWaitMessage(action, floodSeconds) +
                    " Resumes at ${floodClock(resumeAtMs)} " +
                    "(${TransferLogic.formatCountdown(remaining)})."
            delay(1_000)
        }
        if (backup.running) {
            BackupProgress.update { it.copy(floodResumeAtMs = 0) }
        }
        _channelOpStatus.value = "$action…"
    }

    private val channelOpPrefs
        get() = context.getSharedPreferences("televault_channel_ops", Context.MODE_PRIVATE)

    /**
     * Persisted form: "slotId|userId|chatId" for deletes,
     * "slotId|userId|name" for creates (name may contain '|').
     * Legacy entries without the account stamp are dropped on
     * resume: executing an unattributed create/delete against
     * whichever account happens to be active is exactly the bug
     * this prevents.
     */
    private fun encodeChannelOp(op: ChannelOp): String =
        if (op.delete) {
            "${op.slotId}|${op.userId}|${op.chatId}"
        } else {
            "${op.slotId}|${op.userId}|${op.name}"
        }

    private fun decodeChannelOp(raw: String, delete: Boolean): ChannelOp? {
        val parts = raw.split("|", limit = 3)
        if (parts.size < 3 || parts[0].isBlank()) return null
        return if (delete) {
            val chatId = parts[2].toLongOrNull() ?: return null
            ChannelOp(true, chatId, "", parts[0], parts[1])
        } else {
            if (parts[2].isBlank()) return null
            ChannelOp(false, 0, parts[2], parts[0], parts[1])
        }
    }

    private fun persistChannelOp(op: ChannelOp) {
        val prefs = channelOpPrefs
        val key = if (op.delete) "pending_deletes" else "pending_creates"
        val current = prefs.getStringSet(key, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        current += encodeChannelOp(op)
        prefs.edit().putStringSet(key, current).apply()
    }

    private fun unpersistChannelOp(op: ChannelOp) {
        val prefs = channelOpPrefs
        val key = if (op.delete) "pending_deletes" else "pending_creates"
        val current = prefs.getStringSet(key, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        current -= encodeChannelOp(op)
        prefs.edit().putStringSet(key, current).apply()
    }

    /** Drops persisted ops belonging to [slotId] only (account reset). */
    private fun clearPersistedChannelOpsForSlot(slotId: String) {
        val prefs = channelOpPrefs
        val editor = prefs.edit()
        for (key in listOf("pending_deletes", "pending_creates")) {
            val kept = (prefs.getStringSet(key, emptySet()) ?: emptySet())
                .filter { raw ->
                    decodeChannelOp(raw, key == "pending_deletes")
                        ?.slotId != slotId
                }.toSet()
            editor.putStringSet(key, kept)
        }
        editor.commit()
    }

    private fun readPersistedChannelOps(): List<ChannelOp> {
        val prefs = channelOpPrefs
        val ops = ArrayList<ChannelOp>()
        var droppedLegacy = 0
        for ((key, delete) in listOf("pending_deletes" to true, "pending_creates" to false)) {
            for (raw in prefs.getStringSet(key, emptySet()) ?: emptySet()) {
                val op = decodeChannelOp(raw, delete)
                if (op == null) droppedLegacy++ else ops += op
            }
        }
        if (droppedLegacy > 0) {
            Diagnostics.log(
                "folders",
                "dropped $droppedLegacy legacy pending channel op(s) " +
                    "without an account stamp",
            )
            // Remove them so they are not reconsidered every login.
            val editor = prefs.edit()
            for ((key, delete) in listOf("pending_deletes" to true, "pending_creates" to false)) {
                val kept = (prefs.getStringSet(key, emptySet()) ?: emptySet())
                    .filter { decodeChannelOp(it, delete) != null }.toSet()
                editor.putStringSet(key, kept)
            }
            editor.apply()
        }
        return ops
    }

    /**
     * Re-queues persisted channel ops for the ACTIVE account only.
     * Other accounts' ops stay persisted until that account is
     * active again; ops whose slot now holds a different user are
     * dropped (that account is gone from the slot).
     */
    fun resumePendingChannelOps() {
        val slotId = _activeSlot.value
        val userId = accountStamp()
        val mine = ArrayList<ChannelOp>()
        for (op in readPersistedChannelOps()) {
            when {
                op.slotId != slotId -> Unit // another account's op: keep waiting
                op.userId.isNotBlank() &&
                    op.userId != AccountLogic.PLACEHOLDER &&
                    userId != AccountLogic.PLACEHOLDER &&
                    op.userId != userId -> {
                    Diagnostics.log(
                        "folders",
                        "dropping pending channel op from a previous " +
                            "user of slot $slotId",
                    )
                    unpersistChannelOp(op)
                }
                else -> mine += op
            }
        }
        if (mine.isEmpty()) return
        synchronized(channelOpQueue) {
            for (op in mine) {
                if (channelOpQueue.none {
                        it.delete == op.delete && it.chatId == op.chatId &&
                            it.name == op.name && it.slotId == op.slotId
                    }
                ) {
                    channelOpQueue.addLast(op)
                }
            }
        }
        Diagnostics.log("folders", "resuming ${mine.size} pending channel op(s)")
        processChannelOps()
    }

    private fun enqueueChannelOp(op: ChannelOp) {
        synchronized(channelOpQueue) {
            if (channelOpQueue.any {
                    it.delete == op.delete && it.chatId == op.chatId &&
                        it.name == op.name && it.slotId == op.slotId &&
                        it.userId == op.userId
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
     * The processing coroutine is cancelled on client close/account
     * switch, and every op is re-checked against the active account
     * before it runs.
     */
    private fun processChannelOps() {
        synchronized(channelOpQueue) {
            if (channelOpProcessing) return
            channelOpProcessing = true
        }
        channelOpJob = scope.launch {
            try {
                while (true) {
                    val op = synchronized(channelOpQueue) {
                        channelOpQueue.firstOrNull()
                    } ?: break
                    if (op.slotId != _activeSlot.value) {
                        // Another account's op: leave it persisted,
                        // drop it from this session's queue.
                        synchronized(channelOpQueue) { channelOpQueue.remove(op) }
                        continue
                    }
                    if (op.userId.isNotBlank() &&
                        op.userId != AccountLogic.PLACEHOLDER &&
                        accountStamp() != AccountLogic.PLACEHOLDER &&
                        op.userId != accountStamp()
                    ) {
                        synchronized(channelOpQueue) { channelOpQueue.remove(op) }
                        unpersistChannelOp(op)
                        continue
                    }
                    val label = if (op.delete) {
                        val name = dao.foldersForAccount(accountStamp())
                            .firstOrNull { it.chatId == op.chatId }?.name
                        if (name != null) "Deleting folder '$name'" else "Deleting folder"
                    } else {
                        "Creating folder '${op.name}'"
                    }
                    var attempt = 0
                    var done = false
                    while (!done) {
                        try {
                            if (op.slotId != _activeSlot.value) {
                                // Switched mid-wait: keep persisted.
                                done = true
                                break
                            }
                            _channelOpStatus.value = "$label…"
                            if (op.delete) {
                                deleteFolderNow(op.chatId)
                            } else {
                                createFolderInternal(op.name, retryOnFlood = false)
                            }
                            done = true
                            unpersistChannelOp(op)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: TdException) {
                            val flood = e.floodWaitSeconds
                            attempt++
                            if (flood == null) {
                                Diagnostics.log(
                                    "folders", "$label failed: ${e.message}",
                                )
                                _fatalError.value =
                                    "$label failed: ${e.message}"
                                done = true
                                unpersistChannelOp(op)
                            } else {
                                // No cap (1.0.14): the persisted op
                                // waits the limit out, however long.
                                waitWithCountdown(
                                    label, flood, attempt = attempt,
                                )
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
        enqueueChannelOp(
            ChannelOp(
                delete = false, chatId = 0, name = clean,
                slotId = _activeSlot.value, userId = accountStamp(),
            ),
        )
    }

    fun renameFolder(chatId: Long, newName: String) {
        val clean = newName.trim().take(80)
        if (clean.isEmpty()) return
        // Capture the account now: a switch during the flood-wait
        // retry must not rename/index under the other account.
        val slotId = _activeSlot.value
        val accountId = accountStamp()
        fun stillMine(): Boolean =
            slotId == _activeSlot.value && accountId == accountStamp()
        scope.launch {
            runCatching {
                var attempt = 0
                while (true) {
                    if (!stillMine()) {
                        throw IllegalStateException(
                            "Account switched; rename cancelled.",
                        )
                    }
                    try {
                        throttleChannelOp()
                        requireClient().send(TdApi.SetChatTitle(chatId, clean))
                        break
                    } catch (e: TdException) {
                        val flood = e.floodWaitSeconds ?: throw e
                        attempt++
                        waitWithCountdown(
                            "Renaming folder to '$clean'", flood,
                            attempt = attempt,
                        )
                    }
                }
                if (!stillMine()) {
                    throw IllegalStateException(
                        "Account switched; rename not indexed.",
                    )
                }
                val existing = dao.foldersForAccount(accountId)
                    .firstOrNull { it.chatId == chatId }
                dao.upsertFolder(
                    FolderEntity(
                        chatId, clean, existing?.createdAtEpochSeconds ?: 0,
                        accountId,
                        coverMessageId = existing?.coverMessageId ?: 0,
                        coverThumbPath = existing?.coverThumbPath,
                        offline = existing?.offline ?: false,
                        shared = existing?.shared ?: false,
                    ),
                )
                // Auto Backup mapping must follow, or the next run would
                // recreate a folder under the old name.
                dao.updateBackupFolderName(accountId, chatId, clean)
                dao.updateBackupItemFolderName(accountId, chatId, clean)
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
        enqueueChannelOp(
            ChannelOp(
                delete = true, chatId = chatId, name = "",
                slotId = _activeSlot.value, userId = accountStamp(),
            ),
        )
    }

    private suspend fun deleteFolderNow(chatId: Long) {
        val accountId = accountStamp()
        val slotId = _activeSlot.value
        throttleChannelOp()
        requireClient().send(TdApi.DeleteChat(chatId))
        // Tombstone before persisting the registry: even if the
        // registry rewrite fails, sync must not resurrect this folder.
        recordFolderTombstone(chatId, slotId, accountId)
        dao.deleteFilesInFolder(accountId, chatId)
        dao.deleteFilePartsInFolder(accountId, chatId)
        // Backup queue/mapping for this folder go too: counts stay
        // true, and if the source folder is still ticked the next
        // backup recreates the folder and re-uploads. To remove a
        // backup folder for good, untick its source folder first.
        dao.deleteBackupPartsInFolder(accountId, chatId)
        dao.deleteBackupItemsInFolder(accountId, chatId)
        dao.deleteBackupFolderMapping(accountId, chatId)
        dao.deleteFolder(accountId, chatId)
        persistRegistryFromDb()
        Diagnostics.log("folders", "deleted folder id=$chatId")
    }

    private val scanMutexes = java.util.concurrent.ConcurrentHashMap<Long, Mutex>()

    /**
     * Rebuilds one folder's index by scanning its channel history.
     * Serialized per folder: concurrent scans (refresh + post-split +
     * fallback) must not overwrite each other with stale snapshots.
     */

    /** Result of a full channel-history walk, with completeness stats. */
    private data class HistoryWalk(
        val messages: List<TdApi.Message>,
        val pages: Int,
        val totalCount: Int,
        val retries: Int,
        /** False when paging stalled before totalCount was reached. */
        val complete: Boolean,
        /** Newest message id seen, 0 when the walk saw nothing. */
        val newestMessageId: Long = 0L,
    )

    /**
     * Walks a chat's whole history, newest first.
     *
     * TDLib may return far fewer messages than the limit even when
     * the end of history has NOT been reached (the docs say the
     * count is chosen by TDLib); on a chat whose history is not
     * loaded yet the first page can be just the locally known last
     * message. The old scan treated a page with <2 messages as the
     * end, so every folder indexed exactly 1 file (0 when that one
     * message was not media) and finished in milliseconds. Here a
     * small or empty page is never the end by itself: paging
     * continues from the oldest message seen, a page with no new
     * message is retried after a short delay while TDLib loads
     * history from the server (openChat triggers that load), and
     * the walk only stops when totalCount is reached or retries
     * are exhausted with no progress.
     */
    private suspend fun fetchAllHistory(
        chatId: Long,
        knownNewestMessageId: Long = 0L,
    ): HistoryWalk {
        // Incremental walk (1.0.1): stop as soon as a page reaches
        // messages already indexed. Stall retries are shorter —
        // the boundary, not the end of history, is the target.
        val incremental = knownNewestMessageId > 0L
        val maxStallRetries = if (incremental) 2 else 5
        val c = requireClient()
        runCatching { c.send(TdApi.OpenChat(chatId)) }
        try {
            val seen = HashSet<Long>()
            val all = ArrayList<TdApi.Message>()
            var fromMessageId = 0L
            var pages = 0
            var retries = 0
            var stallRetries = 0
            var totalCount = -1
            while (pages < 2000) {
                val history = c.send(
                    TdApi.GetChatHistory(chatId, fromMessageId, 0, 100, false),
                )
                pages++
                if (history.totalCount > totalCount) {
                    totalCount = history.totalCount
                }
                // TDLib may pad the array with nulls.
                val pageMessages = history.messages.filterNotNull()
                val fresh = pageMessages.filter { seen.add(it.id) }
                all += fresh
                if (incremental &&
                    GalleryLogic.incrementalBoundaryReached(
                        pageMessages.map { it.id },
                        knownNewestMessageId,
                    )
                ) {
                    break
                }
                if (fresh.isEmpty()) {
                    // End of history, or TDLib has not loaded the
                    // next chunk from the server yet. Retry with
                    // backoff before believing it is the end; a
                    // genuinely finished walk with totalCount
                    // unknown costs only these retries.
                    if (stallRetries >= maxStallRetries) break
                    delay(300L shl stallRetries)
                    stallRetries++
                    retries++
                    continue
                }
                stallRetries = 0
                fromMessageId = pageMessages.last().id
                // totalCount is approximate: reaching it earns one
                // confirming page, not an immediate stop. If that
                // page brings nothing new, the walk is complete.
                if (totalCount > 0 && seen.size >= totalCount) {
                    val confirm = c.send(
                        TdApi.GetChatHistory(chatId, fromMessageId, 0, 100, false),
                    )
                    pages++
                    val confirmFresh = confirm.messages.filterNotNull()
                        .filter { seen.add(it.id) }
                    all += confirmFresh
                    if (confirmFresh.isEmpty()) break
                    fromMessageId = confirm.messages.filterNotNull().last().id
                }
            }
            val boundaryReached = incremental &&
                GalleryLogic.incrementalBoundaryReached(
                    all.map { it.id },
                    knownNewestMessageId,
                )
            // Incremental: stalling short of the boundary is
            // incomplete even when totalCount is unknown —
            // calling it complete would move the boundary over
            // unread messages. Genuine end (boundary message
            // deleted, walk reached totalCount) still completes.
            val complete = if (incremental) {
                boundaryReached ||
                    (totalCount > 0 && seen.size >= totalCount)
            } else {
                totalCount <= 0 || seen.size >= totalCount
            }
            return HistoryWalk(
                all, pages, totalCount, retries, complete,
                newestMessageId = all.maxOfOrNull { it.id } ?: 0L,
            )
        } finally {
            runCatching { c.send(TdApi.CloseChat(chatId)) }
        }
    }

    /**
     * Scans one folder into the index. [mode] null = auto:
     * incremental when the folder already has indexed files
     * (only newer messages are read), full otherwise. Manual
     * rescan and Auto Backup pass FULL explicitly.
     */
    suspend fun scanFolder(
        chatId: Long,
        mode: GalleryLogic.FolderScanMode? = null,
    ) {
        scanMutexes.getOrPut(chatId) { Mutex() }.withLock {
            scanFolderLocked(chatId, mode)
        }
    }

    // Per-account+folder newest scanned message id, so auto
    // refresh can read only the tail. Seeded from the index
    // itself on first run after the update, so a 3000-file
    // account goes incremental immediately instead of paying
    // one more full walk.
    private val scanStatePrefs
        get() = context.getSharedPreferences(
            "televault_scan_state", Context.MODE_PRIVATE,
        )

    private fun knownNewestMessageId(
        accountId: String,
        chatId: Long,
        existing: List<FileEntity>,
    ): Long {
        val stored = scanStatePrefs.getLong(
            "$accountId:$chatId:newest", 0L,
        )
        if (stored > 0L) return stored
        // Seed once from the existing index (1.0.0 already paid
        // the full walk that built it) and persist it: from then
        // on the boundary only ever moves on a COMPLETE walk.
        // Taking max(index) every time would let an incomplete
        // walk's partial merge jump the boundary over the gap,
        // and the files in between would never be read again.
        val indexed = existing.maxOfOrNull { it.messageId } ?: 0L
        if (indexed > 0L) {
            scanStatePrefs.edit()
                .putLong("$accountId:$chatId:newest", indexed)
                .apply()
            Diagnostics.log(
                "folders",
                "scan state seeded for folder $chatId " +
                    "at message $indexed from existing index",
            )
        }
        return indexed
    }

    /** True when the last walk of this folder was incomplete. */
    private fun scanGapPending(accountId: String, chatId: Long): Boolean =
        scanStatePrefs.getBoolean("$accountId:$chatId:gap", false)

    private fun recordScanGap(
        accountId: String,
        chatId: Long,
        gap: Boolean,
    ) {
        scanStatePrefs.edit()
            .putBoolean("$accountId:$chatId:gap", gap)
            .apply()
    }

    private fun recordScanState(
        accountId: String,
        chatId: Long,
        newestMessageId: Long,
        full: Boolean,
    ) {
        if (newestMessageId <= 0L) return
        val editor = scanStatePrefs.edit()
            .putLong("$accountId:$chatId:newest", newestMessageId)
        if (full) {
            editor.putLong(
                "$accountId:$chatId:fullMs",
                System.currentTimeMillis(),
            )
        }
        editor.apply()
    }

    private suspend fun scanFolderLocked(
        chatId: Long,
        requestedMode: GalleryLogic.FolderScanMode? = null,
    ) {
        val scanStartedAt = System.currentTimeMillis()
        val c = requireClient()
        // Capture the account for the whole scan: rows are stamped
        // with it, and if the account switches mid-scan the result
        // is discarded instead of written under the new account.
        val accountId = accountStamp()
        val existing = dao.filesInFolder(accountId, chatId)
        val existingByMessage = existing.associateBy { it.messageId }
        // Split-group identity is the group hash, so a split item's
        // previous row is found by hash — but only among split rows.
        // Regular files match by messageId ONLY: trash/offline state
        // is message-specific, and a same-hash duplicate message
        // must not inherit another copy's Trash state.
        val existingSplitByHash = existing
            .filter { it.partCount > 1 && it.sha256.isNotBlank() }
            .associateBy { it.sha256 }
        val found = mutableListOf<FileEntity>()
        // Part messages: caption metadata + message + its media file id
        // and thumbnail id (parts are documents, but stay type-agnostic).
        data class PartMessage(
            val meta: PartMeta,
            val message: TdApi.Message,
            val tdFileId: Int,
            val thumbFileId: Int,
        )
        val partMessages = mutableListOf<PartMessage>()
        val knownNewest = knownNewestMessageId(
            accountId, chatId, existing,
        )
        val mode = requestedMode ?: GalleryLogic.folderScanMode(
            // An incomplete earlier walk left a possible gap
            // below the boundary: only a full walk closes it.
            manualFull = scanGapPending(accountId, chatId),
            knownNewestMessageId = knownNewest,
            indexedFiles = existing.size,
        )
        val walk = fetchAllHistory(
            chatId,
            knownNewestMessageId =
                if (mode == GalleryLogic.FolderScanMode.INCREMENTAL) {
                    knownNewest
                } else {
                    0L
                },
        )
        var mediaMessages = 0
        var skippedNonMedia = 0
        var captionMetaCount = 0
        for (message in walk.messages) {
            // Every media type counts, not only documents: Telegram
            // can store an uploaded video as MessageVideo, and
            // skipping it made the file invisible even after rescan.
            val media = mediaOf(message.content)
            if (media == null) {
                skippedNonMedia++
                continue
            }
            mediaMessages++
            val partMeta = PartMeta.decodeCaption(media.caption)
            if (partMeta != null) {
                partMessages += PartMessage(
                    partMeta, message, media.file.id, media.thumbFileId,
                )
                continue
            }
            val captionMeta = FileMeta.decodeCaption(media.caption)
            if (captionMeta != null) captionMetaCount++
            val prev = existingByMessage[message.id]
            found.add(
                FileEntity(
                    chatId = chatId,
                    messageId = message.id,
                    name = captionMeta?.name ?: media.fileName,
                    sizeBytes = captionMeta?.sizeBytes ?: media.file.size,
                    sha256 = captionMeta?.sha256 ?: "",
                    mimeType = captionMeta?.mimeType ?: media.mimeType,
                    epochSeconds = captionMeta?.epochSeconds ?: message.date.toLong(),
                    tdFileId = media.file.id,
                    thumbTdFileId = media.thumbFileId,
                    localPath = prev?.localPath,
                    thumbPath = prev?.thumbPath?.takeIf { File(it).exists() }
                        ?: Thumbnails.existing(context, captionMeta?.sha256 ?: "")
                            ?.absolutePath,
                    durationSeconds = captionMeta?.durationSeconds
                        ?.takeIf { it > 0 } ?: media.durationSeconds
                        .takeIf { it > 0 } ?: prev?.durationSeconds ?: 0,
                    relativePath = captionMeta?.relativePath
                        ?: prev?.relativePath ?: "",
                    accountId = accountId,
                    // Message-specific: only this message's own
                    // previous row carries Trash state over.
                    // Caption marker wins (survives reinstall /
                    // new phone); local row is the fallback for
                    // captions written before the marker existed.
                    trashedAtMs = captionMeta?.trashedAtMs
                        ?.takeIf { it > 0 } ?: prev?.trashedAtMs ?: 0,
                    offline = prev?.offline ?: false,
                    savedUri = prev?.savedUri,
                ),
            )
        }
        // Split groups: many part messages, ONE gallery item. One
        // consistent generation is selected (same hash uploaded with
        // two thresholds must not merge); duplicate part messages
        // collapse to the earliest message per part index.
        val fileParts = mutableListOf<FilePartEntity>()
        for ((groupSha, group) in partMessages.groupBy { it.meta.groupSha256 }) {
            val chosen = SplitLogic.selectGeneration(
                group.map {
                    SplitLogic.PartCandidate(
                        partIndex = it.meta.partIndex,
                        totalParts = it.meta.totalParts,
                        totalSizeBytes = it.meta.totalSizeBytes,
                        partSizeBytes = it.meta.partSizeBytes,
                        messageId = it.message.id,
                    )
                },
            )
            if (chosen.isEmpty()) continue
            val chosenIds = chosen.map { it.messageId }.toSet()
            val byIndex = group.filter { it.message.id in chosenIds }
                .associateBy { it.meta.partIndex }
            val totalParts = chosen.first().totalParts
            val representative = byIndex[1]
                ?: byIndex.values.minByOrNull { it.meta.partIndex }!!
            val meta = representative.meta
            val prev = existingSplitByHash[groupSha]
                ?.takeIf { it.partCount == totalParts }
                ?: existingByMessage[representative.message.id]
                    ?.takeIf { it.partCount > 1 }
            // Incremental walk may see only the newest parts of a
            // split file; the previous row already represents the
            // whole file, so keep it instead of re-pointing the
            // row at a part message. Part rows still upsert below.
            val keepPrevSplitRow =
                mode == GalleryLogic.FolderScanMode.INCREMENTAL &&
                    byIndex.size < totalParts && prev != null
            if (keepPrevSplitRow) {
                val unionParts = (
                    dao.fileParts(accountId, chatId, groupSha)
                        .filter { it.totalParts == totalParts }
                        .map { it.partIndex } + byIndex.keys
                    ).toSet()
                found.add(
                    prev!!.copy(
                        partsPresent = maxOf(
                            prev.partsPresent, unionParts.size,
                        ),
                    ),
                )
            } else found.add(
                FileEntity(
                    chatId = chatId,
                    messageId = representative.message.id,
                    name = meta.name,
                    sizeBytes = meta.totalSizeBytes,
                    sha256 = meta.sha256,
                    mimeType = meta.mimeType,
                    epochSeconds = meta.epochSeconds,
                    tdFileId = representative.tdFileId,
                    thumbTdFileId = byIndex.values
                        .firstNotNullOfOrNull { it.thumbFileId.takeIf { id -> id != 0 } } ?: 0,
                    localPath = prev?.localPath,
                    thumbPath = prev?.thumbPath?.takeIf { File(it).exists() }
                        ?: Thumbnails.existing(context, groupSha)?.absolutePath,
                    durationSeconds = meta.durationSeconds.takeIf { it > 0 }
                        ?: prev?.durationSeconds ?: 0,
                    relativePath = meta.relativePath.ifBlank {
                        prev?.relativePath ?: ""
                    },
                    partCount = totalParts,
                    partsPresent = maxOf(byIndex.size, prev?.partsPresent ?: 0),
                    accountId = accountId,
                    trashedAtMs = meta.trashedAtMs.takeIf { it > 0 }
                        ?: prev?.trashedAtMs ?: 0,
                    offline = prev?.offline ?: false,
                    savedUri = prev?.savedUri,
                ),
            )
            byIndex.values.forEach { part ->
                fileParts += FilePartEntity(
                    chatId = chatId,
                    groupSha256 = groupSha,
                    partIndex = part.meta.partIndex,
                    totalParts = totalParts,
                    messageId = part.message.id,
                    tdFileId = part.tdFileId,
                    partSizeBytes = part.meta.partSizeBytes,
                    partSha256 = part.meta.partSha256,
                    accountId = accountId,
                )
            }
            if (!SplitLogic.isExactPartSet(byIndex.keys, totalParts)) {
                Diagnostics.log(
                    "folders",
                    "split group '${meta.name}' incomplete: " +
                        "${byIndex.size}/$totalParts parts",
                )
            }
        }
        if (accountId != accountStamp()) {
            Diagnostics.log(
                "folders",
                "scan of folder $chatId discarded: account switched",
            )
            return
        }
        // History pages overlap by one message; one row per message.
        val dedupedFound = found.distinctBy { it.messageId }
        // A scan NEVER shrinks the index. History can come back
        // incomplete (not loaded yet, connection dropped mid-walk),
        // and replacing with a partial result silently deletes
        // files from the Gallery and breaks backup dedup. Merge
        // instead: found rows upsert, existing rows the scan did
        // not see are kept. Explicit in-app delete/trash still
        // removes rows; only a file deleted outside the app can
        // linger until then, which is the safe direction.
        val foundIds = dedupedFound.map { it.messageId }.toSet()
        val foundSplitHashes = dedupedFound
            .filter { it.partCount > 1 && it.sha256.isNotBlank() }
            .map { it.sha256 }.toSet()
        val keptExisting = existing.filter {
            it.messageId !in foundIds &&
                !(it.partCount > 1 && it.sha256 in foundSplitHashes)
        }
        if (dedupedFound.isNotEmpty()) dao.upsertFiles(dedupedFound)
        if (fileParts.isNotEmpty()) dao.upsertFileParts(fileParts)
        // A split item whose representative message changed must
        // not appear twice: drop the stale row for the same group.
        for (stale in existing) {
            if (stale.partCount > 1 && stale.sha256 in foundSplitHashes &&
                stale.messageId !in foundIds
            ) {
                dao.deleteFile(accountId, chatId, stale.messageId)
            }
        }
        val serverCount = runCatching {
            c.send(TdApi.GetChatMessageCount(chatId, null, null, false)).count
        }.getOrElse { -1 }
        recordScanGap(accountId, chatId, gap = !walk.complete)
        if (walk.complete) {
            recordScanState(
                accountId, chatId,
                newestMessageId = maxOf(
                    walk.newestMessageId, knownNewest,
                ),
                full = mode == GalleryLogic.FolderScanMode.FULL,
            )
        }
        Diagnostics.log(
            "folders",
            "scanned folder $chatId: mode=$mode " +
                "knownNewest=$knownNewest " +
                "tookMs=${System.currentTimeMillis() - scanStartedAt} " +
                "historyMessages=${walk.messages.size} " +
                "totalCount=${walk.totalCount} serverMessageCount=$serverCount " +
                "pages=${walk.pages} retries=${walk.retries} " +
                "media=$mediaMessages skippedNonMedia=$skippedNonMedia " +
                "captionMeta=$captionMetaCount splitParts=${partMessages.size} " +
                "foundFiles=${dedupedFound.size} " +
                "indexBefore=${existing.size} " +
                "indexAfter=${dedupedFound.size + keptExisting.size} " +
                "keptNotSeen=${keptExisting.size} complete=${walk.complete}",
        )
        if (!walk.complete) {
            // Found rows are merged above (index never shrinks),
            // but an incomplete walk must not report success:
            // auto-refresh retries and Auto Backup dedup must not
            // trust a partial index (duplicate-upload risk).
            throw IllegalStateException(
                "Folder history scan incomplete in folder $chatId: " +
                    "${walk.messages.size} of ${walk.totalCount} messages; " +
                    "index merged, not shrunk.",
            )
        }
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
        // Group by account+folder: entities from another account
        // must never be deleted through this account's client/index.
        for ((key, group) in entities.groupBy { it.accountId to it.chatId }) {
            val (accountId, chatId) = key
            if (accountId != accountStamp()) {
                Diagnostics.log(
                    "gallery",
                    "skipping ${group.size} file(s) from another account",
                )
                continue
            }
            val messageIds = ArrayList<Long>()
            // Part rows to remove for split files (message-specific).
            val partRows = ArrayList<Pair<String, Long>>()
            for (entity in group) {
                if (entity.partCount > 1) {
                    val parts = dao.fileParts(accountId, chatId, entity.sha256)
                        .filter { it.totalParts == entity.partCount }
                    if (parts.isNotEmpty()) {
                        messageIds += parts.map { it.messageId }
                        partRows += parts.map { entity.sha256 to it.messageId }
                    } else {
                        messageIds += entity.messageId
                    }
                } else {
                    messageIds += entity.messageId
                }
            }
            // ONLY the selected messages die. Same-hash duplicates
            // the user did not select stay (they are separate
            // copies); deleting them here made "delete this copy"
            // destroy every copy.
            try {
                for (chunk in messageIds.distinct().chunked(100)) {
                    client.send(
                        TdApi.DeleteMessages(chatId, chunk.toLongArray(), true),
                    )
                }
            } catch (e: TdException) {
                val flood = e.floodWaitSeconds ?: throw e
                throw IllegalStateException(
                    TransferLogic.floodWaitMessage("Deleting these files", flood),
                )
            }
            for (entity in group) {
                dao.deleteFile(accountId, chatId, entity.messageId)
                if (entity.sha256.isNotBlank()) {
                    dao.markBackupDeletedByHash(accountId, entity.sha256, chatId)
                }
                dao.markBackupDeletedByMessage(accountId, entity.messageId, chatId)
                deleted++
            }
            for ((groupSha, messageId) in partRows) {
                dao.deleteFilePart(accountId, chatId, groupSha, messageId)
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
            val parts = dao.fileParts(entity.accountId, entity.chatId, entity.sha256)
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
                    trashedAtMs = entity.trashedAtMs,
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
                trashedAtMs = entity.trashedAtMs,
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
        dao.renameFile(entity.accountId, entity.chatId, entity.messageId, clean)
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
        val parts = dao.fileParts(entity.accountId, entity.chatId, entity.sha256)
            .filter { it.totalParts == entity.partCount }
            .distinctBy { it.partIndex }
            .sortedBy { it.partIndex }
        // Exact indices 1..N before downloading anything: {1,2,4}
        // for a 3-part file is incomplete, not "3 parts present".
        if (!SplitLogic.isExactPartSet(parts.map { it.partIndex }, entity.partCount) ||
            (entity.sizeBytes > 0 &&
                parts.sumOf { it.partSizeBytes } != entity.sizeBytes)
        ) {
            lastDownloadError = "Only ${parts.size} of " +
                "${entity.partCount} parts are on Telegram so far; " +
                "download is possible after backup finishes the rest."
            Diagnostics.log(
                "download",
                "split file '${entity.name}' incomplete: " +
                    "indices ${parts.map { it.partIndex }} of ${entity.partCount}",
            )
            return null
        }
        // Parts (total = size) plus the joined output (another size)
        // coexist during the join.
        val needed = TransferLogic.downloadNeededBytes(
            entity.sizeBytes, entity.partCount,
        )
        val free = context.filesDir.usableSpace
        if (free < needed) {
            lastDownloadError = "Not enough free space: this file " +
                "needs about ${formatBytes(needed)} free while it " +
                "downloads and joins, but only ${formatBytes(free)} " +
                "is free. Free some space, then tap Download again."
            Diagnostics.log(
                "download",
                "not enough storage to restore '${entity.name}': " +
                    "need ~$needed bytes free, have $free",
            )
            return null
        }
        val partFiles = ArrayList<File>()
        var completedPartsBytes = 0L
        for (part in parts) {
            updateActiveDownload {
                it.copy(
                    phase = ActiveDownloadPhase.Downloading,
                    partIndex = part.partIndex,
                    partCount = entity.partCount,
                    doneBytes = completedPartsBytes,
                    totalBytes = entity.sizeBytes,
                    message = "Downloading part ${part.partIndex} " +
                        "of ${entity.partCount}…",
                )
            }
            val freshPartId = freshFileIds(
                entity.chatId, part.messageId, entity.accountId,
            )?.first ?: part.tdFileId
            val completedBefore = completedPartsBytes
            val file = downloadFileId(
                freshPartId,
                label = "${entity.name} (part ${part.partIndex}/" +
                    "${entity.partCount})",
                totalBytes = part.partSizeBytes,
                reportProgress = true,
                onProgress = { downloaded, _ ->
                    val overall = TransferLogic.splitDoneBytes(
                        completedBefore, downloaded, entity.sizeBytes,
                    )
                    updateActiveDownload {
                        it.copy(
                            phase = ActiveDownloadPhase.Downloading,
                            partIndex = part.partIndex,
                            partCount = entity.partCount,
                            doneBytes = overall,
                            totalBytes = entity.sizeBytes,
                            speedBps = downloadSpeedMeter.add(
                                System.currentTimeMillis(), overall,
                            ),
                        )
                    }
                },
            )
            val path = file?.local?.path
            if (path.isNullOrEmpty() || file.local?.isDownloadingCompleted != true) {
                if (lastDownloadError == null) {
                    lastDownloadError = "Part ${part.partIndex} of " +
                        "${entity.partCount} could not be downloaded."
                }
                Diagnostics.log("download", "part ${part.partIndex} download incomplete")
                return null
            }
            partFiles += File(path)
            completedPartsBytes += part.partSizeBytes
        }
        // Pause/Cancel tapped on the last part: do not start the
        // (long) join behind the user's back. Parts stay on the
        // phone, so Resume re-joins without re-downloading.
        if (!restoreDownloading &&
            (downloadPauseRequested || downloadCancelRequested)
        ) {
            lastDownloadStoppedByUser = true
            lastDownloadError = if (downloadCancelRequested) {
                "Download cancelled."
            } else {
                "Download paused — tap Resume to continue."
            }
            return null
        }
        updateActiveDownload {
            it.copy(
                phase = ActiveDownloadPhase.Joining,
                partIndex = entity.partCount,
                doneBytes = entity.sizeBytes,
                totalBytes = entity.sizeBytes,
                speedBps = 0,
                message = "All parts downloaded — joining and " +
                    "verifying the original file…",
            )
        }
        val safeName = Phase3Logic.sanitizeDownloadName(entity.name)
        val downloadsDir = File(context.filesDir, "downloads").apply { mkdirs() }
        val output = Phase3Logic.safeChildFile(
            downloadsDir, "${entity.sha256.take(12)}-$safeName",
        ) ?: return null
        val ok = withContext(Dispatchers.IO) {
            SplitLogic.joinAndVerify(partFiles, output, entity.sha256)
        }
        if (ok) {
            // Only after a verified join may part copies go; on
            // failure they stay so a retry does not re-download GBs.
            parts.forEach { part ->
                runCatching { requireClient().send(TdApi.DeleteFile(part.tdFileId)) }
            }
        }
        if (!ok) {
            lastDownloadError = "The parts downloaded but the joined " +
                "file did not match the original (checksum), so it " +
                "was discarded. The parts stay on the phone — tap " +
                "Download to retry the join."
            Diagnostics.log(
                "download",
                "split join SHA-256 MISMATCH for '${entity.name}'; joined file deleted",
            )
            return null
        }
        dao.setLocalPath(entity.accountId, entity.chatId, entity.messageId, output.absolutePath)
        Diagnostics.log("download", "split file restored and verified: '${entity.name}'")
        return output.absolutePath
    }

    /**
     * Downloads one TDLib file to completion, or returns null when it
     * stalls (no progress for [DOWNLOAD_STALL_MS]) or cannot download.
     */
    private suspend fun downloadFileId(
        fileId: Int,
        label: String = "",
        totalBytes: Long = 0,
        reportProgress: Boolean = false,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): TdApi.File? {
        val client = requireClient()
        var file = try {
            client.send(TdApi.DownloadFile(fileId, 16, 0, 0, false))
        } catch (e: Exception) {
            // Stale file id / expired remote reference lands here
            // (TDLib error), not as a silent null.
            lastDownloadError = "Telegram said: ${e.message}"
            Diagnostics.log(
                "download",
                "DownloadFile failed fileId=$fileId label='$label' " +
                    "connection=${_connection.value}: ${e.message}",
            )
            return null
        }
        var lastSize = -1L
        var lastProgressAt = System.currentTimeMillis()
        while (file.local?.isDownloadingCompleted != true) {
            // Pause/Cancel stops the current file too, not only
            // the next one: a 337 MB video must not hold the job
            // hostage. TDLib keeps the partial download, so Resume
            // continues instead of starting over. Restore has its
            // own flags (its job loop owns the wait); every other
            // download uses the banner flags.
            val restoreStop = restoreDownloading &&
                (restorePauseRequested || restoreCancelRequested)
            val bannerStop = !restoreDownloading &&
                (downloadPauseRequested || downloadCancelRequested)
            if (reportProgress && (restoreStop || bannerStop)) {
                val cancelled = restoreCancelRequested ||
                    downloadCancelRequested
                lastDownloadStoppedByUser = true
                lastDownloadError = when {
                    restoreDownloading && cancelled ->
                        "Restore cancelled."
                    restoreDownloading -> "Restore paused."
                    cancelled -> "Download cancelled."
                    else ->
                        "Download paused — tap Resume to continue."
                }
                runCatching {
                    client.send(TdApi.CancelDownloadFile(fileId, false))
                }
                return null
            }
            val downloaded = file.local?.downloadedSize ?: 0
            if (reportProgress) {
                _downloadBanner.value = DownloadBanner(
                    text = TransferLogic.downloadProgressMessage(
                        label, downloaded,
                        if (totalBytes > 0) totalBytes else file.size,
                    ),
                    reason = activeDownloadReason,
                )
                onProgress?.invoke(
                    downloaded,
                    if (totalBytes > 0) totalBytes else file.size,
                )
            }
            if (downloaded != lastSize) {
                lastSize = downloaded
                lastProgressAt = System.currentTimeMillis()
            } else if (System.currentTimeMillis() - lastProgressAt > DOWNLOAD_STALL_MS) {
                lastDownloadError =
                    "No data arrived for ${DOWNLOAD_STALL_MS / 1000} " +
                        "seconds (connection: ${_connection.value})."
                Diagnostics.log(
                    "download",
                    "download stalled at $downloaded/${file.size} bytes " +
                        "(fileId=$fileId label='$label' " +
                        "connection=${_connection.value}); cancelling",
                )
                runCatching { client.send(TdApi.CancelDownloadFile(fileId, false)) }
                return null
            }
            if (file.local?.canBeDownloaded == false &&
                file.local?.isDownloadingActive != true
            ) {
                lastDownloadError =
                    "Telegram would not start this download " +
                        "(file reference may have expired)."
                Diagnostics.log(
                    "download",
                    "file cannot be downloaded (fileId=$fileId " +
                        "label='$label' downloaded=$downloaded/" +
                        "${file.size} canBeDownloaded=" +
                        "${file.local?.canBeDownloaded} active=" +
                        "${file.local?.isDownloadingActive} " +
                        "connection=${_connection.value})",
                )
                return null
            }
            delay(500)
            file = try {
                client.send(TdApi.GetFile(fileId))
            } catch (e: Exception) {
                lastDownloadError = "Telegram said: ${e.message}"
                Diagnostics.log(
                    "download",
                    "GetFile failed fileId=$fileId label='$label': " +
                        "${e.message}",
                )
                return null
            }
        }
        return file
    }

    /**
     * Fresh file id from the message itself (1.0.2). The id stored
     * in Room at scan time goes stale — TDLib then refuses or
     * stalls the download while the thumbnail still shows, which
     * is exactly the reported "offline download failed + photo
     * opens blurry" pair. GetMessage refreshes the remote file
     * reference; the fresh ids are written back to the index.
     * Returns (mainId, thumbId) or null when the fetch fails
     * (caller falls back to the stored id).
     */
    private suspend fun freshFileIds(
        chatId: Long,
        messageId: Long,
        accountId: String,
    ): Pair<Int, Int>? {
        val message = withTimeoutOrNull(20_000) {
            runCatching {
                requireClient().send(TdApi.GetMessage(chatId, messageId))
            }.onFailure {
                Diagnostics.log(
                    "download",
                    "GetMessage failed chat=$chatId msg=$messageId " +
                        "connection=${_connection.value}: ${it.message}",
                )
            }.getOrNull()
        } ?: return null
        val media = mediaOf(message.content) ?: run {
            Diagnostics.log(
                "download",
                "message chat=$chatId msg=$messageId has no media",
            )
            return null
        }
        runCatching {
            dao.setTdFileIds(
                accountId, chatId, messageId,
                media.file.id, media.thumbFileId,
            )
        }
        return media.file.id to media.thumbFileId
    }

    /**
     * Downloads a file (or its thumbnail) and returns the local path.
     * Polls progress instead of one synchronous call: a stalled
     * download (dead network) fails after [DOWNLOAD_STALL_MS] with no
     * progress instead of spinning forever, and a completed download
     * is size- and SHA-256-verified before anyone calls it success.
     */
    suspend fun downloadToLocal(
        entity: FileEntity,
        thumbnail: Boolean = false,
        reason: String = "Downloading",
    ): String? {
        val key = "${entity.accountId}:${entity.chatId}:" +
            "${entity.messageId}:$thumbnail"
        return downloadMutex(key).withLock {
            downloadToLocalLocked(entity, thumbnail, reason)
        }
    }

    private suspend fun downloadToLocalLocked(
        entity: FileEntity,
        thumbnail: Boolean,
        reason: String,
    ): String? {
        if (!thumbnail) {
            // Banner ownership: this download is the active one,
            // with its reason and Pause/Cancel controls. A pause
            // requested for a previous file must not leak into it.
            activeDownloadEntity = entity
            activeDownloadReason = reason
            if (!offlineSyncRunning && !restoreDownloading) {
                downloadPauseRequested = false
                downloadCancelRequested = false
            }
            lastDownloadStoppedByUser = false
            if (pausedDownloadEntity?.chatId == entity.chatId &&
                pausedDownloadEntity?.messageId == entity.messageId
            ) {
                // Resuming this file (viewer Resume): the paused
                // banner entry is superseded by this run.
                pausedDownloadEntity = null
            }
            downloadSpeedMeter.reset()
            _activeDownload.value = ActiveDownloadState(
                chatId = entity.chatId,
                messageId = entity.messageId,
                fileName = entity.name,
                phase = ActiveDownloadPhase.Preparing,
                partCount = entity.partCount.coerceAtLeast(1),
                totalBytes = entity.sizeBytes,
                message = "Preparing download…",
            )
        }
        var result: String? = null
        try {
            result = downloadToLocalInner(entity, thumbnail, reason)
            return result
        } finally {
            if (!thumbnail) {
                // Capture before the flag reset below, or a cancel
                // would be misreported as a failure.
                val wasCancelled = downloadCancelRequested &&
                    lastDownloadStoppedByUser
                val pausedSingle = downloadPauseRequested &&
                    !downloadCancelRequested &&
                    lastDownloadStoppedByUser &&
                    !offlineSyncRunning && !restoreDownloading
                if (pausedSingle) {
                    // Keep the banner as Paused with Resume/Cancel;
                    // TDLib kept the partial file.
                    pausedDownloadEntity = entity
                    pausedDownloadReason = reason
                    _downloadBanner.value = DownloadBanner(
                        text = "Paused — '${entity.name}'",
                        reason = reason,
                        paused = true,
                    )
                } else {
                    if (!offlineSyncRunning && !restoreDownloading &&
                        _downloadBanner.value?.reason == reason
                    ) {
                        // Only our own banner: a Restore/offline
                        // job banner that replaced it mid-download
                        // belongs to that job, which clears it
                        // when it ends (1.0.13).
                        _downloadBanner.value = null
                    }
                    downloadPauseRequested = false
                    downloadCancelRequested = false
                }
                if (activeDownloadEntity == entity) {
                    activeDownloadEntity = null
                }
                // Terminal structured state for the viewer: saved
                // path on success, the real reason on failure, and
                // Paused/Cancelled never dressed up as failure.
                updateActiveDownload { current ->
                    if (current.chatId != entity.chatId ||
                        current.messageId != entity.messageId
                    ) {
                        current
                    } else if (result != null) {
                        current.copy(
                            phase = ActiveDownloadPhase.Done,
                            doneBytes = entity.sizeBytes,
                            speedBps = 0,
                            message = "Downloaded and verified.",
                            savedPath = result,
                        )
                    } else if (wasCancelled) {
                        current.copy(
                            phase = ActiveDownloadPhase.Cancelled,
                            speedBps = 0,
                            message = "Download cancelled. What " +
                                "already arrived stays on the phone.",
                        )
                    } else if (lastDownloadStoppedByUser) {
                        current.copy(
                            phase = ActiveDownloadPhase.Paused,
                            speedBps = 0,
                            message = "Paused — tap Resume to continue.",
                        )
                    } else {
                        current.copy(
                            phase = ActiveDownloadPhase.Failed,
                            speedBps = 0,
                            message = lastDownloadError
                                ?: "Download failed.",
                        )
                    }
                }
            }
        }
    }

    private suspend fun downloadToLocalInner(
        entity: FileEntity,
        thumbnail: Boolean,
        reason: String,
    ): String? {
        if (!thumbnail && entity.partCount > 1) {
            _downloadBanner.value = DownloadBanner(
                text = "Downloading '${entity.name}'…",
                reason = reason,
            )
            val joined = downloadSplitToLocal(entity)
            if (joined == null && lastDownloadError == null) {
                lastDownloadError =
                    "The parts could not be joined/verified."
            }
            return joined
        }
        // Offline: grid thumbnails must fail fast to the local cache /
        // phone-original path, not stall 90 s per cell downloading.
        if (thumbnail && !isConnected) return null
        val existingPath = if (thumbnail) entity.thumbPath else entity.localPath
        if (!existingPath.isNullOrEmpty()) {
            val existing = File(existingPath)
            val valid = withContext(Dispatchers.IO) {
                existing.exists() && existing.length() > 0 &&
                    (thumbnail || entity.sizeBytes <= 0 ||
                        existing.length() == entity.sizeBytes) &&
                    (thumbnail || entity.sha256.isBlank() ||
                        Hashing.sha256Hex(existing)
                            .equals(entity.sha256, ignoreCase = true))
            }
            if (valid) return existingPath
            Diagnostics.log(
                "download",
                "local copy of '${entity.name}' invalid " +
                    "(exists=${existing.exists()} " +
                    "len=${if (existing.exists()) existing.length() else -1} " +
                    "expected=${entity.sizeBytes}); re-downloading",
            )
        }
        val client = requireClient()
        if (!thumbnail) {
            lastDownloadError = null
            _downloadBanner.value = DownloadBanner(
                text = TransferLogic.downloadProgressMessage(
                    entity.name, 0, entity.sizeBytes,
                ),
                reason = reason,
            )
        }
        try {
            // Main file: always start from a fresh message fetch.
            // Thumbnail: stored id first (grid cells are many);
            // fresh id only as the retry when that fails fast.
            var fileId = if (thumbnail) {
                entity.thumbTdFileId
            } else {
                freshFileIds(
                    entity.chatId, entity.messageId, entity.accountId,
                )?.first ?: entity.tdFileId
            }
            if (fileId == 0) {
                if (!thumbnail) {
                    lastDownloadError =
                        "No Telegram file is recorded for this item."
                    Diagnostics.log(
                        "download",
                        "no file id for '${entity.name}' " +
                            "chat=${entity.chatId} msg=${entity.messageId}",
                    )
                }
                return null
            }
            var startedAt = System.currentTimeMillis()
            val progress: ((Long, Long) -> Unit)? = if (thumbnail) {
                null
            } else {
                { downloaded, total ->
                    updateActiveDownload {
                        it.copy(
                            phase = ActiveDownloadPhase.Downloading,
                            doneBytes = downloaded,
                            totalBytes = if (total > 0) {
                                total
                            } else {
                                entity.sizeBytes
                            },
                            speedBps = downloadSpeedMeter.add(
                                System.currentTimeMillis(), downloaded,
                            ),
                            message = "Downloading…",
                        )
                    }
                }
            }
            var file = downloadFileId(
                fileId,
                label = entity.name,
                totalBytes = if (thumbnail) 0 else entity.sizeBytes,
                reportProgress = !thumbnail,
                onProgress = progress,
            )
            if (file == null && !lastDownloadStoppedByUser &&
                System.currentTimeMillis() - startedAt < 20_000
            ) {
                // Fast failure = stale id / expired reference, not a
                // dead network (that stalls). Refresh from the
                // message once and retry with the fresh id. A user
                // Pause/Cancel is never retried behind their back.
                val fresh = freshFileIds(
                    entity.chatId, entity.messageId, entity.accountId,
                )
                val retryId = if (thumbnail) fresh?.second else fresh?.first
                if (retryId != null && retryId != 0 && retryId != fileId) {
                    Diagnostics.log(
                        "download",
                        "retrying '${entity.name}' with fresh " +
                            "fileId=$retryId (was $fileId)",
                    )
                    fileId = retryId
                    startedAt = System.currentTimeMillis()
                    file = downloadFileId(
                        fileId,
                        label = entity.name,
                        totalBytes = if (thumbnail) 0 else entity.sizeBytes,
                        reportProgress = !thumbnail,
                        onProgress = progress,
                    )
                }
            }
            if (file == null) {
                if (!thumbnail) {
                    Diagnostics.log(
                        "download",
                        "download FAILED '${entity.name}' " +
                            "fileId=$fileId size=${entity.sizeBytes} " +
                            "connection=${_connection.value} " +
                            "reason=$lastDownloadError",
                    )
                }
                return null
            }
            val path = file.local?.path
            if (path.isNullOrEmpty()) {
                if (!thumbnail) {
                    lastDownloadError =
                        "Download finished but no local file appeared."
                }
                Diagnostics.log(
                    "download",
                    "downloaded '${entity.name}' but path empty " +
                        "(fileId=$fileId)",
                )
                return null
            }
            if (!thumbnail) {
                val verified = withContext(Dispatchers.IO) {
                    val downloadedFile = File(path)
                    downloadedFile.exists() &&
                        (entity.sizeBytes <= 0 ||
                            downloadedFile.length() == entity.sizeBytes) &&
                        (entity.sha256.isBlank() ||
                            Hashing.sha256Hex(downloadedFile)
                                .equals(entity.sha256, ignoreCase = true))
                }
                if (!verified) {
                    lastDownloadError =
                        "The downloaded copy did not match the " +
                            "original (size/checksum), so it was discarded."
                    Diagnostics.log(
                        "download",
                        "download verification FAILED for " +
                            "'${entity.name}' len=${File(path).length()} " +
                            "expected=${entity.sizeBytes}; discarding",
                    )
                    runCatching { client.send(TdApi.DeleteFile(fileId)) }
                    return null
                }
                dao.setLocalPath(
                    entity.accountId, entity.chatId, entity.messageId, path,
                )
                lastDownloadError = null
                Diagnostics.log(
                    "download",
                    "download OK '${entity.name}' " +
                        "(${entity.sizeBytes} bytes)",
                )
            } else {
                dao.setThumbPath(
                    entity.accountId, entity.chatId, entity.messageId, path,
                )
            }
            return path
        } finally {
            // Banner lifecycle is owned by downloadToLocalLocked
            // (paused state must survive this return).
        }
    }

    // ---- Video streaming (partial download) ----

    /**
     * Snapshot of a file being downloaded for streaming playback.
     * The contiguous downloaded range is
     * [downloadOffset, downloadOffset + downloadedPrefixSize).
     * TDLib types stay in this layer; the player only sees this.
     */
    data class StreamInfo(
        val path: String?,
        val totalSize: Long,
        val downloadOffset: Long,
        val downloadedPrefixSize: Long,
        val completed: Boolean,
        val active: Boolean,
    ) {
        /** True when [position] can be read from disk right now. */
        fun canRead(position: Long): Boolean =
            path != null && (completed ||
                (position >= downloadOffset &&
                    position < downloadOffset + downloadedPrefixSize))
    }

    private fun streamInfoOf(file: TdApi.File): StreamInfo {
        val local = file.local
        return StreamInfo(
            path = local?.path?.takeIf { it.isNotEmpty() },
            totalSize = file.size,
            downloadOffset = local?.downloadOffset ?: 0,
            downloadedPrefixSize = local?.downloadedPrefixSize ?: 0,
            completed = local?.isDownloadingCompleted == true,
            active = local?.isDownloadingActive == true,
        )
    }

    /**
     * Starts (or moves) the partial download so bytes from [offset]
     * arrive first. Seeking calls this again with the new offset.
     */
    // Fresh id per streaming session (stored id goes stale, same
    // as full downloads); poll/cancel must use the same id.
    private val streamFileIds =
        java.util.concurrent.ConcurrentHashMap<String, Int>()

    suspend fun startStream(entity: FileEntity, offset: Long): StreamInfo {
        val key = "${entity.chatId}:${entity.messageId}"
        val fileId = if (offset == 0L) {
            freshFileIds(
                entity.chatId, entity.messageId, entity.accountId,
            )?.first ?: entity.tdFileId
        } else {
            streamFileIds[key] ?: entity.tdFileId
        }
        streamFileIds[key] = fileId
        val file = requireClient().send(
            TdApi.DownloadFile(fileId, 32, offset, 0, false),
        )
        return streamInfoOf(file)
    }

    /** Current partial-download state without changing the offset. */
    suspend fun pollStream(entity: FileEntity): StreamInfo {
        val fileId = streamFileIds["${entity.chatId}:${entity.messageId}"]
            ?: entity.tdFileId
        val file = requireClient().send(TdApi.GetFile(fileId))
        return streamInfoOf(file)
    }

    /** Stops a streaming download (player closed / seek abandoned). */
    fun cancelStream(entity: FileEntity) {
        val fileId = streamFileIds.remove(
            "${entity.chatId}:${entity.messageId}",
        ) ?: entity.tdFileId
        scope.launch {
            runCatching { requireClient().send(TdApi.CancelDownloadFile(fileId, false)) }
        }
    }

    /**
     * Called when streaming finished downloading the whole file:
     * record the local copy so later opens play instantly.
     */
    suspend fun onStreamCompleted(entity: FileEntity, path: String) {
        runCatching { dao.setLocalPath(entity.accountId, entity.chatId, entity.messageId, path) }
    }


    // ---- Phase 3: Trash, offline, covers, Restore All, share ----

    /**
     * Best-effort caption Trash marker so Trash survives reinstall /
     * a new phone (Restore All must not resurrect trashed files).
     * Local state is already updated; a failed edit only loses the
     * cross-device marker, never the local Trash entry.
     */
    private suspend fun editTrashCaption(entity: FileEntity, trashedAtMs: Long) {
        if (entity.sha256.isBlank()) return
        val client = runCatching { requireClient() }.getOrNull() ?: return
        runCatching {
            if (entity.partCount > 1) {
                val parts = dao.fileParts(
                    entity.accountId, entity.chatId, entity.sha256,
                ).distinctBy { it.partIndex }
                for (part in parts) {
                    val partMeta = PartMeta(
                        groupSha256 = entity.sha256,
                        partIndex = part.partIndex,
                        totalParts = entity.partCount,
                        name = entity.name,
                        totalSizeBytes = entity.sizeBytes,
                        sha256 = entity.sha256,
                        partSha256 = part.partSha256,
                        partSizeBytes = part.partSizeBytes,
                        epochSeconds = entity.epochSeconds,
                        mimeType = entity.mimeType,
                        durationSeconds = entity.durationSeconds,
                        relativePath = entity.relativePath,
                        trashedAtMs = trashedAtMs,
                    )
                    client.send(
                        TdApi.EditMessageCaption(
                            entity.chatId, part.messageId, null,
                            TdApi.FormattedText(
                                partMeta.encodeCaption(), emptyArray(),
                            ),
                            false,
                        ),
                    )
                }
            } else {
                val meta = FileMeta(
                    name = entity.name,
                    sizeBytes = entity.sizeBytes,
                    sha256 = entity.sha256,
                    epochSeconds = entity.epochSeconds,
                    mimeType = entity.mimeType,
                    durationSeconds = entity.durationSeconds,
                    relativePath = entity.relativePath,
                    trashedAtMs = trashedAtMs,
                )
                client.send(
                    TdApi.EditMessageCaption(
                        entity.chatId, entity.messageId, null,
                        TdApi.FormattedText(
                            meta.encodeCaption(), emptyArray(),
                        ),
                        false,
                    ),
                )
            }
        }.onFailure {
            Diagnostics.log(
                "trash", "caption marker failed: ${it.message}",
            )
        }
    }

    /** Moves files to Trash (Telegram messages stay for 30 days). */
    suspend fun trashFiles(entities: List<FileEntity>) {
        val now = System.currentTimeMillis()
        for (entity in entities) {
            dao.setTrashedAt(entity.accountId, entity.chatId, entity.messageId, now)
            editTrashCaption(entity, now)
            // Tombstone now, so Auto Backup does not re-upload a file
            // sitting in Trash. Restoring clears the tombstone.
            if (entity.sha256.isNotBlank()) {
                dao.markBackupDeletedByHash(
                    entity.accountId, entity.sha256, entity.chatId,
                )
            }
            dao.markBackupDeletedByMessage(
                entity.accountId, entity.messageId, entity.chatId,
            )
        }
        Diagnostics.log("trash", "moved ${entities.size} file(s) to Trash")
    }

    suspend fun restoreFromTrash(entities: List<FileEntity>) {
        for (entity in entities) {
            dao.setTrashedAt(entity.accountId, entity.chatId, entity.messageId, 0)
            editTrashCaption(entity, 0)
            dao.clearBackupTombstoneByMessage(
                entity.accountId, entity.messageId, entity.chatId,
            )
            // The file is back: its backup row is DONE again, so a
            // later permanent delete / re-backup behaves correctly
            // instead of the tombstone blocking it forever.
            if (entity.sha256.isNotBlank()) {
                dao.clearBackupTombstone(
                    entity.accountId, entity.sha256, entity.chatId,
                )
            }
        }
        Diagnostics.log("trash", "restored ${entities.size} file(s) from Trash")
    }

    /** Permanently deletes Trash items past the 30-day retention. */
    suspend fun purgeExpiredTrash(): Int {
        val now = System.currentTimeMillis()
        val expired = dao.trashFilesForAccount(accountStamp())
            .filter { Phase3Logic.trashExpired(it.trashedAtMs, now) }
        if (expired.isEmpty()) return 0
        // deleteFiles is selected-message-specific, so expiring one
        // copy never destroys a same-hash duplicate that is live.
        val deleted = runCatching { deleteFiles(expired) }.getOrDefault(0)
        Diagnostics.log("trash", "purged $deleted expired Trash file(s)")
        return deleted
    }

    /**
     * Marks one file offline (downloads it) or online-only (deletes
     * the local copy). The tap itself is the consent, so this
     * download starts at once on any network. Returns false when
     * the download failed; the offline flag stays set and the
     * background sync retries later under the 1.0.5 policy
     * (Wi-Fi / consent prompt, never silent mobile data).
     */
    suspend fun setFileOffline(entity: FileEntity, offline: Boolean): Boolean {
        dao.setFileOffline(entity.accountId, entity.chatId, entity.messageId, offline)
        return if (offline) {
            val path = runCatching {
                downloadToLocal(entity, reason = "For offline use")
            }
                .onFailure {
                    lastDownloadError = it.message
                    Diagnostics.log(
                        "offline",
                        "offline download '${entity.name}' threw: " +
                            "${it.message}",
                    )
                }
                .getOrNull()
            // One honest message only, from the ViewModel (with a
            // Retry button). The old code also set the red
            // "Problem" banner here, so the user saw the same
            // failure twice (screenshot, 1.0.1).
            path != null
        } else {
            // Free the local copy; the Telegram copy stays.
            entity.localPath?.takeIf { it.isNotBlank() }?.let { path ->
                withContext(Dispatchers.IO) { runCatching { File(path).delete() } }
            }
            dao.setLocalPath(entity.accountId, entity.chatId, entity.messageId, "")
            true
        }
    }

    /**
     * Folder offline on: download every live file, reporting how
     * many failed. Folder offline off: clear the flag AND delete
     * the local copies (previously copies stayed forever). Returns
     * the number of files that failed.
     */
    suspend fun setFolderOffline(folder: FolderEntity, offline: Boolean): Int {
        dao.setFolderOffline(folder.accountId, folder.chatId, offline)
        val files = dao.filesInFolder(folder.accountId, folder.chatId)
            .filter { it.trashedAtMs == 0L }
        var failures = 0
        // Explicit tap = consent for this run; banner Pause/Cancel
        // control it like the sync job (shared flags, and a sync
        // trigger meanwhile correctly finds a job already running).
        val jobControlled = offline && !offlineSyncRunning
        if (jobControlled) {
            offlineSyncRunning = true
            offlineSyncPauseRequested = false
            offlineSyncCancelRequested = false
        }
        try {
        for ((index, file) in files.withIndex()) {
            dao.setFileOffline(file.accountId, file.chatId, file.messageId, offline)
            if (offline) {
                if (jobControlled &&
                    !awaitOfflineSyncControl(index, files.size)
                ) {
                    failures += files.size - index
                    break
                }
                _restoreProgress.value =
                    "Making '${folder.name}' available offline: ${file.name}"
                val reason = "Folder '${folder.name}' for offline " +
                    "use (${index + 1} of ${files.size})"
                var path = runCatching {
                    downloadToLocal(file, reason = reason)
                }.getOrNull()
                while (path == null && jobControlled &&
                    offlineSyncPauseRequested &&
                    !offlineSyncCancelRequested
                ) {
                    if (!awaitOfflineSyncControl(index, files.size)) {
                        break
                    }
                    path = runCatching {
                        downloadToLocal(file, reason = reason)
                    }.getOrNull()
                }
                if (jobControlled && offlineSyncCancelRequested) {
                    failures += files.size - index
                    break
                }
                if (path == null) failures++
            } else {
                file.localPath?.takeIf { it.isNotBlank() }?.let { path ->
                    val deleted = withContext(Dispatchers.IO) {
                        runCatching { File(path).delete() }.getOrDefault(false)
                    }
                    if (!deleted && File(path).exists()) failures++
                }
                dao.setLocalPath(file.accountId, file.chatId, file.messageId, "")
            }
        }
        } finally {
            if (jobControlled) {
                offlineSyncRunning = false
                offlineSyncPauseRequested = false
                offlineSyncCancelRequested = false
                clearDownloadBanner(
                    TransferLogic.BannerOwner.FolderOffline,
                )
                downloadPauseRequested = false
                downloadCancelRequested = false
            }
        }
        _restoreProgress.value = null
        if (failures > 0) {
            Diagnostics.log(
                "offline",
                "folder '${folder.name}' offline=$offline failures=$failures",
            )
        }
        return failures
    }

    /**
     * Offline-marked files whose local copy is missing or the
     * wrong size. Size is verified here; downloadToLocal
     * additionally SHA-256-verifies before calling a copy good, so
     * a same-size corrupt copy is caught on open and re-downloaded
     * then (that open is a user tap, so it needs no consent).
     */
    private suspend fun pendingOfflineFiles(): List<FileEntity> {
        val accountId = accountStamp()
        val pending = ArrayList<FileEntity>()
        for (folder in dao.foldersForAccount(accountId)) {
            val files = dao.filesInFolder(accountId, folder.chatId)
                .filter {
                    it.trashedAtMs == 0L && (it.offline || folder.offline)
                }
            for (file in files) {
                val local = file.localPath?.takeIf { it.isNotBlank() }
                    ?.let { File(it) }
                val sizeOk = local != null && local.exists() &&
                    local.length() > 0 &&
                    (file.sizeBytes <= 0 ||
                        local.length() == file.sizeBytes)
                if (!sizeOk) pending += file
            }
        }
        _offlinePending.value =
            OfflineSyncLogic.pendingOf(pending.map { it.sizeBytes })
        return pending
    }

    /** Recompute the pending count/size for Settings; no download. */
    suspend fun refreshOfflinePending() {
        runCatching { pendingOfflineFiles() }
    }

    private fun offlinePromptKey(pending: OfflinePending): String =
        "${accountStamp()}:${pending.count}:${pending.totalBytes}"

    /**
     * Background offline-copy sync (1.0.5 policy). Triggered at
     * login and when the connection returns, but it no longer
     * downloads silently: Wi-Fi only by default, mobile data (or
     * Ask mode) shows a consent prompt with the pending count and
     * size, Off never downloads in the background. Explicit
     * consent via [confirmOfflineSyncDownload] always downloads.
     *
     * The 1.0.4 backfill that marked already-downloaded files
     * offline is gone: the Offline list already counts a recorded
     * local path (RestoreLogic.isOfflineAvailable), and marking
     * the flag turned a file the user never asked to keep offline
     * into a download obligation if its private copy was purged.
     */
    suspend fun syncOfflineFiles(userConsented: Boolean = false) {
        if (offlineSyncRunning) return
        offlineSyncRunning = true
        try {
            val pending = pendingOfflineFiles()
            if (pending.isEmpty()) {
                _offlineSyncPrompt.value = null
                return
            }
            val summary =
                OfflineSyncLogic.pendingOf(pending.map { it.sizeBytes })
            val mode = offlineSyncSettings.mode.value
            val (isWifi, isMobile) =
                app.televault.backup.BackupScheduler
                    .currentTransports(context)
            val action = if (userConsented) {
                OfflineSyncAction.Download
            } else {
                OfflineSyncLogic.decide(
                    mode, isWifi, isMobile, pending.size,
                )
            }
            Diagnostics.log(
                "offline",
                "sync check: ${pending.size} file(s), " +
                    "${summary.totalBytes} bytes, mode=$mode " +
                    "wifi=$isWifi mobile=$isMobile " +
                    "consented=$userConsented -> $action",
            )
            when (action) {
                OfflineSyncAction.Download -> {
                    _offlineSyncPrompt.value = null
                    runOfflineSync(pending)
                }
                OfflineSyncAction.AskUser -> {
                    if (offlinePromptDismissedKey !=
                        offlinePromptKey(summary)
                    ) {
                        _offlineSyncPrompt.value = OfflineSyncPrompt(
                            pending = summary,
                            message = OfflineSyncLogic.promptMessage(
                                summary,
                                onMobile = isMobile && !isWifi,
                            ),
                        )
                    }
                }
                OfflineSyncAction.Disabled ->
                    _offlineSyncPrompt.value = null
                OfflineSyncAction.WaitForNetwork,
                OfflineSyncAction.NothingPending -> Unit
            }
        } finally {
            offlineSyncRunning = false
            offlineSyncPauseRequested = false
            offlineSyncCancelRequested = false
        }
    }

    /** "Download now" on the consent prompt / Settings. */
    fun confirmOfflineSyncDownload() {
        _offlineSyncPrompt.value = null
        offlinePromptDismissedKey = null
        scope.launch {
            // A just-finished run may still be unwinding; consent
            // must not be dropped at the running guard.
            while (offlineSyncRunning) delay(200)
            runCatching { syncOfflineFiles(userConsented = true) }
        }
    }

    /** "Later" on the consent prompt: do not nag for this set. */
    fun dismissOfflineSyncPrompt() {
        _offlineSyncPrompt.value?.let {
            offlinePromptDismissedKey = offlinePromptKey(it.pending)
        }
        _offlineSyncPrompt.value = null
    }

    /** Settings changed the mode: re-check under the new policy. */
    fun onOfflineSyncModeChanged() {
        offlinePromptDismissedKey = null
        if (offlineSyncSettings.mode.value ==
            OfflineSyncMode.Off
        ) {
            _offlineSyncPrompt.value = null
            return
        }
        scope.launch {
            while (offlineSyncRunning) delay(200)
            runCatching { syncOfflineFiles() }
        }
    }

    /**
     * The consented / Wi-Fi download run. Banner shows the reason
     * and count; Pause stops the current file and waits, Resume
     * continues (partial kept), Cancel stops and keeps what
     * landed. Failures are reported with a Retry prompt, never
     * silently retried on mobile data.
     */
    private suspend fun runOfflineSync(pending: List<FileEntity>) {
        offlineSyncPauseRequested = false
        offlineSyncCancelRequested = false
        var failed = 0
        var done = 0
        var cancelled = false
        try {
        for ((index, file) in pending.withIndex()) {
            if (!awaitOfflineSyncControl(index, pending.size)) break
            val reason = "For offline use " +
                "(${index + 1} of ${pending.size})"
            _downloadBanner.value = DownloadBanner(
                text = "Downloading '${file.name}'…",
                reason = reason,
            )
            var path = runCatching {
                downloadToLocal(file, reason = reason)
            }.getOrNull()
            // Paused mid-file: wait, then retry the same file —
            // TDLib kept the partial download.
            while (path == null && offlineSyncPauseRequested &&
                !offlineSyncCancelRequested
            ) {
                if (!awaitOfflineSyncControl(index, pending.size)) {
                    break
                }
                path = runCatching {
                    downloadToLocal(file, reason = reason)
                }.getOrNull()
            }
            if (offlineSyncCancelRequested) break
            if (path == null) {
                failed++
                Diagnostics.log(
                    "offline",
                    "offline download '${file.name}' failed: " +
                        "$lastDownloadError",
                )
            } else {
                done++
            }
        }
        } finally {
            // The banner goes when the job ends, however it ends
            // (1.0.13): an exception mid-run once could leave the
            // last file's "Downloading…" up forever.
            cancelled = offlineSyncCancelRequested
            clearDownloadBanner(
                TransferLogic.BannerOwner.OfflineSync,
            )
            downloadPauseRequested = false
            downloadCancelRequested = false
        }
        val remaining = runCatching { pendingOfflineFiles() }
            .getOrDefault(emptyList())
        Diagnostics.log(
            "offline",
            "sync run done: $done downloaded, $failed failed, " +
                "cancelled=$cancelled, " +
                "${remaining.size} still pending",
        )
        if (cancelled) {
            // Respect the cancel for this pending set; Settings
            // "Download now" can still start it explicitly.
            if (remaining.isNotEmpty()) {
                offlinePromptDismissedKey = offlinePromptKey(
                    OfflineSyncLogic.pendingOf(
                        remaining.map { it.sizeBytes },
                    ),
                )
            }
        } else if (failed > 0 && remaining.isNotEmpty()) {
            val summary = OfflineSyncLogic.pendingOf(
                remaining.map { it.sizeBytes },
            )
            val (wifiNow, mobileNow) =
                app.televault.backup.BackupScheduler
                    .currentTransports(context)
            _offlineSyncPrompt.value = OfflineSyncPrompt(
                pending = summary,
                message = OfflineSyncLogic.failureMessage(
                    failed, pending.size,
                ) + " " + OfflineSyncLogic.promptMessage(
                    summary, onMobile = mobileNow && !wifiNow,
                ),
            )
        }
    }

    /** Waits out a Pause (banner shows Paused); false on Cancel. */
    private suspend fun awaitOfflineSyncControl(
        index: Int,
        total: Int,
    ): Boolean {
        if (offlineSyncPauseRequested &&
            !offlineSyncCancelRequested
        ) {
            _downloadBanner.value = DownloadBanner(
                text = "Offline downloads paused " +
                    "(file ${index + 1} of $total)",
                reason = "For offline use",
                paused = true,
            )
            while (offlineSyncPauseRequested &&
                !offlineSyncCancelRequested
            ) {
                delay(300)
            }
            if (!offlineSyncCancelRequested) {
                // Resume: the next downloadToLocal must not see a
                // stale banner-pause flag and stop itself.
                downloadPauseRequested = false
            }
        }
        return !offlineSyncCancelRequested
    }

    /**
     * Restore All: rebuild the folder list from the Registry and
     * rescan every folder into the index. With [downloadAll], also
     * download every file — by default straight to the phone's
     * gallery / public folders (Pictures/TeleVault,
     * Movies/TeleVault, Download/TeleVault) so the files are
     * reachable from the gallery and file manager, or into the
     * app's private offline copy when [destination] says so.
     *
     * Pause stops the current download and waits; Resume continues
     * (finished files are skipped); Cancel stops and keeps what
     * already landed. The end message counts saved / already-there
     * / failed honestly and names the destination folders.
     */
    suspend fun restoreAll(
        downloadAll: Boolean,
        destination: RestoreDestination = RestoreDestination.Gallery,
    ) {
        if (_restoreState.value?.isRunning == true) return
        restorePauseRequested = false
        restoreCancelRequested = false
        var scanFailures = 0
        try {
            setRestoreState(
                RestoreState(
                    phase = RestorePhase.Scanning,
                    message = "Reading your folder list from Telegram…",
                    destination = destination,
                    downloadAll = downloadAll,
                ),
            )
            foldersLoaded = false
            foldersScanned = false
            ensureFoldersLoaded()
            val accountId = accountStamp()
            val folders = dao.foldersForAccount(accountId)
            for ((index, folder) in folders.withIndex()) {
                if (!awaitRestoreControl()) break
                setRestoreState(
                    RestoreState(
                        phase = RestorePhase.Scanning,
                        message = "Restoring ${folder.name} " +
                            "(${index + 1}/${folders.size})…",
                        destination = destination,
                        downloadAll = downloadAll,
                    ),
                )
                runCatching {
                    scanFolder(
                        folder.chatId,
                        GalleryLogic.FolderScanMode.FULL,
                    )
                }.onFailure {
                    scanFailures++
                    Diagnostics.log(
                        "restore",
                        "scan ${folder.name} failed: ${it.message}",
                    )
                }
            }
            foldersScanned = scanFailures == 0 &&
                !restoreCancelRequested
            if (folders.isEmpty()) {
                setRestoreState(
                    RestoreState(
                        phase = RestorePhase.Finished,
                        message = "Restore finished: no folders " +
                            "found in your Registry.",
                        destination = destination,
                        downloadAll = downloadAll,
                    ),
                )
                return
            }
            if (!downloadAll) {
                val cancelled = restoreCancelRequested
                setRestoreState(
                    RestoreState(
                        phase = if (cancelled) {
                            RestorePhase.Cancelled
                        } else {
                            RestorePhase.Finished
                        },
                        message = when {
                            cancelled ->
                                "Restore cancelled. Run Restore " +
                                    "index again to finish."
                            scanFailures > 0 ->
                                "Index restored, but $scanFailures " +
                                    "of ${folders.size} folder(s) " +
                                    "could not be scanned. Check " +
                                    "connection and run Restore again."
                            else ->
                                "Restore complete: ${folders.size} " +
                                    "folder(s) are back in the index."
                        },
                        destination = destination,
                        downloadAll = false,
                    ),
                )
                return
            }

            // Files an earlier restore already downloaded show in
            // Offline files via their recorded local path and are
            // skipped below, not re-fetched. (1.0.5: no backfill
            // marking them offline — that created a background
            // download obligation the user never asked for.)
            val folderNameByChat = folders.associate {
                it.chatId to it.name
            }
            val all = folders.flatMap {
                dao.filesInFolder(accountId, it.chatId)
            }.filter { it.trashedAtMs == 0L }
            val totalBytes = all.sumOf { it.sizeBytes }
            // Space check before a multi-GB run starts: gallery
            // restore holds the private download AND the public
            // copy, so it needs roughly twice the size of files
            // that are not already saved/local.
            val freeBytes = runCatching {
                android.os.StatFs(
                    android.os.Environment
                        .getExternalStorageDirectory().absolutePath,
                ).availableBytes
            }.getOrDefault(Long.MAX_VALUE)
            setRestoreState(
                RestoreState(
                    phase = RestorePhase.Scanning,
                    message = "Found ${all.size} file(s) " +
                        "(${formatBytes(totalBytes)}). " +
                        "Checking free space…",
                    destination = destination,
                    downloadAll = true,
                    totalFiles = all.size,
                    totalBytes = totalBytes,
                ),
            )
            var neededBytes = 0L
            for (file in all) {
                val alreadySaved = destination ==
                    RestoreDestination.Gallery &&
                    withContext(Dispatchers.IO) {
                        GallerySaver.verifySaved(
                            context, file.savedUri, file.sizeBytes,
                        )
                    }
                if (alreadySaved) continue
                val localOk = file.localPath
                    ?.takeIf { it.isNotBlank() }
                    ?.let { File(it) }
                    ?.let {
                        it.exists() &&
                            (file.sizeBytes <= 0 ||
                                it.length() == file.sizeBytes)
                    } == true
                neededBytes += when {
                    destination == RestoreDestination.AppOffline ->
                        if (localOk) 0 else file.sizeBytes
                    localOk -> file.sizeBytes
                    else -> file.sizeBytes * 2
                }
            }
            if (neededBytes > freeBytes) {
                setRestoreState(
                    RestoreState(
                        phase = RestorePhase.Failed,
                        message = "Index restored, but downloading " +
                            "needs about ${formatBytes(neededBytes)} " +
                            "free and this phone has " +
                            "${formatBytes(freeBytes)}. Free some " +
                            "space and run Restore again — finished " +
                            "files are skipped.",
                        destination = destination,
                        downloadAll = true,
                        totalFiles = all.size,
                        totalBytes = totalBytes,
                    ),
                )
                return
            }

            var saved = 0
            var skipped = 0
            var failed = 0
            var doneBytes = 0L
            var index = 0
            while (index < all.size) {
                if (!awaitRestoreControl(
                        totalFiles = all.size,
                        doneFiles = saved,
                        skippedFiles = skipped,
                        failedFiles = failed,
                        totalBytes = totalBytes,
                        doneBytes = doneBytes,
                        destination = destination,
                    )
                ) {
                    break
                }
                val file = all[index]
                // The banner names the file being dealt with now,
                // even when it turns out already-there and no
                // download overwrites the previous file's line
                // (1.0.13). The download poll replaces this with
                // live progress; the job's finally clears it.
                _downloadBanner.value = DownloadBanner(
                    text = "Restore: file ${index + 1} of " +
                        "${all.size} — '${file.name}'",
                    reason = "Restore download",
                )
                setRestoreState(
                    RestoreState(
                        phase = RestorePhase.Downloading,
                        message = "Downloading ${file.name} " +
                            "(${index + 1}/${all.size}) — " +
                            "${formatBytes(doneBytes)} of " +
                            "${formatBytes(totalBytes)}",
                        destination = destination,
                        downloadAll = true,
                        totalFiles = all.size,
                        doneFiles = saved,
                        skippedFiles = skipped,
                        failedFiles = failed,
                        totalBytes = totalBytes,
                        doneBytes = doneBytes,
                        currentName = file.name,
                    ),
                )
                val outcome = restoreOneFile(
                    file,
                    folderNameByChat[file.chatId],
                    destination,
                )
                // Paused mid-file: the download was interrupted on
                // purpose; wait, then retry the same file.
                if (outcome == RestoreOne.PausedRetry) {
                    continue
                }
                when (outcome) {
                    RestoreOne.Saved -> saved++
                    RestoreOne.AlreadyThere -> skipped++
                    RestoreOne.Failed -> failed++
                    RestoreOne.PausedRetry -> Unit
                }
                doneBytes += file.sizeBytes
                index++
            }
            val cancelled = restoreCancelRequested
            val summary = RestoreLogic.summary(
                cancelled = cancelled,
                destination = destination,
                total = all.size,
                saved = saved,
                skipped = skipped,
                failed = failed,
                scanFailures = scanFailures,
            )
            setRestoreState(
                RestoreState(
                    phase = when {
                        cancelled -> RestorePhase.Cancelled
                        failed > 0 || scanFailures > 0 ->
                            RestorePhase.Failed
                        else -> RestorePhase.Finished
                    },
                    message = summary,
                    destination = destination,
                    downloadAll = true,
                    totalFiles = all.size,
                    doneFiles = saved,
                    skippedFiles = skipped,
                    failedFiles = failed,
                    totalBytes = totalBytes,
                    doneBytes = doneBytes,
                ),
            )
            Diagnostics.log("restore", summary)
        } catch (e: Exception) {
            setRestoreState(
                RestoreState(
                    phase = RestorePhase.Failed,
                    message = "Restore failed: ${e.message}",
                    destination = destination,
                    downloadAll = downloadAll,
                ),
            )
        } finally {
            restoreDownloading = false
            restorePauseRequested = false
            restoreCancelRequested = false
            // Finished, failed or cancelled: the Restore banner
            // leaves with the job (1.0.13). Per-file downloads do
            // not clear it mid-job, and nothing else did — the
            // last file's "Downloading…" sat over the Restore
            // screen after "Restore complete".
            clearDownloadBanner(TransferLogic.BannerOwner.Restore)
        }
    }

    private enum class RestoreOne {
        Saved, AlreadyThere, Failed, PausedRetry,
    }

    /**
     * Waits while paused (showing the Paused state); returns false
     * when the job was cancelled and the caller must stop.
     */
    private suspend fun awaitRestoreControl(
        totalFiles: Int = 0,
        doneFiles: Int = 0,
        skippedFiles: Int = 0,
        failedFiles: Int = 0,
        totalBytes: Long = 0,
        doneBytes: Long = 0,
        destination: RestoreDestination = RestoreDestination.Gallery,
    ): Boolean {
        while (restorePauseRequested && !restoreCancelRequested) {
            // The banner must agree with the job: paused, with
            // Resume — not still "Downloading…" with Pause
            // (1.0.13).
            if (_downloadBanner.value?.paused != true ||
                _downloadBanner.value?.reason != "Restore download"
            ) {
                _downloadBanner.value = DownloadBanner(
                    text = "Restore paused — tap Resume to continue.",
                    reason = "Restore download",
                    paused = true,
                )
            }
            val prev = _restoreState.value
            setRestoreState(
                RestoreState(
                    phase = RestorePhase.Paused,
                    message = if (totalFiles > 0) {
                        "Paused — $doneFiles saved, " +
                            "$skippedFiles already there, " +
                            "$failedFiles failed of $totalFiles. " +
                            "Tap Resume to continue."
                    } else {
                        "Paused. Tap Resume to continue."
                    },
                    destination = destination,
                    downloadAll = prev?.downloadAll ?: true,
                    totalFiles = totalFiles,
                    doneFiles = doneFiles,
                    skippedFiles = skippedFiles,
                    failedFiles = failedFiles,
                    totalBytes = totalBytes,
                    doneBytes = doneBytes,
                    currentName = prev?.currentName ?: "",
                ),
            )
            delay(400)
        }
        return !restoreCancelRequested
    }

    /** One file of a restore run; never throws. */
    private suspend fun restoreOneFile(
        file: FileEntity,
        folderName: String?,
        destination: RestoreDestination,
    ): RestoreOne {
        if (destination == RestoreDestination.Gallery) {
            val already = withContext(Dispatchers.IO) {
                GallerySaver.verifySaved(
                    context, file.savedUri, file.sizeBytes,
                )
            }
            if (already) {
                return RestoreOne.AlreadyThere
            }
        } else {
            val local = file.localPath?.takeIf { it.isNotBlank() }
                ?.let { File(it) }
            if (local != null && local.exists() &&
                (file.sizeBytes <= 0 ||
                    local.length() == file.sizeBytes)
            ) {
                return RestoreOne.AlreadyThere
            }
        }
        restoreDownloading = true
        val path = try {
            runCatching {
                downloadToLocal(file, reason = "Restore download")
            }.getOrNull()
        } finally {
            restoreDownloading = false
        }
        if (path == null) {
            return if (restorePauseRequested &&
                !restoreCancelRequested
            ) {
                RestoreOne.PausedRetry
            } else if (restoreCancelRequested) {
                // Counted by the loop as handled; the summary says
                // cancelled, and a re-run picks this file up again.
                RestoreOne.Failed
            } else {
                Diagnostics.log(
                    "restore",
                    "download failed '${file.name}': " +
                        "$lastDownloadError",
                )
                RestoreOne.Failed
            }
        }
        // The recorded local path alone puts it in Offline files
        // (isOfflineAvailable). Deliberately NOT marked offline:
        // restore was consent to save it now, not a standing
        // background re-download obligation (1.0.5).
        if (destination == RestoreDestination.AppOffline) {
            return RestoreOne.Saved
        }
        _downloadBanner.value = DownloadBanner(
            text = "Saving '${file.name}' to the gallery…",
            reason = "Restore download",
        )
        return runCatching {
            val outcome = withContext(Dispatchers.IO) {
                GallerySaver.save(context, File(path), file, folderName)
            }
            dao.setSavedUri(
                file.accountId, file.chatId, file.messageId,
                outcome.uri,
            )
            if (outcome.alreadyThere) {
                RestoreOne.AlreadyThere
            } else {
                RestoreOne.Saved
            }
        }.getOrElse {
            Diagnostics.log(
                "restore",
                "gallery save failed '${file.name}': ${it.message}",
            )
            RestoreOne.Failed
        }
    }

    /**
     * "Save to gallery" for one file (viewer / offline menu):
     * downloads if needed (split files are joined first), then
     * copies to Pictures/Movies/Download TeleVault folder.
     * Returns a message naming exactly where it landed.
     */
    suspend fun saveFileToPhone(
        file: FileEntity,
        folderName: String?,
    ): String {
        val already = withContext(Dispatchers.IO) {
            GallerySaver.verifySaved(
                context, file.savedUri, file.sizeBytes,
            )
        }
        val kind = app.televault.core.mediaKindOf(
            file.mimeType, file.name,
        )
        val dir = RestoreLogic.relativeDirFor(
            kind, folderName, file.relativePath,
        )
        if (already) {
            return "'${file.name}' is already in $dir."
        }
        val path = downloadToLocal(
            file, reason = "Saving to phone folders",
        ) ?: throw IllegalStateException(
                lastDownloadError
                    ?: "Download failed. Check connection.",
            )
        val outcome = withContext(Dispatchers.IO) {
            GallerySaver.save(context, File(path), file, folderName)
        }
        dao.setSavedUri(
            file.accountId, file.chatId, file.messageId, outcome.uri,
        )
        return if (outcome.alreadyThere) {
            "'${file.name}' is already in ${outcome.displayPath}."
        } else {
            "Saved to ${outcome.displayPath} — open it from the " +
                "gallery or file manager."
        }
    }

    /** Contacts matching [query] (empty query lists recent contacts). */
    suspend fun searchContacts(query: String): List<ShareTarget> {
        val client = requireClient()
        val users = client.send(TdApi.SearchContacts(query.trim(), 50))
        return users.userIds.toList().mapNotNull { userId ->
            val user = runCatching { client.send(TdApi.GetUser(userId)) }.getOrNull()
                ?: return@mapNotNull null
            if (user.type !is TdApi.UserTypeRegular) return@mapNotNull null
            ShareTarget(
                userId = user.id,
                displayName = listOf(user.firstName, user.lastName)
                    .filter { it.isNotBlank() }.joinToString(" ")
                    .ifBlank { "Telegram user" },
                username = user.usernames?.activeUsernames?.firstOrNull() ?: "",
            )
        }
    }

    private suspend fun privateChatIdForUser(userId: Long): Long =
        requireClient().send(TdApi.CreatePrivateChat(userId, false)).id

    /**
     * Shares files into a friend's Telegram chat as copies (caption
     * metadata kept, so their TeleVault indexes them correctly).
     * Split files send every part in order; an incomplete split
     * file is a FAILURE (not counted, not partially sent as if it
     * were the whole file). Returns how many files were sent.
     */
    suspend fun shareFilesToUser(entities: List<FileEntity>, userId: Long): Int {
        val client = requireClient()
        val targetChatId = privateChatIdForUser(userId)
        var sent = 0
        var failed = 0
        for (entity in entities) {
            if (entity.accountId != accountStamp()) {
                failed++
                continue
            }
            val messageIds: List<Long> = if (entity.partCount > 1) {
                val parts = dao.fileParts(
                    entity.accountId, entity.chatId, entity.sha256,
                ).filter { it.totalParts == entity.partCount }
                    .distinctBy { it.partIndex }
                    .sortedBy { it.partIndex }
                if (!SplitLogic.isExactPartSet(
                        parts.map { it.partIndex }, entity.partCount,
                    )
                ) {
                    Diagnostics.log(
                        "share",
                        "split file '${entity.name}' incomplete " +
                            "(${parts.size}/${entity.partCount}); not shared",
                    )
                    failed++
                    continue
                }
                parts.map { it.messageId }
            } else {
                listOf(entity.messageId)
            }
            val ok = runCatching {
                for (chunk in messageIds.distinct().chunked(100)) {
                    client.send(
                        TdApi.ForwardMessages(
                            targetChatId, null, entity.chatId,
                            chunk.toLongArray(), null, true, false,
                        ),
                    )
                }
            }.isSuccess
            if (ok) sent++ else failed++
        }
        Diagnostics.log("share", "shared $sent file(s) to user $userId, $failed failed")
        if (failed > 0) {
            _fatalError.value =
                "$failed file(s) could not be shared (incomplete split " +
                    "file or Telegram error). $sent file(s) were sent."
        }
        return sent
    }

    /** Creates (or returns) an invite link for a folder channel. */
    suspend fun folderInviteLink(folder: FolderEntity): String {
        val client = requireClient()
        val existing = runCatching {
            client.send(
                TdApi.GetChatInviteLinks(
                    folder.chatId, _me.value?.userId ?: 0, false, 0, "", 10,
                ),
            )
        }.getOrNull()
        existing?.inviteLinks?.firstOrNull { !it.isRevoked }?.let {
            dao.setFolderShared(folder.accountId, folder.chatId, true)
            return it.inviteLink
        }
        val created = client.send(
            TdApi.CreateChatInviteLink(
                folder.chatId, "TeleVault share", 0, 0, false,
            ),
        )
        dao.setFolderShared(folder.accountId, folder.chatId, true)
        return created.inviteLink
    }

    suspend fun revokeFolderInvite(folder: FolderEntity, link: String): Boolean {
        val result = runCatching {
            requireClient().send(TdApi.RevokeChatInviteLink(folder.chatId, link))
        }
        if (result.isSuccess) {
            dao.setFolderShared(folder.accountId, folder.chatId, false)
        }
        return result.isSuccess
    }

    private suspend fun supergroupIdOf(chatId: Long): Long {
        val chat = requireClient().send(TdApi.GetChat(chatId))
        val type = chat.type as? TdApi.ChatTypeSupergroup
            ?: throw IllegalStateException("Folder is not a channel")
        return type.supergroupId
    }

    suspend fun listFolderMembers(folder: FolderEntity): List<FolderMember> {
        val client = requireClient()
        val members = client.send(
            TdApi.GetSupergroupMembers(
                supergroupIdOf(folder.chatId),
                TdApi.SupergroupMembersFilterRecent(), 0, 100,
            ),
        )
        return members.members.mapNotNull { member ->
            val userId = (member.memberId as? TdApi.MessageSenderUser)?.userId
                ?: return@mapNotNull null
            val user = runCatching { client.send(TdApi.GetUser(userId)) }.getOrNull()
            FolderMember(
                userId = userId,
                displayName = user?.let {
                    listOf(it.firstName, it.lastName)
                        .filter { part -> part.isNotBlank() }.joinToString(" ")
                }?.ifBlank { "Telegram user" } ?: "Telegram user",
                role = when (member.status) {
                    is TdApi.ChatMemberStatusCreator -> "Owner"
                    is TdApi.ChatMemberStatusAdministrator -> "Can upload"
                    else -> "View only"
                },
            )
        }
    }

    /**
     * Adds a friend to a folder channel. View-only = plain subscriber;
     * can-upload = administrator limited to posting (no delete/invite/
     * manage rights).
     */
    suspend fun addFolderMember(folder: FolderEntity, userId: Long, canPost: Boolean) {
        val client = requireClient()
        client.send(TdApi.AddChatMember(folder.chatId, userId, 0))
        if (canPost) {
            val rights = TdApi.ChatAdministratorRights(
                false, false, true, false, false, false, false, false,
                false, false, false, false, false, false, false, false,
                false, false,
            )
            client.send(
                TdApi.SetChatMemberStatus(
                    folder.chatId,
                    TdApi.MessageSenderUser(userId),
                    TdApi.ChatMemberStatusAdministrator(true, rights),
                ),
            )
        }
        dao.setFolderShared(folder.accountId, folder.chatId, true)
        Diagnostics.log("share", "added member $userId to folder '${folder.name}'")
    }

    /** Removes a friend's access to a folder channel (ban + unban). */
    suspend fun removeFolderMember(folder: FolderEntity, userId: Long) {
        val client = requireClient()
        client.send(
            TdApi.SetChatMemberStatus(
                folder.chatId,
                TdApi.MessageSenderUser(userId),
                TdApi.ChatMemberStatusBanned(0),
            ),
        )
        // Unban so they could be re-added later; access is already cut.
        runCatching {
            client.send(
                TdApi.SetChatMemberStatus(
                    folder.chatId,
                    TdApi.MessageSenderUser(userId),
                    TdApi.ChatMemberStatusLeft(),
                ),
            )
        }
        Diagnostics.log("share", "removed member $userId from folder '${folder.name}'")
    }

    // ---- Phase 4 Vault: generic encrypted-blob transport ----
    // Everything here moves opaque bytes/text. Captions are short
    // codes ("tvv1:item:<id>"), file names are random .bin names;
    // real names/metadata live only inside the encrypted blob and
    // the encrypted manifest. Nothing Vault-related is indexed as a
    // gallery file (indexOnSent = false) and Vault channels are
    // never adopted as folders (see ensureFolderKnown).

    /** Innocuous Vault channel title, derived so Registry stays stable. */
    fun vaultChannelTitle(chatId: Long): String =
        "TV-" + (chatId.hashCode().toUInt().toString(16).padStart(8, '0'))

    data class VaultMessage(
        val messageId: Long,
        val caption: String?,
        val text: String?,
        val tdFileId: Int,
        val fileSize: Long,
        val dateEpochSeconds: Long,
    )

    /** Creates a private Vault channel with a random-looking title. */
    suspend fun createVaultChannel(): Long {
        val title = "TV-" + java.util.UUID.randomUUID().toString()
            .replace("-", "").take(8)
        var attempt = 0
        while (true) {
            try {
                val chat = createPrivateChannel(title, "")
                Diagnostics.log("vault", "created vault channel id=${chat.id}")
                return chat.id
            } catch (e: TdException) {
                val flood = e.floodWaitSeconds ?: throw e
                attempt++
                waitWithCountdown(
                    "Creating the Vault", flood, attempt = attempt,
                )
            }
        }
    }

    /** Sends/edits the Vault key-header text message. Returns its id. */
    suspend fun sendVaultText(
        chatId: Long,
        text: String,
        editMessageId: Long = 0,
    ): Long {
        val client = requireClient()
        val content = TdApi.InputMessageText(
            TdApi.FormattedText(text, emptyArray()), null, true,
        )
        if (editMessageId != 0L) {
            val edited = runCatching {
                client.send(TdApi.EditMessageText(chatId, editMessageId, null, content))
            }.getOrNull()
            if (edited != null) return edited.id
        }
        return client.send(
            TdApi.SendMessage(chatId, null, null, null, null, content),
        ).id
    }

    /** Whole Vault channel history, newest first. */
    suspend fun vaultHistory(chatId: Long): List<VaultMessage> {
        requireClient()
        val out = ArrayList<VaultMessage>()
        val walk = fetchAllHistory(chatId)
        run {
            for (message in walk.messages) {
                val media = mediaOf(message.content)
                out += VaultMessage(
                    messageId = message.id,
                    caption = media?.caption,
                    text = (message.content as? TdApi.MessageText)?.text?.text,
                    tdFileId = media?.file?.id ?: 0,
                    fileSize = media?.file?.size ?: 0,
                    dateEpochSeconds = message.date.toLong(),
                )
            }
        }
        Diagnostics.log(
            "vault",
            "vault history $chatId: messages=${walk.messages.size} " +
                "totalCount=${walk.totalCount} pages=${walk.pages}",
        )
        return out
    }

    /**
     * Uploads one encrypted blob with a code caption. Pause/resume/
     * flood handling come from the normal transfer slot. Returns the
     * sent message, or null on failure/cancel.
     */
    suspend fun uploadVaultBlob(
        file: File,
        chatId: Long,
        caption: String,
    ): UploadedFile? {
        val sha = withContext(Dispatchers.IO) { Hashing.sha256Hex(file) }
        val meta = FileMeta(
            name = file.name,
            sizeBytes = file.length(),
            sha256 = sha,
            epochSeconds = System.currentTimeMillis() / 1000,
            mimeType = "application/octet-stream",
        )
        val outcome = uploadAndAwait(
            file, meta, chatId,
            captionOverride = caption,
            indexOnSent = false,
        )
        if (outcome != UploadOutcome.Success) return null
        return _lastUpload.value?.takeIf {
            it.chatId == chatId && it.meta.sha256 == sha
        }
    }

    /** Downloads one Vault blob to a local file, hash-verified if given. */
    suspend fun downloadVaultBlob(
        tdFileId: Int,
        expectedSha256: String = "",
    ): File? {
        if (tdFileId == 0) return null
        val file = downloadFileId(tdFileId) ?: return null
        val path = file.local?.path
        if (path.isNullOrEmpty()) return null
        val local = File(path)
        if (expectedSha256.isNotBlank()) {
            val ok = withContext(Dispatchers.IO) {
                local.exists() &&
                    Hashing.sha256Hex(local).equals(expectedSha256, true)
            }
            if (!ok) {
                Diagnostics.log("vault", "blob hash mismatch; discarding")
                runCatching { requireClient().send(TdApi.DeleteFile(tdFileId)) }
                return null
            }
        }
        return local
    }

    suspend fun deleteVaultMessages(chatId: Long, messageIds: List<Long>) {
        if (messageIds.isEmpty()) return
        val client = requireClient()
        try {
            for (chunk in messageIds.distinct().chunked(100)) {
                client.send(TdApi.DeleteMessages(chatId, chunk.toLongArray(), true))
            }
        } catch (e: TdException) {
            val flood = e.floodWaitSeconds ?: throw e
            throw IllegalStateException(
                TransferLogic.floodWaitMessage("Deleting Vault files", flood),
            )
        }
    }

    /** Re-persists the Registry (folders + Vault channels). */
    suspend fun persistRegistryNow() = persistRegistryFromDb()

    companion object {
        const val TEST_CHANNEL_TITLE = "TeleVault: Phase0 Test"
        const val APP_VERSION = "1.0.5"
        const val SEND_TIMEOUT_MS = 300_000L
        const val BUSY_WAIT_TIMEOUT_MS = 30 * 60_000L
        const val DOWNLOAD_STALL_MS = 90_000L
        // 1.0.1: incremental auto refresh is seconds of work.
        // The old 10-minute timeout (x3 whole-scan retries) is
        // what left "Refreshing…" on screen indefinitely on a
        // 3000-file account. Bound the whole auto scan and each
        // folder inside it; on timeout the pill says the files
        // shown are from the last scan instead of spinning.
        const val AUTO_REFRESH_SCAN_TIMEOUT_MS = 120_000L
        const val AUTO_REFRESH_FOLDER_TIMEOUT_MS = 15_000L
    }
}
