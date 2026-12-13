package lmstv.slim

import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * End-to-end timing tests of the engine against a fake stream server and a simulated DAC.
 * The test audio is a click every 0.5 s on an "album" timeline that runs across tracks, so
 * gaps, skips and timing errors show up as click intervals that aren't exactly 500 ms.
 */
open class EngineTest {
    /** The DAC the tests run against. */
    open fun newSink(driftPpm: Double = 0.0): SimSink = SimSink(driftPpm = driftPpm)
    /** Allowed timing error (ms) for start-at/elapsed; looser for the Android-like sink. */
    open val tolMs = 0.5
    open val driftTolPpm = 20.0
    /** How long the sink gives only rough timing after a start. */
    open val roughMs = 0
    /** Extra time noisy timestamps need before the engine trusts them. */
    open val settleMs = 0
    /** How long the clock-lock test plays (noisier timestamps need longer to measure). */
    open val clockTestSeconds = 34

    private val server = FakeStreamServer()
    private val engines = mutableListOf<PcmEngine>()

    @AfterTest fun tearDown() { engines.forEach { it.close() }; server.close() }

    private class Ev(val ev: StatEvent, val nanos: Long)

    private fun engine(sink: AudioSink, events: MutableList<Ev>, onEvent: (StatEvent) -> Unit = {}): PcmEngine {
        val e = PcmEngine(sink, log = { println("[engine] $it") })
        e.listener = { ev -> events += Ev(ev, System.nanoTime()); onEvent(ev) }
        engines += e
        return e
    }

    private fun strm(path: String, autostart: Char = '1', rate: Int = 44100, format: Char = 'p', bits: Int = 16, thresholdKb: Int = 64) = Strm(
        command = 's', autostart = autostart, format = format,
        pcmSampleSize = when (bits) { 8 -> '0'; 16 -> '1'; 24 -> '2'; else -> '3' },
        pcmSampleRate = when (rate) { 44100 -> '3'; 48000 -> '4'; 96000 -> '9'; else -> '?' },
        pcmChannels = '2', pcmEndian = '1', threshold = thresholdKb,
        replayGain = 0, serverPort = server.port, serverIp = 0,
        request = "GET $path HTTP/1.0\r\n\r\n",
    )

