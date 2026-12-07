package com.ali.bath

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A video in a Telegram channel (the server's backup account reads it, the phone only plays). */
data class TgHit(
    val c: String, val m: Int, val title: String, val chat: String, val user: String,
    val size: Long, val dur: Int, val h: Int, val views: Int, val dub: Boolean, val thumb: Boolean,
)

/** A link a channel posted (often to the file in another channel). */
data class TgLink(val link: String, val msg: Int, val text: String)
data class TgRecent(val hits: List<TgHit>, val links: List<TgLink>, val scanned: Int)

data class TgChannel(
    val c: String, val title: String, val user: String, val members: Int, val joined: Boolean, val dub: Boolean,
    /** A private one-film channel joined just to watch (cleaned up from «قنواتي»). */
    val auto: Boolean = false,
)

/** Telegram through the server (bath-tx → bath-tg). */
object TgApi {
    private fun get(path: String, timeout: Int = 15_000): JSONObject {
        val c = URL(ServerApi.txBase + "/tg" + path).openConnection() as HttpURLConnection
        c.connectTimeout = 6_000; c.readTimeout = timeout
        c.setRequestProperty("Authorization", ServerApi.authHeader)
        try {
            val code = c.responseCode
            val body = (if (code in 200..299) c.inputStream else c.errorStream)?.use { String(it.readBytes()) } ?: ""
            val o = runCatching { JSONObject(body) }.getOrDefault(JSONObject())
            if (code == 503) throw NotReady(o.optString("error"))
            if (code !in 200..299) throw IOException(o.optString("error").ifBlank { "السيرفر رد بـ $code" })
            return o
        } finally { c.disconnect() }
    }

    class NotReady(msg: String) : IOException(msg)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun hits(a: JSONArray?) = (0 until (a?.length() ?: 0)).map { i ->
        val x = a!!.getJSONObject(i)
        TgHit(x.optString("c"), x.optInt("m"), x.optString("title"), x.optString("chat"), x.optString("user"),
            x.optLong("size"), x.optInt("dur"), x.optInt("h"), x.optInt("views"), x.optBoolean("dub"), x.optBoolean("thumb"))
    }

    private fun channels(a: JSONArray?) = (0 until (a?.length() ?: 0)).map { i ->
        val x = a!!.getJSONObject(i)
        TgChannel(x.optString("c"), x.optString("title"), x.optString("user"), x.optInt("members"), x.optBoolean("joined", true), x.optBoolean("dub"), x.optBoolean("auto"))
    }

    fun fileUrl(h: TgHit) = "${ServerApi.txBase}/tg/file?c=${h.c}&m=${h.m}"
    fun thumbUrl(h: TgHit) = "${ServerApi.txBase}/tg/thumb?c=${h.c}&m=${h.m}"

    /** The account's name, or null when Telegram isn't set up on the server. */
    suspend fun status(): String? = withContext(Dispatchers.IO) {
        runCatching { get("/status", 10_000).optString("me").ifBlank { null } }.getOrNull()
    }

    /** null = Telegram isn't set up on the server. */
    suspend fun search(queries: List<String>, dub: Boolean): Pair<List<TgHit>, List<TgChannel>>? = withContext(Dispatchers.IO) {
        try {
            val o = get("/search?q=${enc(queries.joinToString("|"))}&dub=${if (dub) 1 else 0}", 40_000)
            hits(o.optJSONArray("hits")) to channels(o.optJSONArray("channels"))
        } catch (e: IOException) { null }
    }

    /** Videos posted in your channels since [since] (unix s), and the server's «now». */
    suspend fun newVideos(since: Long): Pair<List<TgHit>, Long> = withContext(Dispatchers.IO) {
        val o = get("/new?since=$since", 20_000)
        hits(o.optJSONArray("hits")) to o.optLong("now", System.currentTimeMillis() / 1000)
    }

    suspend fun recent(ch: TgChannel): TgRecent = withContext(Dispatchers.IO) {
        val o = get("/recent?c=${ch.c}&u=${enc(ch.user)}&limit=40", 60_000)
        val la = o.optJSONArray("links")
        TgRecent(hits(o.optJSONArray("hits")),
            (0 until (la?.length() ?: 0)).map { i -> la!!.getJSONObject(i).let { TgLink(it.optString("link"), it.optInt("msg"), it.optString("text")) } },
            o.optInt("scanned"))
    }

    /** A t.me link → the video in it (Left) or the channel (Right). */
    suspend fun fromLink(link: String): Any? = withContext(Dispatchers.IO) {
        val o = get("/link?link=${enc(link)}", 30_000)
        if (o.optBoolean("pending")) return@withContext "القناة دي خاصة ومحتاجة موافقة صاحبها — طلب الانضمام اتبعت، جرّب تاني بعد شوية"
        o.optJSONObject("hit")?.let { hits(JSONArray().put(it)).first() }
            ?: o.optJSONObject("channel")?.let { channels(JSONArray().put(it)).first() }
    }

    /** Leaves the private film channels joined just to watch. Returns how many. */
    suspend fun cleanup(): Int = withContext(Dispatchers.IO) { get("/cleanup", 120_000).optInt("left") }
    suspend fun chats(): List<TgChannel> = withContext(Dispatchers.IO) { channels(get("/chats", 30_000).optJSONArray("chats")) }
    suspend fun join(link: String): String = withContext(Dispatchers.IO) { get("/join?link=${enc(link)}", 30_000).optString("title") }
    suspend fun leave(c: String) = withContext(Dispatchers.IO) { get("/leave?c=$c") }
}

private fun dur(s: Int) = if (s <= 0) "" else if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)

