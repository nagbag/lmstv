package lmstv.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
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
class ExoBackend(private val context: Context) : AudioBackend {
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
    // When snap was taken and how fast the position moves, so snapshot() can extrapolate:
    // LMS pairs our elapsed time with the moment we send it, and sync needs that to be exact.
    @Volatile private var snapAtNanos = System.nanoTime()
    @Volatile private var snapRate = 0f
    private var pendingResume: Runnable? = null

    // Drift: compare how fast the track position moves against the system clock (which LMS
    // uses via our jiffies). A DAC running slightly fast/slow makes this player wander off the
    // group, and LMS then nudges it every so often. With auto-correct on we resample very
    // slightly (pitch moves with speed, ~1 cent at 600 ppm) so the nudges stop.
    private var baseSpeed = if (Prefs.driftCorrection(context)) Prefs.learnedSpeed(context) else 1f
    private var winStartMs = 0L
    private var winStartPos = 0L
    private var driftEma: Double? = null
    private var loopPlayedMs = 0L
    private var loopNudgeMs = 0L
    private var speedReset: Runnable? = null
    private var startedSent = false
    private var readySent = false
    private var userGain = 1f
    private var replayGain = 1f

    private val ticker = object : Runnable {
        override fun run() { refresh(); measureDrift(); main.postDelayed(this, 250) }
    }

    companion object {
        /** The running player, so Settings can shift playback right away when the delay changes. */
        @Volatile var current: ExoBackend? = null
    }

