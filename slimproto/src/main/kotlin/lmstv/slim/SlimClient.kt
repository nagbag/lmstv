package lmstv.slim

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/**
 * SlimProto control connection: turns LMS commands into [PcmEngine] calls and engine events
 * into STAT frames. run() blocks and reconnects until close().
 */
class SlimClient(
    private val server: String,
    private val port: Int = 3483,
    private val config: PlayerConfig,
    private val engine: PcmEngine,
    private val log: (String) -> Unit = { println(it) },
) {
    @Volatile private var running = true
    @Volatile private var socket: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var serverAddress = server
    @Volatile var connected = false; private set

    private fun daemon(name: String) = ThreadFactory { Thread(it, name).apply { isDaemon = true } }
    private val writer = Executors.newSingleThreadExecutor(daemon("slim-writer"))
    private val ticker = Executors.newSingleThreadScheduledExecutor(daemon("slim-ticker"))

    init {
        engine.listener = { ev -> sendStat(ev) }
        engine.onHeaders = { h -> send(Out.frame("RESP", h.toByteArray(Charsets.ISO_8859_1))) }
        engine.onMetadata = { m -> send(Out.frame("META", m)) }
        engine.onDisconnect = { reason -> send(Out.frame("DSCO", byteArrayOf(reason.toByte()))) }
    }

    fun run() {
        // A STAT every second keeps LMS's play point fresh (sync needs one < 3 s old).
        ticker.scheduleAtFixedRate({
            try { if (out != null) sendStat(StatEvent.Timer, quiet = true) } catch (_: Exception) {}
        }, 1, 1, TimeUnit.SECONDS)

        while (running) {
            try {
                session()
            } catch (e: Exception) {
                if (running) log("connection lost: ${e.message}")
            }
            out = null
            connected = false
            engine.stop()
            if (running) try { Thread.sleep(3_000) } catch (_: InterruptedException) {}
        }
    }

    fun close() {
        running = false
        try { socket?.close() } catch (_: IOException) {}
        ticker.shutdownNow()
        writer.shutdown()
    }

    private fun session() {
        val s = Socket()
        socket = s
        s.use {
            it.connect(InetSocketAddress(server, port), 5_000)
            it.tcpNoDelay = true
            it.keepAlive = true
            serverAddress = it.inetAddress.hostAddress ?: server
            out = it.getOutputStream()
            connected = true
            log("connected to $serverAddress:$port as ${macToString(config.mac)}")
            send(Out.helo(config, reconnect = false))
            val input = DataInputStream(BufferedInputStream(it.getInputStream()))
            while (running) handle(input.readServerFrame())
        }
    }

    // ---- inbound -----------------------------------------------------------

    private fun handle(f: ServerFrame) {
        when (f.opcode) {
            "strm" -> handleStrm(parseStrm(f.payload))
            "audg" -> handleAudg(f.payload)
            "setd" -> if (f.payload.size == 1 && f.payload[0].toInt() == 0) send(Out.setdName(config.name))
            "vers" -> log("server version ${String(f.payload, Charsets.ISO_8859_1)}")
            else -> {} // aude, ledc, visu, grfe, grfb, i2cc, cont, serv ... not needed for a headless player
        }
    }

    private fun handleStrm(s: Strm) {
        if (s.command != 't') log("strm '${s.command}'" + when (s.command) {
            's' -> " autostart='${s.autostart}' format='${s.format}'"
            'p', 'u', 'a' -> " ${s.replayGain}"
            else -> ""
        })
        when (s.command) {
            's' -> {
                val host = if (s.serverIp == 0) serverAddress else ipToString(s.serverIp)
                engine.start(s, host, s.serverPort)
            }
            // The 32-bit "replay gain" field doubles as a time for p/u/a.
            'p' -> {
                val ms = s.replayGain
                if (ms in 1L..10_000L) {
                    engine.pauseFor(ms)            // sync correction: no STMp, we carry on by ourselves
                } else {
                    engine.pause(); sendStat(StatEvent.Paused)
                    // The audio already queued keeps playing for a moment. When LMS resumes a
                    // synced group it lines players up by where each one stopped (its last
                    // STAT), so tell it as soon as the last sample has been heard.
                    val tail = engine.unheardMs()
                    for (extra in longArrayOf(40, 400)) ticker.schedule({
                        try { if (out != null) sendStat(StatEvent.Timer, quiet = true) } catch (_: Exception) {}
                    }, tail + extra, TimeUnit.MILLISECONDS)
                }
            }
            'u' -> {
                val at = s.replayGain
                val atNanos = if (at == 0L) null else {
                    val delayMs = at.toInt() - jiffies()          // u32 player clock, wraps
                    if (delayMs in -2_000..10_000) SysClock.nanoTime() + delayMs * 1_000_000L else null
                }
                engine.resume(atNanos)
                sendStat(StatEvent.Resumed)
            }
            'a' -> {
                val ms = s.replayGain
                if (ms in 1L..10_000L) engine.skipAhead(ms)
            }
            'q', 'f' -> engine.stop { sendStat(StatEvent.Flushed) }
            't' -> sendStat(StatEvent.Timer, serverTimestamp = s.replayGain, quiet = true)
            else -> log("unhandled strm command '${s.command}'")
        }
    }

    private fun handleAudg(p: ByteArray) {
        if (p.size < 18) return
        if (!config.softwareVolume) { engine.setGain(1f, 1f); return }
        val b = ByteBuffer.wrap(p)
        val adjust = p[8].toInt() != 0
        fun gain(off: Int) = if (adjust) ((b.getInt(off).toLong() and 0xFFFFFFFFL) / 65536f).coerceIn(0f, 1f) else 1f
        engine.setGain(gain(10), gain(14))
    }

    // ---- outbound ----------------------------------------------------------

    private fun sendStat(ev: StatEvent, serverTimestamp: Long = 0, quiet: Boolean = false) {
        if (!quiet) log("-> ${ev.code}")
        // Snapshot right before queueing: the jiffies must be as close as possible to the send.
        send(Out.stat(ev.code, engine.snapshot(), serverTimestamp))
    }

    /** Never writes on the caller's thread (Android forbids network on main). */
    private fun send(bytes: ByteArray) {
        val o = out ?: return
        try {
            writer.execute {
                try { o.write(bytes); o.flush() } catch (e: IOException) { log("write failed: ${e.message}") }
            }
        } catch (_: Exception) {} // executor shut down
    }
}
