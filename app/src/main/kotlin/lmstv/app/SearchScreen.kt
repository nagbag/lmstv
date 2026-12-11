package lmstv.app

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList

class LyricHit(val song: Song, val snippet: String)

/**
 * LMS has no lyrics search, so this reads the tagged lyrics of every track once (in pages) and searches
 * them here. Only lyrics stored in file tags are covered, not .lrc/.txt files next to the tracks.
 * Held in memory only; rebuilt each time the app starts.
 */
class LyricsIndex {
    private class Entry(val song: Song, val text: String)

    private val entries = CopyOnWriteArrayList<Entry>()
    private var scanned = 0

    var done by mutableIntStateOf(0)
    var total by mutableIntStateOf(0)
    var ready by mutableStateOf(false)
    var failed by mutableStateOf(false)
    private var building = false

    private val stamps = Regex("""\[\d+:\d+(?:[.:]\d+)?]|<\d+:\d+(?:[.:]\d+)?>""")

    /** Resumes where it left off if cancelled (e.g. when leaving the Search tab). */
    suspend fun build(api: LmsApi, pageSize: Int = 200) {
        if (ready || building) return
        building = true
        failed = false
        try {
            while (true) {
                val (count, page) = api.lyricsPage(scanned, pageSize)
                total = count
                val add = withContext(Dispatchers.Default) {
                    page.filter { it.second.isNotBlank() }.map { (song, raw) ->
                        Entry(song, raw.replace(stamps, " ").lowercase().replace(Regex("\\s+"), " ").trim())
                    }
                }
                entries.addAll(add)
                scanned += page.size
                done = scanned
                if (page.isEmpty() || scanned >= count) {
                    ready = true
                    break
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = true
        } finally {
            building = false
        }
    }

    suspend fun search(term: String, limit: Int = 60): List<LyricHit> = withContext(Dispatchers.Default) {
        val t = term.lowercase().trim()
        if (t.isEmpty()) return@withContext emptyList()
        val out = ArrayList<LyricHit>()
        for (e in entries) {
            val i = e.text.indexOf(t)
            if (i >= 0) {
                val a = (i - 30).coerceAtLeast(0)
                val b = (i + t.length + 50).coerceAtMost(e.text.length)
                out += LyricHit(e.song, (if (a > 0) "…" else "") + e.text.substring(a, b) + (if (b < e.text.length) "…" else ""))
                if (out.size >= limit) break
            }
        }
        out
    }
}

class SearchState {
    var query by mutableStateOf("")
    var lyricsMode by mutableStateOf(false)
    var results by mutableStateOf<SearchResults?>(null)
    var hits by mutableStateOf<List<LyricHit>?>(null)
    var searching by mutableStateOf(false)
    val index = LyricsIndex()

    val listState = LazyListState()
    val albumArtistsRow = LazyListState()
    val artistsRow = LazyListState()
    val albumsRow = LazyListState()
}

@Composable
fun SearchScreen(
    api: LmsApi,
    s: SearchState,
    onAlbum: (Album) -> Unit,
    onArtist: (Artist) -> Unit,
    onAlbumAction: (AlbumAction, Album) -> Unit,
    onSong: (AlbumAction, Song) -> Unit,
) {
    var menuSong by remember { mutableStateOf<Song?>(null) }
    var menuAlbum by remember { mutableStateOf<Album?>(null) }

    // Library search (debounced)
    LaunchedEffect(s.query, s.lyricsMode) {
        val q = s.query.trim()
        if (s.lyricsMode || q.length < 2) {
            if (q.length < 2) s.results = null
            return@LaunchedEffect
        }
        delay(350)
        s.searching = true
        s.results = runCatching { api.search(q) }.getOrNull()
        s.searching = false
    }

    // Lyrics index: build while the lyrics mode is on and this tab is open
    LaunchedEffect(s.lyricsMode, api) { if (s.lyricsMode) s.index.build(api) }
    LaunchedEffect(s.query, s.lyricsMode, s.index.done) {
        if (!s.lyricsMode) return@LaunchedEffect
        val q = s.query.trim()
        s.hits = if (q.length < 3) null else s.index.search(q)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SearchField(s.query, { s.query = it }, Modifier.weight(1f))
            ActionButton("Lyrics", Modifier.width(100.dp), accent = s.lyricsMode) { s.lyricsMode = !s.lyricsMode }
        }
        Spacer(Modifier.height(8.dp))

        if (s.lyricsMode) {
            LyricsResults(api, s, onSong = { menuSong = it })
        } else {
            LibraryResults(api, s, onAlbum, onArtist, onAlbumLong = { menuAlbum = it }, onSongClick = { menuSong = it })
        }
    }

    menuSong?.let { m ->
        PlayDialog(
            PlayTarget(m.title, m.artist),
            onDismiss = { menuSong = null; Restore.back() },
            onAction = { onSong(it, m) },
        )
    }
    menuAlbum?.let { m ->
        PlayDialog(
            PlayTarget(m.title, m.artist),
            onDismiss = { menuAlbum = null; Restore.back() },
            onAction = { onAlbumAction(it, m) },
        )
    }
}

@Composable
private fun SearchField(value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .border(
                if (focused) 3.dp else 1.dp,
                if (focused) Color.White else C.sub.copy(alpha = 0.4f),
                RoundedCornerShape(12.dp),
            )
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = TextStyle(color = C.text, fontSize = 16.sp),
            cursorBrush = SolidColor(C.accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { }),
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
            decorationBox = { inner ->
                if (value.isEmpty()) Text("Search songs, artists, albums…  (press OK to type)", color = C.sub, fontSize = 16.sp)
                inner()
            },
        )
    }
}

