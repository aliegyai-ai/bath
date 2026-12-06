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
        TorrentEngine.init(applicationContext)
        Downloads.init(applicationContext)
        DataMeter.init(applicationContext)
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
            val lines = mutableListOf<String>()
            var sum = 0
            var count = 0
            for (job in TorrentEngine.background.value) {
                if (job.stream.isComplete()) {
                    val saved = TorrentEngine.moveToLibrary(job.stream)
                    done(nm, if (saved != null) "اتحفظ في مكتبتي" else "معرفتش أحفظ الفيديو", job.title, library = true)
                    continue
                }
                val p = ((job.stream.status()?.progress() ?: 0f) * 100).toInt()
                sum += p; count++
                lines += "$p٪ • ${job.title}"
            }
            Downloads.tick().forEach { name -> done(nm, "خلص التحميل — في فولدر Download/بث", name, library = false) }
            for (t in Downloads.tasks.value) {
                if (t.done || t.paused) continue
                val (d, tot) = Downloads.progress(t)
                val p = (d * 100 / tot.coerceAtLeast(1)).toInt()
                sum += p; count++
                lines += "$p٪ • ${t.name}"
            }
            if (count == 0) break
            nm.notify(NOTIF_ID, notification(lines.joinToString("\n"), sum / count))
            delay(2000)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun done(nm: NotificationManager, title: String, text: String, library: Boolean) {
        nm.notify(
            text.hashCode(),
            NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openApp(library))
                .setAutoCancel(true)
                .build(),
        )
    }

    private fun openApp(library: Boolean = false): PendingIntent = PendingIntent.getActivity(
        this, if (library) 1 else 2,
        Intent(this, MainActivity::class.java).putExtra(if (library) EXTRA_OPEN_LIBRARY else EXTRA_OPEN_DOWNLOADS, true),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notification(text: String, progress: Int): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("بث — بيحمّل")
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
        const val EXTRA_OPEN_DOWNLOADS = "open_downloads"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
        }
    }
}
