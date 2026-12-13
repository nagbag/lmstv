package lmstv.shared

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.util.Log
import lmstv.slim.AudioSink
import lmstv.slim.SinkTimestamp

/**
 * The engine's output on Android: a float stereo AudioTrack that plays continuously.
 * Timing comes from AudioTrack.getTimestamp (frame at the DAC + System.nanoTime), which is what
 * makes sync and exact start times possible. flush() makes a fresh AudioTrack so frame
 * counting reliably restarts at 0 (what ExoPlayer does too).
 */
class AudioTrackSink(private val targetBufferMs: Int = 100, private val tag: String = "lmstv") : AudioSink {
    @Volatile private var track: AudioTrack? = null
    private var rate = 0
    private var bufferFrames = 0
    private val ts = AudioTimestamp()
    private var rawHigh = 0L          // unwrapping the 32-bit frame position
    private var lastRaw = 0L
    private var headHigh = 0L         // same for the play head
    private var lastHead = 0L
    private var underrunBase = 0
    // Android's first timestamps after a start can be stale or stuck (ExoPlayer distrusts them
    // too): only trust them once the frame position has moved on from the first one we saw.
    private var createdNanos = 0L
    private var firstTsFrame = -1L
    private var advancing = false

    override val latencyFrames: Int get() = bufferFrames
    override val startThresholdFrames: Int get() = bufferFrames
    override val underruns: Int get() = runCatching { (track?.underrunCount ?: 0) + underrunBase }.getOrDefault(underrunBase)

    // Output moved to another device (speaker, headphones, Bluetooth, HDMI...): its latency and
    // timestamps change, so the engine re-measures. Counted only when the device really changes.
    @Volatile override var routeChanges = 0; private set
    private var routedId: Int? = null
    private val onRouting = AudioRouting.OnRoutingChangedListener { router ->
        synchronized(lock) {
            if (router !== track) return@OnRoutingChangedListener
            val dev = router.routedDevice
            val id = dev?.id
            if (routedId != null && id != routedId) {
                routeChanges++
                firstTsFrame = -1; advancing = false      // distrust timestamps until they move again
                Log.d(tag, "audio output moved to ${dev?.productName ?: "?"} (type ${dev?.type ?: -1})")
            }
            if (id != null) routedId = id
        }
    }

    private val lock = Any()

    override fun open(rate: Int) {
        synchronized(lock) {
            close()
            this.rate = rate
            create()
        }
    }

    private fun create() {
        val minBytes = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        val wantFrames = maxOf(minBytes / 8, rate * targetBufferMs / 1000)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            // Small buffer (~targetBufferMs): low pause latency. The track starts playing once
            // it's full, and the engine always fills it (startThresholdFrames).
            .setBufferSizeInBytes(maxOf(minBytes, wantFrames * 8))
            .build()
        bufferFrames = t.bufferSizeInFrames
        routedId = null
        // Callbacks on the main thread (null handler); fine, they only take the lock briefly.
        t.addOnRoutingChangedListener(onRouting, null)
        rawHigh = 0; lastRaw = 0
        headHigh = 0; lastHead = 0
        createdNanos = System.nanoTime()
        firstTsFrame = -1; advancing = false
        t.play()
        track = t
        Log.d(tag, "AudioTrack $rate Hz, buffer $bufferFrames frames (${bufferFrames * 1000 / rate} ms), min ${minBytes / 8}")
    }

    override fun write(buf: FloatArray, frames: Int) {
        val t = track ?: return
        var off = 0
        val total = frames * 2
        while (off < total) {
            val n = t.write(buf, off, total - off, AudioTrack.WRITE_BLOCKING)
            if (n <= 0) { Log.w(tag, "AudioTrack write returned $n"); return }
            off += n
        }
    }

    override fun timestamp(): SinkTimestamp? {
        synchronized(lock) {
            val t = track ?: return null
            return try {
                val frame = if (t.getTimestamp(ts) && ts.nanoTime >= createdNanos) unwrap(ts.framePosition) else -1L
                if (frame >= 0 && trusted(frame)) {
                    SinkTimestamp(frame, ts.nanoTime)
                } else {
                    // No real timestamp yet (first moments after start): use the play head, now.
                    val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    SinkTimestamp(head, System.nanoTime(), exact = false)
                }
            } catch (e: IllegalStateException) {
                null
            }
        }
    }

    override fun headPosition(): Long? {
        synchronized(lock) {
            val t = track ?: return null
            return try {
                val raw = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                if (raw < lastHead && lastHead - raw > 0x80000000L) headHigh += 0x100000000L
                lastHead = raw
                headHigh + raw
            } catch (e: IllegalStateException) {
                null
            }
        }
    }

    private fun trusted(frame: Long): Boolean {
        if (advancing) return true
        if (firstTsFrame < 0) { firstTsFrame = frame; return false }
        if (frame <= firstTsFrame) return false
        advancing = true
        Log.d(tag, "AudioTrack timestamps usable ${(System.nanoTime() - createdNanos) / 1_000_000} ms after start")
        return true
    }

    /** The low 32 bits of the timestamp's frame position wrap (about a day at 48 kHz). */
    private fun unwrap(pos: Long): Long {
        val raw = pos and 0xFFFFFFFFL
        if (raw < lastRaw && lastRaw - raw > 0x80000000L) rawHigh += 0x100000000L
        lastRaw = raw
        return rawHigh + raw
    }

    override fun flush() {
        synchronized(lock) {
            val r = rate
            underrunBase = underruns
            release()
            if (r != 0) { rate = r; create() }
        }
    }

    override fun close() {
        synchronized(lock) {
            underrunBase = underruns
            release()
            rate = 0
        }
    }

    private fun release() {
        val t = track ?: return
        track = null
        runCatching { t.removeOnRoutingChangedListener(onRouting) }
        runCatching { t.pause(); t.flush(); t.stop() }
        runCatching { t.release() }
    }
}
