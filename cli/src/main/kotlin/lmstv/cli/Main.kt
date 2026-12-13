package lmstv.cli

import lmstv.slim.PcmEngine
import lmstv.slim.PlayerConfig
import lmstv.slim.SimSink
import lmstv.slim.SlimClient
import lmstv.slim.parseMac
import lmstv.slim.randomMac
import java.io.File
import java.net.InetAddress
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Desktop player for testing: the real engine with a simulated DAC (no sound).
 *
 * usage: <lms-ip> [--mac aa:bb:cc:dd:ee:ff] [--name NAME] [--drift PPM] [--clicks FILE] [--android 1] [--downstream MS] [--calibrate 1] [--inaccurate 1] [--delay MS]
 *  --drift   make the simulated DAC clock run PPM fast (or slow if negative)
 *  --clicks  every 2 s, write the System.nanoTime of every click heard so far (one per line)
 *  --android simulate Android AudioTrack timing quirks
 */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        System.err.println("usage: <lms-ip> [--mac aa:bb:cc:dd:ee:ff] [--name NAME] [--drift PPM] [--clicks FILE]")
        exitProcess(1)
    }
    val opts = args.drop(1).chunked(2).associate { it[0].removePrefix("--") to it.getOrElse(1) { "" } }
    // Stable per-host MAC so the player keeps its identity (and settings) in LMS across runs.
    val host = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("cli")
    val mac = opts["mac"]?.let(::parseMac) ?: randomMac(host.hashCode().toLong())
    val name = opts["name"] ?: "LMS TV (cli)"
    val drift = opts["drift"]?.toDouble() ?: 0.0
    // --android: behave like an Android AudioTrack (start threshold, late and jittery timestamps).
    // --downstream MS: latency after the play head (default 30; a TV on HDMI can be 150+).
    val downstream = opts["downstream"]?.toInt() ?: 30
    val sink = if (opts.containsKey("android")) SimSink(
        driftPpm = drift, capture = false, bufferMs = maxOf(300, 130 + downstream), startThresholdMs = 100, timestampDelayMs = 400,
        downstreamMs = downstream, timestampUpdateMs = 20, timestampJitterMs = 0.5,
    ) else SimSink(driftPpm = drift, capture = false)
    val log: (String) -> Unit = { System.out.println("${System.nanoTime() / 1_000_000} [$name] $it"); System.out.flush() }
    val engine = PcmEngine(sink, log)
    // --calibrate 1: sync check mode (leave out the odd half-second clicks of the click track).
    if (opts.containsKey("calibrate")) engine.calibration = true
    // --delay MS: the app's delay setting. Set a + value in LMS too (playDelay); a - value is held by the engine.
    opts["delay"]?.let { engine.playDelayMs = it.toLong() }
    opts["clicks"]?.let { path ->
        thread(isDaemon = true, name = "clicks") {
            while (true) {
                Thread.sleep(2000)
                val clicks = sink.heardClickTimes()
                if (clicks.isEmpty()) continue
                val f = File("$path.tmp")
                f.writeText(clicks.joinToString("\n", postfix = "\n"))
                f.renameTo(File(path))
            }
        }
    }
    SlimClient(args[0], 3483, PlayerConfig(mac, name = name, accuratePlayPoints = !opts.containsKey("inaccurate")), engine, log).run()
}
