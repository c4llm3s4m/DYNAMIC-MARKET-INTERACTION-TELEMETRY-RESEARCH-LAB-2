package com.siam.dmiatrl2.core.harvester

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.siam.dmiatrl2.Dmiatrl2App
import com.siam.dmiatrl2.MainActivity
import com.siam.dmiatrl2.R

/**
 * Opt-in `dataSync` Foreground Service mirroring PerpRadarScanner's design so DMIATRL2
 * keeps scanning and collecting POST trajectory bars when the user taps **Start**.
 *
 * - Never auto-starts silently; runs only while the user's background scan is active.
 * - Provides a direct **Pause** action button on the ongoing low-priority notification.
 * - Handles Android 15+ `dataSync` 6-hour `onTimeout(...)` gracefully by pausing, persisting
 *   state, stopping foreground, and posting a single pause alert notification.
 */
class ScannerForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val runtime = Dmiatrl2App.from(this).scannerRuntime

        if (intent == null || intent.action == ACTION_STOP) {
            if (intent?.action == ACTION_STOP) {
                runtime.pauseScan(fromUser = true)
            }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            runtime.onServiceStopped()
            stopSelf()
            return START_NOT_STICKY
        }

        val st = runtime.state.value
        if (!LocalScannerServicePolicy.shouldRunForegroundService(st.scheduler.isRunning, st.bgScan.pausedBySystemTimeout)) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            runtime.onServiceStopped()
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannels(this)
        val notification = buildOngoingNotification(
            context = this,
            text = runtime.currentNotificationText()
        )
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }

        val started = try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
            true
        } catch (t: Throwable) {
            if (isForegroundStartRestriction(t)) false else throw t
        }

        if (!started) {
            runtime.onServiceStartBlocked("Background service blocked by Android; scan continues while app stays open.")
            stopSelf()
            return START_NOT_STICKY
        }

        cancelTimeoutNotification(this)
        runtime.onServiceStarted()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        stopDueToSystemTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopDueToSystemTimeout()
    }

    private fun stopDueToSystemTimeout() {
        val runtime = Dmiatrl2App.from(this).scannerRuntime
        runtime.onServiceTimeout()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        postTimeoutNotification(this)
    }

    override fun onDestroy() {
        Dmiatrl2App.from(this).scannerRuntime.onServiceStopped()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "dmiatrl2_bg_scan"
        const val TIMEOUT_CHANNEL_ID = "dmiatrl2_bg_pause"
        const val NOTIFICATION_ID = 2041
        const val TIMEOUT_NOTIFICATION_ID = 2042
        const val ACTION_START = "com.siam.dmiatrl2.action.START_SCAN_SERVICE"
        const val ACTION_STOP = "com.siam.dmiatrl2.action.STOP_SCAN_SERVICE"

        fun start(context: Context): Boolean {
            val intent = Intent(context, ScannerForegroundService::class.java).apply {
                action = ACTION_START
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (t: Throwable) {
                if (isForegroundStartRestriction(t)) false else throw t
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, ScannerForegroundService::class.java))
            }
        }

        fun updateNotification(context: Context, text: String) {
            if (!hasNotificationPermission(context)) return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            ensureChannels(context)
            runCatching {
                manager.notify(NOTIFICATION_ID, buildOngoingNotification(context, text))
            }
        }

        fun cancelTimeoutNotification(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            runCatching { manager.cancel(TIMEOUT_NOTIFICATION_ID) }
        }

        fun hasNotificationPermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED

        private fun isForegroundStartRestriction(t: Throwable): Boolean =
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t is ForegroundServiceStartNotAllowedException) ||
                t is SecurityException ||
                t is IllegalStateException

        private fun ensureChannels(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "DMIATRL2 Background Scan",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Keeps Binance futures rule scans & trajectory collection active"
                    setShowBadge(false)
                }
                manager.createNotificationChannel(ch)
            }
            if (manager.getNotificationChannel(TIMEOUT_CHANNEL_ID) == null) {
                val pauseCh = NotificationChannel(
                    TIMEOUT_CHANNEL_ID,
                    "DMIATRL2 Background Pause Alerts",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Alerts when Android dataSync 6-hour limit pauses background scanning"
                    setShowBadge(true)
                }
                manager.createNotificationChannel(pauseCh)
            }
        }

        private fun buildOngoingNotification(context: Context, text: String): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPi = PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val pauseIntent = Intent(context, ScannerForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            val pausePi = PendingIntent.getService(
                context,
                1,
                pauseIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("DMIATRL2 Background Scanner")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(openPi)
                .addAction(0, "Pause", pausePi)
                .build()
        }

        private fun postTimeoutNotification(context: Context) {
            if (!hasNotificationPermission(context)) return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            ensureChannels(context)
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPi = PendingIntent.getActivity(
                context,
                2,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(context, TIMEOUT_CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("DMIATRL2 Scan Paused (6h limit)")
                .setContentText("Android paused dataSync background scanning. Open Rule Studio to resume.")
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(openPi)
                .build()
            runCatching { manager.notify(TIMEOUT_NOTIFICATION_ID, n) }
        }
    }
}
