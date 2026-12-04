package com.ali.bath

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
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the app alive while videos the user chose to keep finish downloading,
 * then moves each one into the library.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "تحميل الفيديوهات", NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(
            this, NOTIF_ID, notification("بيكمّل التحميل…", 0),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        scope.launch { loop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    private suspend fun loop() {
        val nm = getSystemService(NotificationManager::class.java)
        while (scope.isActive) {
            val jobs = TorrentEngine.background.value
            if (jobs.isEmpty()) break
            var lines = mutableListOf<String>()
            var totalProgress = 0
            for (job in jobs) {
                if (job.stream.isComplete()) {
                    val saved = TorrentEngine.moveToLibrary(job.stream)
                    nm.notify(
                        job.title.hashCode(),
                        NotificationCompat.Builder(this, CHANNEL)
                            .setSmallIcon(android.R.drawable.stat_sys_download_done)
                            .setContentTitle(if (saved != null) "اتحفظ في مكتبتي ✅" else "معرفتش أحفظ الفيديو")
                            .setContentText(job.title)
                            .setContentIntent(openApp())
                            .setAutoCancel(true)
                            .build(),
                    )
                    continue
                }
                val p = ((job.stream.status()?.progress() ?: 0f) * 100).toInt()
                totalProgress += p
                lines += "$p٪ • ${job.title}"
            }
            val remaining = TorrentEngine.background.value
            if (remaining.isEmpty()) break
            nm.notify(NOTIF_ID, notification(lines.joinToString("\n"), totalProgress / remaining.size))
            delay(2000)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).putExtra(EXTRA_OPEN_LIBRARY, true),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notification(text: String, progress: Int): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("بث — بيكمّل التحميل وهيحفظه")
            .setContentText(text.lineSequence().firstOrNull() ?: "")
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setProgress(100, progress, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .build()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val NOTIF_ID = 42
        const val EXTRA_OPEN_LIBRARY = "open_library"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
        }
    }
}
