package app.televault.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.televault.backup.ScannedMedia
import app.televault.core.MediaKind
import app.televault.core.formatBytes
import app.televault.core.uploadFolderNameFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Gallery-style upload picker: the phone's own photos and videos as a
 * thumbnail grid (Photos/Videos always separate), tap to mark, then
 * Upload. This is what "Upload" should feel like — the system file
 * picker remains available for documents and other files.
 */
@Composable
fun MediaPickerDialog(
    viewModel: AppViewModel,
    destinationFolderName: String,
    onDismiss: () -> Unit,
    onUpload: (List<Uri>) -> Unit = {},
    /** Marked items ride along so switching to Files loses nothing. */
    onChooseFiles: (List<ScannedMedia>) -> Unit,
    /**
     * Cloud Upload routing: no destination is chosen up front;
     * each item goes to the TeleVault folder named after its phone
     * folder ("Download (Photos)"). [onUploadMedia] then receives
     * the full items (bucket included) instead of bare uris.
     */
    sourceRouting: Boolean = false,
    onUploadMedia: ((List<ScannedMedia>) -> Unit)? = null,
) {
    val media by viewModel.phoneMedia.collectAsState()
    var kind by remember { mutableStateOf(MediaKind.Photo) }
    var marked by remember { mutableStateOf<Set<String>>(emptySet()) }

    LaunchedEffect(Unit) { viewModel.loadPhoneMedia() }

    val all = media
    val visible = remember(all, kind) {
        all?.filter { it.kind == kind }?.distinctBy { it.mediaKey } ?: emptyList()
    }
    val markedItems = remember(all, marked) {
        all?.filter { it.mediaKey in marked } ?: emptyList()
    }
    // Real destination names, including Auto Backup's disambiguated
    // folders ("Camera (Photos) (2)"), so the preview is exact.
    val folderNameByKey by produceState<Map<String, String>>(
        initialValue = emptyMap(),
        sourceRouting,
    ) {
        if (sourceRouting) value = viewModel.backupFolderNameByKey()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (sourceRouting) {
                    "Upload"
                } else {
                    "Upload to \"$destinationFolderName\""
                },
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (sourceRouting) {
                    Text(
                        "Each photo/video goes to a TeleVault folder " +
                            "named after its phone folder — for " +
                            "example Download (Photos). Pick from " +
                            "several folders and each goes to its own. " +
                            "Use Files for documents and other files.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = kind == MediaKind.Photo,
                        onClick = { kind = MediaKind.Photo },
                        label = { Text("Photos") },
                    )
                    FilterChip(
                        selected = kind == MediaKind.Video,
                        onClick = { kind = MediaKind.Video },
                        label = { Text("Videos") },
                    )
                    // Files live in the in-app file browser; the
                    // chip switches straight to it (multi-select,
                    // cancel returns to the screen behind).
                    FilterChip(
                        selected = false,
                        onClick = { onChooseFiles(markedItems) },
                        label = { Text("Files") },
                    )
                }
                when {
                    all == null -> Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            Text("Loading your photos and videos…")
                        }
                    }
                    visible.isEmpty() -> Text(
                        if (kind == MediaKind.Photo) {
                            "No photos found on this phone (or photo " +
                                "permission is off). You can still choose " +
                                "files below."
                        } else {
                            "No videos found on this phone (or video " +
                                "permission is off). You can still choose " +
                                "files below."
                        },
                    )
                    else -> LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(380.dp),
                    ) {
                        items(visible, key = { it.mediaKey }) { item ->
                            PickerCell(
                                item = item,
                                marked = item.mediaKey in marked,
                                onClick = {
                                    marked = if (item.mediaKey in marked) {
                                        marked - item.mediaKey
                                    } else {
                                        marked + item.mediaKey
                                    }
                                },
                            )
                        }
                    }
                }
                Text(
                    when {
                        markedItems.isEmpty() ->
                            "Tap photos/videos to select them."
                        sourceRouting -> {
                            val byFolder = markedItems.groupBy {
                                folderNameByKey[it.folderKey]
                                    ?.takeIf { name -> name.isNotBlank() }
                                    ?: uploadFolderNameFor(
                                        it.bucketName, it.kind,
                                    )
                            }
                            "${markedItems.size} selected • " +
                                formatBytes(
                                    markedItems.sumOf { it.sizeBytes },
                                ) + " → " +
                                byFolder.entries.joinToString(", ") {
                                    "${it.key} (${it.value.size})"
                                }
                        }
                        else ->
                            "${markedItems.size} selected • " +
                                formatBytes(
                                    markedItems.sumOf { it.sizeBytes },
                                )
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(
                    onClick = { onChooseFiles(markedItems) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Choose files / documents instead") }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (onUploadMedia != null) {
                        onUploadMedia(markedItems)
                    } else {
                        onUpload(markedItems.map { it.uri })
                    }
                },
                enabled = markedItems.isNotEmpty(),
            ) { Text("Upload selected") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun PickerCell(item: ScannedMedia, marked: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, item.mediaKey) {
        value = withContext(Dispatchers.IO) {
            runCatching { loadPickerThumbnail(context, item.uri) }.getOrNull()
        }
    }
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(
                width = if (marked) 3.dp else 1.dp,
                color = if (marked) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                },
                shape = RoundedCornerShape(16.dp),
            )
            .clickable(onClick = onClick),
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = item.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                if (item.kind == MediaKind.Video) "Video" else "Photo",
                modifier = Modifier.align(Alignment.Center),
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (item.kind == MediaKind.Video) {
            Text(
                "▶",
                color = Color.White,
                fontSize = 11.sp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
        if (marked) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(4.dp)
                    .size(22.dp)
                    .background(
                        MaterialTheme.colorScheme.primary,
                        RoundedCornerShape(11.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text("✓", color = MaterialTheme.colorScheme.onPrimary, fontSize = 13.sp)
            }
        }
        Text(
            item.displayName,
            color = Color.White,
            fontSize = 9.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 4.dp, vertical = 2.dp),
        )
    }
}

/** Small thumbnail via MediaStore; sampled decode as fallback. IO only. */
private fun loadPickerThumbnail(
    context: android.content.Context,
    uri: Uri,
): Bitmap? {
    if (Build.VERSION.SDK_INT >= 29) {
        runCatching {
            context.contentResolver.loadThumbnail(uri, Size(256, 256), null)
        }.getOrNull()?.let { return it }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, bounds)
    }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 256) sample *= 2
    return try {
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(
                it, null,
                BitmapFactory.Options().apply { inSampleSize = sample },
            )
        }
    } catch (e: OutOfMemoryError) {
        null
    } catch (e: Exception) {
        null
    }
}