@Composable
private fun TgThumb(h: TgHit) {
    val ctx = LocalContext.current
    Box(Modifier.size(96.dp, 56.dp).clip(RoundedCornerShape(10.dp)).background(Line), contentAlignment = Alignment.Center) {
        if (h.thumb) AsyncImage(
            model = ImageRequest.Builder(ctx).data(TgApi.thumbUrl(h))
                .httpHeaders(NetworkHeaders.Builder().set("Authorization", ServerApi.authHeader).build()).build(),
            contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
        ) else Icon(Icons.Rounded.Movie, null, tint = Muted)
        if (h.dur > 0) Text(dur(h.dur), fontSize = 10.sp, color = Ivory,
            modifier = Modifier.align(Alignment.BottomEnd).padding(3.dp).clip(RoundedCornerShape(4.dp)).background(Bg).padding(horizontal = 3.dp))
    }
}

@Composable
fun TgCard(h: TgHit, showChat: Boolean = true) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(14.dp))
            .clickable { Browser.playTelegram(h) }.padding(10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TgThumb(h)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(h.title, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
            Text(
                listOfNotNull(
                    if (showChat) h.chat.takeIf { it.isNotBlank() } else null,
                    formatSize(h.size),
                    if (h.h > 0) "${h.h}p" else null,
                    if (h.views > 0) "${h.views} مشاهدة" else null,
                ).joinToString(" • "),
                color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (h.dub) Text("🎙️ مدبلج", color = Accent, fontSize = 12.sp)
        }
        Icon(Icons.Rounded.PlayArrow, "شغّل", tint = Accent)
    }
}

/** «✈️ من تليجرام» in the search results. */
@Composable
fun TgResults(tab: BrowseTab) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionTitle("✈️ من تليجرام", Modifier.weight(1f))
            if (tab.tgState == "…") CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Accent)
            TextButton(onClick = { Browser.tgOpen = true }) { Text("قنواتي", color = Accent, fontSize = 13.sp) }
        }
        if (tab.tgChannels.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            tab.tgChannels.forEach { ch ->
                Box(
                    Modifier.clip(RoundedCornerShape(16.dp)).background(Card).border(1.dp, if (ch.dub) Accent else Line, RoundedCornerShape(16.dp))
                        .clickable { Browser.tgChannel = ch; Browser.tgOpen = true }.padding(horizontal = 12.dp, vertical = 6.dp),
                ) { Text(ch.title + (if (ch.members > 0) " • ${ch.members}" else ""), fontSize = 12.sp, color = Ivory, maxLines = 1) }
            }
        }
        if (tab.tgState == "ok" && tab.tg.isEmpty()) Text("مفيش فيديوهات بالاسم ده — افتح قناة من اللي فوق، أو ضيف قنوات من «قنواتي»", color = Muted, fontSize = 12.sp)
        tab.tg.take(if (tab.tgMore) 120 else 8).forEach { TgCard(it) }
        if (!tab.tgMore && tab.tg.size > 8) TextButton(onClick = { tab.tgMore = true }) { Text("اعرض الـ ${tab.tg.size} فيديو", color = Accent, fontSize = 13.sp) }
    }
}

