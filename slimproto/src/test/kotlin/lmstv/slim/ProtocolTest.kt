package lmstv.slim

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

class ProtocolTest {
    @Test fun statFrameSize() {
        val f = Out.stat("STMt", PlaybackSnapshot(), 0)
        assertEquals(61, f.size)
        assertEquals(53, ByteBuffer.wrap(f).getInt(4))
    }

    @Test fun heloLengthMatches() {
        val f = Out.helo(PlayerConfig(randomMac()), reconnect = false)
        assertEquals(f.size - 8, ByteBuffer.wrap(f).getInt(4))
    }

    @Test fun parsesStrmStart() {
        val req = "GET /stream.mp3?player=aa HTTP/1.0\r\n\r\n"
        val b = ByteBuffer.allocate(24 + req.length)
        b.put('s'.code.toByte()).put('1'.code.toByte()).put('f'.code.toByte())
        b.put(ByteArray(11))
        b.putInt(0).putShort(9000).putInt(0)
        b.put(req.toByteArray())
        val s = parseStrm(b.array())
        assertEquals('s', s.command)
        assertEquals('1', s.autostart)
        assertEquals('f', s.format)
        assertEquals(9000, s.serverPort)
        assertEquals(req, s.request)
    }

    @Test fun macRoundTrip() {
        val m = randomMac()
        assertEquals(macToString(m), macToString(parseMac(macToString(m))))
    }
}
