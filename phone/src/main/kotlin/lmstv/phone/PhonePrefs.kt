package lmstv.phone

import android.content.Context
import android.os.Build
import lmstv.slim.macToString
import lmstv.slim.randomMac

/** Everything the phone player remembers. Shared by the screen and the player service. */
object PhonePrefs {
    private fun sp(c: Context) = c.getSharedPreferences("lmsphone", Context.MODE_PRIVATE)

    /** LMS address (SlimProto on 3483) and its web/JSON-RPC port. */
    fun server(c: Context): String? = sp(c).getString("server", null)?.takeIf { it.isNotBlank() }
    fun httpPort(c: Context): Int = sp(c).getInt("http_port", 9000)
    fun setServer(c: Context, host: String, httpPort: Int) =
        sp(c).edit().putString("server", host.trim()).putInt("http_port", httpPort).apply()

    /** Player id LMS knows us by: made once, then kept. */
    fun mac(c: Context): String =
        sp(c).getString("mac", null)
            ?: macToString(randomMac()).also { sp(c).edit().putString("mac", it).apply() }

    /** Name for LMS. Pushed on every connect, so it sticks. */
    fun name(c: Context): String = sp(c).getString("name", null)?.takeIf { it.isNotBlank() } ?: "Phone (${Build.MODEL})"
    fun setName(c: Context, v: String) = sp(c).edit().putString("name", v.trim()).apply()

    /** The user wants the player on (it's started again when the app opens). */
    fun playerOn(c: Context): Boolean = sp(c).getBoolean("player_on", false)
    fun setPlayerOn(c: Context, v: Boolean) = sp(c).edit().putBoolean("player_on", v).apply()

    /** LMS playDelay (ms): + if this phone is heard late, - if early. Pushed on every connect. */
    fun playDelay(c: Context): Int = sp(c).getInt("play_delay_ms", 0)
    fun setPlayDelay(c: Context, v: Int) = sp(c).edit().putInt("play_delay_ms", v).apply()

    /** LMS minSyncAdjust (ms): smallest difference LMS corrects. LMS won't go under 10. */
    fun syncTolerance(c: Context): Int = sp(c).getInt("sync_tolerance_ms", 10)
    fun setSyncTolerance(c: Context, v: Int) = sp(c).edit().putInt("sync_tolerance_ms", v).apply()

    /** Correct this phone's audio clock drift by resampling very slightly. */
    fun clockLock(c: Context): Boolean = sp(c).getBoolean("clock_lock", true)
    fun setClockLock(c: Context, v: Boolean) = sp(c).edit().putBoolean("clock_lock", v).apply()

    /** This phone's audio clock vs its system clock (ppm), so correction starts right away. */
    fun clockPpm(c: Context): Double? =
        if (sp(c).contains("clock_ppm")) sp(c).getFloat("clock_ppm", 0f).toDouble() else null
    fun setClockPpm(c: Context, v: Double) = sp(c).edit().putFloat("clock_ppm", v.toFloat()).apply()
    /** System clock vs network time (ppm), saved so the next start is locked at once. */
    fun sysClockPpm(c: Context): Double? =
        if (sp(c).contains("sys_clock_ppm")) sp(c).getFloat("sys_clock_ppm", 0f).toDouble() else null
    fun setSysClockPpm(c: Context, v: Double) = sp(c).edit().putFloat("sys_clock_ppm", v.toFloat()).apply()

    /** LMS sets the volume (in software). Off: always full scale, use the phone's volume keys. */
    fun lmsVolume(c: Context): Boolean = sp(c).getBoolean("lms_volume", true)
    fun setLmsVolume(c: Context, v: Boolean) = sp(c).edit().putBoolean("lms_volume", v).apply()

    /** App the quick settings tile opens after starting the player (package name), e.g. Squeezer. */
    fun controlApp(c: Context): String? = sp(c).getString("control_app", null)?.takeIf { it.isNotBlank() }
    fun setControlApp(c: Context, pkg: String?) = sp(c).edit().putString("control_app", pkg).apply()

    /** The tile also tells LMS to play (resume the queue) once the player is connected. */
    fun tilePlays(c: Context): Boolean = sp(c).getBoolean("tile_plays", true)
    fun setTilePlays(c: Context, v: Boolean) = sp(c).edit().putBoolean("tile_plays", v).apply()
}
