package app.televault.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.random.Random

/** One playable audio track: a local path or a content:// uri. */
data class AudioTrack(val title: String, val uri: String)

enum class AudioRepeat { Off, All, One }

data class AudioState(
    val tracks: List<AudioTrack> = emptyList(),
    val index: Int = -1,
    val playing: Boolean = false,
    val repeat: AudioRepeat = AudioRepeat.Off,
    val shuffle: Boolean = false,
    val speed: Float = 1f,
    val muted: Boolean = false,
) {
    val current: AudioTrack? get() = tracks.getOrNull(index)
}

/**
 * In-app audio playback (0.5.9): a foreground service owns the
 * ExoPlayer so music keeps playing with the screen off / app in
 * the background, with play/pause/next/previous in the
 * notification. The viewer UI and the notification drive the
 * same [AudioPlayback] state, so they never disagree.
 */
object AudioPlayback {
    private val _state = MutableStateFlow(AudioState())
    val state: StateFlow<AudioState> = _state

    internal var player: ExoPlayer? = null
    private var appContext: Context? = null

    fun play(
        context: Context,
        tracks: List<AudioTrack>,
        index: Int,
    ) {
        if (tracks.isEmpty()) return
        appContext = context.applicationContext
        val safeIndex = index.coerceIn(0, tracks.size - 1)
        _state.value = _state.value.copy(tracks = tracks, index = safeIndex)
        val intent = Intent(context, AudioPlaybackService::class.java)
            .setAction(AudioPlaybackService.ACTION_PLAY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
        // Service may already be running: tell it to load the track.
        player?.let { loadCurrent(it) }
    }

    internal fun loadCurrent(player: ExoPlayer) {
        val track = _state.value.current ?: return
        player.setMediaItem(MediaItem.fromUri(Uri.parse(track.uri)))
        player.setPlaybackSpeed(_state.value.speed)
        player.volume = if (_state.value.muted) 0f else 1f
        player.playWhenReady = true
        player.prepare()
    }

    fun togglePlayPause() {
        val p = player ?: return
        if (p.isPlaying) p.pause() else p.play()
    }

    fun seekTo(positionMs: Long) {
        player?.seekTo(positionMs.coerceAtLeast(0))
    }

    fun next(manual: Boolean = true) {
        val s = _state.value
        if (s.tracks.isEmpty()) return
        val nextIndex = when {
            s.shuffle && s.tracks.size > 1 -> {
                var candidate = Random.nextInt(s.tracks.size)
                if (candidate == s.index) {
                    candidate = (candidate + 1) % s.tracks.size
                }
                candidate
            }
            s.index + 1 < s.tracks.size -> s.index + 1
            manual || s.repeat == AudioRepeat.All -> 0
            else -> return
        }
        _state.value = s.copy(index = nextIndex)
        player?.let { loadCurrent(it) }
    }

    fun previous() {
        val s = _state.value
        if (s.tracks.isEmpty()) return
        // Like every music player: restart the track first if it
        // has played a few seconds, otherwise go to the previous.
        val p = player
        if (p != null && p.currentPosition > 3_000) {
            p.seekTo(0)
            return
        }
        val prevIndex = if (s.index - 1 >= 0) {
            s.index - 1
        } else {
            s.tracks.size - 1
        }
        _state.value = s.copy(index = prevIndex)
        player?.let { loadCurrent(it) }
    }

    fun cycleRepeat() {
        val s = _state.value
        _state.value = s.copy(
            repeat = when (s.repeat) {
                AudioRepeat.Off -> AudioRepeat.All
                AudioRepeat.All -> AudioRepeat.One
                AudioRepeat.One -> AudioRepeat.Off
            },
        )
    }

    fun toggleShuffle() {
        _state.value = _state.value.copy(shuffle = !_state.value.shuffle)
    }

    fun cycleSpeed() {
        val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
        val current = _state.value.speed
        val next = speeds.firstOrNull { it > current + 0.01f } ?: speeds.first()
        _state.value = _state.value.copy(speed = next)
        player?.setPlaybackSpeed(next)
    }

    fun toggleMute() {
        val muted = !_state.value.muted
        _state.value = _state.value.copy(muted = muted)
        player?.volume = if (muted) 0f else 1f
    }

    internal fun setPlaying(playing: Boolean) {
        _state.value = _state.value.copy(playing = playing)
    }

    internal fun onTrackEnded() {
        val s = _state.value
        when {
            s.repeat == AudioRepeat.One -> player?.let {
                it.seekTo(0)
                it.play()
            }
            s.repeat == AudioRepeat.Off &&
                s.index >= s.tracks.size - 1 && !s.shuffle -> {
                // Last track done: stop the service instead of
                // leaving a zombie notification.
                appContext?.let { stop(it) }
            }
            else -> next(manual = false)
        }
    }

    internal fun onPlayerError() {
        setPlaying(false)
        appContext?.let { stop(it) }
    }

    fun stop(context: Context) {
        player?.stop()
        _state.value = AudioState()
        context.stopService(
            Intent(context, AudioPlaybackService::class.java),
        )
    }
}

class AudioPlaybackService : Service() {
    private var player: ExoPlayer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val created = ExoPlayer.Builder(this).build()
        player = created
        AudioPlayback.player = created
        created.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                AudioPlayback.setPlaying(isPlaying)
                updateNotification()
            }

