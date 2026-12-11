package lmstv.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
