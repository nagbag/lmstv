package lmstv.phone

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
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-update from GitHub. The phone player is released as pre-releases tagged phone-vX.Y with
 * the signed APK attached. The TV app only looks at releases/latest, which never returns a
 * pre-release, so the two never see each other's updates.
 */
object PhoneUpdater {
    private const val REPO = "nagbag/lmstv"
    private const val PREFIX = "phone-v"

    data class Release(val version: String, val apkUrl: String, val notes: String)

    /** Shown in the App section. Also set by [PhoneUpdateReceiver]. */
    var status by mutableStateOf<String?>(null)
    /** A newer release found by the check (on app open or the button). */
    var available by mutableStateOf<Release?>(null)

    fun currentVersion(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "0"

    /** The highest phone-vX release (pre-release or not), or null if there isn't one. */
    suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        val c = URL("https://api.github.com/repos/$REPO/releases?per_page=50").openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "lmstv-phone")
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        try {
            if (c.responseCode != 200) throw Exception("GitHub answered ${c.responseCode}")
            val list = JSONArray(c.inputStream.bufferedReader().readText())
            var best: Release? = null
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                if (o.optBoolean("draft")) continue
                val tag = o.optString("tag_name")
                if (!tag.startsWith(PREFIX)) continue
                val assets = o.optJSONArray("assets") ?: continue
                var apk: String? = null
                for (k in 0 until assets.length()) {
                    val a = assets.getJSONObject(k)
                    if (a.optString("name").endsWith(".apk")) { apk = a.optString("browser_download_url"); break }
                }
                if (apk == null) continue
                val r = Release(tag.removePrefix(PREFIX), apk, o.optString("body"))
                if (best == null || isNewer(r.version, best.version)) best = r
            }
            best
        } finally {
            c.disconnect()
        }
    }

    /** Checks GitHub; sets [available] and [status]. Quiet = only speak up if there's an update. */
    suspend fun check(ctx: Context, quiet: Boolean) {
        val mine = currentVersion(ctx)
        if (!quiet) status = "Checking…"
        try {
            val r = latest()
            if (r != null && isNewer(r.version, mine)) {
                available = r
                status = "Version ${r.version} is available."
            } else if (!quiet) {
                status = if (r == null) "No phone releases on GitHub yet." else "Up to date (latest is ${r.version})."
            }
        } catch (e: Exception) {
            if (!quiet) status = "Check failed: ${e.message}"
            Log.d(PlayerService.TAG, "update check failed: $e")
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
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", "lmstv-phone")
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

    /** False (and opens the settings screen) while the user still has to allow installing apps. */
    fun canInstall(ctx: Context): Boolean {
        if (ctx.packageManager.canRequestPackageInstalls()) return true
        val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(i)
            status = "Allow LMS Phone Player to install apps, then press Install again."
        } catch (e: ActivityNotFoundException) {
            status = "Allow it in Android settings: Apps > Special app access > Install unknown apps > LMS Phone Player."
        }
        return false
    }

    /** Hands the APK to Android's installer. The player is stopped first and restarted if it fails. */
    fun install(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("lmstv-phone.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                s.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(ctx, id, Intent(ctx, PhoneUpdateReceiver::class.java), flags)
            // Stop the player cleanly (keeps "player on" remembered, so it comes back after).
            runCatching { ctx.stopService(Intent(ctx, PlayerService::class.java)) }
            Log.d(PlayerService.TAG, "update: player stopped, handing ${apk.length()} bytes to the installer")
            s.commit(pending.intentSender)
        }
    }
}

/** Receives the installer's result; shows Android's confirm screen when it asks for one. */
class PhoneUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
        val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.d(PlayerService.TAG, "update install status $st $msg")
        when (st) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    c.startActivity(confirm)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> PhoneUpdater.status = "Updated."
            PackageInstaller.STATUS_FAILURE_ABORTED -> { PhoneUpdater.status = "Update cancelled."; restartPlayer(c) }
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
                PhoneUpdater.status = "Install failed: the new APK is signed with a different key ($msg). Uninstall once and install the release APK by hand."
                restartPlayer(c)
            }
            else -> { PhoneUpdater.status = "Install failed: ${msg ?: st}"; restartPlayer(c) }
        }
    }

    private fun restartPlayer(c: Context) {
        if (!PhonePrefs.playerOn(c)) return
        runCatching { c.startForegroundService(Intent(c, PlayerService::class.java)) }
            .onFailure { Log.w(PlayerService.TAG, "couldn't restart the player: $it") }
    }
}
