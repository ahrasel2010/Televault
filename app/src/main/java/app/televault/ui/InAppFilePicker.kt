package app.televault.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import app.televault.core.Diagnostics
import app.televault.core.formatBytes
import app.televault.core.mediaKindOf
import app.televault.core.sourceFolderNameFromParentPath
import app.televault.core.uploadFolderNameFor
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * In-app document picker: browse the phone's storage and mark files.
 *
 * Why this exists: the system document picker (ACTION_OPEN_DOCUMENT /
 * HyperOS DocumentsUI) silently returned "cancelled" on the owner's
 * Xiaomi 13 (0.4.3 phone test: "Choose files / documents instead"
 * closed the dialog and nothing opened, no error). TeleVault already
 * has All files access for its Files tab, so picking documents inside
 * the app always opens, works the same in the Vault and the Gallery,
 * and never backgrounds the app (so the Vault cannot lock mid-pick).
 * The phone's built-in picker stays available as a clearly
 * visible button at the bottom of the sheet, next to
 * Cancel/confirm. The sheet stays open underneath while it
 * runs, so cancelling it returns here with ticked files
 * intact, and ticked files upload together with whatever
 * the phone picker returns.
 *
 * Selection is kept across folders, so files from several folders can
 * be picked in one go. Cancel returns to the exact screen that opened
 * this dialog; nothing is moved until the confirm button is tapped.
 */
