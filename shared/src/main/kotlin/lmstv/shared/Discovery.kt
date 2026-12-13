package lmstv.shared

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

data class FoundServer(val host: String, val name: String, val httpPort: Int)

/**
 * LMS UDP discovery (the same one Squeezebox players use): broadcast an 'e' packet to port 3483
 * asking for NAME and JSON (web port); each server answers with an 'E' packet of TLVs.
 * Doesn't reach a LAN from the emulator (it's behind NAT); works on a real device.
 */
suspend fun discoverServers(timeoutMs: Long = 3000): List<FoundServer> = withContext(Dispatchers.IO) {
    fun tag(t: String) = t.toByteArray(Charsets.US_ASCII) + byteArrayOf(0)
    val req = byteArrayOf('e'.code.toByte()) + tag("NAME") + tag("JSON") + tag("IPAD")
    val found = LinkedHashMap<String, FoundServer>()
    DatagramSocket().use { s ->
        s.broadcast = true
        s.soTimeout = 400
        val dest = InetAddress.getByName("255.255.255.255")
        repeat(2) { s.send(DatagramPacket(req, req.size, dest, 3483)) }
        val end = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(1500)
        while (System.currentTimeMillis() < end) {
            val p = DatagramPacket(buf, buf.size)
            try {
                s.receive(p)
            } catch (e: SocketTimeoutException) {
                continue
            }
            if (p.length < 1 || buf[0] != 'E'.code.toByte()) continue
            val tlv = HashMap<String, String>()
            var i = 1
            while (i + 5 <= p.length) {
                val t = String(buf, i, 4, Charsets.US_ASCII)
                val len = buf[i + 4].toInt() and 0xff
                if (i + 5 + len > p.length) break
                tlv[t] = String(buf, i + 5, len, Charsets.UTF_8)
                i += 5 + len
            }
            val host = tlv["IPAD"]?.takeIf { it.isNotBlank() } ?: p.address.hostAddress ?: continue
            Log.d("lmstv", "discovered $host $tlv")
            found[host] = FoundServer(host, tlv["NAME"] ?: host, tlv["JSON"]?.toIntOrNull() ?: 9000)
        }
    }
    found.values.toList()
}
