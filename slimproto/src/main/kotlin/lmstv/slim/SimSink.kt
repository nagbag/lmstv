package lmstv.slim

/**
 * A software "DAC" for tests and the desktop player: consumes frames in real time from
 * System.nanoTime, optionally with a clock error ([driftPpm]), and remembers everything that
 * was actually "heard" so tests can check exactly when each sample came out.
 *
 * Frames are indexed over the whole life of the sink ("abs" frames, across flushes and reopens).
 * The DAC timeline is a list of anchors: abs frame F was heard at nanoTime T, later frames follow
 * at the DAC rate until the next anchor (a reopen, or running dry).
 */
class SimSink(
    private val driftPpm: Double = 0.0,
    private val bufferMs: Int = 200,
    /** Keep what was heard (stereo float) for analysis. */
    private val capture: Boolean = true,
    /** Like Android's AudioTrack: don't start playing until this much is queued. */
    private val startThresholdMs: Int = 0,
    /** Like AudioTrack.getTimestamp: no real timestamp for this long after a start, only a rough play head. */
    private val timestampDelayMs: Int = 0,
    /**
     * Latency after the "play head" (mixer, HAL): the head runs this far ahead of the DAC. If the
     * head finds our buffer empty, a real device plays silence: counted in [underruns].
     */
    private val downstreamMs: Int = 0,
    /** Real timestamps only update this often (ms) ... */
    private val timestampUpdateMs: Int = 0,
    /** ... with this much random error (ms) in their time. */
    private val timestampJitterMs: Double = 0.0,
) : AudioSink {
    private val rnd = java.util.Random(42)
    private var startedAt = 0L
    private var lastTs: SinkTimestamp? = null

    private class Anchor(val frame: Long, val nanos: Long, val dacRate: Double)

    private val lock = Object()
    @Volatile var rate = 0; private set
    private var dacRate = 0.0              // frames per second of nanoTime, with drift
    private val anchors = ArrayList<Anchor>()
    private var dry = true                 // DAC is waiting for data; next write re-anchors
    private var fresh = true               // just opened/flushed: running dry isn't an underrun
    private var absWritten = 0L
    private var absBase = 0L               // abs frame that counts as 0 since the last open/flush
    private var played = 0L
    private var _underruns = 0
    private var heard = FloatArray(0)      // interleaved stereo, abs frame index
    private val clickFrames = ArrayList<Long>()   // abs frames where a click (|x| > clickThreshold) starts
    private var lastLoud = Long.MIN_VALUE / 2
    private var starved = false
    @Volatile var clickThreshold = 0.45f

    override val latencyFrames: Int get() = rate * bufferMs / 1000
    override val startThresholdFrames: Int get() = rate * startThresholdMs / 1000
    override val underruns: Int get() = synchronized(lock) { _underruns }
    @Volatile override var routeChanges = 0; private set

    /**
     * Like moving Android's output to a device with [extraMs] more latency (phone speaker to
     * Bluetooth): from now on everything is heard that much later.
     */
    fun reroute(extraMs: Int) {
        require(extraMs >= 0)
        synchronized(lock) {
            val now = SysClock.nanoTime()
            advance(now)
            if (!dry) anchors += Anchor(played, now + extraMs * 1_000_000L, dacRate)
            routeChanges++
        }
    }

    override fun open(rate: Int) {
        synchronized(lock) {
            this.rate = rate
            dacRate = rate * (1 + driftPpm * 1e-6)
            played = absWritten
            absBase = absWritten
            dry = true; fresh = true
        }
    }

    /** Advance the DAC to [now]. Lock held. */
    private fun advance(now: Long) {
        if (dry || anchors.isEmpty()) return
        val a = anchors.last()
        if (now < a.nanos) return          // rerouted: nothing heard until the new device starts
        val due = a.frame + ((now - a.nanos) / 1e9 * a.dacRate).toLong()
        if (due >= absWritten) {
            played = absWritten
            dry = true
            if (!fresh && due - absWritten > rate / 1000) _underruns++
        } else {
            if (due > played) played = due
            // The head (mixer) reads downstreamMs ahead of the DAC. Ignore the start-up, where
            // a real device wouldn't have reached the DAC yet.
            val ds = rate.toLong() * downstreamMs / 1000
            if (ds > 0 && now - a.nanos > 2_000_000L * downstreamMs) {
                if (played + ds > absWritten + rate / 1000) { if (!starved) { starved = true; _underruns++ } }
                else starved = false
            }
        }
    }

    override fun headPosition(): Long? = synchronized(lock) {
        if (rate == 0) return null
        advance(SysClock.nanoTime())
        val head = if (dry) played else minOf(played + rate.toLong() * downstreamMs / 1000, absWritten)
        head - absBase
    }

    override fun write(buf: FloatArray, frames: Int) {
        while (true) {
            synchronized(lock) {
                val now = SysClock.nanoTime()
                advance(now)
                if (rate == 0 || absWritten - played + frames <= rate.toLong() * bufferMs / 1000) {
                    if (dry && (!fresh || absWritten + frames - played >= startThresholdFrames)) {
                        // Data again (and enough to start): the DAC picks up from here, now.
                        anchors += Anchor(played, now, dacRate)
                        dry = false
                        if (fresh) { startedAt = now; lastTs = null }
                        fresh = false
                    }
                    if (!dry) fresh = false
                    val gap = rate / 10   // clicks at least 100 ms apart
                    for (f in 0 until frames) {
                        if (kotlin.math.abs(buf[f * 2]) > clickThreshold) {
                            val k = absWritten + f
                            if (k - lastLoud > gap) clickFrames += k
                            lastLoud = k
                        }
                    }
                    if (capture) {
                        val need = ((absWritten + frames) * 2).toInt()
                        if (heard.size < need) heard = heard.copyOf(maxOf(need, heard.size * 2, 1 shl 20))
                        System.arraycopy(buf, 0, heard, (absWritten * 2).toInt(), frames * 2)
                    }
                    absWritten += frames
                    return
                }
            }
            Thread.sleep(1)
        }
    }

    override fun timestamp(): SinkTimestamp? = synchronized(lock) {
        if (rate == 0) return null
        val now = SysClock.nanoTime()
        advance(now)
        if (anchors.isEmpty() || fresh) {
            return if (timestampDelayMs > 0) SinkTimestamp(0, now, exact = false) else null
        }
        if (now - startedAt < timestampDelayMs * 1_000_000L) {
            val head = (played + rate * downstreamMs / 1000).coerceAtMost(absWritten)
            return SinkTimestamp(head - absBase, now, exact = false)
        }
        if (timestampUpdateMs <= 0) return SinkTimestamp(played - absBase, now)
        val last = lastTs
        if (last != null && now - last.nanoTime < timestampUpdateMs * 1_000_000L) return last
        val j = (rnd.nextGaussian() * timestampJitterMs * 1_000_000).toLong()
        SinkTimestamp(played - absBase, now + j).also { lastTs = it }
    }

    override fun flush() {
        synchronized(lock) {
            advance(SysClock.nanoTime())
            // Unplayed frames are dropped: the DAC carries on with whatever comes next.
            absWritten = played
            dropClicksFrom(played)
            absBase = played
            dry = true; fresh = true
        }
    }

    override fun close() {
        synchronized(lock) {
            advance(SysClock.nanoTime())
            absWritten = played
            dropClicksFrom(played)
            rate = 0
            dry = true; fresh = true
        }
    }

    /** What has been heard so far: interleaved stereo by abs frame. */
    fun heard(): FloatArray = synchronized(lock) {
        advance(SysClock.nanoTime())
        heard.copyOf((played * 2).toInt())
    }

    private fun dropClicksFrom(frame: Long) { while (clickFrames.isNotEmpty() && clickFrames.last() >= frame) clickFrames.removeAt(clickFrames.size - 1) }

    /** Times (nanoTime) of the clicks heard so far (found while writing, so no capture needed). */
    fun heardClickTimes(): List<Long> = synchronized(lock) {
        advance(SysClock.nanoTime())
        clickFrames.filter { it < played }.map { timeOfLocked(it) }
    }

    /** Debug: where the DAC timeline was (re)started: abs frame @ nanoTime. */
    fun anchorsDebug(): List<String> = synchronized(lock) { anchors.map { "${it.frame}@${it.nanos / 1_000_000}" } }

    /** Abs frame heard at nanoTime [t] (only for times already past or within the current anchor). */
    fun frameAt(t: Long): Long = synchronized(lock) {
        var a = anchors.first()
        var next: Anchor? = null
        for (x in anchors) if (x.nanos <= t) a = x else { next = x; break }
        val f = a.frame + ((t - a.nanos) / 1e9 * a.dacRate).toLong()
        if (next != null) minOf(f, next.frame) else f
    }

    /** nanoTime when abs frame [k] was heard. */
    fun timeOf(k: Long): Long = synchronized(lock) { timeOfLocked(k) }

    private fun timeOfLocked(k: Long): Long {
        var a = anchors.first()
        for (x in anchors) if (x.frame <= k) a = x else break
        return a.nanos + ((k - a.frame) / a.dacRate * 1e9).toLong()
    }

    /** Times (nanoTime) of clicks: samples above [threshold] at least [gapMs] apart. */
    fun clickTimes(threshold: Float = 0.5f, gapMs: Int = 50): List<Long> {
        val h = heard()
        val out = ArrayList<Long>()
        var last = -1L
        val gap = rate.coerceAtLeast(44100) * gapMs / 1000L
        val n = h.size / 2
        for (f in 0 until n) {
            if (kotlin.math.abs(h[f * 2]) > threshold) {
                if (last < 0 || f - last > gap) out += timeOf(f.toLong())
                last = f.toLong()
            }
        }
        return out
    }
}
