package app.televault.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.televault.core.MediaKind
import app.televault.core.formatBytes
import app.televault.core.mediaKindOf
import app.televault.data.FileEntity
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen viewer (0.5.9): tapping a photo anywhere (Cloud,
 * Search, Trash, Offline, People, Files) opens it over the whole
 * screen instead of the old small dialog. Swipe moves through the
 * same list the user was looking at, pinch and double-tap zoom,
 * a tap shows/hides the controls, and every action (rename, share,
 * delete, "Not Person", …) lives in the ⋮ menu so it never eats
 * the picture's space. Videos play full-screen in the same pager.
 */
@Composable
internal fun FullScreenPager(
    count: Int,
    initialPage: Int,
    title: (Int) -> String,
    subtitle: (Int) -> String,
    menuItems: (Int) -> List<Pair<String, () -> Unit>>,
    onClose: () -> Unit,
    page: @Composable (
        page: Int,
        isCurrent: Boolean,
        onTap: () -> Unit,
        onZoomedChange: (Boolean) -> Unit,
        goToPage: (Int) -> Unit,
    ) -> Unit,
) {
    val pagerState = rememberPagerState(
        initialPage = initialPage.coerceIn(0, (count - 1).coerceAtLeast(0)),
    ) { count.coerceAtLeast(1) }
    var controlsVisible by remember { mutableStateOf(true) }
    var zoomed by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val current = pagerState.currentPage.coerceIn(
        0, (count - 1).coerceAtLeast(0),
    )
    // Zoom state is pager-level: reset on page change or swipe
    // stays disabled on the next (unzoomed) page forever.
    LaunchedEffect(current) { zoomed = false }
    // List emptied under the viewer (delete/restore): close instead
    // of crashing on a stale page. Hooks above stay unconditional.
    LaunchedEffect(count) { if (count <= 0) onClose() }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            (context as? android.app.Activity)?.requestedOrientation =
                android.content.pm.ActivityInfo
                    .SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    if (count <= 0) return
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BackHandler { onClose() }
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            HorizontalPager(
                state = pagerState,
                // While zoomed, drags pan the photo instead of
                // flipping to the next one.
                userScrollEnabled = !zoomed,
                modifier = Modifier.fillMaxSize(),
            ) { pageIndex ->
                page(
                    pageIndex,
                    pageIndex == current,
                    { controlsVisible = !controlsVisible },
                    { isZoomed ->
                        if (pageIndex == current) zoomed = isZoomed
                    },
                    { target ->
                        scope.launch {
                            pagerState.animateScrollToPage(
                                target.coerceIn(0, count - 1),
                            )
                        }
                    },
                )
            }
            if (controlsVisible) {
                Row(
                    Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onClose) {
                        Text("←", color = Color.White)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            title(current),
                            color = Color.White,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${current + 1} / $count" +
                                subtitle(current)
                                    .takeIf { it.isNotBlank() }
                                    ?.let { " • $it" }.orEmpty(),
                            color = Color.White.copy(alpha = 0.75f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (count > 1) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    pagerState.animateScrollToPage(
                                        (current - 1).coerceAtLeast(0),
                                    )
                                }
                            },
                            enabled = current > 0,
                        ) { Text("⏮", color = Color.White) }
                        TextButton(
                            onClick = {
                                scope.launch {
                                    pagerState.animateScrollToPage(
                                        (current + 1)
                                            .coerceAtMost(count - 1),
                                    )
                                }
                            },
                            enabled = current < count - 1,
                        ) { Text("⏭", color = Color.White) }
                    }
                    // Rotate: cycle sensor -> landscape -> portrait.
                    TextButton(onClick = {
                        val activity = context as?
                            android.app.Activity ?: return@TextButton
                        activity.requestedOrientation =
                            when (activity.requestedOrientation) {
                                android.content.pm.ActivityInfo
                                    .SCREEN_ORIENTATION_SENSOR_LANDSCAPE ->
                                    android.content.pm.ActivityInfo
                                        .SCREEN_ORIENTATION_SENSOR_PORTRAIT
                                android.content.pm.ActivityInfo
                                    .SCREEN_ORIENTATION_SENSOR_PORTRAIT ->
                                    android.content.pm.ActivityInfo
                                        .SCREEN_ORIENTATION_UNSPECIFIED
                                else ->
                                    android.content.pm.ActivityInfo
                                        .SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            }
                    }) { Text("⟳", color = Color.White) }
                    val items = menuItems(current)
                    if (items.isNotEmpty()) {
                        Box {
                            TextButton(onClick = { menuOpen = true }) {
                                Icon(
                                    Icons.Filled.MoreVert,
                                    contentDescription = "Viewer options",
                                    tint = Color.White,
                                )
                            }
                            DropdownMenu(
                                expanded = menuOpen,
                                onDismissRequest = { menuOpen = false },
                            ) {
                                items.forEach { (label, action) ->
                                    DropdownMenuItem(
                                        text = { Text(label) },
                                        onClick = {
                                            menuOpen = false
                                            action()
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Pinch + double-tap zoom image; single tap toggles controls. */
@Composable
internal fun ZoomableImage(
    bitmap: Bitmap,
    contentDescription: String?,
    onTap: () -> Unit,
    onZoomedChange: (Boolean) -> Unit,
) {
    var scale by remember(bitmap) { mutableStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    // canPan only while zoomed: at scale 1 the transformable
    // detector otherwise eats every one-finger drag itself, so
    // the pager's swipe to the next photo never fires (reported
    // on 1.0.0 — swiping did not change the picture). Unzoomed
    // drags fall through to the HorizontalPager; pinch zoom
    // still works, and once zoomed drags pan the photo.
    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        scale = (scale * zoomChange).coerceIn(1f, 6f)
        offset = if (scale <= 1f) Offset.Zero else offset + panChange
    }
    LaunchedEffect(scale > 1f) { onZoomedChange(scale > 1f) }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(bitmap) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        if (scale > 1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    },
                )
            }
            .transformable(transformState, canPan = { scale > 1f }),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
        )
    }
}

/**
 * Full-screen viewer for TeleVault files (Cloud/Search/Trash/
 * Offline/Dashboard). A photo shows its thumbnail at once and the
 * full copy downloads behind it; a local/offline copy is used
 * directly. Videos stream full-screen. Other files get an
 * open/download page. [inTrash] swaps the menu to Restore /
 * Delete permanently.
 */
@Composable
internal fun FullScreenFileViewer(
    viewModel: AppViewModel,
    files: List<FileEntity>,
    initialFile: FileEntity,
    folderNameOf: (FileEntity) -> String?,
    inTrash: Boolean = false,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var renameTarget by remember { mutableStateOf<FileEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<FileEntity?>(null) }
    var detailsTarget by remember { mutableStateOf<FileEntity?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeRetry by remember { mutableStateOf<(() -> Unit)?>(null) }
    if (files.isEmpty()) return

    fun downloadThen(file: FileEntity, then: String) {
        scope.launch {
            val path = runCatching { viewModel.ensureDownloaded(file) }
                .getOrNull()
            if (path == null) {
                notice = app.televault.core.TransferLogic
                    .downloadFailureMessage(
                        file.name,
                        viewModel.repository.lastDownloadError,
                        offlineMarked = false,
                    )
                noticeRetry = { downloadThen(file, then) }
            } else {
                when (then) {
                    "open" -> openExternally(context, path, file.mimeType)
                    "share" -> shareFiles(
                        context, listOf(path to file.mimeType),
                    )
                }
            }
        }
    }

    FullScreenPager(
        count = files.size,
        initialPage = files.indexOfFirst {
            it.chatId == initialFile.chatId &&
                it.messageId == initialFile.messageId
        }.coerceAtLeast(0),
        title = { files[it].name },
        subtitle = { index ->
            val file = files[index]
            buildString {
                append(formatBytes(file.sizeBytes))
                append(" • ")
                append(dayLabel(file.epochSeconds))
                folderNameOf(file)?.let { append(" • $it") }
            }
        },
        menuItems = { index ->
            val file = files[index]
            if (inTrash) {
                listOf(
                    "Restore" to {
                        viewModel.restoreFromTrash(listOf(file))
                        onClose()
                    },
                    "Details" to { detailsTarget = file },
                    "Delete permanently" to { deleteTarget = file },
                )
            } else {
                listOf(
                    "Rename" to { renameTarget = file },
                    "Share" to {
                        val local = file.localPath
                            ?.takeIf { File(it).exists() }
                        if (local != null) {
                            shareFiles(
                                context, listOf(local to file.mimeType),
                            )
                        } else {
                            downloadThen(file, "share")
                        }
                    },
                    "Details" to { detailsTarget = file },
                    (if (mediaKindOf(file.mimeType, file.name) ==
                        MediaKind.File
                    ) {
                        "Save to Download folder"
                    } else {
                        "Save to gallery"
                    }) to { viewModel.saveToGallery(file) },
                    "Open externally" to { downloadThen(file, "open") },
                    "Delete" to { deleteTarget = file },
                )
            }
        },
        onClose = onClose,
    ) { pageIndex, isCurrent, onTap, onZoomedChange, goToPage ->
        ViewerFilePage(
            viewModel = viewModel,
            file = files[pageIndex],
            isCurrent = isCurrent,
            onTap = onTap,
            onZoomedChange = onZoomedChange,
            onDownloadThen = { then -> downloadThen(files[pageIndex], then) },
            allFiles = files,
            pageIndex = pageIndex,
            goToPage = goToPage,
        )
    }

    renameTarget?.let { file ->
        NameDialog(
            title = "Rename file",
            initial = file.name,
            confirmLabel = "Rename",
            label = "File name",
            onDismiss = { renameTarget = null },
            onConfirm = { newName ->
                renameTarget = null
                viewModel.renameFile(file, newName)
            },
        )
    }
    deleteTarget?.let { file ->
        if (inTrash) {
            AlertDialog(
                onDismissRequest = { deleteTarget = null },
                title = { Text("Delete permanently?") },
                text = {
                    Text(
                        "\"${file.name}\" will be deleted from Telegram " +
                            "forever. This cannot be undone.",
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        deleteTarget = null
                        viewModel.deletePermanently(listOf(file))
                        onClose()
                    }) { Text("Delete") }
                },
                dismissButton = {
                    TextButton(onClick = { deleteTarget = null }) {
                        Text("Cancel")
                    }
                },
            )
        } else {
            DeleteFilesDialog(
                files = listOf(file),
                onDismiss = { deleteTarget = null },
                onConfirm = {
                    deleteTarget = null
                    viewModel.deleteFiles(listOf(file))
                    onClose()
                },
            )
        }
    }
    detailsTarget?.let { file ->
        FileDetailsDialog(
            file = file,
            folderName = folderNameOf(file),
            onDismiss = { detailsTarget = null },
        )
    }
    notice?.let { text ->
        AlertDialog(
            onDismissRequest = { notice = null; noticeRetry = null },
            title = { Text("TeleVault") },
            text = { Text(text) },
            confirmButton = {
                Row {
                    noticeRetry?.let { retry ->
                        TextButton(onClick = {
                            notice = null
                            noticeRetry = null
                            retry()
                        }) { Text("Retry") }
                    }
                    TextButton(onClick = {
                        notice = null
                        noticeRetry = null
                    }) { Text("OK") }
                }
            },
        )
    }
}

@Composable
private fun ViewerFilePage(
    viewModel: AppViewModel,
    file: FileEntity,
    isCurrent: Boolean,
    onTap: () -> Unit,
    onZoomedChange: (Boolean) -> Unit,
    onDownloadThen: (String) -> Unit,
    allFiles: List<FileEntity> = listOf(file),
    pageIndex: Int = 0,
    goToPage: (Int) -> Unit = {},
) {
    val kind = mediaKindOf(file.mimeType, file.name)
    var localPath by remember(file.chatId, file.messageId) {
        mutableStateOf<String?>(null)
    }
    var downloading by remember(file.chatId, file.messageId) {
        mutableStateOf(false)
    }
    var downloadFailed by remember(file.chatId, file.messageId) {
        mutableStateOf(false)
    }
    var retryTick by remember(file.chatId, file.messageId) {
        mutableStateOf(0)
    }
    // In-viewer download state (1.0.8): the structured repository
    // state for THIS file, plus the tap's immediate local answer.
    // Before this, Download on a split file changed nothing on
    // screen — progress lived in the banner behind this dialog.
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activeDownload by viewModel.repository.activeDownload
        .collectAsState()
    val myDownload = activeDownload?.takeIf {
        it.chatId == file.chatId && it.messageId == file.messageId
    }
    var downloadStarting by remember(file.chatId, file.messageId) {
        mutableStateOf(false)
    }
    var downloadError by remember(file.chatId, file.messageId) {
        mutableStateOf<String?>(null)
    }
    fun startViewerDownload(openAfter: Boolean) {
        if (downloadStarting) return
        // Immediate visible change on tap, before any network work.
        downloadStarting = true
        downloadError = null
        scope.launch {
            val path = runCatching {
                viewModel.ensureDownloaded(file)
            }.getOrNull()
            downloadStarting = false
            if (path != null) {
                localPath = path
                if (openAfter) {
                    openExternally(context, path, file.mimeType)
                }
            } else if (!viewModel.repository
                    .lastDownloadStoppedByUser
            ) {
                downloadError = app.televault.core.TransferLogic
                    .downloadFailureMessage(
                        file.name,
                        viewModel.repository.lastDownloadError,
                        offlineMarked = false,
                    )
            }
        }
    }
    // Local/offline copy first; a photo without one shows its
    // thumbnail immediately and downloads the full copy behind it
    // (current page only, so swiping past does not fetch everything).
    LaunchedEffect(
        file.chatId, file.messageId, file.localPath, isCurrent, retryTick,
    ) {
        val existing = withContext(Dispatchers.IO) {
            // A same-name thumbnail-sized copy must not pose as the
            // full photo: require the real size when it is known.
            file.localPath?.takeIf {
                val f = File(it)
                f.exists() && f.length() > 0 &&
                    (file.sizeBytes <= 0 || f.length() == file.sizeBytes)
            }
        }
        if (existing != null) localPath = existing
        if (localPath == null && existing == null && isCurrent &&
            (kind == MediaKind.Photo || isAudioFile(file.name, file.mimeType) ||
                isPdfFile(file.name, file.mimeType)) &&
            file.partsPresent >= file.partCount
        ) {
            downloading = true
            downloadFailed = false
            val downloaded = runCatching {
                viewModel.ensureDownloaded(file)
            }.getOrNull()
            localPath = downloaded
            downloading = false
            // Honest state: a blurry thumbnail with no explanation
            // reads as "the app ruined my photo" (reported 1.0.1).
            downloadFailed = downloaded == null
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            kind == MediaKind.Photo -> {
                // 3072 exact-size decode: zoom stays sharp on a
                // real camera photo instead of a 1500px sample.
                val full = rememberBitmap(localPath, maxSize = 3072)
                val thumb = rememberBitmap(file.thumbPath, maxSize = 1024)
                val bitmap = full ?: thumb
                if (bitmap != null) {
                    ZoomableImage(bitmap, file.name, onTap, onZoomedChange)
                } else {
                    Text(
                        if (downloading) {
                            "Full quality loading…"
                        } else {
                            "No preview yet."
                        },
                        color = Color.White,
                    )
                }
                if (full == null && (downloading || downloadFailed)) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 28.dp)
                            .background(
                                Color.Black.copy(alpha = 0.65f),
                                androidx.compose.foundation.shape
                                    .RoundedCornerShape(20.dp),
                            )
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (downloading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = Color.White,
                            )
                            Text(
                                "Preview only — full quality loading…",
                                color = Color.White,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        } else {
                            Text(
                                "Preview only — full quality could " +
                                    "not be downloaded.",
                                color = Color.White,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            TextButton(onClick = { retryTick++ }) {
                                Text("Retry")
                            }
                        }
                    }
                }
            }
            kind == MediaKind.Video && file.partCount <= 1 -> {
                if (isCurrent) {
                    StreamingVideoPlayer(
                        viewModel = viewModel,
                        file = file,
                        localPath = localPath,
                        onDownloaded = { localPath = it },
                        fullScreen = true,
                    )
                } else {
                    val thumb = rememberBitmap(file.thumbPath, maxSize = 1024)
                    if (thumb != null) {
                        Image(
                            bitmap = thumb.asImageBitmap(),
                            contentDescription = file.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    Text("▶", color = Color.White)
                }
            }
            isAudioFile(file.name, file.mimeType) -> {
                val path = localPath
                if (path == null) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (downloadFailed) {
                            Text(
                                "Audio could not be downloaded.",
                                color = Color.White,
                            )
                            Button(onClick = { retryTick++ }) {
                                Text("Retry")
                            }
                        } else {
                            CircularProgressIndicator(color = Color.White)
                            Text(
                                "Downloading audio from Telegram…",
                                color = Color.White,
                            )
                        }
                    }
                } else {
                    // Playlist: audio files in this list that are
                    // already on the phone (this one included).
                    val audioFiles = allFiles.filter {
                        isAudioFile(it.name, it.mimeType) &&
                            (it.localPath?.let { p -> File(p).exists() }
                                == true ||
                                (it.chatId == file.chatId &&
                                    it.messageId == file.messageId))
                    }
                    val tracks = audioFiles.map {
                        app.televault.media.AudioTrack(
                            it.name,
                            android.net.Uri.fromFile(
                                File(
                                    if (it.chatId == file.chatId &&
                                        it.messageId == file.messageId
                                    ) {
                                        path
                                    } else {
                                        it.localPath!!
                                    },
                                ),
                            ).toString(),
                        )
                    }
                    AudioPlayerPage(
                        tracks = tracks,
                        startIndex = audioFiles.indexOfFirst {
                            it.chatId == file.chatId &&
                                it.messageId == file.messageId
                        }.coerceAtLeast(0),
                        isCurrent = isCurrent,
                        onNextPage = {
                            val nextAudio = allFiles
                                .drop(pageIndex + 1)
                                .indexOfFirst {
                                    isAudioFile(it.name, it.mimeType)
                                }
                            if (nextAudio >= 0) {
                                goToPage(pageIndex + 1 + nextAudio)
                            }
                        },
                        onPreviousPage = {
                            val prevAudio = allFiles
                                .take(pageIndex)
                                .indexOfLast {
                                    isAudioFile(it.name, it.mimeType)
                                }
                            if (prevAudio >= 0) goToPage(prevAudio)
                        },
                    )
                }
            }
            isPdfFile(file.name, file.mimeType) -> {
                val path = localPath
                if (path == null) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (downloadFailed) {
                            Text(
                                "PDF could not be downloaded.",
                                color = Color.White,
                            )
                            Button(onClick = { retryTick++ }) {
                                Text("Retry")
                            }
                        } else {
                            CircularProgressIndicator(color = Color.White)
                            Text(
                                "Downloading PDF from Telegram…",
                                color = Color.White,
                            )
                        }
                    }
                } else {
                    PdfPage(File(path))
                }
            }
            else -> {
                val download = myDownload
                val downloadRunning = downloadStarting ||
                    download?.isRunning == true
                val downloadPaused = download?.phase ==
                    app.televault.td.ActiveDownloadPhase.Paused
                val neededBytes = app.televault.core.TransferLogic
                    .downloadNeededBytes(file.sizeBytes, file.partCount)
                val freeBytes = remember(file.chatId, file.messageId) {
                    context.filesDir.usableSpace
                }
                val notEnoughSpace = localPath == null &&
                    neededBytes > 0 && freeBytes < neededBytes
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                ) {
                    Text(
                        file.name,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        when {
                            file.partCount > 1 &&
                                file.partsPresent < file.partCount ->
                                "Large file stored in parts: " +
                                    "${file.partsPresent} of " +
                                    "${file.partCount} parts uploaded " +
                                    "so far. Download is possible " +
                                    "after backup finishes the rest."
                            file.partCount > 1 ->
                                "Large file stored in " +
                                    "${file.partCount} parts. Download " +
                                    "joins them into the exact " +
                                    "original file first."
                            localPath != null ->
                                "Downloaded on this phone."
                            else -> "Not downloaded on this phone yet."
                        },
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (localPath == null && file.sizeBytes > 0 &&
                        !downloadRunning && !downloadPaused
                    ) {
                        Text(
                            if (notEnoughSpace) {
                                "Not enough free space: needs about " +
                                    "${formatBytes(neededBytes)} free" +
                                    (if (file.partCount > 1) {
                                        " (parts + joined copy)"
                                    } else {
                                        ""
                                    }) +
                                    ", only ${formatBytes(freeBytes)} " +
                                    "is free. Free some space first."
                            } else {
                                "Needs about " +
                                    "${formatBytes(neededBytes)} free" +
                                    (if (file.partCount > 1) {
                                        " (parts + joined copy)"
                                    } else {
                                        ""
                                    }) +
                                    " · ${formatBytes(freeBytes)} free"
                            },
                            color = if (notEnoughSpace) {
                                Color(0xFFFFB4AB)
                            } else {
                                Color.White.copy(alpha = 0.65f)
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (downloadRunning || downloadPaused) {
                        LinearProgressIndicator(
                            progress = { download?.fraction ?: 0f },
                            modifier = Modifier.fillMaxWidth(),
                            color = Color.White,
                            trackColor = Color.White.copy(alpha = 0.25f),
                        )
                        Text(
                            when {
                                downloadStarting && download == null ->
                                    "Starting download…"
                                download?.phase ==
                                    app.televault.td
                                        .ActiveDownloadPhase.Joining ->
                                    download.message
                                download != null ->
                                    app.televault.core.TransferLogic
                                        .downloadProgressLabel(
                                            download.partIndex,
                                            download.partCount,
                                            download.doneBytes,
                                            download.totalBytes,
                                            download.speedBps,
                                        )
                                else -> "Starting download…"
                            },
                            color = Color.White,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (downloadPaused) {
                            Text(
                                "Paused — what already arrived " +
                                    "stays on the phone.",
                                color = Color.White.copy(alpha = 0.8f),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Row(
                            horizontalArrangement =
                                Arrangement.spacedBy(8.dp),
                        ) {
                            if (downloadPaused) {
                                Button(
                                    onClick = {
                                        startViewerDownload(false)
                                    },
                                    enabled = !downloadStarting,
                                ) {
                                    Text(
                                        if (downloadStarting) {
                                            "Pausing…"
                                        } else {
                                            "Resume"
                                        },
                                    )
                                }
                            } else {
                                OutlinedButton(
                                    onClick = {
                                        viewModel.repository
                                            .pauseActiveDownload()
                                    },
                                ) { Text("Pause") }
                            }
                            OutlinedButton(
                                onClick = {
                                    viewModel.repository
                                        .cancelActiveDownload()
                                },
                            ) { Text("Cancel") }
                        }
                    } else if (localPath != null) {
                        Text(
                            "Saved on this phone:\n$localPath",
                            color = Color.White.copy(alpha = 0.8f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(
                            onClick = {
                                openExternally(
                                    context, localPath!!, file.mimeType,
                                )
                            },
                        ) {
                            Text(
                                if (kind == MediaKind.File) {
                                    "Open"
                                } else {
                                    "Open externally"
                                },
                            )
                        }
                    } else {
                        val failureText = downloadError
                            ?: download?.takeIf {
                                it.phase == app.televault.td
                                    .ActiveDownloadPhase.Failed
                            }?.message
                        if (failureText != null) {
                            Text(
                                failureText,
                                color = Color(0xFFFFB4AB),
                                style = MaterialTheme.typography
                                    .bodyMedium,
                            )
                        }
                        if (download?.phase ==
                            app.televault.td
                                .ActiveDownloadPhase.Cancelled
                        ) {
                            Text(
                                download.message,
                                color = Color.White.copy(alpha = 0.8f),
                                style = MaterialTheme.typography
                                    .bodySmall,
                            )
                        }
                        Row(
                            horizontalArrangement =
                                Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = {
                                    startViewerDownload(false)
                                },
                                enabled = file.partsPresent >=
                                    file.partCount && !notEnoughSpace,
                            ) {
                                Text(
                                    if (failureText != null) {
                                        "Retry download"
                                    } else {
                                        "Download"
                                    },
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    startViewerDownload(true)
                                },
                                enabled = file.partsPresent >=
                                    file.partCount && !notEnoughSpace,
                            ) {
                                Text(
                                    if (kind == MediaKind.File) {
                                        "Open"
                                    } else {
                                        "Open externally"
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Full-screen local video (People / Files): plays the phone copy. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun LocalVideoPlayer(uri: android.net.Uri) {
    val context = LocalContext.current
    val player = remember(uri) {
        val renderersFactory =
            androidx.media3.exoplayer.DefaultRenderersFactory(context)
                .setEnableDecoderFallback(true)
        androidx.media3.exoplayer.ExoPlayer.Builder(context, renderersFactory)
            .build().apply {
                setMediaItem(androidx.media3.common.MediaItem.fromUri(uri))
                playWhenReady = true
                prepare()
            }
    }
    androidx.compose.runtime.DisposableEffect(player) {
        onDispose { player.release() }
    }
    Column(Modifier.fillMaxSize()) {
        androidx.compose.ui.viewinterop.AndroidView(
            factory = { ctx ->
                // TextureView layout, same as the streaming player:
                // SurfaceView can stay black inside a dialog.
                (android.view.LayoutInflater.from(ctx).inflate(
                    app.televault.R.layout.player_texture,
                    null,
                ) as androidx.media3.ui.PlayerView).apply {
                    this.player = player
                    useController = false
                }
            },
            update = { view -> view.player = player },
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        )
        VideoControlsBar(player)
    }
}

internal fun isAudioFile(name: String, mimeType: String = ""): Boolean {
    if (mimeType.startsWith("audio/")) return true
    return name.substringAfterLast('.', "").lowercase() in setOf(
        "mp3", "m4a", "aac", "ogg", "opus", "wav", "flac", "amr", "wma",
    )
}

internal fun isPdfFile(name: String, mimeType: String = ""): Boolean =
    mimeType == "application/pdf" ||
        name.substringAfterLast('.', "").lowercase() == "pdf"

/**
 * In-app audio player page (0.5.9): play/pause, seek, next/
 * previous, repeat, shuffle, speed and mute, backed by the
 * foreground [app.televault.media.AudioPlayback] service so it
 * keeps playing in the background with notification controls.
 * [tracks] is the playlist (same folder/list); [startIndex] is
 * this page's track. Playback starts when the page becomes the
 * current one and the track is not already playing.
 */
@Composable
internal fun AudioPlayerPage(
    tracks: List<app.televault.media.AudioTrack>,
    startIndex: Int,
    isCurrent: Boolean,
    onNextPage: () -> Unit,
    onPreviousPage: () -> Unit,
) {
    val context = LocalContext.current
    val state by app.televault.media.AudioPlayback.state
        .collectAsState()
    var positionMs by remember { mutableStateOf(0L) }
    var durationMs by remember { mutableStateOf(0L) }
    var scrubbing by remember { mutableStateOf<Float?>(null) }

    LaunchedEffect(isCurrent, tracks, startIndex) {
        if (isCurrent && tracks.isNotEmpty()) {
            val already = state.tracks == tracks &&
                state.index == startIndex &&
                app.televault.media.AudioPlayback.player != null
            if (!already) {
                app.televault.media.AudioPlayback.play(
                    context, tracks, startIndex,
                )
            }
        }
    }
    // Poll position for the seek bar (player lives in the service).
    LaunchedEffect(isCurrent) {
        while (isCurrent) {
            val player = app.televault.media.AudioPlayback.player
            if (player != null) {
                positionMs = player.currentPosition.coerceAtLeast(0)
                durationMs = player.duration.coerceAtLeast(0)
            }
            kotlinx.coroutines.delay(500)
        }
    }

    fun fmt(ms: Long): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            "♪",
            color = Color.White,
            style = MaterialTheme.typography.displayLarge,
        )
        Text(
            state.current?.title
                ?: tracks.getOrNull(startIndex)?.title.orEmpty(),
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (tracks.size > 1) {
            Text(
                "Track ${(state.index.takeIf { it >= 0 } ?: startIndex) + 1} " +
                    "of ${tracks.size} • keeps playing in the background",
                color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        val shownPosition = scrubbing?.let {
            (it * durationMs).toLong()
        } ?: positionMs
        androidx.compose.material3.Slider(
            value = if (durationMs > 0) {
                (shownPosition.toFloat() / durationMs).coerceIn(0f, 1f)
            } else {
                0f
            },
            onValueChange = { scrubbing = it },
            onValueChangeFinished = {
                scrubbing?.let {
                    app.televault.media.AudioPlayback.seekTo(
                        (it * durationMs).toLong(),
                    )
                }
                scrubbing = null
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth()) {
            Text(fmt(shownPosition), color = Color.White)
            Box(Modifier.weight(1f))
            Text(fmt(durationMs), color = Color.White)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = {
                app.televault.media.AudioPlayback.toggleShuffle()
            }) {
                Text(
                    if (state.shuffle) "Shuffle ✓" else "Shuffle",
                    color = Color.White,
                )
            }
            // Next/previous drive the service playlist only.
            // Moving the pager too double-advanced and broke
            // shuffle (service random, pager sequential).
            TextButton(onClick = {
                app.televault.media.AudioPlayback.previous()
            }) { Text("⏮", color = Color.White) }
            Button(onClick = {
                if (app.televault.media.AudioPlayback.player == null ||
                    state.tracks.isEmpty()
                ) {
                    app.televault.media.AudioPlayback.play(
                        context, tracks, startIndex,
                    )
                } else {
                    app.televault.media.AudioPlayback.togglePlayPause()
                }
            }) {
                Text(if (state.playing) "⏸ Pause" else "▶ Play")
            }
            TextButton(onClick = {
                app.televault.media.AudioPlayback.next()
            }) { Text("⏭", color = Color.White) }
            TextButton(onClick = {
                app.televault.media.AudioPlayback.cycleRepeat()
            }) {
                Text(
                    when (state.repeat) {
                        app.televault.media.AudioRepeat.Off -> "Repeat"
                        app.televault.media.AudioRepeat.All -> "Repeat all ✓"
                        app.televault.media.AudioRepeat.One -> "Repeat one ✓"
                    },
                    color = Color.White,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                app.televault.media.AudioPlayback.cycleSpeed()
            }) {
                Text("Speed ${state.speed}×", color = Color.White)
            }
            TextButton(onClick = {
                app.televault.media.AudioPlayback.toggleMute()
            }) {
                Text(
                    if (state.muted) "Unmute" else "Mute",
                    color = Color.White,
                )
            }
            TextButton(onClick = {
                app.televault.media.AudioPlayback.stop(context)
            }) { Text("Stop", color = Color.White) }
        }
    }
}

/** In-app PDF preview (0.5.9): pages rendered on the phone. */
@Composable
internal fun PdfPage(file: File) {
    var pageCount by remember(file.absolutePath) { mutableStateOf(0) }
    var failed by remember(file.absolutePath) { mutableStateOf(false) }
    val rendererState = remember(file.absolutePath) {
        mutableStateOf<android.graphics.pdf.PdfRenderer?>(null)
    }
    val fdState = remember(file.absolutePath) {
        mutableStateOf<android.os.ParcelFileDescriptor?>(null)
    }
    LaunchedEffect(file.absolutePath) {
        withContext(Dispatchers.IO) {
            runCatching {
                val fd = android.os.ParcelFileDescriptor.open(
                    file,
                    android.os.ParcelFileDescriptor.MODE_READ_ONLY,
                )
                val renderer = try {
                    android.graphics.pdf.PdfRenderer(fd)
                } catch (e: Exception) {
                    runCatching { fd.close() }
                    throw e
                }
                fdState.value = fd
                rendererState.value = renderer
                pageCount = renderer.pageCount
            }.onFailure { failed = true }
        }
    }
    androidx.compose.runtime.DisposableEffect(file.absolutePath) {
        onDispose {
            // Synchronized with page rendering on the IO thread.
            rendererState.value?.let { r ->
                synchronized(r) { runCatching { r.close() } }
            }
            runCatching { fdState.value?.close() }
        }
    }
    when {
        failed -> Box(
            Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "Could not preview this PDF inside TeleVault. " +
                    "Use \"Open externally\" in the menu.",
                color = Color.White,
                modifier = Modifier.padding(24.dp),
            )
        }
        pageCount == 0 -> Box(
            Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) { CircularProgressIndicator(color = Color.White) }
        else -> androidx.compose.foundation.lazy.LazyColumn(
            Modifier
                .fillMaxSize()
                .background(Color.DarkGray),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = androidx.compose.foundation.layout
                .PaddingValues(8.dp),
        ) {
            items(pageCount) { index ->
                val bitmap by androidx.compose.runtime.produceState<Bitmap?>(
                    null, file.absolutePath, index,
                ) {
                    value = withContext(Dispatchers.IO) {
                        val renderer = rendererState.value
                            ?: return@withContext null
                        synchronized(renderer) {
                            runCatching {
                                renderer.openPage(index).use { page ->
                                    // Cap both dimensions: a very
                                    // tall page must not OOM.
                                    var width = 1080
                                    var height = (width.toFloat() *
                                        page.height / page.width)
                                        .toInt().coerceAtLeast(1)
                                    if (height > 4096) {
                                        width = (width.toFloat() *
                                            4096 / height).toInt()
                                            .coerceAtLeast(1)
                                        height = 4096
                                    }
                                    val bmp = Bitmap.createBitmap(
                                        width, height,
                                        Bitmap.Config.ARGB_8888,
                                    )
                                    bmp.eraseColor(
                                        android.graphics.Color.WHITE,
                                    )
                                    page.render(
                                        bmp, null, null,
                                        android.graphics.pdf.PdfRenderer
                                            .Page.RENDER_MODE_FOR_DISPLAY,
                                    )
                                    bmp
                                }
                            }.getOrNull()
                        }
                    }
                }
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap!!.asImageBitmap(),
                        contentDescription = "Page ${index + 1}",
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "Page ${index + 1}…",
                            color = Color.White,
                        )
                    }
                }
            }
        }
    }
}

/** One local media file (Files / Vault temp) as a viewer page. */
@Composable
internal fun LocalMediaPage(
    file: File,
    isCurrent: Boolean,
    onTap: () -> Unit,
    onZoomedChange: (Boolean) -> Unit,
    audioTracks: List<app.televault.media.AudioTrack> = emptyList(),
    audioIndex: Int = 0,
    onNextPage: () -> Unit = {},
    onPreviousPage: () -> Unit = {},
) {
    val kind = mediaKindOf("", file.name)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            isAudioFile(file.name) -> AudioPlayerPage(
                tracks = audioTracks.ifEmpty {
                    listOf(
                        app.televault.media.AudioTrack(
                            file.name,
                            android.net.Uri.fromFile(file).toString(),
                        ),
                    )
                },
                startIndex = audioIndex,
                isCurrent = isCurrent,
                onNextPage = onNextPage,
                onPreviousPage = onPreviousPage,
            )
            isPdfFile(file.name) -> PdfPage(file)
            kind == MediaKind.Photo -> {
                val bitmap = rememberBitmap(file.absolutePath, maxSize = 2048)
                if (bitmap != null) {
                    ZoomableImage(bitmap, file.name, onTap, onZoomedChange)
                } else {
                    Text(
                        "Could not open this photo.",
                        color = Color.White,
                    )
                }
            }
            kind == MediaKind.Video -> {
                if (isCurrent) {
                    LocalVideoPlayer(android.net.Uri.fromFile(file))
                } else {
                    Text("▶", color = Color.White)
                }
            }
            else -> Text(file.name, color = Color.White)
        }
    }
}

/**
 * Video controls bar (0.5.9): play/pause, seek, speed, mute and
 * repeat for any ExoPlayer. Next/previous live in the viewer's
 * top bar / swipe, since they move through the list.
 */
@Composable
internal fun VideoControlsBar(
    player: androidx.media3.exoplayer.ExoPlayer,
) {
    var playing by remember(player) { mutableStateOf(player.isPlaying) }
    var positionMs by remember(player) { mutableStateOf(0L) }
    var durationMs by remember(player) { mutableStateOf(0L) }
    var speed by remember(player) { mutableStateOf(1f) }
    var muted by remember(player) { mutableStateOf(false) }
    var repeat by remember(player) { mutableStateOf(false) }
    var scrubbing by remember { mutableStateOf<Float?>(null) }

    androidx.compose.runtime.DisposableEffect(player) {
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    LaunchedEffect(player) {
        while (true) {
            positionMs = player.currentPosition.coerceAtLeast(0)
            durationMs = player.duration.coerceAtLeast(0)
            kotlinx.coroutines.delay(500)
        }
    }
    fun fmt(ms: Long): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }
    Column(
        Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        val shown = scrubbing?.let { (it * durationMs).toLong() }
            ?: positionMs
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                if (player.isPlaying) player.pause() else player.play()
            }) {
                Text(if (playing) "⏸" else "▶", color = Color.White)
            }
            Text(
                "${fmt(shown)} / ${fmt(durationMs)}",
                color = Color.White,
                style = MaterialTheme.typography.bodySmall,
            )
            androidx.compose.material3.Slider(
                value = if (durationMs > 0) {
                    (shown.toFloat() / durationMs).coerceIn(0f, 1f)
                } else {
                    0f
                },
                onValueChange = { scrubbing = it },
                onValueChangeFinished = {
                    scrubbing?.let {
                        player.seekTo((it * durationMs).toLong())
                    }
                    scrubbing = null
                },
                modifier = Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = {
                val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
                speed = speeds.firstOrNull { it > speed + 0.01f }
                    ?: speeds.first()
                player.setPlaybackSpeed(speed)
            }) { Text("Speed ${speed}×", color = Color.White) }
            TextButton(onClick = {
                muted = !muted
                player.volume = if (muted) 0f else 1f
            }) {
                Text(if (muted) "Unmute" else "Mute", color = Color.White)
            }
            TextButton(onClick = {
                repeat = !repeat
                player.repeatMode = if (repeat) {
                    androidx.media3.common.Player.REPEAT_MODE_ONE
                } else {
                    androidx.media3.common.Player.REPEAT_MODE_OFF
                }
            }) {
                Text(
                    if (repeat) "Repeat ✓" else "Repeat",
                    color = Color.White,
                )
            }
        }
    }
}
