package lmstv.phone

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import lmstv.shared.FoundServer
import lmstv.shared.discoverServers

private const val SYNC_PAGE = "https://nagbag.github.io/lmstv/sync/?player=phone"
private const val SYNC_TRACK = "https://nagbag.github.io/lmstv/sync/synccheck.flac"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The player was on when the app was last used (or killed): bring it back.
        if (PhonePrefs.playerOn(this) && PhonePrefs.server(this) != null && !PlayerService.running.value) {
            runCatching { PlayerService.start(this) }
        }
        setContent { PhoneApp() }
    }
}

@Composable
private fun appColors(): ColorScheme {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    return when {
        Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(ctx)
        Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
}

private fun signedMs(v: Int) = (if (v > 0) "+" else "") + "$v ms"

@Composable
fun PhoneApp() {
    val ctx = LocalContext.current
    val on by PlayerService.running.collectAsState()

    var server by remember { mutableStateOf(PhonePrefs.server(ctx)) }
    var httpPort by remember { mutableIntStateOf(PhonePrefs.httpPort(ctx)) }
    val mac = remember { PhonePrefs.mac(ctx) }
    val lms = remember(server, httpPort) { server?.let { Lms(it, httpPort, mac) } }

    // Ticks once a second while the screen is open: readouts and LMS status.
    var tick by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf<PlayerStatus?>(null) }
    LaunchedEffect(lms, on) {
        while (true) {
            tick++
            status = if (on && lms != null && PlayerService.client?.connected == true) runCatching { lms.status() }.getOrNull() else null
            delay(1000)
        }
    }

    // Look for a new phone release once per app start; only speaks up if there is one.
    LaunchedEffect(Unit) { if (PhoneUpdater.available == null) PhoneUpdater.check(ctx, quiet = true) }

    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    MaterialTheme(colorScheme = appColors()) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("LMS Phone Player", fontSize = 24.sp, fontWeight = FontWeight.Bold)

                // ---- on/off and what it's doing ---------------------------------------
                Section {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Player", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            @Suppress("UNUSED_VARIABLE") val t = tick
                            val connected = PlayerService.client?.connected == true
                            Text(
                                when {
                                    server == null -> "Set your server below first."
                                    !on -> "Off"
                                    connected -> "Connected to $server"
                                    else -> "Connecting to $server…"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Switch(
                            checked = on,
                            enabled = server != null,
                            onCheckedChange = { want ->
                                if (want) {
                                    if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    PlayerService.start(ctx)
                                } else PlayerService.stop(ctx)
                            },
                        )
                    }
                    status?.let { st ->
                        val what = listOfNotNull(st.title, st.artist).joinToString(" – ")
                        Text(
                            when (st.mode) {
                                "play" -> "Playing: ${what.ifBlank { "?" }}"
                                "pause" -> "Paused: ${what.ifBlank { "?" }}"
                                else -> "Stopped"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            if (st.syncedWith.isEmpty()) "Not synced with another player"
                            else "Synced with ${st.syncedWith.joinToString(", ")}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    if (on && lms != null) SyncButtons(lms, synced = status?.syncedWith?.isNotEmpty() == true)
                }

                if (lms != null) DelaySection(lms)
                if (lms != null) SyncCheckSection(lms, on)
                SyncDetails(lms, tick)
                ServerSection(server, httpPort) { host, port ->
                    PhonePrefs.setServer(ctx, host, port)
                    server = host; httpPort = port
                    PlayerService.restart(ctx)
                }
                PlayerSection(lms)
                TileSection()
                UpdateSection()
                Text("Player id ${PhonePrefs.mac(ctx)} · version ${versionName(ctx)}", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

private fun versionName(c: Context) = runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: "?"

@Composable
private fun Section(content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun Title(text: String) = Text(text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall)

// ---- sync group ---------------------------------------------------------------------------

@Composable
private fun SyncButtons(lms: Lms, synced: Boolean) {
    val scope = rememberCoroutineScope()
    var picking by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick = { picking = true }) { Text("Sync with…") }
        if (synced) OutlinedButton(onClick = { scope.launch { msg = runCatching { lms.unsync() }.exceptionOrNull()?.message } }) { Text("Unsync") }
    }
    msg?.let { Note(it) }
    if (picking) {
        var players by remember { mutableStateOf<List<OtherPlayer>?>(null) }
        LaunchedEffect(Unit) { players = runCatching { lms.players() }.getOrDefault(emptyList()) }
        AlertDialog(
            onDismissRequest = { picking = false },
            confirmButton = { TextButton(onClick = { picking = false }) { Text("Close") } },
            title = { Text("Sync with") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val list = players
                    when {
                        list == null -> Text("Loading…")
                        else -> {
                            val others = list.filter { it.id != PhonePrefs.mac(LocalContext.current) }
                            if (others.isEmpty()) Text("No other players on the server.")
                            others.forEach { p ->
                                OutlinedButton(
                                    onClick = {
                                        picking = false
                                        scope.launch { msg = runCatching { lms.syncTo(p.id) }.exceptionOrNull()?.message }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(p.name + if (!p.connected) " (offline)" else "") }
                            }
                        }
                    }
                }
            },
        )
    }
}

// ---- delay --------------------------------------------------------------------------------

@Composable
private fun DelaySection(lms: Lms) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var delayMs by remember { mutableIntStateOf(PhonePrefs.playDelay(ctx)) }
    var lmsHas by remember { mutableStateOf<String?>(null) }
    var change by remember { mutableStateOf("") }
    LaunchedEffect(lms) { lmsHas = runCatching { lms.playDelay().toString() }.getOrNull() }

    fun setDelay(v: Int) {
        // Move playback now (so it's heard at once) and remember it for resumes and LMS.
        PlayerService.engine?.shift((v - delayMs).toLong())
        PlayerService.engine?.playDelayMs = v.toLong()
        delayMs = v
        PhonePrefs.setPlayDelay(ctx, v)
        scope.launch { lmsHas = runCatching { lms.setPlayDelay(v); lms.playDelay().toString() }.getOrElse { "not reachable" } }
    }

    Section {
        Title("Delay when synced")
        Note("+ if this phone sounds late, - if it sounds early. The sync check below measures it.")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = { setDelay(delayMs - 10) }) { Text("-10") }
            OutlinedButton(onClick = { setDelay(delayMs - 1) }) { Text("-1") }
            Text(signedMs(delayMs), fontSize = 18.sp, modifier = Modifier.width(80.dp))
            OutlinedButton(onClick = { setDelay(delayMs + 1) }) { Text("+1") }
            OutlinedButton(onClick = { setDelay(delayMs + 10) }) { Text("+10") }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = change,
                onValueChange = { change = it.filter { ch -> ch.isDigit() || ch == '-' || ch == '+' } },
                label = { Text("ms") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(96.dp),
            )
            FilledTonalButton(onClick = { change.replace("+", "").toIntOrNull()?.let { setDelay(delayMs + it) }; change = "" }) { Text("Add") }
            FilledTonalButton(onClick = { change.replace("+", "").toIntOrNull()?.let { setDelay(delayMs - it) }; change = "" }) { Text("Subtract") }
            TextButton(onClick = { setDelay(0) }) { Text("Reset") }
        }
        lmsHas?.let { Note("LMS has $it ms" + if (delayMs < 0) ". LMS can't go below 0, so this phone holds itself back ${-delayMs} ms." else "") }
    }
}

// ---- sync check -----------------------------------------------------------------------------

@Composable
private fun SyncCheckSection(lms: Lms, on: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(PlayerService.engine?.calibration == true) }
    var msg by remember { mutableStateOf<String?>(null) }
    Section {
        Title("Sync check")
        Note(
            "Measures how far this phone is from the players it's synced with. Start it, then open the " +
                "sync check page (on this phone or another one) where you listen and press Listen. " +
                "It shows how much to change this phone's delay by. Your queue comes back when you stop."
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = on,
                onClick = {
                    if (!running) {
                        PlayerService.engine?.calibration = true
                        running = true
                        scope.launch { msg = runCatching { lms.preview(SYNC_TRACK, "Sync check") }.exceptionOrNull()?.let { "Couldn't start: ${it.message}" } }
                    } else {
                        PlayerService.engine?.calibration = false
                        running = false
                        scope.launch { runCatching { lms.endPreview() } }
                    }
                },
            ) { Text(if (running) "Stop the ticks" else "Start the ticks") }
            OutlinedButton(onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SYNC_PAGE))) }) { Text("Open the page") }
        }
        if (!on) Note("Turn the player on first.")
        msg?.let { Note(it) }
    }
}