@Composable
private fun LibraryResults(
    api: LmsApi,
    s: SearchState,
    onAlbum: (Album) -> Unit,
    onArtist: (Artist) -> Unit,
    onAlbumLong: (Album) -> Unit,
    onSongClick: (Song) -> Unit,
) {
    val r = s.results
    when {
        s.query.trim().length < 2 -> CenterText("Type at least 2 letters")
        r == null -> CenterText(if (s.searching) "Searching…" else "Couldn't reach LMS")
        r.songs.isEmpty() && r.albums.isEmpty() && r.albumArtists.isEmpty() && r.artists.isEmpty() ->
            CenterText("No results")
        else -> LazyColumn(state = s.listState, contentPadding = PaddingValues(bottom = 24.dp), modifier = Modifier.fillMaxSize()) {
            if (r.albumArtists.isNotEmpty()) item(key = "aa") {
                Column {
                    SectionHeader("Album artists")
                    ArtistRow(api, r.albumArtists, "ra", s.albumArtistsRow, onArtist)
                }
            }
            if (r.artists.isNotEmpty()) item(key = "ar") {
                Column {
                    SectionHeader("Artists")
                    ArtistRow(api, r.artists, "rr", s.artistsRow, onArtist)
                }
            }
            if (r.albums.isNotEmpty()) item(key = "al") {
                Column {
                    SectionHeader("Albums")
                    LazyRow(state = s.albumsRow, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(r.albums, key = { it.id }) { a ->
                            AlbumCard(api, a, "sa:${a.id}", onAlbum = { onAlbum(a) }, onLongClick = { onAlbumLong(a) })
                        }
                    }
                }
            }
            if (r.songs.isNotEmpty()) {
                item(key = "sh") { SectionHeader("Songs") }
                items(r.songs, key = { "s${it.id}" }) { song ->
                    SongRow(api, song, song.artist + (if (song.album.isNotEmpty()) " · " + song.album else ""), "ss:${song.id}", onSongClick)
                }
            }
        }
    }
}

@Composable
private fun LyricsResults(api: LmsApi, s: SearchState, onSong: (Song) -> Unit) {
    val idx = s.index
    Text(
        when {
            idx.failed -> "Couldn't read lyrics from LMS"
            idx.ready -> "Lyrics index ready: tagged lyrics only"
            else -> "Indexing tagged lyrics… ${idx.done} / ${idx.total}"
        },
        color = C.sub, fontSize = 12.sp,
    )
    val hits = s.hits
    when {
        s.query.trim().length < 3 -> CenterText("Type at least 3 letters to search lyrics")
        hits == null -> CenterText("Searching…")
        hits.isEmpty() -> CenterText(if (idx.ready) "No lyrics match" else "No matches yet, still indexing")
        else -> LazyColumn(contentPadding = PaddingValues(bottom = 24.dp), modifier = Modifier.fillMaxSize()) {
            items(hits, key = { "l${it.song.id}" }) { h ->
                SongRow(api, h.song, h.snippet, "sl:${h.song.id}", onSong, subtitleItalic = true)
            }
        }
    }
}

@Composable
private fun ArtistRow(api: LmsApi, list: List<Artist>, prefix: String, state: LazyListState, onArtist: (Artist) -> Unit) {
    LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(list, key = { it.id }) { a ->
            val fr = remember { FocusRequester() }
            val rkey = "$prefix:${a.id}"
            var cover by remember(a.id) { mutableStateOf<String?>(null) }
            LaunchedEffect(a.id) { cover = ArtistCovers.get(api, a.id) }
            RestoreFocus(rkey, fr)
            Focusable(
                Modifier.width(120.dp).focusRequester(fr),
                onClick = {
                    Restore.last = rkey
                    onArtist(a)
                },
            ) {
                Column(Modifier.fillMaxWidth().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Art(api.coverUrl(cover, 200), Modifier.size(84.dp), CircleShape, a.name)
                    Spacer(Modifier.height(6.dp))
                    Text(a.name, color = C.text, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
private fun SongRow(
    api: LmsApi,
    song: Song,
    subtitle: String,
    rkey: String,
    onClick: (Song) -> Unit,
    subtitleItalic: Boolean = false,
) {
    val fr = remember { FocusRequester() }
    RestoreFocus(rkey, fr)
    Focusable(
        Modifier.fillMaxWidth().padding(vertical = 2.dp).focusRequester(fr),
        focusScale = 1f,
        onClick = {
            Restore.last = rkey
            onClick(song)
        },
    ) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Art(api.coverUrl(song.coverId, 100), Modifier.size(40.dp), label = song.title)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(song.title, color = C.text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    subtitle, color = C.sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontStyle = if (subtitleItalic) androidx.compose.ui.text.font.FontStyle.Italic else null,
                )
            }
            Text(fmt(song.durationSec), color = C.sub, fontSize = 12.sp)
        }
    }
}
