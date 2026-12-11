package lmstv.slim

import java.io.BufferedInputStream
import java.io.InputStream

/**
 * Turns an LMS stream into stereo float frames. [emit] gets (interleaved stereo, frames, rate)
 * and returns false to stop early (flush / stop).
 */
fun interface Decoder {
    fun run(input: InputStream, emit: (FloatArray, Int, Int) -> Boolean)
}

/** strm pcm_sample_rate codes (LMS SqueezePlay.pm). */
fun pcmRate(code: Char): Int? = when (code) {
    '0' -> 11025; '1' -> 22050; '2' -> 32000; '3' -> 44100; '4' -> 48000; '5' -> 8000
    '6' -> 12000; '7' -> 16000; '8' -> 24000; '9' -> 96000; ':' -> 88200; ';' -> 176400
    '<' -> 192000; '=' -> 352800; '>' -> 384000
    else -> null
}

fun decoderFor(s: Strm): Decoder? = when (s.format) {
    'p' -> PcmDecoder(
        bits = when (s.pcmSampleSize) { '0' -> 8; '1' -> 16; '2' -> 24; '3' -> 32; else -> 0 },
        rate = pcmRate(s.pcmSampleRate) ?: 0,
        channels = when (s.pcmChannels) { '1' -> 1; '2' -> 2; else -> 0 },
        bigEndian = s.pcmEndian == '0',
    )
    'm' -> Mp3Decoder()
    else -> null
}

/**
 * Raw PCM as LMS describes it in the strm packet. If any field is '?' (self-describing),
 * a WAV or AIFF header is read from the stream instead.
 */
class PcmDecoder(
    private var bits: Int,
    private var rate: Int,
    private var channels: Int,
    private var bigEndian: Boolean,
) : Decoder {
    override fun run(input: InputStream, emit: (FloatArray, Int, Int) -> Boolean) {
        val inp = BufferedInputStream(input, 64 * 1024)
        inp.mark(64)
        val magic = ByteArray(4)
        val got = readFully(inp, magic, 0, 4)
        inp.reset()
        if (got == 4) {
            val m = String(magic, Charsets.ISO_8859_1)
            if (m == "RIFF") readWavHeader(inp) else if (m == "FORM") readAiffHeader(inp)
        }
        require(bits in listOf(8, 16, 24, 32) && rate > 0 && channels in 1..2) {
            "unsupported PCM: $bits bit, $rate Hz, $channels ch"
        }
        val bps = bits / 8
        val frameBytes = bps * channels
        val raw = ByteArray(frameBytes * 4096)
        var have = 0
        val out = FloatArray(2 * 4096)
        while (true) {
            val n = inp.read(raw, have, raw.size - have)
            if (n < 0) break
            have += n
            val frames = have / frameBytes
            if (frames == 0) continue
            var p = 0
            for (f in 0 until frames) {
                val l = sample(raw, p, bps); p += bps
                val r = if (channels == 2) sample(raw, p, bps).also { p += bps } else l
                out[2 * f] = l
                out[2 * f + 1] = r
            }
            if (!emit(out, frames, rate)) return
            val used = frames * frameBytes
            System.arraycopy(raw, used, raw, 0, have - used)
            have -= used
        }
    }

    private fun sample(b: ByteArray, p: Int, bps: Int): Float {
        fun u(i: Int) = b[p + i].toInt() and 0xff
        return when (bps) {
            1 -> (u(0) - 128) / 128f
            2 -> {
                val v = if (bigEndian) (u(0) shl 8) or u(1) else (u(1) shl 8) or u(0)
                v.toShort() / 32768f
            }
            3 -> {
                var v = if (bigEndian) (u(0) shl 16) or (u(1) shl 8) or u(2) else (u(2) shl 16) or (u(1) shl 8) or u(0)
                if (v and 0x800000 != 0) v = v or -0x1000000
                v / 8388608f
            }
            else -> {
                val v = if (bigEndian) (u(0) shl 24) or (u(1) shl 16) or (u(2) shl 8) or u(3)
                else (u(3) shl 24) or (u(2) shl 16) or (u(1) shl 8) or u(0)
                v / 2147483648f
            }
        }
    }

    private fun readWavHeader(inp: InputStream) {
        val h = ByteArray(12); readFully(inp, h, 0, 12)
        while (true) {
            val ch = ByteArray(8)
            if (readFully(inp, ch, 0, 8) < 8) return
            val id = String(ch, 0, 4, Charsets.ISO_8859_1)
            val len = le32(ch, 4)
            if (id == "data") break
            val body = ByteArray(len + (len and 1))
            readFully(inp, body, 0, body.size)
            if (id == "fmt ") {
                channels = le16(body, 2)
                rate = le32(body, 4)
                bits = le16(body, 14)
                bigEndian = false
            }
        }
    }

    private fun readAiffHeader(inp: InputStream) {
        val h = ByteArray(12); readFully(inp, h, 0, 12)
        while (true) {
            val ch = ByteArray(8)
            if (readFully(inp, ch, 0, 8) < 8) return
            val id = String(ch, 0, 4, Charsets.ISO_8859_1)
            val len = be32(ch, 4)
            if (id == "SSND") { val skip = ByteArray(8); readFully(inp, skip, 0, 8); break }
            val body = ByteArray(len + (len and 1))
            readFully(inp, body, 0, body.size)
            if (id == "COMM") {
                channels = be16(body, 0)
                bits = be16(body, 6)
                rate = ieee80ToInt(body, 8)
                bigEndian = true
            }
        }
    }

    private fun le16(b: ByteArray, p: Int) = (b[p].toInt() and 0xff) or ((b[p + 1].toInt() and 0xff) shl 8)
    private fun le32(b: ByteArray, p: Int) = le16(b, p) or (le16(b, p + 2) shl 16)
    private fun be16(b: ByteArray, p: Int) = ((b[p].toInt() and 0xff) shl 8) or (b[p + 1].toInt() and 0xff)
    private fun be32(b: ByteArray, p: Int) = (be16(b, p) shl 16) or be16(b, p + 2)
    private fun ieee80ToInt(b: ByteArray, p: Int): Int {
        val exp = (be16(b, p) and 0x7fff) - 16383
        var mant = 0L
        for (i in 0 until 8) mant = (mant shl 8) or (b[p + 2 + i].toLong() and 0xff)
        return (mant ushr (63 - exp)).toInt()
    }
}

fun readFully(inp: InputStream, b: ByteArray, off: Int, len: Int): Int {
    var n = 0
    while (n < len) {
        val r = inp.read(b, off + n, len - n)
        if (r < 0) break
        n += r
    }
    return n
}
