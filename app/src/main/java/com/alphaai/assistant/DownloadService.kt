package com.alphaai.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Foreground service that downloads models and the voice pack in the
 * background with a progress notification. Leaving the app does NOT stop
 * the download; partial files resume later. One download at a time,
 * extra requests are queued.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var modelManager: ModelManager
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        modelManager = ModelManager(this, Prefs(this))
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                DownloadBus.requestCancel()
                DownloadBus.clearQueue()
                return START_STICKY
            }
            ACTION_DOWNLOAD -> {
                // Go foreground FIRST, before any check: the system kills the
                // app if a started foreground service does not call
                // startForeground within a few seconds (this was a real crash
                // when the Wi-Fi-only gate returned early).
                runCatching { startForegroundWithProgress("models", 0, 0) }
                val target = intent.getStringExtra(EXTRA_TARGET) ?: return START_NOT_STICKY
                if (DownloadBus.isBusy()) {
                    DownloadBus.enqueue(target)
                    updateNotification("Queued: ${modelManager.targetLabel(target)}", 0, 0, false)
                    return START_STICKY
                }
                try {
                    startTarget(target)
                } catch (t: Throwable) {
                    CrashLogger.breadcrumb(this, "download start failed for $target: ${t.message}")
                    DownloadBus.publish(
                        DownloadBus.State(
                            target, modelManager.targetLabel(target), 0,
                            modelManager.targetTotalBytes(target), DownloadBus.Status.ERROR,
                            t.message ?: "download could not start"
                        )
                    )
                    runCatching { notifyFinished("Download failed to start: ${t.message ?: ""}") }
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    /** One automatic retry per target - transient network drops are common. */
    private val retriedTargets = mutableSetOf<String>()

    /** Set in catch, consumed in finally (finally owns queue handoff). */
    private var retryPlannedFor: String? = null

    private var lastSpeedText: String = ""
    private var lastEtaText: String = ""
    private var lastDone: Long = 0
    private var lastTime: Long = 0
    private var startedAt: Long = 0
    private var startDone: Long = 0

    private fun isUnmeteredConnection(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun startTarget(targetId: String) {
        val prefs = Prefs(this)
        if (prefs.wifiOnlyDownloads && !isUnmeteredConnection()) {
            DownloadBus.publish(
                DownloadBus.State(
                    targetId, modelManager.targetLabel(targetId), 0,
                    modelManager.targetTotalBytes(targetId), DownloadBus.Status.ERROR,
                    "Wi-Fi only mode is on - connect to Wi-Fi and retry"
                )
            )
            notifyFinished("Waiting for Wi-Fi: ${modelManager.targetLabel(targetId)}")
            stopSelf()
            return
        }
        // Storage precheck: fail cleanly instead of crashing mid-download
        val totalNeeded = modelManager.targetTotalBytes(targetId)
        val free = modelManager.freeBytes()
        if (free > 0 && free < totalNeeded) {
            DownloadBus.publish(
                DownloadBus.State(
                    targetId, modelManager.targetLabel(targetId), 0, totalNeeded,
                    DownloadBus.Status.ERROR,
                    "Not enough storage: ${ModelCatalog.formatSize(free)} free, " +
                        "${ModelCatalog.formatSize(totalNeeded)} needed"
                )
            )
            runCatching { notifyFinished("Not enough storage for ${modelManager.targetLabel(targetId)}") }
            stopSelf()
            return
        }
        DownloadBus.markRunning(targetId)
        val label = modelManager.targetLabel(targetId)
        val total = modelManager.targetTotalBytes(targetId)
        lastDone = 0
        lastTime = System.currentTimeMillis()
        lastSpeedText = ""
        lastEtaText = ""
        startedAt = System.currentTimeMillis()
        startDone = 0
        CrashLogger.breadcrumb(this, "downloading $targetId ($label)")
        startForegroundWithProgress(label, 0, total)

        scope.launch {
            try {
                modelManager.download(targetId) { done, totalBytes ->
                    val now = System.currentTimeMillis()
                    val dt = (now - lastTime) / 1000.0
                    if (dt >= 2.0 && done > lastDone) {
                        val speed = (done - lastDone) / dt / (1024.0 * 1024.0)
                        lastSpeedText = " %.1f MB/s".format(speed)
                        lastDone = done
                        lastTime = now
                    }
                    // ETA from the overall average speed of this run
                    val elapsed = (now - startedAt) / 1000.0
                    if (elapsed >= 5.0 && done > startDone && totalBytes > done) {
                        val avg = (done - startDone) / elapsed
                        val remaining = (totalBytes - done) / maxOf(avg, 1.0)
                        lastEtaText = " · ETA ${formatEta(remaining.toLong())}"
                    }
                    DownloadBus.publish(
                        DownloadBus.State(
                            targetId, label, done, totalBytes, DownloadBus.Status.RUNNING,
                            speedText = lastSpeedText.trim(), etaText = lastEtaText.trim()
                        )
                    )
                    updateNotification(label, done, totalBytes, true)
                }
                DownloadBus.publish(
                    DownloadBus.State(targetId, label, total, total, DownloadBus.Status.DONE)
                )
                notifyFinished("Downloaded: $label")
            } catch (e: Throwable) {
                // Catch everything (incl. OutOfMemoryError): a download must
                // never take the whole app down.
                val cancelled = DownloadBus.isCancelRequested()
                // Auto-retry once on network-style failures (not on cancel,
                // storage or GGUF errors - those need user action anyway).
                val networkish = !cancelled && e !is ModelDownloadException &&
                    targetId !in retriedTargets
                if (networkish) {
                    retriedTargets.add(targetId)
                    retryPlannedFor = targetId
                    DownloadBus.publish(
                        DownloadBus.State(
                            targetId, label, 0, total, DownloadBus.Status.RUNNING,
                            speedText = "retrying…"
                        )
                    )
                    updateNotification("Retrying: $label", 0, total, true)
                }
                if (!networkish) {
                    DownloadBus.publish(
                        DownloadBus.State(
                            targetId, label, 0, total,
                            if (cancelled) DownloadBus.Status.CANCELLED else DownloadBus.Status.ERROR,
                            e.message
                        )
                    )
                    notifyFinished(
                        if (cancelled) "Download cancelled: $label"
                        else "Download failed: $label - ${e.message ?: "check connection"}"
                    )
                }
            } finally {
                CrashLogger.clearBreadcrumb(this@DownloadService)
                DownloadBus.markRunning(null)
                val retry = retryPlannedFor
                retryPlannedFor = null
                when {
                    retry != null && !DownloadBus.isCancelRequested() -> {
                        // Give the network a breath, then retry the same target
                        kotlinx.coroutines.delay(5_000)
                        if (!DownloadBus.isCancelRequested()) startTarget(retry)
                    }
                    else -> {
                        val next = DownloadBus.nextTarget()
                        if (next != null && !DownloadBus.isCancelRequested()) {
                            startTarget(next)
                        } else {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                }
            }
        }
    }

    private fun startForegroundWithProgress(label: String, done: Long, total: Long) {
        val notification = buildNotification(label, done, total, ongoing = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification(label: String, done: Long, total: Long, ongoing: Boolean) {
        // A notification problem must never kill the download.
        runCatching {
            notificationManager.notify(NOTIF_ID, buildNotification(label, done, total, ongoing))
        }
    }

    private fun notifyFinished(text: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("Alpha AI")
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        runCatching { notificationManager.notify(NOTIF_ID + 1, notification) }
    }

    private fun buildNotification(label: String, done: Long, total: Long, ongoing: Boolean): Notification {
        val cancelIntent = PendingIntent.getService(
            this, 1,
            Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 2,
            Intent(this, ModelsActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val percent = if (total > 0) (done * 100 / total).toInt() else 0
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("Downloading $label")
            .setContentText(
                "${ModelCatalog.formatSize(done)} / ${ModelCatalog.formatSize(total)} ($percent%)$lastSpeedText$lastEtaText"
            )
            .setProgress(1000, (done * 1000 / maxOf(total, 1)).toInt(), total == 0L)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Cancel", cancelIntent)
            .build()
    }

    private fun formatEta(seconds: Long): String = when {
        seconds < 60 -> "${seconds}s"
        seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
        else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, "Model downloads", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Progress of on-device model downloads" }
        notificationManager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        DownloadBus.markRunning(null)
        super.onDestroy()
    }

    companion object {
        const val ACTION_DOWNLOAD = "com.alphaai.assistant.action.DOWNLOAD"
        const val ACTION_CANCEL = "com.alphaai.assistant.action.CANCEL_DOWNLOAD"
        const val EXTRA_TARGET = "extra_target"
        private const val CHANNEL_ID = "downloads"
        private const val NOTIF_ID = 4101

        /** Starts (or queues) a background download for [targetId]. */
        fun start(context: Context, targetId: String) {
            val intent = Intent(context, DownloadService::class.java)
                .setAction(ACTION_DOWNLOAD)
                .putExtra(EXTRA_TARGET, targetId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancel(context: Context) {
            // Background start restrictions must never crash the caller.
            runCatching {
                context.startService(
                    Intent(context, DownloadService::class.java).setAction(ACTION_CANCEL)
                )
            }.onFailure {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(
                            Intent(context, DownloadService::class.java).setAction(ACTION_CANCEL)
                        )
                    }
                }
            }
        }
    }
}
