package lmstv.slim

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.Random
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NetClockTest {
    /** Wi-Fi-like answers: round trips of 8-60 ms, uneven delay each way, now and then a very slow one. */
    private fun simulate(ppm: Double, minutes: Double, pollS: Double, seed: Long = 1): ClockFit.Result? {
        val rnd = Random(seed)
        val fit = ClockFit()
        var t = 0.0
        while (t < minutes * 60) {
            // Best of a burst of 3.
            var best: Triple<Long, Long, Long>? = null
            repeat(3) {
                val up = 4e-3 + rnd.nextDouble() * 10e-3 * (if (rnd.nextInt(10) == 0) 8 else 1)
                val down = 4e-3 + rnd.nextDouble() * 10e-3 * (if (rnd.nextInt(10) == 0) 8 else 1)
                val tSys = t + it * 0.15
                // network = system * (1 - ppm) + 123 s; the answer is stamped `up` after we send.
                val net = (tSys + up) * (1 - ppm * 1e-6) + 123.0
                val t0 = tSys; val t3 = tSys + up + down
                val off = (net - t0) / 2 + (net - t3) / 2
                val rtt = t3 - t0
                val s = Triple(((t0 + t3) / 2 * 1e9).toLong(), (off * 1e9).toLong(), (rtt * 1e9).toLong())
                if (best == null || s.third < best!!.third) best = s
            }
            fit.add(best!!.first, best!!.second, best!!.third)
            t += pollS
        }
        return fit.estimate()
    }

    @Test fun fitFindsClockRateThroughWifiNoise() {
        for ((ppm, seed) in listOf(37.0 to 1L, -52.0 to 2L, 3.0 to 3L)) {
            val r5 = simulate(ppm, 5.0, 15.0, seed)!!
            val r30 = simulate(ppm, 30.0, 32.0, seed)!!
            println("true %+.1f ppm: after 5 min %+.2f (+/-%.2f), after 30 min %+.2f (+/-%.2f)".format(ppm, r5.ppm, r5.sePpm, r30.ppm, r30.sePpm))
            // Its own error estimate must be honest (the player only uses it once that's under 2 ppm).
            assertTrue(abs(r5.ppm - ppm) < 3 * r5.sePpm && r5.sePpm < 8, "5 min: ${r5.ppm} +/- ${r5.sePpm}")
            assertTrue(abs(r30.ppm - ppm) < maxOf(0.6, 3 * r30.sePpm) && r30.sePpm < 0.6, "30 min: ${r30.ppm} +/- ${r30.sePpm}")
        }
    }

    @Test fun fitStartsAgainAfterAJump() {
        val fit = ClockFit()
        for (i in 0 until 10) fit.add(i * 15_000_000_000L, 5_000_000L, 10_000_000L)
        // The device slept 40 s: its clock stood still, so network time is 40 s further ahead.
        assertEquals(ClockFit.Added.RESET, fit.add(10 * 15_000_000_000L, 40_005_000_000L, 10_000_000L))
        assertNull(fit.estimate())
    }

    /** A tiny NTP server whose time runs [ppm] slower than this machine's clock. */
    private class FakeNtp(val ppm: Double) : AutoCloseable {
        val sock = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val base = System.nanoTime()
        init {
            thread(isDaemon = true) {
                val buf = ByteArray(48)
                while (!sock.isClosed) {
                    val p = DatagramPacket(buf, 48)
                    runCatching { sock.receive(p) }.onFailure { return@thread }
                    val now = System.nanoTime()
                    val net = 3_900_000_000L * 1_000_000_000L + ((now - base) * (1 - ppm * 1e-6)).toLong()
                    val sec = net / 1_000_000_000L
                    val frac = ((net % 1_000_000_000L) shl 32) / 1_000_000_000L
                    val ts = (sec shl 32) or frac
                    val out = ByteArray(48)
                    out[0] = 0x24; out[1] = 2
                    val b = ByteBuffer.wrap(out)
                    b.putLong(24, ByteBuffer.wrap(buf).getLong(40))
                    b.putLong(32, ts); b.putLong(40, ts)
                    sock.send(DatagramPacket(out, 48, p.socketAddress))
                }
            }
        }
        override fun close() = sock.close()
    }

    @Test fun measuresSystemClockAgainstServer() {
        FakeNtp(1500.0).use { srv ->
            var got: Double? = null
            val nc = NetClock({ listOf("127.0.0.1:1", "127.0.0.1:${srv.sock.localPort}") }, { println(it) },
                pollFastMs = 100, pollMs = 100, minSpanS = 4.0, maxSePpm = 50.0) { ppm, _, _ -> got = ppm }
            nc.start()
            val until = System.nanoTime() + 30_000_000_000L
            while (got == null && System.nanoTime() < until) Thread.sleep(100)
            nc.stop()
            val ppm = assertNotNull(got, "no measurement (${nc.status})")
            println("measured %+.1f ppm (server runs 1500 ppm slow, so our clock is +1500 against it)".format(ppm))
            assertTrue(abs(ppm - 1500) < 30, "measured $ppm")
            assertEquals("127.0.0.1:${srv.sock.localPort}", nc.server)
        }
    }
}
