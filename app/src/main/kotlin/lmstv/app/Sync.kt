package lmstv.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Pick another LMS player to sync with (join its group), or leave the current group. */
@Composable
fun SyncDialog(api: LmsApi, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var players by remember { mutableStateOf<List<LmsPlayer>?>(null) }
    var synced by remember { mutableStateOf<Set<String>>(emptySet()) }
    var error by remember { mutableStateOf<String?>(null) }
    val first = remember { FocusRequester() }

    suspend fun reload() {
        try {
            players = api.players().filter { it.id != api.playerId }
            synced = api.syncedWith()
            error = null
        } catch (e: Exception) {
            error = "Couldn't load players: ${e.message}"
            players = emptyList()
        }
    }
    LaunchedEffect(Unit) { reload() }
    LaunchedEffect(players) { if (players != null) first.safeRequest() }

    fun act(block: suspend LmsApi.() -> Unit) {
        scope.launch {
            runCatching { api.block() }.onFailure { error = it.message }
            reload()
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.width(420.dp).clip(RoundedCornerShape(16.dp)).background(C.panel).padding(20.dp)) {
            Text("Sync with another player", color = C.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text("Synced players play the same music in step.", color = C.sub, fontSize = 13.sp)
            Spacer(Modifier.height(14.dp))
            val list = players
            when {
                list == null -> Text("Loading…", color = C.sub)
                else -> {
                    if (list.isEmpty()) Text("No other players found on the server.", color = C.sub, fontSize = 14.sp)
                    list.forEachIndexed { i, p ->
                        val on = p.id in synced
                        val label = (if (on) "✓ " else "") + p.name + (if (!p.connected) " (offline)" else "")
                        ActionButton(
                            label,
                            Modifier.fillMaxWidth().padding(vertical = 3.dp)
                                .then(if (i == 0) Modifier.focusRequester(first) else Modifier),
                            accent = on,
                        ) {
                            if (on) act { unsync() } else act { syncTo(p.id) }
                        }
                    }
                    if (synced.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        ActionButton("Unsync this player", Modifier.fillMaxWidth().padding(vertical = 3.dp)) { act { unsync() } }
                    }
                }
            }
            error?.let { Text(it, color = C.sub, fontSize = 12.sp) }
            Spacer(Modifier.height(6.dp))
            ActionButton("Close", Modifier.fillMaxWidth().padding(vertical = 3.dp)) { onDismiss() }
        }
    }
}

/** Where the sync check track and the phone page live (GitHub Pages of the app's repo). */
const val SYNC_CHECK_PAGE = "nagbag.github.io/lmstv/sync"
private const val SYNC_CHECK_TRACK = "https://nagbag.github.io/lmstv/sync/synccheck.flac"

/**
 * Sync check: the group plays a track with a high tick every second, and this TV swaps each tick
 * for a low one (PcmEngine.calibration). A phone page hears both and says how far the TV is out.
 */
@Composable
fun SyncCheckDialog(api: LmsApi, delay: Int, setDelay: (Int) -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    var synced by remember { mutableStateOf<Boolean?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var change by remember { mutableStateOf("") }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        synced = runCatching { api.syncedWith().isNotEmpty() }.getOrNull()
        first.safeRequest()
    }
    // Leaving the dialog always ends the check and gives the queue back.
    DisposableEffect(Unit) {
        onDispose {
            PlayerService.engine?.calibration = false
            if (started) CoroutineScope(Dispatchers.IO + SupervisorJob()).launch { runCatching { api.endPreview() } }
        }
    }
    fun toggle() {
        if (!running) {
            PlayerService.engine?.calibration = true
            running = true; started = true
            scope.launch {
                msg = runCatching { api.preview(SYNC_CHECK_TRACK, "Sync check") }
                    .fold({ null }, { "Couldn't start the check track: ${it.message}" })
            }
        } else {
            PlayerService.engine?.calibration = false
            running = false
            scope.launch { runCatching { api.endPreview() } }
        }
    }
    fun apply(sign: Int) {
        val v = change.trim().replace("+", "").replace(" ms", "").toIntOrNull()
        if (v == null) { msg = "Type the number of ms the phone shows."; return }
        setDelay(delay + sign * v)
        change = ""; msg = null
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.width(560.dp).clip(RoundedCornerShape(16.dp)).background(C.panel).padding(20.dp)) {
            Text("Sync check with your phone", color = C.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            if (synced == false) {
                Text("This TV isn't synced with another player. Sync it first: the check compares it with the others in its group.",
                    color = C.accent, fontSize = 14.sp)
                Spacer(Modifier.height(6.dp))
            }
            Text("1. Press Start. All synced players tick every second (this TV with a lower tick). Your queue comes back when you close this.", color = C.sub, fontSize = 14.sp)
            Text("2. On your phone, open $SYNC_CHECK_PAGE, stand where you listen and press Listen.", color = C.sub, fontSize = 14.sp)
            Text("3. Change the delay by the number the phone shows. It updates every couple of seconds.", color = C.sub, fontSize = 14.sp)
            Spacer(Modifier.height(12.dp))
            ActionButton(if (running) "Stop the ticks" else "Start", Modifier.width(200.dp).focusRequester(first), accent = running) { toggle() }
            Spacer(Modifier.height(12.dp))
            Text("Delay: ${signedMs(delay)}", color = C.text, fontSize = 18.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionButton("-10", Modifier.width(64.dp)) { setDelay(delay - 10) }
                ActionButton("-1", Modifier.width(56.dp)) { setDelay(delay - 1) }
                ActionButton("+1", Modifier.width(56.dp)) { setDelay(delay + 1) }
                ActionButton("+10", Modifier.width(64.dp)) { setDelay(delay + 10) }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                InputField(change, { change = it }, "ms from the phone", Modifier.width(170.dp), KeyboardType.Number)
                ActionButton("Add (late)", Modifier.width(150.dp)) { apply(1) }
                ActionButton("Subtract (early)", Modifier.width(180.dp)) { apply(-1) }
            }
            msg?.let { Text(it, color = C.sub, fontSize = 13.sp) }
            Spacer(Modifier.height(10.dp))
            ActionButton("Close", Modifier.fillMaxWidth().padding(vertical = 3.dp)) { onDismiss() }
        }
    }
}
