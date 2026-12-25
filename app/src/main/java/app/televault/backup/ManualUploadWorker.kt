package app.televault.backup

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.televault.core.AppForeground
import app.televault.core.Diagnostics
import app.televault.data.AccountStore
import app.televault.data.CredentialResolver
import app.televault.data.ManualUploadQueueStore
import app.televault.data.SecretStore
import app.televault.td.AuthState
import app.televault.td.RepositoryProvider
import app.televault.td.TelegramRepository
import app.televault.td.TransferPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Schedules the persisted manual-upload queue (1.0.14).
 *
 * Two kinds of work per account slot:
 * - the queue run itself ([enqueueRun]), expedited + foreground,
 *   which uploads the persisted queue one file at a time;
 * - a flood-wait wake-up check ([scheduleWake]), fired when
 *   Telegram's rate limit expires. If the app stayed alive the
 *   queue run already resumed and the check finds nothing to do;
 *   if the app was closed/killed during the wait, the check
 *   re-queues the run and the remaining files finish by
 *   themselves. The wake-up is a separate unique work so
 *   rescheduling it can never cancel a queue run in progress.
 *
 * Manual uploads carry no network/charging choice of their own
 * (the user explicitly started them), so the only constraint is
 * a connected network — they never burn data while offline, and
 * they resume on whatever network the user is on.
 */
object ManualUploadScheduler {
    const val INPUT_SLOT = "slot_id"
    const val INPUT_CHECK_ONLY = "check_only"

    fun runWorkName(slotId: String) = "televault-manual-upload-$slotId"
    fun wakeWorkName(slotId: String) =
        "televault-manual-upload-wake-$slotId"

    private fun constraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    /**
     * Queues the queue run for [slotId]. [forceFresh] replaces a
     * queued/backoff-waiting run so an explicit user action (new
     * files, Resume, flood wake-up) starts now instead of after
     * a retry backoff; it is only used when no run is processing
     * in this process, so it can never cancel a live upload.
     */
    fun enqueueRun(
        context: Context,
        slotId: String,
        forceFresh: Boolean = false,
    ) {
        val request = OneTimeWorkRequestBuilder<ManualUploadWorker>()
            .setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES)
            .setExpedited(
                OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST,
            )
            .setInputData(
                workDataOf(INPUT_SLOT to slotId, INPUT_CHECK_ONLY to false),
            )
            .addTag(runWorkName(slotId))
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(
                runWorkName(slotId),
                // Append behind a live run: it picks new entries
                // up itself (it loops until the persisted queue
                // is empty), and the appended run then finds an
                // empty queue and exits.
                if (forceFresh) {
                    ExistingWorkPolicy.REPLACE
                } else {
                    ExistingWorkPolicy.APPEND_OR_REPLACE
                },
                request,
            )
        Diagnostics.log("upload", "manual upload run queued for $slotId")
    }

    /**
     * Wake-up check after [delayMs] (flood-wait expiry + buffer).
     * Replaces any earlier check for the slot; never touches the
     * queue run itself.
     */
    fun scheduleWake(context: Context, slotId: String, delayMs: Long) {
        val request = OneTimeWorkRequestBuilder<ManualUploadWorker>()
            .setInitialDelay(delayMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
            .setConstraints(constraints())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES)
            .setInputData(
                workDataOf(INPUT_SLOT to slotId, INPUT_CHECK_ONLY to true),
            )
            .addTag(wakeWorkName(slotId))
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(
                wakeWorkName(slotId),
                ExistingWorkPolicy.REPLACE,
                request,
            )
        Diagnostics.log(
            "upload",
            "manual upload flood wake scheduled for $slotId " +
                "in ${delayMs / 1000}s",
        )
    }

    fun cancelWake(context: Context, slotId: String) {
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork(wakeWorkName(slotId))
    }

    /**
     * App start: any persisted queue that is not paused gets a
     * run queued, so files queued before a kill/restart finish
     * without the user picking them again.
     */
    fun resumePersistedQueues(context: Context) {
        for (slotId in ManualUploadQueueStore.slotsWithQueue(context)) {
            if (!ManualUploadQueueStore.isPaused(context, slotId)) {
                enqueueRun(context, slotId)
            }
        }
    }
}

