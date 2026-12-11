package lmstv.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import lmstv.slim.PlayerConfig
import lmstv.slim.SlimClient
import lmstv.slim.parseMac

class PlayerService : Service() {
    private var client: SlimClient? = null
    private var backend: ExoBackend? = null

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

        val be = ExoBackend(this).also { backend = it }
        val cl = SlimClient(
            server = server,
            config = PlayerConfig(parseMac(mac), name = Prefs.playerName(this) ?: Build.MODEL ?: "LMS TV"),
            backend = be,
            log = { Log.d("lmstv", it) },
        ).also { client = it }
        Thread({ cl.run() }, "slimproto").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        client?.close()
        backend?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
