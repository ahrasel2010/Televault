package app.televault.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.televault.backup.BackupPermissions
import app.televault.backup.MediaAccess
import app.televault.data.FaceEntity
import app.televault.data.PersonEntity
import app.televault.face.FaceScanPrefs
import app.televault.face.FaceScanProgress
import app.televault.face.FaceScanScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/**
 * Phase 5 People: photos/videos grouped by face, on this phone.
 * Cover, name, Merge, remove-wrong-photo and hide are the correction
 * tools for clustering mistakes. All colours come from the theme, so
 * every theme choice (Simple Classy / Dark Premium / Lavender /
 * Pure Black / System) renders this screen correctly.
 */
@Composable
internal fun PeopleScreen(viewModel: AppViewModel, onBack: () -> Unit) {
    val peopleState by viewModel.people.collectAsState()
    val facesState by viewModel.faces.collectAsState()
    val scannedCount by viewModel.scannedMediaCount.collectAsState()
    val scanState by FaceScanProgress.state.collectAsState()
    val context = LocalContext.current

    var selectedPersonId by remember { mutableStateOf<String?>(null) }
    var showHidden by remember { mutableStateOf(false) }
    var permissionTick by remember { mutableStateOf(0) }
    val mediaAccess = remember(permissionTick) {
        BackupPermissions.mediaAccess(context)
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { permissionTick++ }

    val people = peopleState ?: emptyList()
    val faces = facesState ?: emptyList()
    val loading = peopleState == null || facesState == null
    val visiblePeople = people.filter { !it.hidden && it.faceCount > 0 }
    val hiddenPeople = people.filter { it.hidden && it.faceCount > 0 }
    val selectedPerson = people.firstOrNull { it.personId == selectedPersonId }

    // Hoisted BEFORE the person-detail early return: opening a
    // person and coming Back must land at the same place in the
    // People grid, not reset to the top.
    val peopleGridState = rememberLazyGridState()
    // Collapsing info header (0.5.9), same behaviour as Cloud:
    // scrolling the people grid folds the big card to one slim row.
    val peopleHeaderState = rememberCollapsingHeaderState {
        Triple(
            peopleGridState.firstVisibleItemIndex,
            peopleGridState.firstVisibleItemScrollOffset,
            peopleGridState.isScrollInProgress,
        )
    }

    BackHandler(enabled = selectedPerson != null) { selectedPersonId = null }

    if (selectedPerson != null) {
        PersonDetail(
            viewModel = viewModel,
            person = selectedPerson,
            faces = faces.filter { it.personId == selectedPerson.personId },
            allPeople = people.filter { it.faceCount > 0 },
            onBack = { selectedPersonId = null },
            onMerged = { selectedPersonId = null },
        )
        return
    }

    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("← Back") }
        }

        val scanSummary = when {
            mediaAccess == MediaAccess.None ->
                "Photo permission needed"
            scanState.running && scanState.totalToDo > 0 ->
                "Scanning ${scanState.finishedThisRun} of " +
                    "${scanState.totalToDo} · " +
                    "${scanState.facesFoundThisRun} faces grouped"
            scanState.running ->
                scanState.message.ifBlank { "Scanning…" }
            else -> scanState.message.ifBlank {
                FaceScanPrefs.lastSummary(context)
            }.ifBlank {
                if (scannedCount == 0) {
                    "Not scanned yet"
                } else {
                    "$scannedCount photo(s)/video(s) scanned"
                }
            }
        }
        CollapsingHeaderCard(
            state = peopleHeaderState,
            title = "People",
            slimSubtitle = scanSummary,
            expandLabel = "Show People scan options",
            collapseLabel = "Hide People scan options",
            slimActions = {
                if (mediaAccess != MediaAccess.None &&
                    !scanState.running
                ) {
                    HeaderIconButton(
                        label = if (scannedCount == 0) {
                            "Scan my photos"
                        } else {
                            "Scan new photos"
                        },
                        icon = Icons.Filled.Refresh,
                        onClick = { FaceScanScheduler.scanNow(context) },
                    )
                }
            },
        ) {
                Text(
                    "Photos grouped by face, on this phone",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "Face detection and grouping run on this phone; " +
                        "your photos are not uploaded for People. " +
                        "Honest note: Google's ML Kit, which finds the " +
                        "faces, sends its own usage metrics to Google " +
                        "(not your photos). Private Vault photos are " +
                        "never scanned.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when {
                    mediaAccess == MediaAccess.None -> {
                        Text(
                            "People needs permission to read your photos " +
                                "and videos. Without it nothing is scanned.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Button(
                            onClick = {
                                permissionLauncher.launch(
                                    BackupPermissions.mediaPermissionsToRequest(),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Grant photo permission") }
                    }
                    scanState.running -> {
                        if (scanState.totalToDo > 0) {
                            LinearProgressIndicator(
                                progress = { scanState.fraction },
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            )
                            Text(
                                "${scanState.finishedThisRun} of " +
                                    "${scanState.totalToDo} scanned · " +
                                    "${scanState.facesFoundThisRun} faces grouped",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            )
                            Text(
                                scanState.message.ifBlank { "Preparing…" },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (scanState.paused) {
                                Button(
                                    onClick = { FaceScanScheduler.resume() },
                                    modifier = Modifier.weight(1f),
                                ) { Text("Resume") }
                            } else {
                                OutlinedButton(
                                    onClick = { FaceScanScheduler.pause() },
                                    modifier = Modifier.weight(1f),
                                ) { Text("Pause") }
                            }
                            OutlinedButton(
                                onClick = { FaceScanScheduler.cancel(context) },
                                modifier = Modifier.weight(1f),
                            ) { Text("Stop") }
                        }
                        Text(
                            "You can leave this screen; the scan continues " +
                                "in the background and resumes if interrupted.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    else -> {
                        val summary = scanState.message.ifBlank {
                            FaceScanPrefs.lastSummary(context)
                        }
                        if (summary.isNotBlank()) {
                            Text(
                                summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (scanState.blocked) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        if (mediaAccess == MediaAccess.Partial) {
                            Text(
                                "Only selected photos are allowed, so " +
                                    "People covers just those. Grant full " +
                                    "photo access to group everything.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Button(
                            onClick = { FaceScanScheduler.scanNow(context) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (scannedCount == 0) {
                                    "Scan my photos"
                                } else {
                                    "Scan new photos"
                                },
                            )
                        }
                        Text(
                            "The first scan runs while the phone is " +
                                "charging on Wi-Fi, so it may wait for " +
                                "those. After that, new Auto Backup " +
                                "photos are grouped automatically.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
        }
        // Scan progress stays visible even while the header is slim.
        if (peopleHeaderState.collapsed && scanState.running) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (scanState.totalToDo > 0) {
                    LinearProgressIndicator(
                        progress = { scanState.fraction },
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        scanSummary,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(
                        onClick = {
                            if (scanState.paused) {
                                FaceScanScheduler.resume()
                            } else {
                                FaceScanScheduler.pause()
                            }
                        },
                    ) {
                        Text(if (scanState.paused) "Resume" else "Pause")
                    }
                    TextButton(
                        onClick = { FaceScanScheduler.cancel(context) },
                    ) { Text("Stop") }
                }
            }
        }

        when {
            loading -> Text(
                "Loading people…",
                style = MaterialTheme.typography.bodyMedium,
            )
            visiblePeople.isEmpty() && hiddenPeople.isEmpty() -> Text(
                when {
                    scannedCount == 0 ->
                        "No people yet. Tap \"Scan my photos\" and " +
                            "TeleVault will group your photos by face."
                    else ->
                        "Scanned $scannedCount photo(s)/video(s) and " +
                            "found no clear faces to group yet. New " +
                            "photos will be checked automatically."
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            visiblePeople.isEmpty() -> Text(
                "All people groups are hidden. Show them below to unhide.",
                style = MaterialTheme.typography.bodyMedium,
            )
            else -> Unit
        }

        if (visiblePeople.isNotEmpty() || hiddenPeople.isNotEmpty()) {
Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                state = peopleGridState,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(visiblePeople, key = { it.personId }) { person ->
                    PersonCell(
                        person = person,
                        coverFace = faces.firstOrNull {
                            it.faceId == person.coverFaceId
                        } ?: faces.firstOrNull { it.personId == person.personId },
                        label = personDisplayName(person, visiblePeople),
                        onClick = { selectedPersonId = person.personId },
                    )
                }
                if (hiddenPeople.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        TextButton(onClick = { showHidden = !showHidden }) {
                            Text(
                                if (showHidden) {
                                    "Hide hidden groups"
                                } else {
                                    "Show ${hiddenPeople.size} hidden group(s)"
                                },
                            )
                        }
                    }
                    if (showHidden) {
                        items(hiddenPeople, key = { it.personId }) { person ->
                            PersonCell(
                                person = person,
                                coverFace = faces.firstOrNull {
                                    it.faceId == person.coverFaceId
                                } ?: faces.firstOrNull {
                                    it.personId == person.personId
                                },
                                label = personDisplayName(person, people) +
                                    " (hidden)",
                                onClick = { selectedPersonId = person.personId },
                            )
                        }
                    }
                }
            }
    FastScrollThumb(peopleGridState) { index ->
                    visiblePeople.getOrNull(index)
                        ?.let { personDisplayName(it, visiblePeople) }
                        ?: ""
                }
}
        }
    }
}

private fun personDisplayName(person: PersonEntity, all: List<PersonEntity>): String {
    if (person.name.isNotBlank()) return person.name
    val unnamed = all.filter { it.name.isBlank() }
        .sortedBy { it.createdAtMs }
    val index = unnamed.indexOfFirst { it.personId == person.personId }
    return if (index >= 0) "Person ${index + 1}" else "Person"
}

@Composable
private fun PersonCell(
    person: PersonEntity,
    coverFace: FaceEntity?,
    label: String,
    onClick: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = BorderStroke(
            1.dp, MaterialTheme.colorScheme.outlineVariant,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() },
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 14.dp),
        ) {
            Box(
                Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                val cover = rememberFaceCover(coverFace)
                if (cover != null) {
                    Image(
                        bitmap = cover.asImageBitmap(),
                        contentDescription = label,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        Icons.Filled.Person,
                        contentDescription = label,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(36.dp),
                    )
                }
            }
            Text(
                label,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            Text(
                "${person.faceCount} photo(s)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PersonDetail(
    viewModel: AppViewModel,
    person: PersonEntity,
    faces: List<FaceEntity>,
    allPeople: List<PersonEntity>,
    onBack: () -> Unit,
    onMerged: () -> Unit,
) {
    var showRename by remember { mutableStateOf(false) }
    var showMerge by remember { mutableStateOf(false) }
    var removeTarget by remember { mutableStateOf<FaceEntity?>(null) }
    var viewing by remember { mutableStateOf<FaceEntity?>(null) }
    // One tile per photo/video, even if the person appears twice in it.
    val mediaFaces = remember(faces) {
        faces.sortedByDescending { it.dateTakenMs }
            .distinctBy { it.mediaKey }
    }
    val label = personDisplayName(person, allPeople)
    val detailGridState = rememberLazyGridState()

    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("← People") }
            Column(Modifier.weight(1f)) {
                Text(
                    label,
                    style = MaterialTheme.typography.headlineSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${mediaFaces.size} photo(s)/video(s)" +
                        if (person.hidden) " · hidden" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { showRename = true },
                modifier = Modifier.weight(1f),
            ) { Text(if (person.name.isBlank()) "Add name" else "Rename") }
            OutlinedButton(
                onClick = { showMerge = true },
                enabled = allPeople.size > 1,
                modifier = Modifier.weight(1f),
            ) { Text("Merge") }
            OutlinedButton(
                onClick = {
                    viewModel.setPersonHidden(person.personId, !person.hidden)
                },
                modifier = Modifier.weight(1f),
            ) { Text(if (person.hidden) "Unhide" else "Hide") }
        }
        Text(
            "Long-press a photo to remove it from this group if it is " +
                "not $label. The photo itself is not deleted.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (mediaFaces.isEmpty()) {
            Text(
                "No photos in this group anymore.",
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                state = detailGridState,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(mediaFaces, key = { it.faceId }) { face ->
                    Box(
                        Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .combinedClickable(
                                onClick = { viewing = face },
                                onLongClick = { removeTarget = face },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        val thumb = rememberMediaThumb(face)
                        if (thumb != null) {
                            Image(
                                bitmap = thumb.asImageBitmap(),
                                contentDescription = face.displayName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Text(
                                face.displayName.ifBlank { "Photo" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(6.dp),
                            )
                        }
                        if (face.kind == "Video") {
                            Text(
                                "▶",
                                color = MaterialTheme.colorScheme.onSurface,
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(6.dp),
                            )
                        }
                    }
                }
            }
    FastScrollThumb(detailGridState) { index ->
                    mediaFaces.getOrNull(index)?.let {
                        dayLabel(it.dateTakenMs / 1000)
                    } ?: ""
                }
}
        }
    }

    if (showRename) {
        var draft by remember(person.personId) { mutableStateOf(person.name) }
        AlertDialog(
            onDismissRequest = { showRename = false },
            title = { Text("Name this person") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        label = { Text("Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "After naming, searching this name in Search " +
                            "finds their backed-up photos.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.renamePerson(person.personId, draft)
                    showRename = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showRename = false }) { Text("Cancel") }
            },
        )
    }

    if (showMerge) {
        val others = allPeople.filter { it.personId != person.personId }
        AlertDialog(
            onDismissRequest = { showMerge = false },
            title = { Text("Merge $label into…") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "Pick the group that is the same person. All " +
                            "photos move there; this group disappears.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    others.forEach { other ->
                        OutlinedButton(
                            onClick = {
                                viewModel.mergePeople(
                                    person.personId, other.personId,
                                )
                                showMerge = false
                                onMerged()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                personDisplayName(other, allPeople) +
                                    " · ${other.faceCount} photo(s)",
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showMerge = false }) { Text("Cancel") }
            },
        )
    }

    removeTarget?.let { face ->
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = { Text("Remove from $label?") },
            text = {
                Text(
                    "\"${face.displayName}\" will leave this group and " +
                        "will not be added back by later scans. The " +
                        "photo itself stays on your phone and in " +
                        "TeleVault.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.removeFaceFromPerson(face)
                    removeTarget = null
                }) { Text("Remove") }
            },
            dismissButton = {
                TextButton(onClick = { removeTarget = null }) { Text("Cancel") }
            },
        )
    }

    viewing?.let { face ->
        // Full-screen viewer over this group: swipe through the
        // same photos, zoom, "Not $label" in the menu.
        FullScreenPager(
            count = mediaFaces.size,
            initialPage = mediaFaces.indexOfFirst {
                it.faceId == face.faceId
            }.coerceAtLeast(0),
            title = { mediaFaces[it].displayName.ifBlank { label } },
            subtitle = { label },
            menuItems = { index ->
                listOf(
                    "Not $label" to {
                        viewing = null
                        removeTarget = mediaFaces[index]
                    },
                )
            },
            onClose = { viewing = null },
        ) { pageIndex, isCurrent, onTap, onZoomedChange, goToPage ->
            val pageFace = mediaFaces[pageIndex]
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (pageFace.kind == "Video" && isCurrent) {
                    LocalVideoPlayer(
                        android.net.Uri.parse(pageFace.uri),
                    )
                } else {
                    val big = rememberMediaThumb(pageFace, maxPx = 2048)
                    if (big != null) {
                        ZoomableImage(
                            big, pageFace.displayName, onTap, onZoomedChange,
                        )
                    } else {
                        Text(
                            "Could not open this photo. It may have " +
                                "been moved or deleted from the phone.",
                            color = androidx.compose.ui.graphics.Color.White,
                            modifier = Modifier.padding(24.dp),
                        )
                    }
                    if (pageFace.kind == "Video") {
                        Text(
                            "▶",
                            color = androidx.compose.ui.graphics.Color.White,
                            style = MaterialTheme.typography.headlineMedium,
                        )
                    }
                }
            }
        }
    }
}

// ---- Local thumbnail loading (MediaStore uri, upright, cached) ----

private val peopleThumbCache = LruCache<String, Bitmap>(96)

@Composable
private fun rememberFaceCover(face: FaceEntity?): Bitmap? {
    val context = LocalContext.current
    val key = face?.let { "cover:${it.faceId}" }
    val bitmap by produceState<Bitmap?>(initialValue = null, key) {
        if (face == null || key == null) {
            value = null
            return@produceState
        }
        peopleThumbCache.get(key)?.let {
            value = it
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            loadFaceCover(context, face)?.also { peopleThumbCache.put(key, it) }
        }
    }
    return bitmap
}

@Composable
private fun rememberMediaThumb(face: FaceEntity, maxPx: Int = 384): Bitmap? {
    val context = LocalContext.current
    val key = "thumb:$maxPx:${face.mediaKey}"
    val bitmap by produceState<Bitmap?>(initialValue = null, key) {
        peopleThumbCache.get(key)?.let {
            value = it
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            loadMediaThumb(context, face, maxPx)
                ?.also { peopleThumbCache.put(key, it) }
        }
    }
    return bitmap
}

private fun loadFaceCover(
    context: android.content.Context,
    face: FaceEntity,
): Bitmap? {
    val full = loadMediaThumb(context, face, maxPx = 768) ?: return null
    // Crop around the face bbox (with margin), square.
    val cx = (face.bboxLeft + face.bboxRight) / 2f
    val cy = (face.bboxTop + face.bboxBottom) / 2f
    val faceW = max(0.05f, face.bboxRight - face.bboxLeft)
    val faceH = max(0.05f, face.bboxBottom - face.bboxTop)
    val sideFraction = min(1f, max(faceW, faceH) * 1.9f)
    val sidePx = (sideFraction * min(full.width, full.height)).toInt()
        .coerceIn(16, min(full.width, full.height))
    val left = (cx * full.width - sidePx / 2).toInt()
        .coerceIn(0, max(0, full.width - sidePx))
    val top = (cy * full.height - sidePx / 2).toInt()
        .coerceIn(0, max(0, full.height - sidePx))
    return runCatching {
        Bitmap.createBitmap(full, left, top, sidePx, sidePx)
    }.getOrNull()
}

private fun loadMediaThumb(
    context: android.content.Context,
    face: FaceEntity,
    maxPx: Int,
): Bitmap? {
    val uri = runCatching { Uri.parse(face.uri) }.getOrNull() ?: return null
    if (face.kind == "Video") {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION,
            )?.toLongOrNull() ?: 0L
            val frame = retriever.getFrameAtTime(
                durationMs * 500L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            ) ?: return null
            scaleDownBitmap(frame, maxPx)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    runCatching {
        resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
    }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) {
        sample *= 2
    }
    val decoded = runCatching {
        resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(
                it, null,
                BitmapFactory.Options().apply { inSampleSize = sample },
            )
        }
    }.getOrNull() ?: return null
    val rotation = runCatching {
        resolver.openInputStream(uri)?.use { stream ->
            when (
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            ) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } ?: 0
    }.getOrDefault(0)
    val scaled = scaleDownBitmap(decoded, maxPx)
    if (rotation == 0) return scaled
    val rotated = Bitmap.createBitmap(
        scaled, 0, 0, scaled.width, scaled.height,
        Matrix().apply { postRotate(rotation.toFloat()) }, true,
    )
    return rotated
}

private fun scaleDownBitmap(bitmap: Bitmap, maxPx: Int): Bitmap {
    val longSide = max(bitmap.width, bitmap.height)
    if (longSide <= maxPx) return bitmap
    val scale = maxPx.toFloat() / longSide
    return Bitmap.createScaledBitmap(
        bitmap,
        max(1, (bitmap.width * scale).toInt()),
        max(1, (bitmap.height * scale).toInt()),
        true,
    )
}
