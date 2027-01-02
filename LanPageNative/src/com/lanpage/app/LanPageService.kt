package com.lanpage.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Foreground service that keeps the process (and the Kotlin HTTP server)
 * reachable while the user switches to other apps or turns the screen off.
 */
class LanPageService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        I18n.ensureAndroid(this)
        val manager = getSystemService(NotificationManager::class.java)
        if (manager != null) {
            // 每次都写入本地化后的名称/描述，老版本已创建的中文通知渠道也会被更新。
            val channel = NotificationChannel(
                CHANNEL_ID,
                I18n.tr("局域网共享"),
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = I18n.tr("在后台保持局域网网页服务运行")
            channel.setShowBadge(false)
            channel.enableVibration(false)
            channel.setSound(null, null)
            manager.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            ServerController.stop()
            releaseWakeLock()
            stopSharingForeground()
            stopSelf()
            return START_NOT_STICKY
        }
        acquireWakeLock()
        I18n.ensureAndroid(this)
        val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotEmpty() } ?: I18n.tr("轻页正在共享局域网网页")
        val content = intent?.getStringExtra(EXTRA_CONTENT)?.takeIf { it.isNotEmpty() } ?: I18n.tr("点按打开应用")
        try {
            startForeground(NOTIFICATION_ID, buildNotification(title, content))
        } catch (_: Throwable) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(title: String, content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, StopReceiver::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getBroadcast(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = Notification.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel, I18n.tr("停止共享"), stopPending
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lanpage)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(Notification.BigTextStyle().bigText(content))
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(stopAction)
            .build()
    }

    /** Keeps the CPU responsive to LAN requests while the screen is off. */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(PowerManager::class.java)
            val lock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LanPage:http-server")
            lock?.setReferenceCounted(false)
            lock?.acquire()
            wakeLock = lock
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun stopSharingForeground() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        stopSharingForeground()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app out of recents means "stop sharing".
        ServerController.stop()
        releaseWakeLock()
        stopSharingForeground()
        stopSelf()
        super.onTaskRemoved(rootIntent)
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.lanpage.app.action.START"
        const val ACTION_STOP = "com.lanpage.app.action.STOP"
        const val EXTRA_TITLE = "title"
        const val EXTRA_CONTENT = "content"
        private const val CHANNEL_ID = "lanpage_server"
        private const val NOTIFICATION_ID = 4201
    }
}