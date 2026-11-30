package com.hudcinema.sender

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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * ForegroundService keeping local HTTP Range streaming + WebRTC alive when the phone
 * screen is turned off or the user switches apps, with lockscreen playback controls.
 */
class CinemaStreamingService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        acquireLocks()
        StreamingEngine.ensureInitialized(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PLAY -> StreamingEngine.togglePlay()
            ACTION_SEEK_BACK -> StreamingEngine.seekDelta(-15)
            ACTION_SEEK_FWD -> StreamingEngine.seekDelta(15)
            ACTION_STOP -> {
                StreamingEngine.shutdown()
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HudCinema::StreamingWakeLock").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L) // up to 6 hours safety cap
            }
        } catch (_: Exception) {}

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(lockMode, "HudCinema::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        wakeLock = null
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        wifiLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val st = StreamingEngine.state.value
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (st.title.isNotBlank()) st.title else "HUD Cinema • PIN ${st.pin}"
        val timeText = if (st.durationSec > 0) {
            "${StreamingEngine.formatTime(st.currentTimeSec)} / ${StreamingEngine.formatTime(st.durationSec)}"
        } else {
            st.statusText
        }
        val connTag = if (st.glassesConnected) "Occhiali connessi • " else "PIN ${st.pin} • "
        val playLabel = if (st.paused) "Play" else "Pausa"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_cinema)
            .setContentTitle(title)
            .setContentText(connTag + timeText)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, "-15s", servicePendingIntent(ACTION_SEEK_BACK, 1))
            .addAction(0, playLabel, servicePendingIntent(ACTION_TOGGLE_PLAY, 2))
            .addAction(0, "+15s", servicePendingIntent(ACTION_SEEK_FWD, 3))
            .addAction(0, "Stop", servicePendingIntent(ACTION_STOP, 4))
            .build()
    }

    private fun servicePendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, CinemaStreamingService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        private const val CHANNEL_ID = "hud_cinema_streaming"
        private const val NOTIF_ID = 4201
        private const val ACTION_TOGGLE_PLAY = "com.hudcinema.sender.TOGGLE_PLAY"
        private const val ACTION_SEEK_BACK = "com.hudcinema.sender.SEEK_BACK"
        private const val ACTION_SEEK_FWD = "com.hudcinema.sender.SEEK_FWD"
        private const val ACTION_STOP = "com.hudcinema.sender.STOP"
        private const val ACTION_REFRESH = "com.hudcinema.sender.REFRESH"

        @Volatile
        private var isRunning = false

        @Volatile
        private var lastNotifUpdateMs = 0L

        fun startOrUpdate(context: Context) {
            val intent = Intent(context, CinemaStreamingService::class.java).apply {
                action = ACTION_REFRESH
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun refreshNotificationIfRunning(context: Context) {
            if (!isRunning) return
            val now = System.currentTimeMillis()
            if (now - lastNotifUpdateMs < 900L) return
            lastNotifUpdateMs = now
            try {
                val intent = Intent(context, CinemaStreamingService::class.java).apply {
                    action = ACTION_REFRESH
                }
                context.startService(intent)
            } catch (_: Exception) {}
        }
    }
}
