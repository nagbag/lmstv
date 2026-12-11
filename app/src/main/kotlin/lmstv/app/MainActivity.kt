package lmstv.app

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var apiState by mutableStateOf<LmsApi?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyIntent(intent)
        setContent { LmsTvApp(apiState) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        applyIntent(intent)
    }

    /**
     * adb: am start -n lmstv.app/.MainActivity --es server <ip> --ei http_port <port> [--es lyrics_url <url>]
     */
    private fun applyIntent(i: Intent?) {
        val server = i?.getStringExtra("server")
        val port = if (i != null && i.hasExtra("http_port")) i.getIntExtra("http_port", 9000) else null
        val lyricsUrl = i?.getStringExtra("lyrics_url")
        val changed = server != null || port != null
        Prefs.save(this, server, port, lyricsUrl)

        val saved = Prefs.server(this) ?: return
        val svc = Intent(this, PlayerService::class.java)
        if (changed) stopService(svc)
        startForegroundService(svc)
        apiState = LmsApi(saved, Prefs.httpPort(this), Prefs.mac(this), Prefs.lyricsUrl(this))
    }
}

enum class Tab(val label: String) {
    Home("Home"),
    Search("Search"),
    Artists("Album artists"),
    NowPlaying("Now playing"),
    Settings("Settings"),
}

@Composable
fun LmsTvApp(api: LmsApi?) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        var tab by remember { mutableStateOf(Tab.Home) }
        var now by remember { mutableStateOf(NowPlaying()) }
        val library = remember(api) { LibraryState() }
        val home = remember(api) { HomeState() }
        val search = remember(api) { SearchState() }
        val navFocus = remember { FocusRequester() }

        var detail by remember { mutableStateOf<Album?>(null) }
        var npView by remember { mutableStateOf(NpView.Normal) }
        var fullscreen by remember { mutableStateOf(false) }
        var dynamic by remember { mutableStateOf(Prefs.dynamicTheme(ctx)) }

        // Give the side tabs focus on launch so the remote works straight away.
        LaunchedEffect(Unit) { navFocus.safeRequest() }

        // Poll player status once a second.
        LaunchedEffect(api) {
            if (api != null) {
                while (true) {
                    runCatching { api.status() }.onSuccess { now = it }
                    delay(1000)
                }
            }
        }

        // Theme follows the current album art.
        val coverId = now.current?.coverId
        LaunchedEffect(coverId, dynamic, api) {
            val url = if (dynamic && api != null) api.coverUrl(coverId, 100) else null
            C.setSeed(if (url == null) null else runCatching { coverSeedColor(ctx, url) }.getOrNull())
        }

        // Run a command, then refresh status immediately.
        val send: Send = { block ->
            if (api != null) {
                scope.launch {
                    runCatching { api.block() }
                    runCatching { api.status() }.onSuccess { now = it }
                }
            }
        }

        val onAlbumAction: (AlbumAction, Album) -> Unit = { action, album ->
            send {
                when (action) {
                    AlbumAction.PlayNow -> playAlbum(album.id)
                    AlbumAction.PlayNext -> playAlbumNext(album.id)
                    AlbumAction.Queue -> queueAlbum(album.id)
                }
            }
            val msg = when (action) {
                AlbumAction.PlayNow -> "Playing ${album.title}"
                AlbumAction.PlayNext -> "Playing ${album.title} next"
                AlbumAction.Queue -> "Added ${album.title} to queue"
            }
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        }

        val onSongAction: (AlbumAction, Song) -> Unit = { action, song ->
            send {
                when (action) {
                    AlbumAction.PlayNow -> playSong(song.id)
                    AlbumAction.PlayNext -> playSongNext(song.id)
                    AlbumAction.Queue -> queueSong(song.id)
                }
            }
            val msg = when (action) {
                AlbumAction.PlayNow -> "Playing ${song.title}"
                AlbumAction.PlayNext -> "Playing ${song.title} next"
                AlbumAction.Queue -> "Added ${song.title} to queue"
            }
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        }

        val railButton = remember { FocusRequester() }
        val sideButton = remember { FocusRequester() }
        val setFullscreen: (Boolean) -> Unit = { v ->
            if (v && npView == NpView.Normal) npView = NpView.Queue
            fullscreen = v
        }
        BackHandler(enabled = fullscreen) { setFullscreen(false) }
        // Keep focus on the collapse/expand button when the sidebar hides or returns.
        var firstFs by remember { mutableStateOf(true) }
        LaunchedEffect(fullscreen) {
            if (firstFs) {
                firstFs = false
            } else {
                (if (fullscreen) sideButton else railButton).safeRequest()
            }
        }

        val selectTab: (Tab) -> Unit = {
            fullscreen = false
            detail = null
            Restore.key = null
            tab = it
        }

        val openArtist: (Artist) -> Unit = { a ->
            detail = null
            library.album = null
            library.albums = null
            library.pendingFocusAlbum = -1
            library.artist = a
            tab = Tab.Artists
        }

        // Album page opened from Home or Search; Back returns to where it was opened.
        BackHandler(enabled = detail != null) {
            detail = null
            Restore.back()
        }

        Row(Modifier.fillMaxSize().background(C.bg)) {
            if (!fullscreen) {
                NavRail(api, now, tab, navFocus, railButton, selectTab) { setFullscreen(true) }
            }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                val d = detail
                when {
                    api == null -> CenterText(
                        "No server set. From a terminal run:\n" +
                            "adb shell am start -n lmstv.app/.MainActivity --es server <lms-ip> --ei http_port <web-port>"
                    )
                    d != null -> AlbumDetail(api, d, onAlbumAction, onSongAction)
                    tab == Tab.Home -> HomeScreen(api, home, onAlbum = { detail = it }, onAction = onAlbumAction)
                    tab == Tab.Search -> SearchScreen(
                        api, search,
                        onAlbum = { detail = it },
                        onArtist = openArtist,
                        onAlbumAction = onAlbumAction,
                        onSong = onSongAction,
                    )
                    tab == Tab.Artists -> LibraryScreen(api, library, onAlbumAction, onSongAction)
                    tab == Tab.NowPlaying -> NowPlayingScreen(
                        api, now, send,
                        view = npView, onView = { npView = it },
                        fullscreen = fullscreen,
                    )
                    else -> SettingsScreen(dynamic) {
                        dynamic = it
                        Prefs.setDynamicTheme(ctx, it)
                    }
                }
                if (fullscreen) {
                    RoundButton(
                        Glyph.ChevRight,
                        size = 40.dp,
                        modifier = Modifier.align(Alignment.TopStart).padding(12.dp).focusRequester(sideButton),
                    ) { setFullscreen(false) }
                }
            }
        }
    }
}

