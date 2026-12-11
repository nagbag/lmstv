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
