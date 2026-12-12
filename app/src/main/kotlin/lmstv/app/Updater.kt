package lmstv.app

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-update from GitHub Releases. A release must be tagged like v0.5 and carry the signed APK
 * as an asset. The installed app and the new APK must be signed with the same release key.
 */
object Updater {
    private const val REPO = "nagbag/lmstv"

    data class Release(val version: String, val apkUrl: String, val notes: String)

    /** Shown under the button in Settings. Also set by [UpdateReceiver]. */
    var status by mutableStateOf<String?>(null)

    fun currentVersion(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "0"

    suspend fun latest(): Release = withContext(Dispatchers.IO) {
        val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "lmstv")
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        try {
            when (c.responseCode) {
                200 -> {}
                404 -> throw Exception("No releases on GitHub yet")
                else -> throw Exception("GitHub answered ${c.responseCode}")
            }
            val o = JSONObject(c.inputStream.bufferedReader().readText())
            val assets = o.optJSONArray("assets")
            var apk: String? = null
            if (assets != null) for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) { apk = a.optString("browser_download_url"); break }
            }
            Release(
                version = o.optString("tag_name").removePrefix("v"),
                apkUrl = apk ?: throw Exception("Latest release has no .apk attached"),
                notes = o.optString("body"),
            )
        } finally {
            c.disconnect()
        }
    }

    /** True if [remote] (e.g. "0.10") is a higher version than [local] (e.g. "0.9"). */
    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val r = parts(remote)
        val l = parts(local)
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    suspend fun download(ctx: Context, url: String, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val out = File(ctx.cacheDir, "update.apk")
        // GitHub redirects to its download host; HttpURLConnection follows https -> https redirects.
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", "lmstv")
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
        try {
            if (c.responseCode != 200) throw Exception("Download failed: HTTP ${c.responseCode}")
            val total = c.contentLengthLong
            c.inputStream.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                        }
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        out
    }

    /**
     * Returns false (and opens the right settings screen if it can) when the user still has to
     * allow this app to install apps.
     */
    fun canInstall(ctx: Context): Boolean {
        if (ctx.packageManager.canRequestPackageInstalls()) return true
        val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(i)
            status = "Allow LMS TV to install apps, then press the button again."
        } catch (e: ActivityNotFoundException) {
            status = "Allow it in Android settings: Device Preferences > Security & restrictions > Unknown sources > LMS TV. Then press the button again."
        }
        return false
    }

    /** Hands the APK to Android's installer. The app is closed and replaced if the user confirms. */
    fun install(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("lmstv.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                s.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(ctx, id, Intent(ctx, UpdateReceiver::class.java), flags)
            // Shut the player down cleanly first (audio released, LMS told we've gone), so the
            // installer doesn't kill it mid-playback. Restarted if the install doesn't happen.
            runCatching { ctx.stopService(Intent(ctx, PlayerService::class.java)) }
            Log.d("lmstv", "update: player stopped, handing ${apk.length()} bytes to the installer")
            s.commit(pending.intentSender)
        }
    }
}

/** Receives the installer's result; shows Android's confirm screen when it asks for one. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
        val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.d("lmstv", "update install status $st $msg")
        when (st) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    c.startActivity(confirm)
                }
            }
            // Installing killed the old version; Android's installer offers Open. (Starting the
            // app from here was tried in 0.7 and didn't help: Android blocks it from the background.)
            PackageInstaller.STATUS_SUCCESS -> Updater.status = "Updated."
            PackageInstaller.STATUS_FAILURE_ABORTED -> { Updater.status = "Update cancelled."; restartPlayer(c) }
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
                Updater.status = "Install failed: the new APK is signed with a different key ($msg). Uninstall once and install the release APK by hand."
                restartPlayer(c)
            }
            else -> { Updater.status = "Install failed: ${msg ?: st}"; restartPlayer(c) }
        }
    }

    private fun restartPlayer(c: Context) {
        runCatching { c.startForegroundService(Intent(c, PlayerService::class.java)) }
            .onFailure { Log.w("lmstv", "couldn't restart the player: $it") }
    }
}

/** Logs the first start after an update, to help find why the app sometimes won't reopen. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Log.d("lmstv", "app updated to ${Updater.currentVersion(c)} (${i.action})")
    }
}