    private fun waitFor(events: List<Ev>, ev: StatEvent, count: Int = 1, timeoutMs: Long = 20_000): Ev {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val l = events.filter { it.ev == ev }
            if (l.size >= count) return l[count - 1]
            Thread.sleep(5)
        }
        fail("timed out waiting for ${ev.code} #$count; got ${events.map { it.ev.code }}")
    }

    private fun ms(nanos: Long) = nanos / 1e6
    private fun intervalsMs(t: List<Long>) = t.zipWithNext { a, b -> (b - a) / 1e6 }

    // -----------------------------------------------------------------------------------

    @Test fun gaplessAcrossTracks() {
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val a = FakeStreamServer.pcmPath(albumOffset = 0, frames = (3.3 * 44100).toInt())
        val b = FakeStreamServer.pcmPath(albumOffset = (3.3 * 44100).toInt(), frames = (2.2 * 44100).toInt())
        var e: PcmEngine? = null
        var sentB = false
        e = engine(sink, events) { ev ->
            // LMS sends the next track as soon as the decoder is done with the current one.
            if (ev == StatEvent.DecoderReady && !sentB) { sentB = true; e!!.start(strm(b), "127.0.0.1", server.port) }
        }
        e.start(strm(a), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Underrun, timeoutMs = 15_000)

        val clicks = sink.clickTimes()
        println("underruns ${sink.underruns}, anchors ${sink.anchorsDebug()}, clicks ${clicks.map { it / 1_000_000 }}")
        assertEquals(11, clicks.size, "clicks heard (5.5 s of audio, one every 0.5 s)")
        val iv = intervalsMs(clicks)
        println("gapless intervals: ${iv.map { "%.3f".format(it) }}")
        iv.forEach { assertTrue(abs(it - 500.0) < 0.05, "interval $it ms (gap or overlap at a track change?)") }

        // STMs for each track, close to when its first sample was heard.
        val started = events.filter { it.ev == StatEvent.Started }
        assertEquals(2, started.size, "one STMs per track")
        val bFirstHeard = clicks[0] + (3.3 * 1e9).toLong()   // album time 3.3 s
        val lag = ms(started[1].nanos - bFirstHeard)
        println("STMs for track 2: ${"%.1f".format(lag)} ms after its first sample was heard")
        assertTrue(lag in -1.0..30.0, "STMs lag $lag ms")
        val decoded = events.filter { it.ev == StatEvent.DecoderReady }
        assertEquals(2, decoded.size)
    }

    @Test fun elapsedIsExact() {
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 5 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started)
        Thread.sleep(settleMs.toLong())
        val samples = ArrayList<Pair<Long, Long>>()   // (nanoTime, elapsedMs)
        repeat(30) {
            Thread.sleep(97)
            val t0 = System.nanoTime()
            val s = e.snapshot()
            val t1 = System.nanoTime()
            if (s.elapsedMs != 0L) samples += (t0 + t1) / 2 to s.elapsedMs   // 0 = "not known yet"
        }
        println("elapsed known in ${samples.size} of 30 samples")
        assertTrue(samples.size >= 24, "elapsed known most of the time")
        val clicks = sink.clickTimes()
        val t0 = clicks[0]   // media time 0 heard at t0
        var worst = 0.0
        for ((t, el) in samples) {
            val truth = ms(t - t0)
            worst = maxOf(worst, abs(el - truth))
        }
        println("elapsed worst error: ${"%.2f".format(worst)} ms")
        assertTrue(worst < 1.5 + tolMs, "elapsed off by $worst ms")
    }

    /** Output moves to a device with 150 ms more latency (e.g. Bluetooth): elapsed follows. */
    @Test fun routeChangeRemeasures() {
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 9 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started)
        Thread.sleep(settleMs + 1500L)
        val tr = System.nanoTime()
        sink.reroute(150)
        val samples = ArrayList<Pair<Long, Long>>()
        repeat(70) {
            Thread.sleep(43)
            val t0 = System.nanoTime()
            val s = e.snapshot()
            val t1 = System.nanoTime()
            samples += (t0 + t1) / 2 to s.elapsedMs
        }
        // Truth: the frame the DAC had reached at each moment, counted from the first click (media 0).
        val h = sink.heard()
        var f0 = -1L
        for (f in 0 until h.size / 2) if (abs(h[f * 2]) > 0.5f) { f0 = f.toLong(); break }
        assertTrue(f0 >= 0, "first click heard")
        fun truth(t: Long): Double? {
            val f = sink.frameAt(t)
            return if (f < f0) null else (f - f0) * 1000.0 / 44100
        }
        var worstAfter = 0.0
        var worstWrong = 0.0
        var unknown = 0
        for ((t, el) in samples) {
            val tt = truth(t) ?: continue
            if (el == 0L) { unknown++; continue }
            val err = abs(el - tt)
            if (err > 5) println("  at +${(t - tr) / 1_000_000} ms: elapsed $el, truth ${"%.1f".format(tt)}")
            // During the 150 ms the new device takes to start, the true position stands still.
            if (t - tr < 200_000_000L) continue
            if (t - tr > 1_500_000_000L + settleMs * 1_000_000L) worstAfter = maxOf(worstAfter, err)
            worstWrong = maxOf(worstWrong, err)
        }
        println("after reroute: unknown $unknown of ${samples.size}, worst ${"%.2f".format(worstWrong)} ms, settled worst ${"%.2f".format(worstAfter)} ms")
        assertTrue(worstAfter < 1.5 + tolMs, "elapsed off by $worstAfter ms once settled")
        assertTrue(worstWrong < 5 + 2 * tolMs, "elapsed reported $worstWrong ms off while re-measuring (should be 0 = unknown)")
    }

    @Test fun startAtIsExact() {
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 3 * 44100), autostart = '0'), "127.0.0.1", server.port)
        waitFor(events, StatEvent.BufferThreshold)
        Thread.sleep(300)   // LMS waits for every player in the group
        assertTrue(events.none { it.ev == StatEvent.Started }, "must not start before 'u'")
        val at = System.nanoTime() + 250_000_000L
        e.resume(at)
        waitFor(events, StatEvent.Started)
        Thread.sleep(1200)
        // Media time 1.0 s must be heard 1.0 s after the start-at time. (If the device's timing
        // only firmed up during the lead-in, the engine may have skipped a few ms to be on time.)
        val c = sink.clickTimes().first { it > at + 800_000_000L }
        val err = ms(c - (at + 1_000_000_000L))
        println("start-at error: ${"%.3f".format(err)} ms")
        assertTrue(abs(err) < tolMs, "first sample heard $err ms off the start-at time")
    }

    /**
     * A negative delay (player heard early) is done by the engine, as LMS won't take one:
     * synced starts and resumes land that much later, and the elapsed LMS sees is the group's
     * position, not ours, so LMS's sync check sees us in sync.
     */
    @Test fun negativeDelayHoldsBack() {
        val hold = 60L
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.playDelayMs = -hold
        e.start(strm(FakeStreamServer.pcmPath(0, 6 * 44100), autostart = '0'), "127.0.0.1", server.port)
        waitFor(events, StatEvent.BufferThreshold)
        Thread.sleep(300)
        val at = System.nanoTime() + 250_000_000L
        e.resume(at)
        waitFor(events, StatEvent.Started)
        Thread.sleep(maxOf(settleMs.toLong(), 1300))
        // Media 1.0 s heard 1.0 s + hold after the start time.
        val c = sink.clickTimes().first { it > at + 800_000_000L }
        val err = ms(c - (at + (1000 + hold) * 1_000_000L))
        println("held start error: ${"%.3f".format(err)} ms")
        assertTrue(abs(err) < tolMs, "held start $err ms off")
        // Elapsed = the group's position (time since the start time), not what we play.
        var worst = 0.0; var known = 0
        repeat(10) {
            Thread.sleep(97)
            val t0 = System.nanoTime(); val s = e.snapshot(); val t1 = System.nanoTime()
            if (s.elapsedMs != 0L) { known++; worst = maxOf(worst, abs(s.elapsedMs - ms((t0 + t1) / 2 - at))) }
        }
        println("held elapsed worst error: ${"%.2f".format(worst)} ms ($known of 10 known)")
        assertTrue(known >= 8 && worst < 1.5 + tolMs, "held elapsed off by $worst ms")
        // Pause, then a synced resume: we come back the same hold behind the start time.
        e.pause()
        Thread.sleep(700)
        val paused = e.snapshot().elapsedMs
        val at2 = System.nanoTime() + 200_000_000L
        e.resume(at2)
        Thread.sleep(1300)
        val nextMedia = (paused / 500 + 1) * 500
        val next = sink.clickTimes().first { it > at2 }
        val err2 = ms(next - (at2 + (nextMedia - paused + hold) * 1_000_000L))
        println("held resume: paused at $paused ms, click $nextMedia off by ${"%.3f".format(err2)} ms")
        assertTrue(abs(err2) < 1.0 + tolMs, "held resume $err2 ms off")
    }

    @Test fun lateStartAtCatchesUp() {
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 3 * 44100), autostart = '0'), "127.0.0.1", server.port)
        waitFor(events, StatEvent.BufferThreshold)
        val at = System.nanoTime() - 40_000_000L   // already 40 ms late
        e.resume(at)
        Thread.sleep(2000)
        // Media time 1.5 s must land exactly 1.5 s after the start-at time.
        val c = sink.clickTimes().first { it > at + 1_300_000_000L }
        val err = ms(c - (at + 1_500_000_000L))
        println("late start-at: click 1.5 s error ${"%.3f".format(err)} ms")
        assertTrue(abs(err) < tolMs, "late start off by $err ms")
    }

    @Test fun firstStartOnRoughTimingSelfCorrects() {
        // Start right away, before the device has given a real timestamp (fresh engine, nothing
        // learned): once real timing arrives the engine must put itself on time.
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 4 * 44100), autostart = '0'), "127.0.0.1", server.port)
        waitFor(events, StatEvent.BufferThreshold)
        val at = System.nanoTime() + 120_000_000L
        e.resume(at)
        Thread.sleep(2000)
        val c = sink.clickTimes().first { it > at + 1_300_000_000L }
        val err = ms(c - (at + 1_500_000_000L))
        println("first start (rough timing) error after self-correction: ${"%.3f".format(err)} ms")
        assertTrue(abs(err) < tolMs, "first start off by $err ms")
    }

    @Test fun secondStartIsExactEvenBeforeRealTimestamps() {
        // First start teaches the engine how far the rough play head leads the DAC; a later
        // start that happens before real timestamps arrive must still be on time.
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 3 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started)
        Thread.sleep(1000)
        // An unsynced restart gives the device a fresh start (rough timing again) ...
        e.stop()
        e.start(strm(FakeStreamServer.pcmPath(0, 3 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started, count = 2)
        // ... and a synced start straight after has to work with that.
        e.stop()
        e.start(strm(FakeStreamServer.pcmPath(0, 3 * 44100), autostart = '0'), "127.0.0.1", server.port)
        waitFor(events, StatEvent.BufferThreshold)
        val at = System.nanoTime() + 150_000_000L   // starts inside the rough-timing window
        e.resume(at)
        Thread.sleep(1500)
        val c = sink.clickTimes().first { it > at + 800_000_000L }
        val err = ms(c - (at + 1_000_000_000L))
        println("second start error: ${"%.3f".format(err)} ms (learned lead ${"%.1f".format(e.roughLeadMs)} ms)")
        assertTrue(abs(err) < tolMs, "second start off by $err ms")
    }

    @Test fun skipAheadAndPauseForAreExact() {
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 6 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started)
        Thread.sleep(1250)
        e.skipAhead(40)
        Thread.sleep(1500)
        e.pauseFor(25)
        Thread.sleep(1500)
        val iv = intervalsMs(sink.clickTimes())
        println("intervals: ${iv.map { "%.3f".format(it) }}")
        assertTrue(iv.any { abs(it - 460.0) < 0.05 }, "a 40 ms skip shows as one 460 ms interval")
        assertTrue(iv.any { abs(it - 525.0) < 0.05 }, "a 25 ms pause shows as one 525 ms interval")
        assertEquals(iv.size - 2, iv.count { abs(it - 500.0) < 0.05 }, "everything else exact")
        assertEquals(2, e.nudges)

        // Elapsed must account for both: media = wall - 25 + 40 since the first click.
        val t0 = System.nanoTime()
        val el = e.snapshot().elapsedMs
        val truth = ms(t0 - sink.clickTimes()[0]) + 40 - 25
        println("elapsed after nudges: $el vs $truth")
        assertTrue(abs(el - truth) < 1.5 + tolMs, "elapsed $el vs $truth")
    }

    @Test fun pauseThenResumeAt() {
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 6 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started)
        Thread.sleep(1100)
        e.pause()
        Thread.sleep(400)
        val paused1 = e.snapshot().elapsedMs
        Thread.sleep(600)
        val paused2 = e.snapshot().elapsedMs
        assertEquals(paused1, paused2, "elapsed frozen while paused")
        val at = System.nanoTime() + 200_000_000L
        e.resume(at)
        Thread.sleep(1500)
        // The next click (media 1.5 s) is heard at at + (1500 - paused).
        val next = sink.clickTimes().first { it > at }
        val expect = at + ((1500 - paused1) * 1_000_000L)
        val err = ms(next - expect)
        println("paused at $paused1 ms; resume error ${"%.3f".format(err)} ms")
        assertTrue(abs(err) < 1.0 + tolMs, "resume off by $err ms")
        // Nothing heard during the pause apart from the tail of the queue.
        val between = sink.clickTimes().filter { it in (expect - 1_400_000_000L)..(at - 1) }
        assertTrue(between.isEmpty(), "clicks during pause: $between")
    }

    @Test fun stopDropsOldStreamAndItsEvents() {
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 6 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started)
        Thread.sleep(700)
        var flushedAt = 0L
        e.stop { flushedAt = System.nanoTime(); events += Ev(StatEvent.Flushed, flushedAt) }
        // New track starting with a click at its media time 0.25 s.
        e.start(strm(FakeStreamServer.pcmPath(albumOffset = 22050 / 2, frames = 3 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started, count = 2)
        Thread.sleep(800)
        val after = events.dropWhile { it.ev != StatEvent.Flushed }.map { it.ev }
        println("events after STMf: ${after.map { it.code }}")
        assertEquals(StatEvent.Flushed, after.first())
        // Old stream's STMd must not leak out after STMf (it may or may not have come before).
        val oldStmdAfter = after.count { it == StatEvent.DecoderReady }
        assertTrue(oldStmdAfter <= 1, "at most the new stream's STMd after STMf")
        val clicks = sink.clickTimes()
        val firstNew = clicks.first { it > flushedAt }
        println("first new click ${"%.1f".format(ms(firstNew - flushedAt))} ms after stop")
        assertTrue(firstNew - flushedAt < 600_000_000L, "new audio follows the stop quickly")
    }

    @Test fun deviceNeverRunsDry() {
        // Steady playback must keep the device's own buffer fed, however much latency there is
        // after it (on a TV the DAC can be 100+ ms behind the play head).
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 5 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started)
        Thread.sleep(3000)
        println("underruns in 3 s of playback: ${sink.underruns}")
        assertEquals(0, sink.underruns, "device ran dry")
        val iv = intervalsMs(sink.clickTimes())
        iv.forEach { assertTrue(abs(it - 500.0) < 0.05, "interval $it ms") }
    }

    @Test fun firstSyncedStartWaitsForExactTiming() {
        // Fresh device (rough timing for a while): STMl is held back until timing is exact, so
        // the synced start lands on time without needing a correction afterwards.
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 3 * 44100), autostart = '0'), "127.0.0.1", server.port)
        val h = waitFor(events, StatEvent.Headers)
        val l = waitFor(events, StatEvent.BufferThreshold)
        val waited = ms(l.nanos - h.nanos)
        println("STMl ${"%.0f".format(waited)} ms after STMh (device rough for $roughMs ms), timing exact: ${e.timingExact}")
        assertTrue(e.timingExact, "timing exact when STMl is sent")
        assertTrue(waited < roughMs + settleMs + 400, "STMl not held back longer than needed ($waited ms)")
        val at = System.nanoTime() + 200_000_000L
        e.resume(at)
        Thread.sleep(1600)
        // Media time 1.0 s must be heard 1.0 s after the start time. (If the device's latency is
        // longer than LMS's 200 ms the start is late and catches up by skipping.)
        val c = sink.clickTimes().first { it > at + 800_000_000L }
        val err = ms(c - (at + 1_000_000_000L))
        println("first synced start: ${"%.3f".format(err)} ms off")
        assertTrue(abs(err) < tolMs, "first synced start $err ms off")
    }

    @Test fun unsyncedSkipStartsQuickly() {
        // A skip/seek on an unsynced player: 'q' then 's' with autostart '1'. The new track's
        // first sample must be heard as soon as it's buffered, with no queued silence ahead of it.
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 6 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started)
        Thread.sleep(1100)
        val gaps = ArrayList<Double>()
        repeat(3) { k ->
            val stopAt = System.nanoTime()
            e.stop()
            // New track: its first click is at its media time 0.25 s.
            e.start(strm(FakeStreamServer.pcmPath(albumOffset = 22050 / 2, frames = 3 * 44100)), "127.0.0.1", server.port)
            waitFor(events, StatEvent.Started, count = k + 2)
            Thread.sleep(700)
            val click = sink.clickTimes().first { it > stopAt }
            val firstSample = click - 250_000_000L
            gaps += ms(firstSample - stopAt)
            assertTrue(sink.clickTimes().none { it in (stopAt + 1)..(click - 1) }, "old track heard after the skip")
        }
        println("skip: new track heard ${gaps.map { "%.1f".format(it) }} ms after the stop")
        gaps.forEach { assertTrue(it < 25.0, "new track heard $it ms after the stop") }
    }

    @Test fun syncedRestartKeepsExactTiming() {
        // A synced skip: 'q', 's' with autostart '0', STMl, then 'u' at a time ~200 ms ahead.
        // The device keeps running across it, so timing (and the play point LMS gets) is exact
        // straight away, not after the device has settled.
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 4 * 44100), autostart = '0'), "127.0.0.1", server.port)
        waitFor(events, StatEvent.BufferThreshold)
        e.resume(System.nanoTime() + 200_000_000L)
        waitFor(events, StatEvent.Started)
        Thread.sleep(1500)
        repeat(2) { k ->
            e.stop()
            e.start(strm(FakeStreamServer.pcmPath(0, 4 * 44100), autostart = '0'), "127.0.0.1", server.port)
            waitFor(events, StatEvent.BufferThreshold, count = k + 2)
            val at = System.nanoTime() + 200_000_000L
            e.resume(at)
            Thread.sleep(300)
            val s = e.snapshot()
            val now = System.nanoTime()
            println("synced restart $k: elapsed ${s.elapsedMs} ms at ${"%.0f".format(ms(now - at))} ms after start, exact timing ${e.timingExact}")
            assertTrue(e.timingExact, "device timing still exact")
            assertTrue(abs(s.elapsedMs - ms(now - at)) < 1.5 + tolMs, "play point right away (elapsed ${s.elapsedMs})")
            Thread.sleep(1000)
            val c = sink.clickTimes().first { it > at + 800_000_000L }
            val err = ms(c - (at + 1_000_000_000L))
            println("synced restart $k error: ${"%.3f".format(err)} ms")
            assertTrue(abs(err) < tolMs, "synced restart off by $err ms")
        }
    }

    @Test fun startsEarlyWhenAudioArrivesFast() {
        // LMS's threshold (255 KB = 1.5 s of CD audio) is reached sooner by starting on 0.5 s
        // of audio when it's arriving at 2x real time or faster; not when it's slower.
        fun readyMs(speed: Double): Double {
            val sink = newSink()
            val events = CopyOnWriteArrayList<Ev>()
            val e = engine(sink, events)
            e.start(strm(FakeStreamServer.pcmPath(0, 4 * 44100) + "&speed=$speed", thresholdKb = 255), "127.0.0.1", server.port)
            val h = waitFor(events, StatEvent.Headers)
            waitFor(events, StatEvent.Started)
            Thread.sleep(200)
            val first = sink.clickTimes().first()   // the track's first sample is a click
            e.close()
            return ms(first - h.nanos)
        }
        val fast = readyMs(4.0)
        val slow = readyMs(1.5)
        println("first sample heard ${"%.0f".format(fast)} ms after the headers at 4x real time, ${"%.0f".format(slow)} ms at 1.5x")
        assertTrue(fast < 250, "fast stream: ready after $fast ms (0.5 s of audio at 4x = 125 ms)")
        assertTrue(slow > 800, "slow stream waits for LMS's threshold (1.45 s of audio at 1.5x = 970 ms), got $slow")
    }

    @Test fun sampleRateChangeBetweenTracks() {
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        var e: PcmEngine? = null
        var sentB = false
        val b = FakeStreamServer.pcmPath(0, 2 * 48000, rate = 48000)
        e = engine(sink, events) { ev ->
            if (ev == StatEvent.DecoderReady && !sentB) { sentB = true; e!!.start(strm(b, rate = 48000), "127.0.0.1", server.port) }
        }
        e.start(strm(FakeStreamServer.pcmPath(0, 2 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started, count = 2, timeoutMs = 10_000)
        Thread.sleep(700L + settleMs)
        val el = e.snapshot().elapsedMs
        println("elapsed in 48 kHz track: $el")
        assertTrue(el in 550..1000 + settleMs, "elapsed $el")
        waitFor(events, StatEvent.Underrun, timeoutMs = 10_000)
        assertEquals(48000, sink.rate)
    }

    @Test fun locksAudioClockToSystemClock() {
        val drift = 800.0
        val sink = newSink(drift)
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, (clockTestSeconds + 6) * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started)
        Thread.sleep(clockTestSeconds * 1000L)
        val measured = e.clockPpm ?: fail("no clock measurement")
        println("measured ${"%.1f".format(measured)} ppm (true $drift), correction ${"%.1f".format(e.correctionPpm)}")
        assertTrue(abs(measured - drift) < driftTolPpm, "measured $measured ppm")
        // After the correction kicks in (~22 s), clicks come every 500.000 ms of system time.
        val clicks = sink.clickTimes()
        val t0 = clicks[0]
        val late = clicks.filter { it - t0 > (clockTestSeconds - 9) * 1_000_000_000L }
        val mean = (late.last() - late.first()) / 1e6 / (late.size - 1)
        println("mean interval after correction: ${"%.4f".format(mean)} ms over ${late.size} clicks")
        assertTrue(abs(mean - 500.0) < driftTolPpm * 500e-6, "mean interval $mean ms (uncorrected would be ${500 / (1 + drift * 1e-6)})")
    }

    /**
     * With the system clock's error known from network time ([PcmEngine.setSystemClock]), the
     * audio follows network time, not this device's clock: here the system clock is 400 ppm
     * fast, so 500 ms of audio take 500.2 ms of it.
     */
    @Test fun locksToNetworkTime() {
        val drift = 300.0
        val sys = 400.0
        val sink = newSink(drift)
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.setLearnedClock(drift)
        e.setSystemClock(sys)
        e.start(strm(FakeStreamServer.pcmPath(0, 16 * 44100)), "127.0.0.1", server.port)
        waitFor(events, StatEvent.Started)
        Thread.sleep(13_000)
        val clicks = sink.clickTimes()
        val late = clicks.filter { it - clicks[0] > 3_000_000_000L }
        val mean = (late.last() - late.first()) / 1e6 / (late.size - 1)
        val expect = 500 / (1 - sys * 1e-6)
        println("network-time lock: mean interval ${"%.4f".format(mean)} ms (expected ${"%.4f".format(expect)}) over ${late.size} clicks")
        assertTrue(abs(mean - expect) < driftTolPpm * 500e-6, "mean interval $mean ms, expected $expect")
    }

    /**
     * A synced start, then 6 s later the network clock says this device's clock is 400 ppm fast:
     * the 2.4 ms it drifted is eased out, and from then on the audio follows network time, as
     * if it had been right from the start.
     */
    @Test fun easesOutDriftOnceNetworkTimeKnown() {
        val sys = 400.0
        val sink = newSink()
        val events = CopyOnWriteArrayList<Ev>()
        val e = engine(sink, events)
        e.start(strm(FakeStreamServer.pcmPath(0, 32 * 44100), autostart = '0'), "127.0.0.1", server.port)
        waitFor(events, StatEvent.BufferThreshold)
        Thread.sleep(300)
        val at = System.nanoTime() + 250_000_000L
        e.resume(at)
        Thread.sleep(6_250)
        e.setSystemClock(sys)
        Thread.sleep(23_500)
        // Media M is now heard at at + M / (1 - 400 ppm), drift since the start included.
        val clicks = sink.clickTimes().filter { it > at + 25_000_000_000L }
        var worst = 0.0
        for (c in clicks) {
            val m = Math.round((c - at) / 1e9 * (1 - sys * 1e-6) * 2) / 2.0
            worst = maxOf(worst, abs(ms(c - at) - m * 1000 / (1 - sys * 1e-6)))
        }
        println("after easing out: ${clicks.size} clicks, worst ${"%.3f".format(worst)} ms off network time (uncorrected would be ${"%.1f".format(6.0 * sys * 1e-3)} ms)")
        assertTrue(clicks.size >= 4 && worst < tolMs + 0.5, "clicks ${clicks.size}, worst $worst ms")
    }

    @Test fun pcm24BitAndMono() {
        val bytes = ByteArray(3 * 4)
        // two frames of 24-bit LE stereo: (0x400000, -0x400000), (0x7fffff, 0)
        fun put(i: Int, v: Int) { bytes[i] = v.toByte(); bytes[i + 1] = (v shr 8).toByte(); bytes[i + 2] = (v shr 16).toByte() }
        put(0, 0x400000); put(3, -0x400000); put(6, 0x7fffff); put(9, 0)
        val got = ArrayList<Float>()
        PcmDecoder(24, 96000, 2, false).run(bytes.inputStream()) { b, n, r ->
            assertEquals(96000, r); for (i in 0 until n * 2) got += b[i]; true
        }
        assertEquals(listOf(0.5f, -0.5f), got.take(2))
        assertTrue(abs(got[2] - 1f) < 1e-6)
        val mono = ArrayList<Float>()
        PcmDecoder(16, 44100, 1, false).run(byteArrayOf(0, 0x40, 0, -0x40).inputStream()) { b, n, _ ->
            for (i in 0 until n * 2) mono += b[i]; true
        }
        assertEquals(listOf(0.5f, 0.5f, -0.5f, -0.5f), mono)
    }

    @Test fun mp3IsGaplessAndAligned() {
        // Encode the click track with LAME (via ffmpeg) and check the decoder trims the
        // encoder delay/padding exactly: same length, clicks at the same frames.
        val frames = (2.3 * 44100).toInt()
        val wav = File.createTempFile("clicks", ".wav").apply { deleteOnExit() }
        val mp3 = File.createTempFile("clicks", ".mp3").apply { deleteOnExit() }
        wav.writeBytes(FakeStreamServer.wav(FakeStreamServer.pcm(0, frames, 44100)))
        val p = runCatching {
            ProcessBuilder("ffmpeg", "-y", "-loglevel", "error", "-i", wav.path, "-c:a", "libmp3lame", "-b:a", "320k", mp3.path)
                .inheritIO().start()
        }.getOrNull()
        if (p == null) { println("ffmpeg not installed: MP3 test skipped"); return }
        if (p.waitFor() != 0) fail("ffmpeg failed")
        val out = ArrayList<Float>()
        Mp3Decoder().run(mp3.inputStream()) { b, n, r -> assertEquals(44100, r); for (i in 0 until n * 2 step 2) out += b[i]; true }
        println("mp3: ${out.size} frames decoded vs $frames original")
        assertEquals(frames, out.size, "LAME delay/padding trimmed exactly")
        val clicks = out.indices.filter { abs(out[it]) > 0.5f }.fold(mutableListOf<Int>()) { l, i -> if (l.isEmpty() || i - l.last() > 2000) l += i; l }
        println("mp3 click frames: $clicks")
        clicks.forEachIndexed { k, f -> assertTrue(abs(f - k * 22050) <= 2, "click $k at $f, expected ${k * 22050}") }
    }
}