/**
 * Tabs sit centred in the space above the mini player, so they move up when the mini player appears
 * (any tab except Now playing) and back down when it goes away. On Now playing a collapse button
 * sits at the top-left of the rail.
 */
@Composable
private fun NavRail(
    api: LmsApi?,
    now: NowPlaying,
    selected: Tab,
    initialFocus: FocusRequester,
    collapseFocus: FocusRequester,
    onSelect: (Tab) -> Unit,
    onCollapse: () -> Unit,
) {
    // Tighter tab spacing while the mini player is showing, animated with it.
    val mini = api != null && selected != Tab.NowPlaying && now.current != null
    val tabGap by animateDpAsState(if (mini) 1.dp else 4.dp, label = "tabGap")
    val tabPad by animateDpAsState(if (mini) 6.dp else 12.dp, label = "tabPad")

    Box(Modifier.width(200.dp).fillMaxHeight().background(C.panel)) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Column(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.Center,
            ) {
                Tab.values().forEach { t ->
                    Focusable(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = tabGap)
                            .then(if (t == selected) Modifier.focusRequester(initialFocus) else Modifier),
                        onClick = { onSelect(t) },
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .background(if (t == selected) C.accent.copy(alpha = 0.28f) else Color.Transparent)
                                .padding(horizontal = 16.dp, vertical = tabPad)
                        ) {
                            Text(
                                t.label,
                                color = if (t == selected) Color.White else C.sub,
                                fontSize = 16.sp,
                                fontWeight = if (t == selected) FontWeight.Bold else FontWeight.Normal,
                            )
                        }
                    }
                }
            }
            Box(Modifier.fillMaxWidth().animateContentSize()) {
                if (mini && api != null) {
                    MiniPlayer(api, now) { onSelect(Tab.NowPlaying) }
                }
            }
        }
        if (selected == Tab.NowPlaying) {
            RoundButton(
                Glyph.ChevLeft,
                size = 40.dp,
                modifier = Modifier.align(Alignment.TopStart).padding(12.dp).focusRequester(collapseFocus),
            ) { onCollapse() }
        }
    }
}

@Composable
private fun MiniPlayer(api: LmsApi, now: NowPlaying, onClick: () -> Unit) {
    val cur = now.current ?: return
    val playhead = rememberPlayheadMs(now)
    val frac = if (now.durationSec > 0) (playhead / 1000.0 / now.durationSec).toFloat().coerceIn(0f, 1f) else 0f

    Focusable(Modifier.fillMaxWidth().padding(top = 8.dp), focusScale = 1.03f, onClick = onClick) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Art(api.coverUrl(cur.coverId, 200), Modifier.size(96.dp), RoundedCornerShape(8.dp), cur.title)
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.18f))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(C.accent))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                cur.title, color = C.text, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            )
            Text(cur.album, color = C.sub, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            Text(cur.artist, color = C.sub, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
    }
}

private val SEEK_OPTIONS = listOf(5, 10, 15, 30, 60)

@Composable
private fun SettingsScreen(dynamic: Boolean, onDynamic: (Boolean) -> Unit) {
    val ctx = LocalContext.current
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

        Text("Seek step (Left/Right on the progress bar)", color = C.sub, fontSize = 14.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton("-", Modifier.width(56.dp)) { change(-1) }
            Text("$step s", color = C.text, fontSize = 18.sp)
            ActionButton("+", Modifier.width(56.dp)) { change(1) }
        }

        Text("Theme colours from the current album art", color = C.sub, fontSize = 14.sp)
        ActionButton(if (dynamic) "On" else "Off", Modifier.width(120.dp), accent = dynamic) { onDynamic(!dynamic) }

        Text("Server: ${Prefs.server(ctx)}", color = C.sub, fontSize = 14.sp)
        Text("Web port: ${Prefs.httpPort(ctx)}", color = C.sub, fontSize = 14.sp)
        Text("Lyrics file server: ${Prefs.lyricsUrl(ctx) ?: "not set"}", color = C.sub, fontSize = 14.sp)
        Text("Player id: ${Prefs.mac(ctx)}", color = C.sub, fontSize = 14.sp)
        Text("Server, port and lyrics file server are set with adb for now.", color = C.sub, fontSize = 12.sp)

        // Self-update from GitHub Releases (nagbag/lmstv).
        val version = remember { Updater.currentVersion(ctx) }
        val scope = rememberCoroutineScope()
        var release by remember { mutableStateOf<Updater.Release?>(null) }
        var busy by remember { mutableStateOf(false) }
        Spacer(Modifier.height(8.dp))
        Text("App version $version", color = C.sub, fontSize = 14.sp)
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
                        } catch (e: kotlinx.coroutines.CancellationException) {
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
                        } catch (e: kotlinx.coroutines.CancellationException) {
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
    }
}
