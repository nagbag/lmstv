package lmstv.slim

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Measures how fast this device's system clock runs against network time (NTP), so the player
 * can play at the speed of real time rather than at the speed of its own clock.
 *
 * Why: LMS only corrects a synced player once it's 10 ms or more out (a fixed limit), and
 * device clocks differ by tens of ppm (a few ms a minute). Each player locking its audio to its
 * own clock still leaves them drifting apart by that much. Locked to one shared clock, every
 * lmstv player in the group runs at the same speed and they stay together.
 *
 * Asks the servers in turn ([servers], "host" or "host:port"; first one that answers is kept).
 * Each poll is a short burst; the quickest answer (least Wi-Fi delay) is kept. The rate comes
 * from a straight-line fit through the last [WINDOW_S] seconds of those ([ClockFit]).
 */
class NetClock(
    private val servers: () -> List<String>,
    private val log: (String) -> Unit = {},
    /** Poll intervals (first 10 minutes, then) and the span needed before a rate is used: for tests. */
    private val pollFastMs: Long = 15_000,
    private val pollMs: Long = 32_000,
    private val minSpanS: Double = MIN_SPAN_S,
    private val maxSePpm: Double = MAX_SE_PPM,
    /** New measurement: ppm (+ = system clock runs fast), its standard error, and the server. */
    private val onRate: (ppm: Double, sePpm: Double, server: String) -> Unit,
) {
    @Volatile private var running = true
    private var thread: Thread? = null
    private val fit = ClockFit()

    /** Latest usable measurement, for the UI. */
    @Volatile var ppm: Double? = null; private set
    @Volatile var sePpm: Double? = null; private set
    @Volatile var server: String? = null; private set
    /** Seconds of measurements behind [ppm]. */
    @Volatile var spanS = 0.0; private set
    /** Round trip of the best recent answer (ms), for the UI. */
    @Volatile var rttMs: Double? = null; private set
    /** Why there's no measurement, if there isn't (for the UI). */
    @Volatile var status = "starting"; private set

    fun start() {
        thread = Thread({ loop() }, "netclock").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
    }

    private fun loop() {
        var idx = 0
        var failures = 0
        var lastLog = 0L
        val started = SysClock.nanoTime()
        DatagramSocket().use { sock ->
            sock.soTimeout = 700
            while (running) {
                val list = servers().filter { it.isNotBlank() }
                if (list.isEmpty()) { sleep(10_000); continue }
                if (idx >= list.size) idx = 0
                val srv = list[idx]
                val best = runCatching { burst(sock, srv) }.getOrElse { e ->
                    if (e is InterruptedException) return
                    null
                }
                if (best == null) {
                    failures++
                    status = "no answer from $srv"
                    if (failures >= 2) {
                        // Next server; its delay is different, so start the fit again.
                        failures = 0
                        idx = (idx + 1) % list.size
                        if (list.size > 1) { fit.clear(); log("network time: no answer from $srv, trying ${list[idx]}") }
                        sleep(2_000)
                    } else sleep(3_000)
                    continue
                }
                failures = 0
                if (server != srv) { if (server != null) fit.clear(); server = srv; log("network time from $srv") }
                rttMs = best.rttNanos / 1e6
                val res = fit.add(best.atNanos, best.offsetNanos, best.rttNanos)
                if (res == ClockFit.Added.RESET) log("network time: the clock jumped (device slept?): measuring again")
                val r = fit.estimate()
                if (r != null) {
                    spanS = r.spanS
                    if (r.sePpm <= maxSePpm && r.spanS >= minSpanS) {
                        ppm = r.ppm; sePpm = r.sePpm; status = "ok"
                        onRate(r.ppm, r.sePpm, srv)
                        val now = SysClock.nanoTime()
                        if (now - lastLog > 300_000_000_000L) {
                            lastLog = now
                            log("system clock %+.2f ppm vs network time (+/-%.2f, %d s, %s, round trip %.1f ms)"
                                .format(r.ppm, r.sePpm, r.spanS.toLong(), srv, best.rttNanos / 1e6))
                        }
                    } else status = "measuring (%d s)".format(r.spanS.toLong())
                } else status = "measuring"
                // Poll quickly at first so a rate is known within a few minutes, then calmly.
                val age = SysClock.nanoTime() - started
                sleep(when {
                    age < 180_000_000_000L -> pollFastMs * 2 / 5
                    age < 600_000_000_000L -> pollFastMs
                    else -> pollMs
                })
            }
        }
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { }
    }

    private class Sample(val atNanos: Long, val offsetNanos: Long, val rttNanos: Long)

    /** A few queries; the one with the shortest round trip. */
    private fun burst(sock: DatagramSocket, srv: String): Sample? {
        val hostPort = srv.count { it == ':' } == 1
        val host = if (hostPort) srv.substringBefore(':') else srv
        val port = if (hostPort) srv.substringAfter(':').toIntOrNull() ?: 123 else 123
        val addr = InetSocketAddress(InetAddress.getByName(host), port)
        var best: Sample? = null
        repeat(BURST) { i ->
            if (!running) return best
            if (i > 0) Thread.sleep(150)
            val s = query(sock, addr) ?: return@repeat
            if (best == null || s.rttNanos < best!!.rttNanos) best = s
        }
        return best
    }

    private val buf = ByteArray(48)

    private fun query(sock: DatagramSocket, addr: InetSocketAddress): Sample? {
        val req = ByteArray(48)
        req[0] = 0x23   // LI 0, version 4, client
        // Our transmit time is only an id the server echoes back.
        val cookie = System.nanoTime() xor 0x5DEECE66DL
        ByteBuffer.wrap(req, 40, 8).putLong(cookie)
        val t0 = SysClock.nanoTime()
        sock.send(DatagramPacket(req, 48, addr))
        val deadline = t0 + 700_000_000L
        while (true) {
            val p = DatagramPacket(buf, 48)
            try { sock.receive(p) } catch (_: java.net.SocketTimeoutException) { return null }
            val t3 = SysClock.nanoTime()
            if (p.length < 48) { if (t3 > deadline) return null else continue }
            val b = ByteBuffer.wrap(buf)
            val mode = buf[0].toInt() and 7
            val li = (buf[0].toInt() shr 6) and 3
            val stratum = buf[1].toInt() and 0xff
            if (b.getLong(24) != cookie) { if (t3 > deadline) return null else continue }   // an old answer
            if (mode != 4 || li == 3 || stratum == 0 || stratum > 15) return null        // unsynced / kiss of death
            val t1 = ntpNanos(b.getLong(32))
            val t2 = ntpNanos(b.getLong(40))
            val rtt = (t3 - t0) - (t2 - t1)
            if (rtt < 0 || rtt > 1_000_000_000L) return null
            // Offset (network time - our clock) at the middle of the round trip.
            val offset = (t1 - t0) / 2 + (t2 - t3) / 2
            return Sample(t0 / 2 + t3 / 2, offset, rtt)
        }
    }

    /** NTP timestamp (seconds since 1900 . fraction) as nanoseconds since 1900 (fits a Long). */
    private fun ntpNanos(ts: Long): Long {
        val sec = ts ushr 32
        val frac = ts and 0xffffffffL
        return sec * 1_000_000_000L + (frac * 1_000_000_000L ushr 32)
    }

    companion object {
        const val BURST = 3
        /** Use a measurement once its standard error is below this. */
        const val MAX_SE_PPM = 2.0
        /** ... and it covers at least this long. */
        const val MIN_SPAN_S = 90.0
        const val WINDOW_S = 2400.0

        /** One line for Settings: the system clock against network time, or why it isn't known yet. */
        fun describe(nc: NetClock?, inUsePpm: Double?): String {
            val p = nc?.ppm
            return when {
                nc == null -> "Network time: player not running"
                p != null -> "System clock vs network time: %+.1f ppm, accurate to %.1f (%s, %.0f ms away)"
                    .format(p, nc.sePpm ?: 0.0, nc.server ?: "?", nc.rttMs ?: 0.0)
                inUsePpm != null -> "System clock vs network time: %+.1f ppm from last time; measuring again (%s)".format(inUsePpm, nc.status)
                else -> "Network time: ${nc.status} (locks on after 2 to 3 minutes)"
            }
        }

        /** Servers to use: the LMS box itself first (best: same LAN, and its clock is LMS's), then public ones. */
        fun defaultServers(lmsHost: String?) =
            listOfNotNull(lmsHost?.takeIf { it.isNotBlank() }, "time.google.com", "time.cloudflare.com", "pool.ntp.org")
    }
}

