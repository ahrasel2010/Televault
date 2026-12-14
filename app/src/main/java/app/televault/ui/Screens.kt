package app.televault.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import app.televault.core.Diagnostics
import app.televault.core.MediaKind
import app.televault.core.formatBytes
import app.televault.core.formatSpeed
import app.televault.core.mediaKindOf
import app.televault.data.FileEntity
import app.televault.data.FolderEntity
import app.televault.td.AuthState
import app.televault.td.TransferPhase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun TeleVaultApp(viewModel: AppViewModel) {
    MaterialTheme {
        val hasCredentials by viewModel.hasCredentials.collectAsState()
        val authState by viewModel.repository.authState.collectAsState()
        val fatalError by viewModel.repository.fatalError.collectAsState()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("TeleVault", style = MaterialTheme.typography.headlineMedium)

            if (fatalError != null) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("Problem", style = MaterialTheme.typography.titleMedium)
                        Text(fatalError!!)
                    }
                }
            }

            when {
                !hasCredentials -> Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SetupScreen(viewModel)
                    DiagnosticsCard()
                }
                else -> when (val state = authState) {
                    AuthState.Starting, AuthState.WaitTdlibParameters ->
                        StatusCard("Starting Telegram engine…")
                    AuthState.WaitPhoneNumber -> PhoneScreen(viewModel)
                    is AuthState.WaitCode -> CodeScreen(viewModel, state)
                    is AuthState.WaitPassword -> PasswordScreen(viewModel, state)
                    is AuthState.Unsupported -> StatusCard(state.description)
                    AuthState.Ready -> MainScreen(viewModel)
                    AuthState.LoggingOut -> StatusCard("Logging out…")
                    AuthState.Closing -> StatusCard("Closing…")
                    AuthState.Closed -> ClosedScreen(viewModel)
                }
            }
        }
    }
}

@Composable
private fun StatusCard(text: String) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Text(text, modifier = Modifier.padding(12.dp))
    }
}

