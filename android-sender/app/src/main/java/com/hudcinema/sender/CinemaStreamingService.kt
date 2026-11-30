package com.hudcinema.sender

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * ForegroundService keeping local HTTP Range streaming, MediaProjection screen mirroring
 * (+ AudioPlaybackCapture internal audio), and WebRTC alive in background / lockscreen.
 */
class CinemaStreamingService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var screenCaptureManager: ScreenCaptureManager? = null
    private var mediaProjectionActive = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        acquireLocks()
        StreamingEngine.ensureInitialized(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_SCREEN_CAPTURE -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val dataIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                // Android 14+ requires startForeground with MEDIA_PROJECTION BEFORE getMediaProjection()
                mediaProjectionActive = true
                promoteForeground(includeMediaProjection = true)

                if (resultCode == Activity.RESULT_OK && dataIntent != null) {
                    startScreenProjection(resultCode, dataIntent)
                } else {
                    mediaProjectionActive = false
                    promoteForeground(includeMediaProjection = false)
                }
                return START_STICKY
            }
            ACTION_STOP_SCREEN_CAPTURE -> {
                stopScreenProjection()
                promoteForeground(includeMediaProjection = false)
                return START_STICKY
            }
            ACTION_TOGGLE_PLAY -> StreamingEngine.togglePlay()
            ACTION_SEEK_BACK -> StreamingEngine.seekDelta(-15)
            ACTION_SEEK_FWD -> StreamingEngine.seekDelta(15)
            ACTION_STOP -> {
                stopScreenProjection()
                StreamingEngine.shutdown()
                stopSelf()
                return START_NOT_STICKY
            }
        }

        promoteForeground(includeMediaProjection = mediaProjectionActive)
        return START_STICKY
    }

    private fun promoteForeground(includeMediaProjection: Boolean) {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (includeMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
            ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun startScreenProjection(resultCode: Int, dataIntent: Intent) {
        try {
            screenCaptureManager?.stop()
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpm.getMediaProjection(resultCode, dataIntent)
            if (projection == null) {
                mediaProjectionActive = false
                StreamingEngine.onScreenMirrorError("Impossibile avviare la cattura schermo.")
                return
            }

            val manager = ScreenCaptureManager(
                context = applicationContext,
                onFrameEncoded = { jpeg -> StreamingEngine.broadcastScreenFrame(jpeg) },
                onAudioChunk = { pcm -> StreamingEngine.broadcastAudioChunk(pcm) },
                onStopped = {
                    mediaProjectionActive = false
                    StreamingEngine.onScreenMirrorStopped()
                    promoteForeground(includeMediaProjection = false)
                }
            )
            screenCaptureManager = manager
            manager.start(projection)
            StreamingEngine.onScreenMirrorStarted()
            promoteForeground(includeMediaProjection = true)
        } catch (e: Exception) {
            mediaProjectionActive = false
            StreamingEngine.onScreenMirrorError("Errore mirroring: ${e.message}")
            promoteForeground(includeMediaProjection = false)
        }
    }

    private fun stopScreenProjection() {
        mediaProjectionActive = false
        screenCaptureManager?.stop()
        screenCaptureManager = null
        StreamingEngine.onScreenMirrorStopped()
    }

    override fun onDestroy() {
        isRunning = false
        stopScreenProjection()
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HudCinema::StreamingWakeLock").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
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

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_cinema)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        if (st.screenMirroring) {
            val connTag = if (st.glassesConnected) "Occhiali connessi • " else "PIN ${st.pin} • "
            builder
                .setContentTitle("Trasmissione Schermo → Ray-Ban Display")
                .setContentText(connTag + "Apri YouTube o qualsiasi app sul telefono")
                .addAction(0, "Ferma Schermo", servicePendingIntent(ACTION_STOP_SCREEN_CAPTURE, 5))
                .addAction(0, "Stop", servicePendingIntent(ACTION_STOP, 4))
        } else {
            val title = if (st.title.isNotBlank()) st.title else "HUD Cinema • PIN ${st.pin}"
            val timeText = if (st.durationSec > 0) {
                "${StreamingEngine.formatTime(st.currentTimeSec)} / ${StreamingEngine.formatTime(st.durationSec)}"
            } else {
                st.statusText
            }
            val connTag = if (st.glassesConnected) "Occhiali connessi • " else "PIN ${st.pin} • "
            val playLabel = if (st.paused) "Play" else "Pausa"

            builder
                .setContentTitle(title)
                .setContentText(connTag + timeText)
                .addAction(0, "-15s", servicePendingIntent(ACTION_SEEK_BACK, 1))
                .addAction(0, playLabel, servicePendingIntent(ACTION_TOGGLE_PLAY, 2))
                .addAction(0, "+15s", servicePendingIntent(ACTION_SEEK_FWD, 3))
                .addAction(0, "Stop", servicePendingIntent(ACTION_STOP, 4))
        }

        return builder.build()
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
        private const val ACTION_START_SCREEN_CAPTURE = "com.hudcinema.sender.START_SCREEN_CAPTURE"
        private const val ACTION_STOP_SCREEN_CAPTURE = "com.hudcinema.sender.STOP_SCREEN_CAPTURE"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"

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

        fun startScreenCapture(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, CinemaStreamingService::class.java).apply {
                action = ACTION_START_SCREEN_CAPTURE
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopScreenCapture(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, CinemaStreamingService::class.java).apply {
                action = ACTION_STOP_SCREEN_CAPTURE
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {}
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
