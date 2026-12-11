package lmstv.cli

import lmstv.slim.AudioBackend
import lmstv.slim.PlaybackSnapshot
import lmstv.slim.StatEvent
import lmstv.slim.StreamRequest
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Fake output. Fetches the stream from LMS at full speed and discards it (STMd at EOF), then
 * "plays" in real time using the length from the FLAC header (STMu at the end). A track that
 * arrives after STMd is queued and starts when the current one ends (gapless-style).
 * Non-FLAC or header-less streams fall back to a 40 KB/s estimate.
 */
class NullBackend : AudioBackend {
    override var listener: ((StatEvent) -> Unit)? = null

    private class Track(val req: StreamRequest) {
        @Volatile var durationMs = -1L
        @Volatile var received = 0L
        @Volatile var ready = false
        @Volatile var decoded = false
        @Volatile var failed = false
        @Volatile var cancelled = false
        var audible = false     // guarded by lock
        var elapsedMs = 0L      // guarded by lock
    }

    private companion object {
        const val FALLBACK_BYTES_PER_SEC = 40_000L
    }

    private val lock = Any()
    private var current: Track? = null
    private var next: Track? = null
    private var paused = false

    init {
        thread(isDaemon = true, name = "null-clock") {
            var last = System.nanoTime()
            while (true) {
                Thread.sleep(50)
                val now = System.nanoTime()
                val dt = (now - last) / 1_000_000
                last = now
                step(dt).forEach { emit(it) }
            }
        }
    }

    private fun emit(e: StatEvent) { listener?.invoke(e) }

    private fun endMs(t: Track): Long =
        if (t.durationMs >= 0) t.durationMs else t.received * 1000 / FALLBACK_BYTES_PER_SEC

    /** Advance the fake playhead. Returns events to emit (outside the lock). */
    private fun step(dtMs: Long): List<StatEvent> {
        val ev = mutableListOf<StatEvent>()
        synchronized(lock) {
            val t = current ?: return ev
            when {
                t.failed -> current = null
                !t.audible -> {
                    if (t.ready && !paused) { t.audible = true; ev += StatEvent.Started }
                }
                !paused -> {
                    t.elapsedMs += dtMs
                    if (t.decoded && t.elapsedMs >= endMs(t)) {
                        val n = next
                        if (n != null) { next = null; current = n; launch(n) }
                        else { current = null; ev += StatEvent.Underrun }
                    }
                }
            }
            Unit
        }
        return ev
    }

    override fun start(req: StreamRequest, autostart: Boolean) {
        synchronized(lock) {
            val cur = current
            if (cur != null && cur.decoded && !cur.cancelled && next == null) {
                next = Track(req)          // arrived after STMd: queue it
                println("queued next track")
                return
            }
            current?.cancelled = true
            next?.cancelled = true
            next = null
            paused = !autostart
            val t = Track(req)
            current = t
            launch(t)
        }
    }

    private fun launch(t: Track) {
        thread(isDaemon = true, name = "null-fetch") {
            try {
                Socket(t.req.host, t.req.port).use { s ->
                    s.getOutputStream().apply {
                        write(t.req.rawRequest.toByteArray(Charsets.ISO_8859_1)); flush()
                    }
                    emit(StatEvent.Connect)
                    val input = BufferedInputStream(s.getInputStream())
                    skipHeaders(input)
                    emit(StatEvent.Established); emit(StatEvent.Headers)

                    if (t.req.format == 'f') {
                        val head = input.readNBytes(42)
                        t.received += head.size
                        t.durationMs = flacDurationMs(head)
                        val shown = if (t.durationMs >= 0) "${t.durationMs / 1000}s" else "unknown (estimating)"
                        println("track duration: $shown")
                    }
                    t.ready = true
                    emit(StatEvent.BufferThreshold)

                    val buf = ByteArray(16384)
                    while (!t.cancelled) {
                        val n = input.read(buf)
                        if (n < 0) break
                        t.received += n
                    }
                    if (!t.cancelled) { t.decoded = true; emit(StatEvent.DecoderReady) }
                }
            } catch (e: Exception) {
                if (!t.cancelled) {
                    t.failed = true
                    println("stream error: ${e.message}")
                    emit(StatEvent.NotSupported)
                }
            }
        }
    }

    /** Duration from a FLAC STREAMINFO block (first 42 bytes of the stream), or -1. */
    private fun flacDurationMs(h: ByteArray): Long {
        if (h.size < 42 || String(h, 0, 4, Charsets.ISO_8859_1) != "fLaC") return -1
        fun u(i: Int) = h[i].toLong() and 0xFF
        val rate = (u(18) shl 12) or (u(19) shl 4) or (u(20) shr 4)
        val total = ((u(21) and 0x0F) shl 32) or (u(22) shl 24) or (u(23) shl 16) or (u(24) shl 8) or u(25)
        return if (rate > 0 && total > 0) total * 1000 / rate else -1
    }

    private fun skipHeaders(i: InputStream) {
        var m = 0
        while (m < 4) {
            val c = i.read()
            if (c < 0) return
            m = if (c == (if (m % 2 == 0) '\r' else '\n').code) m + 1 else if (c == '\r'.code) 1 else 0
        }
    }

    override fun pause() { synchronized(lock) { paused = true } }
    override fun resume() { synchronized(lock) { paused = false } }

    override fun stop() {
        synchronized(lock) {
            current?.cancelled = true
            next?.cancelled = true
            current = null; next = null; paused = false
        }
    }

    override fun setGain(left: Float, right: Float) {}
    override fun setEnabled(enabled: Boolean) = println("enabled=$enabled")

    override fun snapshot(): PlaybackSnapshot = synchronized(lock) {
        val t = current
        PlaybackSnapshot(bytesReceived = t?.received ?: 0L, elapsedMs = t?.elapsedMs ?: 0L)
    }
}
