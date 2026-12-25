package app.televault.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.Icons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.televault.core.MediaKind
import app.televault.core.Phase3Logic
import app.televault.core.formatBytes
import app.televault.core.mediaKindOf
import app.televault.data.FileEntity
import app.televault.data.FolderEntity
import app.televault.td.FolderMember
import app.televault.td.ShareTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * Phase 3 UI: search, dashboard, trash, multi-account, sharing and
 * folder covers. Plain Material3 (premium styling is Phase 6).
 * GalleryCell / FileDetailDialog live in Screens.kt (internal).
 */

private fun phase3FileKey(file: FileEntity) = "${file.chatId}:${file.messageId}"

@Composable
private fun StatRow(
    label: String,
    value: String,
    onClick: (() -> Unit)? = null,
    thumbPath: String? = null,
) {
    // Mini card row, same style as Files/Folders cards. Rows with
    // an onClick show a chevron so it is obvious they open
    // something (0.5.9: dashboard rows used to look tappable but
    // did nothing).
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.clickable { onClick() }
                } else {
                    Modifier
                },
            ),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (thumbPath != null) {
                val bitmap = rememberBitmap(thumbPath, maxSize = 192)
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = label,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                }
            }
            Text(
                label,
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                value,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (onClick != null) {
                Text(
                    "›",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun Phase3ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            Button(onClick = onConfirm) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

// ---------------------------------------------------------------------
// 1. Search
// ---------------------------------------------------------------------

private enum class SearchDateRange(val label: String) {
    AnyTime("Any time"),
    Today("Today"),
    ThisWeek("This week"),
    ThisMonth("This month"),
    ThisYear("This year"),
}

private enum class SearchSizeRange(val label: String) {
    AnySize("Any size"),
    Under1Mb("<1 MB"),
    From1To100Mb("1-100 MB"),
    Over100Mb(">100 MB"),
}

private fun searchDateFromEpochSeconds(range: SearchDateRange): Long {
    val today = LocalDate.now()
    val start = when (range) {
        SearchDateRange.AnyTime -> return 0L
        SearchDateRange.Today -> today
        SearchDateRange.ThisWeek -> today.with(DayOfWeek.MONDAY)
        SearchDateRange.ThisMonth -> today.withDayOfMonth(1)
        SearchDateRange.ThisYear -> today.withDayOfYear(1)
    }
    return start.atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SearchScreen(
    viewModel: AppViewModel,
    onOpenPeople: () -> Unit = {},
    // Dashboard "Uploaded this month" (0.5.9): each new nonce
    // resets Search to this month's files.
    thisMonthRequest: Int = 0,
    onThisMonthRequestConsumed: () -> Unit = {},
) {
    val foldersState by viewModel.folders.collectAsState()
    val filesState by viewModel.files.collectAsState()
    // Phase 5: searching a person's name finds their photos.
    val peopleState by viewModel.people.collectAsState()
    val facesState by viewModel.faces.collectAsState()
    val backupItems by produceState(
        initialValue = emptyList<app.televault.data.BackupItemEntity>(),
        facesState,
    ) {
        value = viewModel.backupItemsForSearch()
    }
    // Null = index still loading; never show "no results" for that.
    val indexLoading = foldersState == null || filesState == null
    val folders = foldersState ?: emptyList()
    val files = filesState ?: emptyList()

    // Saveable: returning to Search restores query + filters (and,
    // with the first-composition guard below, the scroll position)
    // instead of resetting everything to the top.
    var queryText by rememberSaveable { mutableStateOf("") }
    var folderFilter by rememberSaveable { mutableStateOf<Long?>(null) }
    var kindFilterName by rememberSaveable { mutableStateOf<String?>(null) }
    val kindFilter = kindFilterName?.let { name ->
        runCatching { MediaKind.valueOf(name) }.getOrNull()
    }
    var dateRangeName by rememberSaveable {
        mutableStateOf(SearchDateRange.AnyTime.name)
    }
    val dateRange = runCatching { SearchDateRange.valueOf(dateRangeName) }
        .getOrDefault(SearchDateRange.AnyTime)
    var sizeRangeName by rememberSaveable {
        mutableStateOf(SearchSizeRange.AnySize.name)
    }
    val sizeRange = runCatching { SearchSizeRange.valueOf(sizeRangeName) }
        .getOrDefault(SearchSizeRange.AnySize)
    var marked by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selected by remember { mutableStateOf<FileEntity?>(null) }
    var showShare by remember { mutableStateOf(false) }
    LaunchedEffect(thisMonthRequest) {
        if (thisMonthRequest > 0) {
            queryText = ""
            folderFilter = null
            kindFilterName = null
            sizeRangeName = SearchSizeRange.AnySize.name
            dateRangeName = SearchDateRange.ThisMonth.name
            marked = emptySet()
            onThisMonthRequestConsumed()
        }
    }
    var confirmTrash by remember { mutableStateOf(false) }

    fun toggleMarked(file: FileEntity) {
        val key = phase3FileKey(file)
        marked = if (key in marked) marked - key else marked + key
    }

    val folderNameByChat = remember(folders) {
        folders.associate { it.chatId to it.name }
    }
    val searchQuery = remember(queryText, folderFilter, kindFilter, dateRange, sizeRange) {
        val mb = 1024L * 1024L
        Phase3Logic.SearchQuery(
            text = queryText.trim(),
            folderChatId = folderFilter,
            kind = kindFilter,
            fromEpochSeconds = searchDateFromEpochSeconds(dateRange),
            toEpochSeconds = Long.MAX_VALUE,
            minSizeBytes = when (sizeRange) {
                SearchSizeRange.From1To100Mb -> mb
                SearchSizeRange.Over100Mb -> 100L * mb
                else -> 0L
            },
            maxSizeBytes = when (sizeRange) {
                SearchSizeRange.Under1Mb -> mb
                SearchSizeRange.From1To100Mb -> 100L * mb
                else -> Long.MAX_VALUE
            },
        )
    }

    // Filtering runs off the main thread, debounced while typing;
    // a new keystroke/filter cancels the previous pass.
    var searching by remember { mutableStateOf(false) }
    // Person-name matching only matters with text in the box;
    // keying on people/faces/backupItems unconditionally restarted
    // the 3000-file filter on every cold-start emission and kept
    // Search empty until they settled (0.5.9).
    val personInputs = if (searchQuery.text.isBlank()) {
        null
    } else {
        Triple(peopleState, facesState, backupItems)
    }
    val results by produceState(
        initialValue = emptyList<FileEntity>(),
        files, folderNameByChat, searchQuery, personInputs,
    ) {
        searching = true
        if (searchQuery.text.isNotBlank()) delay(250)
        value = withContext(Dispatchers.Default) {
            // Person-name match: mediaKeys of matching people ->
            // backed-up cloud files (by folder+message, or by hash).
            val matchedPeople = (peopleState ?: emptyList()).filter {
                !it.hidden &&
                    app.televault.core.FaceLogic.nameMatchesQuery(
                        it.name, searchQuery.text,
                    )
            }
            val personMediaKeys = if (matchedPeople.isEmpty()) {
                emptySet()
            } else {
                val ids = matchedPeople.map { it.personId }.toSet()
                (facesState ?: emptyList())
                    .filter { it.personId in ids }
                    .map { it.mediaKey }.toSet()
            }
            val personCloudKeys = HashSet<String>()
            val personHashes = HashSet<String>()
            if (personMediaKeys.isNotEmpty()) {
                for (item in backupItems) {
                    if (item.mediaKey in personMediaKeys) {
                        if (item.folderChatId != 0L && item.messageId != 0L) {
                            personCloudKeys +=
                                "${item.folderChatId}:${item.messageId}"
                        }
                        item.sha256?.takeIf { it.isNotBlank() }
                            ?.let { personHashes += it }
                    }
                }
            }
            files.filter { file ->
                val personHit =
                    "${file.chatId}:${file.messageId}" in personCloudKeys ||
                        (file.sha256.isNotBlank() && file.sha256 in personHashes)
                // Person hits still respect folder/kind/date/size
                // filters: re-check with blank text.
                if (personHit) {
                    Phase3Logic.matchesSearch(
                        name = file.name,
                        folderName = folderNameByChat[file.chatId] ?: "",
                        mimeType = file.mimeType,
                        epochSeconds = file.epochSeconds,
                        sizeBytes = file.sizeBytes,
                        folderChatId = file.chatId,
                        query = searchQuery.copy(text = ""),
                    )
                } else {
                    Phase3Logic.matchesSearch(
                    name = file.name,
                    folderName = folderNameByChat[file.chatId] ?: "",
                    mimeType = file.mimeType,
                    epochSeconds = file.epochSeconds,
                    sizeBytes = file.sizeBytes,
                    folderChatId = file.chatId,
                        query = searchQuery,
                    )
                }
            }.sortedByDescending { it.epochSeconds }
        }
        searching = false
    }
    // Actions act only on visible (matching) marked files.
    val markedFiles = remember(results, marked) {
        results.filter { phase3FileKey(it) in marked }
    }
    val filtersActive = folderFilter != null || kindFilter != null ||
        dateRange != SearchDateRange.AnyTime ||
        sizeRange != SearchSizeRange.AnySize
    // Back layers: selection, then query, then filters.
    BackHandler(
        enabled = marked.isNotEmpty() || queryText.isNotBlank() ||
            filtersActive,
    ) {
        when {
            marked.isNotEmpty() -> marked = emptySet()
            queryText.isNotBlank() -> queryText = ""
            else -> {
                folderFilter = null
                kindFilterName = null
                dateRangeName = SearchDateRange.AnyTime.name
                sizeRangeName = SearchSizeRange.AnySize.name
            }
        }
    }
    val searchGridState = rememberLazyGridState()
    // Collapsing filter card (0.5.6, same as Cloud): scrolling the
    // results folds the four filter rows into one slim summary row;
    // tapping it or returning to the top brings them back. The
    // search field itself stays outside the card, so typing/focus
    // is never disturbed by the fold.
    val searchHeaderState = rememberCollapsingHeaderState {
        Triple(
            searchGridState.firstVisibleItemIndex,
            searchGridState.firstVisibleItemScrollOffset,
            searchGridState.isScrollInProgress,
        )
    }
    // Hoisted so chip rows keep horizontal scroll across fold/unfold.
    val folderChipsScroll = rememberScrollState()
    val kindChipsScroll = rememberScrollState()
    val dateChipsScroll = rememberScrollState()
    val sizeChipsScroll = rememberScrollState()
    // No results = nothing to scroll: keep filters reachable.
    LaunchedEffect(results.isEmpty()) {
        if (results.isEmpty()) searchHeaderState.reset()
    }
    // First-composition guard: typing/changing a filter scrolls to
    // the top, but coming back to Search keeps the restored scroll.
    var searchFirstComposition by remember { mutableStateOf(true) }
    LaunchedEffect(queryText, folderFilter, kindFilter, dateRange, sizeRange) {
        if (searchFirstComposition) {
            searchFirstComposition = false
        } else {
            searchGridState.scrollToItem(0)
        }
    }

    // Same stale-filter guard as Cloud.
    LaunchedEffect(foldersState, folderFilter) {
        if (foldersState != null && folderFilter != null &&
            folders.none { it.chatId == folderFilter }
        ) {
            folderFilter = null
        }
    }

    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = queryText,
            onValueChange = { queryText = it },
            label = { Text("Search") },
            placeholder = { Text("File, folder or person name…") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        CollapsingHeaderCard(
            state = searchHeaderState,
            title = "Filters",
            slimSubtitle = buildString {
                append(
                    folders.firstOrNull { it.chatId == folderFilter }
                        ?.name ?: "All folders",
                )
                append(" • ")
                append(
                    when (kindFilter) {
                        MediaKind.Photo -> "Photos"
                        MediaKind.Video -> "Videos"
                        MediaKind.File -> "Files"
                        null -> "All kinds"
                    },
                )
                if (dateRange != SearchDateRange.AnyTime) {
                    append(" • ")
                    append(dateRange.label)
                }
                if (sizeRange != SearchSizeRange.AnySize) {
                    append(" • ")
                    append(sizeRange.label)
                }
            },
            expandLabel = "Show search filters",
            collapseLabel = "Hide search filters",
        ) {
            Row(
                modifier = Modifier.horizontalScroll(folderChipsScroll),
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
            Row(
                modifier = Modifier.horizontalScroll(kindChipsScroll),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = kindFilter == null,
                    onClick = { kindFilterName = null },
                    label = { Text("All") },
                )
                listOf(
                    MediaKind.Photo to "Photos",
                    MediaKind.Video to "Videos",
                    MediaKind.File to "Files",
                ).forEach { (kind, label) ->
                    FilterChip(
                        selected = kindFilter == kind,
                        onClick = { kindFilterName = kind.name },
                        label = { Text(label) },
                    )
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(dateChipsScroll),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SearchDateRange.entries.forEach { range ->
                    FilterChip(
                        selected = dateRange == range,
                        onClick = { dateRangeName = range.name },
                        label = { Text(range.label) },
                    )
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(sizeChipsScroll),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SearchSizeRange.entries.forEach { range ->
                    FilterChip(
                        selected = sizeRange == range,
                        onClick = { sizeRangeName = range.name },
                        label = { Text(range.label) },
                    )
                }
            }
        }

        if (markedFiles.isNotEmpty()) {
            val allOffline = markedFiles.all { it.offline }
            SelectionToolbar(
                title = "${markedFiles.size} selected",
                collapseSignal = searchGridState.isScrollInProgress,
                primary = listOf(
                    SelectionAction(
                        label = "Select all",
                        icon = SelectAllSelectionIcon,
                        onClick = {
                            marked = results.map { phase3FileKey(it) }.toSet()
                        },
                    ),
                    SelectionAction(
                        label = "Share to Telegram",
                        icon = Icons.Filled.Send,
                        onClick = { showShare = true },
                    ),
                    SelectionAction(
                        label = "Trash",
                        icon = Icons.Filled.Delete,
                        destructive = true,
                        onClick = { confirmTrash = true },
                    ),
                    SelectionAction(
                        label = "Clear selection",
                        icon = Icons.Filled.Close,
                        onClick = { marked = emptySet() },
                    ),
                ),
                more = listOf(
                    SelectionAction(
                        label = if (allOffline) {
                            "Offline off"
                        } else {
                            "Offline on"
                        },
                        icon = OfflineSelectionIcon,
                        onClick = {
                            markedFiles.forEach { file ->
                                viewModel.setFileOffline(file, !allOffline)
                            }
                        },
                    ),
                ),
            )
        }

        val matchedPeopleForChips = remember(peopleState, queryText) {
            if (queryText.isBlank()) {
                emptyList()
            } else {
                (peopleState ?: emptyList()).filter {
                    !it.hidden &&
                        app.televault.core.FaceLogic.nameMatchesQuery(
                            it.name, queryText,
                        )
                }
            }
        }
        if (matchedPeopleForChips.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                matchedPeopleForChips.forEach { person ->
                    FilterChip(
                        selected = true,
                        onClick = onOpenPeople,
                        label = {
                            Text(
                                "👤 ${person.name} · ${person.faceCount} " +
                                    "photo(s) — open People",
                            )
                        },
                    )
                }
            }
        }

        Text(
            when {
                indexLoading -> "Loading your files…"
                searching -> "Searching…"
                results.size == 1 -> "1 result"
                else -> "${results.size} results"
            },
            style = MaterialTheme.typography.bodySmall,
        )

        when {
            indexLoading || searching -> Unit
            files.isEmpty() -> Text("No files yet. Upload something first, then search it here.")
            results.isEmpty() -> Text(
                "No files match. Try a different name or clear some filters.",
            )
            else -> {
                if (markedFiles.isEmpty()) {
                    Text(
                        "Long-press a file to select it for Trash, sharing or offline.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    state = searchGridState,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(results, key = { phase3FileKey(it) }) { file ->
                        GalleryCell(
                            viewModel = viewModel,
                            file = file,
                            marked = phase3FileKey(file) in marked,
                            onClick = {
                                if (marked.isNotEmpty()) {
                                    toggleMarked(file)
                                } else {
                                    selected = file
                                }
                            },
                            onLongClick = { toggleMarked(file) },
                        )
                    }
                }
    FastScrollThumb(searchGridState) { index ->
                        results.getOrNull(index)
                            ?.let { dayLabel(it.epochSeconds) } ?: ""
                    }
}
            }
        }
    }

    selected?.let { file ->
        // Full-screen viewer over the search results.
        val freshByKey = files.associateBy { it.chatId to it.messageId }
        val viewerFiles = results.map {
            freshByKey[it.chatId to it.messageId] ?: it
        }.ifEmpty { listOf(file) }
        FullScreenFileViewer(
            viewModel = viewModel,
            files = viewerFiles,
            initialFile = file,
            folderNameOf = { f -> folderNameByChat[f.chatId] },
            onClose = { selected = null },
        )
    }

    if (showShare && markedFiles.isNotEmpty()) {
        ShareToTelegramDialog(
            viewModel = viewModel,
            files = markedFiles,
            onDismiss = { showShare = false },
        )
    }

    if (confirmTrash && markedFiles.isNotEmpty()) {
        Phase3ConfirmDialog(
            title = "Move to Trash?",
            text = "${markedFiles.size} file(s) will move to Trash " +
                "and be deleted permanently after 30 days. You can " +
                "restore them from Settings > Trash until then.",
            confirmLabel = "Move to Trash",
            onDismiss = { confirmTrash = false },
            onConfirm = {
                confirmTrash = false
                viewModel.trashFiles(markedFiles)
                marked = emptySet()
            },
        )
    }
}

// ---------------------------------------------------------------------
// 2. Dashboard
// ---------------------------------------------------------------------

private data class DashboardFolderRow(
    val folder: FolderEntity,
    val count: Int,
    val bytes: Long,
    val coverPath: String?,
)

private data class DashboardStats(
    val totalBytes: Long,
    val fileCount: Int,
    val kindCounts: Map<MediaKind, Int>,
    val kindBytes: Map<MediaKind, Long>,
    val folderRows: List<DashboardFolderRow>,
    val trashCount: Int,
    val trashBytes: Long,
    val offlineCount: Int,
    val offlineBytes: Long,
    val largest: List<FileEntity>,
    val thisMonthCount: Int,
    val thisMonthBytes: Long,
)

@Composable
internal fun DashboardCard(
    viewModel: AppViewModel,
    onOpenKind: (MediaKind) -> Unit = {},
    onOpenFolder: (Long) -> Unit = {},
    onOpenTrash: () -> Unit = {},
    onOpenOffline: () -> Unit = {},
    onOpenThisMonth: () -> Unit = {},
) {
    val foldersState by viewModel.folders.collectAsState()
    val filesState by viewModel.files.collectAsState()
    // Phase 5: searching a person's name finds their photos.
    val peopleState by viewModel.people.collectAsState()
    val facesState by viewModel.faces.collectAsState()
    val backupItems by produceState(
        initialValue = emptyList<app.televault.data.BackupItemEntity>(),
        facesState,
    ) {
        value = viewModel.backupItemsForSearch()
    }
    val trash by viewModel.trashFiles.collectAsState()
    val folders = foldersState ?: emptyList()
    val files = filesState ?: emptyList()
    val indexLoading = foldersState == null || filesState == null

    // Memoized: aggregating thousands of rows on every recomposition
    // (e.g. each upload progress tick) would jank.
    val stats = remember(files, folders, trash) {
        val byKind = files.groupBy { mediaKindOf(it.mimeType, it.name) }
        val byFolder = files.groupBy { it.chatId }
        val monthStart = YearMonth.now().atDay(1)
            .atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        val thisMonth = files.filter { it.epochSeconds >= monthStart }
        val offline = files.filter {
            app.televault.core.RestoreLogic.isOfflineAvailable(
                it.offline, it.localPath,
            )
        }
        DashboardStats(
            totalBytes = files.sumOf { it.sizeBytes },
            fileCount = files.size,
            kindCounts = byKind.mapValues { it.value.size },
            kindBytes = byKind.mapValues { entry -> entry.value.sumOf { it.sizeBytes } },
            folderRows = folders.map { folder ->
                val folderFiles = byFolder[folder.chatId] ?: emptyList()
                DashboardFolderRow(
                    folder = folder,
                    count = folderFiles.size,
                    bytes = folderFiles.sumOf { it.sizeBytes },
                    coverPath = folder.coverThumbPath?.takeIf { it.isNotBlank() }
                        ?: folderFiles.firstOrNull {
                            mediaKindOf(it.mimeType, it.name) ==
                                MediaKind.Photo
                        }?.let { f -> f.thumbPath?.takeIf { it.isNotBlank() } ?: f.localPath?.takeIf { it.isNotBlank() } },
                )
            }.sortedByDescending { it.bytes },
            trashCount = trash.size,
            trashBytes = trash.sumOf { it.sizeBytes },
            offlineCount = offline.size,
            offlineBytes = offline.sumOf { it.sizeBytes },
            largest = files.sortedByDescending { it.sizeBytes }.take(5),
            thisMonthCount = thisMonth.size,
            thisMonthBytes = thisMonth.sumOf { it.sizeBytes },
        )
    }
    // Re-read when the index changes (downloads/uploads move free space).
    val freeSpace = remember(files.size) { viewModel.freeSpaceBytes() }
    var largestSelected by remember { mutableStateOf<FileEntity?>(null) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            GradientHero(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "Storage",
                        style = MaterialTheme.typography.titleMedium,
                        color = LocalTeleVaultPalette.current.heroOn,
                    )
                    if (indexLoading) {
                        Text(
                            "Loading your files…",
                            color = LocalTeleVaultPalette.current.heroOn,
                        )
                    } else {
                        Text(
                            Phase3Logic.formatGb(stats.totalBytes),
                            style = MaterialTheme.typography.headlineMedium,
                            color = LocalTeleVaultPalette.current.heroOn,
                        )
                        Text(
                            "${stats.fileCount} file(s) in " +
                                "${folders.size} folder(s) on Telegram",
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalTeleVaultPalette.current.heroOn,
                        )
                        // Concept-style storage bar: backed-up share
                        // of backed-up + phone free space.
                        val denom = stats.totalBytes + freeSpace
                        if (denom > 0) {
                            LinearProgressIndicator(
                                progress = {
                                    (stats.totalBytes.toFloat() / denom)
                                        .coerceIn(0f, 1f)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                color = LocalTeleVaultPalette.current
                                    .heroOn,
                                trackColor = LocalTeleVaultPalette
                                    .current.heroOn
                                    .copy(alpha = 0.25f),
                            )
                        }
                    }
                }
            }
            if (!indexLoading) {
                listOf(
                    MediaKind.Photo to "Photos",
                    MediaKind.Video to "Videos",
                    MediaKind.File to "Files",
                ).forEach { (kind, label) ->
                    StatRow(
                        label,
                        "${stats.kindCounts[kind] ?: 0} • " +
                            formatBytes(stats.kindBytes[kind] ?: 0L),
                        onClick = { onOpenKind(kind) },
                    )
                }
                StatRow(
                    "Uploaded this month",
                    "${stats.thisMonthCount} • ${formatBytes(stats.thisMonthBytes)}",
                    onClick = onOpenThisMonth,
                )
                StatRow(
                    "Available offline on this phone",
                    "${stats.offlineCount} • ${formatBytes(stats.offlineBytes)}",
                    onClick = onOpenOffline,
                )
                StatRow(
                    "Trash",
                    "${stats.trashCount} • ${formatBytes(stats.trashBytes)}",
                    onClick = onOpenTrash,
                )
                StatRow("Free space on this phone", formatBytes(freeSpace))
                // Vault size is shown only while the Vault is unlocked;
                // locked, the Dashboard reveals nothing about it.
                val vaultState by viewModel.vault.state.collectAsState()
                val vaultUnlocked = vaultState as?
                    app.televault.vault.VaultState.Unlocked
                if (vaultUnlocked != null && !vaultUnlocked.isDecoy) {
                    StatRow(
                        "Private Vault (encrypted)",
                        "${vaultUnlocked.liveItems.size} • " +
                            formatBytes(vaultUnlocked.totalBytes),
                    )
                }

                if (stats.folderRows.isNotEmpty()) {
                    HorizontalDivider()
                    Text("By folder", style = MaterialTheme.typography.titleSmall)
                    stats.folderRows.forEach { row ->
                        StatRow(
                            row.folder.name,
                            "${row.count} • ${formatBytes(row.bytes)}",
                            onClick = { onOpenFolder(row.folder.chatId) },
                            thumbPath = row.coverPath,
                        )
                    }
                }

                if (stats.largest.isNotEmpty()) {
                    HorizontalDivider()
                    Text("Largest files", style = MaterialTheme.typography.titleSmall)
                    stats.largest.forEach { file ->
                        StatRow(
                            file.name,
                            formatBytes(file.sizeBytes),
                            onClick = { largestSelected = file },
                            thumbPath = file.thumbPath?.takeIf { it.isNotBlank() }
                                ?: file.localPath?.takeIf { it.isNotBlank() },
                        )
                    }
                }
            }
        }
    }
    largestSelected?.let { file ->
        FullScreenFileViewer(
            viewModel = viewModel,
            files = stats.largest.ifEmpty { listOf(file) },
            initialFile = file,
            folderNameOf = { f ->
                folders.firstOrNull { it.chatId == f.chatId }?.name
            },
            onClose = { largestSelected = null },
        )
    }
}

// ---------------------------------------------------------------------
// 3. Trash
// ---------------------------------------------------------------------

@Composable
internal fun TrashCard(viewModel: AppViewModel) {
    val trash by viewModel.trashFiles.collectAsState()
    var showTrash by remember { mutableStateOf(false) }
    val trashBytes = remember(trash) { trash.sumOf { it.sizeBytes } }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Trash", style = MaterialTheme.typography.titleMedium)
            Text("${trash.size} file(s) • ${formatBytes(trashBytes)}")
            Text(
                "Files in Trash are deleted permanently after 30 days.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = { showTrash = true }) { Text("Open Trash") }
        }
    }

    if (showTrash) {
        TrashDialog(viewModel = viewModel, onDismiss = { showTrash = false })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrashDialog(viewModel: AppViewModel, onDismiss: () -> Unit) {
    val trash by viewModel.trashFiles.collectAsState()
    var kindFilter by remember { mutableStateOf<MediaKind?>(null) }
    var marked by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmDeleteMarked by remember { mutableStateOf(false) }
    val trashGridState = rememberLazyGridState()
    var confirmEmpty by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<FileEntity?>(null) }
    val nowMs = remember { System.currentTimeMillis() }
    val sorted = remember(trash) { trash.sortedBy { it.trashedAtMs } }
    val visible = remember(sorted, kindFilter) {
        if (kindFilter == null) {
            sorted
        } else {
            sorted.filter { mediaKindOf(it.mimeType, it.name) == kindFilter }
        }
    }
    // Actions act only on visible marked files (kind filter applied);
    // marks for files that left Trash drop out naturally.
    val markedFiles = remember(visible, marked) {
        visible.filter { phase3FileKey(it) in marked }
    }

    fun toggleMarked(file: FileEntity) {
        val key = phase3FileKey(file)
        marked = if (key in marked) marked - key else marked + key
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Trash") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Files here are deleted permanently after 30 days. " +
                        "Tap a file to view it full-screen; long-press to " +
                        "select, then Restore brings selected files back.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (sorted.isEmpty()) {
                    Text("Trash is empty.")
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FilterChip(
                            selected = kindFilter == null,
                            onClick = { kindFilter = null },
                            label = { Text("All (${sorted.size})") },
                        )
                        listOf(
                            MediaKind.Photo to "Photos",
                            MediaKind.Video to "Videos",
                            MediaKind.File to "Files",
                        ).forEach { (kind, label) ->
                            val count = sorted.count {
                                mediaKindOf(it.mimeType, it.name) == kind
                            }
                            FilterChip(
                                selected = kindFilter == kind,
                                onClick = { kindFilter = kind },
                                label = { Text("$label ($count)") },
                            )
                        }
                    }
                    if (markedFiles.isEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "Tap to view, long-press to select.",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            SelectionToolbar(
                                title = "",
                                modifier = Modifier.width(64.dp),
                                primary = listOf(
                                    SelectionAction(
                                        label = "Select all",
                                        icon = SelectAllSelectionIcon,
                                        enabled = visible.isNotEmpty(),
                                        onClick = {
                                            marked = visible
                                                .map { phase3FileKey(it) }
                                                .toSet()
                                        },
                                    ),
                                ),
                            )
                        }
                    } else {
                        SelectionToolbar(
                            title = "${markedFiles.size} selected",
                            collapseSignal =
                                trashGridState.isScrollInProgress,
                            primary = listOf(
                                SelectionAction(
                                    label = "Select all",
                                    icon = SelectAllSelectionIcon,
                                    enabled = visible.isNotEmpty(),
                                    onClick = {
                                        marked = visible
                                            .map { phase3FileKey(it) }
                                            .toSet()
                                    },
                                ),
                                SelectionAction(
                                    label = "Restore",
                                    icon = RestoreSelectionIcon,
                                    onClick = {
                                        viewModel.restoreFromTrash(markedFiles)
                                        marked = emptySet()
                                    },
                                ),
                                SelectionAction(
                                    label = "Delete permanently",
                                    icon = Icons.Filled.Delete,
                                    destructive = true,
                                    onClick = { confirmDeleteMarked = true },
                                ),
                                SelectionAction(
                                    label = "Clear selection",
                                    icon = Icons.Filled.Close,
                                    onClick = { marked = emptySet() },
                                ),
                            ),
                        )
                    }
                    if (visible.isEmpty()) {
                        Text("No files of this type in Trash.")
                    } else {
Box(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                            LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            state = trashGridState,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(visible, key = { phase3FileKey(it) }) { file ->
                                GalleryCell(
                                    viewModel = viewModel,
                                    file = file,
                                    marked = phase3FileKey(file) in marked,
                                    onClick = {
                                        if (marked.isEmpty()) {
                                            viewing = file
                                        } else {
                                            toggleMarked(file)
                                        }
                                    },
                                    onLongClick = { toggleMarked(file) },
                                    extraLine = Phase3Logic.trashDaysLabel(
                                        file.trashedAtMs,
                                        nowMs,
                                    ),
                                )
                            }
                        }
    FastScrollThumb(trashGridState) { index ->
                                visible.getOrNull(index)
                                    ?.let { dayLabel(it.epochSeconds) }
                                    ?: ""
                            }
}
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { confirmEmpty = true },
                enabled = sorted.isNotEmpty(),
            ) {
                Text("Empty Trash", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )

    viewing?.let { file ->
        FullScreenFileViewer(
            viewModel = viewModel,
            files = visible.ifEmpty { listOf(file) },
            initialFile = file,
            folderNameOf = { null },
            inTrash = true,
            onClose = { viewing = null },
        )
    }

    if (confirmDeleteMarked && markedFiles.isNotEmpty()) {
        Phase3ConfirmDialog(
            title = "Delete permanently?",
            text = "${markedFiles.size} file(s) will be deleted from " +
                "Telegram forever. This cannot be undone.",
            confirmLabel = "Delete",
            onDismiss = { confirmDeleteMarked = false },
            onConfirm = {
                confirmDeleteMarked = false
                viewModel.deletePermanently(markedFiles)
                marked = emptySet()
            },
        )
    }
    if (confirmEmpty) {
        Phase3ConfirmDialog(
            title = "Empty Trash?",
            text = "All ${sorted.size} file(s) in Trash will be deleted " +
                "from Telegram forever. This cannot be undone.",
            confirmLabel = "Empty Trash",
            onDismiss = { confirmEmpty = false },
            onConfirm = {
                confirmEmpty = false
                marked = emptySet()
                viewModel.emptyTrash()
            },
        )
    }
}

// ---------------------------------------------------------------------
// 4. Accounts + restore
// ---------------------------------------------------------------------

/**
 * Restore controls (1.0.4), shared by Settings → Restore and the
 * Accounts card: destination choice (gallery/phone folders by
 * default, so files are reachable directly from the phone),
 * live progress with counts and bytes, and Pause / Resume /
 * Cancel while the job runs. State lives in the repository, so
 * leaving and returning keeps the controls and the summary.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RestoreSection(
    viewModel: AppViewModel,
    knownFiles: List<FileEntity>,
) {
    val state by viewModel.restoreState.collectAsState()
    var destinationName by rememberSaveable {
        mutableStateOf(
            app.televault.core.RestoreDestination.Gallery.name,
        )
    }
    val destination = runCatching {
        app.televault.core.RestoreDestination.valueOf(destinationName)
    }.getOrDefault(app.televault.core.RestoreDestination.Gallery)
    var confirmDownloadAll by remember { mutableStateOf(false) }
    val running = state?.isRunning == true

    Text(
        "Rebuild this phone's index from your Telegram folders — " +
            "for example on a new phone. Your files stay on " +
            "Telegram either way.",
        style = MaterialTheme.typography.bodySmall,
    )
    Text(
        "Downloaded files go to:",
        style = MaterialTheme.typography.titleSmall,
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FilterChip(
            selected = destination ==
                app.televault.core.RestoreDestination.Gallery,
            onClick = {
                destinationName =
                    app.televault.core.RestoreDestination.Gallery.name
            },
            enabled = !running,
            label = { Text("Gallery + phone folders") },
        )
        FilterChip(
            selected = destination ==
                app.televault.core.RestoreDestination.AppOffline,
            onClick = {
                destinationName =
                    app.televault.core.RestoreDestination.AppOffline.name
            },
            enabled = !running,
            label = { Text("Inside TeleVault only") },
        )
    }
    Text(
        when (destination) {
            app.televault.core.RestoreDestination.Gallery ->
                "Photos → Pictures/TeleVault/<folder>, videos → " +
                    "Movies/TeleVault/<folder>, other files → " +
                    "Download/TeleVault/<folder>. You can open " +
                    "them directly from the gallery or file " +
                    "manager, with their original names."
            app.televault.core.RestoreDestination.AppOffline ->
                "Files stay inside the app (Offline files) and " +
                    "do not appear in the gallery."
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    state?.let { s ->
        if (s.totalFiles > 0) {
            LinearProgressIndicator(
                progress = { s.fraction },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "${s.handledFiles}/${s.totalFiles} file(s) • " +
                    "${s.percent}% • " +
                    "${formatBytes(s.doneBytes)} of " +
                    formatBytes(s.totalBytes) +
                    " • ${s.doneFiles} saved, " +
                    "${s.skippedFiles} already there, " +
                    "${s.failedFiles} failed",
                style = MaterialTheme.typography.bodySmall,
            )
        } else if (s.isRunning) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text(s.message, style = MaterialTheme.typography.bodySmall)
    }
    if (running) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (state?.phase ==
                app.televault.core.RestorePhase.Paused
            ) {
                Button(onClick = { viewModel.resumeRestore() }) {
                    Text("Resume")
                }
            } else {
                OutlinedButton(
                    onClick = { viewModel.pauseRestore() },
                ) { Text("Pause") }
            }
            OutlinedButton(
                onClick = { viewModel.cancelRestore() },
            ) {
                Text(
                    "Cancel",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    } else {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            OutlinedButton(
                onClick = { viewModel.restoreAll(false) },
            ) { Text("Restore index") }
            OutlinedButton(
                onClick = { confirmDownloadAll = true },
            ) { Text("Restore + download all") }
        }
    }
    if (confirmDownloadAll) {
        val totalBytes = knownFiles.sumOf { it.sizeBytes }
        val free = viewModel.freeSpaceBytes()
        val sizeLine = if (knownFiles.isNotEmpty()) {
            "This downloads all ${knownFiles.size} file(s) " +
                "(${formatBytes(totalBytes)}). " +
                "Free space on this phone: ${formatBytes(free)}." +
                if (totalBytes > free) {
                    " That is not enough — free space first, or " +
                        "the restore will stop and tell you."
                } else {
                    ""
                }
        } else {
            "This restores the index, then downloads every file. " +
                "The exact count and size appear as it runs. " +
                "Free space on this phone: ${formatBytes(free)}."
        }
        Phase3ConfirmDialog(
            title = "Download everything?",
            text = sizeLine + " " +
                app.televault.core.RestoreLogic
                    .destinationLabel(destination) +
                ". Files already on this phone are skipped. " +
                "You can Pause or Cancel any time and continue " +
                "later. Wi-Fi is recommended.",
            confirmLabel = "Restore + download",
            onDismiss = { confirmDownloadAll = false },
            onConfirm = {
                confirmDownloadAll = false
                viewModel.restoreAll(true, destination)
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AccountsCard(viewModel: AppViewModel) {
    val accounts by viewModel.accounts.collectAsState()
    val switching by viewModel.repository.switching.collectAsState()
    val authState by viewModel.repository.authState.collectAsState()
    val switchTargetName by viewModel.repository
        .switchTargetName.collectAsState()
    val switchBusy = switching ||
        app.televault.td.AuthWatchdogLogic.isConnecting(authState)
    val filesState by viewModel.files.collectAsState()
    val files = filesState ?: emptyList()

    var apiId by remember { mutableStateOf("") }
    var apiHash by remember { mutableStateOf("") }
    var showAddAccount by remember { mutableStateOf(false) }
    var removeTarget by remember { mutableStateOf<String?>(null) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Accounts", style = MaterialTheme.typography.titleMedium)
            Text(
                "Each account is separate: its own folders, Vault, " +
                    "Auto Backup settings and counts. There is no " +
                    "limit on how many accounts you can add. Removing " +
                    "one account does not touch the others.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (accounts.isEmpty()) {
                Text("No accounts yet.")
            }
            accounts.forEach { account ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme
                            .surfaceVariant,
                        contentColor = MaterialTheme.colorScheme
                            .onSurfaceVariant,
                    ),
                    border = BorderStroke(
                        1.dp, MaterialTheme.colorScheme.outlineVariant,
                    ),
                ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        account.displayName.ifBlank { "Telegram account" },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    val badges = buildList {
                        if (account.isActive) add("Active")
                        if (account.isDuplicate) {
                            add("Duplicate account — remove one copy")
                        }
                        add(
                            if (account.backupEnabled) {
                                "Auto Backup on (${account.backupScheduleLabel})"
                            } else {
                                "Auto Backup off"
                            },
                        )
                        if (!account.hasCredentials) add("No API keys set")
                    }
                    if (badges.isNotEmpty()) {
                        Text(
                            badges.joinToString(" • "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme
                                .onSurfaceVariant,
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (!account.isActive) {
                            OutlinedButton(
                                onClick = { viewModel.switchAccount(account.slotId) },
                                enabled = !switchBusy,
                            ) {
                                Text(
                                    if (switchBusy &&
                                        switchTargetName ==
                                        account.displayName
                                    ) {
                                        "Switching…"
                                    } else {
                                        "Switch"
                                    },
                                )
                            }
                        }
                        TextButton(
                            onClick = { removeTarget = account.slotId },
                            enabled = !switchBusy,
                        ) {
                            Text("Remove", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                }
            }

            HorizontalDivider()
            Text(
                "Add a new Telegram account",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                "Only for adding a different Telegram account. " +
                    "To change the current account's keys, use " +
                    "\"Current account's API keys\" below.",
                style = MaterialTheme.typography.bodySmall,
            )
            if (!showAddAccount) {
                OutlinedButton(
                    onClick = { showAddAccount = true },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Add a new account…") }
            } else {
            Text(
                "Each extra account uses your own api_id/api_hash from " +
                    "my.telegram.org — no credentials are embedded for it. " +
                    "Never share your api_hash with anyone.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = apiId,
                onValueChange = { apiId = it.filter { ch -> ch.isDigit() } },
                label = { Text("api_id (number)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = apiHash,
                onValueChange = { apiHash = it.trim() },
                label = { Text("api_hash (32 characters)") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    viewModel.addAccount(apiId, apiHash)
                    apiId = ""
                    apiHash = ""
                },
                enabled = apiId.isNotBlank() && apiHash.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Add this new account") }
            TextButton(
                onClick = {
                    showAddAccount = false
                    apiId = ""
                    apiHash = ""
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Cancel") }
            }

            HorizontalDivider()
            Text("Restore", style = MaterialTheme.typography.titleSmall)
            RestoreSection(viewModel, files)
        }
    }

    removeTarget?.let { slotId ->
        val account = accounts.firstOrNull { it.slotId == slotId }
        Phase3ConfirmDialog(
            title = "Remove account?",
            text = "\"${account?.displayName?.ifBlank { "This account" } ?: "This account"}\" " +
                "will be removed from this phone only. Its folders and files " +
                "stay untouched on Telegram, and you can add the account again later." +
                if (account?.isActive == true) {
                    " This is the active account, so TeleVault will switch away from it."
                } else {
                    ""
                },
            confirmLabel = "Remove",
            onDismiss = { removeTarget = null },
            onConfirm = {
                removeTarget = null
                viewModel.removeAccount(slotId)
            },
        )
    }

}

// ---------------------------------------------------------------------
// 5. Share files to a Telegram contact
// ---------------------------------------------------------------------

@Composable
private fun ContactPicker(
    viewModel: AppViewModel,
    onPick: (ShareTarget) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<ShareTarget>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(query) {
        if (query.isBlank()) {
            results = emptyList()
            searched = false
            error = null
            return@LaunchedEffect
        }
        delay(350)
        searching = true
        try {
            results = viewModel.searchContacts(query.trim())
            searched = true
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = "Contact search failed. Check your connection and try again."
            results = emptyList()
        } finally {
            searching = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Search contacts") },
            placeholder = { Text("Name or @username") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        when {
            searching -> Text("Searching…", style = MaterialTheme.typography.bodySmall)
            error != null -> Text(error!!, color = MaterialTheme.colorScheme.error)
            query.isBlank() -> Text(
                "Type a name to search your Telegram contacts.",
                style = MaterialTheme.typography.bodySmall,
            )
            searched && results.isEmpty() -> Text("No contacts found.")
            results.isNotEmpty() -> LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(results, key = { it.userId }) { target ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(target) },
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme
                                .surface,
                            contentColor = MaterialTheme.colorScheme
                                .onSurface,
                        ),
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.outlineVariant,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(
                                horizontal = 14.dp, vertical = 10.dp,
                            ),
                        ) {
                            Text(
                                target.displayName.ifBlank {
                                    "Telegram user"
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            if (target.username.isNotBlank()) {
                                Text(
                                    "@${target.username}",
                                    style = MaterialTheme.typography
                                        .bodySmall,
                                    color = MaterialTheme.colorScheme
                                        .onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ShareToTelegramDialog(
    viewModel: AppViewModel,
    files: List<FileEntity>,
    onDismiss: () -> Unit,
) {
    var pendingTarget by remember {
        mutableStateOf<app.televault.td.ShareTarget?>(null)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Share to Telegram") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (files.isEmpty()) {
                    Text("No files selected.")
                } else {
                    Text(
                        "Send ${files.size} file(s) " +
                            "(${formatBytes(files.sumOf { it.sizeBytes })}) " +
                            "to a Telegram contact.",
                    )
                    if (files.any { it.partCount > 1 }) {
                        Text(
                            "Split files are sent as separate part " +
                                "messages. The receiver needs TeleVault " +
                                "to join them back into one file.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    ContactPicker(viewModel) { target ->
                        pendingTarget = target
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
    val target = pendingTarget
    if (target != null) {
        Phase3ConfirmDialog(
            title = "Send to ${target.displayName}?",
            text = "${files.size} file(s) " +
                "(${formatBytes(files.sumOf { it.sizeBytes })}) will " +
                "be sent to ${target.displayName} on Telegram. " +
                "This cannot be unsent from TeleVault.",
            confirmLabel = "Send",
            onDismiss = { pendingTarget = null },
            onConfirm = {
                pendingTarget = null
                viewModel.shareFilesToUser(files, target.userId)
                onDismiss()
            },
        )
    }
}

// ---------------------------------------------------------------------
// 6. Share a folder (invite link + members)
// ---------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FolderShareDialog(
    viewModel: AppViewModel,
    folder: FolderEntity,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var inviteLink by remember(folder.chatId) { mutableStateOf<String?>(null) }
    var linkBusy by remember(folder.chatId) { mutableStateOf(false) }
    var linkError by remember(folder.chatId) { mutableStateOf<String?>(null) }
    var confirmRevoke by remember { mutableStateOf(false) }

    var members by remember(folder.chatId) { mutableStateOf<List<FolderMember>?>(null) }
    var membersError by remember(folder.chatId) { mutableStateOf<String?>(null) }
    var membersRefresh by remember(folder.chatId) { mutableStateOf(0) }
    var removeTarget by remember { mutableStateOf<FolderMember?>(null) }
    var addCanPost by remember { mutableStateOf(false) }
    var pendingMember by remember {
        mutableStateOf<app.televault.td.ShareTarget?>(null)
    }

    LaunchedEffect(folder.chatId, membersRefresh) {
        try {
            members = viewModel.listFolderMembers(folder)
            membersError = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            membersError = "Could not load members. Check your connection and reopen this dialog."
        }
    }

    fun refreshMembersSoon() {
        // Add/remove run in the background; give Telegram a moment
        // before re-reading the member list.
        scope.launch {
            delay(1500)
            membersRefresh++
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Share \"${folder.name}\"") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Anyone you share this folder with can see every file " +
                        "in it — including files you upload later. Only " +
                        "share with people you trust.",
                )
                if (folder.shared) {
                    Text(
                        "This folder is currently shared.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                Text("Invite link", style = MaterialTheme.typography.titleSmall)
                if (inviteLink == null) {
                    OutlinedButton(
                        onClick = {
                            if (linkBusy) return@OutlinedButton
                            linkBusy = true
                            linkError = null
                            scope.launch {
                                val link = try {
                                    viewModel.folderInviteLink(folder)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    null
                                }
                                linkBusy = false
                                if (link.isNullOrBlank()) {
                                    linkError = "Could not create an invite link. " +
                                        "Check your connection and try again."
                                } else {
                                    inviteLink = link
                                }
                            }
                        },
                        enabled = !linkBusy,
                    ) { Text(if (linkBusy) "Working…" else "Create / show invite link") }
                } else {
                    SelectionContainer {
                        Text(inviteLink!!, style = MaterialTheme.typography.bodySmall)
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(inviteLink!!))
                                viewModel.showNotice("Invite link copied.")
                            },
                        ) { Text("Copy link") }
                        TextButton(
                            onClick = { confirmRevoke = true },
                            enabled = !linkBusy,
                        ) {
                            Text("Revoke link", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                if (linkError != null) {
                    Text(linkError!!, color = MaterialTheme.colorScheme.error)
                }

                HorizontalDivider()
                Text("Members", style = MaterialTheme.typography.titleSmall)
                when {
                    membersError != null -> Text(
                        membersError!!,
                        color = MaterialTheme.colorScheme.error,
                    )
                    members == null -> Text(
                        "Loading members…",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    members!!.isEmpty() -> Text(
                        "No members yet — only you can see this folder.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    else -> LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 200.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(members!!, key = { it.userId }) { member ->
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme
                                        .colorScheme.surface,
                                    contentColor = MaterialTheme
                                        .colorScheme.onSurface,
                                ),
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme
                                        .outlineVariant,
                                ),
                            ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        horizontal = 14.dp,
                                        vertical = 8.dp,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        member.displayName.ifBlank { "Telegram user" },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (member.role.isNotBlank()) {
                                        Text(
                                            member.role,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                                // The folder owner cannot be removed.
                                if (!member.role.equals(
                                        "Owner", ignoreCase = true,
                                    )
                                ) {
                                    TextButton(
                                        onClick = { removeTarget = member },
                                    ) {
                                        Text(
                                            "Remove",
                                            color = MaterialTheme
                                                .colorScheme.error,
                                        )
                                    }
                                }
                            }
                            }
                        }
                    }
                }

                HorizontalDivider()
                Text("Add member", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = !addCanPost,
                        onClick = { addCanPost = false },
                        label = { Text("View only") },
                    )
                    FilterChip(
                        selected = addCanPost,
                        onClick = { addCanPost = true },
                        label = { Text("Can upload") },
                    )
                }
                ContactPicker(viewModel) { target ->
                    pendingMember = target
                }
                Spacer(Modifier.height(2.dp))
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )

    val memberTarget = pendingMember
    if (memberTarget != null) {
        Phase3ConfirmDialog(
            title = "Add ${memberTarget.displayName}?",
            text = "${memberTarget.displayName} will be able to see " +
                "every file in \"${folder.name}\", including files " +
                "you upload later" +
                if (addCanPost) ", and upload files too." else ".",
            confirmLabel = "Add member",
            onDismiss = { pendingMember = null },
            onConfirm = {
                pendingMember = null
                viewModel.addFolderMember(
                    folder, memberTarget.userId, addCanPost,
                )
                viewModel.showNotice("Adding ${memberTarget.displayName}…")
                refreshMembersSoon()
            },
        )
    }
    if (confirmRevoke) {
        Phase3ConfirmDialog(
            title = "Revoke invite link?",
            text = "The current link will stop working. People who already " +
                "joined keep their access — remove them from Members if needed.",
            confirmLabel = "Revoke",
            onDismiss = { confirmRevoke = false },
            onConfirm = {
                confirmRevoke = false
                val link = inviteLink
                if (link != null) {
                    linkBusy = true
                    scope.launch {
                        val ok = try {
                            viewModel.revokeFolderInvite(folder, link)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            false
                        }
                        linkBusy = false
                        if (ok) {
                            inviteLink = null
                            viewModel.showNotice("Invite link revoked.")
                        } else {
                            linkError = "Could not revoke the link. " +
                                "Check your connection and try again."
                        }
                    }
                }
            },
        )
    }

    removeTarget?.let { member ->
        Phase3ConfirmDialog(
            title = "Remove member?",
            text = "\"${member.displayName.ifBlank { "This member" }}\" will " +
                "lose access to \"${folder.name}\" and its files.",
            confirmLabel = "Remove",
            onDismiss = { removeTarget = null },
            onConfirm = {
                removeTarget = null
                viewModel.removeFolderMember(folder, member.userId)
                refreshMembersSoon()
            },
        )
    }
}

// ---------------------------------------------------------------------
// 7. Folder cover
// ---------------------------------------------------------------------

@Composable
internal fun FolderCoverDialog(
    viewModel: AppViewModel,
    folder: FolderEntity,
    onDismiss: () -> Unit,
) {
    val filesState by viewModel.files.collectAsState()
    val files = filesState ?: emptyList()
    val photos = remember(files, folder.chatId) {
        files.filter { file ->
            file.chatId == folder.chatId &&
                mediaKindOf(file.mimeType, file.name) == MediaKind.Photo
        }.sortedByDescending { it.epochSeconds }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Cover for \"${folder.name}\"") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Pick a photo from this folder to use as its cover.",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (folder.coverMessageId != 0L) {
                    OutlinedButton(
                        onClick = {
                            viewModel.clearFolderCover(folder)
                            onDismiss()
                        },
                    ) { Text("Remove cover") }
                }
                when {
                    filesState == null -> Text("Loading your files…")
                    photos.isEmpty() -> Text(
                        "No photos in this folder yet. Upload a photo first, " +
                            "then set it as the cover.",
                    )
                    else -> LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp),
                    ) {
                        items(photos, key = { phase3FileKey(it) }) { file ->
                            GalleryCell(
                                viewModel = viewModel,
                                file = file,
                                marked = file.messageId == folder.coverMessageId,
                                onClick = {
                                    viewModel.setFolderCover(folder, file)
                                    onDismiss()
                                },
                                onLongClick = {
                                    viewModel.setFolderCover(folder, file)
                                    onDismiss()
                                },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
