package app.televault.ui

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import app.televault.core.Diagnostics
import app.televault.data.FileEntity
import app.televault.td.TelegramRepository
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streaming video playback over TDLib partial download.
 *
 * The player reads from the file TDLib is downloading into; when it
 * asks for bytes that have not arrived yet, [TdStreamDataSource]
 * waits (buffering) instead of failing, and a seek restarts the
 * partial download at the new offset. Playback therefore starts as
 * soon as the first chunk lands — no full download first. When the
 * download completes, the local copy is recorded so the next open
 * plays instantly.
 *
 * Split files (>1.9 GB, stored as part messages) cannot stream this
 * way; the UI says so and offers download+join instead.
 */
@UnstableApi
private class TdStreamDataSource(
    private val repository: TelegramRepository,
    private val entity: FileEntity,
    private val onCompleted: (String) -> Unit,
) : BaseDataSource(/* isNetwork = */ true) {

    private var uri: Uri? = null
    private var randomAccess: RandomAccessFile? = null
    private var readPosition: Long = 0
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var totalSize: Long = entity.sizeBytes
    private val closed = AtomicBoolean(false)
    @Volatile private var completedNotified = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        closed.set(false)
        readPosition = dataSpec.position
        // Start/move the partial download to where the player wants
        // bytes (initial open = 0, seek = new offset).
        val info = runBlocking {
            runCatching { repository.startStream(entity, dataSpec.position) }
                .getOrElse { throw IOException("Could not start stream: ${it.message}") }
        }
        if (info.totalSize > 0) totalSize = info.totalSize
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            (totalSize - dataSpec.position).coerceAtLeast(0)
        }
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val wanted = minOf(length.toLong(), bytesRemaining).toInt()
        val file = awaitReadableFile()
        val read = synchronized(file) {
            file.seek(readPosition)
            file.read(buffer, offset, wanted)
        }
        if (read == -1) {
            // Prefix said readable but EOF: treat as end only when the
            // download is complete, otherwise keep waiting next call.
            val info = runBlocking { runCatching { repository.pollStream(entity) }.getOrNull() }
            if (info?.completed == true) return C.RESULT_END_OF_INPUT
            throw IOException("Stream read hit end of downloaded data")
        }
        readPosition += read
        bytesRemaining -= read
        bytesTransferred(read)
        return read
    }

    /**
     * Waits until [readPosition] is inside the downloaded prefix (or
     * the download completed), then returns an open file handle.
     * Throws on close, or after ~45 s without download progress so
     * the player shows an error instead of spinning forever.
     */
    private fun awaitReadableFile(): RandomAccessFile {
        var lastPrefix = -1L
        var lastProgressAt = System.currentTimeMillis()
        while (true) {
            if (closed.get()) throw IOException("Stream closed")
            val info = runBlocking {
                runCatching { repository.pollStream(entity) }.getOrNull()
            } ?: throw IOException("Stream state unavailable")
            if (info.totalSize > 0) totalSize = info.totalSize
            if (info.completed && !completedNotified) {
                completedNotified = true
                info.path?.let(onCompleted)
            }
            val prefixEnd = info.downloadOffset + info.downloadedPrefixSize
            if (prefixEnd != lastPrefix) {
                lastPrefix = prefixEnd
                lastProgressAt = System.currentTimeMillis()
            }
            if (info.canRead(readPosition) && info.path != null) {
                val existing = randomAccess
                if (existing != null) return existing
                val opened = RandomAccessFile(File(info.path), "r")
                randomAccess = opened
                return opened
            }
            if (info.completed) {
                // Whole file present but position beyond it: EOF.
                throw IOException("Position beyond end of file")
            }
            if (!info.active) {
                // Download stopped (cancelled elsewhere / error):
                // restart it at the read position once per wait.
                runBlocking {
                    runCatching { repository.startStream(entity, readPosition) }
                }
            }
            if (System.currentTimeMillis() - lastProgressAt > NO_PROGRESS_TIMEOUT_MS) {
                throw IOException(
                    "Streaming stalled — check connection, or use Download instead.",
                )
            }
            Thread.sleep(POLL_MS)
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        closed.set(true)
        uri = null
        runCatching { randomAccess?.close() }
        randomAccess = null
        transferEnded()
    }

    companion object {
        private const val POLL_MS = 150L
        private const val NO_PROGRESS_TIMEOUT_MS = 45_000L
    }
}

@OptIn(UnstableApi::class)
@Composable
fun StreamingVideoPlayer(
    viewModel: AppViewModel,
    file: FileEntity,
    localPath: String?,
    onDownloaded: (String) -> Unit,
) {
    val context = LocalContext.current
    var buffering by remember(file.chatId, file.messageId) { mutableStateOf(true) }
    var error by remember(file.chatId, file.messageId) { mutableStateOf<String?>(null) }

    val player = remember(file.chatId, file.messageId, localPath) {
        ExoPlayer.Builder(context).build().apply {
            val mediaItem = MediaItem.fromUri(
                localPath?.let { Uri.fromFile(File(it)) }
                    ?: Uri.parse("televault://stream/${file.chatId}/${file.messageId}"),
            )
            if (localPath != null) {
                setMediaItem(mediaItem)
            } else {
                val factory = ProgressiveMediaSource.Factory {
                    TdStreamDataSource(viewModel.repository, file) { path ->
                        viewModel.repository.let { repo ->
                            kotlinx.coroutines.CoroutineScope(
                                kotlinx.coroutines.Dispatchers.IO,
                            ).launch {
                                repo.onStreamCompleted(file, path)
                            }
                        }
                        onDownloaded(path)
                    }
                }
                setMediaSource(factory.createMediaSource(mediaItem))
            }
            playWhenReady = true
            prepare()
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                buffering = playbackState == Player.STATE_BUFFERING
            }

            override fun onPlayerError(playerError: PlaybackException) {
                buffering = false
                error = "Streaming failed (${playerError.errorCodeName}). " +
                    "Tap Download to fetch the whole file, then play."
                Diagnostics.log("stream", "player error: ${playerError.message}")
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
            if (localPath == null) {
                // Stop the partial download; already-downloaded bytes
                // stay cached by TDLib for the next attempt.
                viewModel.repository.cancelStream(file)
            }
        }
    }

    Column {
        Box(modifier = Modifier.fillMaxWidth()) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        useController = true
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(240.dp),
            )
            if (buffering && error == null) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }
        }
        if (error != null) {
            Text(error!!, color = MaterialTheme.colorScheme.error)
        } else if (localPath == null) {
            Text(
                "Streaming from Telegram — playback starts while the " +
                    "rest downloads in the background.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