            override fun onPlayerError(
                error: androidx.media3.common.PlaybackException,
            ) {
                AudioPlayback.onPlayerError()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    AudioPlayback.onTrackEnded()
                }
                updateNotification()
            }
        })
        ensureChannel()
        startForegroundWithNotification()
        AudioPlayback.loadCurrent(created)
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> AudioPlayback.togglePlayPause()
            ACTION_NEXT -> AudioPlayback.next()
            ACTION_PREV -> AudioPlayback.previous()
            ACTION_STOP -> {
                AudioPlayback.stop(this)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PLAY -> {
                // New playlist/track chosen in the UI. If the
                // player was just created, onCreate already loaded
                // it; loading again here is harmless and covers
                // the already-running case.
                player?.let { AudioPlayback.loadCurrent(it) }
            }
        }
        updateNotification()
        return START_STICKY
    }

    override fun onDestroy() {
        player?.release()
        if (AudioPlayback.player === player) AudioPlayback.player = null
        player = null
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Audio playback",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    private fun actionIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, AudioPlaybackService::class.java)
            .setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildNotification(): Notification {
        val state = AudioPlayback.state.value
        val title = state.current?.title ?: "TeleVault audio"
        val openIntent = packageManager
            .getLaunchIntentForPackage(packageName)
            ?.let {
                PendingIntent.getActivity(
                    this, 0, it,
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE,
                )
            }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(
                if (state.tracks.size > 1) {
                    "Track ${state.index + 1} of ${state.tracks.size}"
                } else {
                    "TeleVault"
                },
            )
            .setContentIntent(openIntent)
            .setOngoing(state.playing)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                android.R.drawable.ic_media_previous,
                "Previous",
                actionIntent(ACTION_PREV, 1),
            )
            .addAction(
                if (state.playing) {
                    android.R.drawable.ic_media_pause
                } else {
                    android.R.drawable.ic_media_play
                },
                if (state.playing) "Pause" else "Play",
                actionIntent(ACTION_PLAY_PAUSE, 2),
            )
            .addAction(
                android.R.drawable.ic_media_next,
                "Next",
                actionIntent(ACTION_NEXT, 3),
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop",
                actionIntent(ACTION_STOP, 4),
            )
            .build()
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
    }

    companion object {
        const val ACTION_PLAY = "app.televault.audio.PLAY"
        const val ACTION_PLAY_PAUSE = "app.televault.audio.PLAY_PAUSE"
        const val ACTION_NEXT = "app.televault.audio.NEXT"
        const val ACTION_PREV = "app.televault.audio.PREV"
        const val ACTION_STOP = "app.televault.audio.STOP"
        private const val CHANNEL_ID = "televault_audio"
        private const val NOTIFICATION_ID = 4711
    }
}