// ---- readouts and fine settings -------------------------------------------------------------

@Composable
private fun SyncDetails(lms: Lms?, tick: Int) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    @Suppress("UNUSED_VARIABLE") val t = tick
    val eng = PlayerService.engine
    Section {
        Title("Sync details")
        val clock = eng?.clockPpm
        val se = eng?.clockSePpm
        Note(
            when {
                eng == null -> "Audio clock: player off"
                clock == null && se == null -> "Audio clock: measuring (takes about 20 s of playing)"
                clock == null -> "Audio clock: measuring (accurate to %.0f ppm so far, used once under 10)".format(se)
                else -> "Audio clock: %+.0f ppm (%+.1f ms a minute)".format(clock, clock * 60 / 1000) +
                    if (se != null) ", accurate to %.0f ppm".format(se) else ""
            }
        )
        Note(if (eng == null) "Network time: player off" else lmstv.slim.NetClock.describe(PlayerService.netClock, eng.systemClockPpm))
        Note(
            when {
                eng == null -> "Audio timing: player off"
                !eng.outputOpen -> "Audio timing: output idle"
                eng.timingExact -> "Audio timing: exact (device timestamps, %.1f ms jitter)".format(eng.timingJitterMs)
                else -> "Audio timing: rough (waiting for device timestamps)"
            }
        )
        if (eng != null) {
            val last = eng.lastNudge
            val ago = if (eng.lastNudgeAtMs > 0) (System.currentTimeMillis() - eng.lastNudgeAtMs) / 1000 else -1
            Note("LMS corrections: ${eng.nudges}" + if (last != null) " (last: $last, ${ago}s ago)" else "")
        }
        var lock by remember { mutableStateOf(PhonePrefs.clockLock(ctx)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Lock the audio clock to network time (stops drift between players)", Modifier.weight(1f))
            Switch(checked = lock, onCheckedChange = { lock = it; PhonePrefs.setClockLock(ctx, it); PlayerService.engine?.driftCorrection = it })
        }
        var tol by remember { mutableIntStateOf(PhonePrefs.syncTolerance(ctx)) }
        Text("LMS corrects when players drift more than", style = MaterialTheme.typography.bodyMedium)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            fun setTol(v: Int) {
                tol = v.coerceIn(10, 100)
                PhonePrefs.setSyncTolerance(ctx, tol)
                if (lms != null) scope.launch { runCatching { lms.setSyncTolerance(tol) } }
            }
            OutlinedButton(onClick = { setTol(tol - 5) }) { Text("-") }
            Text("$tol ms", fontSize = 18.sp)
            OutlinedButton(onClick = { setTol(tol + 5) }) { Text("+") }
        }
    }
}

