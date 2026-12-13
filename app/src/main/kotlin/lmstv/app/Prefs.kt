package lmstv.app

import android.content.Context
import lmstv.slim.macToString
import lmstv.slim.randomMac

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("lmstv", Context.MODE_PRIVATE)

    fun server(c: Context): String? = sp(c).getString("server", null)

    /** LMS web/JSON-RPC port (not the SlimProto port 3483). */
    fun httpPort(c: Context): Int = sp(c).getInt("http_port", 9000)

    /** Base URL of a static file server exposing the music folder (for .lrc/.elrc/.txt next to tracks). */
    fun lyricsUrl(c: Context): String? = sp(c).getString("lyrics_url", null)?.takeIf { it.isNotBlank() }

    fun seekStep(c: Context): Int = sp(c).getInt("seek_step", 10)
    fun setSeekStep(c: Context, v: Int) = sp(c).edit().putInt("seek_step", v).apply()

    fun dynamicTheme(c: Context): Boolean = sp(c).getBoolean("dynamic_theme", true)
    fun setDynamicTheme(c: Context, v: Boolean) = sp(c).edit().putBoolean("dynamic_theme", v).apply()

    /** Name LMS shows for this player; null = device model. */
    fun playerName(c: Context): String? = sp(c).getString("player_name", null)?.takeIf { it.isNotBlank() }
    fun setPlayerName(c: Context, v: String) = sp(c).edit().putString("player_name", v).apply()

    /** Shift synced lyrics: positive shows lines earlier, negative later. */
    fun lyricsOffsetMs(c: Context): Int = sp(c).getInt("lyrics_offset_ms", 0)
    fun setLyricsOffsetMs(c: Context, v: Int) = sp(c).edit().putInt("lyrics_offset_ms", v).apply()

    /** Experimental: read lyrics from the audio file's own tags when LMS returns none. */
    fun fileTagLyrics(c: Context): Boolean = sp(c).getBoolean("file_tag_lyrics", false)
    fun setFileTagLyrics(c: Context, v: Boolean) = sp(c).edit().putBoolean("file_tag_lyrics", v).apply()

    /** LMS sync "player audio delay" (ms). Kept here too and pushed to LMS on every connect. */
    fun playDelay(c: Context): Int = sp(c).getInt("play_delay_ms", 0)
    fun setPlayDelay(c: Context, v: Int) = sp(c).edit().putInt("play_delay_ms", v).apply()

    /** Correct this device's audio clock drift by resampling very slightly. */
    fun driftCorrection(c: Context): Boolean = sp(c).getBoolean("drift_correction", true)
    fun setDriftCorrection(c: Context, v: Boolean) = sp(c).edit().putBoolean("drift_correction", v).apply()

    /** This TV's audio clock vs its system clock (ppm) as last measured, so correction starts right away. */
    fun clockPpm(c: Context): Double? =
        if (sp(c).contains("clock_ppm")) sp(c).getFloat("clock_ppm", 0f).toDouble() else null
    fun setClockPpm(c: Context, v: Double) = sp(c).edit().putFloat("clock_ppm", v.toFloat()).apply()
    /** System clock vs network time (ppm), saved so the next start is locked at once. */
    fun sysClockPpm(c: Context): Double? =
        if (sp(c).contains("sys_clock_ppm")) sp(c).getFloat("sys_clock_ppm", 0f).toDouble() else null
    fun setSysClockPpm(c: Context, v: Double) = sp(c).edit().putFloat("sys_clock_ppm", v.toFloat()).apply()

    /** LMS "minSyncAdjust": smallest drift (ms) LMS bothers correcting. LMS default 30, floor 10. */
    fun syncTolerance(c: Context): Int = sp(c).getInt("sync_tolerance_ms", 10)
    fun setSyncTolerance(c: Context, v: Int) = sp(c).edit().putInt("sync_tolerance_ms", v).apply()

    /** Player id LMS knows us by. Shared by the player service and the UI. */
    fun mac(c: Context): String =
        sp(c).getString("mac", null)
            ?: macToString(randomMac()).also { sp(c).edit().putString("mac", it).apply() }

    fun save(c: Context, server: String?, httpPort: Int?, lyricsUrl: String? = null) {
        val e = sp(c).edit()
        if (server != null) e.putString("server", server)
        if (httpPort != null) e.putInt("http_port", httpPort)
        if (lyricsUrl != null) e.putString("lyrics_url", lyricsUrl)
        e.apply()
    }
}
