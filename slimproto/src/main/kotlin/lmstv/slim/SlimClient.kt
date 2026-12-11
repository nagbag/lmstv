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
 * Minimal SlimProto player. run() blocks and reconnects until close().
 * No gapless, no sync-group support, no UDP discovery (yet).
 */
class SlimClient(
    private val server: String,
    private val port: Int = 3483,
    private val config: PlayerConfig,
    private val backend: AudioBackend,
    private val log: (String) -> Unit = { println(it) },
) {
    @Volatile private var running = true
    @Volatile private var socket: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var serverAddress = server

    private fun daemon(name: String) = ThreadFactory { Thread(it, name).apply { isDaemon = true } }
    private val writer = Executors.newSingleThreadExecutor(daemon("slim-writer"))
    private val ticker = Executors.newSingleThreadScheduledExecutor(daemon("slim-ticker"))

    init {
        backend.listener = { ev -> sendStat(ev) }
    }

    fun run() {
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
            backend.stop()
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
            "aude" -> backend.setEnabled(
                f.payload.size >= 2 && (f.payload[0].toInt() != 0 || f.payload[1].toInt() != 0)
            )
            "setd" -> if (f.payload.size == 1 && f.payload[0].toInt() == 0) send(Out.setdName(config.name))
            "vers" -> log("server version ${String(f.payload, Charsets.ISO_8859_1)}")
            else -> {} // ledc, visu, grfe, grfb, i2cc, cont, serv ... not needed for a headless player
        }
    }

    private fun handleStrm(s: Strm) {
        if (s.command != 't') log("strm '${s.command}' autostart='${s.autostart}' format='${s.format}'")
        when (s.command) {
            's' -> {
                val host = if (s.serverIp == 0) serverAddress else ipToString(s.serverIp)
                val path = Regex("""^\S+\s+(\S+)""").find(s.request)?.groupValues?.get(1) ?: "/"
                val gain = if (s.replayGain == 0L) 1f else (s.replayGain / 65536f).coerceAtMost(1f)
                val req = StreamRequest(host, s.serverPort, path, s.request, s.format, gain)
                log("stream -> ${req.url}")
                backend.start(req, autostart = s.autostart == '1' || s.autostart == '3')
            }
            // The 32-bit "replay gain" field doubles as a time for p/u/a.
            'p' -> {
                val ms = s.replayGain
                if (ms in 1L..10_000L) {
                    log("sync: pause for ${ms}ms")
                    backend.pauseFor(ms)            // sync correction: no STMp, we carry on by ourselves
                } else {
                    backend.pause(); sendStat(StatEvent.Paused)
                }
            }
            'u' -> {
                val at = s.replayGain
                val delay = if (at == 0L) 0L else (at.toInt() - jiffies()).toLong()
                if (delay in 1L..10_000L) {
                    log("sync: start in ${delay}ms")
                    backend.resumeAfter(delay)
                } else {
                    backend.resume()
                }
                sendStat(StatEvent.Resumed)
            }
            'a' -> {
                val ms = s.replayGain
                log("sync: skip ahead ${ms}ms")
                if (ms in 1L..10_000L) backend.skipAhead(ms)
            }
            'q', 'f' -> { backend.stop(); sendStat(StatEvent.Flushed) }
            't' -> sendStat(StatEvent.Timer, serverTimestamp = s.replayGain, quiet = true)
            else -> log("unhandled strm command '${s.command}'")
        }
    }

    private fun handleAudg(p: ByteArray) {
        if (p.size < 18 || !config.softwareVolume) return
        val b = ByteBuffer.wrap(p)
        val adjust = p[8].toInt() != 0
        fun gain(off: Int) = if (adjust) ((b.getInt(off).toLong() and 0xFFFFFFFFL) / 65536f).coerceIn(0f, 1f) else 1f
        backend.setGain(gain(10), gain(14))
    }

    // ---- outbound ----------------------------------------------------------

    private fun sendStat(ev: StatEvent, serverTimestamp: Long = 0, quiet: Boolean = false) {
        if (!quiet) log("-> ${ev.code}")
        send(Out.stat(ev.code, backend.snapshot(), serverTimestamp))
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
