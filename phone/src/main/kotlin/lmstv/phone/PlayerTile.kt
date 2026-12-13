package lmstv.phone

import android.app.Activity
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast

/**
 * Quick Settings tile. Tap: the player starts in the background (no screen of ours), LMS is told
 * to play, and the control app picked in settings opens on top. Long-press opens our settings.
 *
 * Android won't let a tile start a foreground service or another app by itself, so the tap goes
 * through [TileLaunchActivity]: an invisible activity of ours that does both and closes at once.
 * Android 14+ needs it as a PendingIntent (startActivityAndCollapse(Intent) throws there).
 */
class PlayerTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        val i = Intent(this, TileLaunchActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }

    private fun refresh() {
        val t = qsTile ?: return
        val on = PlayerService.running.value
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "LMS player"
        if (Build.VERSION.SDK_INT >= 29) {
            val app = PhonePrefs.controlApp(this)?.let { appLabel(this, it) }
            t.subtitle = when {
                PhonePrefs.server(this) == null -> "Set up first"
                app != null -> (if (on) "On · " else "") + "opens $app"
                else -> if (on) "On" else "Off"
            }
        }
        t.icon = Icon.createWithResource(this, android.R.drawable.ic_media_play)
        t.updateTile()
    }

    companion object {
        /** Asks Android to put the tile in the user's quick settings (Android 13+ shows a prompt). */
        fun requestAdd(c: Context, done: (String) -> Unit) {
            if (Build.VERSION.SDK_INT < 33) {
                done("Pull down quick settings twice, tap the pencil and drag \"LMS player\" in.")
                return
            }
            val sbm = c.getSystemService(StatusBarManager::class.java)
            sbm.requestAddTileService(
                ComponentName(c, PlayerTileService::class.java),
                "LMS player",
                Icon.createWithResource(c, android.R.drawable.ic_media_play),
                c.mainExecutor,
            ) { result ->
                done(
                    when (result) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Tile added."
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "The tile is already there."
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> "Not added."
                        else -> "Couldn't add it ($result): add it by hand from the quick settings edit screen."
                    }
                )
            }
        }

        fun appLabel(c: Context, pkg: String): String? = runCatching {
            val pm = c.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull()
    }
}

/** Invisible: starts the player, opens the control app, closes. Never shows our UI. */
class TileLaunchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (PhonePrefs.server(this) == null) {
            // Nothing to connect to yet: open the app so it can be set up.
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
            return
        }
        // We're in the foreground for this moment, so Android allows the foreground service.
        runCatching { PlayerService.startAndPlay(this, PhonePrefs.tilePlays(this)) }
            .onFailure { Log.w(PlayerService.TAG, "tile: couldn't start the player: $it") }
        val pkg = PhonePrefs.controlApp(this)
        val open = pkg?.let { packageManager.getLaunchIntentForPackage(it) }
        if (open != null) {
            startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else if (pkg != null) {
            Toast.makeText(applicationContext, "Player on. ${pkg} isn't installed any more: pick another app in settings.", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(applicationContext, "Player on. Pick an app for the tile to open in LMS Phone Player.", Toast.LENGTH_LONG).show()
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}

/** Launchable apps for the control-app picker, sorted by name, without ourselves. */
data class LaunchableApp(val pkg: String, val label: String)

fun launchableApps(c: Context): List<LaunchableApp> {
    val pm = c.packageManager
    val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    @Suppress("DEPRECATION")
    val list = if (Build.VERSION.SDK_INT >= 33) pm.queryIntentActivities(i, PackageManager.ResolveInfoFlags.of(0))
    else pm.queryIntentActivities(i, 0)
    return list.map { LaunchableApp(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
        .filter { it.pkg != c.packageName }
        .distinctBy { it.pkg }
        .sortedBy { it.label.lowercase() }
}