// ---- server ---------------------------------------------------------------------------------

@Composable
private fun ServerSection(server: String?, httpPort: Int, onSet: (String, Int) -> Unit) {
    val scope = rememberCoroutineScope()
    var host by remember(server) { mutableStateOf(server ?: "") }
    var port by remember(httpPort) { mutableStateOf(httpPort.toString()) }
    var found by remember { mutableStateOf<List<FoundServer>?>(null) }
    var searching by remember { mutableStateOf(false) }
    Section {
        Title("Server")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(
                enabled = !searching,
                onClick = {
                    searching = true
                    scope.launch { found = runCatching { discoverServers() }.getOrDefault(emptyList()); searching = false }
                },
            ) { Text(if (searching) "Searching…" else "Find servers") }
            if (found?.isEmpty() == true) Note("None found: type it in.")
        }
        found?.forEach { f ->
            OutlinedButton(onClick = { onSet(f.host, f.httpPort) }, modifier = Modifier.fillMaxWidth()) {
                Text("${f.name}  (${f.host}, web port ${f.httpPort})")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = host, onValueChange = { host = it.trim() }, label = { Text("Address") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = port, onValueChange = { port = it.filter(Char::isDigit) }, label = { Text("Web port") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.width(100.dp),
            )
        }
        Button(enabled = host.isNotBlank(), onClick = { onSet(host, port.toIntOrNull() ?: 9000) }) { Text("Use this server") }
    }
}

// ---- name, volume, battery ------------------------------------------------------------------

@SuppressLint("BatteryLife")
@Composable
private fun PlayerSection(lms: Lms?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(PhonePrefs.name(ctx)) }
    var msg by remember { mutableStateOf<String?>(null) }
    Section {
        Title("This player")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name in LMS") }, singleLine = true, modifier = Modifier.weight(1f))
            FilledTonalButton(onClick = {
                PhonePrefs.setName(ctx, name)
                msg = null
                if (lms != null) scope.launch { msg = runCatching { lms.setName(name.trim()) }.fold({ "Saved." }, { "Saved here; LMS not reachable." }) }
            }) { Text("Save") }
        }
        msg?.let { Note(it) }
        var lmsVol by remember { mutableStateOf(PhonePrefs.lmsVolume(ctx)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("LMS controls the volume")
                Note("Off: always full level, use the phone's volume keys.")
            }
            Switch(checked = lmsVol, onCheckedChange = { lmsVol = it; PhonePrefs.setLmsVolume(ctx, it); PlayerService.restart(ctx) })
        }
        val pm = ctx.getSystemService(PowerManager::class.java)
        var exempt by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(ctx.packageName)) }
        if (!exempt) {
            Note("Android may pause the player in the background to save battery. Allow it to keep running:")
            OutlinedButton(onClick = {
                runCatching {
                    ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
                }.onFailure { ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                exempt = true
            }) { Text("Let it run in the background") }
        }
        Note("While the player is on it keeps the phone's CPU and Wi-Fi awake, so turn it off when you're done.")
    }
}

