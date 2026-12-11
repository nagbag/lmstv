package lmstv.app

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import kotlinx.coroutines.delay

fun fmt(sec: Double): String {
    val s = sec.toInt().coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

/** requestFocus() throws if the node isn't attached yet; retry briefly. */
suspend fun FocusRequester.safeRequest() {
    repeat(6) {
        try {
            requestFocus()
            return
        } catch (_: Exception) {
            delay(60)
        }
    }
}

/** D-pad friendly clickable: grows and gets an outline when focused. Long-press = hold OK. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Focusable(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(12.dp),
    focusScale: Float = 1.06f,
    onLongClick: (() -> Unit)? = null,
    onFocusChange: (Boolean) -> Unit = {},
    onClick: () -> Unit,
    content: @Composable BoxScope.(focused: Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) focusScale else 1f, label = "focusScale")
    Box(
        modifier
            .onFocusChanged {
                focused = it.isFocused
                onFocusChange(it.isFocused)
            }
            .scale(scale)
            .clip(shape)
            .background(if (focused) C.card else Color.Transparent)
            .border(if (focused) 3.dp else 0.dp, if (focused) Color.White else Color.Transparent, shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) { content(focused) }
}

@Composable
fun Art(
    url: String?,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(8.dp),
    label: String = "",
) {
    Box(modifier.clip(shape).background(C.card), contentAlignment = Alignment.Center) {
        Text(label.take(1).uppercase(), color = C.sub, fontSize = 28.sp)
        if (url != null) {
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
fun CenterText(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = C.sub, fontSize = 16.sp, textAlign = TextAlign.Center)
    }
}

@Composable
fun SectionHeader(text: String) {
    Text(
        text,
        color = C.text,
        fontSize = 16.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 14.dp, bottom = 4.dp),
    )
}

@Composable
fun ActionButton(
    label: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    Focusable(modifier, onClick = onClick) { focused ->
        Box(
            Modifier
                .fillMaxWidth()
                .background(if (accent && !focused) C.accent.copy(alpha = 0.35f) else Color.Transparent)
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Text(label, color = C.text, fontSize = 14.sp)
        }
    }
}

/** Play now / Play next / Add to queue for an album or a song. */
@Composable
fun PlayDialog(target: PlayTarget, onDismiss: () -> Unit, onAction: (AlbumAction) -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { first.safeRequest() }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.width(340.dp).clip(RoundedCornerShape(16.dp)).background(C.panel).padding(20.dp)
        ) {
            Text(target.title, color = C.text, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 2)
            Text(target.subtitle, color = C.sub, fontSize = 14.sp, maxLines = 1)
            Spacer(Modifier.height(14.dp))
            AlbumAction.values().forEachIndexed { i, a ->
                ActionButton(
                    a.label,
                    Modifier.fillMaxWidth().padding(vertical = 3.dp).then(
                        if (i == 0) Modifier.focusRequester(first) else Modifier
                    ),
                ) {
                    onAction(a)
                    onDismiss()
                }
            }
        }
    }
}

enum class Glyph { Play, Pause, Next, Prev, Expand, Collapse, ChevLeft, ChevRight }

@Composable
fun GlyphIcon(g: Glyph, modifier: Modifier = Modifier.size(26.dp), color: Color = Color.White) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val sw = w * 0.1f
        val l = 0.28f
        fun corner(cx: Float, cy: Float, sx: Float, sy: Float) {
            drawLine(color, Offset(w * cx, h * cy), Offset(w * (cx + sx * l), h * cy), sw)
            drawLine(color, Offset(w * cx, h * cy), Offset(w * cx, h * (cy + sy * l)), sw)
        }
        when (g) {
            Glyph.Play -> drawPath(
                Path().apply {
                    moveTo(w * 0.25f, h * 0.12f); lineTo(w * 0.88f, h * 0.5f); lineTo(w * 0.25f, h * 0.88f); close()
                },
                color,
            )
            Glyph.Pause -> {
                drawRect(color, Offset(w * 0.22f, h * 0.12f), Size(w * 0.2f, h * 0.76f))
                drawRect(color, Offset(w * 0.58f, h * 0.12f), Size(w * 0.2f, h * 0.76f))
            }
            Glyph.Next -> {
                drawPath(
                    Path().apply {
                        moveTo(w * 0.12f, h * 0.15f); lineTo(w * 0.68f, h * 0.5f); lineTo(w * 0.12f, h * 0.85f); close()
                    },
                    color,
                )
                drawRect(color, Offset(w * 0.74f, h * 0.15f), Size(w * 0.14f, h * 0.7f))
            }
            Glyph.Prev -> {
                drawPath(
                    Path().apply {
                        moveTo(w * 0.88f, h * 0.15f); lineTo(w * 0.32f, h * 0.5f); lineTo(w * 0.88f, h * 0.85f); close()
                    },
                    color,
                )
                drawRect(color, Offset(w * 0.12f, h * 0.15f), Size(w * 0.14f, h * 0.7f))
            }
            Glyph.ChevLeft -> {
                drawLine(color, Offset(w * 0.62f, h * 0.2f), Offset(w * 0.32f, h * 0.5f), sw)
                drawLine(color, Offset(w * 0.32f, h * 0.5f), Offset(w * 0.62f, h * 0.8f), sw)
                drawLine(color, Offset(w * 0.2f, h * 0.2f), Offset(w * 0.2f, h * 0.8f), sw)
            }
            Glyph.ChevRight -> {
                drawLine(color, Offset(w * 0.38f, h * 0.2f), Offset(w * 0.68f, h * 0.5f), sw)
                drawLine(color, Offset(w * 0.68f, h * 0.5f), Offset(w * 0.38f, h * 0.8f), sw)
                drawLine(color, Offset(w * 0.8f, h * 0.2f), Offset(w * 0.8f, h * 0.8f), sw)
            }
            Glyph.Expand -> {
                corner(0.15f, 0.15f, 1f, 1f); corner(0.85f, 0.15f, -1f, 1f)
                corner(0.15f, 0.85f, 1f, -1f); corner(0.85f, 0.85f, -1f, -1f)
            }
            Glyph.Collapse -> {
                corner(0.40f, 0.40f, -1f, -1f); corner(0.60f, 0.40f, 1f, -1f)
                corner(0.40f, 0.60f, -1f, 1f); corner(0.60f, 0.60f, 1f, 1f)
            }
        }
    }
}

data class PlayTarget(val title: String, val subtitle: String)

/** Remembers which cell was open so focus can return to it after a detail page or dialog closes. */
object Restore {
    var key by mutableStateOf<String?>(null)
    var last: String? = null
    fun back() { key = last }
}

@Composable
fun RestoreFocus(key: String, fr: FocusRequester) {
    LaunchedEffect(Restore.key) {
        if (Restore.key == key) {
            Restore.key = null
            fr.safeRequest()
        }
    }
}
