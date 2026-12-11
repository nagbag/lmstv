package lmstv.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

enum class AlbumAction(val label: String) {
    PlayNow("Play now (replace queue)"),
    PlayNext("Play next"),
    Queue("Add to queue"),
}

private const val FIRST = -1

/** Browse state lives here so it survives switching tabs. */
class LibraryState {
    var artists by mutableStateOf<List<Artist>?>(null)
    var loadFailed by mutableStateOf(false)
    var artist by mutableStateOf<Artist?>(null)
    var albums by mutableStateOf<List<Album>?>(null)
    var album by mutableStateOf<Album?>(null)
    var tracks by mutableStateOf<List<Track>?>(null)

    // One-shot focus targets (artist id / album id / FIRST)
    var pendingFocusArtist by mutableStateOf<Int?>(null)
    var pendingFocusAlbum by mutableStateOf<Int?>(null)

    val artistGrid = LazyGridState()
    val albumGrid = LazyGridState()
}

/** Artist circle images: first album cover, fetched lazily with limited concurrency. */
internal object ArtistCovers {
    private val cache = mutableMapOf<Int, String?>()
    private val gate = Semaphore(4)

    suspend fun get(api: LmsApi, id: Int): String? {
        if (cache.containsKey(id)) return cache[id]
        val v = gate.withPermit { runCatching { api.artistCoverId(id) }.getOrNull() }
        cache[id] = v
        return v
    }
}

@Composable
fun LibraryScreen(
    api: LmsApi,
    s: LibraryState,
    onAction: (AlbumAction, Album) -> Unit,
    onSong: (AlbumAction, Song) -> Unit,
) {
    LaunchedEffect(api) {
        if (s.artists == null || s.loadFailed) {
            val r = runCatching { api.artists() }
            s.loadFailed = r.isFailure
            s.artists = r.getOrNull() ?: emptyList()
        }
    }

    val album = s.album
    val artist = s.artist

    BackHandler(enabled = album != null || artist != null) {
        if (s.album != null) {
            s.pendingFocusAlbum = s.album?.id
            s.album = null
        } else {
            s.pendingFocusArtist = s.artist?.id
            s.pendingFocusAlbum = null
            s.artist = null
            s.albums = null
        }
    }

    when {
        album != null -> AlbumDetail(api, album, onAction, onSong)
        artist != null -> AlbumsGrid(api, s, artist, onAction)
        else -> ArtistsGrid(api, s)
    }
}

// ---------------------------------------------------------------------------
// Album artists (+ alphabet index on the right)
// ---------------------------------------------------------------------------

@Composable
private fun ArtistsGrid(api: LmsApi, s: LibraryState) {
    val artists = s.artists
    when {
        artists == null -> CenterText("Loading…")
        s.loadFailed -> CenterText("Couldn't reach LMS.\nCheck the server address and web port in Settings.")
        artists.isEmpty() -> CenterText("No album artists found")
        else -> {
            val scope = rememberCoroutineScope()
            val firstIndex = remember(artists) {
                val m = LinkedHashMap<String, Int>()
                artists.forEachIndexed { i, a -> if (!m.containsKey(a.key)) m[a.key] = i }
                m
            }
            val letters = remember(firstIndex) { firstIndex.keys.sortedBy { if (it == "1") "" else it } }
            val topKey = artists.getOrNull(s.artistGrid.firstVisibleItemIndex)?.key

            Row(Modifier.fillMaxSize()) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(130.dp),
                    state = s.artistGrid,
                    contentPadding = PaddingValues(start = 24.dp, top = 24.dp, bottom = 24.dp, end = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                ) {
                    itemsIndexed(artists, key = { _, a -> a.id }) { _, artist -> ArtistCell(api, s, artist) }
                }
                AlphabetRail(
                    letters = letters,
                    active = topKey,
                    // Focusing a letter scrolls so its first artist is on the top row...
                    onFocus = { l -> firstIndex[l]?.let { i -> scope.launch { s.artistGrid.scrollToItem(i) } } },
                    // ...pressing OK moves selection to that artist.
                    onPick = { l -> firstIndex[l]?.let { i -> s.pendingFocusArtist = artists[i].id } },
                )
            }
        }
    }
}

@Composable
private fun AlphabetRail(
    letters: List<String>,
    active: String?,
    onFocus: (String) -> Unit,
    onPick: (String) -> Unit,
) {
    Column(
        Modifier.width(44.dp).fillMaxHeight().padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        letters.forEach { l ->
            Focusable(
                Modifier.weight(1f).fillMaxWidth(),
                shape = RoundedCornerShape(6.dp),
                focusScale = 1f,
                onFocusChange = { if (it) onFocus(l) },
                onClick = { onPick(l) },
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        l,
                        color = if (l == active) C.accent else C.sub,
                        fontSize = 12.sp,
                        fontWeight = if (l == active) FontWeight.Bold else FontWeight.Normal,
                    )
                }
            }
        }
    }
}

