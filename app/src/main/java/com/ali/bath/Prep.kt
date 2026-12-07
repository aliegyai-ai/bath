package com.ali.bath

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** A film the server is shrinking slowly («جهّزلي»), or has finished. */
data class PrepJob(
    val id: String, val title: String, val profile: String, val state: String,
    val pct: Int, val eta: Int, val size: Long, val error: String,
)

/** «جهّزلي»: the server shrinks a film once, slowly, as small as it gets (HEVC + Opus). */
object PrepApi {
    private fun get(path: String, timeout: Int = 15_000): JSONObject {
        val c = URL(ServerApi.txBase + path).openConnection() as HttpURLConnection
        c.connectTimeout = 6_000; c.readTimeout = timeout
        c.setRequestProperty("Authorization", ServerApi.authHeader)
        try {
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.use { String(it.readBytes()) } ?: ""
            val o = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
            if (code == 404 && path.startsWith("/prep")) throw IOException("«جهّزلي» مش متركّب على السيرفر — حدّث bath-tx")
            if (code !in 200..299) throw IOException(o.optString("error").ifBlank { "السيرفر رد بـ $code" })
            return o
        } finally { c.disconnect() }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun fileUrl(id: String) = "${ServerApi.txBase}/prep/file/$id"
    fun isPrepared(url: String) = url.contains("/prep/file/")

    /** For a torrent on the server. */
    suspend fun addTorrent(hash: String, index: Int, title: String, profile: String, audio: Int) = withContext(Dispatchers.IO) {
        get("/prep/add?h=${enc(hash)}&i=$index&t=${enc(title)}&p=$profile&a=$audio")
    }

    /** For a web or Telegram video. */
    suspend fun addWeb(url: String, headers: Map<String, String>, title: String, profile: String, audio: Int) = withContext(Dispatchers.IO) {
        get("/prep/add?u=${enc(url)}&hd=${ServerApi.headersParam(headers)}&t=${enc(title)}&p=$profile&a=$audio")
    }

    suspend fun list(): List<PrepJob> = withContext(Dispatchers.IO) {
        val a = get("/prep/list").optJSONArray("jobs")
        (0 until (a?.length() ?: 0)).map { i ->
            val x = a!!.getJSONObject(i)
            PrepJob(x.optString("id"), x.optString("title"), x.optString("p"), x.optString("state"),
                x.optInt("pct"), x.optInt("eta"), x.optLong("size"), x.optString("error"))
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) { get("/prep/del?id=$id") }
}

private fun mins(s: Int) = when {
    s <= 0 -> ""
    s < 3600 -> "${(s + 59) / 60} دقيقة"
    else -> "%d:%02d ساعة".format(s / 3600, s / 60 % 60)
}

/** «📦 جهّزلي» at the top of the Downloads tab. */
@Composable
fun PrepSection(onPlay: (url: String, title: String) -> Unit) {
    val context = LocalContextCompat()
    if (!Settings.serverOn(context)) return
    val scope = rememberCoroutineScope()
    var jobs by remember { mutableStateOf<List<PrepJob>?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            runCatching { PrepApi.list() }.onSuccess { jobs = it; err = null }.onFailure { err = it.message }
            delay(if (jobs?.any { it.state == "working" || it.state == "queued" } == true) 8_000 else 30_000)
        }
    }
    val list = jobs ?: return
    if (list.isEmpty() && err == null) return
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle("📦 جهّزلي — على السيرفر")
        err?.let { Text(it, color = Muted, fontSize = 12.sp) }
        list.forEach { j ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).border(1.dp, if (j.state == "done") Accent else Line, RoundedCornerShape(14.dp))
                    .clickable(enabled = j.state == "done") { onPlay(PrepApi.fileUrl(j.id), j.title) }.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(j.title, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                    when (j.state) {
                        "done" -> Text("✓ جاهز • ${j.profile}p • ${formatSize(j.size)}", color = Accent, fontSize = 12.sp)
                        "working" -> {
                            LinearProgressIndicator(progress = { j.pct / 100f }, Modifier.fillMaxWidth(), color = Accent, trackColor = Line)
                            Text("بيتجهّز ${j.pct}%" + (if (j.eta > 0) " • فاضل حوالي ${mins(j.eta)}" else ""), color = Muted, fontSize = 12.sp)
                        }
                        "queued" -> Text("مستني دوره…", color = Muted, fontSize = 12.sp)
                        else -> Text("معرفش يجهّزه: ${j.error.take(80)}", color = Muted, fontSize = 12.sp, maxLines = 2)
                    }
                }
                if (j.state == "done") Icon(Icons.Rounded.PlayArrow, "شغّل", tint = Accent)
                IconButton(onClick = {
                    scope.launch { runCatching { PrepApi.delete(j.id) }; jobs = jobs?.filter { it.id != j.id } }
                }) { Icon(Icons.Rounded.Delete, "امسح", tint = Muted) }
            }
        }
    }
}

@Composable
private fun LocalContextCompat() = androidx.compose.ui.platform.LocalContext.current

/**
 * Every ~15 minutes in the background: films that finished «جهّزلي», and new videos in your
 * Telegram channels → a notification.
 */
class WatchWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        Settings.init(ctx); ServerApi.init(ctx)
        if (!Settings.serverOn(ctx)) return Result.success()
        val prefs = ctx.getSharedPreferences("watch", Context.MODE_PRIVATE)
        // «جهّزلي»
        runCatching { PrepApi.list() }.getOrNull()?.let { jobs ->
            val told = prefs.getStringSet("prep_told", emptySet())!!.toMutableSet()
            val fresh = jobs.filter { it.state == "done" && it.id !in told }
            fresh.forEach { j ->
                Watch.notify(ctx, j.id.hashCode(), "📦 ${j.title} جاهز", "اتجهّز ${j.profile}p • ${formatSize(j.size)} — دوس تتفرج", Watch.EXTRA_DOWNLOADS)
                told += j.id
            }
            if (fresh.isNotEmpty()) prefs.edit().putStringSet("prep_told", told.filter { id -> jobs.any { it.id == id } }.toSet()).apply()
        }
        // Telegram
        if (Settings.tgNotify(ctx)) runCatching {
            val since = prefs.getLong("tg_since", 0L)
            val (hits, now) = TgApi.newVideos(since)
            if (since > 0 && hits.isNotEmpty()) {
                val text = hits.take(5).joinToString("\n") { "• ${it.title} — ${it.chat}" }
                Watch.notify(ctx, 7001, if (hits.size == 1) "🆕 ${hits[0].title}" else "🆕 ${hits.size} فيديو جديد في قنواتك", text, Watch.EXTRA_TG_NEW)
            }
            prefs.edit().putLong("tg_since", now).apply()
        }
        return Result.success()
    }
}

object Watch {
    const val CHANNEL = "bath_watch"
    const val EXTRA_DOWNLOADS = "open_downloads_prep"
    const val EXTRA_TG_NEW = "open_tg_new"

    /** Set from a notification tap: open «قنواتي في تليجرام» on «جديد». */
    var openTgNew by mutableStateOf(false)

    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<WatchWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("bath_watch", ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun notify(ctx: Context, id: Int, title: String, text: String, extra: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "جاهز وجديد", NotificationManager.IMPORTANCE_DEFAULT))
        val open = Intent(ctx, MainActivity::class.java).putExtra(extra, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(ctx, id, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title).setContentText(text.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi).setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(id, n) }
    }
}
