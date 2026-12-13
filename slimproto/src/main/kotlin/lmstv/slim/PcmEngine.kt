package lmstv.slim

import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The player: fetches LMS's stream, decodes it to PCM and feeds an [AudioSink], the same design
 * as squeezelite. Because we own every sample on its way to the DAC we can do what LMS expects
 * of a squeezelite-class player:
 *  - gapless: the next track's stream is queued behind the current one in the same buffer;
 *  - start at an exact time ('u' with a jiffies time), pause-for and skip-ahead to the sample;
 *  - report elapsed time for exactly what is at the DAC (AccuratePlayPoints), which is what
 *    LMS sync uses to line players up;
 *  - keep the audio clock locked to the system clock (drops/repeats single samples).
 *
 * The sink runs all the time while there's anything going on (silence when stopped or paused),
 * so timing never depends on a device starting up. Pause takes effect after [maxQueuedMs].
 *
 * Threads: one stream thread per track (network + decode), one output thread (writes to the
 * sink), one event thread (STATs to LMS). Shared state is guarded by [lock].
 */
class PcmEngine(
    private val sink: AudioSink,
    private val log: (String) -> Unit = { println(it) },
    /** How far ahead of the DAC we write. Pause/stop latency; must cover thread hiccups. */
    private val maxQueuedMs: Int = 100,
    /** Runs first thing on the output thread (Android: raise it to audio priority). */
    private val onOutputThread: () -> Unit = {},
) {
    /** Engine -> SlimClient: send a STAT with this event. Called on the event thread. */
    var listener: ((StatEvent) -> Unit)? = null
    /** Direct streams (radio): HTTP response headers for LMS (RESP), and ICY metadata (META). */
    var onHeaders: ((String) -> Unit)? = null
    var onMetadata: ((ByteArray) -> Unit)? = null
    /** The stream's connection closed (DSCO): 0 = normally at the end. */
    var onDisconnect: ((Int) -> Unit)? = null

    // ---- clock drift ---------------------------------------------------------------

    /** Lock the audio clock to the system clock (and that to network time, once [systemClockPpm] is known). */
    @Volatile var driftCorrection = true
        set(v) { field = v; applyCorrection() }
    /** Measured audio clock vs system clock (ppm, + = audio runs fast). null until measured. */
    @Volatile var clockPpm: Double? = null; private set
    /** Correction in use (ppm, + = consume media faster). */
    @Volatile var correctionPpm = 0.0; private set
    /** Standard error of the latest clock measurement (ppm), null until there is one. */
    @Volatile var clockSePpm: Double? = null; private set
    /** Called now and then with [clockPpm] so the app can save it for the next start. */
    var onClockLearned: ((Double) -> Unit)? = null

    /** Start from a value measured in an earlier session. */
    fun setLearnedClock(ppm: Double) { clockPpm = ppm; applyCorrection() }

    /**
     * How fast the system clock runs against network time (ppm, + = fast), from [NetClock]
     * (null = not known). With it the audio is locked to network time instead of this device's
     * own clock, so every lmstv player in a group plays at the same speed (LMS only steps in
     * once players are 10 ms apart, so without it they drift up to that much).
     */
    @Volatile var systemClockPpm: Double? = null; private set

    /**
     * New value for [systemClockPpm]. Until it's known the audio ran on this device's own clock,
     * so since the last synced start it has drifted against the other players (by up to LMS's
     * 10 ms, and LMS leaves anything under that). That drift is worked out from the measured
     * rate and eased out over the next minute or so (too slowly to hear), so lmstv players that
     * started together end up together again, not wherever they were when their clocks locked.
     */
    fun setSystemClock(ppm: Double?) {
        synchronized(lock) {
            val now = SysClock.nanoTime()
            if (driftBaseNanos != 0L) {
                appliedPpmS += (if (driftCorrection) systemClockPpm ?: 0.0 else 0.0) * (now - appliedSince) / 1e9
                appliedSince = now
            }
            if (ppm != null && driftBaseNanos != 0L && driftCorrection && mode == Mode.PLAYING && sinkRate != 0) {
                val span = (now - driftBaseNanos) / 1e9
                val errMs = (ppm * span - appliedPpmS) * 1e-3   // + = we ran ahead of network time
                if (abs(errMs) >= 1.0) {
                    if (abs(errMs) <= 60.0) {
                        slewFrames -= errMs * sinkRate / 1000
                        log("network time: easing out %+.1f ms of drift since the start (%.0f s at %+.1f ppm)".format(errMs, span, ppm))
                    }
                    driftBaseNanos = now; appliedPpmS = 0.0; appliedSince = now
                }
            }
            systemClockPpm = ppm
            applyCorrection()
        }
    }

    // Drift against network time since the last synced start (see setSystemClock). Lock held.
    private var driftBaseNanos = 0L      // 0 = not playing from a synced start
    private var appliedPpmS = 0.0        // systemClockPpm applied since then, integrated (ppm * s)
    private var appliedSince = 0L
    /** Drift still to ease out, media frames (+ = behind: drop some; - = ahead: repeat some). */
    private var slewFrames = 0.0

    private fun syncedStartNow() {
        val now = SysClock.nanoTime()
        driftBaseNanos = now; appliedPpmS = 0.0; appliedSince = now; slewFrames = 0.0
    }
    private fun unsyncedStart() { driftBaseNanos = 0L; slewFrames = 0.0 }

    private fun applyCorrection() {
        correctionPpm = if (driftCorrection) -((clockPpm ?: 0.0) + (systemClockPpm ?: 0.0)).coerceIn(-MAX_CORRECTION, MAX_CORRECTION) else 0.0
    }

    /**
     * Sync check: instead of the audio, play a low beep at every whole second of media time.
     * The sync check track has a high beep at the same moments, so a phone listening to the
     * group hears this player's beep and the other players' beeps apart, and the gap between
     * them is how far this player is out.
     */
    @Volatile var calibration = false

    /**
     * The user's sync delay, ms: + = this player is heard late, so it plays ahead; - = heard
     * early, so it plays behind.
     *
     * The + part is LMS's playDelay. LMS allows for it on synced starts and in its sync checks,
     * but not when it resumes a paused group, so [resume] adds it there (without that the TV
     * lost its delay on every resume).
     *
     * LMS won't take a negative playDelay (its minimum is 0), so the - part is done here: synced
     * starts land that much later, and the position we report is the one that far ahead on our
     * timeline, so LMS sees us in sync. Changing it while playing is fixed up by LMS's own sync
     * check (it sees us ahead or behind and nudges us), just like a change to its playDelay.
     */
    @Volatile var playDelayMs = 0L
    /** The part of [playDelayMs] for LMS (it only takes 0 or more). */
    val lmsPlayDelayMs: Long get() = maxOf(0L, playDelayMs)
    /** The part of [playDelayMs] done here: how long we hold our output back, ms. */
    val holdMs: Long get() = maxOf(0L, -playDelayMs)
    private var pausedWhilePlaying = false

    // ---- stats for the UI ------------------------------------------------------------
    @Volatile var nudges = 0; private set
    @Volatile var lastNudge: String? = null; private set
    @Volatile var lastNudgeAtMs = 0L; private set

    // ---- buffer ----------------------------------------------------------------------

    private class Track(val serial: Int, val epoch: Int, val autostart: Char, val thresholdBytes: Int, val gain: Float) {
        @Volatile var rate = 0
        @Volatile var complete = false
        @Volatile var cancelled = false
        @Volatile var bytes = 0L
        @Volatile var thresholdHit = false
        @Volatile var socket: Socket? = null
        var decodedFrames = 0L
        val createdNanos = SysClock.nanoTime()
        @Volatile var headersNanos = 0L
        override fun toString() = "#$serial"
    }

    private class Chunk(val track: Track, val data: FloatArray, val frames: Int, val mediaFrame: Long) {
        var pos = 0
        val left get() = frames - pos
    }

    /**
     * Output frames from [outStart] on are [track]'s media from [mediaStart], advancing [ratio]
     * media frames per output frame (0 = silence, holding at [mediaStart]).
     */
    private class Seg(val outStart: Long, val track: Track?, val mediaStart: Double, val ratio: Double)

    private enum class Mode { STOPPED, WAIT_THRESHOLD, WAIT_START, START_AT, PLAYING, PAUSED }

    private val lock = Object()
    private val chunks = ArrayDeque<Chunk>()
    private var bufferedFrames = 0L
    private val tracks = ArrayDeque<Track>()   // streams not yet fully played, oldest first
    private var nextSerial = 1

    private var mode = Mode.STOPPED
    private var startAtNanos = 0L
    private var gainL = 1f
    private var gainR = 1f
    private var pendingSkip = 0L      // media frames to drop
    private var pendingSilence = 0L   // output frames of silence to insert
    private var driftAcc = 0.0

    // ---- output timeline (guarded by lock) -------------------------------------------

    private var sinkRate = 0          // 0 = sink closed
    private var lastRate = 44100
    private var written = 0L          // frames written since open/flush
    private val segs = ArrayDeque<Seg>()
    /** Sink timestamps from before this nanoTime are stale (before an open/flush). */
    private var tsValidAfter = 0L
    private var flushRequested = false
    private var endOfMediaOut: Long? = null
    private var reportedTrack: Track? = null
    private var underrunSent = false
    private var idleSinceNanos = 0L
    /**
     * The device was just opened or flushed and nothing is queued. While there's nothing to
     * play it stays empty, so a track that starts as soon as it can is the first thing it plays.
     */
    private var fresh = false
    /** When we started feeding the device (end of [fresh]). */
    private var feedStartNanos = 0L
    /** (output frame, nanoTime it should have been heard at) for a start made on rough timing. */
    private var startCheck: Pair<Long, Long>? = null
    /**
     * Ready for a synced start, but the device's timing isn't exact yet (it was just opened or
     * flushed): STMl is held back until it is (at most [STML_WAIT_MS]), so the start LMS then
     * asks for lands exactly instead of being fixed up afterwards.
     */
    private var stmlTrack: Track? = null

    // ---- STAT ordering -----------------------------------------------------------------

    /** Bumped by stop(): events from before it are dropped, so LMS never sees a stale STMd/STMs. */
    @Volatile private var epoch = 0
    private val statLock = Any()
    private val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "pcm-events").apply { isDaemon = true } }

    private fun emit(ev: StatEvent, ep: Int = epoch) = post(ep) { listener?.invoke(ev) }

    private fun post(ep: Int, action: () -> Unit) {
        try {
            dispatcher.execute { synchronized(statLock) { if (ep == epoch) runCatching(action) } }
        } catch (_: Exception) {} // shut down
    }

    @Volatile private var running = true
    private val outThread = Thread({ outputLoop() }, "pcm-out").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }

    // =================================================================================
    // Commands from SlimClient (reader thread)
    // =================================================================================

    /** strm 's'. Queues behind whatever is still playing (gapless); LMS sends 'q' first when it wants a clean start. */
    fun start(s: Strm, host: String, port: Int) {
        val dec = decoderFor(s)
        if (dec == null) {
            log("unsupported stream format '${s.format}'")
            emit(StatEvent.NotSupported)
            return
        }
        val gain = if (s.replayGain == 0L) 1f else (s.replayGain / 65536f).coerceAtMost(1f)
        val t: Track
        synchronized(lock) {
            t = Track(nextSerial++, epoch, s.autostart, s.threshold * 1024, gain)
            tracks.addLast(t)
            endOfMediaOut = null    // more is coming
            if (mode == Mode.STOPPED) {
                mode = if (s.autostart == '1' || s.autostart == '3') Mode.WAIT_THRESHOLD else Mode.WAIT_START
                // Plays as soon as it has enough (a skip, seek or play on an unsynced player):
                // drop the old track's tail and let the device start on this track's first
                // sample, with no silence queued ahead of it. A synced start ('u' at a time)
                // keeps the device running instead, so its timing is exact from the start.
                if (mode == Mode.WAIT_THRESHOLD && sinkRate != 0 && !fresh) flushRequested = true
            }
            log("stream $t: format '${s.format}' autostart '${s.autostart}' threshold ${s.threshold} KB, mode $mode")
            lock.notifyAll()
        }
        Thread({ streamLoop(t, s, host, port, dec) }, "pcm-stream-${t.serial}").apply { isDaemon = true; start() }
    }

    /**
     * strm 'q' / 'f': drop everything. [then] runs before any later event can be sent, so the
     * STMf it sends is ordered after everything from the old stream.
     */
    fun stop(then: (() -> Unit)? = null) {
        synchronized(statLock) {
            synchronized(lock) {
                epoch++
                for (t in tracks) cancel(t)
                tracks.clear()
                chunks.clear()
                bufferedFrames = 0
                pendingSkip = 0; pendingSilence = 0
                mode = Mode.STOPPED; unsyncedStart()
                reportedTrack = null
                endOfMediaOut = null
                startCheck = null
                stmlTrack = null
                // The device keeps running: what's already queued (about maxQueuedMs) plays out,
                // then silence. That keeps its timing exact for a synced start that usually
                // follows; start() flushes instead when the next track should start at once.
                if (sinkRate != 0) addSeg(written, null, 0.0, 0.0)
                else resetTimeline(null, 0.0)
                lock.notifyAll()
            }
            then?.invoke()
        }
    }

    /** strm 'p' without interval. Silence from the write head on (about [maxQueuedMs] from now). */
    fun pause() {
        synchronized(lock) {
            if (mode == Mode.PLAYING || mode == Mode.START_AT) { mode = Mode.PAUSED; pausedWhilePlaying = true }
            else if (mode == Mode.WAIT_START || mode == Mode.WAIT_THRESHOLD) { mode = Mode.PAUSED; pausedWhilePlaying = false }
            lock.notifyAll()
        }
    }

    /** strm 'u'. [atNanos] = System.nanoTime when the first sample should be heard (null = asap). */
    fun resume(atNanos: Long? = null) {
        synchronized(lock) {
            when (mode) {
                Mode.PAUSED, Mode.WAIT_START, Mode.WAIT_THRESHOLD -> {
                    if (tracks.isEmpty() && chunks.isEmpty()) { mode = Mode.STOPPED; return }
                    // Synced resume of a paused group: LMS's start time leaves out playDelay.
                    val delay = if (atNanos != null && mode == Mode.PAUSED && pausedWhilePlaying) lmsPlayDelayMs else 0L
                    if (atNanos != null) { mode = Mode.START_AT; startAtNanos = atNanos - delay * 1_000_000L }
                    else { mode = Mode.PLAYING; unsyncedStart() }
                    log("resume -> $mode" + if (atNanos != null) " in ${(atNanos - SysClock.nanoTime()) / 1_000_000} ms" +
                        (if (delay != 0L) " (minus the $delay ms delay setting)" else "") else "")
                }
                else -> {}
            }
            lock.notifyAll()
        }
    }

    /** strm 'p' with interval: LMS sync says we're ahead by [ms]. */
    fun pauseFor(ms: Long) = shift(-ms, fromLms = true)

    /** strm 'a': LMS sync says we're behind by [ms]. */
    fun skipAhead(ms: Long) = shift(ms, fromLms = true)

    /** Move playback by [ms] right now (+ = jump ahead, - = hold back). Also used for the user's delay setting. */
    fun shift(ms: Long, fromLms: Boolean = false) {
        synchronized(lock) {
            if (fromLms) {
                nudges++
                lastNudge = if (ms > 0) "skip ahead $ms ms" else "pause ${-ms} ms"
                lastNudgeAtMs = System.currentTimeMillis()
            }
            if (mode != Mode.PLAYING || sinkRate == 0) return
            startCheck = null   // the start is being moved on purpose
            val frames = ms * sinkRate / 1000
            if (frames > 0) pendingSkip += frames else pendingSilence += -frames
            log((if (fromLms) "LMS: " else "") + if (ms > 0) "skip ahead $ms ms" else "hold ${-ms} ms")
        }
    }

    /** LMS volume (0..1 per channel). */
    fun setGain(left: Float, right: Float) { synchronized(lock) { gainL = left; gainR = right } }

    fun close() {
        stop()
        running = false
        outThread.interrupt()
        runCatching { outThread.join(500) }
        dispatcher.shutdownNow()
        synchronized(lock) { if (sinkRate != 0) { sink.close(); sinkRate = 0 } }
    }

    /** How long until everything written so far has been heard (the tail after a pause), ms. */
    fun unheardMs(): Long = synchronized(lock) {
        if (sinkRate == 0) 0L else maxOf(0L, (written - presentedLocked(SysClock.nanoTime())) * 1000 / sinkRate)
    }

    /** State for a STAT frame. Elapsed and jiffies are for the same instant. */
    fun snapshot(): PlaybackSnapshot = synchronized(lock) {
        val now = SysClock.nanoTime()
        val rate = if (sinkRate != 0) sinkRate else lastRate
        val outBytes = (bufferedFrames * 8).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        PlaybackSnapshot(
            bufferSize = 2 * 1024 * 1024,
            bufferFullness = outBytes.coerceAtMost(2 * 1024 * 1024),
            bytesReceived = tracks.lastOrNull()?.bytes ?: 0,
            outputBufferSize = MAX_BUFFER_SECONDS * rate * 8,
            outputBufferFullness = outBytes,
            // Until the device gives a real timestamp (a moment after each start) our position is
            // only roughly known; elapsed 0 tells LMS "no play point yet" so it won't nudge on it.
            // A device that never gives one gets rough numbers after 2 s rather than none.
            elapsedMs = elapsedMsLocked(now).let {
                if (presentedExact || now - feedStartNanos > 2_000_000_000L && now - routeChangeNanos > 2_000_000_000L) it else 0L
            },
            jiffies = (now / 1_000_000).toInt(),
        )
    }

    /** For tests and the UI: is anything playing right now. */
    val isPlaying: Boolean get() = synchronized(lock) { mode == Mode.PLAYING || mode == Mode.START_AT }

    // =================================================================================
    // Stream thread (producer)
    // =================================================================================

    private fun cancel(t: Track) {
        t.cancelled = true
        runCatching { t.socket?.close() }
    }

    private fun streamLoop(t: Track, s: Strm, host: String, port: Int, dec: Decoder) {
        try {
            val sock = Socket()
            t.socket = sock
            if (t.cancelled) return
            sock.receiveBufferSize = 256 * 1024
            sock.connect(InetSocketAddress(host, port), 5_000)
            sock.tcpNoDelay = true
            sock.soTimeout = 30_000
            emit(StatEvent.Connect, t.epoch)
            sock.getOutputStream().apply { write(s.request.toByteArray(Charsets.ISO_8859_1)); flush() }
            var input: InputStream = CountingStream(sock.getInputStream()) { n -> onBytes(t, n) }
            val headers = readHeaders(input)
            t.headersNanos = SysClock.nanoTime()
            emit(StatEvent.Established, t.epoch)
            if (s.autostart >= '2') onHeaders?.invoke(headers)
            emit(StatEvent.Headers, t.epoch)
            val metaInt = Regex("""(?im)^icy-metaint:\s*(\d+)""").find(headers)?.groupValues?.get(1)?.toIntOrNull()
            if (metaInt != null && metaInt > 0) input = IcyStream(input, metaInt) { onMetadata?.invoke(it) }
            dec.run(input) { buf, frames, rate -> push(t, buf, frames, rate) }
        } catch (e: Exception) {
            if (!t.cancelled) log("stream $t failed: $e")
            if (!t.cancelled && t.decodedFrames == 0L) {
                synchronized(lock) {
                    tracks.remove(t)
                    if (tracks.isEmpty() && chunks.isEmpty() && mode != Mode.PLAYING) mode = Mode.STOPPED
                }
                emit(StatEvent.NotSupported, t.epoch)
                return
            }
        } finally {
            runCatching { t.socket?.close() }
        }
        if (t.cancelled) return
        synchronized(lock) {
            t.complete = true
            thresholdReached(t, "whole track")
            lock.notifyAll()
        }
        log("stream $t complete: ${t.bytes} bytes, ${t.decodedFrames} frames")
        post(t.epoch) { onDisconnect?.invoke(0) }
        emit(StatEvent.DecoderReady, t.epoch)
    }

    /** Reads the status line and headers, up to the blank line. */
    private fun readHeaders(input: InputStream): String {
        val sb = StringBuilder()
        var state = 0
        while (state < 4) {
            val c = input.read()
            if (c < 0) throw java.io.EOFException("no HTTP headers")
            sb.append(c.toChar())
            state = when {
                c == '\r'.code && (state == 0 || state == 2) -> state + 1
                c == '\n'.code && (state == 1 || state == 3) -> state + 1
                c == '\n'.code && state == 0 -> 2   // bare LF line ends
                else -> 0
            }
            if (sb.length > 64 * 1024) throw java.io.IOException("headers too long")
        }
        return sb.toString()
    }

    private fun onBytes(t: Track, n: Int) {
        t.bytes += n
        if (!t.thresholdHit && t.bytes >= t.thresholdBytes) synchronized(lock) { thresholdReached(t, "${t.thresholdBytes / 1024} KB") }
    }

    /** Lock held. */
    private fun thresholdReached(t: Track, why: String) {
        if (t.thresholdHit || t.cancelled) return
        t.thresholdHit = true
        if (t !== tracks.firstOrNull()) return    // a gapless follow-on: nothing to start
        if (mode == Mode.WAIT_THRESHOLD || mode == Mode.WAIT_START) {
            log("stream $t: ready after ${(SysClock.nanoTime() - t.createdNanos) / 1_000_000} ms ($why)")
        }
        when (mode) {
            Mode.WAIT_THRESHOLD -> { mode = Mode.PLAYING; unsyncedStart(); lock.notifyAll() }
            Mode.WAIT_START ->
                if (sinkRate != 0 && !fresh && presentedExact) emit(StatEvent.BufferThreshold, t.epoch)
                else stmlTrack = t   // sent by the output thread once timing is exact
            else -> {}
        }
    }

    /** Producer: blocks while the buffer is full. Returns false if the track was dropped. */
    private fun push(t: Track, buf: FloatArray, frames: Int, rate: Int): Boolean {
        if (frames <= 0) return !t.cancelled
        val copy = buf.copyOf(frames * 2)
        synchronized(lock) {
            while (!t.cancelled && bufferedFrames > MAX_BUFFER_SECONDS.toLong() * rate) lock.wait(100)
            if (t.cancelled) return false
            if (t.rate == 0) t.rate = rate
            chunks.addLast(Chunk(t, copy, frames, t.decodedFrames))
            t.decodedFrames += frames
            bufferedFrames += frames
            if (!t.thresholdHit && t.autostart <= '1' && t.decodedFrames >= rate * EARLY_START_MS / 1000) {
                // LMS's threshold is in bytes (255 KB is 1.5 s of CD-quality PCM). Audio from
                // LMS's own files comes much faster than real time, so once we have a little
                // and it's still coming at least twice as fast as it plays, start: we can't run dry.
                val secs = (SysClock.nanoTime() - t.headersNanos) / 1e9
                val audio = t.decodedFrames.toDouble() / rate
                if (secs * 2 < audio) thresholdReached(t, "%.1f s of audio, arriving at %.0fx real time".format(audio, audio / secs.coerceAtLeast(1e-3)))
            }
            lock.notifyAll()
        }
        return true
    }

    // =================================================================================
    // Output thread (consumer)
    // =================================================================================

    private fun resetTimeline(track: Track?, media: Double) {
        startCheck = null
        written = 0
        segs.clear()
        segs.addLast(Seg(0, track, media, 0.0))
    }

    /** Whether the last [presentedLocked] came from a real device timestamp. */
    private var presentedExact = false
    /** For the UI: the audio output is open (closes after a minute stopped or paused). */
    val outputOpen: Boolean get() = synchronized(lock) { sinkRate != 0 }
    /** For the UI/logs: the device is giving real timestamps (sync-grade timing). */
    val timingExact: Boolean get() = synchronized(lock) { sinkRate != 0 && presentedExact }
    /** How long after the last start the device's real timestamps arrived (ms), -1 = not yet. */
    @Volatile var exactAfterMs = -1L; private set
    /** Learned: the device's rough play head leads what's heard by this much (ms). */
    @Volatile var roughLeadMs = 0.0; private set
    private var roughLeadKnown = false
    private var roughWarned = false

    /** Events that break the device's timeline: it ran dry, or the output moved to another device. */
    private fun breaks() = sink.underruns + sink.routeChanges
    private var routeChangesSeen = 0
    private var routeChangeNanos = 0L

    /** Frame (since open/flush) at the DAC at [now]. Lock held. */
    private fun presentedLocked(now: Long): Long {
        if (sinkRate == 0) { presentedExact = false; return 0 }
        val rc = sink.routeChanges
        if (rc != routeChangesSeen) {
            routeChangesSeen = rc
            routeChangeNanos = now
            log("audio output changed: measuring its timing again")
        }
        val ts = sink.timestamp()?.takeIf { it.nanoTime >= tsValidAfter }
        val p = when {
            ts == null -> written - sink.latencyFrames
            ts.exact -> timing.position(ts, now)
            else -> ts.frame - (roughLeadMs * sinkRate / 1000).toLong() + (now - ts.nanoTime) * sinkRate / 1_000_000_000L
        }
        // Exact = real timestamps, and enough of them for the smoothing to be trusted.
        presentedExact = ts?.exact == true && timing.settled
        if (presentedExact && timing.takeNewReading()) {
            // Learn how far the play head runs ahead of what's heard, for the next time timing
            // is rough (just after a start). Averaged: the head moves in steps on real devices.
            val h = sink.headPosition()
            if (h != null) {
                val leadMs = (h - p) * 1000.0 / sinkRate
                if (leadMs in -5.0..600.0) {
                    roughLeadMs = if (roughLeadKnown) roughLeadMs + 0.05 * (leadMs - roughLeadMs) else leadMs
                    roughLeadKnown = true
                }
            }
        }
        if (presentedExact && exactAfterMs < 0 && feedStartNanos != 0L) {
            exactAfterMs = (now - feedStartNanos) / 1_000_000
            log("device timing exact ${exactAfterMs} ms after start" + (if (roughLeadKnown) " (its rough play head led by %.1f ms)".format(roughLeadMs) else "") +
                ", timestamp jitter %.1f ms".format(timingJitterMs))
        }
        return p.coerceIn(0, written)
    }

    /** Typical error of a single device timestamp (ms), as seen by [timing]. */
    @Volatile var timingJitterMs = 0.0; private set

    private val timing = TimingFilter()

    /**
     * Smooths the device's timestamps. Within a session the DAC position is a straight line in
     * time (rate = sample rate corrected by the learned clock), so instead of trusting the last
     * timestamp alone, the line is placed through the median of the last few seconds of them.
     * Single timestamps on real devices can be several ms off; the median isn't. That keeps the
     * play points LMS sees steady (so it doesn't nudge the player back and forth) and start
     * times exact. Lock held.
     */
    private inner class TimingFilter {
        private val cap = 200
        private val frames = LongArray(cap)
        private val nanos = LongArray(cap)
        private var count = 0
        private var head = 0                 // next slot
        private var lastNanos = Long.MIN_VALUE
        private var underruns = 0
        private var outliers = 0
        private var anchorNanos = 0L         // the line: frame [anchorFrame] at [anchorNanos]
        private var anchorFrame = 0.0
        private val scratch = DoubleArray(cap)
        /** Readings in the current fit, and the time they span. */
        private var used = 0
        private var spanNanos = 0L
        /** Expected error of the fitted position (ms): the median of [used] readings. */
        private val errorMs get() = if (used < 4) Double.MAX_VALUE else 1.25 * timingJitterMs / kotlin.math.sqrt(used.toDouble())
        /** Good enough to report and start on (within about 1.5 ms, or 1 s of readings). */
        val settled get() = used >= 4 && (errorMs < 1.5 || spanNanos >= 1_000_000_000L)
        /** Good enough to check a start against (within about 0.5 ms, or all we'll get). */
        val precise get() = used >= 4 && (errorMs < 0.5 || spanNanos >= 2_900_000_000L)
        private var newReading = false
        fun takeNewReading() = newReading.also { newReading = false }

        fun reset() { count = 0; head = 0; lastNanos = Long.MIN_VALUE; outliers = 0; used = 0; spanNanos = 0 }

        private fun framesPerNano() = sinkRate * (1 + (clockPpm ?: 0.0) * 1e-6) / 1e9

        fun position(ts: SinkTimestamp, now: Long): Long {
            val r = framesPerNano()
            if (ts.nanoTime != lastNanos) {
                lastNanos = ts.nanoTime
                val u = breaks()
                if (u != underruns) { underruns = u; count = 0; head = 0 }   // the line breaks when the device runs dry or moves
                val prev = (head - 1 + cap) % cap
                if (count > 0 && ts.frame == frames[prev] && ts.nanoTime - nanos[prev] > 5_000_000L) {
                    // The DAC isn't moving (e.g. the output just moved to another device and it
                    // hasn't started yet): not a point on the line. Start again once it moves.
                    count = 0; head = 0; used = 0; spanNanos = 0; outliers = 0
                    frames[0] = ts.frame; nanos[0] = ts.nanoTime; head = 1; count = 1
                    return (anchorFrame + (now - anchorNanos) * r).toLong()
                }

                if (count >= 8) {
                    // A jump that persists (not a stray reading): start the line again.
                    val residualMs = (ts.frame - (anchorFrame + (ts.nanoTime - anchorNanos) * r)) / sinkRate * 1000
                    outliers = if (abs(residualMs) > 30) outliers + 1 else 0
                    if (outliers >= 4) { count = 0; head = 0; outliers = 0; log("device timing jumped: re-measuring") }
                }
                frames[head] = ts.frame; nanos[head] = ts.nanoTime
                head = (head + 1) % cap
                if (count < cap) count++
                // Use the last 3 s (or what we have).
                var n = 0
                for (i in 0 until count) {
                    val k = (head - 1 - i + cap) % cap
                    if (ts.nanoTime - nanos[k] > 3_000_000_000L) break
                    scratch[n++] = frames[k] - (nanos[k] - ts.nanoTime) * r
                    spanNanos = ts.nanoTime - nanos[k]
                }
                used = n
                newReading = true
                java.util.Arrays.sort(scratch, 0, n)
                anchorFrame = if (n % 2 == 1) scratch[n / 2] else (scratch[n / 2 - 1] + scratch[n / 2]) / 2
                anchorNanos = ts.nanoTime
                if (n >= 4) {
                    for (i in 0 until n) scratch[i] = abs(scratch[i] - anchorFrame)
                    java.util.Arrays.sort(scratch, 0, n)
                    timingJitterMs = 1.4826 * scratch[n / 2] / sinkRate * 1000
                }
            }
            return (anchorFrame + (now - anchorNanos) * r).toLong()
        }
    }

    private fun segAt(frame: Long): Seg? {
        var found: Seg? = null
        for (s in segs) { if (s.outStart <= frame) found = s else break }
        return found
    }

    private fun mediaAt(seg: Seg, frame: Long) = seg.mediaStart + (frame - seg.outStart) * seg.ratio

    private fun elapsedMsLocked(now: Long): Long {
        // With a hold, what LMS should see is what we'll play that much later (past the write
        // head that's the current segment carried on, which is right while playing).
        val p = presentedLocked(now) + if (sinkRate == 0) 0 else holdMs * sinkRate / 1000
        val seg = segAt(p) ?: return 0
        val t = seg.track ?: return 0
        if (t.rate == 0 || t.cancelled) return 0
        return (mediaAt(seg, p) * 1000 / t.rate).toLong()
    }

    /** Record that output from [outStart] is [track] media from [mediaStart] at [ratio]. Lock held. */
    private fun addSeg(outStart: Long, track: Track?, mediaStart: Double, ratio: Double) {
        val last = segs.lastOrNull()
        if (last != null && last.track === track && last.ratio == ratio &&
            abs(mediaAt(last, outStart) - mediaStart) < 1e-6) return
        if (last != null && last.outStart == outStart) segs.removeLast()
        segs.addLast(Seg(outStart, track, mediaStart, ratio))
    }

    /** Track and media position at the write head. Lock held. */
    private fun headMedia(): Pair<Track?, Double> {
        val last = segs.lastOrNull() ?: return null to 0.0
        return last.track to mediaAt(last, written)
    }

    private fun needOutput() =
        chunks.isNotEmpty() && mode != Mode.STOPPED && mode != Mode.PAUSED ||
            mode == Mode.START_AT || mode == Mode.PLAYING && tracks.isNotEmpty()

    private val clock = DriftMeter()

    private fun outputLoop() {
        runCatching(onOutputThread)
        var buf = FloatArray(2 * 4800)
        while (running) {
            try {
                var openRate = 0
                synchronized(lock) {
                    while (running && sinkRate == 0 && !needOutput()) lock.wait(500)
                    if (!running) return
                    if (sinkRate == 0) openRate = chunks.firstOrNull()?.track?.rate?.takeIf { it > 0 } ?: lastRate
                }
                if (openRate != 0) {
                    sink.open(openRate)
                    synchronized(lock) {
                        val (t, m) = headMedia()
                        sinkRate = openRate; lastRate = openRate
                        resetTimeline(t, m)
                        tsValidAfter = SysClock.nanoTime(); timing.reset()
                        idleSinceNanos = SysClock.nanoTime()
                        fresh = true
                    }
                    log("output open at $openRate Hz")
                }
                val doFlush = synchronized(lock) { flushRequested.also { flushRequested = false } }
                if (doFlush) {
                    sink.flush()
                    synchronized(lock) {
                        resetTimeline(null, 0.0)
                        tsValidAfter = SysClock.nanoTime(); timing.reset()
                        fresh = true
                    }
                }

                // Fresh device: wait while there's nothing to play, then start feeding it with
                // a bigger first block (media if we're playing, else silence) so it never runs
                // dry while this thread gets going (it writes 5 ms at a time after this).
                var firstBlock = 0
                val hold = synchronized(lock) {
                    when {
                        flushRequested -> true
                        !fresh || sinkRate == 0 -> false
                        mode == Mode.STOPPED || mode == Mode.WAIT_THRESHOLD ||
                            // LMS's threshold counts bytes received; the decoder may not have handed over
                            // enough audio yet, and starting short would put a gap right at the start.
                            mode == Mode.PLAYING && bufferedFrames < sinkRate.toLong() * maxQueuedMs / 1000 &&
                            tracks.any { !it.complete } -> { lock.wait(20); true }
                        else -> {
                            fresh = false
                            feedStartNanos = SysClock.nanoTime()
                            exactAfterMs = -1
                            roughWarned = false
                            firstBlock = sinkRate * maxQueuedMs / 2000
                            false
                        }
                    }
                }
                if (hold) { maybeIdleClose(); continue }
                if (firstBlock > 0) clock.restart(sinkRate, breaks())

                // Keep at most maxQueuedMs in the device's buffer (but always enough for it to start).
                // Measured from its play head, not from what's heard: on a TV the DAC can be 100+ ms
                // behind the head, and pacing on that would starve the device's buffer.
                val aheadMs = synchronized(lock) {
                    if (sinkRate == 0) 0 else {
                        val limit = maxOf(maxQueuedMs.toLong(), (sink.startThresholdFrames + sinkRate / 50L) * 1000 / sinkRate)
                        val taken = sink.headPosition() ?: presentedLocked(SysClock.nanoTime())
                        ((written - taken) * 1000 / sinkRate - limit).toInt()
                    }
                }
                if (aheadMs > 0) {
                    events()
                    clock.sample(sink.timestamp(), breaks())
                    Thread.sleep(aheadMs.coerceIn(1, 10).toLong())
                    continue
                }

                var reopen = 0
                var frames: Int
                synchronized(lock) {
                    val want = if (firstBlock > 0) firstBlock else (sinkRate / 200).coerceAtLeast(32)   // 5 ms
                    if (buf.size < want * 2) buf = FloatArray(want * 2)
                    frames = fill(buf, want)
                    if (frames < 0) { reopen = -frames; frames = 0 }
                }
                if (reopen != 0) {
                    // The next track has another sample rate: let what's queued play out, then reopen.
                    log("sample rate change to $reopen Hz")
                    waitDrained()
                    sink.close()
                    synchronized(lock) {
                        val (t, m) = headMedia()
                        sinkRate = 0
                        resetTimeline(t, m)
                    }
                    continue
                }
                if (frames > 0) {
                    sink.write(buf, frames)
                    synchronized(lock) { if (!flushRequested) written += frames }
                }
                events()
                clock.sample(sink.timestamp(), breaks())
                reportUnderruns()
                maybeIdleClose()
            } catch (e: InterruptedException) {
                if (!running) return
            } catch (e: Exception) {
                log("output error: $e")
                runCatching { Thread.sleep(100) }
            }
        }
    }

    /**
     * Fill [buf] with up to [want] frames and record what they are on the timeline.
     * Returns frames to write, or -rate if the sink must be reopened at a new rate first. Lock held.
     */
    private fun fill(buf: FloatArray, want: Int): Int {
        val (headTrack, headPos) = headMedia()
        fun silence(): Int {
            java.util.Arrays.fill(buf, 0, want * 2, 0f)
            addSeg(written, headTrack, headPos, 0.0)
            return want
        }
        when (mode) {
            Mode.STOPPED, Mode.PAUSED, Mode.WAIT_START, Mode.WAIT_THRESHOLD -> return silence()
            Mode.START_AT -> {
                if (chunks.isEmpty()) return silence()
                // Silence until the first sample lands exactly on startAtNanos (+ our hold).
                val now = SysClock.nanoTime()
                val target = startAtNanos + holdMs * 1_000_000L
                val headTime = now + (written - presentedLocked(now)) * 1_000_000_000L / sinkRate
                val gapFrames = (target - headTime) * sinkRate / 1_000_000_000L
                if (gapFrames >= want) return silence()
                mode = Mode.PLAYING
                syncedStartNow()
                if (gapFrames > 0) pendingSilence += gapFrames
                else if (gapFrames < 0) pendingSkip += -gapFrames   // late: catch up
                // Timing still rough (device has no timestamp yet): check the start once it has.
                // Check the start again once timing is known precisely (fixes a start made on
                // rough or not-yet-steady timing).
                startCheck = (written + gapFrames) to target
                log("start-at: ${gapFrames * 1000 / sinkRate} ms of lead-in" + if (presentedExact) "" else " (rough timing: no device timestamp yet)")
            }
            else -> {}
        }
        // PLAYING
        var n = 0
        var outPos = written
        if (pendingSilence > 0) {
            val s = minOf(pendingSilence, want.toLong()).toInt()
            java.util.Arrays.fill(buf, 0, s * 2, 0f)
            addSeg(outPos, headTrack, headPos, 0.0)
            pendingSilence -= s
            n += s; outPos += s
            if (n == want) return n
        }
        // Drop frames for skip-ahead.
        while (pendingSkip > 0) {
            val c = chunks.firstOrNull() ?: break
            val d = minOf(pendingSkip, c.left.toLong()).toInt()
            c.pos += d; pendingSkip -= d; bufferedFrames -= d
            if (c.left == 0) chunks.removeFirst()
        }
        if (pendingSkip > 0 && chunks.isEmpty() && tracks.all { it.complete }) pendingSkip = 0

        // Media. Drift correction drops (+) or repeats (-) a single frame now and then.
        val corr = correctionPpm
        while (n < want) {
            val c = chunks.firstOrNull() ?: break
            val t = c.track
            if (t.rate != sinkRate) {
                if (n > 0) break
                return -t.rate
            }
            val room = want - n
            var take = minOf(room, c.left)
            var outN = take
            val maxAdj = maxOf(1, take / 1000)   // up to ~1000 ppm
            val adj = driftAcc.toLong().coerceIn(-maxAdj.toLong(), maxAdj.toLong()).toInt()
            if (adj != 0 && take + adj in 1..c.left && take >= 2) {
                take += adj     // +: extra media frames squeezed in (drop); -: repeated
            }
            var slew = 0.0
            if (slewFrames != 0.0) {
                val maxStep = outN * SLEW_PPM * 1e-6
                slew = slewFrames.coerceIn(-maxStep, maxStep)
                slewFrames -= slew
            }
            driftAcc += outN * corr * 1e-6 + slew - (take - outN)
            addSeg(outPos, t, c.mediaFrame + c.pos.toDouble(), take.toDouble() / outN)
            val g = t.gain
            val gl = gainL * g
            val gr = gainR * g
            val src = c.data
            if (outN == take) {
                var s = c.pos * 2
                var d = n * 2
                for (i in 0 until outN) {
                    buf[d] = src[s] * gl; buf[d + 1] = src[s + 1] * gr
                    s += 2; d += 2
                }
            } else {
                for (f in 0 until outN) {
                    val sf = c.pos + (f.toLong() * take / outN).toInt()
                    buf[(n + f) * 2] = src[sf * 2] * gl
                    buf[(n + f) * 2 + 1] = src[sf * 2 + 1] * gr
                }
            }
            if (calibration) syncCheckBeeps(buf, n, outN, c.mediaFrame + c.pos, take, t.rate, gl, gr)
            c.pos += take; bufferedFrames -= take
            n += outN; outPos += outN
            endOfMediaOut = null
            if (c.left == 0) chunks.removeFirst()
        }
        if (n < want) {
            // Out of audio: pad with silence.
            val last = segs.lastOrNull()
            val tt = last?.track ?: headTrack
            val tp = if (last != null) mediaAt(last, outPos) else headPos
            java.util.Arrays.fill(buf, n * 2, want * 2, 0f)
            val newest = tracks.lastOrNull()
            if (newest == null || newest.complete && chunks.isEmpty()) {
                // Everything LMS sent has been written: the end is at outPos.
                if (endOfMediaOut == null) endOfMediaOut = outPos
            } else if (!underrunSent && n == 0 && reportedTrack != null) {
                underrunSent = true
                log("output underrun (waiting for network)")
                emit(StatEvent.OutputUnderrun)
            }
            addSeg(outPos, tt, tp, 0.0)
            n = want
        } else underrunSent = false
        return n
    }

    /** Sync check: replace the audio with a 4 ms 1250 Hz beep at each whole second of media. */
    private fun syncCheckBeeps(buf: FloatArray, at: Int, outN: Int, media0: Long, take: Int, rate: Int,
                               gl: Float, gr: Float) {
        val len = rate * BEEP_MS / 1000
        for (f in 0 until outN) {
            val x = (media0 + f.toLong() * take / outN) % rate
            val v = if (x < len) {
                val w = 0.5 * (1 - cos(2 * PI * x / len))
                (BEEP_LEVEL * w * sin(2 * PI * BEEP_HZ * x / rate)).toFloat()
            } else 0f
            buf[(at + f) * 2] = v * gl; buf[(at + f) * 2 + 1] = v * gr
        }
    }

    /** Wait until everything written has been heard. */
    private fun waitDrained() {
        val deadline = SysClock.nanoTime() + 2_000_000_000L
        while (running && SysClock.nanoTime() < deadline) {
            val leftNanos = synchronized(lock) {
                if (sinkRate == 0) 0L else (written - presentedLocked(SysClock.nanoTime())) * 1_000_000_000L / sinkRate
            }
            if (leftNanos <= 0) return
            // Wake right at the end (the gap between the two rates is this wait's overshoot).
            java.util.concurrent.locks.LockSupport.parkNanos(minOf(leftNanos, 5_000_000L))
        }
    }

    /** STMs when a new track reaches the DAC; STMu when the last one has finished. */
    private fun events() {
        synchronized(lock) {
            if (flushRequested || sinkRate == 0) return
            val now = SysClock.nanoTime()
            val p = presentedLocked(now)
            val seg = segAt(p)
            val t = seg?.track
            if (t != null && !t.cancelled && seg.ratio > 0 && t !== reportedTrack && p > 0) {
                reportedTrack = t
                while (tracks.isNotEmpty() && tracks.first() !== t) tracks.removeFirst()
                log("track $t started")
                emit(StatEvent.Started)
            }
            val end = endOfMediaOut
            if (mode == Mode.PLAYING && end != null && p >= end) {
                endOfMediaOut = null
                tracks.clear()
                mode = Mode.STOPPED
                log("playback ended")
                emit(StatEvent.Underrun)
            }
            if (!presentedExact && !roughWarned && !fresh && now - feedStartNanos > 3_000_000_000L) {
                roughWarned = true
                log("the audio device gives no timestamps: timing (and sync) will only be approximate")
            }
            val st = stmlTrack
            if (st != null) {
                if (st.cancelled || mode != Mode.WAIT_START || st !== tracks.firstOrNull()) stmlTrack = null
                else if (!fresh && (presentedExact || now - feedStartNanos > STML_WAIT_MS * 1_000_000L)) {
                    stmlTrack = null
                    log("ready for synced start: device timing ${if (presentedExact) "exact" else "still rough"} after ${(now - feedStartNanos) / 1_000_000} ms")
                    emit(StatEvent.BufferThreshold, st.epoch)
                }
            }
            // A start made while timing was rough: now that it's exact, fix any error.
            val sc = startCheck
            if (sc != null && now - sc.second > 10_000_000_000L) startCheck = null
            else if (sc != null && presentedExact && timing.precise && mode == Mode.PLAYING && p > sc.first) {
                startCheck = null
                val heardAt = now + (sc.first - p) * 1e9 / sinkRate
                val errMs = (heardAt - sc.second) / 1e6
                if (abs(errMs) in 1.0..500.0) {
                    val frames = (abs(errMs) * sinkRate / 1000).roundToLong()
                    if (errMs > 0) pendingSkip += frames else pendingSilence += frames
                    log("start was ${if (errMs > 0) "late" else "early"} by ${"%.1f".format(abs(errMs))} ms: corrected")
                }
            }
            while (segs.size > 2 && segs.elementAt(1).outStart <= p) segs.removeFirst()
        }
    }

    private var underrunsSeen = 0
    private var underrunLogNanos = 0L

    /** Logs (at most every 5 s) when the device ran dry: a glitch the listener heard. */
    private fun reportUnderruns() {
        val u = sink.underruns
        if (u == underrunsSeen) return
        val now = SysClock.nanoTime()
        if (now - underrunLogNanos < 5_000_000_000L) return
        log("audio device ran dry ${u - underrunsSeen} time(s) (total $u)")
        underrunsSeen = u
        underrunLogNanos = now
    }

    private fun maybeIdleClose() {
        synchronized(lock) {
            val idle = mode == Mode.STOPPED || mode == Mode.PAUSED
            val now = SysClock.nanoTime()
            if (!idle) { idleSinceNanos = now; return }
            if (sinkRate != 0 && now - idleSinceNanos > IDLE_CLOSE_NANOS) {
                val (t, m) = headMedia()
                sink.close()
                sinkRate = 0
                resetTimeline(t, m)
                log("output closed (idle)")
            }
        }
    }

    /**
     * Measures the DAC clock against System.nanoTime from sink timestamps and turns it into
     * [correctionPpm]. Each sink session (device start to the next flush/reopen) is a line of
     * (time, media position) points; the slope is fitted over all sessions at once (pooled least
     * squares), so timestamp jitter and frequent restarts (seeks, track skips) average out.
     * A new value is only used once its standard error is small, so a noisy device can't
     * make things worse. Output thread only.
     */
    private inner class DriftMeter {
        private var rate = 0
        private var sessionStart = 0L
        private var underruns = 0
        private var lastNanos = Long.MIN_VALUE
        // Current session sums: t = seconds since its first point, z = media seconds since then
        // minus t (the clock error so far: small, so the sums keep their precision).
        private var n = 0; private var st = 0.0; private var sz = 0.0
        private var stt = 0.0; private var stz = 0.0; private var szz = 0.0
        private var t0 = 0L; private var y0 = 0L
        private var span = 0.0
        // Finished sessions (centred sums).
        private var accTT = 0.0; private var accTZ = 0.0; private var accZZ = 0.0
        private var accSpan = 0.0; private var accN = 0.0; private var accSessions = 0.0
        private var lastPublish = 0L
        private var lastSave = 0L

        private fun cTT() = if (n < 2) 0.0 else stt - st * st / n
        private fun cTZ() = if (n < 2) 0.0 else stz - st * sz / n
        private fun cZZ() = if (n < 2) 0.0 else szz - sz * sz / n

        private fun clearSession() {
            n = 0; st = 0.0; sz = 0.0; stt = 0.0; stz = 0.0; szz = 0.0; span = 0.0
            lastNanos = Long.MIN_VALUE
            sessionStart = SysClock.nanoTime()
        }

        fun restart(rate: Int, underruns: Int) {
            if (span >= 1.0 && n >= 3) {
                accTT += cTT(); accTZ += cTZ(); accZZ += cZZ()
                accSpan += span; accN += n; accSessions += 1
            }
            clearSession()
            this.rate = rate
            this.underruns = underruns
        }

        fun sample(ts: SinkTimestamp?, underruns: Int) {
            if (ts == null || !ts.exact || rate == 0) return
            if (underruns != this.underruns) {
                // The device ran dry: frames stalled while time went on. Throw this session away.
                this.underruns = underruns
                clearSession()
                return
            }
            if (ts.nanoTime - sessionStart < 1_000_000_000L) return   // let the device settle
            if (ts.nanoTime == lastNanos) return                        // same reading as before
            lastNanos = ts.nanoTime
            if (n == 0) { t0 = ts.nanoTime; y0 = ts.frame }
            val t = (ts.nanoTime - t0) / 1e9
            val z = (ts.frame - y0).toDouble() / rate - t
            n++; st += t; sz += z; stt += t * t; stz += t * z; szz += z * z
            span = t
            val total = accSpan + span
            val now = SysClock.nanoTime()
            if (total < 10 || now - lastPublish < 5_000_000_000L) return
            lastPublish = now
            val sxx = accTT + cTT()
            val dof = accN + n - accSessions - 2
            if (sxx <= 0 || dof < 10) return
            val sxz = accTZ + cTZ()
            val slope = sxz / sxx
            val rss = (accZZ + cZZ() - slope * sxz).coerceAtLeast(0.0)
            val ppm = slope * 1e6
            val se = sqrt(rss / dof / sxx) * 1e6
            clockSePpm = se
            if (total >= 20 && se <= MAX_CLOCK_SE_PPM) {
                clockPpm = ppm
                applyCorrection()
                if (now - lastSave > 60_000_000_000L) {
                    lastSave = now
                    log("audio clock ${"%+.1f".format(ppm)} ppm (+/-${"%.1f".format(se)}) vs system clock over ${total.roundToLong()} s")
                    onClockLearned?.invoke(ppm)
                }
            } else if (now - lastSave > 60_000_000_000L) {
                lastSave = now
                log("audio clock ${"%+.1f".format(ppm)} ppm (+/-${"%.1f".format(se)}) over ${total.roundToLong()} s: not sure enough yet to use")
            }
            if (total > 1800) {   // forget slowly so a long-running TV tracks temperature changes
                accTT *= 0.5; accTZ *= 0.5; accZZ *= 0.5; accSpan *= 0.5; accN *= 0.5; accSessions *= 0.5
                if (span > 900) restart(rate, underruns)
            }
        }
    }

    // Last, so the output thread only starts once everything above is initialised.
    init { outThread.start() }

    companion object {
        const val MAX_BUFFER_SECONDS = 15
        const val MAX_CORRECTION = 2000.0
        /** How fast drift found by [setSystemClock] is eased out (ppm): 10 ms takes a minute. */
        const val SLEW_PPM = 150.0
        /** A clock measurement is used once its standard error is below this. */
        const val MAX_CLOCK_SE_PPM = 10.0
        /** Longest we hold back STMl waiting for exact device timing. */
        const val STML_WAIT_MS = 1500L
        /** Start once this much audio is buffered if it's arriving fast (see push). */
        const val EARLY_START_MS = 500
        /** Sync check beep: this player's (the track's beep is the same shape at 5000 Hz). */
        const val BEEP_MS = 4
        const val BEEP_HZ = 1250.0
        const val BEEP_LEVEL = 0.7
        private const val IDLE_CLOSE_NANOS = 60_000_000_000L
    }
}

/** Counts bytes as they're read. */
private class CountingStream(private val inner: InputStream, private val onRead: (Int) -> Unit) : InputStream() {
    override fun read(): Int = inner.read().also { if (it >= 0) onRead(1) }
    override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len).also { if (it > 0) onRead(it) }
    override fun available() = inner.available()
    override fun close() = inner.close()
}

/** Strips SHOUTcast/Icecast in-band metadata (every [metaInt] bytes) and hands it to [onMeta]. */
class IcyStream(private val inner: InputStream, private val metaInt: Int, private val onMeta: (ByteArray) -> Unit) : InputStream() {
    private var untilMeta = metaInt
    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xff
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (untilMeta == 0) {
            val n = inner.read()
            if (n < 0) return -1
            if (n > 0) {
                val meta = ByteArray(n * 16)
                if (readFully(inner, meta, 0, meta.size) < meta.size) return -1
                runCatching { onMeta(meta) }
            }
            untilMeta = metaInt
        }
        val r = inner.read(b, off, minOf(len, untilMeta))
        if (r > 0) untilMeta -= r
        return r
    }
    override fun available() = minOf(inner.available(), untilMeta)
    override fun close() = inner.close()
}
