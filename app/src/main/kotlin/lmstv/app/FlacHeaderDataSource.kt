package lmstv.app

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * When LMS seeks inside a native FLAC file (also when a sync group changes) it streams raw FLAC
 * frames from the middle of the file with no "fLaC" header. squeezelite copes; ExoPlayer can't
 * recognise the stream, fails, we report "not supported" and LMS skips to the next track.
 *
 * This wraps the HTTP source: if a stream starts with a FLAC frame instead of "fLaC", it builds a
 * minimal header (STREAMINFO) from that first frame and puts it in front. [onOffsetMs] gets the
 * time of the first frame, because ExoPlayer then reports positions from the file start.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class FlacHeaderDataSource(
    private val upstream: DataSource,
    private val onOffsetMs: (Long) -> Unit,
) : DataSource {
    private var prefix = ByteArray(0)
    private var prefixPos = 0

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val len = upstream.open(dataSpec)
        Log.d("lmstv", "http open ${dataSpec.uri}")
        prefixPos = 0
        // Only touch the start of a stream.
        if (dataSpec.position != 0L) { prefix = ByteArray(0); return len }

        val peek = ByteArray(32)
        var n = 0
        while (n < peek.size) {
            val r = upstream.read(peek, n, peek.size - n)
            if (r == C.RESULT_END_OF_INPUT) break
            n += r
        }
        val head = peek.copyOf(n)
        val hex = head.take(16).joinToString(" ") { "%02x".format(it) }
        Log.d("lmstv", "first bytes: $hex")

        val header = if (isFlacFrame(head)) buildHeader(head) else null
        prefix = if (header != null) header + head else head
        return if (header != null || len == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else len
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (prefixPos < prefix.size) {
            val n = minOf(length, prefix.size - prefixPos)
            System.arraycopy(prefix, prefixPos, buffer, offset, n)
            prefixPos += n
            return n
        }
        return upstream.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
    override fun close() { upstream.close() }

    private fun isFlacFrame(b: ByteArray) =
        b.size >= 16 && (b[0].toInt() and 0xff) == 0xff && (b[1].toInt() and 0xfe) == 0xf8

    /** "fLaC" + a last-block STREAMINFO matching the frame's format, or null if it can't tell. */
    private fun buildHeader(f: ByteArray): ByteArray? {
        fun u(i: Int) = f[i].toInt() and 0xff
        val variable = (u(1) and 1) == 1
        val bsCode = u(2) shr 4
        val srCode = u(2) and 0x0f
        val chCode = u(3) shr 4
        val bpsCode = (u(3) shr 1) and 0x07

        // UTF-8 style coded frame/sample number
        var i = 4
        val first = u(i++)
        var extra = when {
            first and 0x80 == 0 -> 0
            first and 0xe0 == 0xc0 -> 1
            first and 0xf0 == 0xe0 -> 2
            first and 0xf8 == 0xf0 -> 3
            first and 0xfc == 0xf8 -> 4
            first and 0xfe == 0xfc -> 5
            first == 0xfe -> 6
            else -> return null
        }
        var num = (if (extra == 0) first else first and (0x7f shr (extra + 1))).toLong()
        while (extra-- > 0) num = (num shl 6) or (u(i++) and 0x3f).toLong()

        val blockSize = when (bsCode) {
            1 -> 192
            in 2..5 -> 576 shl (bsCode - 2)
            6 -> u(i++) + 1
            7 -> ((u(i++) shl 8) or u(i++)) + 1
            in 8..15 -> 256 shl (bsCode - 8)
            else -> return null
        }
        val rate = when (srCode) {
            1 -> 88200; 2 -> 176400; 3 -> 192000; 4 -> 8000; 5 -> 16000; 6 -> 22050
            7 -> 24000; 8 -> 32000; 9 -> 44100; 10 -> 48000; 11 -> 96000
            12 -> u(i) * 1000
            13 -> (u(i) shl 8) or u(i + 1)
            14 -> ((u(i) shl 8) or u(i + 1)) * 10
            else -> return null // 0 = "see STREAMINFO", which we don't have
        }
        val channels = when (chCode) { in 0..7 -> chCode + 1; in 8..10 -> 2; else -> return null }
        val bps = when (bpsCode) { 1 -> 8; 2 -> 12; 4 -> 16; 5 -> 20; 6 -> 24; 7 -> 32; else -> return null }

        val firstSample = if (variable) num else num * blockSize
        val offsetMs = firstSample * 1000 / rate
        Log.d("lmstv", "headerless FLAC: ${rate}Hz ${channels}ch ${bps}bit block=$blockSize start=${offsetMs}ms; adding header")
        onOffsetMs(offsetMs)

        val minBlock = if (variable) 16 else blockSize
        val maxBlock = if (variable) 65535 else blockSize
        val out = java.io.ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0x80.toByte(), 0, 0, 34)) // last metadata block, STREAMINFO, 34 bytes
        out.write(byteArrayOf((minBlock shr 8).toByte(), minBlock.toByte(), (maxBlock shr 8).toByte(), maxBlock.toByte()))
        out.write(ByteArray(6)) // min/max frame size unknown
        // 20 bits rate, 3 bits channels-1, 5 bits bps-1, 36 bits total samples (0 = unknown)
        val packed = (rate.toLong() shl 44) or ((channels - 1).toLong() shl 41) or ((bps - 1).toLong() shl 36)
        for (s in 56 downTo 0 step 8) out.write((packed shr s).toInt() and 0xff)
        out.write(ByteArray(16)) // MD5 unknown
        return out.toByteArray()
    }
}
