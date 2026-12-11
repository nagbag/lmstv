package lmstv.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import lmstv.slim.AudioBackend
import lmstv.slim.PlaybackSnapshot
import lmstv.slim.StatEvent
import lmstv.slim.StreamRequest

/**
 * Media3 ExoPlayer behind the AudioBackend interface. All player access happens on the main
 * thread; snapshot() returns a cached copy so any thread can read it.
 * Single item only (no gapless): STMd + STMu are sent back-to-back when the item ends.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ExoBackend(context: Context) : AudioBackend {
    override var listener: ((StatEvent) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    /** Start of a mid-file FLAC stream (after a seek), from [FlacHeaderDataSource]. */
    @Volatile private var streamOffsetMs = 0L
    /** null = not known yet; true = ExoPlayer positions count from the file start. */
    private var absolutePositions: Boolean? = null

    private val player: ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(context).setDataSourceFactory(
                DataSource.Factory {
                    FlacHeaderDataSource(DefaultHttpDataSource.Factory().createDataSource()) { streamOffsetMs = it }
                }
            )
        )
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            /* handleAudioFocus = */ true,
        )
        .build()

    @Volatile private var snap = PlaybackSnapshot()
    private var startedSent = false
    private var readySent = false
    private var userGain = 1f
    private var replayGain = 1f

    private val ticker = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 250) }
    }

    init {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> if (!readySent) {
                        readySent = true
                        emit(StatEvent.Established); emit(StatEvent.Headers); emit(StatEvent.BufferThreshold)
                    }
                    Player.STATE_ENDED -> { emit(StatEvent.DecoderReady); emit(StatEvent.Underrun) }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying && !startedSent) { startedSent = true; emit(StatEvent.Started) }
            }

            // Audio focus loss etc. (not our own pause()/resume()) -> keep LMS in sync.
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) return
                emit(if (playWhenReady) StatEvent.Resumed else StatEvent.Paused)
            }

            override fun onPlayerError(error: PlaybackException) {
                android.util.Log.w("lmstv", "playback error: ${error.errorCodeName}", error)
                emit(StatEvent.NotSupported)
            }
        })
        main.post(ticker)
    }

    private fun refresh() {
        val size = 2_000_000
        snap = PlaybackSnapshot(
            bufferSize = size,
            bufferFullness = size / 100 * player.bufferedPercentage,
            elapsedMs = elapsed(),
        )
    }

    /** LMS wants time since this stream started; it adds the seek point itself. */
    private fun elapsed(): Long {
        val pos = player.currentPosition.coerceAtLeast(0)
        val off = streamOffsetMs
        if (off <= 0) return pos
        if (absolutePositions == null && pos > 0) {
            absolutePositions = pos >= off - 1500
            android.util.Log.d("lmstv", "seek stream offset ${off}ms, positions absolute=$absolutePositions")
        }
        return if (absolutePositions == true) (pos - off).coerceAtLeast(0) else pos
    }

    private fun emit(e: StatEvent) { refresh(); listener?.invoke(e) }

    private fun applyVolume() { player.volume = (userGain * replayGain).coerceIn(0f, 1f) }

    override fun start(req: StreamRequest, autostart: Boolean) {
        main.post {
            streamOffsetMs = 0
            absolutePositions = null
            startedSent = false
            readySent = false
            replayGain = req.replayGain
            applyVolume()
            // LMS always asks for /stream.mp3?... whatever the codec; ExoPlayer sniffs the container.
            player.setMediaItem(MediaItem.fromUri(req.url))
            player.playWhenReady = autostart
            player.prepare()
            emit(StatEvent.Connect)
        }
    }

    override fun pause() { main.post { player.pause() } }
    override fun resume() { main.post { player.play() } }
    override fun stop() { main.post { player.stop(); player.clearMediaItems(); refresh() } }
    override fun setGain(left: Float, right: Float) { main.post { userGain = (left + right) / 2f; applyVolume() } }
    override fun setEnabled(enabled: Boolean) { if (!enabled) pause() }
    override fun snapshot(): PlaybackSnapshot = snap

    fun release() {
        main.post { main.removeCallbacks(ticker); player.release() }
    }
}
