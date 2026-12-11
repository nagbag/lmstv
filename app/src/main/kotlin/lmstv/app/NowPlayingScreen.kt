package lmstv.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtMost
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

typealias Send = (suspend LmsApi.() -> Unit) -> Unit

enum class NpView { Normal, Queue, Lyrics }

@Composable
fun NowPlayingScreen(
    api: LmsApi,
    now: NowPlaying,
    send: Send,
    view: NpView,
    onView: (NpView) -> Unit,
    fullscreen: Boolean,
) {
    val ctx = LocalContext.current
    val step = remember { Prefs.seekStep(ctx) }
    var seekTarget by remember { mutableStateOf<Double?>(null) }
    var showSync by remember { mutableStateOf(false) }
    val cur = now.current

    // Left/Right on the bar only moves a pending target; one seek is sent after the last press.
    LaunchedEffect(seekTarget) {
        val t = seekTarget
        if (t != null) {
            delay(600)
            send { seek(t) }
            seekTarget = null
        }
    }

    val transport: @Composable () -> Unit = {
        ProgressBar(shownSec = seekTarget ?: now.elapsedSec, durSec = now.durationSec) { dir ->
            val base = seekTarget ?: now.elapsedSec
            seekTarget = (base + dir * step).coerceIn(0.0, (now.durationSec - 2).coerceAtLeast(0.0))
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RoundButton(Glyph.Prev) { send { previous() } }
            RoundButton(if (now.isPlaying) Glyph.Pause else Glyph.Play, 60.dp) { send { togglePlay(now.mode) } }
            RoundButton(Glyph.Next) { send { next() } }
            Spacer(Modifier.weight(1f))
            // Press the active one again to return to the plain view.
            ActionButton("Queue", Modifier.width(96.dp), accent = view == NpView.Queue) {
                onView(if (view == NpView.Queue) NpView.Normal else NpView.Queue)
            }
            ActionButton("Lyrics", Modifier.width(96.dp), accent = view == NpView.Lyrics) {
                onView(if (view == NpView.Lyrics) NpView.Normal else NpView.Lyrics)
            }
            ActionButton("Sync", Modifier.width(80.dp)) { showSync = true }
        }
    }
    if (showSync) SyncDialog(api) { showSync = false }

    if (fullscreen) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val art = (maxHeight - 300.dp).coerceIn(160.dp, 420.dp).coerceAtMost(maxWidth * 0.38f)
            Column(Modifier.fillMaxSize().padding(start = 40.dp, end = 40.dp, top = 64.dp, bottom = 28.dp)) {
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                    Column(Modifier.width(art).align(Alignment.CenterVertically)) {
                        Art(api.coverUrl(cur?.coverId, 800), Modifier.size(art), RoundedCornerShape(14.dp), cur?.title ?: "")
                        if (view != NpView.Normal) {
                            Spacer(Modifier.height(14.dp))
                            Text(
                                cur?.title ?: "Nothing playing",
                                color = C.text, fontSize = 24.sp, fontWeight = FontWeight.Bold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                            Text(cur?.artist ?: "", color = C.sub, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(cur?.album ?: "", color = C.sub, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        when (view) {
                            NpView.Lyrics -> LyricsPanel(api, now, cur)
                            NpView.Queue -> QueueList(api, now, send)
                            NpView.Normal -> Column(Modifier.align(Alignment.CenterStart)) {
                                Text(
                                    cur?.title ?: "Nothing playing",
                                    color = C.text, fontSize = 36.sp, fontWeight = FontWeight.Bold,
                                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                                )
                                Text(cur?.artist ?: "", color = C.sub, fontSize = 22.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(cur?.album ?: "", color = C.sub, fontSize = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                transport()
            }
        }
    } else {
        Row(Modifier.fillMaxSize().padding(24.dp), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
            // Art column: in queue/lyrics views the track info sits above the (unchanged) art.
            Column(Modifier.width(260.dp).align(Alignment.CenterVertically)) {
                if (view != NpView.Normal) {
                    Text(
                        cur?.title ?: "Nothing playing",
                        color = C.text, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Text(cur?.artist ?: "", color = C.sub, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(cur?.album ?: "", color = C.sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(12.dp))
                }
                Art(api.coverUrl(cur?.coverId, 500), Modifier.size(260.dp), RoundedCornerShape(12.dp), cur?.title ?: "")
            }

            Column(Modifier.weight(1f).fillMaxHeight()) {
                when (view) {
                    NpView.Normal -> Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                        Text(
                            cur?.title ?: "Nothing playing",
                            color = C.text, fontSize = 28.sp, fontWeight = FontWeight.Bold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        Text(cur?.artist ?: "", color = C.sub, fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(cur?.album ?: "", color = C.sub, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    NpView.Queue -> Box(Modifier.weight(1f).fillMaxWidth().padding(bottom = 8.dp)) {
                        QueueList(api, now, send)
                    }
                    NpView.Lyrics -> Box(Modifier.weight(1f).fillMaxWidth().padding(bottom = 8.dp)) {
                        LyricsPanel(api, now, cur)
                    }
                }
                transport()
            }
        }
    }
}

@Composable
fun RoundButton(g: Glyph, size: Dp = 48.dp, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Focusable(modifier.size(size), shape = CircleShape, onClick = onClick) {
        Box(
            Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.08f)),
            contentAlignment = Alignment.Center,
        ) { GlyphIcon(g) }
    }
}

/** Focus it and press Left/Right to step back/forward (configured in Settings). */
@Composable
private fun ProgressBar(shownSec: Double, durSec: Double, onStep: (Int) -> Unit) {
    val frac = if (durSec > 0) (shownSec / durSec).toFloat().coerceIn(0f, 1f) else 0f
    var focused by remember { mutableStateOf(false) }

    Column {
        Box(
            Modifier
                .fillMaxWidth()
                .height(28.dp)
                .onKeyEvent { e ->
                    if (e.type == KeyEventType.KeyDown && durSec > 0) {
                        when (e.key) {
                            Key.DirectionLeft -> { onStep(-1); true }
                            Key.DirectionRight -> { onStep(1); true }
                            else -> false
                        }
                    } else {
                        false
                    }
                }
                .onFocusChanged { focused = it.isFocused }
                .focusable()
                .border(
                    if (focused) 2.dp else 0.dp,
                    if (focused) Color.White else Color.Transparent,
                    RoundedCornerShape(8.dp),
                )
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(if (focused) 10.dp else 6.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(Color.White.copy(alpha = 0.18f))
            ) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(C.accent))
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            Text(fmt(shownSec), color = C.sub, fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            Text(fmt(durSec), color = C.sub, fontSize = 12.sp)
        }
    }
}

// ---------------------------------------------------------------------------
// Queue
// ---------------------------------------------------------------------------

@Composable
private fun QueueList(api: LmsApi, now: NowPlaying, send: Send) {
    val state = rememberLazyListState()
    LaunchedEffect(Unit) {
        if (now.currentIndex in now.queue.indices) state.scrollToItem(now.currentIndex)
    }
    if (now.queue.isEmpty()) {
        CenterText("Queue is empty")
    } else {
        LazyColumn(state = state, modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(now.queue, key = { it.index }) { q ->
                val isCur = q.index == now.currentIndex
                Focusable(Modifier.fillMaxWidth(), focusScale = 1f, onClick = { send { jumpTo(q.index) } }) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(if (isCur) C.accent.copy(alpha = 0.22f) else Color.Transparent)
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Art(api.coverUrl(q.coverId, 100), Modifier.size(40.dp), label = q.title)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                q.title,
                                color = if (isCur) C.accent else C.text,
                                fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text(q.artist, color = C.sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(fmt(q.durationSec), color = C.sub, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Lyrics
// ---------------------------------------------------------------------------

/** Playhead in ms, interpolated between the 1 s status polls so word highlighting is smooth. */
@Composable
fun rememberPlayheadMs(now: NowPlaying): Long {
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(100)
            tick++
        }
    }
    @Suppress("UNUSED_VARIABLE") val subscribe = tick
    val base = (now.elapsedSec * 1000).toLong()
    return if (now.isPlaying) base + (System.currentTimeMillis() - now.receivedAtMs).coerceIn(0L, 2500L) else base
}

@Composable
private fun LyricsPanel(api: LmsApi, now: NowPlaying, cur: QueueItem?) {
    var loading by remember(cur?.id) { mutableStateOf(true) }
    var lyrics by remember(cur?.id) { mutableStateOf<Lyrics?>(null) }

    LaunchedEffect(cur?.id) {
        loading = true
        lyrics = if (cur == null) null else runCatching { api.lyrics(cur.id) }.getOrNull()
        loading = false
    }

    val l = lyrics
    when {
        cur == null -> CenterText("Nothing playing")
        loading -> CenterText("Loading lyrics…")
        l == null -> CenterText("No lyrics found")
        else -> Column(Modifier.fillMaxSize()) {
            Text(
                "${l.kind.label} · ${if (l.fromTag) "from tag" else "from file"}",
                color = C.sub, fontSize = 11.sp,
            )
            Spacer(Modifier.height(6.dp))
            if (l.synced) SyncedLyrics(l, rememberPlayheadMs(now)) else PlainLyrics(l.plain)
        }
    }
}

@Composable
private fun SyncedLyrics(l: Lyrics, playheadMs: Long) {
    val lines = l.lines
    val idx = lines.indexOfLast { it.ms <= playheadMs }
    val listState = rememberLazyListState()
    LaunchedEffect(idx) {
        if (idx >= 0) listState.animateScrollToItem((idx - 1).coerceAtLeast(0))
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        itemsIndexed(lines) { i, line ->
            val words = line.words
            if (i == idx && words != null) {
                // enhanced LRC: words light up as they are sung
                Text(
                    buildAnnotatedString {
                        words.forEach { w ->
                            withStyle(
                                SpanStyle(color = if (w.ms <= playheadMs) C.accent else Color.White.copy(alpha = 0.55f))
                            ) { append(w.text) }
                        }
                    },
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                )
            } else {
                Text(
                    line.text,
                    color = when {
                        i == idx -> Color.White
                        i < idx -> C.sub.copy(alpha = 0.5f)
                        else -> C.sub
                    },
                    fontSize = if (i == idx) 22.sp else 17.sp,
                    fontWeight = if (i == idx) FontWeight.Bold else FontWeight.Normal,
                )
            }
        }
    }
}

/** Unsynced lyrics: focus the box and use Up/Down to scroll (at the ends focus moves on as usual). */
@Composable
private fun PlainLyrics(text: String) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) {
                    false
                } else {
                    when (e.key) {
                        Key.DirectionDown -> if (scroll.canScrollForward) {
                            scope.launch { scroll.animateScrollBy(160f) }
                            true
                        } else false
                        Key.DirectionUp -> if (scroll.canScrollBackward) {
                            scope.launch { scroll.animateScrollBy(-160f) }
                            true
                        } else false
                        else -> false
                    }
                }
            }
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .border(
                if (focused) 2.dp else 0.dp,
                if (focused) Color.White else Color.Transparent,
                RoundedCornerShape(8.dp),
            )
            .verticalScroll(scroll)
            .padding(12.dp)
    ) {
        Text(text, color = C.text, fontSize = 17.sp, lineHeight = 24.sp)
    }
}
