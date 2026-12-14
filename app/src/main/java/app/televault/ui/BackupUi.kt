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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import app.televault.backup.MediaAccess
import app.televault.core.BackupLogic
import app.televault.core.BackupNetwork
import app.televault.core.BackupSchedule
import app.televault.core.formatBytes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings > Auto Backup. Main UI is English; permission explanations are
 * bilingual (English + Bangla) because that is where users get stuck.
 */
@Composable
fun AutoBackupCard(viewModel: AppViewModel) {
    val context = LocalContext.current
    val settings by viewModel.backupSettings.collectAsState()
    val progress by viewModel.backupProgress.collectAsState()
    val counts by viewModel.backupCounts.collectAsState()

    var mediaAccess by remember { mutableStateOf(BackupPermissions.mediaAccess(context)) }
    var notifications by remember {
        mutableStateOf(BackupPermissions.notificationsGranted(context))
    }
    var batteryExempt by remember { mutableStateOf(isBatteryExempt(context)) }

    fun refreshPermissions() {
        mediaAccess = BackupPermissions.mediaAccess(context)
        notifications = BackupPermissions.notificationsGranted(context)
        batteryExempt = isBatteryExempt(context)
        viewModel.refreshBackupSettings()
    }

    // Permission can change in system Settings while we are backgrounded.
    val activity = context as? ComponentActivity
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshPermissions()
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    val mediaLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshPermissions() }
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
                            mediaLauncher.launch(
                                BackupPermissions.mediaPermissionsToRequest(),
                            )
                        }
                        viewModel.setBackupEnabled(enabled)
                    },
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

            // ---- Status ----
            Text(
                "Backed up: ${counts.done}  •  Remaining: ${counts.pending}" +
                    if (counts.failed > 0) "  •  Failed: ${counts.failed}" else "",
            )
            Text(
                "Last backup: " + if (settings.lastRunFinishedMs > 0) {
                    formatDateTime(settings.lastRunFinishedMs)
                } else {
                    "never"
                },
            )
            if (settings.enabled) {
                val next = BackupLogic.nextBackupEstimateMs(
                    settings.schedule,
                    settings.lastRunFinishedMs,
                    System.currentTimeMillis(),
                )
                Text(
                    "Next backup: about ${formatDateTime(next)}" +
                        " (when ${settings.network.label.lowercase()}" +
                        if (settings.chargingOnly) " and charging" else "" +
                        " conditions are met)",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (settings.lastRunSummary.isNotBlank()) {
                Text(settings.lastRunSummary, style = MaterialTheme.typography.bodySmall)
            }

            if (progress.running) {
                LinearProgressIndicator(
                    progress = { progress.fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    buildString {
                        if (progress.totalToDo > 0) {
                            append("${progress.finishedThisRun} of ${progress.totalToDo} done")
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { openBatterySettings(context) }) {
                    Text("Battery settings")
                }
                OutlinedButton(onClick = { openAutostartSettings(context) }) {
                    Text("Autostart")
                }
                OutlinedButton(onClick = { openAppSettings(context) }) {
                    Text("App settings")
                }
            }
        }
    }
}

@Composable
private fun ChipRows(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        options.chunked(3).forEachIndexed { rowIndex, rowOptions ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rowOptions.forEachIndexed { columnIndex, label ->
                    val index = rowIndex * 3 + columnIndex
                    FilterChip(
                        selected = index == selectedIndex,
                        onClick = { onSelect(index) },
                        label = { Text(label) },
                    )
                }
            }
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
