package lmstv.phone

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import lmstv.shared.AudioTrackSink
import lmstv.slim.NetClock
import lmstv.slim.PcmEngine
import lmstv.slim.PlayerConfig
import lmstv.slim.SlimClient
import lmstv.slim.parseMac

/**
 * The player: a foreground service running the SlimProto client and the engine, so it keeps
 * playing with the screen off. Holds a CPU wake lock and Wi-Fi locks while it runs (the phone
 * must answer LMS promptly and keep streaming), and pushes our sync settings to LMS on every
 * connect.
 */
class PlayerService : Service() {
    companion object {
        const val TAG = "lmsphone"
        private const val ACTION_STOP = "lmstv.phone.STOP"
        /** Extra: once connected, tell LMS to play if it isn't already (used by the tile). */
        const val EXTRA_PLAY = "play"
        private const val CHANNEL = "player"
        private const val NOTE_ID = 1

        /** The running engine and client, for the screen (same process). */
        @Volatile var engine: PcmEngine? = null; private set
        @Volatile var client: SlimClient? = null; private set
        /** Measures the system clock against network time, so all lmstv players run at one speed. */
        @Volatile var netClock: NetClock? = null; private set
        private val _running = MutableStateFlow(false)
        val running: StateFlow<Boolean> = _running

        fun start(c: Context) {
            PhonePrefs.setPlayerOn(c, true)
            c.startForegroundService(Intent(c, PlayerService::class.java))
        }

        /** Turn the player on and, if [play], have LMS start playing once we're connected. */
        fun startAndPlay(c: Context, play: Boolean) {
            PhonePrefs.setPlayerOn(c, true)
            c.startForegroundService(Intent(c, PlayerService::class.java).putExtra(EXTRA_PLAY, play))
        }

        fun stop(c: Context) {
            PhonePrefs.setPlayerOn(c, false)
            c.stopService(Intent(c, PlayerService::class.java))
        }

        /** Restart with new settings (server, volume mode) if it's on. */
        fun restart(c: Context) {
            if (!_running.value) return
            val app = c.applicationContext
            app.stopService(Intent(app, PlayerService::class.java))
            // Let the old one shut down (socket, audio) before the new one starts.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (PhonePrefs.playerOn(app)) app.startForegroundService(Intent(app, PlayerService::class.java))
            }, 600)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wake: PowerManager.WakeLock? = null
    private val wifiLocks = ArrayList<WifiManager.WifiLock>()
    private var server = ""
    /** Set by the tile: send "play" to LMS as soon as we're connected. */
    @Volatile private var playWhenConnected = false

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Player", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
        )
        try {
            val n = notification("Starting…")
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(NOTE_ID, n)
        } catch (e: Exception) {
            // Android 12+ won't let a service go foreground from the background (e.g. when the
            // system restarts it): give up quietly; opening the app starts it again.
            Log.w(TAG, "couldn't start in the foreground: $e")
            stopSelf()
            return
        }
        server = PhonePrefs.server(this) ?: run { stopSelf(); return }
        holdLocks()

        val log: (String) -> Unit = { Log.d(TAG, it) }
        log("player service started (version ${packageManager.getPackageInfo(packageName, 0).versionName})")
        val e = PcmEngine(
            AudioTrackSink(tag = TAG),
            log = log,
            onOutputThread = { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) },
        )
        e.driftCorrection = PhonePrefs.clockLock(this)
        PhonePrefs.clockPpm(this)?.let { e.setLearnedClock(it) }
        e.onClockLearned = { ppm -> PhonePrefs.setClockPpm(this, ppm) }
        PhonePrefs.sysClockPpm(this)?.let { e.setSystemClock(it) }
        netClock = NetClock({ NetClock.defaultServers(server) }, log) { ppm, _, _ ->
            e.setSystemClock(ppm)
            PhonePrefs.setSysClockPpm(this, ppm)
        }.also { it.start() }
        e.playDelayMs = PhonePrefs.playDelay(this).toLong()
        engine = e

        val cl = SlimClient(
            server = server,
            config = PlayerConfig(
                parseMac(PhonePrefs.mac(this)),
                name = PhonePrefs.name(this),
                softwareVolume = PhonePrefs.lmsVolume(this),
            ),
            engine = e,
            log = log,
        )
        client = cl
        Thread({ cl.run() }, "slimproto").apply { isDaemon = true }.start()
        _running.value = true
        refreshTile()
        watchConnection()
    }

    /** Keep the notification current, and give LMS our name and sync settings on each connect. */
    private fun watchConnection() {
        scope.launch {
            var was: Boolean? = null
            while (isActive) {
                val now = client?.connected == true
                if (now != was) {
                    was = now
                    updateNotification(if (now) "Connected to $server" else "Connecting to $server…")
                    if (now) pushSettings()
                }
                if (now && playWhenConnected) {
                    playWhenConnected = false
                    playIfIdle()
                }
                delay(1000)
            }
        }
    }

    private suspend fun pushSettings() {
        val c = this
        val lms = Lms(server, PhonePrefs.httpPort(c), PhonePrefs.mac(c))
        runCatching { lms.setName(PhonePrefs.name(c)) }.onFailure { Log.w(TAG, "couldn't set the name: $it") }
        runCatching { lms.setPlayDelay(PhonePrefs.playDelay(c)) }.onFailure { Log.w(TAG, "couldn't set playDelay: $it") }
        runCatching { lms.setSyncTolerance(PhonePrefs.syncTolerance(c)) }
    }

    /** Resume or start the queue, unless LMS is already playing on us (play would restart it). */
    private suspend fun playIfIdle() {
        val lms = Lms(server, PhonePrefs.httpPort(this), PhonePrefs.mac(this))
        runCatching {
            if (lms.status().mode != "play") lms.play()
            Log.d(TAG, "tile: asked LMS to play")
        }.onFailure { Log.w(TAG, "tile: couldn't start playback: $it") }
    }

    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    private fun holdLocks() {
        val pm = getSystemService(PowerManager::class.java)
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lmsphone:player").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // High-performance mode keeps Wi-Fi out of power saving (older Androids); low-latency
        // mode does the same on newer ones while the screen is on.
        val modes = mutableListOf(WifiManager.WIFI_MODE_FULL_HIGH_PERF)
        if (Build.VERSION.SDK_INT >= 29) modes += WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        for (m in modes) runCatching {
            wifiLocks += wm.createWifiLock(m, "lmsphone:$m").apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, PlayerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(PhonePrefs.name(this))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop player", stop).build())
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTE_ID, notification(text)) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            PhonePrefs.setPlayerOn(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.getBooleanExtra(EXTRA_PLAY, false) == true) playWhenConnected = true
        return START_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "player service stopping")
        scope.cancel()
        netClock?.stop()
        netClock = null
        client?.close()
        engine?.close()
        client = null
        engine = null
        _running.value = false
        refreshTile()
        runCatching { wake?.release() }
        wifiLocks.forEach { runCatching { it.release() } }
        wifiLocks.clear()
        super.onDestroy()
    }

    private fun refreshTile() {
        runCatching {
            android.service.quicksettings.TileService.requestListeningState(
                this, android.content.ComponentName(this, PlayerTileService::class.java),
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
