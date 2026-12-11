package lmstv.app

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val SEEK_OPTIONS = listOf(5, 10, 15, 30, 60)

@Composable
fun SettingsScreen(
    api: LmsApi?,
    dynamic: Boolean,
    onServer: (String, Int) -> Unit,
    onDynamic: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf(Prefs.seekStep(ctx)) }

    fun change(delta: Int) {
        val i = SEEK_OPTIONS.indexOf(step).let { if (it < 0) 1 else it }
        step = SEEK_OPTIONS[(i + delta).coerceIn(0, SEEK_OPTIONS.lastIndex)]
        Prefs.setSeekStep(ctx, step)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Settings", color = C.text, fontSize = 24.sp, fontWeight = FontWeight.Bold)

        // ---- server ---------------------------------------------------------
        SectionHeader("LMS server")
        Text(
            if (Prefs.server(ctx) == null) "Not set" else "Current: ${Prefs.server(ctx)}:${Prefs.httpPort(ctx)}",
            color = C.text, fontSize = 14.sp,
        )

        var found by remember { mutableStateOf<List<FoundServer>?>(null) }
        var findMsg by remember { mutableStateOf<String?>(null) }
        var searching by remember { mutableStateOf(false) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton(if (searching) "Searching…" else "Find servers", Modifier.width(200.dp), accent = Prefs.server(ctx) == null) {
                if (searching) return@ActionButton
                searching = true
                findMsg = null
                scope.launch {
                    try {
                        val list = discoverServers()
                        found = list
                        if (list.isEmpty()) findMsg = "None found. Type the address below instead."
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        findMsg = "Search failed: ${e.message}"
                    } finally {
                        searching = false
                    }
                }
            }
            findMsg?.let { Text(it, color = C.sub, fontSize = 14.sp) }
        }
        found?.forEach { f ->
            ActionButton("${f.name}  (${f.host}:${f.httpPort})", Modifier.width(420.dp)) {
                onServer(f.host, f.httpPort)
                findMsg = "Connected to ${f.name}."
            }
        }

        Text("Or type it in (press OK on a box to type):", color = C.sub, fontSize = 14.sp)
        var host by remember { mutableStateOf(Prefs.server(ctx) ?: "") }
        var port by remember { mutableStateOf(Prefs.httpPort(ctx).toString()) }
        var manualMsg by remember { mutableStateOf<String?>(null) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            InputField(host, { host = it.trim() }, "IP address, e.g. 192.168.1.141", Modifier.width(280.dp), KeyboardType.Uri)
            InputField(port, { port = it.filter(Char::isDigit).take(5) }, "Web port", Modifier.width(110.dp), KeyboardType.Number)
            ActionButton("Connect", Modifier.width(120.dp)) {
                val p = port.toIntOrNull()
                if (host.isBlank() || p == null) {
                    manualMsg = "Enter an address and a port."
                    return@ActionButton
                }
                manualMsg = "Checking…"
                scope.launch {
                    try {
                        LmsApi(host, p, Prefs.mac(ctx)).ping()
                        onServer(host, p)
                        manualMsg = "Connected."
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        manualMsg = "Can't reach LMS at $host:$p (${e.message})"
                    }
                }
            }
        }
        manualMsg?.let { Text(it, color = C.sub, fontSize = 14.sp) }

        // ---- player name ----------------------------------------------------
        SectionHeader("Player name")
        var name by remember { mutableStateOf(Prefs.playerName(ctx) ?: android.os.Build.MODEL ?: "LMS TV") }
        var nameMsg by remember { mutableStateOf<String?>(null) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            InputField(name, { name = it }, "Name shown in LMS", Modifier.width(280.dp))
            ActionButton("Save name", Modifier.width(140.dp)) {
                val n = name.trim()
                if (n.isEmpty()) return@ActionButton
                Prefs.setPlayerName(ctx, n)
                nameMsg = "Saved."
                if (api != null) scope.launch {
                    nameMsg = runCatching { api.setName(n) }.fold({ "Saved. LMS now calls this player \"$n\"." }, { "Saved; LMS will pick it up on reconnect." })
                }
            }
            nameMsg?.let { Text(it, color = C.sub, fontSize = 14.sp) }
        }

        // ---- playback / look -----------------------------------------------
        SectionHeader("Playback")
        Text("Seek step (Left/Right on the progress bar)", color = C.sub, fontSize = 14.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton("-", Modifier.width(56.dp)) { change(-1) }
            Text("$step s", color = C.text, fontSize = 18.sp)
            ActionButton("+", Modifier.width(56.dp)) { change(1) }
        }

        Text("Theme colours from the current album art", color = C.sub, fontSize = 14.sp)
        ActionButton(if (dynamic) "On" else "Off", Modifier.width(120.dp), accent = dynamic) { onDynamic(!dynamic) }

        // ---- lyrics ---------------------------------------------------------
        SectionHeader("Lyrics")
        var shift by remember { mutableStateOf(Prefs.lyricsOffsetMs(ctx)) }
        Text("Synced lyrics timing (+ shows lines earlier, - later)", color = C.sub, fontSize = 14.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton("-", Modifier.width(56.dp)) { shift -= 100; Prefs.setLyricsOffsetMs(ctx, shift) }
            Text(signedMs(shift), color = C.text, fontSize = 18.sp, modifier = Modifier.width(100.dp))
            ActionButton("+", Modifier.width(56.dp)) { shift += 100; Prefs.setLyricsOffsetMs(ctx, shift) }
            ActionButton("Reset", Modifier.width(100.dp)) { shift = 0; Prefs.setLyricsOffsetMs(ctx, 0) }
        }
        var fileTags by remember { mutableStateOf(Prefs.fileTagLyrics(ctx)) }
        Text("Experimental: read lyrics from the file's own tags when LMS has none (FLAC, MP3)", color = C.sub, fontSize = 14.sp)
        ActionButton(if (fileTags) "On" else "Off", Modifier.width(120.dp), accent = fileTags) {
            fileTags = !fileTags
            Prefs.setFileTagLyrics(ctx, fileTags)
        }

        // ---- sync -------------------------------------------------------------
        SectionHeader("Sync")
        if (api == null) {
            Text("Connect to a server first.", color = C.sub, fontSize = 14.sp)
        } else {
            var showSync by remember { mutableStateOf(false) }
            ActionButton("Sync with another player…", Modifier.width(280.dp)) { showSync = true }
            if (showSync) SyncDialog(api) { showSync = false }

            // LMS's per-player "audio delay": shifts this player against the others in a sync group.
            var delay by remember(api) { mutableStateOf<Int?>(null) }
            LaunchedEffect(api) { delay = runCatching { api.playDelay() }.getOrNull() }
            Text("Playback delay when synced (+ if this TV sounds late, - if early)", color = C.sub, fontSize = 14.sp)
            fun setDelay(v: Int) {
                delay = v
                scope.launch { runCatching { api.setPlayDelay(v) } }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val d = delay
                ActionButton("-", Modifier.width(56.dp)) { if (d != null) setDelay(d - 10) }
                Text(if (d == null) "…" else signedMs(d), color = C.text, fontSize = 18.sp, modifier = Modifier.width(100.dp))
                ActionButton("+", Modifier.width(56.dp)) { if (d != null) setDelay(d + 10) }
                ActionButton("Reset", Modifier.width(100.dp)) { setDelay(0) }
            }
        }

        // ---- update ---------------------------------------------------------
        SectionHeader("App")
        val version = remember { Updater.currentVersion(ctx) }
        var release by remember { mutableStateOf<Updater.Release?>(null) }
        var busy by remember { mutableStateOf(false) }
        Text("Version $version", color = C.sub, fontSize = 14.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val r = release
            ActionButton(if (r == null) "Check for update" else "Install ${r.version}", Modifier.width(200.dp), accent = r != null) {
                if (busy) return@ActionButton
                if (r == null) {
                    busy = true
                    Updater.status = "Checking…"
                    scope.launch {
                        try {
                            val latest = Updater.latest()
                            if (Updater.isNewer(latest.version, version)) {
                                release = latest
                                Updater.status = "Version ${latest.version} is available."
                            } else {
                                Updater.status = "Up to date (latest is ${latest.version})."
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Updater.status = "Check failed: ${e.message}"
                        } finally {
                            busy = false
                        }
                    }
                } else if (Updater.canInstall(ctx)) {
                    busy = true
                    scope.launch {
                        try {
                            val apk = Updater.download(ctx, r.apkUrl) { Updater.status = "Downloading… $it%" }
                            Updater.status = "Installing… confirm on the next screen."
                            Updater.install(ctx, apk)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Updater.status = "Update failed: ${e.message}"
                        } finally {
                            busy = false
                        }
                    }
                }
            }
            Updater.status?.let { Text(it, color = C.sub, fontSize = 14.sp, modifier = Modifier.weight(1f)) }
        }
        release?.notes?.takeIf { it.isNotBlank() }?.let { Text(it, color = C.sub, fontSize = 12.sp) }

        Spacer(Modifier.height(8.dp))
        Text("Player id: ${Prefs.mac(ctx)}", color = C.sub, fontSize = 12.sp)
        Text("Lyrics file server: ${Prefs.lyricsUrl(ctx) ?: "not set (adb only)"}", color = C.sub, fontSize = 12.sp)
    }
}

/** D-pad friendly text box: focus shows a white border, OK opens the on-screen keyboard. */
@Composable
private fun InputField(
    value: String,
    onChange: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    type: KeyboardType = KeyboardType.Text,
) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .border(
                if (focused) 3.dp else 1.dp,
                if (focused) Color.White else C.sub.copy(alpha = 0.4f),
                RoundedCornerShape(12.dp),
            )
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = TextStyle(color = C.text, fontSize = 15.sp),
            cursorBrush = SolidColor(C.accent),
            keyboardOptions = KeyboardOptions(keyboardType = type, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
            decorationBox = { inner ->
                if (value.isEmpty()) Text(hint, color = C.sub, fontSize = 15.sp)
                inner()
            },
        )
    }
}

private fun signedMs(v: Int) = (if (v > 0) "+" else "") + "$v ms"
