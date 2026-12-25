package app.televault.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.televault.backup.BackupPermissions
import app.televault.backup.BackupScheduler
import app.televault.backup.MediaAccess
import app.televault.core.BackupLogic
import app.televault.core.BackupNetwork
import app.televault.core.BackupSchedule
import app.televault.core.MediaKind
import app.televault.core.formatBytes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings > Auto Backup. Main UI is English; permission explanations are
 * bilingual (English + Bangla) because that is where users get stuck.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AutoBackupCard(viewModel: AppViewModel) {
    val context = LocalContext.current
    val settings by viewModel.backupSettings.collectAsState()
    val progress by viewModel.backupProgress.collectAsState()
    val counts by viewModel.backupCounts.collectAsState()
    val sourceFolders by viewModel.sourceFolders.collectAsState()
    val sourceFoldersLoading by viewModel.sourceFoldersLoading.collectAsState()
    val accounts by viewModel.accounts.collectAsState()
    val activeAccount = accounts.firstOrNull { it.isActive }
    val duplicateCount by viewModel.duplicateCount.collectAsState()
    val duplicateBusy by viewModel.duplicateBusy.collectAsState()
    var showRemoveDuplicates by remember { mutableStateOf(false) }

    var mediaAccess by remember { mutableStateOf(BackupPermissions.mediaAccess(context)) }
    var notifications by remember {
        mutableStateOf(BackupPermissions.notificationsGranted(context))
    }
    var batteryExempt by remember { mutableStateOf(isBatteryExempt(context)) }
    var transports by remember { mutableStateOf(BackupScheduler.currentTransports(context)) }
    var charging by remember { mutableStateOf(BackupScheduler.isCharging(context)) }

    fun refreshPermissions() {
        mediaAccess = BackupPermissions.mediaAccess(context)
        notifications = BackupPermissions.notificationsGranted(context)
        batteryExempt = isBatteryExempt(context)
        transports = BackupScheduler.currentTransports(context)
        charging = BackupScheduler.isCharging(context)
        viewModel.refreshBackupSettings()
        viewModel.refreshSourceFolders()
    }

    LaunchedEffect(Unit) { viewModel.refreshSourceFolders() }

    // Permission can change in system Settings while we are backgrounded.
    val activity = context as? ComponentActivity
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshPermissions()
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    var enableAfterPermission by remember { mutableStateOf(false) }
    val mediaLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        refreshPermissions()
        if (enableAfterPermission) {
            enableAfterPermission = false
            // Only turn backup ON once permission actually exists;
            // denied must not leave an ON switch that does nothing.
            if (BackupPermissions.mediaAccess(context) != MediaAccess.None) {
                viewModel.setBackupEnabled(true)
            } else {
                viewModel.showNotice(
                    "Auto Backup stays off: photo/video permission was not granted.",
                )
            }
        }
    }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refreshPermissions() }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Auto Backup", style = MaterialTheme.typography.titleMedium)
                Switch(
                    checked = settings.enabled,
                    onCheckedChange = { enabled ->
                        if (enabled && mediaAccess == MediaAccess.None) {
                            enableAfterPermission = true
                            mediaLauncher.launch(
                                BackupPermissions.mediaPermissionsToRequest(),
                            )
                        } else {
                            viewModel.setBackupEnabled(enabled)
                        }
                    },
                )
            }
            Text(
                "Backs up to: " +
                    (activeAccount?.displayName?.takeIf { it.isNotBlank() }
                        ?: "this account") +
                    " (the account you are in). Every account has its " +
                    "own Auto Backup settings, folders and counts — " +
                    "switch account to configure that account's backup.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (activeAccount?.isDuplicate == true) {
                Text(
                    "This Telegram account is added twice in TeleVault. " +
                        "Auto Backup will not run for a duplicate " +
                        "account — remove the duplicate in " +
                        "Settings > Accounts.",
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                "All phone photos and videos back up to your Telegram, " +
                    "one folder per source folder (Camera, Screenshots, WhatsApp…). " +
                    "Photos and Videos stay separate. Originals on the phone are never deleted. " +
                        "Files over 1.9 GB upload in parts and join back exactly on download.",
                style = MaterialTheme.typography.bodySmall,
            )

            // ---- Permission ----
            when (mediaAccess) {
                MediaAccess.None -> {
                    Text(
                        "Photo/video permission is needed. " +
                            "ছবি ও ভিডিও ব্যাকআপের জন্য অনুমতি দরকার — " +
                            "\"Allow all\" বেছে নিলে সব ছবি-ভিডিও ব্যাকআপ হবে।",
                        color = MaterialTheme.colorScheme.error,
                    )
                    Button(
                        onClick = {
                            mediaLauncher.launch(
                                BackupPermissions.mediaPermissionsToRequest(),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Grant photo/video permission") }
                }
                MediaAccess.Partial -> {
                    Text(
                        "Limited access: only selected photos/videos will back up. " +
                            "শুধু বেছে দেওয়া ছবি-ভিডিও ব্যাকআপ হবে; সবগুলোর জন্য " +
                            "\"Allow all\" দিন।",
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(
                        onClick = {
                            mediaLauncher.launch(
                                BackupPermissions.mediaPermissionsToRequest(),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Allow all photos and videos") }
                }
                MediaAccess.Full -> Text(
                    "Photo/video permission: granted (all).",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!notifications && Build.VERSION.SDK_INT >= 33) {
                OutlinedButton(
                    onClick = {
                        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Allow backup notifications") }
                Text(
                    "Without notifications, backup still runs but progress is only visible here. " +
                        "নোটিফিকেশন না দিলেও ব্যাকআপ চলবে, অগ্রগতি শুধু এই স্ক্রিনে দেখা যাবে।",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            // ---- Schedule ----
            Text("Schedule", style = MaterialTheme.typography.titleSmall)
            ChipRows(
                options = BackupSchedule.entries.map { it.label },
                selectedIndex = BackupSchedule.entries.indexOf(settings.schedule),
                onSelect = { viewModel.setBackupSchedule(BackupSchedule.entries[it]) },
            )
            if (settings.schedule == BackupSchedule.Immediately) {
                Text(
                    "New photos/videos are picked up within about 15 minutes " +
                        "(sooner while the app is open). Android does not allow " +
                        "a closed app to react the exact second a photo is taken.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            // ---- Network ----
            Text("Network", style = MaterialTheme.typography.titleSmall)
            ChipRows(
                options = BackupNetwork.entries.map { it.label },
                selectedIndex = BackupNetwork.entries.indexOf(settings.network),
                onSelect = { viewModel.setBackupNetwork(BackupNetwork.entries[it]) },
            )
            if (settings.network != BackupNetwork.WifiOnly) {
                Text(
                    "Warning: mobile data will be used. Large videos can use " +
                        "a lot of data. সতর্কতা: মোবাইল ডাটা খরচ হবে — বড় " +
                        "ভিডিওতে অনেক ডাটা লাগতে পারে।",
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Only while charging")
                    Text(
                        "Saves battery; backup waits until the phone is plugged in.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(
                    checked = settings.chargingOnly,
                    onCheckedChange = { viewModel.setBackupChargingOnly(it) },
                )
            }

            // ---- Source folders ----
            Text("Folders to back up", style = MaterialTheme.typography.titleSmall)
            Text(
                "Tick the phone folders that should back up. App icon/cache " +
                    "folders (drawable-*, mipmap-*, …) are never backed up and " +
                    "do not appear here.",
                style = MaterialTheme.typography.bodySmall,
            )
            when {
                mediaAccess == MediaAccess.None -> Text(
                    "Grant photo/video permission above to see your folders.",
                    style = MaterialTheme.typography.bodySmall,
                )
                sourceFoldersLoading && sourceFolders.isEmpty() -> Text(
                    "Scanning folders…",
                    style = MaterialTheme.typography.bodySmall,
                )
                sourceFolders.isEmpty() -> Text(
                    "No photo/video folders found yet.",
                    style = MaterialTheme.typography.bodySmall,
                )
                else -> {
                    val selectedCount = sourceFolders.count {
                        BackupLogic.isSourceFolderSelected(
                            it.folderKey,
                            settings.excludedSourceFolders,
                            settings.knownSourceFolders,
                        )
                    }
                    Text(
                        "$selectedCount of ${sourceFolders.size} folders selected",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (selectedCount == 0) {
                        Text(
                            "No folder ticked for this account yet — " +
                                "nothing will back up until you tick " +
                                "at least one folder below.",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.setAllSourceFoldersEnabled(true) },
                        ) { Text("Select all") }
                        OutlinedButton(
                            onClick = { viewModel.setAllSourceFoldersEnabled(false) },
                        ) { Text("Select none") }
                        OutlinedButton(
                            onClick = { viewModel.refreshSourceFolders() },
                        ) { Text("Refresh list") }
                    }
                    sourceFolders.forEach { folder ->
                        val selected = BackupLogic.isSourceFolderSelected(
                            folder.folderKey,
                            settings.excludedSourceFolders,
                            settings.knownSourceFolders,
                        )
                        val isNewFolder = settings.knownSourceFolders != null &&
                            folder.folderKey !in settings.knownSourceFolders!!
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = selected,
                                onCheckedChange = {
                                    viewModel.setSourceFolderEnabled(folder.folderKey, it)
                                },
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    folder.bucketName + when (folder.kind) {
                                        MediaKind.Photo -> " (Photos)"
                                        MediaKind.Video -> " (Videos)"
                                        MediaKind.File -> " (Files)"
                                    },
                                )
                                Text(
                                    "${folder.itemCount} item(s) • " +
                                        formatBytes(folder.totalBytes) +
                                        if (isNewFolder) {
                                            " • new folder, tick to back up"
                                        } else {
                                            ""
                                        },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Include very small photos")
                    Text(
                        "Photos under 10 KB are skipped by default — they are " +
                            "usually app icons/thumbnails, not real photos. " +
                            "Turn this on only if you really want them.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(
                    checked = settings.includeSmallPhotos,
                    onCheckedChange = { viewModel.setIncludeSmallPhotos(it) },
                )
            }

            // ---- Status ----
            // Remaining before a run scans: ticked folders' items
            // count too, so ticking a 1-item folder shows
            // Remaining: 1 at once instead of 0 (2026-12-25).
            val selectedFolders = sourceFolders.filter {
                BackupLogic.isSourceFolderSelected(
                    it.folderKey,
                    settings.excludedSourceFolders,
                    settings.knownSourceFolders,
                )
            }
            val remaining = BackupLogic.remainingEstimate(
                pending = counts.pending,
                done = counts.done,
                selectedItems = selectedFolders.sumOf { it.itemCount },
            )
            Text(
                "Backed up: ${counts.done}  •  Remaining: $remaining" +
                    if (counts.failed > 0) "  •  Failed: ${counts.failed}" else "",
            )
            Text(
                "Last backup run: " + if (settings.lastRunFinishedMs > 0) {
                    formatDateTime(settings.lastRunFinishedMs)
                } else {
                    "never"
                },
            )
            if (settings.enabled && !progress.running) {
                val now = System.currentTimeMillis()
                val dueAt = BackupLogic.dueAtMs(
                    settings.schedule, settings.lastRunFinishedMs,
                )
                val waits = BackupLogic.waitingFor(
                    network = settings.network,
                    chargingOnly = settings.chargingOnly,
                    paused = settings.paused,
                    isWifi = transports.first,
                    isMobile = transports.second,
                    isCharging = charging,
                )
                val kind = BackupLogic.statusKind(
                    schedule = settings.schedule,
                    paused = settings.paused,
                    foldersSelected = selectedFolders.size,
                    remaining = remaining,
                    due = now >= dueAt,
                    waits = waits,
                )
                Text(
                    when (kind) {
                        BackupLogic.BackupStatusKind.Paused ->
                            "Auto Backup is paused and will not run until you tap Resume below."
                        BackupLogic.BackupStatusKind.NoFolders ->
                            "No folder ticked for this account yet — " +
                                "tick a folder above and backup starts " +
                                "by itself."
                        BackupLogic.BackupStatusKind.DueNow ->
                            "Backup is due now and your conditions are " +
                                "met — it starts by itself. Tap Back " +
                                "up now to start it immediately."
                        BackupLogic.BackupStatusKind.Waiting ->
                            "Backup is due now. Waiting for: " +
                                waits.joinToString(" and ") {
                                    BackupLogic.waitLabel(it)
                                } +
                                ". It starts by itself when that is " +
                                "available; your network/charging " +
                                "choice is unchanged."
                        BackupLogic.BackupStatusKind.ImmediatelyUpToDate ->
                            "Everything ticked is backed up. New " +
                                "photos/videos back up within about " +
                                "15 minutes (sooner while the app is " +
                                "open)" +
                                if (waits.isEmpty()) {
                                    "."
                                } else {
                                    ", waiting for " +
                                        waits.joinToString(" and ") {
                                            BackupLogic.waitLabel(it)
                                        } + "."
                                }
                        BackupLogic.BackupStatusKind.NextDue ->
                            "Next backup due ${formatDateTime(dueAt)}" +
                                " (${settings.schedule.label.lowercase()}, " +
                                settings.network.label.lowercase() +
                                (if (settings.chargingOnly) {
                                    ", only while charging"
                                } else {
                                    ""
                                }) +
                                "). If it is missed, it runs as soon as " +
                                "those conditions are met."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                // Queued is only claimed when a run really is in
                // the queue, with what it waits for.
                val queued = remember(settings, progress) {
                    activeAccount?.slotId?.let {
                        BackupScheduler.queuedManual(context, it)
                    }
                }
                if (queued != null) {
                    Text(
                        "A backup run for this account is queued" +
                            if (waits.isEmpty()) {
                                " and will start by itself."
                            } else {
                                ", waiting for " +
                                    waits.joinToString(" and ") {
                                        BackupLogic.waitLabel(it)
                                    } + "."
                            },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (settings.lastAttemptMs > 0 &&
                settings.lastAttemptOutcome.isNotBlank()
            ) {
                Text(
                    "Last attempt: ${formatDateTime(settings.lastAttemptMs)} — " +
                        settings.lastAttemptOutcome,
                    style = MaterialTheme.typography.bodySmall,
                )
            } else if (settings.lastRunSummary.isNotBlank()) {
                Text(settings.lastRunSummary, style = MaterialTheme.typography.bodySmall)
            }

            if (progress.running) {
                if (progress.slotId.isNotBlank() &&
                    activeAccount != null &&
                    progress.slotId != activeAccount.slotId
                ) {
                    Text(
                        "Backup for " +
                            (accounts.firstOrNull {
                                it.slotId == progress.slotId
                            }?.displayName ?: "another account") +
                            " is running. This account's backup " +
                            "queues after it.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                LinearProgressIndicator(
                    progress = { progress.fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    buildString {
                        if (progress.totalToDo > 0) {
                            append("${progress.finishedThisRun} of ${progress.totalToDo} done")
                        }
                        if (progress.alreadyBackedUp > 0) {
                            append(
                                " • ${progress.alreadyBackedUp} already backed up",
                            )
                        }
                        if (progress.currentFileName.isNotBlank()) {
                            append(" • ${progress.currentFileName}")
                        }
                        if (progress.partInfo.isNotBlank()) {
                            append(" • ${progress.partInfo}")
                        }
                        if (progress.currentFileBytesTotal > 0) {
                            append(
                                " • ${formatBytes(progress.currentFileBytesDone)} / " +
                                    formatBytes(progress.currentFileBytesTotal),
                            )
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                if (progress.message.isNotBlank()) {
                    Text(progress.message, style = MaterialTheme.typography.bodySmall)
                }
                if (progress.floodResumeAtMs > System.currentTimeMillis()) {
                    // Flood wait (1.0.14): when it resumes by
                    // itself, so closing the app is a safe choice.
                    Text(
                        "Telegram rate limit — backup continues " +
                            "automatically at " +
                            formatDateTime(progress.floodResumeAtMs) +
                            ". No need to tap Retry; you can close " +
                            "the app. Pause/Cancel still work.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (progress.paused) {
                        Button(onClick = { viewModel.resumeBackup() }) { Text("Resume") }
                    } else {
                        OutlinedButton(onClick = { viewModel.pauseBackup() }) {
                            Text("Pause")
                        }
                    }
                    OutlinedButton(onClick = { viewModel.cancelBackup() }) {
                        Text("Cancel backup")
                    }
                }
            } else {
                if (settings.paused) {
                    Button(
                        onClick = { viewModel.resumeBackup() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Resume Auto Backup") }
                }
                Button(
                    onClick = { viewModel.backUpNow() },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Back up now") }
                Text(
                    "\"Back up now\" starts immediately and ignores the schedule " +
                        "and charging rule, but still respects the network choice above.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            // ---- Duplicate copies cleanup ----
            Text(
                "Duplicate copies on Telegram",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                when {
                    duplicateBusy -> "Checking Telegram…"
                    duplicateCount == null ->
                        "If a file was uploaded twice into the same folder, " +
                            "the extra copies can be removed. One copy of " +
                            "each file always stays."
                    duplicateCount == 0 -> "No duplicate copies found."
                    else -> "$duplicateCount duplicate " +
                        "cop${if (duplicateCount == 1) "y" else "ies"} found. " +
                        "Removing keeps one copy of each file."
                },
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { viewModel.checkDuplicates() },
                    enabled = !duplicateBusy && !progress.running,
                ) { Text("Check for duplicates", maxLines = 1) }
                if ((duplicateCount ?: 0) > 0) {
                    Button(
                        onClick = { showRemoveDuplicates = true },
                        enabled = !duplicateBusy && !progress.running,
                    ) { Text("Remove duplicates", maxLines = 1) }
                }
            }
            if (showRemoveDuplicates) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { showRemoveDuplicates = false },
                    title = { Text("Remove duplicate copies?") },
                    text = {
                        Text(
                            "$duplicateCount extra cop" +
                                "${if (duplicateCount == 1) "y" else "ies"} will be " +
                                "deleted from Telegram. One copy of each file " +
                                "stays, and backup will keep recognising it. " +
                                "This cannot be undone.",
                        )
                    },
                    confirmButton = {
                        Button(onClick = {
                            showRemoveDuplicates = false
                            viewModel.removeDuplicates()
                        }) { Text("Remove") }
                    },
                    dismissButton = {
                        androidx.compose.material3.TextButton(
                            onClick = { showRemoveDuplicates = false },
                        ) { Text("Cancel") }
                    },
                )
            }

            // ---- HyperOS / battery ----
            Text("Background permission (Xiaomi/HyperOS)", style = MaterialTheme.typography.titleSmall)
            Text(
                if (batteryExempt) {
                    "Battery: unrestricted for TeleVault. Also enable Autostart " +
                        "for TeleVault in the Security app so backup can run " +
                        "after a restart."
                } else {
                    "HyperOS may delay or stop background backup. Set TeleVault " +
                        "battery to \"No restrictions\" and enable Autostart: " +
                        "ব্যাটারি সেটিংসে TeleVault-কে \"No restrictions\" করুন " +
                        "এবং Security অ্যাপ থেকে Autostart চালু করুন, নইলে " +
                        "ব্যাকআপ দেরি হতে পারে।"
                },
                style = MaterialTheme.typography.bodySmall,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OutlinedButton(onClick = { openBatterySettings(context) }) {
                    Text("Battery settings", maxLines = 1)
                }
                OutlinedButton(onClick = { openAutostartSettings(context) }) {
                    Text("Autostart", maxLines = 1)
                }
                OutlinedButton(onClick = { openAppSettings(context) }) {
                    Text("App settings", maxLines = 1)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipRows(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        options.forEachIndexed { index, label ->
            FilterChip(
                selected = index == selectedIndex,
                onClick = { onSelect(index) },
                label = { Text(label, maxLines = 1) },
            )
        }
    }
}

private fun formatDateTime(ms: Long): String =
    SimpleDateFormat("d MMM, h:mm a", Locale.US).format(Date(ms))

private fun isBatteryExempt(context: Context): Boolean {
    val power = context.getSystemService(PowerManager::class.java) ?: return false
    return power.isIgnoringBatteryOptimizations(context.packageName)
}

private fun openAppSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}"),
            ),
        )
    }
}

private fun openBatterySettings(context: Context) {
    val opened = runCatching {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }.isSuccess
    if (!opened) openAppSettings(context)
}

private fun openAutostartSettings(context: Context) {
    // Xiaomi/HyperOS autostart manager; fall back to app settings elsewhere.
    val xiaomi = Intent().apply {
        component = ComponentName(
            "com.miui.securitycenter",
            "com.miui.permcenter.autostart.AutoStartManagementActivity",
        )
    }
    val opened = runCatching { context.startActivity(xiaomi) }.isSuccess
    if (!opened) openAppSettings(context)
}
