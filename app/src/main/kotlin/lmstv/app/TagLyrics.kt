package lmstv.app

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Experimental: read lyrics straight from the audio file's tags, for files where LMS doesn't
 * return them. Streams the file from LMS (/music/<id>/download) and stops once the tags are read,
 * so only the start of the file is fetched (plus any embedded artwork that sits before the text).
 * Supports FLAC/Ogg-style Vorbis comments (LYRICS, UNSYNCEDLYRICS, SYNCEDLYRICS) and MP3 ID3v2
 * (USLT, and SYLT converted to LRC).
 */
object TagLyrics {
    private const val MAX_BYTES = 30L * 1024 * 1024

    suspend fun read(baseUrl: String, trackId: Int): String? = withContext(Dispatchers.IO) {
        val c = URL("$baseUrl/music/$trackId/download").openConnection() as HttpURLConnection
        c.connectTimeout = 5_000
        c.readTimeout = 15_000
        try {
            if (c.responseCode != 200) return@withContext null
            val input = DataInputStream(c.inputStream.buffered(64 * 1024))
            val magic = ByteArray(4)
            input.readFully(magic)
            val m = String(magic, Charsets.ISO_8859_1)
            when {
                m == "fLaC" -> flac(input)
                m.startsWith("ID3") -> id3(input, magic[3].toInt())
                else -> null
            }
        } catch (e: Exception) {
            Log.d("lmstv", "tag lyrics failed: $e")
            null
        } finally {
            c.disconnect()
        }
    }

    // ---- FLAC ----------------------------------------------------------------

    private fun flac(input: DataInputStream): String? {
        var read = 0L
        while (read < MAX_BYTES) {
            val h = input.readInt()
            val last = (h ushr 31) == 1
            val type = (h ushr 24) and 0x7f
            val len = h and 0xffffff
            read += 4 + len
            if (type == 4) return vorbis(ByteArray(len).also { input.readFully(it) })
            skipFully(input, len.toLong())
            if (last) break
        }
        return null
    }

    private fun vorbis(b: ByteArray): String? {
        var p = 0
        fun le32(): Int {
            val v = (b[p].toInt() and 0xff) or ((b[p + 1].toInt() and 0xff) shl 8) or
                ((b[p + 2].toInt() and 0xff) shl 16) or ((b[p + 3].toInt() and 0xff) shl 24)
            p += 4
            return v
        }
        p += le32() // vendor string
        val n = le32()
        val found = HashMap<String, String>()
        repeat(n) {
            val len = le32()
            if (len < 0 || p + len > b.size) return@repeat
            val kv = String(b, p, len, Charsets.UTF_8)
            p += len
            val eq = kv.indexOf('=')
            if (eq > 0) found.putIfAbsent(kv.substring(0, eq).uppercase(), kv.substring(eq + 1))
        }
        // Synced first: the caller's parser ranks LRC above plain anyway.
        return found["SYNCEDLYRICS"] ?: found["LYRICS"] ?: found["UNSYNCEDLYRICS"] ?: found["UNSYNCED LYRICS"]
    }

    // ---- MP3 / ID3v2 ---------------------------------------------------------

    private fun id3(input: DataInputStream, version: Int): String? {
        input.readUnsignedByte() // revision
        val flags = input.readUnsignedByte()
        val size = syncsafe(input.readInt())
        if (size <= 0 || size > MAX_BYTES) return null
        var tag = ByteArray(size).also { input.readFully(it) }
        if (flags and 0x80 != 0 && version < 4) tag = unsync(tag)

        var p = 0
        if (flags and 0x40 != 0) { // extended header
            val ext = int32(tag, 0)
            p += if (version >= 4) syncsafe(ext) else ext + 4
        }
        var plain: String? = null
        var synced: String? = null
        while (p + 10 <= tag.size && tag[p] != 0.toByte()) {
            val id = String(tag, p, 4, Charsets.ISO_8859_1)
            val raw = int32(tag, p + 4)
            val len = if (version >= 4) syncsafe(raw) else raw
            val start = p + 10
            if (len <= 0 || start + len > tag.size) break
            val body = tag.copyOfRange(start, start + len)
            when (id) {
                "USLT" -> if (plain == null) plain = uslt(body)
                "SYLT" -> if (synced == null) synced = sylt(body)
            }
            p = start + len
        }
        // USLT often holds LRC text itself; prefer whichever is timed.
        return synced ?: plain
    }

    private fun uslt(b: ByteArray): String? {
        if (b.size < 5) return null
        val enc = b[0].toInt()
        val descEnd = termEnd(b, 4, enc)
        return decode(b, descEnd, b.size, enc).ifBlank { null }
    }

    /** SYLT with millisecond stamps -> "[mm:ss.xx]line" text. */
    private fun sylt(b: ByteArray): String? {
        if (b.size < 7) return null
        val enc = b[0].toInt()
        if (b[4].toInt() != 2) return null // only absolute milliseconds
        var p = termEnd(b, 6, enc)
        val sb = StringBuilder()
        while (p < b.size) {
            val end = termStart(b, p, enc)
            val text = decode(b, p, end, enc).trim('\n', '\r')
            p = end + (if (enc == 1 || enc == 2) 2 else 1)
            if (p + 4 > b.size) break
            val ms = int32(b, p).toLong()
            p += 4
            sb.append("[%02d:%02d.%02d]%s\n".format(ms / 60000, (ms / 1000) % 60, (ms % 1000) / 10, text))
        }
        return sb.toString().ifBlank { null }
    }

    private fun termStart(b: ByteArray, from: Int, enc: Int): Int {
        if (enc == 1 || enc == 2) {
            var i = from
            while (i + 1 < b.size) { if (b[i] == 0.toByte() && b[i + 1] == 0.toByte()) return i; i += 2 }
            return b.size
        }
        var i = from
        while (i < b.size) { if (b[i] == 0.toByte()) return i; i++ }
        return b.size
    }

    private fun termEnd(b: ByteArray, from: Int, enc: Int): Int =
        (termStart(b, from, enc) + if (enc == 1 || enc == 2) 2 else 1).coerceAtMost(b.size)

    private fun decode(b: ByteArray, from: Int, to: Int, enc: Int): String {
        if (to <= from) return ""
        val cs = when (enc) {
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> Charsets.ISO_8859_1
        }
        return String(b, from, to - from, cs)
    }

    private fun int32(b: ByteArray, p: Int) =
        ((b[p].toInt() and 0xff) shl 24) or ((b[p + 1].toInt() and 0xff) shl 16) or
            ((b[p + 2].toInt() and 0xff) shl 8) or (b[p + 3].toInt() and 0xff)

    private fun syncsafe(v: Int) =
        (v and 0x7f) or ((v shr 8 and 0x7f) shl 7) or ((v shr 16 and 0x7f) shl 14) or ((v shr 24 and 0x7f) shl 21)

    private fun unsync(b: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(b.size)
        var i = 0
        while (i < b.size) {
            out.write(b[i].toInt())
            if (b[i] == 0xff.toByte() && i + 1 < b.size && b[i + 1] == 0.toByte()) i++
            i++
        }
        return out.toByteArray()
    }

    private fun skipFully(input: InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val s = input.skip(left)
            if (s <= 0) { if (input.read() < 0) return; left-- } else left -= s
        }
    }
}
