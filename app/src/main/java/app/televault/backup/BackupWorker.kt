package app.televault.backup

import android.content.Context
import app.televault.core.GalleryLogic
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import app.televault.core.AppForeground
import app.televault.core.BackupLogic
import app.televault.core.Phase3Logic
import app.televault.core.Diagnostics
import app.televault.core.FileMeta
import app.televault.core.MediaKind
import app.televault.core.SplitLogic
import app.televault.core.TransferLogic
import app.televault.data.AccountScope
import app.televault.data.BackupFolderEntity
import app.televault.data.BackupItemEntity
import app.televault.data.BackupItemState
import app.televault.data.BackupPartEntity
import app.televault.data.BackupSettingsStore
import app.televault.data.CredentialResolver
import app.televault.data.IndexDb
import app.televault.data.AccountStore
import app.televault.data.SecretStore
import app.televault.media.Thumbnails
import app.televault.td.AuthState
import app.televault.td.FloodWaitInterruptedException
import app.televault.td.RepositoryProvider
import app.televault.td.TelegramRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * One Auto Backup run: scan MediaStore -> merge into Room -> upload the
 * pending queue one file at a time into per-source-folder channels.
 *
 * Durability: queue state is in Room, upload bytes resume through TDLib's
 * preliminary upload, and WorkManager reschedules after app kill / phone
 * restart. A run that cannot proceed (no permission, not logged in, wrong
 * network) stops safely and is retried at the next window — never crashes,
 * never uploads on a network the user did not choose.
 */
class BackupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    @Volatile private var currentPartName: String = ""
    @Volatile private var currentBaseBytes: Long = 0

    /** Telegram user id Auto Backup uploads into (the backup-target account). */
    @Volatile private var accountId: String = "default"

    /** Slot this run backs up (its own account), captured at start. */
    @Volatile private var targetSlot: String = ""

    /**
     * True when this worker started the Telegram client itself
     * (app closed, another account due). The session is closed
     * again afterwards so the UI never wakes up on the wrong
     * account; if the user opens the app mid-run, that account
     * becomes the active one instead (they are looking at it).
     */
    @Volatile private var selfStartedSession: Boolean = false
    @Volatile private var restoreSlot: String = ""

    /** This run's account slot from input; legacy work has none. */
    private val slotId: String
        get() = inputData.getString(BackupScheduler.INPUT_SLOT)
            ?.takeIf { it.isNotBlank() }
            ?: AccountStore.backupTargetSlot(applicationContext)

    /**
     * True when the running client no longer belongs to the backup
     * target account (user switched account mid-run). Checked
     * before every item and every folder creation: backup must
     * never upload into whichever account is now active.
     */
    private fun accountSwitched(repository: TelegramRepository): Boolean =
        (targetSlot.isNotEmpty() && repository.activeSlot.value != targetSlot) ||
            repository.accountStamp() != accountId

    private val manual: Boolean
        get() = inputData.getBoolean(BackupScheduler.INPUT_MANUAL, false)

    /** True for the wake-up run at a flood-wait expiry (1.0.14). */
    private val floodWake: Boolean
        get() = inputData.getBoolean(BackupScheduler.INPUT_FLOOD_WAKE, false)

    /**
     * True when this run scheduled a flood wake-up that must
     * survive it (the run ends to wait, or is killed): the normal
     * finish path must not cancel that wake-up.
     */
    @Volatile private var floodWakeScheduled = false

    /** Flood seconds detected outside the upload slot, if any. */
    @Volatile private var detectedFloodSeconds: Int? = null

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo(BackupProgress.state.value)

    private fun foregroundInfo(state: BackupProgressState): ForegroundInfo {
        val notification = BackupNotifications.progressNotification(applicationContext, state)
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(
                BackupNotifications.PROGRESS_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(BackupNotifications.PROGRESS_NOTIFICATION_ID, notification)
        }
    }

    /**
     * Retry a transient blocker, but not forever: exponential/linear
     * backoff on the periodic work was one way a daily backup stayed
     * silent for days. After a few attempts this run ends and the
     * watchdog/foreground due-check queues a fresh one, with the
     * reason recorded either way.
     */
    private fun retryOrGiveUp(
        settingsStore: app.televault.data.BackupSettingsStore,
        reason: String,
        retryable: Boolean = true,
    ): Result {
        // A flood limit outside the upload slot (scan, folder
        // read): schedule the wake-up at its expiry and end this
        // run honestly instead of burning WorkManager retries
        // against a limit Telegram already timed (1.0.14).
        val flood = TransferLogic.floodWaitSeconds(reason)
        if (flood != null && !BackupProgress.pauseRequested.get() &&
            !BackupProgress.cancelRequested.get() &&
            !settingsStore.refresh().paused
        ) {
            val waitSeconds = TransferLogic.retryDelaySeconds(flood, 1)
            val resumeAtMs = TransferLogic.floodResumeAtMs(
                System.currentTimeMillis(), waitSeconds,
            )
            floodWakeScheduled = true
            BackupProgress.update {
                it.copy(floodResumeAtMs = resumeAtMs, message = reason)
            }
            BackupScheduler.scheduleFloodWake(
                applicationContext, slotId,
                TransferLogic.floodWakeDelayMs(
                    resumeAtMs, System.currentTimeMillis(),
                ),
                manual,
            )
            settingsStore.recordAttempt(
                "Telegram rate limit. Backup continues automatically " +
                    "in ${TransferLogic.formatWait(waitSeconds)}; " +
                    "no need to tap anything.",
            )
            Diagnostics.log(
                "backup",
                "flood wait ${flood}s outside upload; wake scheduled, " +
                    "queue kept",
            )
            return Result.success()
        }
        Diagnostics.log(
            "backup",
            "attempt ended: $reason (runAttemptCount=$runAttemptCount, manual=$manual)",
        )
        settingsStore.recordAttempt(reason)
        if (retryable && runAttemptCount < MAX_WORK_RETRIES) {
            // Still queued (WorkManager retry): keep the dedup
            // record so due-checks do not stack a second run.
            BackupScheduler.markQueued(applicationContext, slotId, manual)
        }
        return if (!retryable || runAttemptCount >= MAX_WORK_RETRIES) {
            Diagnostics.log(
                "backup",
                "giving up this work request after $runAttemptCount retries; " +
                    "watchdog/foreground due-check will queue a fresh run",
            )
            Result.success()
        } else {
            Result.retry()
        }
    }

    override suspend fun doWork(): Result {
        // This run belongs to one account slot; its settings,
        // counts and uploads are that account's alone (1.0.11).
        targetSlot = slotId
        if (!BackupProgress.tryAcquireRun()) {
            // Another account's backup is running: queue behind it
            // via WorkManager retry, one account after another.
            // Not recorded as this account's attempt — it did not
            // fail, it is simply waiting its turn.
            Diagnostics.log(
                "backup",
                "backup for $slotId waiting: another account's run " +
                    "is active; retrying later",
            )
            BackupScheduler.markQueued(applicationContext, slotId, manual)
            return if (floodWake) {
                // The original run is still alive in this process
                // (counting the flood wait down itself) or another
                // account is running: keep checking with backoff,
                // no cap. When that run finishes normally it
                // cancels this wake-up; if it is killed, this
                // wake-up is what finishes the queue (1.0.14).
                Result.retry()
            } else if (runAttemptCount >= MAX_WORK_RETRIES) {
                // Give up this request; the watchdog/foreground
                // due-check queues a fresh one for this account.
                BackupScheduler.clearQueued(applicationContext, slotId)
                Result.success()
            } else {
                Result.retry()
            }
        }
        BackupScheduler.clearQueued(applicationContext, slotId)
        // Guard released in finally below, whatever happens: a leaked
        // guard would silently skip every later backup in this process.
        val settingsStore =
            BackupSettingsStore.get(applicationContext, slotId)
        val settings = try {
            settingsStore.refresh()
        } catch (e: Exception) {
            BackupProgress.releaseRun()
            throw e
        }
        if (!settings.enabled && !manual) {
            Diagnostics.log("backup", "attempt ended: auto backup is off")
            settingsStore.recordAttempt("Auto Backup is off.")
            BackupProgress.releaseRun()
            return Result.success()
        }
        if (settings.paused && (!manual || floodWake)) {
            // User paused Auto Backup; that survives restarts until
            // they resume (or tap Back up now, which is manual).
            // A flood wake-up is NOT a user tap (1.0.14): it never
            // resumes a backup the user paused during the wait.
            Diagnostics.log("backup", "paused by user; skipping run")
            settingsStore.recordAttempt("Paused by you; tap Resume to continue backup.")
            BackupProgress.releaseRun()
            return Result.success()
        }
        BackupProgress.cancelRequested.set(false)
        BackupProgress.pauseRequested.set(false)
        BackupProgress.update {
            BackupProgressState(
                running = true,
                slotId = slotId,
                message = "Preparing backup…",
                manual = manual,
            )
        }
        try {
            val result = runBackup(settingsStore)
            if (!floodWakeScheduled) {
                // Finished in-process: a pending flood wake-up
                // must not fire a second unscheduled pass later.
                BackupScheduler.cancelFloodWake(applicationContext, slotId)
            }
            return result
        } catch (e: CancellationException) {
            // Constraints lost (Wi-Fi/charging gone) or work cancelled:
            // pause the TDLib upload so it does not keep using the wrong
            // network. Only if the running transfer is this backup's file,
            // never a manual upload. State stays in Room for the next run.
            val repository = RepositoryProvider.get(applicationContext)
            if (repository.isBackupTransferActive()) {
                repository.pauseUpload()
            }
            Diagnostics.log("backup", "run cancelled; upload paused, state kept in Room")
            BackupScheduler.markQueued(applicationContext, slotId, manual)
            throw e
        } catch (e: Exception) {
            Diagnostics.log("backup", "run failed: ${e.message}")
            return retryOrGiveUp(
                settingsStore,
                "Backup attempt failed: ${e.message}. Will retry.",
            )
        } finally {
            if (selfStartedSession) {
                val repository = RepositoryProvider.get(applicationContext)
                if (AppForeground.isForeground) {
                    // User opened the app during this account's
                    // backup and is looking at it: adopt it as the
                    // active account instead of closing under them.
                    AccountStore.setActiveSlot(applicationContext, slotId)
                } else {
                    runCatching {
                        repository.closeBackupSession(restoreSlot)
                    }.onFailure {
                        Diagnostics.log(
                            "backup",
                            "closing backup session failed: ${it.message}",
                        )
                    }
                }
                selfStartedSession = false
            }
            BackupProgress.update {
                it.copy(
                    running = false, paused = false,
                    floodResumeAtMs = if (floodWakeScheduled) {
                        it.floodResumeAtMs
                    } else {
                        0
                    },
                )
            }
            BackupNotifications.clearProgress(applicationContext)
            BackupProgress.releaseRun()
        }
    }

    private suspend fun runBackup(settingsStore: BackupSettingsStore): Result {
        val context = applicationContext
        val settings = settingsStore.refresh()

        // Foreground service for long uploads; if Android refuses (started
        // from background without exemption), continue with a plain
        // progress notification instead of failing the backup.
        runCatching { setForeground(foregroundInfo(BackupProgress.state.value)) }
            .onFailure {
                Diagnostics.log("backup", "setForeground refused: ${it.message}")
                BackupNotifications.showProgress(context, BackupProgress.state.value)
            }

        if (BackupPermissions.mediaAccess(context) == MediaAccess.None) {
            val summary = "Backup waiting: photo/video permission not granted."
            Diagnostics.log("backup", summary)
            settingsStore.recordAttempt(summary)
            if (manual) BackupNotifications.showDone(context, summary)
            return Result.success()
        }

        val (isWifi, isMobile) = BackupScheduler.currentTransports(context)
        if (!BackupLogic.networkAllowed(settings.network, isWifi, isMobile)) {
            Diagnostics.log(
                "backup",
                "network does not match ${settings.network.label} " +
                    "(wifi=$isWifi mobile=$isMobile); waiting",
            )
            BackupProgress.update {
                it.copy(message = "Waiting for ${settings.network.label.lowercase()}…")
            }
            // Not a WorkManager retry: that would block the shared
            // queue (and another account's manual backup) behind a
            // run that cannot start. Due-checks requeue it.
            return retryOrGiveUp(
                settingsStore,
                "Waiting for ${settings.network.label.lowercase()} " +
                    "(your network choice); backup starts when it is available.",
                retryable = false,
            )
        }

        // Per-account backup (1.0.11): this run uploads into its
        // own account. If the UI client is running a DIFFERENT
        // account, wait (honestly, in this account's own status)
        // instead of switching under the user; when the app is
        // closed the worker starts this account's session itself.
        // A manual Back up now is tapped inside this account, so
        // it always matches and starts at once.
        val targetSlot = slotId
        this.targetSlot = targetSlot
        val repository0 = RepositoryProvider.get(context)
        if (repository0.isStarted && repository0.activeSlot.value != targetSlot) {
            val accounts = runCatching {
                IndexDb.get(context).dao().accounts()
            }.getOrDefault(emptyList())
            fun nameOf(slot: String) = accounts
                .firstOrNull { it.slotId == slot }?.displayName
                ?.takeIf { it.isNotBlank() } ?: "another account"
            val summary = "Backup waiting: TeleVault is open on " +
                "${nameOf(repository0.activeSlot.value)}. Backup for " +
                "${nameOf(targetSlot)} runs when you switch to that " +
                "account or close the app."
            Diagnostics.log("backup", summary)
            // End this request instead of retrying in the shared
            // queue: the old account's overdue run must never
            // block the current account's manual backup behind it
            // (the 2026-12-25 failure). Watchdog/foreground
            // due-checks requeue it; closing the app lets it run.
            return retryOrGiveUp(settingsStore, summary, retryable = false)
        }
        // Duplicate slot (same Telegram account added twice): never
        // run two configs into one account.
        val knownAccounts = runCatching {
            IndexDb.get(context).dao().accounts()
        }.getOrDefault(emptyList())
        if (targetSlot in Phase3Logic.duplicateSlots(
                knownAccounts.associate { it.slotId to it.userId },
            )
        ) {
            val summary = "Backup stopped: this Telegram account is " +
                "added twice in TeleVault. Remove the duplicate " +
                "account in Settings, then backup will run."
            Diagnostics.log("backup", summary)
            settingsStore.recordAttempt(summary)
            if (manual) BackupNotifications.showDone(context, summary)
            return Result.success()
        }
        val secretStore = SecretStore(context, targetSlot)
        val (credentials, _) = CredentialResolver.resolve(secretStore)
        if (credentials == null) {
            val summary = "Backup waiting: finish TeleVault setup first."
            settingsStore.recordAttempt(summary)
            return Result.success()
        }
        val repository = repository0
        if (!repository.isStarted) {
            selfStartedSession = true
            restoreSlot = AccountStore.activeSlot(context)
        }
        repository.start(credentials, targetSlot)
        when (val auth = repository.awaitAuthReady(AUTH_WAIT_MS)) {
            AuthState.Ready -> Unit
            AuthState.Starting, AuthState.WaitTdlibParameters -> {
                Diagnostics.log("backup", "TDLib not ready yet; retrying later")
                return retryOrGiveUp(
                    settingsStore,
                    "Telegram was not ready yet; backup will retry.",
                )
            }
            else -> {
                // Logged out / needs OTP etc.: stop safely, no retry loop.
                val summary = "Backup waiting: log in to TeleVault to resume backup."
                Diagnostics.log("backup", "$summary (auth=$auth)")
                settingsStore.recordAttempt(summary)
                if (manual) BackupNotifications.showDone(context, summary)
                return Result.success()
            }
        }

        accountId = repository.accountStamp()
        // First login of a duplicate slot is only recognisable now
        // that the real user id is known.
        val accountsNow = runCatching {
            IndexDb.get(context).dao().accounts()
        }.getOrDefault(emptyList())
        if (targetSlot in Phase3Logic.duplicateSlots(
                accountsNow.associate { it.slotId to it.userId },
            )
        ) {
            val summary = "Backup stopped: this Telegram account is " +
                "added twice in TeleVault. Remove the duplicate " +
                "account in Settings, then backup will run."
            Diagnostics.log("backup", summary)
            settingsStore.recordAttempt(summary)
            if (manual) BackupNotifications.showDone(context, summary)
            return Result.success()
        }
        val db = IndexDb.get(context)
        val dao = db.dao()
        repository.ensureFoldersLoaded()
        // Rebuild the hash index from Telegram caption metadata
        // before ANY dedup decision, fresh every run (0.5.2): the
        // once-per-process cache can predate files uploaded earlier
        // in this process or before an app update, and deciding
        // from it queued 4623 files again after 2000+ were already
        // backed up. A failed scan stops the run, never uploads
        // blind.
        BackupProgress.update {
            it.copy(message = "Checking Telegram for already backed up files…")
        }
        val scanResult = runCatching { repository.forceRescanAllFolders() }
        if (scanResult.isFailure) {
            val summary = "Backup waiting: could not read your Telegram " +
                "folders (${scanResult.exceptionOrNull()?.message}). Will retry."
            Diagnostics.log("backup", summary)
            return retryOrGiveUp(settingsStore, summary)
        }
        // A previous run may have been killed mid-file.
        dao.resetUploadingBackupItemsForAccount(accountId)
        if (manual) {
            // Manual run retries even items that exhausted auto-retries.
            val exhausted = dao.backupQueueForAccount(accountId).filter { it.attempts >= MAX_AUTO_ATTEMPTS }
            if (exhausted.isNotEmpty()) {
                dao.upsertBackupItems(
                    exhausted.map { it.copy(attempts = 0, updatedAtMs = System.currentTimeMillis()) },
                )
            }
        }

        BackupProgress.update { it.copy(message = "Scanning photos and videos…") }
        val runSettings = settingsStore.refresh()
        // Clean up junk queued by older versions (leaked app icons in
        // drawable-* folders etc.): drop those rows so they never upload
        // and the counts stop including them. The Telegram folder itself
        // is the user's to delete from Folders (see PHASE2_TEST cleanup).
        purgeJunkRows(dao, runSettings.includeSmallPhotos)
        val mediaScan = withContext(Dispatchers.IO) {
            MediaScanner.scanResult(context, runSettings.includeSmallPhotos)
        }
        val scannedAll = mediaScan.items
        // First run after this update: every current folder counts as
        // known. Afterwards, brand-new folders stay off until ticked.
        var effectiveSettings = runSettings
        // Only a complete scan may initialise the known-folder set:
        // a partial scan would mark unseen folders as brand-new
        // (and therefore excluded) forever after.
        if (effectiveSettings.knownSourceFolders == null && mediaScan.complete) {
            val allKeys = scannedAll.map { item -> item.folderKey }.toSet()
            effectiveSettings = settingsStore.update {
                it.copy(
                    knownSourceFolders = allKeys,
                    // A brand-new account starts with NO folder
                    // ticked: enabling backup must never upload the
                    // whole phone into a fresh account unasked.
                    // Legacy accounts that already ran keep their
                    // selection exactly as it was.
                    excludedSourceFolders = if (
                        it.lastRunFinishedMs == 0L &&
                        it.excludedSourceFolders.isEmpty()
                    ) {
                        allKeys
                    } else {
                        it.excludedSourceFolders
                    },
                )
            }
        }
        // Only source folders the user left ticked in Settings.
        val scanned = scannedAll.filter {
            BackupLogic.isSourceFolderSelected(
                it.folderKey,
                effectiveSettings.excludedSourceFolders,
                effectiveSettings.knownSourceFolders,
            )
        }
        // Ghost rows: files deleted/moved off the phone must not sit
        // in the queue failing forever. Only reconcile on full access
        // AND a complete scan: a failed MediaStore query returns
        // few/no items and must never delete the queued rows.
        if (mediaScan.complete &&
            BackupPermissions.mediaAccess(context) == MediaAccess.Full
        ) {
            val scannedKeys = scannedAll.map { it.mediaKey }.toSet()
            val ghosts = dao.backupQueueForAccount(accountId).filter { it.mediaKey !in scannedKeys }
            ghosts.forEach { dao.deleteBackupItemForAccount(accountId, it.mediaKey) }
            if (ghosts.isNotEmpty()) {
                Diagnostics.log(
                    "backup",
                    "removed ${ghosts.size} queue row(s) for files no longer on the phone",
                )
            }
        }
        if (scanned.size < scannedAll.size) {
            Diagnostics.log(
                "backup",
                "${scannedAll.size - scanned.size} item(s) in unticked folders skipped",
            )
        }
        mergeScan(dao, scanned)
        reverifyDoneItems(repository, dao, scannedAll.map { it.mediaKey }.toSet())
        // Pre-queue dedup (0.5.2): pending items whose known hash is
        // already in their target folder on Telegram (fresh caption
        // scan above) become DONE here, BEFORE the queue is counted
        // — already-backed-up files show as "already backed up",
        // never as thousands of files to upload again.
        val alreadyBackedUp = markAlreadyBackedUp(dao)

        val queue = dao.backupQueueForAccount(accountId).filter { item ->
            item.attempts < MAX_AUTO_ATTEMPTS &&
                BackupLogic.isSourceFolderSelected(
                    BackupLogic.sourceFolderKey(
                        item.volume,
                        item.bucketId,
                        runCatching { MediaKind.valueOf(item.kind) }
                            .getOrDefault(MediaKind.File),
                    ),
                    effectiveSettings.excludedSourceFolders,
                    effectiveSettings.knownSourceFolders,
                ) &&
                BackupLogic.shouldBackUp(
                    relativePath = null,
                    bucketName = item.bucketName,
                    kind = runCatching { MediaKind.valueOf(item.kind) }
                        .getOrDefault(MediaKind.File),
                    sizeBytes = item.sizeBytes,
                    includeSmallPhotos = runSettings.includeSmallPhotos,
                )
        }
        val exhaustedCount = dao.backupQueueForAccount(accountId).count { item ->
            item.attempts >= MAX_AUTO_ATTEMPTS &&
                BackupLogic.isSourceFolderSelected(
                    BackupLogic.sourceFolderKey(
                        item.volume,
                        item.bucketId,
                        runCatching { MediaKind.valueOf(item.kind) }
                            .getOrDefault(MediaKind.File),
                    ),
                    effectiveSettings.excludedSourceFolders,
                    effectiveSettings.knownSourceFolders,
                )
        }
        val partialAccess =
            BackupPermissions.mediaAccess(context) == MediaAccess.Partial
        BackupProgress.update {
            it.copy(
                totalToDo = queue.size,
                finishedThisRun = 0,
                alreadyBackedUp = alreadyBackedUp,
                message = when {
                    scanned.isEmpty() && scannedAll.isNotEmpty() ->
                        "No folders ticked for this account yet. " +
                            "Tick a folder in Settings > Auto Backup."
                    queue.isNotEmpty() -> "Backing up…"
                    exhaustedCount > 0 ->
                        "$exhaustedCount file(s) failed repeatedly. " +
                            "Tap Back up now to retry them."
                    partialAccess ->
                        "Selected photos/videos are backed up. " +
                            "Grant full photo/video access to back up everything."
                    else -> "Everything is backed up."
                },
            )
        }
        Diagnostics.log(
            "backup",
            "run started: ${queue.size} item(s) to do, " +
                "$alreadyBackedUp already backed up (manual=$manual)",
        )

        var uploaded = 0
        var duplicates = 0
        var failed = 0
        var retryableFailure = false
        var stoppedForNetwork = false
        var cancelled = false
        var busyStopped = false
        var accountSwitchedStop = false
        var pausedStop = false
        var floodStopped = false

        coroutineScope {
            val progressJob = launch { collectTransferProgress(repository) }
            val channelJob = launch { collectChannelOpStatus(repository) }
            try {
                for ((itemIndex, item) in queue.withIndex()) {
                    if (accountSwitched(repository)) {
                        Diagnostics.log(
                            "backup",
                            "account switched mid-run; stopping backup",
                        )
                        accountSwitchedStop = true
                        break
                    }
                    if (BackupProgress.cancelRequested.get()) {
                        cancelled = true
                        break
                    }
                    while (BackupProgress.pauseRequested.get() &&
                        !BackupProgress.cancelRequested.get()
                    ) {
                        BackupProgress.update { it.copy(paused = true, message = "Paused") }
                        BackupNotifications.showProgress(context, BackupProgress.state.value)
                        delay(1_000)
                    }
                    if (BackupProgress.cancelRequested.get()) {
                        cancelled = true
                        break
                    }
                    BackupProgress.update { it.copy(paused = false) }

                    // Re-read settings: user may change network/enabled mid-run.
                    val freshSettings = settingsStore.refresh()
                    if (!freshSettings.enabled && !manual) {
                        cancelled = true
                        break
                    }
                    // Folder unticked mid-run: stop uploading it now,
                    // not at the next run.
                    val itemFolderKey = BackupLogic.sourceFolderKey(
                        item.volume,
                        item.bucketId,
                        runCatching { MediaKind.valueOf(item.kind) }
                            .getOrDefault(MediaKind.File),
                    )
                    if (!BackupLogic.isSourceFolderSelected(
                            itemFolderKey,
                            freshSettings.excludedSourceFolders,
                            freshSettings.knownSourceFolders,
                        )
                    ) {
                        continue
                    }
                    val (wifiNow, mobileNow) = BackupScheduler.currentTransports(context)
                    if (!BackupLogic.networkAllowed(freshSettings.network, wifiNow, mobileNow)) {
                        Diagnostics.log("backup", "network changed mid-run; pausing run")
                        stoppedForNetwork = true
                        break
                    }

                    val outcome = processItem(repository, dao, item)
                    when (outcome) {
                        ItemOutcome.Uploaded -> uploaded++
                        ItemOutcome.Duplicate -> duplicates++
                        ItemOutcome.FailedRetryable -> {
                            failed++
                            retryableFailure = true
                        }
                        ItemOutcome.FailedPermanent -> failed++
                        ItemOutcome.Busy -> {
                            retryableFailure = true
                            busyStopped = true
                            break
                        }
                        ItemOutcome.Cancelled -> {
                            cancelled = true
                            break
                        }
                        ItemOutcome.Paused -> {
                            // Paused during a flood wait (folder
                            // creation): item stays pending, queue
                            // intact, Resume continues it.
                            pausedStop = true
                            break
                        }
                        ItemOutcome.FloodWait -> {
                            // Flood outside the upload slot: the
                            // wake-up at its expiry continues the
                            // queue; attempts are not burned.
                            floodStopped = true
                            break
                        }
                        ItemOutcome.AccountSwitched -> {
                            accountSwitchedStop = true
                            break
                        }
                    }
                    BackupProgress.update {
                        it.copy(finishedThisRun = it.finishedThisRun + 1)
                    }
                    BackupNotifications.showProgress(context, BackupProgress.state.value)
                    // Pacing between files (1.0.14): sequential
                    // sends back-to-back trip Telegram's limit.
                    // Interruptible: Pause/Cancel answer at once
                    // (the loop top then waits / stops).
                    if ((outcome == ItemOutcome.Uploaded ||
                            outcome == ItemOutcome.Duplicate) &&
                        itemIndex < queue.lastIndex
                    ) {
                        var pacingLeft = TransferLogic.UPLOAD_PACING_MS
                        while (pacingLeft > 0 &&
                            !BackupProgress.pauseRequested.get() &&
                            !BackupProgress.cancelRequested.get()
                        ) {
                            val tick = minOf(250L, pacingLeft)
                            delay(tick)
                            pacingLeft -= tick
                        }
                    }
                }
            } finally {
                progressJob.cancel()
                channelJob.cancel()
            }
        }

        trimCache(context)
        val summary = buildString {
            if (scanned.isEmpty() && scannedAll.isNotEmpty()) {
                append(
                    "No folders ticked for this account yet, so " +
                        "nothing was backed up. Tick a folder in " +
                        "Settings > Auto Backup.",
                )
            } else {
                append("Backed up $uploaded new")
            }
            val alreadyTotal = duplicates + alreadyBackedUp
            if (alreadyTotal > 0) append(", $alreadyTotal already on Telegram")
            if (failed > 0) append(", $failed failed (will retry)")
            if (exhaustedCount > 0 && failed == 0) {
                append(
                    ", $exhaustedCount file(s) failed repeatedly " +
                        "(tap Back up now to retry)",
                )
            }
            if (!(scanned.isEmpty() && scannedAll.isNotEmpty())) append(".")
            if (partialAccess) {
                append(" Only selected photos/videos were included.")
            }
            if (cancelled) append(" Stopped by user.")
            if (pausedStop) {
                append(" Paused by you; tap Resume to continue. " +
                    "Queued files stay queued.")
            }
            if (floodStopped) {
                val flood = detectedFloodSeconds
                append(
                    " Telegram rate limit" +
                        if (flood != null) {
                            "; backup continues automatically in " +
                                "${TransferLogic.formatWait(flood)}. " +
                                "No need to tap anything, and you " +
                                "can close the app."
                        } else {
                            "; backup continues automatically."
                        },
                )
            }
            if (busyStopped) {
                append(" Another upload is running; backup will continue after it.")
            }
            if (stoppedForNetwork) append(" Waiting for ${settings.network.label.lowercase()}.")
            if (accountSwitchedStop) {
                append(" Stopped: account switched; this account's " +
                    "backup will continue later.")
            }
        }
        Diagnostics.log("backup", "run finished: $summary")
        if (pausedStop || floodStopped) {
            // Queue pass did not complete: record the attempt
            // only, so "Last backup" never claims a finished run
            // and the schedule stays due for Resume / the wake-up.
            settingsStore.recordAttempt(summary)
        } else if (scanned.isEmpty() && scannedAll.isNotEmpty()) {
            // Nothing was ticked, so nothing backed up: this is NOT
            // a finished backup run. Stamping lastRunFinished here
            // pushed "Immediately" 15 minutes into the future and
            // the screen showed a next-due time while the user had
            // just ticked a folder (2026-12-25). Record the attempt
            // only; due stays "now", and ticking a folder clears
            // the attempt gap and starts a fresh run at once.
            settingsStore.recordAttempt(summary)
        } else {
            // Stamp every completed queue pass, even a partial one:
            // the summary says what remains, and the next due time
            // counts from this run. Only stamping fully-clean runs
            // froze "Last backup" 9 days back while 8 files kept
            // failing (1.0.6).
            settingsStore.recordRunFinished(summary)
        }
        BackupProgress.update { it.copy(message = summary, currentFileName = "") }
        if (floodStopped) {
            // Wake at the flood expiry under this account's own
            // network/charging conditions; queue stays in Room.
            val flood = detectedFloodSeconds ?: 60
            val waitSeconds = TransferLogic.retryDelaySeconds(flood, 1)
            val resumeAtMs = TransferLogic.floodResumeAtMs(
                System.currentTimeMillis(), waitSeconds,
            )
            floodWakeScheduled = true
            BackupProgress.update { it.copy(floodResumeAtMs = resumeAtMs) }
            BackupScheduler.scheduleFloodWake(
                context, slotId,
                TransferLogic.floodWakeDelayMs(
                    resumeAtMs, System.currentTimeMillis(),
                ),
                manual,
            )
            BackupNotifications.showProgress(
                context, BackupProgress.state.value,
            )
        }
        if (cancelled) {
            // Cancel stops this run's flood continuation too.
            BackupScheduler.cancelFloodWake(context, slotId)
        }
        if ((manual || uploaded > 0 || failed > 0) &&
            !floodStopped && !pausedStop
        ) {
            BackupNotifications.showDone(context, summary)
        }
        // Phase 5: new backed-up photos join their People group
        // automatically (incremental scan; no-op until the user has
        // turned People on with a first manual scan).
        if (!cancelled && !accountSwitchedStop && !pausedStop &&
            !floodStopped
        ) {
            runCatching {
                app.televault.face.FaceScanScheduler.scanIncremental(context)
            }.onFailure {
                Diagnostics.log("people", "incremental scan enqueue failed: ${it.message}")
            }
        }
        return if (retryableFailure || stoppedForNetwork || accountSwitchedStop) {
            // Capped: after a few retries the watchdog/foreground
            // due-check queues a fresh run instead of this request
            // backing off for hours. recordRunFinished above already
            // stamped the attempt, so re-queueing waits for the gap.
            if (runAttemptCount >= MAX_WORK_RETRIES) {
                Diagnostics.log(
                    "backup",
                    "run ended with retryable items after $runAttemptCount " +
                        "retries; next due-check will continue the queue",
                )
                Result.success()
            } else {
                BackupScheduler.markQueued(context, slotId, manual)
                Result.retry()
            }
        } else {
            Result.success()
        }
    }

    /** Mirrors repository transfer bytes into backup progress + notification. */
    private suspend fun collectTransferProgress(repository: TelegramRepository) {
        var lastNotifyMs = 0L
        repository.transfer.collect { transfer ->
            val progress = BackupProgress.state.value
            if (!progress.running || progress.currentFileName.isBlank()) return@collect
            if (transfer.fileName != progress.currentFileName &&
                transfer.fileName != currentPartName
            ) return@collect
            BackupProgress.update {
                it.copy(
                    // Whole-file progress even when uploading part by part.
                    currentFileBytesDone = minOf(
                        currentBaseBytes + transfer.doneBytes,
                        it.currentFileBytesTotal.coerceAtLeast(transfer.totalBytes),
                    ),
                    message = transfer.message,
                    floodResumeAtMs = transfer.floodResumeAtMs,
                )
            }
            val now = System.currentTimeMillis()
            if (now - lastNotifyMs >= 2_000) {
                lastNotifyMs = now
                BackupNotifications.showProgress(
                    applicationContext, BackupProgress.state.value,
                )
            }
        }
    }

    /**
     * Mirrors folder-create flood countdowns into backup progress
     * + notification (1.0.14): creating many folder channels is
     * part of backup, and its rate-limit wait must be just as
     * visible as an upload's.
     */
    private suspend fun collectChannelOpStatus(
        repository: TelegramRepository,
    ) {
        repository.channelOpStatus.collect { status ->
            if (status.isNullOrBlank()) return@collect
            val progress = BackupProgress.state.value
            if (!progress.running) return@collect
            // Only flood waits override the backup message; plain
            // "Creating folder…" ticks stay in the channel status.
            if (!status.contains("limit", ignoreCase = true) &&
                !status.contains("Resumes at", ignoreCase = true)
            ) {
                return@collect
            }
            BackupProgress.update { it.copy(message = status) }
            BackupNotifications.showProgress(
                applicationContext, BackupProgress.state.value,
            )
        }
    }

    /** Removes backup rows/mappings that the junk filter now rejects. */
    private suspend fun purgeJunkRows(
        dao: app.televault.data.IndexDao,
        includeSmallPhotos: Boolean,
    ) {
        var purged = 0
        for (item in dao.backupItemsForAccount(accountId)) {
            val kind = runCatching { MediaKind.valueOf(item.kind) }
                .getOrDefault(MediaKind.File)
            val keep = BackupLogic.shouldBackUp(
                relativePath = null,
                bucketName = item.bucketName,
                kind = kind,
                sizeBytes = item.sizeBytes,
                includeSmallPhotos = includeSmallPhotos,
            )
            if (!keep && item.state != BackupItemState.DELETED) {
                dao.deleteBackupPartsForAccountItem(accountId, item.mediaKey)
                dao.deleteBackupItemForAccount(accountId, item.mediaKey)
                purged++
            }
        }
        for (mapping in dao.backupFoldersForAccount(accountId)) {
            if (BackupLogic.isJunkSourcePath(null, mapping.bucketName)) {
                dao.deleteBackupFolderByKeyForAccount(accountId, mapping.folderKey)
                purged++
            }
        }
        if (purged > 0) {
            Diagnostics.log("backup", "purged $purged junk backup row(s)/mapping(s)")
        }
    }

    /**
     * DONE rows are re-verified against the freshly scanned index:
     * if the folder or the Telegram message is gone, the item is
     * requeued instead of the backup silently believing a copy
     * exists. Only items still on the phone are requeued (nothing
     * to upload otherwise). Tombstoned ('deleted') rows are left
     * alone — the user deleted those on purpose.
     */
    private suspend fun reverifyDoneItems(
        repository: TelegramRepository,
        dao: app.televault.data.IndexDao,
        scannedKeys: Set<String>,
    ) {
        if (accountSwitched(repository)) return
        val knownFolders = dao.foldersForAccount(accountId)
            .map { it.chatId }.toSet()
        val indexedByFolder = dao.filesForAccount(accountId)
            .filter {
                it.trashedAtMs == 0L && it.sha256.isNotBlank() &&
                    it.partsPresent >= it.partCount
            }
            .groupBy({ it.chatId }, { it.sha256 })
            .mapValues { it.value.toSet() }
        val indexedHashes = indexedByFolder.values.flatten().toSet()
        val doneItems = dao.backupItemsForAccount(accountId).filter {
            it.state == BackupItemState.DONE && it.mediaKey in scannedKeys
        }
        fun hashInPlace(item: BackupItemEntity): Boolean {
            val hash = item.sha256
            // The copy must exist in the item's own folder, not
            // merely somewhere: a duplicate elsewhere does not make
            // this folder's backup true (requeue copies it over).
            return hash != null && if (item.folderChatId != 0L) {
                hash in (indexedByFolder[item.folderChatId] ?: emptySet())
            } else {
                hash in indexedHashes
            }
        }
        // Mass-missing guard (0.5.2): if a large share of DONE rows
        // lost their copy in folders that still exist, the index
        // scan is incomplete — requeueing them all uploads
        // duplicates. Keep those DONE rows; the per-item hash gate
        // still protects genuinely pending files, and the next
        // full scan re-decides. Folder-gone rows still requeue
        // (recreating a deleted folder is legitimate).
        val missingHashCount = doneItems.count { item ->
            (item.folderChatId == 0L || item.folderChatId in knownFolders) &&
                !hashInPlace(item)
        }
        val indexUntrusted = BackupLogic.indexLooksIncomplete(
            doneCount = doneItems.size,
            missingHashCount = missingHashCount,
        )
        if (indexUntrusted) {
            Diagnostics.log(
                "backup",
                "$missingHashCount of ${doneItems.size} DONE item(s) missing " +
                    "from the index; treating the scan as incomplete and " +
                    "keeping DONE state instead of re-uploading duplicates",
            )
        }
        var requeued = 0
        for (item in doneItems) {
            val hash = item.sha256
            val valid = hash != null && BackupLogic.doneStillValid(
                itemFolderChatId = item.folderChatId,
                knownFolderChatIds = knownFolders,
                hashInIndex = hashInPlace(item),
            )
            val folderGone = item.folderChatId != 0L &&
                item.folderChatId !in knownFolders
            if (!valid && !(indexUntrusted && !folderGone)) {
                dao.upsertBackupItem(
                    item.copy(
                        state = BackupItemState.PENDING,
                        folderChatId = if (item.folderChatId in knownFolders) {
                            item.folderChatId
                        } else {
                            0
                        },
                        messageId = 0,
                        attempts = 0,
                        lastError = "Previous backup copy not found on " +
                            "Telegram; backing up again",
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                requeued++
            }
        }
        if (requeued > 0) {
            Diagnostics.log(
                "backup",
                "requeued $requeued DONE item(s) whose Telegram copy is gone",
            )
        }
    }

    /**
     * Marks pending/failed items DONE when their persisted hash is
     * already present in the target folder's Telegram index (from
     * the fresh caption scan at run start). No hashing, no upload,
     * and they never enter the queue count. Items whose hash lives
     * only in another folder stay queued: processItem copies the
     * existing Telegram file over without re-uploading bytes.
     * Returns how many were already backed up.
     */
    private suspend fun markAlreadyBackedUp(
        dao: app.televault.data.IndexDao,
    ): Int {
        val indexedByFolder = dao.filesForAccount(accountId)
            .filter {
                it.trashedAtMs == 0L && it.sha256.isNotBlank() &&
                    it.partsPresent >= it.partCount
            }
            .groupBy({ it.chatId }, { it.sha256 })
            .mapValues { it.value.toSet() }
        if (indexedByFolder.isEmpty()) return 0
        val mappingChatByKey = dao.backupFoldersForAccount(accountId)
            .associate { it.folderKey to it.chatId }
        var marked = 0
        val updates = ArrayList<BackupItemEntity>()
        for (item in dao.backupQueueForAccount(accountId)) {
            val folderKey = BackupLogic.sourceFolderKey(
                item.volume,
                item.bucketId,
                runCatching { MediaKind.valueOf(item.kind) }
                    .getOrDefault(MediaKind.File),
            )
            val targetChatId = item.folderChatId.takeIf { it != 0L }
                ?: mappingChatByKey[folderKey] ?: 0L
            if (BackupLogic.alreadyInTargetFolder(
                    sha256 = item.sha256,
                    targetChatId = targetChatId,
                    hashesInTargetFolder =
                        indexedByFolder[targetChatId] ?: emptySet(),
                )
            ) {
                updates += item.copy(
                    state = BackupItemState.DONE,
                    folderChatId = targetChatId,
                    attempts = 0,
                    lastError = null,
                    updatedAtMs = System.currentTimeMillis(),
                )
                marked++
            }
        }
        updates.chunked(500).forEach { dao.upsertBackupItems(it) }
        if (marked > 0) {
            Diagnostics.log(
                "backup",
                "$marked file(s) already on Telegram; skipped before queue",
            )
        }
        return marked
    }

    private suspend fun mergeScan(
        dao: app.televault.data.IndexDao,
        scanned: List<ScannedMedia>,
    ) {
        val existing = dao.backupItemsForAccount(accountId).associateBy { it.mediaKey }
        val mappings = dao.backupFoldersForAccount(accountId).associateBy { it.folderKey }.toMutableMap()
        val now = System.currentTimeMillis()
        val upserts = ArrayList<BackupItemEntity>(scanned.size)
        for (media in scanned) {
            val mapping = mappings[media.folderKey] ?: run {
                val desired = BackupLogic.folderNameFor(media.bucketName, media.kind)
                val name = BackupLogic.disambiguateFolderName(
                    desired, mappings.values.map { it.folderName },
                )
                BackupFolderEntity(
                    folderKey = media.folderKey,
                    bucketId = media.bucketId,
                    bucketName = media.bucketName,
                    kind = media.kind.name,
                    folderName = name,
                    accountId = accountId,
                ).also {
                    mappings[media.folderKey] = it
                    dao.upsertBackupFolder(it)
                }
            }
            val prev = existing[media.mediaKey]
            val unchanged = prev != null && BackupLogic.decideBeforeHash(
                previouslyDone = prev.state == BackupItemState.DONE,
                previousSizeBytes = prev.sizeBytes,
                previousDateModifiedSeconds = prev.dateModifiedSeconds,
                currentSizeBytes = media.sizeBytes,
                currentDateModifiedSeconds = media.dateModifiedSeconds,
            ) == BackupLogic.DedupDecision.SkipUnchanged
            val sameContent = prev != null &&
                prev.sizeBytes == media.sizeBytes &&
                prev.dateModifiedSeconds == media.dateModifiedSeconds
            upserts += when {
                unchanged -> prev!!.copy(
                    uri = media.uri.toString(),
                    displayName = media.displayName,
                    updatedAtMs = now,
                )
                sameContent -> prev!!.copy(
                    uri = media.uri.toString(),
                    displayName = media.displayName,
                    mimeType = media.mimeType,
                    bucketId = media.bucketId,
                    bucketName = media.bucketName,
                    folderName = mapping.folderName,
                    folderChatId = if (prev.folderName == mapping.folderName) {
                        prev.folderChatId
                    } else {
                        0
                    },
                    state = if (prev.state == BackupItemState.DONE) {
                        // Done but decideBeforeHash said changed (size 0 edge):
                        // re-verify by hash rather than trusting it.
                        BackupItemState.PENDING
                    } else {
                        prev.state
                    },
                    updatedAtMs = now,
                )
                else -> BackupItemEntity(
                    mediaKey = media.mediaKey,
                    mediaId = media.mediaId,
                    volume = media.volume,
                    uri = media.uri.toString(),
                    displayName = media.displayName,
                    mimeType = media.mimeType,
                    sizeBytes = media.sizeBytes,
                    dateModifiedSeconds = media.dateModifiedSeconds,
                    dateTakenMs = media.dateTakenMs,
                    bucketId = media.bucketId,
                    bucketName = media.bucketName,
                    kind = media.kind.name,
                    folderName = mapping.folderName,
                    updatedAtMs = now,
                    accountId = accountId,
                )
            }
        }
        // Content changed under the same MediaStore id: old split parts
        // belong to the old content and must not be skipped as "done".
        for (media in scanned) {
            val prev = existing[media.mediaKey]
            if (prev != null &&
                (prev.sizeBytes != media.sizeBytes ||
                    prev.dateModifiedSeconds != media.dateModifiedSeconds)
            ) {
                dao.deleteBackupPartsForAccountItem(accountId, media.mediaKey)
            }
        }
        upserts.chunked(500).forEach { dao.upsertBackupItems(it) }
    }

    private enum class ItemOutcome {
        Uploaded, Duplicate, FailedRetryable, FailedPermanent, Busy,
        Cancelled, AccountSwitched,
        /** Paused during a flood wait; item stays pending. */
        Paused,
        /** Flood limit outside the upload slot; wake-up continues. */
        FloodWait,
    }

    /** Puts an item back to PENDING (busy / cancelled / switched). */
    private suspend fun resetItemPending(
        dao: app.televault.data.IndexDao,
        item: BackupItemEntity,
    ) {
        dao.upsertBackupItem(
            item.copy(
                state = BackupItemState.PENDING,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    private suspend fun processItem(
        repository: TelegramRepository,
        dao: app.televault.data.IndexDao,
        item: BackupItemEntity,
    ): ItemOutcome {
        val context = applicationContext
        BackupProgress.update {
            it.copy(
                currentFileName = item.displayName,
                currentFileBytesDone = 0,
                currentFileBytesTotal = item.sizeBytes,
                message = "Preparing ${item.displayName}",
            )
        }
        // Files over Telegram's per-file limit are split into parts
        // (SplitLogic); there is no practical size cap in this phase.

        var current = item.copy(
            state = BackupItemState.UPLOADING,
            updatedAtMs = System.currentTimeMillis(),
        )
        dao.upsertBackupItem(current)
        try {
            val threshold = repository.splitThresholdBytes
            val needsSplit = SplitLogic.needsSplit(item.sizeBytes, threshold)
            val cacheFile = cacheFileFor(context, item)
            if (!needsSplit && !cacheFile.exists() &&
                context.cacheDir.usableSpace < item.sizeBytes + STORAGE_MARGIN_BYTES
            ) {
                dao.upsertBackupItem(
                    current.copy(
                        state = BackupItemState.FAILED,
                        lastError = "Not enough free storage on the phone " +
                            "to prepare this file",
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                return ItemOutcome.FailedRetryable
            }
            trimCache(context)
            val hash = withContext(Dispatchers.IO) {
                when {
                    item.sha256 != null && needsSplit -> item.sha256
                    needsSplit -> hashUri(context, item)
                    else -> ensureCacheAndHash(context, item, cacheFile)
                }
            }
            if (hash == null) {
                dao.upsertBackupItem(
                    current.copy(
                        state = BackupItemState.FAILED,
                        attempts = item.attempts + 1,
                        lastError = "Could not read the file (moved or permission changed)",
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                return ItemOutcome.FailedRetryable
            }
            current = current.copy(sha256 = hash)
            // Persist the hash before uploading: if the app is killed
            // mid-upload, the next run recognises the file without
            // re-reading a multi-GB video.
            dao.upsertBackupItem(current)

            // Re-check the target account immediately before any
            // folder creation: creating the folder channel in the
            // wrong account is the exact failure to prevent.
            if (accountSwitched(repository)) {
                resetItemPending(dao, current)
                return ItemOutcome.AccountSwitched
            }
            val folder = repository.ensureFolder(
                item.folderName, interruptibleByBackup = true,
            )
            if (accountSwitched(repository)) {
                resetItemPending(dao, current)
                return ItemOutcome.AccountSwitched
            }
            if (folder.chatId != current.folderChatId) {
                current = current.copy(folderChatId = folder.chatId)
                dao.upsertBackupItem(current)
                dao.upsertBackupFolder(
                    BackupFolderEntity(
                        folderKey = "${item.volume}|${item.bucketId}|${item.kind}",
                        bucketId = item.bucketId,
                        bucketName = item.bucketName,
                        kind = item.kind,
                        folderName = item.folderName,
                        chatId = folder.chatId,
                        accountId = accountId,
                    ),
                )
            }
            val meta = FileMeta(
                name = item.displayName,
                sizeBytes = item.sizeBytes,
                sha256 = hash,
                epochSeconds = (item.dateTakenMs / 1000).takeIf { it > 0 }
                    ?: item.dateModifiedSeconds,
                mimeType = item.mimeType,
            )

            // If a manual upload is running, wait for it before the
            // dedup decision: it may be uploading this very content,
            // and deciding first would upload the bytes twice.
            var busyWaitedMs = 0L
            while (repository.isTransferBusy() &&
                !repository.isBackupTransferActive()
            ) {
                if (BackupProgress.cancelRequested.get()) {
                    dao.upsertBackupItem(
                        current.copy(
                            state = BackupItemState.PENDING,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    return ItemOutcome.Cancelled
                }
                if (busyWaitedMs > BUSY_WAIT_MS) {
                    // Never leave the item UPLOADING: counts and the
                    // next run would treat it as in-flight forever.
                    resetItemPending(dao, current)
                    return ItemOutcome.Busy
                }
                delay(2_000)
                busyWaitedMs += 2_000
            }
            if (BackupProgress.cancelRequested.get()) {
                dao.upsertBackupItem(
                    current.copy(
                        state = BackupItemState.PENDING,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                return ItemOutcome.Cancelled
            }
            if (accountSwitched(repository)) {
                resetItemPending(dao, current)
                return ItemOutcome.AccountSwitched
            }
            // Tombstone gate: content the user trashed/deleted from
            // the Gallery must not be resurrected by backup — not
            // by a fresh upload, and not by copying a live duplicate
            // back into the folder it was deleted from.
            val tombstones = dao.backupItemsByHash(accountId, hash)
                .filter {
                    it.state == BackupItemState.DELETED &&
                        it.mediaKey != item.mediaKey
                }
            val liveCopy = dao.countByHashForAccount(accountId, hash) > 0
            if (BackupLogic.tombstoneBlocks(
                    tombstoneFolderChatIds = tombstones.map { it.folderChatId },
                    targetChatId = folder.chatId,
                    liveCopyExists = liveCopy,
                )
            ) {
                dao.upsertBackupItem(
                    current.copy(
                        state = BackupItemState.DELETED,
                        folderChatId = folder.chatId,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                cacheFile.delete()
                Diagnostics.log(
                    "backup",
                    "tombstoned, not resurrecting: '${item.displayName}'",
                )
                return ItemOutcome.Duplicate
            }
            // DONE only when a complete indexed Telegram file exists.
            // A DONE backup row alone proves nothing: the Telegram
            // message may have been deleted since.
            val alreadyKnown = dao.countByHashForAccount(accountId, hash) > 0
            if (BackupLogic.decideAfterHash(alreadyKnown) ==
                BackupLogic.DedupDecision.SkipDuplicateHash
            ) {
                // Same content already on Telegram (renamed file, copy in
                // another phone folder, or manual upload): never upload
                // bytes again. If it lives in a different folder, re-send
                // the existing Telegram file into this source folder so
                // it shows there too.
                val existing = dao.fileByHashForAccount(accountId, hash)
                if (existing != null &&
                    BackupLogic.copyToFolderNeeded(existing.chatId, folder.chatId)
                ) {
                    val copied = copyExistingToFolder(
                        repository, dao, existing, meta, folder.chatId, needsSplit,
                    )
                    if (!copied) {
                        val flood = TransferLogic.floodWaitSeconds(
                            repository.transfer.value.message,
                        )
                        if (flood != null) {
                            detectedFloodSeconds = flood
                            resetItemPending(dao, current)
                            return ItemOutcome.FloodWait
                        }
                        if (BackupProgress.pauseRequested.get()) {
                            resetItemPending(dao, current)
                            return ItemOutcome.Paused
                        }
                        if (BackupProgress.cancelRequested.get()) {
                            resetItemPending(dao, current)
                            return ItemOutcome.Cancelled
                        }
                        dao.upsertBackupItem(
                            current.copy(
                                state = BackupItemState.FAILED,
                                attempts = item.attempts + 1,
                                lastError = "Already backed up elsewhere; " +
                                    "adding to this folder failed, will retry",
                                updatedAtMs = System.currentTimeMillis(),
                            ),
                        )
                        return ItemOutcome.FailedRetryable
                    }
                }
                dao.upsertBackupItem(
                    current.copy(
                        state = BackupItemState.DONE,
                        attempts = 0,
                        lastError = null,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                cacheFile.delete()
                Diagnostics.log("backup", "duplicate, already on Telegram: '${item.displayName}'")
                return ItemOutcome.Duplicate
            }

            if (needsSplit) {
                return uploadSplitItem(repository, dao, current, meta, folder.chatId)
            }
            return when (repository.uploadAndAwait(
                cacheFile, meta, folder.chatId,
                owner = TelegramRepository.TransferOwner.Backup,
            )) {
                TelegramRepository.UploadOutcome.Success -> {
                    val messageId = repository.lastUpload.value
                        ?.takeIf { it.meta.sha256 == hash }?.messageId ?: 0
                    dao.upsertBackupItem(
                        current.copy(
                            state = BackupItemState.DONE,
                            attempts = 0,
                            lastError = null,
                            messageId = messageId,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    // Original on the phone is never touched; only our
                    // cache copy goes away.
                    cacheFile.delete()
                    ItemOutcome.Uploaded
                }
                TelegramRepository.UploadOutcome.Busy -> {
                    dao.upsertBackupItem(
                        current.copy(
                            state = BackupItemState.PENDING,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    ItemOutcome.Busy
                }
                TelegramRepository.UploadOutcome.Cancelled -> {
                    dao.upsertBackupItem(
                        current.copy(
                            state = BackupItemState.PENDING,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    ItemOutcome.Cancelled
                }
                TelegramRepository.UploadOutcome.Failed -> {
                    val flood = TransferLogic.floodWaitSeconds(
                        repository.transfer.value.message,
                    )
                    if (flood != null &&
                        !BackupProgress.cancelRequested.get()
                    ) {
                        // Defensive: flood waits are waited out in
                        // the upload itself (1.0.14), so this only
                        // fires for a limit reported another way.
                        // Never burn an attempt on a rate limit.
                        detectedFloodSeconds = flood
                        resetItemPending(dao, current)
                        ItemOutcome.FloodWait
                    } else if (BackupProgress.cancelRequested.get()) {
                        dao.upsertBackupItem(
                            current.copy(
                                state = BackupItemState.PENDING,
                                updatedAtMs = System.currentTimeMillis(),
                            ),
                        )
                        ItemOutcome.Cancelled
                    } else {
                        dao.upsertBackupItem(
                            current.copy(
                                state = BackupItemState.FAILED,
                                attempts = item.attempts + 1,
                                lastError = repository.transfer.value.message,
                                updatedAtMs = System.currentTimeMillis(),
                            ),
                        )
                        // Cache copy kept: TDLib resumes from server bytes.
                        ItemOutcome.FailedRetryable
                    }
                }
            }
        } catch (e: FloodWaitInterruptedException) {
            // User paused/cancelled during a folder-create flood
            // wait: item stays pending, attempts untouched, queue
            // intact. Resume / the next run continues it.
            resetItemPending(dao, current)
            return if (BackupProgress.pauseRequested.get()) {
                ItemOutcome.Paused
            } else {
                ItemOutcome.Cancelled
            }
        } catch (e: CancellationException) {
            // Worker stopped mid-item: the row must not stay
            // UPLOADING. NonCancellable so the write still lands.
            withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { resetItemPending(dao, current) }
            }
            throw e
        } catch (e: Exception) {
            val flood = TransferLogic.floodWaitSeconds(e.message)
            if (flood != null) {
                // Rate limit outside the upload slot (folder
                // create/read): wait it out via the wake-up,
                // never burn an attempt or drop the queue.
                detectedFloodSeconds = flood
                resetItemPending(dao, current)
                Diagnostics.log(
                    "backup",
                    "item '${item.displayName}' hit flood wait " +
                        "${flood}s; queue kept, wake-up continues",
                )
                return ItemOutcome.FloodWait
            }
            Diagnostics.log("backup", "item '${item.displayName}' failed: ${e.message}")
            dao.upsertBackupItem(
                current.copy(
                    state = BackupItemState.FAILED,
                    attempts = item.attempts + 1,
                    lastError = e.message,
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
            return ItemOutcome.FailedRetryable
        }
    }


    /**
     * Split path for one large item: refresh the folder's part index
     * (a part sent just before an app kill is recognised here, not
     * re-uploaded), skip finished parts, upload the rest one by one.
     */

    /**
     * Adds an already-uploaded file to another folder by re-sending the
     * existing Telegram file(s) — no bytes upload again. Split files
     * copy part by part, then the target folder is rescanned so the
     * group indexes as one item there.
     */
    private suspend fun copyExistingToFolder(
        repository: TelegramRepository,
        dao: app.televault.data.IndexDao,
        existing: app.televault.data.FileEntity,
        meta: FileMeta,
        targetChatId: Long,
        needsSplit: Boolean,
    ): Boolean {
        if (accountSwitched(repository)) return false
        // Branch on how the EXISTING copy is stored, not on today's
        // split threshold: a split file copied when needsSplit is
        // now false (threshold/premium changed) previously sent
        // only the representative part as if it were the whole file.
        if (existing.partCount <= 1) {
            if (existing.tdFileId == 0) return false
            return repository.sendExistingFileAndAwait(
                existing.tdFileId, meta, targetChatId,
                thumbnailFile = Thumbnails.existing(applicationContext, meta.sha256),
                owner = TelegramRepository.TransferOwner.Backup,
            ) == TelegramRepository.UploadOutcome.Success
        }
        val parts = dao.fileParts(accountId, existing.chatId, existing.sha256)
            .filter { it.totalParts == existing.partCount }
            .distinctBy { it.partIndex }
            .sortedBy { it.partIndex }
        if (!SplitLogic.isExactPartSet(
                parts.map { it.partIndex }, existing.partCount,
            )
        ) {
            return false
        }
        // Skip parts already copied by an interrupted earlier attempt.
        runCatching { repository.scanFolder(
                        targetChatId,
                        GalleryLogic.FolderScanMode.FULL,
                    ) }
        val alreadyThere = dao.fileParts(accountId, targetChatId, existing.sha256)
            .filter { it.totalParts == existing.partCount }
            .map { it.partIndex }.toSet()
        var copiedParts = 0
        for (part in parts) {
            if (part.partIndex in alreadyThere) continue
            if (BackupProgress.cancelRequested.get()) return false
            if (BackupProgress.pauseRequested.get()) return false
            if (accountSwitched(repository)) return false
            if (copiedParts > 0) {
                // Pacing between part sends (1.0.14).
                var pacingLeft = TransferLogic.UPLOAD_PACING_MS
                while (pacingLeft > 0 &&
                    !BackupProgress.pauseRequested.get() &&
                    !BackupProgress.cancelRequested.get()
                ) {
                    val tick = minOf(250L, pacingLeft)
                    delay(tick)
                    pacingLeft -= tick
                }
                if (BackupProgress.pauseRequested.get() ||
                    BackupProgress.cancelRequested.get()
                ) {
                    return false
                }
            }
            val partMeta = app.televault.core.PartMeta(
                groupSha256 = meta.sha256,
                partIndex = part.partIndex,
                totalParts = existing.partCount,
                name = meta.name,
                totalSizeBytes = meta.sizeBytes,
                sha256 = meta.sha256,
                partSha256 = part.partSha256,
                partSizeBytes = part.partSizeBytes,
                epochSeconds = meta.epochSeconds,
                mimeType = meta.mimeType,
                durationSeconds = existing.durationSeconds,
            )
            val partFileMeta = FileMeta(
                name = SplitLogic.partFileName(meta.name, part.partIndex, existing.partCount),
                sizeBytes = part.partSizeBytes,
                sha256 = part.partSha256,
                epochSeconds = meta.epochSeconds,
                mimeType = meta.mimeType,
            )
            currentPartName = partFileMeta.name
            val outcome = repository.sendExistingFileAndAwait(
                part.tdFileId, partFileMeta, targetChatId,
                captionOverride = partMeta.encodeCaption(),
                indexOnSent = false,
                thumbnailFile = Thumbnails.existing(applicationContext, meta.sha256),
                owner = TelegramRepository.TransferOwner.Backup,
            )
            if (outcome != TelegramRepository.UploadOutcome.Success) {
                currentPartName = ""
                return false
            }
            copiedParts++
        }
        currentPartName = ""
        runCatching { repository.scanFolder(
                        targetChatId,
                        GalleryLogic.FolderScanMode.FULL,
                    ) }
        // Verify the target index now holds the complete group;
        // reporting success for a partial copy marked the item DONE
        // with parts missing.
        val copied = dao.fileParts(accountId, targetChatId, existing.sha256)
            .filter { it.totalParts == existing.partCount }
            .map { it.partIndex }.toSet()
        return SplitLogic.isExactPartSet(copied, existing.partCount)
    }

    private suspend fun uploadSplitItem(
        repository: TelegramRepository,
        dao: app.televault.data.IndexDao,
        item: BackupItemEntity,
        meta: FileMeta,
        chatId: Long,
    ): ItemOutcome {
        val context = applicationContext
        val plan = SplitLogic.plan(meta.sizeBytes, repository.splitThresholdBytes)
        runCatching {
            repository.scanFolder(
                chatId, GalleryLogic.FolderScanMode.FULL,
            )
        }.onFailure { Diagnostics.log("backup", "pre-split scan failed: ${it.message}") }
        val present = dao.fileParts(accountId, chatId, meta.sha256)
        present.forEach { part ->
            dao.upsertBackupPart(
                BackupPartEntity(
                    mediaKey = item.mediaKey,
                    partIndex = part.partIndex,
                    totalParts = plan.size,
                    messageId = part.messageId,
                    partSha256 = part.partSha256,
                    updatedAtMs = System.currentTimeMillis(),
                    accountId = accountId,
                ),
            )
        }
        // Only parts the server scan actually shows, with the exact
        // index set and sizes this plan expects, count as done.
        // Local backup_parts rows alone must never mark a split file
        // DONE (a part deleted on Telegram would look backed up).
        val planByIndex = plan.associateBy { it.index }
        val alreadyDone = present
            .filter { part ->
                part.totalParts == plan.size &&
                    planByIndex[part.partIndex]?.length == part.partSizeBytes
            }
            .map { it.partIndex }
            .toSet()
        if (alreadyDone.containsAll(planByIndex.keys)) {
            dao.upsertBackupItem(
                item.copy(
                    state = BackupItemState.DONE,
                    attempts = 0,
                    lastError = null,
                    folderChatId = chatId,
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
            Diagnostics.log("backup", "split group already complete: '${item.displayName}'")
            return ItemOutcome.Duplicate
        }
        val largestPart = plan.maxOf { it.length }
        if (context.cacheDir.usableSpace < largestPart + STORAGE_MARGIN_BYTES) {
            dao.upsertBackupItem(
                item.copy(
                    state = BackupItemState.FAILED,
                    attempts = item.attempts + 1,
                    lastError = "Not enough free storage for one part " +
                        "(${largestPart / 1_000_000} MB needed)",
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
            return ItemOutcome.FailedRetryable
        }
        currentBaseBytes = plan.filter { it.index in alreadyDone }.sumOf { it.length }
        // Thumbnail/duration from the MediaStore original (the whole file
        // is never copied for split uploads).
        val itemUri = Uri.parse(item.uri)
        val thumb = withContext(Dispatchers.IO) {
            Thumbnails.generateFromUri(
                context, itemUri, meta.sha256, meta.mimeType, meta.name,
            )
        }
        val duration = if (meta.mimeType.startsWith("video/")) {
            withContext(Dispatchers.IO) { Thumbnails.durationSeconds(context, itemUri) }
        } else {
            0
        }
        val outcome = repository.uploadSplitParts(
            meta = meta.copy(
                durationSeconds = duration.takeIf { it > 0 } ?: meta.durationSeconds,
            ),
            chatId = chatId,
            alreadyDoneParts = alreadyDone,
            createPartFile = { part ->
                withContext(Dispatchers.IO) { createPartFromUri(context, item, part) }
            },
            onPartDone = { part, messageId, partSha ->
                dao.upsertBackupPart(
                    BackupPartEntity(
                        mediaKey = item.mediaKey,
                        partIndex = part.index,
                        totalParts = plan.size,
                        messageId = messageId,
                        partSha256 = partSha,
                        updatedAtMs = System.currentTimeMillis(),
                        accountId = accountId,
                    ),
                )
                currentBaseBytes += part.length
            },
            shouldStop = {
                BackupProgress.cancelRequested.get() ||
                    BackupProgress.pauseRequested.get() ||
                    accountSwitched(repository)
            },
            onPartStarted = { part, total ->
                currentPartName = SplitLogic.partFileName(item.displayName, part.index, total)
                BackupProgress.update {
                    it.copy(partInfo = "Part ${part.index} of $total")
                }
            },
            thumbnailFile = thumb?.file,
            owner = TelegramRepository.TransferOwner.Backup,
        )
        currentPartName = ""
        currentBaseBytes = 0
        BackupProgress.update { it.copy(partInfo = "") }
        return when (outcome) {
            TelegramRepository.UploadOutcome.Success -> {
                dao.upsertBackupItem(
                    item.copy(
                        state = BackupItemState.DONE,
                        attempts = 0,
                        lastError = null,
                        folderChatId = chatId,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                ItemOutcome.Uploaded
            }
            TelegramRepository.UploadOutcome.Busy -> {
                dao.upsertBackupItem(
                    item.copy(
                        state = BackupItemState.PENDING,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                ItemOutcome.Busy
            }
            TelegramRepository.UploadOutcome.Cancelled -> {
                dao.upsertBackupItem(
                    item.copy(
                        state = BackupItemState.PENDING,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                when {
                    accountSwitched(repository) ->
                        ItemOutcome.AccountSwitched
                    BackupProgress.pauseRequested.get() ->
                        ItemOutcome.Paused
                    else -> ItemOutcome.Cancelled
                }
            }
            TelegramRepository.UploadOutcome.Failed -> {
                val flood = TransferLogic.floodWaitSeconds(
                    repository.transfer.value.message,
                )
                if (flood != null &&
                    !BackupProgress.cancelRequested.get()
                ) {
                    detectedFloodSeconds = flood
                    dao.upsertBackupItem(
                        item.copy(
                            state = BackupItemState.PENDING,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    ItemOutcome.FloodWait
                } else if (BackupProgress.cancelRequested.get()) {
                    dao.upsertBackupItem(
                        item.copy(
                            state = BackupItemState.PENDING,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    ItemOutcome.Cancelled
                } else {
                    dao.upsertBackupItem(
                        item.copy(
                            state = BackupItemState.FAILED,
                            attempts = item.attempts + 1,
                            lastError = repository.transfer.value.message
                                .ifBlank { "Part upload failed" },
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    ItemOutcome.FailedRetryable
                }
            }
        }
    }

    /** Streams the original from MediaStore to compute its SHA-256 (no copy kept). */
    private fun hashUri(context: Context, item: BackupItemEntity): String? {
        val input = try {
            context.contentResolver.openInputStream(Uri.parse(item.uri))
        } catch (e: Exception) {
            Diagnostics.log("backup", "open '${item.displayName}' failed: ${e.message}")
            null
        } ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
        var counted = 0L
        input.use { ins ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = ins.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
                counted += read
            }
        }
        if (counted != item.sizeBytes) {
            Diagnostics.log(
                "backup",
                "'${item.displayName}' changed while hashing ($counted != ${item.sizeBytes})",
            )
            return null
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Materialises one part from the MediaStore original, hashing as it copies. */
    private fun createPartFromUri(
        context: Context,
        item: BackupItemEntity,
        plan: SplitLogic.PartPlan,
    ): Pair<File, String>? {
        val dir = File(context.cacheDir, "backup").apply { mkdirs() }
        val safeKey = item.mediaKey.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dest = File(
            dir,
            "$safeKey-${item.dateModifiedSeconds}-${item.sizeBytes}-part${plan.index}",
        )
        // No blind cache reuse: a same-length stale/corrupt part
        // would upload under a hash computed from itself. Recreate
        // from the original, hashing as we copy.
        if (dest.exists()) dest.delete()
        // Seekable descriptor when possible: skipping gigabytes through a
        // plain stream would re-read the whole file for every part.
        val input = try {
            val pfd = context.contentResolver.openFileDescriptor(Uri.parse(item.uri), "r")
            if (pfd != null) {
                val stream = java.io.FileInputStream(pfd.fileDescriptor)
                val positioned = runCatching {
                    stream.channel.position(plan.offset)
                    stream.channel.position() == plan.offset
                }.getOrDefault(false)
                if (!positioned) {
                    var toSkip = plan.offset -
                        runCatching { stream.channel.position() }.getOrDefault(0)
                    while (toSkip > 0) {
                        val skipped = stream.skip(toSkip)
                        if (skipped <= 0) break
                        toSkip -= skipped
                    }
                    if (toSkip > 0) {
                        pfd.close()
                        Diagnostics.log(
                            "backup",
                            "could not seek to part offset for '${item.displayName}'",
                        )
                        return null
                    }
                }
                object : java.io.FilterInputStream(stream) {
                    override fun close() {
                        super.close()
                        pfd.close()
                    }
                }
            } else {
                context.contentResolver.openInputStream(Uri.parse(item.uri))
            }
        } catch (e: Exception) {
            Diagnostics.log("backup", "open '${item.displayName}' failed: ${e.message}")
            null
        } ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            input.use { ins ->
                dest.outputStream().use { out ->
                    val buffer = ByteArray(256 * 1024)
                    var remaining = plan.length
                    while (remaining > 0) {
                        val read = ins.read(
                            buffer, 0, minOf(buffer.size.toLong(), remaining).toInt(),
                        )
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        remaining -= read
                    }
                    if (remaining > 0) {
                        dest.delete()
                        return null
                    }
                }
            }
        } catch (e: Exception) {
            Diagnostics.log("backup", "part creation failed: ${e.message}")
            dest.delete()
            return null
        }
        return dest to digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun cacheFileFor(context: Context, item: BackupItemEntity): File {
        val dir = File(context.cacheDir, "backup").apply { mkdirs() }
        val safeKey = item.mediaKey.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val safeName = item.displayName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
            .ifBlank { "file" }
        // Fingerprint in the name: same-size edited content must
        // never reuse a stale cache copy from an earlier failure.
        return File(
            dir,
            "$safeKey-${item.dateModifiedSeconds}-${item.sizeBytes}-$safeName",
        )
    }

    /**
     * Makes sure a local copy exists for TDLib (MediaStore items cannot be
     * handed to TDLib by path reliably under scoped storage) and returns
     * its SHA-256. Copy and hash are a single streaming pass, so a big
     * video is read once. An existing cache copy is reused only
     * after its hash verifies against the known hash (or, when no
     * hash is known, against the original's hash): same-size stale
     * bytes must never upload as the current file.
     */
    private fun ensureCacheAndHash(
        context: Context,
        item: BackupItemEntity,
        cacheFile: File,
    ): String? {
        if (cacheFile.exists() && cacheFile.length() == item.sizeBytes) {
            val cacheHash = hashFile(cacheFile)
            val expected = item.sha256 ?: hashUri(context, item)
            if (expected != null && cacheHash.equals(expected, ignoreCase = true)) {
                return cacheHash
            }
            Diagnostics.log(
                "backup",
                "cache copy of '${item.displayName}' failed hash " +
                    "verification; recopying from the original",
            )
            cacheFile.delete()
        }
        val input = try {
            context.contentResolver.openInputStream(Uri.parse(item.uri))
        } catch (e: Exception) {
            Diagnostics.log("backup", "open '${item.displayName}' failed: ${e.message}")
            null
        } ?: return null
        val temp = File(cacheFile.parentFile, cacheFile.name + ".part")
        val digest = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        try {
        input.use { ins ->
            temp.outputStream().use { out ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = ins.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    copied += read
                }
            }
        }
        } catch (e: Exception) {
            temp.delete()
            Diagnostics.log("backup", "copy '${item.displayName}' failed: ${e.message}")
            return null
        }
        if (copied != item.sizeBytes) {
            // File changed while copying; next scan will pick up new state.
            temp.delete()
            Diagnostics.log(
                "backup",
                "'${item.displayName}' changed during copy ($copied != ${item.sizeBytes})",
            )
            return null
        }
        if (cacheFile.exists()) cacheFile.delete()
        if (!temp.renameTo(cacheFile)) {
            temp.copyTo(cacheFile, overwrite = true)
            temp.delete()
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun hashFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = ins.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Keeps failed-upload cache copies bounded so backup cannot fill the phone. */
    private fun trimCache(context: Context) {
        val dir = File(context.cacheDir, "backup")
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= MAX_CACHE_BYTES) break
            val length = file.length()
            if (file.delete()) total -= length
        }
        Diagnostics.log("backup", "cache trimmed to $total bytes")
    }

    companion object {
        private const val AUTH_WAIT_MS = 90_000L
        private const val BUSY_WAIT_MS = 30 * 60_000L

        /** Auto-retries per item before only a manual run tries again. */
        const val MAX_AUTO_ATTEMPTS = 5

        /** WorkManager retries per request before the due-check takes over. */
        const val MAX_WORK_RETRIES = 3
        private const val MAX_CACHE_BYTES = 4_500_000_000L
        private const val STORAGE_MARGIN_BYTES = 200_000_000L
    }
}
