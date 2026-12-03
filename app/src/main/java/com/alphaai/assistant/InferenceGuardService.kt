package com.alphaai.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Keeps the process in the foreground while the on-device model is generating.
 *
 * A 1.5B model can think for a minute on a phone. Without a foreground service
 * the system is free to kill or freeze the process under memory pressure -
 * which is exactly what "closed by the system during inference" means. The
 * service holds a partial wake lock for the duration of the job and drops both
 * in [stop]; it does no work itself.
 */
class InferenceGuardService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AlphaAI:inference")
                .apply {
                    setReferenceCounted(false)
                    runCatching { acquire(10 * 60 * 1000L) } // hard ceiling: 10 min
                }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "On-device thinking",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "Shown while the model is generating" }
            )
        }
        val open = PendingIntent.getActivity(
            this, 11, Intent(this, ChatActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, CHANNEL_ID)
        else
            @Suppress("DEPRECATION") Notification.Builder(this)
        return builder
            .setContentTitle("Alpha AI بيفكر…")
            .setContentText("بيفكر على الجهاز - سيبه شوية")
            .setSmallIcon(R.drawable.ic_mic)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    override fun onDestroy() {
        releaseLock()
        super.onDestroy()
    }

    private fun releaseLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "alpha_inference"
        private const val NOTIFICATION_ID = 4211

        fun start(context: Context) {
            runCatching {
                val intent = Intent(context, InferenceGuardService::class.java)
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
                else context.startService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, InferenceGuardService::class.java)) }
        }
    }
}