// ---- quick settings tile --------------------------------------------------------------------

@Composable
private fun TileSection() {
    val ctx = LocalContext.current
    var app by remember { mutableStateOf(PhonePrefs.controlApp(ctx)) }
    var plays by remember { mutableStateOf(PhonePrefs.tilePlays(ctx)) }
    var picking by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    Section {
        Title("Quick settings tile")
        Note(
            "Tap the \"LMS player\" tile in the pull-down menu: the player starts in the background, " +
                "and the app below opens to control it (e.g. Squeezer). Long-press the tile to open this screen."
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Opens: " + (app?.let { PlayerTileService.appLabel(ctx, it) ?: "$it (not installed)" } ?: "nothing"), Modifier.weight(1f))
            FilledTonalButton(onClick = { picking = true }) { Text("Choose app") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Also start playing")
                Note("Resumes the queue in LMS if it isn't already playing.")
            }
            Switch(checked = plays, onCheckedChange = { plays = it; PhonePrefs.setTilePlays(ctx, it) })
        }
        OutlinedButton(onClick = { PlayerTileService.requestAdd(ctx) { msg = it } }) { Text("Add the tile") }
        msg?.let { Note(it) }
    }
    if (picking) {
        var apps by remember { mutableStateOf<List<LaunchableApp>?>(null) }
        LaunchedEffect(Unit) { apps = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { launchableApps(ctx) } }
        AlertDialog(
            onDismissRequest = { picking = false },
            confirmButton = { TextButton(onClick = { picking = false }) { Text("Close") } },
            dismissButton = {
                TextButton(onClick = { app = null; PhonePrefs.setControlApp(ctx, null); picking = false }) { Text("None") }
            },
            title = { Text("App the tile opens") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val list = apps
                    if (list == null) Text("Loading…")
                    list?.forEach { a ->
                        TextButton(
                            onClick = { app = a.pkg; PhonePrefs.setControlApp(ctx, a.pkg); picking = false },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(a.label, Modifier.fillMaxWidth()) }
                    }
                }
            },
        )
    }
}

// ---- updates --------------------------------------------------------------------------------

@Composable
private fun UpdateSection() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val r = PhoneUpdater.available
    Section {
        Title("Updates")
        Text("Version ${versionName(ctx)}", style = MaterialTheme.typography.bodyMedium)
        Button(
            enabled = !busy,
            onClick = {
                if (r == null) {
                    busy = true
                    scope.launch { PhoneUpdater.check(ctx, quiet = false); busy = false }
                } else if (PhoneUpdater.canInstall(ctx)) {
                    busy = true
                    scope.launch {
                        try {
                            val apk = PhoneUpdater.download(ctx, r.apkUrl) { PhoneUpdater.status = "Downloading… $it%" }
                            PhoneUpdater.status = "Installing… confirm if Android asks."
                            PhoneUpdater.install(ctx, apk)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            PhoneUpdater.status = "Update failed: ${e.message}"
                        } finally {
                            busy = false
                        }
                    }
                }
            },
        ) { Text(if (r == null) "Check for update" else "Install ${r.version}") }
        PhoneUpdater.status?.let { Note(it) }
        r?.notes?.takeIf { it.isNotBlank() }?.let { Note(it) }
    }
}
