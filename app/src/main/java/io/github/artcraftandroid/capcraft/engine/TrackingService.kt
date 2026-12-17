package io.github.artcraftandroid.capcraft.engine

import android.Manifest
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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the process awake and running cleanly during motion-tracking analysis across frames,
 * holding a partial [PowerManager.WakeLock] and posting progress/pause updates to a low-priority notification.
 */
class TrackingService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        acquireWakeLock()
        val notification = buildRunning(this, lastPercent.coerceAtLeast(0), lastPaused)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(ID, notification)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Flarecut:TrackingLock")
            wl.setReferenceCounted(false)
            wl.acquire(20 * 60_000L)
            wakeLock = wl
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    companion object {
        private const val ID = 43
        private const val DONE_ID = 44
        private const val CHANNEL = "tracking"

        @Volatile private var shown = -1
        @Volatile private var lastPercent = 0
        @Volatile private var lastPaused = false

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Motion tracking", NotificationManager.IMPORTANCE_LOW),
                )
            }
        }

        private fun opening(context: Context): PendingIntent? {
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
            launch.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            return PendingIntent.getActivity(context, 1, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        private fun buildRunning(context: Context, percent: Int, paused: Boolean) =
            NotificationCompat.Builder(context, CHANNEL.also { ensureChannel(context) })
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle(if (paused) "Motion tracking paused" else "Tracking object")
                .setContentText("$percent%")
                .setProgress(100, percent.coerceIn(0, 100), false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(opening(context))
                .build()

        fun start(context: Context) {
            shown = -1
            lastPercent = 0
            lastPaused = false
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, TrackingService::class.java))
            }
        }

        fun progress(context: Context, fraction: Float, paused: Boolean = false) {
            val percent = if (fraction >= 0f) (fraction * 100f).toInt().coerceIn(0, 100) else lastPercent
            if (!paused && paused == lastPaused && percent < shown + 3 && percent < 100) return
            shown = percent
            lastPercent = percent
            lastPaused = paused
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            ) {
                runCatching {
                    NotificationManagerCompat.from(context).notify(ID, buildRunning(context, percent, paused))
                }
            }
        }

        fun finish(context: Context, message: String? = null) {
            runCatching { context.stopService(Intent(context, TrackingService::class.java)) }
            if (message.isNullOrBlank()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            runCatching {
                ensureChannel(context)
                val done = NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                    .setContentTitle(message)
                    .setAutoCancel(true)
                    .setContentIntent(opening(context))
                    .build()
                NotificationManagerCompat.from(context).notify(DONE_ID, done)
            }
        }
    }
}