/**
 * One manual-upload queue run: uploads the persisted queue for one
 * account slot, one file at a time, waiting out Telegram flood
 * limits patiently (see TelegramRepository.scheduleFloodRetry).
 * WorkManager reschedules this after an app kill / phone restart;
 * the queue, Pause choice and flood resume time are persisted, so
 * nothing is lost and nothing uploads twice (started entries are
 * dedup-checked against a fresh folder scan on resume).
 */
class ManualUploadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    private val slotId: String
        get() = inputData.getString(ManualUploadScheduler.INPUT_SLOT)
            ?.takeIf { it.isNotBlank() }
            ?: AccountStore.activeSlot(applicationContext)

    private val checkOnly: Boolean
        get() = inputData.getBoolean(
            ManualUploadScheduler.INPUT_CHECK_ONLY, false,
        )

    @Volatile private var selfStartedSession = false
    @Volatile private var restoreSlot = ""

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo("Uploading…", paused = false)

    private fun foregroundInfo(text: String, paused: Boolean): ForegroundInfo {
        val queue = ManualUploadQueueStore.load(applicationContext, slotId)
        val title = when {
            paused -> "TeleVault upload paused"
            queue.isNotEmpty() ->
                "Uploading ${queue.first().meta.name}" +
                    if (queue.size > 1) {
                        " (+${queue.size - 1} queued)"
                    } else {
                        ""
                    }
            else -> "TeleVault upload"
        }
        val notification = BackupNotifications.manualUploadNotification(
            applicationContext, slotId, title, text, paused,
        )
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(
                BackupNotifications.MANUAL_UPLOAD_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(
                BackupNotifications.MANUAL_UPLOAD_NOTIFICATION_ID,
                notification,
            )
        }
    }

    override suspend fun doWork(): Result {
        val context = applicationContext
        val queue = ManualUploadQueueStore.load(context, slotId)
        if (queue.isEmpty()) {
            BackupNotifications.clearManualUpload(context)
            return Result.success()
        }
        if (ManualUploadQueueStore.isPaused(context, slotId)) {
            // The user's Pause survives a kill and a flood wake:
            // only their Resume starts the queue again.
            Diagnostics.log(
                "upload",
                "manual queue for $slotId is paused; wake-up does nothing",
            )
            return Result.success()
        }
        val repository = RepositoryProvider.get(context)
        if (repository.isManualQueueProcessing(slotId)) {
            // The queue run in this process owns the queue (the
            // app stayed alive through the flood wait). This
            // check has nothing to do; if that run later dies
            // with the process, WorkManager reschedules it and
            // the next flood wake covers the wait.
            Diagnostics.log(
                "upload",
                "manual queue for $slotId already processing; " +
                    "wake-up check done",
            )
            return Result.success()
        }
        if (checkOnly) {
            // Woke up after a kill (or the run was stopped):
            // hand the queue to a real run.
            Diagnostics.log(
                "upload",
                "manual queue wake-up for $slotId: " +
                    "${queue.size} file(s) still queued, re-queueing run",
            )
            ManualUploadScheduler.enqueueRun(
                context, slotId, forceFresh = true,
            )
            return Result.success()
        }
        // Never upload into whichever account the UI is on: if a
        // different account's client is running, wait (retry with
        // backoff) until the user switches back or closes the app,
        // when this worker starts the slot's own session.
        if (repository.isStarted && repository.activeSlot.value != slotId) {
            Diagnostics.log(
                "upload",
                "manual queue for $slotId waiting: TeleVault is open " +
                    "on ${repository.activeSlot.value}",
            )
            BackupNotifications.showManualUpload(
                context, slotId,
                "TeleVault upload waiting",
                "${queue.size} file(s) queued. They upload when you " +
                    "switch back to that account or close the app.",
                paused = false,
            )
            return Result.retry()
        }
        if (!repository.isStarted) {
            val (credentials, _) = CredentialResolver.resolve(
                SecretStore(context, slotId),
            )
            if (credentials == null) {
                Diagnostics.log(
                    "upload",
                    "manual queue for $slotId waiting: setup not finished",
                )
                return Result.retry()
            }
            selfStartedSession = true
            restoreSlot = AccountStore.activeSlot(context)
            repository.start(credentials, slotId)
            when (repository.awaitAuthReady(AUTH_WAIT_MS)) {
                AuthState.Ready -> Unit
                AuthState.Starting, AuthState.WaitTdlibParameters -> {
                    Diagnostics.log(
                        "upload", "TDLib not ready yet; retrying later",
                    )
                    closeSelfStartedSession(repository)
                    return Result.retry()
                }
                else -> {
                    // Logged out / needs OTP: keep the queue, wait
                    // for the user to log in (app start re-queues).
                    Diagnostics.log(
                        "upload",
                        "manual queue for $slotId waiting for login",
                    )
                    closeSelfStartedSession(repository)
                    return Result.success()
                }
            }
        }
        runCatching {
            setForeground(foregroundInfo("Uploading…", paused = false))
        }.onFailure {
            Diagnostics.log(
                "upload", "manual setForeground refused: ${it.message}",
            )
            BackupNotifications.showManualUpload(
                context, slotId, "TeleVault upload", "Uploading…",
                paused = false,
            )
        }
        try {
            val result = coroutineScope {
                val progressJob = launch {
                    collectTransferProgress(repository)
                }
                try {
                    repository.processManualUploadQueue(slotId)
                } finally {
                    progressJob.cancel()
                }
            }
            Diagnostics.log(
                "upload",
                "manual queue run for $slotId ended: ${result.outcome} " +
                    "uploaded=${result.uploaded} " +
                    "duplicates=${result.duplicates} " +
                    "failed=${result.failed} " +
                    "remaining=${result.remaining}",
            )
            return when (result.outcome) {
                TelegramRepository.ManualQueueOutcome.Busy,
                TelegramRepository.ManualQueueOutcome.WaitingAccount ->
                    Result.retry()
                else -> {
                    if (result.remaining == 0) {
                        ManualUploadScheduler.cancelWake(context, slotId)
                        BackupNotifications.clearManualUpload(context)
                        if (!AppForeground.isForeground &&
                            (result.uploaded > 0 || result.failed > 0)
                        ) {
                            BackupNotifications.showManualUploadDone(
                                context, result.summary,
                            )
                        }
                    }
                    Result.success()
                }
            }
        } catch (e: CancellationException) {
            // System stopped the worker (constraints lost, FGS
            // timeout): pause the TDLib upload, keep the queue.
            // WorkManager reschedules the run; the flood wake
            // covers a wait that outlives this process.
            if (repository.isManualTransferActive()) {
                repository.pauseUpload()
            }
            Diagnostics.log(
                "upload",
                "manual queue run cancelled; queue kept for $slotId",
            )
            throw e
        } finally {
            closeSelfStartedSession(repository)
        }
    }

    private suspend fun closeSelfStartedSession(
        repository: TelegramRepository,
    ) {
        if (!selfStartedSession) return
        selfStartedSession = false
        if (AppForeground.isForeground) {
            AccountStore.setActiveSlot(applicationContext, slotId)
        } else {
            runCatching { repository.closeBackupSession(restoreSlot) }
                .onFailure {
                    Diagnostics.log(
                        "upload",
                        "closing manual-upload session failed: ${it.message}",
                    )
                }
        }
    }

    /** Mirrors transfer state (incl. flood countdown) to the notification. */
    private suspend fun collectTransferProgress(
        repository: TelegramRepository,
    ) {
        var lastNotifyMs = 0L
        repository.transfer.collect { transfer ->
            if (!repository.isManualQueueProcessing(slotId) &&
                transfer.phase == TransferPhase.Idle
            ) {
                return@collect
            }
            val now = System.currentTimeMillis()
            val force = transfer.phase == TransferPhase.Paused ||
                transfer.isTerminal
            if (!force && now - lastNotifyMs < 2_000) return@collect
            lastNotifyMs = now
            val queue = ManualUploadQueueStore.load(
                applicationContext, slotId,
            )
            val title = when {
                transfer.phase == TransferPhase.Paused ->
                    "TeleVault upload paused"
                transfer.phase == TransferPhase.RateLimited ->
                    "Telegram rate limit — upload waiting"
                queue.isNotEmpty() ->
                    "Uploading ${queue.first().meta.name}" +
                        if (queue.size > 1) {
                            " (+${queue.size - 1} queued)"
                        } else {
                            ""
                        }
                else -> "TeleVault upload"
            }
            BackupNotifications.showManualUpload(
                applicationContext, slotId, title,
                transfer.message.ifBlank { "Uploading…" },
                paused = transfer.phase == TransferPhase.Paused,
            )
        }
    }

    companion object {
        private const val AUTH_WAIT_MS = 90_000L
    }
}