@Composable
private fun ArtistCell(api: LmsApi, s: LibraryState, artist: Artist) {
    val fr = remember { FocusRequester() }
    var cover by remember(artist.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(artist.id) { cover = ArtistCovers.get(api, artist.id) }
    // Re-runs whenever a new focus target is set (back-navigation or letter picked).
    LaunchedEffect(s.pendingFocusArtist) {
        if (s.pendingFocusArtist == artist.id) {
            s.pendingFocusArtist = null
            fr.safeRequest()
        }
    }

    Focusable(
        Modifier.fillMaxWidth().focusRequester(fr),
        onClick = {
            s.albums = null
            s.pendingFocusAlbum = FIRST
            s.artist = artist
        },
    ) {
        Column(Modifier.fillMaxWidth().padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Art(api.coverUrl(cover, 200), Modifier.size(96.dp), CircleShape, artist.name)
            Spacer(Modifier.height(8.dp))
            Text(
                artist.name,
                color = C.text,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Albums of one artist
// ---------------------------------------------------------------------------

@Composable
private fun AlbumsGrid(api: LmsApi, s: LibraryState, artist: Artist, onAction: (AlbumAction, Album) -> Unit) {
    LaunchedEffect(artist.id) {
        if (s.albums == null) s.albums = runCatching { api.albumsByArtist(artist) }.getOrNull() ?: emptyList()
    }
    val albums = s.albums
    var menuAlbum by remember { mutableStateOf<Album?>(null) }

    Column(Modifier.fillMaxSize()) {
        Text(
            artist.name,
            color = C.text,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 32.dp, top = 24.dp, end = 32.dp),
        )
        when {
            albums == null -> CenterText("Loading…")
            albums.isEmpty() -> CenterText("No albums found")
            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(150.dp),
                state = s.albumGrid,
                contentPadding = PaddingValues(24.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                itemsIndexed(albums, key = { _, a -> a.id }) { index, album ->
                    AlbumCell(api, s, album, index, onLongClick = { menuAlbum = album })
                }
            }
        }
    }

    menuAlbum?.let { m ->
        PlayDialog(PlayTarget(m.title, m.artist), onDismiss = { menuAlbum = null }, onAction = { onAction(it, m) })
    }
}

@Composable
private fun AlbumCell(api: LmsApi, s: LibraryState, album: Album, index: Int, onLongClick: () -> Unit) {
    val fr = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        val want = s.pendingFocusAlbum
        if (want != null && (want == album.id || (want == FIRST && index == 0))) {
            s.pendingFocusAlbum = null
            fr.safeRequest()
        }
    }

    Focusable(
        Modifier.fillMaxWidth().focusRequester(fr),
        onLongClick = onLongClick,
        onClick = {
            s.tracks = null
            s.album = album
        },
    ) {
        Column(Modifier.fillMaxWidth().padding(8.dp)) {
            Art(api.coverUrl(album.coverId, 300), Modifier.fillMaxWidth().aspectRatio(1f), label = album.title)
            Spacer(Modifier.height(6.dp))
            Text(album.title, color = C.text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (album.year > 0) album.year.toString() else " ", color = C.sub, fontSize = 12.sp)
        }
    }
}

// ---------------------------------------------------------------------------
// Album page + action menu
// ---------------------------------------------------------------------------

@Composable
fun AlbumDetail(
    api: LmsApi,
    album: Album,
    onAction: (AlbumAction, Album) -> Unit,
    onSong: (AlbumAction, Song) -> Unit,
) {
    var tracks by remember(album.id) { mutableStateOf<List<Track>?>(null) }
    LaunchedEffect(album.id) { tracks = runCatching { api.tracks(album.id) }.getOrNull() ?: emptyList() }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { first.safeRequest() }
    var menuTrack by remember { mutableStateOf<Track?>(null) }
    val list = tracks

    Row(Modifier.fillMaxSize().padding(24.dp), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
        Column(Modifier.width(230.dp)) {
            Art(api.coverUrl(album.coverId, 500), Modifier.size(230.dp), label = album.title)
            Spacer(Modifier.height(10.dp))
            Text(album.title, color = C.text, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 3)
            Text(album.artist, color = C.sub, fontSize = 14.sp, maxLines = 1)
            if (album.year > 0) Text(album.year.toString(), color = C.sub, fontSize = 13.sp)
            Spacer(Modifier.height(12.dp))
            AlbumAction.values().forEachIndexed { i, a ->
                ActionButton(
                    a.label,
                    Modifier.fillMaxWidth().padding(vertical = 3.dp).then(
                        if (i == 0) Modifier.focusRequester(first) else Modifier
                    ),
                ) { onAction(a, album) }
            }
        }
        when {
            list == null -> CenterText("Loading…")
            else -> LazyColumn(Modifier.weight(1f).fillMaxSize()) {
                items(list) { t ->
                    Focusable(Modifier.fillMaxWidth(), focusScale = 1f, onClick = { menuTrack = t }) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                if (t.number > 0) t.number.toString() else "",
                                color = C.sub, fontSize = 13.sp, modifier = Modifier.width(32.dp),
                            )
                            Text(
                                t.title, color = C.text, fontSize = 14.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                            )
                            Text(fmt(t.durationSec), color = C.sub, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }

    menuTrack?.let { t ->
        PlayDialog(
            PlayTarget(t.title, album.title),
            onDismiss = { menuTrack = null },
            onAction = { onSong(it, Song(t.id, t.title, album.artist, album.title, album.coverId, t.durationSec)) },
        )
    }
}

