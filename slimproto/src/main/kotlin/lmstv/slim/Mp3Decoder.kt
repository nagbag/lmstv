package lmstv.slim

import javazoom.jl.decoder.Bitstream
import javazoom.jl.decoder.Header
import javazoom.jl.decoder.SampleBuffer
import java.io.BufferedInputStream
import java.io.InputStream

/**
 * MP3 via JLayer (pure Java). LMS has no mp3 -> pcm transcode rule, so MP3 files arrive as MP3.
 * Gapless: if the file has a LAME/Xing header, the encoder delay and padding are trimmed so
 * albums play without gaps, like squeezelite does.
 */
class Mp3Decoder : Decoder {
    private class Gapless(val skip: Long, val total: Long?)

    override fun run(input: InputStream, emit: (FloatArray, Int, Int) -> Boolean) {
        val inp = BufferedInputStream(input, 256 * 1024)
        inp.mark(2 * 1024 * 1024)
        val gap = runCatching { scanLame(inp) }.getOrNull()
        inp.reset()

        val bs = Bitstream(inp)
        val dec = javazoom.jl.decoder.Decoder()
        var toSkip = gap?.skip ?: 0L
        var left = gap?.total ?: Long.MAX_VALUE
        var out = FloatArray(2 * 1152)
        try {
            while (left > 0) {
                val h: Header = bs.readFrame() ?: break
                val sb = try {
                    dec.decodeFrame(h, bs) as SampleBuffer
                } catch (e: Exception) {
                    bs.closeFrame(); continue // corrupt frame: drop it, keep going
                }
                bs.closeFrame()
                val ch = sb.channelCount
                val rate = sb.sampleFrequency
                val pcm = sb.buffer
                var frames = sb.bufferLength / ch
                var start = 0
                if (toSkip > 0) {
                    val s = minOf(toSkip, frames.toLong()).toInt()
                    start = s; toSkip -= s
                }
                frames -= start
                if (frames.toLong() > left) frames = left.toInt()
                if (frames <= 0) continue
                if (out.size < frames * 2) out = FloatArray(frames * 2)
                for (f in 0 until frames) {
                    val i = (start + f) * ch
                    val l = pcm[i] / 32768f
                    out[2 * f] = l
                    out[2 * f + 1] = if (ch == 2) pcm[i + 1] / 32768f else l
                }
                left -= frames
                if (!emit(out, frames, rate)) return
            }
        } finally {
            runCatching { bs.close() }
        }
    }

    /** Find the first frame; if it's a Xing/Info frame with a LAME tag, work out what to trim. */
    private fun scanLame(inp: InputStream): Gapless? {
        val buf = ByteArray(64 * 1024)
        var n = readFully(inp, buf, 0, 10)
        var pos = 0L
        if (n == 10 && buf[0] == 'I'.code.toByte() && buf[1] == 'D'.code.toByte() && buf[2] == '3'.code.toByte()) {
            val size = ((buf[6].toInt() and 0x7f) shl 21) or ((buf[7].toInt() and 0x7f) shl 14) or
                ((buf[8].toInt() and 0x7f) shl 7) or (buf[9].toInt() and 0x7f)
            val footer = if (buf[5].toInt() and 0x10 != 0) 10 else 0
            var skip = size.toLong() + footer
            while (skip > 0) { val s = inp.skip(skip); if (s <= 0) return null; skip -= s }
            n = 0
        }
        n += readFully(inp, buf, n, buf.size - n)
        // find frame sync
        var i = 0
        while (i + 4 < n && !((buf[i].toInt() and 0xff) == 0xff && (buf[i + 1].toInt() and 0xe0) == 0xe0)) i++
        if (i + 200 > n) return null
        val b1 = buf[i + 1].toInt() and 0xff
        val b3 = buf[i + 3].toInt() and 0xff
        val mpeg1 = (b1 shr 3) and 3 == 3
        val mono = (b3 shr 6) == 3
        val spf = if (mpeg1) 1152 else 576
        val xoff = i + 4 + if (mpeg1) (if (mono) 17 else 32) else (if (mono) 9 else 17)
        val tag = String(buf, xoff, 4, Charsets.ISO_8859_1)
        if (tag != "Xing" && tag != "Info") return null
        fun be32(p: Int) = ((buf[p].toInt() and 0xff) shl 24) or ((buf[p + 1].toInt() and 0xff) shl 16) or
            ((buf[p + 2].toInt() and 0xff) shl 8) or (buf[p + 3].toInt() and 0xff)
        val flags = be32(xoff + 4)
        var p = xoff + 8
        var frames: Long? = null
        if (flags and 1 != 0) { frames = be32(p).toLong() and 0xffffffffL; p += 4 }
        if (flags and 2 != 0) p += 4
        if (flags and 4 != 0) p += 100
        if (flags and 8 != 0) p += 4
        // The Info frame itself decodes to one frame of silence: always skip it.
        // LAME writes "LAME3.100", ffmpeg's libmp3lame "Lavc60.31"/"Lavf..": same tag layout.
        val enc = if (p + 24 <= n) String(buf, p, 4, Charsets.ISO_8859_1) else ""
        if (enc != "LAME" && enc != "Lavc" && enc != "Lavf") return Gapless(spf.toLong(), null)
        val d = ((buf[p + 21].toInt() and 0xff) shl 4) or ((buf[p + 22].toInt() and 0xff) shr 4)
        val pad = ((buf[p + 22].toInt() and 0x0f) shl 8) or (buf[p + 23].toInt() and 0xff)
        val total = frames?.let { it * spf - d - pad }
        return Gapless(spf.toLong() + d + 529, total?.takeIf { it > 0 })
    }
}