/**
 * Straight-line fit of offset (network time - system clock) against system clock time. The
 * slope is how fast the system clock runs. Answers delayed on the way (longer round trip than
 * the best) are left out; what's left is fitted, points far off the line are dropped, and it's
 * fitted again.
 */
class ClockFit(private val windowS: Double = NetClock.WINDOW_S) {
    private class P(val t: Long, val off: Long, val rtt: Long)
    private val pts = ArrayDeque<P>()

    class Result(val ppm: Double, val sePpm: Double, val spanS: Double, val n: Int)
    enum class Added { OK, RESET }

    fun clear() = pts.clear()

    fun add(atNanos: Long, offsetNanos: Long, rttNanos: Long): Added {
        var res = Added.OK
        // A jump (the device slept, so the system clock stood still): start again. Only judged
        // on quick answers, as a slow one can be off by up to half its round trip.
        val minRtt = pts.minOfOrNull { it.rtt }
        fun quick(rtt: Long) = minRtt == null || rtt <= minRtt + maxOf(5_000_000L, minRtt / 2)
        if (quick(rttNanos)) {
            val last = pts.lastOrNull { quick(it.rtt) }
            if (last != null) {
                val dt = (atNanos - last.t) / 1e9
                if (abs(offsetNanos - last.off) > 30_000_000L + (dt * 500e-6 * 1e9).toLong()) { pts.clear(); res = Added.RESET }
            }
        }
        pts.addLast(P(atNanos, offsetNanos, rttNanos))
        while (pts.size > 2 && (atNanos - pts.first().t) / 1e9 > windowS) pts.removeFirst()
        return res
    }

