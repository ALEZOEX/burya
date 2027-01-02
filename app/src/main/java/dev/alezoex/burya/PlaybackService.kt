package dev.alezoex.burya

import android.app.PendingIntent
import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.datasource.DataSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/** The activity binds on the first Play tap. Both endpoints run on the main thread. */
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    companion object {
        const val BIND_LOCAL = "dev.alezoex.burya.BIND_PLAYER"
        const val OPEN_PLAYER = "dev.alezoex.burya.OPEN_PLAYER"
        var running = false
            private set
    }

    inner class LocalBinder : Binder() {
        val service get() = this@PlaybackService
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private lateinit var progress: Progress
    private var deadline = 0L
    var chapter: Chapter? = null
        private set(value) {
            field = value
            Library.playing = value
        }
    var onChange: (() -> Unit)? = null

    val playing get() = player.playWhenReady && player.playbackState != Player.STATE_ENDED
    val position: Long get() = if (player.playbackState == Player.STATE_ENDED) {
        chapter?.durationMs ?: 0
    } else {
        player.currentPosition.coerceAtLeast(0)
    }
    val remaining get() = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)

    private val saver = object : Runnable {
        override fun run() {
            if (!player.isPlaying) return
            checkpoint()
            handler.postDelayed(this, 2000)
        }
    }

    private val sleepTimer = object : Runnable {
        override fun run() {
            if (deadline == 0L) return
            if (remaining <= 0) {
                deadline = 0
                player.pause()
                checkpoint()
                onChange?.invoke()
            } else {
                handler.postDelayed(this, minOf(1000L, remaining))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        progress = Progress(this)
        val buffer = DefaultLoadControl.Builder()
            .setBufferDurationsMsForStreaming(4000, 15000, 350, 1000)
            .setBufferDurationsMsForLocalPlayback(2000, 6000, 200, 500)
            .setTargetBufferBytes(512 * 1024)
            .setBackBuffer(0, false)
            .build()
        val speech = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build()
        player = ExoPlayer.Builder(this)
            .setLoadControl(buffer)
            .setAudioAttributes(speech, true)
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(15_000)
            .setSeekForwardIncrementMs(15_000)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        player.setPlaybackSpeed(progress.speed)
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(saver)
                if (isPlaying) handler.postDelayed(saver, 2000) else checkpoint()
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) {
                    checkpoint()
                    if (player.playbackState == Player.STATE_ENDED) setTimer(0)
                }
                onChange?.invoke()
            }

            override fun onPlayerError(error: PlaybackException) {
                player.pause()
                Toast.makeText(this@PlaybackService, R.string.missing_audio, Toast.LENGTH_LONG).show()
            }
        })
        val open = Intent(this, MainActivity::class.java).setAction(OPEN_PLAYER)
        val pending = PendingIntent.getActivity(
            this, 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session = MediaSession.Builder(this, player).setSessionActivity(pending).build()
        addSession(session)
        running = true
    }

    override fun onBind(intent: Intent): IBinder? {
        val mediaBinder = super.onBind(intent)
        return if (intent.action == BIND_LOCAL) LocalBinder() else mediaBinder
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        if (controllerInfo.isTrusted || controllerInfo.uid == applicationInfo.uid) session else null

    fun checkpoint() {
        chapter?.let { progress.saveAudio(it, position) }
    }

    fun stopOther(next: Chapter?) {
        if (chapter == null || chapter == next) return
        player.pause()
        checkpoint()
        chapter = null
        player.stop()
        player.clearMediaItems()
        setTimer(0)
        // Leave the player bound for a subsequent Play tap, but release the started service.
        stopSelf()
    }

    fun toggle(next: Chapter) {
        stopOther(next)
        val audio = next.audio ?: return
        if (playing) {
            player.pause()
            checkpoint()
            return
        }
        if (chapter == null || player.playbackState == Player.STATE_IDLE) {
            val metadata = MediaMetadata.Builder()
                .setTitle(next.title)
                .setArtist(Library.book.author.takeIf { it.isNotEmpty() })
                .setAlbumTitle(Library.book.title.ifEmpty { getString(R.string.app_name) })
                .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER)
                .build()
            val local = audio.available
            val uri = if (local) android.net.Uri.fromFile(audio.path)
                else android.net.Uri.parse("burya://chapter/${audio.name}")
            val item = MediaItem.Builder().setMediaId(next.id)
                .setUri(uri).setMediaMetadata(metadata).build()
            val start = playbackStart(progress.position(next), next.durationMs)
            chapter = next
            if (local) player.setMediaItem(item, start)
            else {
                val source = Library.source
                val factory = DataSource.Factory { ChapterStream(audio, source) }
                player.setMediaSource(ProgressiveMediaSource.Factory(factory).createMediaSource(item), start)
            }
            player.prepare()
        } else if (player.playbackState == Player.STATE_ENDED) {
            player.seekTo(0)
        }
        player.play()
        checkpoint()
    }

    fun seekTo(ms: Long) {
        val current = chapter ?: return
        val pos = ms.coerceIn(0, current.durationMs)
        player.seekTo(pos)
        progress.saveAudio(current, pos)
    }

    fun setSpeed(rate: Float) {
        player.setPlaybackSpeed(rate)
    }

    fun setTimer(minutes: Int) {
        handler.removeCallbacks(sleepTimer)
        deadline = if (minutes <= 0) 0L else SystemClock.elapsedRealtime() + minutes * 60_000L
        if (deadline > 0) handler.post(sleepTimer)
        onChange?.invoke()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        checkpoint()
        pauseAllPlayersAndStopSelf()
    }

    override fun onDestroy() {
        running = false
        onChange = null
        handler.removeCallbacksAndMessages(null)
        checkpoint()
        chapter = null
        session.release()
        player.release()
        super.onDestroy()
    }
}