@Composable
private fun SetupScreen(viewModel: AppViewModel) {
    var apiId by remember { mutableStateOf("") }
    var apiHash by remember { mutableStateOf("") }
    val error by viewModel.setupError.collectAsState()

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Your Telegram API keys", style = MaterialTheme.typography.titleMedium)
            Text(
                "Get your own api_id and api_hash from my.telegram.org " +
                    "(API development tools). They are stored encrypted on this phone only.",
            )
            OutlinedTextField(
                value = apiId,
                onValueChange = { apiId = it },
                label = { Text("api_id (number)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = apiHash,
                onValueChange = { apiHash = it },
                label = { Text("api_hash (32 characters)") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (error != null) {
                Text(error!!, color = MaterialTheme.colorScheme.error)
            }
            Button(
                onClick = { viewModel.saveCredentials(apiId, apiHash) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Save and continue") }
        }
    }
}

@Composable
private fun PhoneScreen(viewModel: AppViewModel) {
    var phone by remember { mutableStateOf("+880") }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Log in to Telegram", style = MaterialTheme.typography.titleMedium)
            Text("Use your own Telegram account. Full international format:")
            OutlinedTextField(
                value = phone,
                onValueChange = { phone = it },
                label = { Text("Phone number") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { viewModel.repository.submitPhoneNumber(phone) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Send code") }
            ResetButton(viewModel)
        }
    }
}

@Composable
private fun CodeScreen(viewModel: AppViewModel, state: AuthState.WaitCode) {
    var code by remember { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Enter the code", style = MaterialTheme.typography.titleMedium)
            Text("${state.codeType} for ${state.phoneMasked}.")
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.filter { ch -> ch.isDigit() } },
                label = { Text("Login code") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { viewModel.repository.submitCode(code) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Log in") }
            OutlinedButton(
                onClick = { viewModel.repository.resendCode() },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Resend code") }
            ResetButton(viewModel)
        }
    }
}

@Composable
private fun PasswordScreen(viewModel: AppViewModel, state: AuthState.WaitPassword) {
    var password by remember { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Two-step verification", style = MaterialTheme.typography.titleMedium)
            if (state.hint.isNotBlank()) Text("Hint: ${state.hint}")
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("2FA password") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { viewModel.repository.submitPassword(password) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Continue") }
            ResetButton(viewModel)
        }
    }
}

@Composable
private fun ClosedScreen(viewModel: AppViewModel) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Logged out", style = MaterialTheme.typography.titleMedium)
            Text("Session closed. Log in again, or reset setup.")
            Button(
                onClick = { viewModel.restartClient() },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Log in again") }
            ResetButton(viewModel)
        }
    }
}

@Composable
private fun ResetButton(viewModel: AppViewModel) {
    OutlinedButton(
        onClick = { viewModel.resetSetup() },
        modifier = Modifier.fillMaxWidth(),
    ) { Text("Reset setup") }
}

// ---- Phase 1 main UI ----

@Composable
private fun MainScreen(viewModel: AppViewModel) {
    var tab by remember { mutableStateOf(0) }
    val transfer by viewModel.repository.transfer.collectAsState()

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (transfer.phase != TransferPhase.Idle) {
            TransferCard(viewModel)
        }
        TabRow(selectedTabIndex = tab) {
            listOf("Gallery", "Folders", "Settings").forEachIndexed { index, title ->
                Tab(selected = tab == index, onClick = { tab = index }, text = { Text(title) })
            }
        }
        when (tab) {
            0 -> GalleryScreen(viewModel)
            1 -> FoldersScreen(viewModel)
            else -> SettingsScreen(viewModel)
        }
    }
}

@Composable
private fun TransferCard(viewModel: AppViewModel) {
    val transfer by viewModel.repository.transfer.collectAsState()
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "${transfer.fileName} — ${transfer.phase}",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            LinearProgressIndicator(
                progress = { transfer.fraction },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "${formatBytes(transfer.doneBytes)} / ${formatBytes(transfer.totalBytes)}" +
                    "  •  ${formatSpeed(transfer.speedBps)}",
            )
            if (transfer.message.isNotBlank()) Text(transfer.message)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (transfer.phase) {
                    TransferPhase.Uploading -> {
                        OutlinedButton(onClick = { viewModel.repository.pauseUpload() }) {
                            Text("Pause")
                        }
                        OutlinedButton(onClick = { viewModel.repository.cancelUpload() }) {
                            Text("Cancel")
                        }
                    }
                    TransferPhase.RateLimited -> {
                        OutlinedButton(onClick = { viewModel.repository.cancelUpload() }) {
                            Text("Cancel")
                        }
                    }
                    TransferPhase.Paused, TransferPhase.Failed -> {
                        if (transfer.phase == TransferPhase.Paused || transfer.retryableUpload) {
                            Button(onClick = { viewModel.repository.resumeUpload() }) {
                                Text(
                                    if (transfer.phase == TransferPhase.Paused) {
                                        "Resume"
                                    } else {
                                        "Retry upload"
                                    },
                                )
                            }
                        }
                        OutlinedButton(onClick = { viewModel.repository.cancelUpload() }) {
                            Text("Cancel")
                        }
                    }
                    else -> Unit
                }
            }
        }
    }
}