/**
 * The same tests against a DAC that behaves like Android's AudioTrack: it won't start until
 * 100 ms are queued, gives only a rough play head (30 ms ahead of the DAC) for the first
 * 400 ms, then real timestamps that update every 20 ms with 0.5 ms of random error.
 */
class AndroidLikeEngineTest : EngineTest() {
    override fun newSink(driftPpm: Double) = SimSink(
        driftPpm = driftPpm, bufferMs = 300, startThresholdMs = 100, timestampDelayMs = 400,
        downstreamMs = 30, timestampUpdateMs = 20, timestampJitterMs = 0.5,
    )
    override val tolMs = 2.0
    override val driftTolPpm = 60.0
    override val roughMs = 400
}

/**
 * Like an Nvidia Shield on HDMI: as Android-like, but the DAC is 150 ms behind the play head
 * (mixer, HAL, TV). The device's own buffer is still 100 ms.
 */
class ShieldLikeEngineTest : EngineTest() {
    override fun newSink(driftPpm: Double) = SimSink(
        driftPpm = driftPpm, bufferMs = 250, startThresholdMs = 100, timestampDelayMs = 400,
        downstreamMs = 150, timestampUpdateMs = 20, timestampJitterMs = 0.5,
    )
    override val tolMs = 2.0
    override val driftTolPpm = 60.0
    override val roughMs = 400
}

