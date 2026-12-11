package lmstv.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

data class HomeRow(val title: String, val albums: List<Album>, val error: String? = null)

/** Survives tab switches so rows aren't reloaded (and random albums don't reshuffle) every time. */
class HomeState {
    var rows by mutableStateOf<List<HomeRow>?>(null)
    var failed by mutableStateOf(false)
    val listState = LazyListState()
    val rowStates = List(4) { LazyListState() }

    /** Each row loads on its own, so one failing LMS query doesn't blank the whole page. */
    suspend fun load(api: LmsApi) {
        failed = false
        suspend fun row(title: String, fetch: suspend () -> List<Album>): HomeRow =
            try {
                HomeRow(title, fetch())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("lmstv", "home row '$title' failed: $e")
                HomeRow(title, emptyList(), e.message ?: e.toString())
            }

        val rows = coroutineScope {
            val a = async { row("Recently played") { api.recentlyPlayed() } }
            val b = async { row("Recently added") { api.recentlyAdded() } }
            val c = async { row("Recently released") { api.recentlyReleased() } }
            val d = async { row("Random albums") { api.randomAlbums() } }
            listOf(a.await(), b.await(), c.await(), d.await())
        }
        failed = rows.all { it.error != null }
        this.rows = rows
    }
}

@Composable
fun HomeScreen(
    api: LmsApi,
    s: HomeState,
    onAlbum: (Album) -> Unit,
    onAction: (AlbumAction, Album) -> Unit,
) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(api) { if (s.rows == null || s.failed) s.load(api) }
    var menuAlbum by remember { mutableStateOf<Album?>(null) }

    val rows = s.rows
    when {
        rows == null -> CenterText("Loading…")
        s.failed -> CenterText("Couldn't load Home:\n" + (rows.firstOrNull()?.error ?: "") + "\nCheck the server address and web port in Settings.")
        else -> LazyColumn(
            state = s.listState,
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Home", color = C.text, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    ActionButton("Refresh", Modifier.width(110.dp)) {
                        scope.launch {
                            s.rows = null
                            s.load(api)
                        }
                    }
                }
            }
            rows.forEachIndexed { i, row ->
                if (row.error != null) {
                    item(key = row.title) {
                        Column(Modifier.fillMaxWidth()) {
                            SectionHeader(row.title)
                            Text("Failed: ${row.error}", color = C.sub, fontSize = 12.sp)
                        }
                    }
                } else if (row.albums.isNotEmpty()) {
                    item(key = row.title) {
                        Column(Modifier.fillMaxWidth()) {
                            SectionHeader(row.title)
                            LazyRow(
                                state = s.rowStates[i],
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                contentPadding = PaddingValues(vertical = 4.dp),
                            ) {
                                items(row.albums, key = { it.id }) { a ->
                                    AlbumCard(api, a, "h$i:${a.id}", onAlbum = { onAlbum(a) }, onLongClick = { menuAlbum = a })
                                }
                            }
                        }
                    }
                }
            }
            if (rows.all { it.albums.isEmpty() }) item { Column { Spacer(Modifier.height(24.dp)); Text("Nothing here yet", color = C.sub) } }
        }
    }

    menuAlbum?.let { m ->
        PlayDialog(
            PlayTarget(m.title, m.artist),
            onDismiss = { menuAlbum = null; Restore.back() },
            onAction = { onAction(it, m) },
        )
    }
}

/** Album tile used on Home and in search results. [rkey] identifies the cell for focus restore. */
@Composable
fun AlbumCard(api: LmsApi, a: Album, rkey: String, onAlbum: () -> Unit, onLongClick: () -> Unit) {
    val fr = remember { FocusRequester() }
    RestoreFocus(rkey, fr)
    Focusable(
        Modifier.width(140.dp).focusRequester(fr),
        onLongClick = {
            Restore.last = rkey
            onLongClick()
        },
        onClick = {
            Restore.last = rkey
            onAlbum()
        },
    ) {
        Column(Modifier.fillMaxWidth().padding(8.dp)) {
            Art(api.coverUrl(a.coverId, 300), Modifier.fillMaxWidth().aspectRatio(1f), label = a.title)
            Spacer(Modifier.height(6.dp))
            Text(a.title, color = C.text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOf(a.artist, if (a.year > 0) a.year.toString() else "").filter { it.isNotEmpty() }.joinToString(" · "),
                color = C.sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
