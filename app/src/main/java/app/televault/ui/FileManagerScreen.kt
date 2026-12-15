package app.televault.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.televault.core.FileManagerLogic
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Local file manager (Phase 3 remainder, ships with the Phase 4 build).
 *
 * TeleVault is a private app (not Play Store), so it uses All files access
 * (MANAGE_EXTERNAL_STORAGE, already in the manifest) and browses real
 * java.io.File paths from the internal-storage root. Upload/download are
 * handed back to the caller: this screen never talks to Telegram itself.
 *
 * All heavy IO (listing, copy/cut/delete, size scans) runs on
 * Dispatchers.IO with a progress dialog and cancel; the UI thread only
 * renders state.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FileManagerScreen(
    onUploadFiles: (List<File>) -> Unit,
    onUploadFolder: (File) -> Unit,
    onDownloadHere: (File) -> Unit,
    onNotice: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val root = remember {
        @Suppress("DEPRECATION")
        Environment.getExternalStorageDirectory() ?: File("/storage/emulated/0")
    }

    var hasAccess by remember { mutableStateOf(hasAllFilesAccess()) }
    // The grant happens in system Settings; poll while we are waiting so
    // coming back to the app just works, no manual "recheck" tap needed.
    LaunchedEffect(hasAccess) {
        while (!hasAccess) {
            delay(1_000)
            hasAccess = hasAllFilesAccess()
        }
    }

    var currentDir by remember { mutableStateOf(root) }
    var entries by remember { mutableStateOf<List<FileManagerLogic.Entry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableStateOf(0) }

    var query by remember { mutableStateOf("") }
    var showHidden by remember { mutableStateOf(false) }
    var sortMode by remember { mutableStateOf(FileManagerLogic.SortMode.NAME) }
    var selection by remember { mutableStateOf<Set<String>>(emptySet()) }
    var clipboard by remember { mutableStateOf<FmClipboard?>(null) }

    var renameTarget by remember { mutableStateOf<File?>(null) }
    var deleteTargets by remember { mutableStateOf<List<File>?>(null) }
    var propertiesTarget by remember { mutableStateOf<File?>(null) }
    var showNewFolder by remember { mutableStateOf(false) }
    var pendingPaste by remember { mutableStateOf<List<File>?>(null) } // conflicts
    var progress by remember { mutableStateOf<FmProgress?>(null) }
    var progressJob by remember { mutableStateOf<Job?>(null) }

    fun refresh() {
        refreshKey++
    }

    fun navigateTo(dir: File) {
        currentDir = dir
        selection = emptySet()
        query = ""
    }

    LaunchedEffect(currentDir, refreshKey, hasAccess) {
        if (!hasAccess) return@LaunchedEffect
        loading = true
        val result = withContext(Dispatchers.IO) {
            val children = try {
                currentDir.listFiles()
            } catch (e: SecurityException) {
                null
            }
            children?.map { child ->
                FileManagerLogic.Entry(
                    name = child.name,
                    path = child.absolutePath,
                    isDirectory = child.isDirectory,
                    sizeBytes = if (child.isDirectory) 0L else child.length(),
                    lastModifiedMillis = child.lastModified(),
                )
            }
        }
        if (result == null) {
            entries = emptyList()
            loadError = "This folder cannot be read. Android may protect it " +
                "even with All files access."
        } else {
            entries = result
            loadError = null
        }
        loading = false
    }

    val visible = remember(entries, showHidden, query, sortMode) {
        FileManagerLogic.sortEntries(
            FileManagerLogic.filterEntries(entries, showHidden, query),
            sortMode,
        )
    }

    BackHandler(enabled = hasAccess && (selection.isNotEmpty() || currentDir != root)) {
        when {
            selection.isNotEmpty() -> selection = emptySet()
            currentDir != root -> currentDir.parentFile?.let { navigateTo(it) }
        }
    }

    fun openEntry(file: File) {
        if (file.isDirectory) {
            navigateTo(file)
            return
        }
        scope.launch {
            val uri = withContext(Dispatchers.IO) { uriForOpen(context, file) }
            if (uri == null) {
                onNotice(
                    "This file cannot be opened directly yet. " +
                        "Add an external-path entry to file_paths.xml, or " +
                        "copy it to Download first.",
                )
                return@launch
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, FileManagerLogic.mimeTypeFor(file.name))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                context.startActivity(Intent.createChooser(intent, "Open with"))
            } catch (e: ActivityNotFoundException) {
                onNotice("No app on this phone can open ${file.name}.")
            }
        }
    }

    fun uploadSelected() {
        val files = selection.map { File(it) }.filter { it.isFile }
        val folders = selection.map { File(it) }.filter { it.isDirectory }
        if (files.isNotEmpty()) onUploadFiles(files)
        folders.forEach { onUploadFolder(it) }
        if (files.isEmpty() && folders.isEmpty()) {
            onNotice("Nothing selected to upload.")
        }
        selection = emptySet()
    }

    fun startPaste(policy: ConflictPolicy) {
        val clip = clipboard ?: return
        val destDir = currentDir
        pendingPaste = null
        progress = FmProgress(
            title = if (clip.cut) "Moving…" else "Copying…",
            currentName = "",
            doneBytes = 0,
            totalBytes = 0,
            doneCount = 0,
            totalCount = 0,
        )
        progressJob = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    performPaste(clip.files, clip.cut, destDir, policy) { p ->
                        progress = p.copy(
                            title = if (clip.cut) "Moving…" else "Copying…",
                        )
                    }
                }
                clipboard = null
                selection = emptySet()
                onNotice(result.summary(if (clip.cut) "Moved" else "Copied"))
            } catch (e: CancellationException) {
                onNotice("Cancelled. Anything already finished stays as it is.")
            } catch (e: Exception) {
                onNotice("Paste failed: ${e.message ?: "unknown error"}")
            } finally {
                progress = null
                progressJob = null
                refresh()
            }
        }
    }

    fun requestPaste() {
        val clip = clipboard ?: return
        // Refuse recursive paste before doing anything.
        val blocked = clip.files.firstOrNull {
            !FileManagerLogic.canPasteInto(it, currentDir)
        }
        if (blocked != null) {
            onNotice(
                "\"${blocked.name}\" cannot be pasted into itself or a " +
                    "folder inside it.",
            )
            return
        }
        if (clip.cut && clip.files.all { it.parentFile?.absolutePath == currentDir.absolutePath }) {
            onNotice("Those items are already in this folder.")
            clipboard = null
            return
        }
        val conflicts = clip.files.filter { File(currentDir, it.name).exists() }
        if (conflicts.isEmpty()) {
            startPaste(ConflictPolicy.KEEP_BOTH)
        } else {
            pendingPaste = conflicts
        }
    }

    fun startDelete(targets: List<File>) {
        deleteTargets = null
        progress = FmProgress("Deleting…", "", 0, 0, 0, targets.size)
        progressJob = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    performDelete(targets) { p -> progress = p }
                }
                selection = emptySet()
                onNotice(
                    buildString {
                        append("Deleted ${result.deleted} item(s).")
                        if (result.failed > 0) {
                            append(" ${result.failed} could not be deleted.")
                        }
                    },
                )
            } catch (e: CancellationException) {
                onNotice("Delete cancelled.")
            } finally {
                progress = null
                progressJob = null
                refresh()
            }
        }
    }

    if (!hasAccess) {
        AllFilesAccessPane(
            onOpenSettings = { openAllFilesSettings(context, onNotice) },
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Breadcrumb: Internal storage › DCIM › Camera
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val crumbs = remember(currentDir, root) { breadcrumb(root, currentDir) }
            crumbs.forEachIndexed { index, dir ->
                if (index > 0) Text("›", style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { navigateTo(dir) }) {
                    Text(
                        if (dir == root) "Internal storage" else dir.name,
                        maxLines = 1,
                    )
                }
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Search in this folder") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (currentDir != root) {
                OutlinedButton(
                    onClick = { currentDir.parentFile?.let { navigateTo(it) } },
                ) { Text("Up") }
            }
            OutlinedButton(onClick = { showNewFolder = true }) {
                Text("New folder")
            }
            Button(onClick = { onDownloadHere(currentDir) }) {
                Text("Download TeleVault file here")
            }
            clipboard?.let { clip ->
                Button(onClick = { requestPaste() }) {
                    Text(
                        "Paste ${clip.files.size} item(s)" +
                            if (clip.cut) " (move)" else "",
                    )
                }
                OutlinedButton(onClick = { clipboard = null }) {
                    Text("Clear clipboard")
                }
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            FilterChip(
                selected = sortMode == FileManagerLogic.SortMode.NAME,
                onClick = { sortMode = FileManagerLogic.SortMode.NAME },
                label = { Text("Name") },
            )
            FilterChip(
                selected = sortMode == FileManagerLogic.SortMode.NEWEST,
                onClick = { sortMode = FileManagerLogic.SortMode.NEWEST },
                label = { Text("Newest") },
            )
            FilterChip(
                selected = sortMode == FileManagerLogic.SortMode.LARGEST,
                onClick = { sortMode = FileManagerLogic.SortMode.LARGEST },
                label = { Text("Largest") },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Hidden", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = showHidden, onCheckedChange = { showHidden = it })
            }
        }

        clipboard?.let { clip ->
            Text(
                (if (clip.cut) "Cut " else "Copied ") +
                    "${clip.files.size} item(s). Open the destination " +
                    "folder, then tap Paste.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        if (selection.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "${selection.size} selected",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Button(onClick = { uploadSelected() }) {
                            Text("Upload to TeleVault")
                        }
                        OutlinedButton(onClick = {
                            clipboard = FmClipboard(
                                selection.map { File(it) }, cut = false,
                            )
                            selection = emptySet()
                            onNotice("Copied. Open a folder and tap Paste.")
                        }) { Text("Copy") }
                        OutlinedButton(onClick = {
                            clipboard = FmClipboard(
                                selection.map { File(it) }, cut = true,
                            )
                            selection = emptySet()
                            onNotice("Cut. Open a folder and tap Paste to move.")
                        }) { Text("Cut") }
                        OutlinedButton(onClick = {
                            deleteTargets = selection.map { File(it) }
                        }) { Text("Delete") }
                        OutlinedButton(onClick = { selection = emptySet() }) {
                            Text("Clear")
                        }
                    }
                }
            }
        }

        Text(
            when {
                loading -> "Loading…"
                loadError != null -> loadError!!
                visible.size == 1 -> "1 item"
                else -> "${visible.size} items"
            },
            style = MaterialTheme.typography.bodySmall,
        )

        when {
            loading -> Unit
            loadError != null -> Unit
            visible.isEmpty() -> Text(
                if (query.isNotBlank()) {
                    "Nothing here matches \"$query\"."
                } else {
                    "This folder is empty."
                },
            )
            else -> {
                if (selection.isEmpty()) {
                    Text(
                        "Long-press to select. Use ⋮ on a folder to upload " +
                            "the whole folder.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                LazyColumn(modifier = Modifier.weight(1f)) {
                    items(visible, key = { it.path }) { entry ->
                        EntryRow(
                            entry = entry,
                            selected = entry.path in selection,
                            selectionMode = selection.isNotEmpty(),
                            onClick = {
                                if (selection.isNotEmpty()) {
                                    selection = toggle(selection, entry.path)
                                } else {
                                    openEntry(File(entry.path))
                                }
                            },
                            onLongClick = {
                                selection = toggle(selection, entry.path)
                            },
                            onOpen = { openEntry(File(entry.path)) },
                            onUpload = {
                                val file = File(entry.path)
                                if (file.isDirectory) {
                                    onUploadFolder(file)
                                } else {
                                    onUploadFiles(listOf(file))
                                }
                            },
                            onCopy = {
                                clipboard = FmClipboard(
                                    listOf(File(entry.path)), cut = false,
                                )
                                onNotice("Copied \"${entry.name}\".")
                            },
                            onCut = {
                                clipboard = FmClipboard(
                                    listOf(File(entry.path)), cut = true,
                                )
                                onNotice("Cut \"${entry.name}\".")
                            },
                            onRename = { renameTarget = File(entry.path) },
                            onDelete = { deleteTargets = listOf(File(entry.path)) },
                            onProperties = { propertiesTarget = File(entry.path) },
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }

    // ---------------- dialogs ----------------

    renameTarget?.let { target ->
        NameDialog(
            title = "Rename",
            initial = target.name,
            confirmLabel = "Rename",
            validate = { name ->
                when {
                    !FileManagerLogic.isValidName(name) ->
                        "That name is not allowed."
                    name.trim() != target.name &&
                        File(target.parentFile, name.trim()).exists() ->
                        "Something with that name already exists here."
                    else -> null
                }
            },
            onDismiss = { renameTarget = null },
            onConfirm = { name ->
                renameTarget = null
                val dest = File(target.parentFile, name.trim())
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        target.renameTo(dest)
                    }
                    onNotice(
                        if (ok) "Renamed to \"${dest.name}\"."
                        else "Rename failed. The file may be in use or protected.",
                    )
                    refresh()
                }
            },
        )
    }

    if (showNewFolder) {
        NameDialog(
            title = "New folder",
            initial = "",
            confirmLabel = "Create",
            validate = { name ->
                when {
                    !FileManagerLogic.isValidName(name) ->
                        "That name is not allowed."
                    File(currentDir, name.trim()).exists() ->
                        "Something with that name already exists here."
                    else -> null
                }
            },
            onDismiss = { showNewFolder = false },
            onConfirm = { name ->
                showNewFolder = false
                val dir = File(currentDir, name.trim())
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { dir.mkdir() }
                    onNotice(
                        if (ok) "Folder \"${dir.name}\" created."
                        else "Could not create the folder here.",
                    )
                    refresh()
                }
            },
        )
    }

    deleteTargets?.let { targets ->
        val sensitive = targets.any {
            FileManagerLogic.isSensitivePath(it.absolutePath)
        }
        AlertDialog(
            onDismissRequest = { deleteTargets = null },
            title = { Text("Delete ${targets.size} item(s)?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        targets.take(5).joinToString("\n") { "• ${it.name}" } +
                            if (targets.size > 5) {
                                "\n• …and ${targets.size - 5} more"
                            } else {
                                ""
                            },
                    )
                    Text(
                        "This deletes from the phone permanently. " +
                            "TeleVault copies in Telegram are not touched.",
                    )
                    if (sensitive) {
                        Text(
                            "Warning: some of these are in Android/data or " +
                                "another system area. Deleting them can " +
                                "break other apps or erase their data.",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = { startDelete(targets) }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargets = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    propertiesTarget?.let { target ->
        PropertiesDialog(target = target, onDismiss = { propertiesTarget = null })
    }

    pendingPaste?.let { conflicts ->
        AlertDialog(
            onDismissRequest = { pendingPaste = null },
            title = { Text("Already exists here") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "${conflicts.size} item(s) already exist in this " +
                            "folder: " +
                            conflicts.take(3).joinToString { it.name } +
                            if (conflicts.size > 3) ", …" else "",
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Button(onClick = { startPaste(ConflictPolicy.OVERWRITE) }) {
                            Text("Overwrite")
                        }
                        OutlinedButton(
                            onClick = { startPaste(ConflictPolicy.KEEP_BOTH) },
                        ) { Text("Keep both") }
                        OutlinedButton(
                            onClick = { startPaste(ConflictPolicy.SKIP) },
                        ) { Text("Skip existing") }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { pendingPaste = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    progress?.let { p ->
        AlertDialog(
            onDismissRequest = { /* only Cancel stops it */ },
            title = { Text(p.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (p.currentName.isNotEmpty()) {
                        Text(
                            p.currentName,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (p.totalBytes > 0) {
                        LinearProgressIndicator(
                            progress = {
                                (p.doneBytes.toFloat() / p.totalBytes)
                                    .coerceIn(0f, 1f)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "${FileManagerLogic.formatSize(p.doneBytes)} of " +
                                FileManagerLogic.formatSize(p.totalBytes) +
                                " • ${p.doneCount} of ${p.totalCount} file(s)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        if (p.totalCount > 0) {
                            Text(
                                "${p.doneCount} of ${p.totalCount} item(s)",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { progressJob?.cancel() }) {
                    Text("Cancel")
                }
            },
        )
    }
}

// ---------------------------------------------------------------------
// Pieces
// ---------------------------------------------------------------------

@Composable
private fun AllFilesAccessPane(onOpenSettings: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "File manager needs All files access",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            "To browse the phone's folders, copy and move files, and " +
                "upload whole folders to TeleVault, Android needs you to " +
                "allow \"All files access\" for TeleVault in Settings.",
        )
        Text(
            "TeleVault only reads or changes files you pick here. " +
                "Nothing is uploaded until you tap Upload.",
            style = MaterialTheme.typography.bodySmall,
        )
        Button(onClick = onOpenSettings) { Text("Open settings") }
        Text(
            "After allowing it, come back — this screen continues " +
                "automatically.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(
    entry: FileManagerLogic.Entry,
    selected: Boolean,
    selectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onOpen: () -> Unit,
    onUpload: () -> Unit,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onProperties: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (selected) {
                    Modifier.background(MaterialTheme.colorScheme.surfaceVariant)
                } else {
                    Modifier
                },
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (selectionMode) {
            Checkbox(checked = selected, onCheckedChange = { onClick() })
        }
        // No icon library in the app; a small label chip stands in:
        // "DIR" for folders, the extension for files.
        Box(
            modifier = Modifier
                .size(width = 52.dp, height = 40.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(
                    if (entry.isDirectory) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (entry.isDirectory) {
                    "DIR"
                } else {
                    FileManagerLogic.extensionOf(entry.name)
                        .uppercase().take(4).ifEmpty { "FILE" }
                },
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                entry.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                buildString {
                    if (entry.isDirectory) {
                        append("Folder")
                    } else {
                        append(FileManagerLogic.formatSize(entry.sizeBytes))
                    }
                    if (entry.lastModifiedMillis > 0) {
                        append(" • ")
                        append(formatDate(entry.lastModifiedMillis))
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
            )
        }
        Box {
            TextButton(onClick = { menuOpen = true }) { Text("⋮") }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
            ) {
                DropdownMenuItem(
                    text = { Text(if (entry.isDirectory) "Open folder" else "Open") },
                    onClick = { menuOpen = false; onOpen() },
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            if (entry.isDirectory) {
                                "Upload folder to TeleVault"
                            } else {
                                "Upload to TeleVault"
                            },
                        )
                    },
                    onClick = { menuOpen = false; onUpload() },
                )
                DropdownMenuItem(
                    text = { Text("Copy") },
                    onClick = { menuOpen = false; onCopy() },
                )
                DropdownMenuItem(
                    text = { Text("Cut") },
                    onClick = { menuOpen = false; onCut() },
                )
                DropdownMenuItem(
                    text = { Text("Rename") },
                    onClick = { menuOpen = false; onRename() },
                )
                DropdownMenuItem(
                    text = { Text("Properties") },
                    onClick = { menuOpen = false; onProperties() },
                )
                DropdownMenuItem(
                    text = { Text("Delete") },
                    onClick = { menuOpen = false; onDelete() },
                )
            }
        }
    }
}

@Composable
private fun NameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    validate: (String) -> String?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    val error = if (value == initial && initial.isNotEmpty()) {
        null
    } else {
        validate(value)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(value) },
                enabled = error == null && value.isNotBlank(),
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun PropertiesDialog(target: File, onDismiss: () -> Unit) {
    // Recursive size can take a while on a big folder; scan on IO.
    val stats by produceState<FmStats?>(initialValue = null, target) {
        value = withContext(Dispatchers.IO) { scanStats(target) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(target.name, maxLines = 2) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Path: ${target.absolutePath}")
                Text(
                    "Type: " + if (target.isDirectory) {
                        "Folder"
                    } else {
                        FileManagerLogic.mimeTypeFor(target.name)
                    },
                )
                val s = stats
                if (s == null) {
                    Text("Size: calculating…")
                } else {
                    Text("Size: ${FileManagerLogic.formatSize(s.totalBytes)}")
                    if (target.isDirectory) {
                        Text(
                            "Contains: ${s.fileCount} file(s), " +
                                "${s.folderCount} folder(s)",
                        )
                    }
                }
                if (target.lastModified() > 0) {
                    Text("Modified: ${formatDate(target.lastModified())}")
                }
                if (FileManagerLogic.isSensitivePath(target.absolutePath)) {
                    Text(
                        "This is in Android/data or another system area. " +
                            "Changing it can break other apps.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

// ---------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------

private data class FmClipboard(val files: List<File>, val cut: Boolean)

private data class FmProgress(
    val title: String,
    val currentName: String,
    val doneBytes: Long,
    val totalBytes: Long,
    val doneCount: Int,
    val totalCount: Int,
)

private data class FmStats(
    val totalBytes: Long,
    val fileCount: Int,
    val folderCount: Int,
)

private fun toggle(selection: Set<String>, path: String): Set<String> =
    if (path in selection) selection - path else selection + path

private fun breadcrumb(root: File, current: File): List<File> {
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

private fun formatDate(millis: Long): String =
    SimpleDateFormat("d MMM yyyy, h:mm a", Locale.US).format(Date(millis))

private fun hasAllFilesAccess(): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        // Pre-Android 11 there is no All-files-access toggle; legacy
        // storage permissions govern access instead.
        true
    }

private fun openAllFilesSettings(context: Context, onNotice: (String) -> Unit) {
    val appIntent = Intent(
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        Uri.parse("package:${context.packageName}"),
    )
    try {
        context.startActivity(appIntent)
        return
    } catch (e: ActivityNotFoundException) {
        // Some OEM builds only expose the global list; fall through.
    }
    try {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
        )
    } catch (e: ActivityNotFoundException) {
        onNotice(
            "Could not open Settings. Allow \"All files access\" for " +
                "TeleVault from the phone's Settings > Apps.",
        )
    }
}

/**
 * URI for opening [file] in another app, or null when it cannot be
 * shared. FileProvider only serves paths declared in file_paths.xml
 * (currently just app files/cache), so until an external-path entry is
 * added there, small files are copied into the cache and opened from
 * there; large files return null and the caller explains.
 * Runs on IO (possible cache copy).
 */
private fun uriForOpen(context: Context, file: File): Uri? {
    val authority = "${context.packageName}.fileprovider"
    try {
        return FileProvider.getUriForFile(context, authority, file)
    } catch (e: IllegalArgumentException) {
        // Path not covered by file_paths.xml; try the cache fallback.
    }
    if (file.length() > OPEN_CACHE_FALLBACK_MAX_BYTES) return null
    return try {
        val dir = File(context.cacheDir, "fm-open").apply { mkdirs() }
        val copy = File(dir, file.name)
        FileInputStream(file).use { input ->
            FileOutputStream(copy).use { output -> input.copyTo(output) }
        }
        FileProvider.getUriForFile(context, authority, copy)
    } catch (e: Exception) {
        null
    }
}

private const val OPEN_CACHE_FALLBACK_MAX_BYTES = 64L * 1024 * 1024

// ---------------------------------------------------------------------
// Copy / cut / delete engine (all on Dispatchers.IO)
// ---------------------------------------------------------------------

private enum class ConflictPolicy { OVERWRITE, KEEP_BOTH, SKIP }

private data class PasteResult(
    val done: Int,
    val skipped: Int,
    val failed: Int,
) {
    fun summary(verb: String): String = buildString {
        append("$verb $done item(s).")
        if (skipped > 0) append(" Skipped $skipped existing.")
        if (failed > 0) append(" $failed failed.")
    }
}

private data class DeleteResult(val deleted: Int, val failed: Int)

private class Counters {
    var doneBytes = 0L
    var totalBytes = 0L
    var doneCount = 0
    var totalCount = 0
    var lastReportMillis = 0L
}

private fun scanStats(root: File): FmStats {
    var bytes = 0L
    var files = 0
    var folders = 0
    fun walk(file: File, depth: Int) {
        if (depth > 64) return
        if (file.isDirectory) {
            if (file != root) folders++
            file.listFiles()?.forEach { walk(it, depth + 1) }
        } else {
            files++
            bytes += file.length()
        }
    }
    walk(root, 0)
    return FmStats(bytes, files, folders)
}

private suspend fun performPaste(
    sources: List<File>,
    cut: Boolean,
    destDir: File,
    policy: ConflictPolicy,
    onProgress: (FmProgress) -> Unit,
): PasteResult {
    val counters = Counters()
    // Pre-scan so the progress bar is honest from the start.
    for (source in sources) {
        val stats = scanStats(source)
        counters.totalBytes += stats.totalBytes
        counters.totalCount += stats.fileCount
    }

    fun report(name: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - counters.lastReportMillis < 100) return
        counters.lastReportMillis = now
        onProgress(
            FmProgress(
                title = "",
                currentName = name,
                doneBytes = counters.doneBytes,
                totalBytes = counters.totalBytes,
                doneCount = counters.doneCount,
                totalCount = counters.totalCount,
            ),
        )
    }
    report("", force = true)

    var done = 0
    var skipped = 0
    var failed = 0
    for (source in sources) {
        currentCoroutineContext().ensureActive()
        if (!source.exists()) {
            failed++
            continue
        }
        // Same-volume move fast path: instant rename, no byte copying.
        val directDest = File(destDir, source.name)
        if (cut && !directDest.exists() &&
            FileManagerLogic.canPasteInto(source, destDir) &&
            source.renameTo(directDest)
        ) {
            val stats = scanStats(directDest)
            counters.doneBytes += stats.totalBytes
            counters.doneCount += stats.fileCount
            report(source.name, force = true)
            done++
            continue
        }
        val outcome = copyItem(
            source, destDir, policy, counters, ::report,
        )
        when (outcome) {
            CopyOutcome.COPIED -> {
                done++
                if (cut) {
                    // Only remove the source after a fully successful copy.
                    if (!deleteRecursively(source)) failed++
                }
            }
            CopyOutcome.SKIPPED -> skipped++
            CopyOutcome.FAILED -> failed++
        }
    }
    report("", force = true)
    return PasteResult(done, skipped, failed)
}

private enum class CopyOutcome { COPIED, SKIPPED, FAILED }

/**
 * Copies [source] into [destDir] honouring [policy]. A file is never
 * overwritten with itself: when destination and source are the same
 * file, KEEP_BOTH makes a unique-named copy and the other policies skip.
 */
private suspend fun copyItem(
    source: File,
    destDir: File,
    policy: ConflictPolicy,
    counters: Counters,
    report: (String, Boolean) -> Unit,
): CopyOutcome {
    currentCoroutineContext().ensureActive()
    var dest = File(destDir, source.name)
    val sameFile = try {
        dest.canonicalPath == source.canonicalPath
    } catch (e: IOException) {
        dest.absolutePath == source.absolutePath
    }
    if (sameFile) {
        if (policy != ConflictPolicy.KEEP_BOTH) {
            // Count its bytes as done so the bar still completes.
            val stats = scanStats(source)
            counters.doneBytes += stats.totalBytes
            counters.doneCount += stats.fileCount
            return CopyOutcome.SKIPPED
        }
        dest = File(destDir, uniqueDestName(destDir, source.name))
    } else if (dest.exists()) {
        when (policy) {
            ConflictPolicy.SKIP -> {
                val stats = scanStats(source)
                counters.doneBytes += stats.totalBytes
                counters.doneCount += stats.fileCount
                return CopyOutcome.SKIPPED
            }
            ConflictPolicy.KEEP_BOTH ->
                dest = File(destDir, uniqueDestName(destDir, source.name))
            ConflictPolicy.OVERWRITE -> {
                if (source.isDirectory && dest.isDirectory) {
                    // Merge: children are copied into the existing folder.
                    return copyChildren(source, dest, policy, counters, report)
                }
                if (dest.isDirectory && !deleteRecursively(dest)) {
                    return CopyOutcome.FAILED
                }
                // File-over-file is handled by truncating in copyFile.
            }
        }
    }

    if (source.isDirectory) {
        if (!dest.exists() && !dest.mkdirs()) return CopyOutcome.FAILED
        val outcome = copyChildren(source, dest, policy, counters, report)
        if (outcome == CopyOutcome.COPIED) {
            dest.setLastModified(source.lastModified())
        }
        return outcome
    }
    return if (copyFile(source, dest, counters, report)) {
        CopyOutcome.COPIED
    } else {
        CopyOutcome.FAILED
    }
}

private suspend fun copyChildren(
    sourceDir: File,
    destDir: File,
    policy: ConflictPolicy,
    counters: Counters,
    report: (String, Boolean) -> Unit,
): CopyOutcome {
    val children = sourceDir.listFiles() ?: return CopyOutcome.FAILED
    var anyFailed = false
    for (child in children) {
        when (copyItem(child, destDir, policy, counters, report)) {
            CopyOutcome.COPIED -> Unit
            CopyOutcome.SKIPPED -> Unit
            CopyOutcome.FAILED -> anyFailed = true
        }
    }
    // Any child failure fails the whole folder, so a cut never deletes
    // a source that only partly copied.
    return if (anyFailed) CopyOutcome.FAILED else CopyOutcome.COPIED
}

private suspend fun copyFile(
    source: File,
    dest: File,
    counters: Counters,
    report: (String, Boolean) -> Unit,
): Boolean {
    report(source.name, true)
    return try {
        FileInputStream(source).use { input ->
            FileOutputStream(dest).use { output ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    counters.doneBytes += read
                    report(source.name, false)
                }
            }
        }
        dest.setLastModified(source.lastModified())
        counters.doneCount++
        report(source.name, true)
        true
    } catch (e: CancellationException) {
        // Do not leave a half-written file behind on cancel.
        dest.delete()
        throw e
    } catch (e: Exception) {
        dest.delete()
        false
    }
}

private fun uniqueDestName(destDir: File, name: String): String {
    val existing = destDir.list()?.toSet() ?: emptySet()
    return FileManagerLogic.uniqueName(existing, name)
}

private suspend fun performDelete(
    targets: List<File>,
    onProgress: (FmProgress) -> Unit,
): DeleteResult {
    var deleted = 0
    var failed = 0
    targets.forEachIndexed { index, target ->
        currentCoroutineContext().ensureActive()
        onProgress(
            FmProgress(
                title = "Deleting…",
                currentName = target.name,
                doneBytes = 0,
                totalBytes = 0,
                doneCount = index,
                totalCount = targets.size,
            ),
        )
        if (deleteRecursively(target)) deleted++ else failed++
    }
    return DeleteResult(deleted, failed)
}

/** Depth-first delete; returns false if anything survived. */
private fun deleteRecursively(file: File): Boolean {
    if (file.isDirectory) {
        file.listFiles()?.forEach { deleteRecursively(it) }
    }
    return !file.exists() || file.delete()
}