/**
 * A Shield-like device whose timestamps are individually poor: each one up to several ms off
 * (6 ms standard deviation). The engine must smooth them, or LMS would see play points
 * jumping about and nudge the player back and forth.
 */
class JitteryShieldEngineTest : EngineTest() {
    override fun newSink(driftPpm: Double) = SimSink(
        driftPpm = driftPpm, bufferMs = 250, startThresholdMs = 100, timestampDelayMs = 400,
        downstreamMs = 150, timestampUpdateMs = 20, timestampJitterMs = 6.0,
    )
    override val tolMs = 3.0
    override val driftTolPpm = 60.0
    override val roughMs = 400
    override val settleMs = 1000
    override val clockTestSeconds = 60
}

/**
 * Serves generated PCM over HTTP like LMS does: GET /pcm?off=..&n=..&rate=.. returns raw
 * 16-bit LE stereo with a 2 ms click every 0.5 s of "album" time (off = album frame of the
 * track's first frame) over a quiet tone.
 */
class FakeStreamServer : AutoCloseable {
    private val ss = ServerSocket(0)
    val port = ss.localPort
    private val conns = ConcurrentHashMap.newKeySet<Socket>()

    init {
        thread(isDaemon = true, name = "fake-lms") {
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                conns += s
                thread(isDaemon = true) { serve(s) }
            }
        }
    }

    private fun serve(s: Socket): Unit = s.use {
        val inp = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val line = inp.readLine() ?: return
        while (inp.readLine()?.isNotEmpty() == true) {}
        val path = line.split(" ")[1]
        val q = path.substringAfter('?').split('&').associate { kv -> kv.substringBefore('=') to kv.substringAfter('=') }
        val rate = q["rate"]?.toInt() ?: 44100
        val speed = q["speed"]?.toDouble()   // send at this multiple of real time (default: as fast as possible)
        val body = pcm(q["off"]!!.toInt(), q["n"]!!.toInt(), rate)
        val o = it.getOutputStream()
        o.write("HTTP/1.0 200 OK\r\nContent-Type: audio/L16\r\n\r\n".toByteArray())
        o.flush()
        try {
            var p = 0
            val t0 = System.nanoTime()
            val block = if (speed == null) 64 * 1024 else rate * 4 / 50   // 20 ms of audio
            while (p < body.size) {
                val n = minOf(block, body.size - p); o.write(body, p, n); o.flush(); p += n
                if (speed != null) {
                    val due = t0 + (p / 4.0 / rate / speed * 1e9).toLong()
                    val wait = (due - System.nanoTime()) / 1_000_000
                    if (wait > 0) Thread.sleep(wait)
                }
            }
            o.flush()
        } catch (_: java.io.IOException) {}
    }

    override fun close() { ss.close(); conns.forEach { runCatching { it.close() } } }

    companion object {
        fun pcmPath(albumOffset: Int, frames: Int, rate: Int = 44100) = "/pcm?off=$albumOffset&n=$frames&rate=$rate"

        fun pcm(albumOffset: Int, frames: Int, rate: Int): ByteArray {
            val b = ByteArray(frames * 4)
            val period = rate / 2
            val clickLen = rate / 500
            for (i in 0 until frames) {
                val g = albumOffset + i
                val ph = g % period
                val v = if (ph < clickLen) 0.8 else 0.05 * sin(2 * Math.PI * 220 * g / rate)
                val x = (v * 32767).roundToLong().toInt()
                b[i * 4] = x.toByte(); b[i * 4 + 1] = (x shr 8).toByte()
                b[i * 4 + 2] = x.toByte(); b[i * 4 + 3] = (x shr 8).toByte()
            }
            return b
        }

        fun wav(pcm: ByteArray, rate: Int = 44100): ByteArray {
            val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
            h.put("data".toByteArray()).putInt(pcm.size)
            return h.array() + pcm
        }
    }
}