/** Your Telegram channels: add by link, open to see the latest videos, leave. */
@Composable
fun TgDialog() {
    val scope = rememberCoroutineScope()
    var me by remember { mutableStateOf<String?>("…") }
    val chats = remember { mutableStateListOf<TgChannel>() }
    var link by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    val videos = remember { mutableStateListOf<TgHit>() }
    val links = remember { mutableStateListOf<TgLink>() }
    var scanned by remember { mutableIntStateOf(0) }
    var loadingVideos by remember { mutableStateOf(false) }
    val ch = Browser.tgChannel

    val fresh = remember { mutableStateListOf<TgHit>() }
    fun reload() = scope.launch {
        me = TgApi.status()
        if (me != null) runCatching { TgApi.newVideos(System.currentTimeMillis() / 1000 - 3 * 86_400).first }
            .onSuccess { fresh.clear(); fresh.addAll(it) }
        if (me != null) runCatching { TgApi.chats() }.onSuccess { chats.clear(); chats.addAll(it) }
    }
    LaunchedEffect(Unit) { reload() }
    LaunchedEffect(ch?.c) {
        videos.clear(); links.clear(); scanned = 0
        if (ch == null) return@LaunchedEffect
        loadingVideos = true
        runCatching { TgApi.recent(ch) }.onSuccess { videos.addAll(it.hits); links.addAll(it.links); scanned = it.scanned }.onFailure { note = it.message }
        loadingVideos = false
    }
    fun close() { Browser.tgOpen = false; Browser.tgChannel = null; Watch.openTgNew = false }

    Dialog(onDismissRequest = { if (ch != null) Browser.tgChannel = null else close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.88f).clip(RoundedCornerShape(20.dp)).background(Bg).border(1.dp, Line, RoundedCornerShape(20.dp)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (ch != null) IconButton(onClick = { Browser.tgChannel = null }) { Icon(Icons.Rounded.ArrowForward, "رجوع") }
                Text(ch?.title ?: "✈️ قنواتي في تليجرام", fontSize = 18.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton(onClick = { close() }) { Icon(Icons.Rounded.Close, "قفل") }
            }
            note?.let { Text(it, color = Accent, fontSize = 13.sp) }
            when {
                me == "…" -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
                me == null -> Text(
                    "تليجرام مش متركّب على السيرفر لسه (أو الـ VPN مقفول).\n\nمحتاج حساب تليجرام احتياطي، وتشغّل سكريبت «setup-telegram.sh» على السيرفر مرة واحدة.",
                    color = Muted, fontSize = 14.sp,
                )
                ch != null -> {
                    if (!ch.joined && chats.none { it.c == ch.c }) Button(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                note = runCatching { TgApi.join(ch.user.ifBlank { ch.c }); "✓ انضميت لـ ${ch.title} — فيديوهاتها هتطلع في البحث" }.getOrElse { it.message }
                                busy = false; reload()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Bg),
                    ) { Text("انضم للقناة (عشان تطلع في البحث)") }
                    if (loadingVideos) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)
                    if (!loadingVideos && videos.isEmpty()) Text(
                        if (links.isNotEmpty()) "القناة دي مش بتنزّل الفيديو نفسه — بتحط روابط (بصّيت على آخر $scanned رسالة). دوس على أي رابط:"
                        else "بصّيت على آخر $scanned رسالة ومفيش فيها فيديوهات", color = Muted, fontSize = 13.sp)
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(videos, key = { it.m }) { TgCard(it, showChat = false) }
                        if (videos.isEmpty()) items(links, key = { it.link }) { l ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Card).clickable {
                                    scope.launch {
                                        note = if (l.link.contains("/+") || l.link.contains("joinchat")) "قناة خاصة — بيدخلها ويفتح الفيلم…" else "بيفتح الرابط…"
                                        when (val r = runCatching { TgApi.fromLink(l.link) }.getOrElse { note = it.message; null }) {
                                            is TgHit -> { note = null; Browser.playTelegram(r) }
                                            is TgChannel -> { note = null; Browser.tgChannel = r }
                                            is String -> note = r
                                            else -> if (note?.endsWith("…") == true) note = "الرابط ده مفيهوش فيديو"
                                        }
                                    }
                                }.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    if (l.text.isNotBlank()) Text(l.text, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                                    Text(l.link, color = Muted, fontSize = 12.sp, maxLines = 1)
                                }
                                Icon(if (l.msg > 0) Icons.Rounded.PlayArrow else Icons.Rounded.ArrowBack, null, tint = Accent)
                            }
                        }
                    }
                }
                else -> {
                    Text("الحساب: $me", color = Muted, fontSize = 12.sp)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(link, { link = it }, Modifier.weight(1f), singleLine = true,
                            placeholder = { Text("رابط قناة: t.me/…", fontSize = 13.sp) })
                        Button(
                            enabled = link.isNotBlank() && !busy,
                            onClick = {
                                busy = true
                                scope.launch {
                                    note = runCatching { "✓ انضميت لـ ${TgApi.join(link.trim())}" }.getOrElse { "معرفتش أنضم: ${it.message}" }
                                    link = ""; busy = false; reload()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Bg),
                        ) { Text("ضيف") }
                    }
                    val autos = chats.count { it.auto }
                    if (autos > 0) OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                note = runCatching { "✓ خرجت من ${TgApi.cleanup()} قناة فيلم" }.getOrElse { it.message }
                                busy = false; reload()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("🧹 امسح قنوات الأفلام اللي اتفرجت عليها ($autos)", color = Ivory) }
                    if (chats.isEmpty()) Text("لسه مفيش قنوات. ضيف قنوات كرتون وأفلام مدبلجة، أو دوّر في البحث وافتح القناة واعمل «انضم».", color = Muted, fontSize = 13.sp)
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (fresh.isNotEmpty()) {
                            item { SectionTitle("🆕 جديد في قنواتك (آخر 3 أيام)") }
                            items(fresh.take(30), key = { "n" + it.c + ":" + it.m }) { TgCard(it) }
                            item { SectionTitle("قنواتك") }
                        }
                        items(chats, key = { it.c }) { c ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Card).clickable { Browser.tgChannel = c }.padding(start = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text((if (c.auto) "🎬 " else if (c.dub) "🎙️ " else "") + c.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                IconButton(onClick = {
                                    scope.launch { runCatching { TgApi.leave(c.c) }; chats.remove(c) }
                                }) { Icon(Icons.Rounded.Delete, "خروج من القناة", tint = Muted) }
                            }
                        }
                    }
                }
            }
        }
    }
}