    fun estimate(): Result? {
        if (pts.size < 6) return null
        val minRtt = pts.minOf { it.rtt }
        // The quicker half of the answers: the delay there and back is most even for those.
        val cutoff = pts.map { it.rtt }.sorted()[maxOf(5, pts.size / 2)].coerceAtMost(pts.maxOf { it.rtt })
        var use = pts.filter { it.rtt <= cutoff }
        if (use.size < 6) return null
        // Weighted: an answer's offset can be off by up to half its extra delay.
        fun w(p: P): Double { val e = (p.rtt - minRtt) / 2e9; return 1.0 / (BASE_S * BASE_S + e * e / 3) }
        var r = fitLine(use, ::w) ?: return null
        // Drop anything more than 3 sigma off the line, once, and fit again.
        val keep = use.filter { abs(residual(it, r)) * sqrt(w(it)) <= 3 * maxOf(1.0, r.scale) }
        if (keep.size >= 6 && keep.size < use.size) { use = keep; r = fitLine(use, ::w) ?: return null }
        val span = (use.maxOf { it.t } - use.minOf { it.t }) / 1e9
        // slope = d(network - system)/d(system) = -(system clock rate error).
        return Result(-r.slope * 1e6, r.se * 1e6, span, use.size)
    }

    private class Line(val t0: Long, val off0: Double, val icept: Double, val slope: Double, val se: Double, val scale: Double)

    private fun residual(p: P, l: Line): Double {
        val t = (p.t - l.t0) / 1e9
        return p.off / 1e9 - l.off0 - (l.icept + l.slope * t)
    }

    /** Weighted least squares; [Line.se] scaled by the actual scatter (if larger than the weights say). */
    private fun fitLine(ps: List<P>, w: (P) -> Double): Line? {
        val t0 = ps.first().t
        val off0 = ps.first().off / 1e9
        var sw = 0.0; var st = 0.0; var sy = 0.0
        for (p in ps) { val wi = w(p); sw += wi; st += wi * (p.t - t0) / 1e9; sy += wi * (p.off / 1e9 - off0) }
        val tm = st / sw; val ym = sy / sw
        var sxx = 0.0; var sxy = 0.0
        for (p in ps) {
            val wi = w(p); val t = (p.t - t0) / 1e9 - tm; val y = p.off / 1e9 - off0 - ym
            sxx += wi * t * t; sxy += wi * t * y
        }
        if (sxx <= 0) return null
        val slope = sxy / sxx
        val icept = ym - slope * tm
        var chi2 = 0.0
        for (p in ps) {
            val t = (p.t - t0) / 1e9; val e = p.off / 1e9 - off0 - (icept + slope * t)
            chi2 += w(p) * e * e
        }
        val scale = sqrt(chi2 / maxOf(1, ps.size - 2))
        val se = maxOf(1.0, scale) / sqrt(sxx)
        return Line(t0, off0, icept, slope, se, scale)
    }

    companion object {
        /** Error of even the quickest answer (s). */
        const val BASE_S = 0.4e-3
    }
}
