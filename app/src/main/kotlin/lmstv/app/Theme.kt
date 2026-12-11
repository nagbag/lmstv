package lmstv.app

import android.content.Context
import android.graphics.drawable.BitmapDrawable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** App colours. bg/panel/card/accent follow the album art when dynamic colours are on. */
object C {
    private val defAccent = Color(0xFF8B7BFF)
    private val defBg = Color(0xFF0D0D12)
    private val defPanel = Color(0xFF16161E)
    private val defCard = Color(0xFF22222D)

    var bg by mutableStateOf(defBg)
    var panel by mutableStateOf(defPanel)
    var card by mutableStateOf(defCard)
    var accent by mutableStateOf(defAccent)

    val text = Color.White
    val sub = Color(0xFFA6A6B8)

    /** Tint everything from one seed colour; null (or a grey seed) restores the default theme. */
    fun setSeed(seed: Color?) {
        val hsl = FloatArray(3)
        if (seed != null) ColorUtils.colorToHSL(seed.toArgb(), hsl)
        if (seed == null || hsl[1] < 0.15f) {
            accent = defAccent; bg = defBg; panel = defPanel; card = defCard
            return
        }
        val hue = hsl[0]
        val sat = hsl[1].coerceIn(0.35f, 0.9f)
        val dark = (sat * 0.5f).coerceAtMost(0.45f)
        fun tone(s: Float, l: Float) = Color(ColorUtils.HSLToColor(floatArrayOf(hue, s, l)))
        accent = tone(sat.coerceAtLeast(0.5f), 0.66f)
        bg = tone(dark, 0.07f)
        panel = tone(dark, 0.10f)
        card = tone(dark, 0.17f)
    }
}

/**
 * Dominant/vibrant colour of a cover, via androidx.palette (modified median cut, the same family of
 * algorithm as fast-colorthief, but pure Kotlin so no NDK/JNI is needed).
 */
suspend fun coverSeedColor(ctx: Context, url: String): Color? {
    val req = ImageRequest.Builder(ctx).data(url).size(96).allowHardware(false).build()
    val res = ctx.imageLoader.execute(req)
    val bmp = ((res as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap ?: return null
    return withContext(Dispatchers.Default) {
        val p = Palette.from(bmp).maximumColorCount(16).generate()
        val sw = p.vibrantSwatch ?: p.lightVibrantSwatch ?: p.mutedSwatch ?: p.dominantSwatch
        sw?.let { Color(it.rgb) }
    }
}