@Composable
private fun GalleryScreen(viewModel: AppViewModel) {
    val folders by viewModel.folders.collectAsState()
    val files by viewModel.files.collectAsState()
    val preparing by viewModel.preparing.collectAsState()
    var kind by remember { mutableStateOf(MediaKind.Photo) }
    var folderFilter by remember { mutableStateOf<Long?>(null) }
    var selected by remember { mutableStateOf<FileEntity?>(null) }
    var uploadFolder by remember { mutableStateOf<FolderEntity?>(null) }
    var chooseFolderForUpload by remember { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val folder = uploadFolder
        if (uris.isNotEmpty() && folder != null) {
            viewModel.onFilesPicked(uris, folder.chatId)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(
                selected = folderFilter == null,
                onClick = { folderFilter = null },
                label = { Text("All folders") },
            )
            folders.forEach { folder ->
                FilterChip(
                    selected = folderFilter == folder.chatId,
                    onClick = { folderFilter = folder.chatId },
                    label = { Text(folder.name) },
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(MediaKind.Photo to "Photos", MediaKind.Video to "Videos", MediaKind.File to "Files")
                .forEach { (k, label) ->
                    FilterChip(
                        selected = kind == k,
                        onClick = { kind = k },
                        label = { Text(label) },
                    )
                }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = {
                    val target = folders.firstOrNull { it.chatId == folderFilter }
                    if (target != null) {
                        uploadFolder = target
                        picker.launch(arrayOf("*/*"))
                    } else if (folders.size == 1) {
                        uploadFolder = folders.first()
                        picker.launch(arrayOf("*/*"))
                    } else {
                        chooseFolderForUpload = true
                    }
                },
                enabled = folders.isNotEmpty() && !preparing,
            ) { Text(if (preparing) "Preparing…" else "Upload") }
        }

        val visible = files.filter {
            (folderFilter == null || it.chatId == folderFilter) &&
                mediaKindOf(it.mimeType, it.name) == kind
        }
        if (visible.isEmpty()) {
            Text(
                when {
                    folders.isEmpty() -> "Setting up your folders…"
                    kind == MediaKind.Photo -> "No photos yet. Tap Upload to add some."
                    kind == MediaKind.Video -> "No videos yet. Tap Upload to add some."
                    else -> "No files yet. Tap Upload to add some."
                },
            )
        } else {
            val grouped = visible.groupBy { dayLabel(it.epochSeconds) }
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                grouped.forEach { (day, dayFiles) ->
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            day,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                    items(dayFiles, key = { "${it.chatId}:${it.messageId}" }) { file ->
                        GalleryCell(viewModel, file) { selected = file }
                    }
                }
            }
        }
    }

    if (chooseFolderForUpload) {
        AlertDialog(
            onDismissRequest = { chooseFolderForUpload = false },
            title = { Text("Upload to folder") },
            text = {
                Column {
                    folders.forEach { folder ->
                        TextButton(onClick = {
                            chooseFolderForUpload = false
                            uploadFolder = folder
                            picker.launch(arrayOf("*/*"))
                        }) { Text(folder.name) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { chooseFolderForUpload = false }) { Text("Cancel") }
            },
        )
    }

    selected?.let { file ->
        FileDetailDialog(viewModel, file) { selected = null }
    }
}

@Composable
private fun GalleryCell(viewModel: AppViewModel, file: FileEntity, onClick: () -> Unit) {
    val kind = mediaKindOf(file.mimeType, file.name)
    val thumbPath by produceState<String?>(null, file.chatId, file.messageId, file.thumbPath) {
        value = runCatching { viewModel.ensureThumbnail(file) }.getOrNull()
    }
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable { onClick() },
    ) {
        val bitmap = rememberBitmap(thumbPath)
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = file.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                when (kind) {
                    MediaKind.Photo -> "Photo"
                    MediaKind.Video -> "Video"
                    MediaKind.File -> "File"
                },
                modifier = Modifier.align(Alignment.Center),
                style = MaterialTheme.typography.labelMedium,
            )
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 4.dp, vertical = 2.dp),
        ) {
            Text(
                file.name,
                color = Color.White,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                buildString {
                    append(formatBytes(file.sizeBytes))
                    if (kind == MediaKind.Video && file.durationSeconds > 0) {
                        append(" • ")
                        append(formatDuration(file.durationSeconds))
                    }
                },
                color = Color.White,
                fontSize = 10.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun FileDetailDialog(viewModel: AppViewModel, file: FileEntity, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var localPath by remember(file.chatId, file.messageId) {
        mutableStateOf(file.localPath?.takeIf { File(it).exists() })
    }
    var downloading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val kind = mediaKindOf(file.mimeType, file.name)

    fun download(thenOpen: Boolean) {
        if (downloading) return
        downloading = true
        error = null
        scope.launch {
            val path = runCatching { viewModel.ensureDownloaded(file) }.getOrNull()
            downloading = false
            if (path == null) {
                error = "Download failed. Check connection and try again."
            } else {
                localPath = path
                if (thenOpen) openExternally(context, path, file.mimeType)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = {
            Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "${formatBytes(file.sizeBytes)} • ${dayLabel(file.epochSeconds)}" +
                        if (file.durationSeconds > 0) {
                            " • ${formatDuration(file.durationSeconds)}"
                        } else {
                            ""
                        },
                )
                val path = localPath
                when {
                    path != null && kind == MediaKind.Photo -> {
                        val bitmap = rememberBitmap(path, maxSize = 1024)
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = file.name,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 360.dp),
                            )
                        }
                    }
                    path != null && kind == MediaKind.Video -> {
                        AndroidView(
                            factory = { ctx ->
                                VideoView(ctx).apply {
                                    setVideoPath(path)
                                    val controller = MediaController(ctx)
                                    controller.setAnchorView(this)
                                    setMediaController(controller)
                                    setOnPreparedListener { it.start() }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(240.dp),
                        )
                    }
                    downloading -> {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("Downloading from Telegram…")
                    }
                    else -> Text("Not downloaded on this phone yet.")
                }
                if (error != null) {
                    Text(error!!, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            when {
                localPath == null -> Button(
                    onClick = { download(thenOpen = false) },
                    enabled = !downloading,
                ) { Text("Download") }
                kind == MediaKind.File -> Button(
                    onClick = { openExternally(context, localPath!!, file.mimeType) },
                ) { Text("Open") }
                else -> Button(
                    onClick = { openExternally(context, localPath!!, file.mimeType) },
                ) { Text("Open externally") }
            }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text("Close") }
        },
    )
}

private fun openExternally(context: android.content.Context, path: String, mimeType: String) {
    runCatching {
        val uri = FileProvider.getUriForFile(
            context, context.packageName + ".fileprovider", File(path),
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Open file"))
    }.onFailure {
        Diagnostics.log("open", "no app to open file: ${it.message}")
    }
}

@Composable
private fun FoldersScreen(viewModel: AppViewModel) {
    val folders by viewModel.folders.collectAsState()
    val files by viewModel.files.collectAsState()
    var showCreate by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<FolderEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<FolderEntity?>(null) }

    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { showCreate = true }) { Text("New folder") }
            OutlinedButton(onClick = { viewModel.repository.refreshFolders() }) {
                Text("Refresh / rescan")
            }
        }
        if (folders.isEmpty()) {
            Text("No folders yet — they are being set up, or tap New folder.")
        }
        folders.forEach { folder ->
            val folderFiles = files.filter { it.chatId == folder.chatId }
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(folder.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${folderFiles.size} file(s) • " +
                            formatBytes(folderFiles.sumOf { it.sizeBytes }),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { renameTarget = folder }) { Text("Rename") }
                        OutlinedButton(onClick = { deleteTarget = folder }) { Text("Delete") }
                    }
                }
            }
        }
        Text(
            "Each folder is a private Telegram channel in your own account. " +
                "Deleting a folder deletes that channel and its files.",
            style = MaterialTheme.typography.bodySmall,
        )
    }

    if (showCreate) {
        NameDialog(
            title = "New folder",
            initial = "",
            confirmLabel = "Create",
            onDismiss = { showCreate = false },
            onConfirm = {
                showCreate = false
                viewModel.repository.createFolder(it)
            },
        )
    }
    renameTarget?.let { folder ->
        NameDialog(
            title = "Rename folder",
            initial = folder.name,
            confirmLabel = "Rename",
            onDismiss = { renameTarget = null },
            onConfirm = {
                renameTarget = null
                viewModel.repository.renameFolder(folder.chatId, it)
            },
        )
    }
    deleteTarget?.let { folder ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete folder?") },
            text = {
                Text(
                    "\"${folder.name}\" and all files in it will be deleted from " +
                        "Telegram. This cannot be undone.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    deleteTarget = null
                    viewModel.repository.deleteFolder(folder.chatId)
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun NameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Folder name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name) },
                enabled = name.isNotBlank(),
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun SettingsScreen(viewModel: AppViewModel) {
    val me by viewModel.repository.me.collectAsState()
    val connection by viewModel.repository.connection.collectAsState()
    val apiSource by viewModel.apiSource.collectAsState()
    val error by viewModel.setupError.collectAsState()
    var apiId by remember { mutableStateOf("") }
    var apiHash by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Account", style = MaterialTheme.typography.titleMedium)
                Text("Account: ${me?.displayName ?: "…"}${if (me?.isPremium == true) " (Premium)" else ""}")
                Text("Connection: $connection")
                Text(
                    "API credentials: " + when (apiSource) {
                        ApiSource.Embedded -> "built into the app"
                        ApiSource.Own -> "your own"
                        ApiSource.None -> "not set"
                    },
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Use your own API keys", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Optional. Switching API keys signs you out locally; " +
                        "log in again afterwards. Your files stay on Telegram.",
                )
                OutlinedTextField(
                    value = apiId,
                    onValueChange = { apiId = it },
                    label = { Text("api_id (number)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = apiHash,
                    onValueChange = { apiHash = it },
                    label = { Text("api_hash (32 characters)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Text(error!!, color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = { viewModel.switchToOwnApi(apiId, apiHash) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Switch to my API keys") }
                if (viewModel.hasEmbeddedApi && apiSource != ApiSource.Embedded) {
                    OutlinedButton(
                        onClick = { viewModel.switchToEmbeddedApi() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Switch back to built-in keys") }
                }
            }
        }

        OutlinedButton(
            onClick = { viewModel.repository.logOut() },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Log out") }
        ResetButton(viewModel)
        DiagnosticsCard()
    }
}

@Composable
private fun DiagnosticsCard() {
    val lines by Diagnostics.lines.collectAsState()
    val clipboard = LocalClipboardManager.current
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Diagnostics", style = MaterialTheme.typography.titleMedium)
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(Diagnostics.asText())) },
                ) { Text("Copy") }
            }
            Text(
                "Safe to screenshot: secrets are hidden automatically.",
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(2.dp))
            SelectionContainer {
                Text(
                    text = if (lines.isEmpty()) "(no log yet)" else lines.takeLast(60).joinToString("\n"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                )
            }
        }
    }
}

@Composable
private fun rememberBitmap(path: String?, maxSize: Int = 384): Bitmap? {
    val bitmap by produceState<Bitmap?>(null, path, maxSize) {
        value = if (path.isNullOrEmpty()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(path, bounds)
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSize) {
                        sample *= 2
                    }
                    BitmapFactory.decodeFile(
                        path,
                        BitmapFactory.Options().apply { inSampleSize = sample },
                    )
                }.getOrNull()
            }
        }
    }
    return bitmap
}

private fun dayLabel(epochSeconds: Long): String {
    if (epochSeconds <= 0) return "Unknown date"
    return SimpleDateFormat("d MMM yyyy", Locale.US).format(Date(epochSeconds * 1000))
}

private fun formatDuration(totalSeconds: Int): String {
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) {
        "%d:%02d:%02d".format(h, m, s)
    } else {
        "%d:%02d".format(m, s)
    }
}
