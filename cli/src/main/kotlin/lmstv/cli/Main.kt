package lmstv.cli

import lmstv.slim.PlayerConfig
import lmstv.slim.SlimClient
import lmstv.slim.parseMac
import lmstv.slim.randomMac
import java.net.InetAddress
import kotlin.system.exitProcess

/** usage: ./gradlew :cli:run --args="<lms-ip> [aa:bb:cc:dd:ee:ff]" */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        System.err.println("usage: <lms-ip> [mac]")
        exitProcess(1)
    }
    // Stable per-host MAC so the player keeps its identity (and settings) in LMS across runs.
    val host = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("cli")
    val mac = args.getOrNull(1)?.let(::parseMac) ?: randomMac(host.hashCode().toLong())
    SlimClient(args[0], 3483, PlayerConfig(mac, name = "LMS TV (cli)"), NullBackend()).run()
}
