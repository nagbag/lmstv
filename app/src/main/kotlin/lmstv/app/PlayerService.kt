package lmstv.app

import lmstv.shared.AudioTrackSink
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.util.Log
import lmstv.slim.NetClock
import lmstv.slim.PcmEngine
import lmstv.slim.PlayerConfig
import lmstv.slim.SlimClient
import lmstv.slim.parseMac

class PlayerService : Service() {
    private var client: SlimClient? = null

    companion object {
        /** The running player, for Settings (delay shift, sync readouts). Same process. */
        @Volatile var engine: PcmEngine? = null
            private set
        /** Measures the system clock against network time, so all lmstv players run at one speed. */
        @Volatile var netClock: NetClock? = null
            private set
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("player", "Player", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "player")
            .setContentTitle("LMS TV player running")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(1, n)
        }

        val server = Prefs.server(this) ?: run { stopSelf(); return }
        val mac = Prefs.mac(this)
        val log: (String) -> Unit = { Log.d("lmstv", it) }
        log("player service started (version ${Updater.currentVersion(this)})")

        val e = PcmEngine(
            AudioTrackSink(),
            log = log,
            onOutputThread = { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) },
        )
        e.driftCorrection = Prefs.driftCorrection(this)
        e.playDelayMs = Prefs.playDelay(this).toLong()
        Prefs.clockPpm(this)?.let { e.setLearnedClock(it) }
        e.onClockLearned = { ppm -> Prefs.setClockPpm(this, ppm) }
        Prefs.sysClockPpm(this)?.let { e.setSystemClock(it) }
        engine = e
        netClock = NetClock({ NetClock.defaultServers(Prefs.server(this)) }, log) { ppm, _, _ ->
            e.setSystemClock(ppm)
            Prefs.setSysClockPpm(this, ppm)
        }.also { it.start() }

        val cl = SlimClient(
            server = server,
            config = PlayerConfig(parseMac(mac), name = Prefs.playerName(this) ?: Build.MODEL ?: "LMS TV"),
            engine = e,
            log = log,
        ).also { client = it }
        Thread({ cl.run() }, "slimproto").apply { isDaemon = true }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        Log.d("lmstv", "player service stopping")
        netClock?.stop()
        netClock = null
        client?.close()
        engine?.close()
        engine = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
