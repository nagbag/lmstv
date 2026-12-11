package lmstv.slim

import java.io.DataInputStream
import java.nio.ByteBuffer
import kotlin.random.Random

private val ISO = Charsets.ISO_8859_1

// ---------------------------------------------------------------------------
// Config / helpers
// ---------------------------------------------------------------------------

class PlayerConfig(
    val mac: ByteArray,
    /** Name offered to LMS when it asks (only used if the user hasn't named the player in LMS). */
    val name: String = "LMS TV",
    /** LMS transcodes anything above this down to it. */
    val maxSampleRate: Int = 48_000,
    /** Apply LMS volume (audg) in software. Set false to keep fixed full-scale and use TV/AVR volume. */
    val softwareVolume: Boolean = true,
) {
    // Model=squeezelite makes LMS treat us as a stock SqueezePlay-class software player.
    val capabilities: String
        get() = "Model=squeezelite,ModelName=LMS TV,HasDigitalOut=1,MaxSampleRate=$maxSampleRate,flc,pcm,mp3,ogg,aac"
}

fun parseMac(s: String): ByteArray =
    s.split(":").map { it.toInt(16).toByte() }.toByteArray().also { require(it.size == 6) { "bad MAC: $s" } }

fun macToString(m: ByteArray): String = m.joinToString(":") { "%02x".format(it) }

/** Locally-administered unicast MAC. Persist it: LMS identifies players by MAC. */
fun randomMac(seed: Long? = null): ByteArray {
    val r = if (seed != null) Random(seed) else Random.Default
    val b = ByteArray(6).also { r.nextBytes(it) }
    b[0] = ((b[0].toInt() and 0xFC) or 0x02).toByte()
    return b
}

fun ipToString(ip: Int): String =
    "${ip ushr 24 and 255}.${ip ushr 16 and 255}.${ip ushr 8 and 255}.${ip and 255}"

// ---------------------------------------------------------------------------
// Server -> player
// ---------------------------------------------------------------------------

/** Frame: [len:2 BE][opcode:4][payload:len-4] */
class ServerFrame(val opcode: String, val payload: ByteArray)

fun DataInputStream.readServerFrame(): ServerFrame {
    val len = readUnsignedShort()
    require(len >= 4) { "bad frame length $len" }
    val body = ByteArray(len)
    readFully(body)
    return ServerFrame(String(body, 0, 4, ISO), body.copyOfRange(4, len))
}

/** Parsed 'strm' command. Layout follows squeezelite's strm_packet. */
class Strm(
    val command: Char,       // s=start p=pause u=unpause q=stop f=flush t=status a=skip-ahead
    val autostart: Char,     // '0' wait for 'u', '1' start at threshold, '2'/'3' = direct-stream variants
    val format: Char,        // p=pcm m=mp3 f=flac o=ogg a=aac ...
    val replayGain: Long,    // 16.16 fixed. For 't' it is the server timestamp to echo back.
    val serverPort: Int,
    val serverIp: Int,       // 0 => same host as the control connection
    val request: String,     // raw HTTP request to send to the stream server
)

fun parseStrm(p: ByteArray): Strm {
    require(p.size >= 24) { "short strm packet (${p.size})" }
    val b = ByteBuffer.wrap(p)
    fun u8() = b.get().toInt() and 0xFF
    val command = u8().toChar()
    val autostart = u8().toChar()
    val format = u8().toChar()
    b.position(b.position() + 4)                 // pcm size/rate/channels/endianness
    repeat(7) { b.get() }                        // threshold, spdif, trans period/type, flags, out thresh, slaves
    val gain = b.int.toLong() and 0xFFFFFFFFL
    val port = b.short.toInt() and 0xFFFF
    val ip = b.int
    return Strm(command, autostart, format, gain, port, ip, String(p, 24, p.size - 24, ISO))
}

// ---------------------------------------------------------------------------
// Player -> server
// ---------------------------------------------------------------------------

/** Stat event codes sent in STAT frames. */
enum class StatEvent(val code: String) {
    Connect("STMc"),          // stream connection made
    Established("STMe"),      // connection established
    Headers("STMh"),          // HTTP headers received
    BufferThreshold("STMl"),  // buffer threshold reached
    Started("STMs"),          // track playback started
    DecoderReady("STMd"),     // decoder finished with the stream; server may send the next one
    Underrun("STMu"),         // output ran dry => track ended
    Flushed("STMf"),
    Paused("STMp"),
    Resumed("STMr"),
    Timer("STMt"),
    NotSupported("STMn"),     // cannot decode / stream failed
}

/** Thread-safe view of playback state, read when building STAT frames. */
data class PlaybackSnapshot(
    val bufferSize: Int = 2_000_000,
    val bufferFullness: Int = 0,
    val bytesReceived: Long = 0,
    val outputBufferSize: Int = 0,
    val outputBufferFullness: Int = 0,
    val elapsedMs: Long = 0,
)

/** Player clock in ms, as sent to LMS in STAT; LMS's start-at times use the same clock. */
fun jiffies(): Int = (System.nanoTime() / 1_000_000).toInt()

object Out {
    private fun ascii(s: String) = s.toByteArray(ISO)

    fun helo(config: PlayerConfig, reconnect: Boolean): ByteArray {
        val caps = ascii(config.capabilities)
        val b = ByteBuffer.allocate(8 + 36 + caps.size)
        b.put(ascii("HELO")).putInt(36 + caps.size)
        b.put(12)                         // deviceid 12 = SqueezePlay-class software player (what squeezelite sends)
        b.put(0)                          // revision
        b.put(config.mac)                 // 6 bytes
        b.put(ByteArray(16))              // uuid (unused)
        b.putShort((if (reconnect) 0x4000 else 0).toShort())
        b.putInt(0).putInt(0)             // bytes received (hi, lo)
        b.put(ascii("en"))
        b.put(caps)
        return b.array()
    }

    fun stat(event: String, s: PlaybackSnapshot, serverTimestamp: Long): ByteArray {
        val b = ByteBuffer.allocate(61)
        b.put(ascii("STAT")).putInt(53)
        b.put(ascii(event))
        b.put(0).put(0).put(0)                            // num_crlf, mas_initialized, mas_mode
        b.putInt(s.bufferSize).putInt(s.bufferFullness)
        b.putInt((s.bytesReceived ushr 32).toInt()).putInt(s.bytesReceived.toInt())
        b.putShort(0xFFFF.toShort())                      // signal strength: wired
        b.putInt(jiffies()) // jiffies
        b.putInt(s.outputBufferSize).putInt(s.outputBufferFullness)
        b.putInt((s.elapsedMs / 1000).toInt()).putShort(0) // elapsed seconds, voltage
        b.putInt(s.elapsedMs.toInt())                     // elapsed ms
        b.putInt(serverTimestamp.toInt())
        b.putShort(0)                                     // error code
        return b.array()
    }

    /** Answer to a 'setd' name query. */
    fun setdName(name: String): ByteArray {
        val n = name.toByteArray(Charsets.UTF_8)
        val b = ByteBuffer.allocate(8 + 1 + n.size + 1)
        b.put(ascii("SETD")).putInt(1 + n.size + 1)
        b.put(0).put(n).put(0)
        return b.array()
    }
}