    init {
        current = this
        SyncStats.correctionPpm = (baseSpeed - 1.0) * 1e6
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                android.util.Log.d("lmstv", "exo state ${listOf("?", "IDLE", "BUFFERING", "READY", "ENDED").getOrElse(state) { "$state" }} pos=${player.currentPosition}")
                when (state) {
                    Player.STATE_READY -> if (!readySent) {
                        readySent = true
                        emit(StatEvent.Established); emit(StatEvent.Headers); emit(StatEvent.BufferThreshold)
                    }
                    Player.STATE_ENDED -> { emit(StatEvent.DecoderReady); emit(StatEvent.Underrun) }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                android.util.Log.d("lmstv", "exo playing=$isPlaying pos=${player.currentPosition}")
                refresh()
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
        snapAtNanos = System.nanoTime()
        snapRate = if (player.isPlaying) player.playbackParameters.speed else 0f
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
            cancelTimers()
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

    override fun pause() { main.post { cancelTimers(); player.pause(); refresh() } }
    override fun resume() { main.post { cancelTimers(); player.play(); refresh() } }
    override fun stop() { main.post { cancelTimers(); player.stop(); player.clearMediaItems(); refresh() } }
    override fun setGain(left: Float, right: Float) { main.post { userGain = (left + right) / 2f; applyVolume() } }
    override fun setEnabled(enabled: Boolean) { if (!enabled) pause() }
    override fun snapshot(): PlaybackSnapshot {
        val s = snap
        val rate = snapRate
        if (rate == 0f) return s
        val sinceMs = (System.nanoTime() - snapAtNanos) / 1_000_000
        return s.copy(elapsedMs = s.elapsedMs + (sinceMs * rate).toLong())
    }

    private fun cancelTimers() {
        pendingResume?.let { main.removeCallbacks(it) }
        pendingResume = null
        speedReset?.let { main.removeCallbacks(it) }
        speedReset = null
        applyBaseSpeed()
        winStartMs = 0 // restart the drift window after any jump
    }

    private fun applyBaseSpeed() {
        player.playbackParameters = PlaybackParameters(baseSpeed, baseSpeed)
    }

    /** Readout only: track position speed vs this TV's own clock. */
    private fun measureDrift() {
        val steady = player.isPlaying && speedReset == null && pendingResume == null
        if (steady) loopPlayedMs += 250
        if (!steady) { winStartMs = 0; return }
        val now = android.os.SystemClock.elapsedRealtime()
        val pos = player.currentPosition
        if (winStartMs == 0L) { winStartMs = now; winStartPos = pos; return }
        val span = now - winStartMs
        if (span >= 20_000) {
            val ratio = (pos - winStartPos).toDouble() / span / baseSpeed
            winStartMs = now
            winStartPos = pos
            if (kotlin.math.abs(ratio - 1) < 0.01) {
                val ema = driftEma?.let { it * 0.7 + ratio * 0.3 } ?: ratio
                driftEma = ema
                SyncStats.driftPpm = (ema - 1) * 1e6
            }
        }
        steerFromNudges()
    }

    /**
     * The correction itself. LMS's nudges say how far off we really are against the group:
     * skip-ahead = we're slow, pause = we're fast. Every 30 s of playback, turn the nudges in that
     * time into a rate error and adjust speed by most of it. Converges whatever the cause
     * (our DAC, the other player's, clock mapping), and stays put when nobody is nudging.
     */
    private fun steerFromNudges() {
        val auto = Prefs.driftCorrection(context)
        if (!auto) {
            if (baseSpeed != 1f) { baseSpeed = 1f; SyncStats.correctionPpm = 0.0; applyBaseSpeed() }
            loopPlayedMs = 0; loopNudgeMs = 0
            return
        }
        if (loopPlayedMs < 30_000) return
        val errPpm = loopNudgeMs.toDouble() / loopPlayedMs * 1e6
        SyncStats.groupErrorPpm = errPpm
        loopPlayedMs = 0
        loopNudgeMs = 0
        if (errPpm == 0.0) return
        baseSpeed = (baseSpeed * (1 + 0.8 * errPpm * 1e-6)).toFloat().coerceIn(0.995f, 1.005f)
        SyncStats.correctionPpm = (baseSpeed - 1.0) * 1e6
        Prefs.setLearnedSpeed(context, baseSpeed)
        android.util.Log.d("lmstv", "drift: LMS error ${"%.0f".format(errPpm)} ppm, speed -> $baseSpeed")
        if (speedReset == null) applyBaseSpeed()
    }

    private fun noteCorrection(what: String, signedMs: Long) {
        SyncStats.lmsCorrections++
        SyncStats.lastCorrection = what
        SyncStats.lastCorrectionAt = System.currentTimeMillis()
        loopNudgeMs += signedMs
    }

    /** Shift playback now by [ms] (+ = later... see Settings): used when the user changes the delay. */
    fun shiftNow(ms: Long) {
        if (!player.isPlaying) return
        if (ms > 0) skip(ms, fromLms = false) else if (ms < 0) holdFor(-ms, fromLms = false)
    }

    override fun resumeAfter(delayMs: Long) {
        main.post {
            cancelTimers()
            val r = Runnable { pendingResume = null; player.play(); refresh() }
            pendingResume = r
            main.postDelayed(r, delayMs)
        }
    }

    override fun pauseFor(ms: Long) = holdFor(ms, fromLms = true)

    private fun holdFor(ms: Long, fromLms: Boolean) {
        main.post {
            cancelTimers()
            if (fromLms) noteCorrection("pause $ms ms", -ms)
            player.pause()
            refresh()
            val r = Runnable { pendingResume = null; player.play(); refresh() }
            pendingResume = r
            main.postDelayed(r, ms)
        }
    }

    /** The stream can't be seeked, so play a little faster until we've gained [ms]. */
    override fun skipAhead(ms: Long) = skip(ms, fromLms = true)

    private fun skip(ms: Long, fromLms: Boolean) {
        main.post {
            cancelTimers()
            if (fromLms) noteCorrection("skip ahead $ms ms", ms)
            val speed = if (ms > 1000) 1.25f else 1.1f
            val forMs = (ms / (speed - 1f)).toLong()
            player.playbackParameters = PlaybackParameters(baseSpeed * speed)
            refresh()
            val r = Runnable { speedReset = null; applyBaseSpeed(); refresh() }
            speedReset = r
            main.postDelayed(r, forMs)
        }
    }

    fun release() {
        if (current === this) current = null
        main.post { main.removeCallbacks(ticker); player.release() }
    }
}