@Composable
fun InAppFilePickerDialog(
    title: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onPicked: (List<File>) -> Unit,
    /** Ticked in-app files, so they can upload with the phone pick. */
    onUseSystemPicker: (List<File>) -> Unit,
    /** Called before leaving for system Settings (Vault grace). */
    onLeaveForSettings: () -> Unit = {},
    /**
     * Cloud Upload routing: explain that each file lands in the
     * TeleVault folder named after its phone folder, and show the
     * destinations of the current selection.
     */
    sourceRouting: Boolean = false,
    /**
     * Message shown inside the sheet above the phone-picker
     * button (e.g. the phone picker closed without opening).
     * A global notice would hide behind this dialog window.
     */
    externalNotice: String? = null,
) {
    val context = LocalContext.current
    val root = remember {
        @Suppress("DEPRECATION")
        Environment.getExternalStorageDirectory() ?: File("/storage/emulated/0")
    }
    var hasAccess by remember { mutableStateOf(pickerHasAllFilesAccess(context)) }
    // The grant happens in system Settings; poll so coming back just
    // works, and a revoke returns to the explanation instead of errors.
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_500)
            hasAccess = pickerHasAllFilesAccess(context)
        }
    }

    var currentDirPath by remember { mutableStateOf(root.absolutePath) }
    val currentDir = File(currentDirPath)
    var entries by remember { mutableStateOf<List<File>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selectedSizes by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }

    LaunchedEffect(currentDirPath, hasAccess) {
        if (!hasAccess) return@LaunchedEffect
        loading = true
        val result = withContext(Dispatchers.IO) {
            runCatching {
                currentDir.listFiles()
                    ?.filter { !it.name.startsWith(".") }
                    ?.sortedWith(
                        compareByDescending<File> { it.isDirectory }
                            .thenBy { it.name.lowercase() },
                    )
            }.getOrNull()
        }
        if (result == null) {
            entries = emptyList()
            loadError = "This folder cannot be read. Android may " +
                "protect it even with All files access."
        } else {
            entries = result
            loadError = null
        }
        loading = false
    }

    fun navigateTo(dir: File) {
        currentDirPath = dir.absolutePath
        query = ""
    }

    BackHandler {
        if (hasAccess && currentDir != root) {
            currentDir.parentFile?.let { navigateTo(it) } ?: onDismiss()
        } else {
            onDismiss()
        }
    }

    val shortcuts = remember(root) {
        listOf("Download", "Documents", "DCIM", "Pictures", "Movies", "Music")
            .map { File(root, it) }
            .filter { it.isDirectory }
    }
    val visible = remember(entries, query) {
        if (query.isBlank()) {
            entries
        } else {
            entries.filter { it.name.contains(query, ignoreCase = true) }
        }
    }
    val selectedCount = selectedPaths.size
    val selectedBytes = selectedSizes.values.sum()

    // Custom dialog (not AlertDialog) so the bottom action area —
    // "Use phone picker" plus Cancel/confirm — is always visible.
    // In an AlertDialog the phone-picker button sat inside the
    // scrolling text area below the file list and was off-screen
    // on the owner's phone (0.5.0 screenshot): effectively hidden.
    Dialog(onDismissRequest = onDismiss) {
        Card(
            shape = RoundedCornerShape(28.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .heightIn(max = 680.dp)
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                if (sourceRouting) {
                    Text(
                        "Each file goes to a TeleVault folder named " +
                            "after the phone folder it is in — photos " +
                            "and videos get (Photos)/(Videos), other " +
                            "files keep the folder name. Tick files " +
                            "from several folders and each goes to " +
                            "its own.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!hasAccess) {
                    Text(
                        "To browse documents inside TeleVault, allow " +
                            "\"All files access\" for TeleVault. Or use " +
                            "the phone picker below.",
                    )
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            onLeaveForSettings()
                            openPickerAllFilesSettings(context)
                        },
                    ) { Text("Allow All files access") }
                } else {
                    // Breadcrumb: Internal storage / folder / …
                    val crumbs = pickerBreadcrumb(root, currentDir)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                    ) {
                        crumbs.forEachIndexed { index, crumb ->
                            Text(
                                if (index == 0) "Internal storage" else crumb.name,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (index == crumbs.lastIndex) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .clickable { navigateTo(crumb) }
                                    .padding(vertical = 4.dp, horizontal = 2.dp),
                            )
                            if (index != crumbs.lastIndex) {
                                Text(
                                    "›",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(vertical = 4.dp),
                                )
                            }
                        }
                    }
                    if (shortcuts.isNotEmpty()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.horizontalScroll(
                                rememberScrollState(),
                            ),
                        ) {
                            shortcuts.forEach { dir ->
                                FilterChip(
                                    selected = currentDir == dir,
                                    onClick = { navigateTo(dir) },
                                    label = { Text(dir.name) },
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text("Search this folder") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 340.dp),
                    ) {
                        when {
                            loading -> CircularProgressIndicator(
                                modifier = Modifier.align(Alignment.Center),
                            )
                            loadError != null -> Text(loadError!!)
                            visible.isEmpty() -> Text(
                                if (query.isBlank()) {
                                    "This folder is empty."
                                } else {
                                    "Nothing matches \"$query\" here."
                                },
                            )
                            else -> LazyColumn(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement =
                                    Arrangement.spacedBy(8.dp),
                            ) {
                                items(visible, key = { it.absolutePath }) { file ->
                                    PickerRow(
                                        file = file,
                                        checked = file.absolutePath in selectedPaths,
                                        onClick = {
                                            if (file.isDirectory) {
                                                navigateTo(file)
                                            } else if (
                                                file.absolutePath in selectedPaths
                                            ) {
                                                selectedPaths =
                                                    selectedPaths - file.absolutePath
                                                selectedSizes =
                                                    selectedSizes - file.absolutePath
                                            } else {
                                                selectedPaths =
                                                    selectedPaths + file.absolutePath
                                                selectedSizes = selectedSizes +
                                                    (file.absolutePath to file.length())
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                    Text(
                        when {
                            selectedCount == 0 ->
                                "Tap a folder to open it, tick files " +
                                    "to select."
                            sourceRouting -> {
                                val byFolder = selectedPaths.groupBy {
                                    val file = File(it)
                                    uploadFolderNameFor(
                                        sourceFolderNameFromParentPath(
                                            file.parentFile?.absolutePath,
                                        ),
                                        mediaKindOf("", file.name),
                                    )
                                }
                                "$selectedCount file(s) selected • " +
                                    formatBytes(selectedBytes) + " → " +
                                    byFolder.entries.joinToString(", ") {
                                        "${it.key} (${it.value.size})"
                                    }
                            }
                            else ->
                                "$selectedCount file(s) selected • " +
                                    formatBytes(selectedBytes)
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                }
                // Always visible at the bottom, next to
                // Cancel/confirm. The caller keeps this sheet open
                // underneath the system picker: cancelling there
                // returns here with the ticked selection intact,
                // and ticked files are passed along so they upload
                // together with the phone-picked files.
                if (externalNotice != null) {
                    Text(
                        externalNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        onUseSystemPicker(
                            selectedPaths.map { File(it) }
                                .filter { it.isFile },
                        )
                    },
                ) { Text("Use phone picker") }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(
                        8.dp, Alignment.End,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Button(
                        enabled = selectedCount > 0,
                        onClick = {
                            val files = selectedPaths.map { File(it) }
                                .filter { it.isFile }
                            Diagnostics.log(
                                "picker",
                                "in-app picker confirmed " +
                                    "${files.size} file(s)",
                            )
                            onPicked(files)
                        },
                    ) { Text("$confirmLabel ($selectedCount)") }
                }
            }
        }
    }
}

@Composable
private fun PickerRow(file: File, checked: Boolean, onClick: () -> Unit) {
    // Same rounded-card style as the Files screen.
    val contentColor = if (checked) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val metaColor = if (checked) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (checked) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
            contentColor = contentColor,
        ),
        border = BorderStroke(
            1.dp,
            if (checked) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            if (file.isDirectory) {
                Box(
                    modifier = Modifier
                        .size(width = 48.dp, height = 40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            MaterialTheme.colorScheme.primaryContainer,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "DIR",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme
                            .onPrimaryContainer,
                    )
                }
            } else {
                Checkbox(checked = checked, onCheckedChange = { onClick() })
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    file.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall,
                    color = contentColor,
                )
                Text(
                    buildString {
                        if (file.isDirectory) {
                            append("Folder")
                        } else {
                            append(formatBytes(file.length()))
                        }
                        val modified = file.lastModified()
                        if (modified > 0) {
                            append(" • ")
                            append(
                                java.text.SimpleDateFormat(
                                    "yyyy-MM-dd",
                                    java.util.Locale.US,
                                ).format(java.util.Date(modified)),
                            )
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = metaColor,
                    maxLines = 1,
                )
            }
            if (file.isDirectory) {
                Text("›", color = metaColor)
            }
        }
    }
}

private fun pickerBreadcrumb(root: File, current: File): List<File> {
    val rootPath = root.absolutePath
    val currentPath = current.absolutePath
    if (!currentPath.startsWith(rootPath)) return listOf(root, current)
    val relative = currentPath.removePrefix(rootPath).trim('/')
    if (relative.isEmpty()) return listOf(root)
    val crumbs = mutableListOf(root)
    var acc = root
    for (part in relative.split('/')) {
        acc = File(acc, part)
        crumbs += acc
    }
    return crumbs
}

private fun pickerHasAllFilesAccess(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
    }

private fun openPickerAllFilesSettings(context: Context) {
    val appIntent = Intent(
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        Uri.parse("package:${context.packageName}"),
    )
    try {
        context.startActivity(appIntent)
        return
    } catch (e: Exception) {
        Diagnostics.log("picker", "app settings intent failed: ${e.message}")
    }
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
        )
    }.onFailure {
        Diagnostics.log("picker", "settings intent failed: ${it.message}")
    }
}
