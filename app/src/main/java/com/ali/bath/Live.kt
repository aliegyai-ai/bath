package com.ali.bath

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** One link of a channel (a channel can have several; the first that works is used). */
data class LiveUrl(val url: String, val referrer: String, val ua: String) {
    val headers: Map<String, String>
        get() = buildMap {
            if (referrer.isNotBlank()) put("Referer", referrer)
            if (ua.isNotBlank()) put("User-Agent", ua)
        }
}

/** A free live channel, or (live = false) a free video from an official YouTube channel. */
data class LiveChannel(
    val id: String, val name: String, val country: String, val cats: List<String>,
    val logo: String, val urls: List<LiveUrl>, val src: String = "", val live: Boolean = true, val sub: String = "",
)

data class LiveRow(val title: String, val cat: String, val country: String, val items: List<LiveChannel>, val total: Int)
data class LiveHome(val rows: List<LiveRow>, val countries: Map<String, Int>, val all: Int, val checking: Boolean, val youtube: Boolean)

object LiveApi {
    private fun get(path: String, timeout: Int = 30_000): JSONObject {
        val c = URL(ServerApi.txBase + path).openConnection() as HttpURLConnection
        c.connectTimeout = 6_000; c.readTimeout = timeout
        c.setRequestProperty("Authorization", ServerApi.authHeader)
        try {
            if (c.responseCode == 404) throw java.io.IOException("البث المباشر مش متركّب على السيرفر — حدّث bath-tx")
            return JSONObject(c.inputStream.use { String(it.readBytes()) })
        } finally { c.disconnect() }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun channel(x: JSONObject): LiveChannel {
        val cats = x.optJSONArray("cats")
        val us = x.optJSONArray("urls")
        return LiveChannel(
            x.optString("id"), x.optString("name"), x.optString("country"),
            (0 until (cats?.length() ?: 0)).map { cats!!.getString(it) }, x.optString("logo"),
            (0 until (us?.length() ?: 0)).map { i -> us!!.getJSONObject(i).let { LiveUrl(it.optString("u"), it.optString("r"), it.optString("a")) } },
            x.optString("src"), x.optBoolean("live", true), x.optString("sub"),
        )
    }

    private fun list(a: JSONArray?) = (0 until (a?.length() ?: 0)).map { channel(a!!.getJSONObject(it)) }

    suspend fun home(): LiveHome = withContext(Dispatchers.IO) {
        val o = get("/live/home")
        val rows = o.optJSONArray("rows")
        val cs = o.optJSONObject("countries")
        LiveHome(
            (0 until (rows?.length() ?: 0)).map { i ->
                rows!!.getJSONObject(i).let { LiveRow(it.optString("title"), it.optString("cat"), it.optString("country"), list(it.optJSONArray("items")), it.optInt("total")) }
            },
            cs?.keys()?.asSequence()?.associateWith { cs.optInt(it) } ?: emptyMap(), o.optInt("all"), o.optBoolean("checking"), o.optBoolean("youtube"),
        )
    }

    suspend fun list(country: String, cat: String, q: String): Pair<List<LiveChannel>, Int> = withContext(Dispatchers.IO) {
        val o = get("/live/list?country=${enc(country)}&cat=${enc(cat)}&q=${enc(q)}&limit=800")
        list(o.optJSONArray("items")) to o.optInt("total")
    }

    /** Latest free videos from official YouTube channels («ملخصات وأهداف», free anime episodes). */
    suspend fun vod(kind: String): List<LiveChannel> = withContext(Dispatchers.IO) {
        val a = get("/live/vod?kind=$kind", 120_000).optJSONArray("items")
        (0 until (a?.length() ?: 0)).map { i ->
            val x = a!!.getJSONObject(i)
            LiveChannel(x.optString("id"), x.optString("title"), "", listOf(kind), x.optString("thumb"),
                listOf(LiveUrl(x.optString("url"), "", "")), "youtube", live = false, sub = x.optString("channel"))
        }
    }

    fun logoUrl(u: String) = "${ServerApi.txBase}/live/logo?u=${enc(u)}"

    private fun prefs(c: Context) = c.getSharedPreferences("live", Context.MODE_PRIVATE)
    private fun json(ch: LiveChannel) = JSONObject().put("id", ch.id).put("name", ch.name).put("country", ch.country).put("logo", ch.logo)
        .put("cats", JSONArray(ch.cats)).put("src", ch.src).put("live", ch.live).put("sub", ch.sub)
        .put("urls", JSONArray(ch.urls.map { JSONObject().put("u", it.url).put("r", it.referrer).put("a", it.ua) }))

    private fun saved(c: Context, key: String) = runCatching { JSONArray(prefs(c).getString(key, "[]")) }.getOrDefault(JSONArray()).let { a ->
        (0 until a.length()).map { channel(a.getJSONObject(it)) }
    }

    fun favorites(c: Context) = saved(c, "favs")
    fun recents(c: Context) = saved(c, "recent")
    fun isFav(c: Context, id: String) = favorites(c).any { it.id == id }

    fun toggleFav(c: Context, ch: LiveChannel) {
        val l = favorites(c).toMutableList()
        if (!l.removeAll { it.id == ch.id }) l.add(0, ch)
        prefs(c).edit().putString("favs", JSONArray(l.map(::json)).toString()).apply()
    }

    fun played(c: Context, ch: LiveChannel) {
        if (!ch.live) return
        val l = recents(c).filter { it.id != ch.id }.toMutableList()
        l.add(0, ch)
        prefs(c).edit().putString("recent", JSONArray(l.take(20).map(::json)).toString()).apply()
    }
}

/** Channel switching from inside the player (⏮ ⏭). */
object LiveZap {
    var list: List<LiveChannel> = emptyList()
    var index = 0
    var onPlay: (LiveChannel) -> Unit = {}
    val active get() = list.size > 1 && list.getOrNull(index)?.live == true
    fun zap(step: Int) {
        if (list.isEmpty()) return
        index = (index + step + list.size) % list.size
        onPlay(list[index])
    }
}

/** Where you were on the live screen: kept while you watch, so ← brings you back to the same spot. */
private object LiveState {
    var mode by mutableStateOf("home")              // home · list
    var title by mutableStateOf("")
    var country by mutableStateOf("arab")
    var cat by mutableStateOf("")
    var query by mutableStateOf("")
    val homeScroll = LazyListState()
    val listScroll = LazyListState()
    var home: LiveHome? = null
    var listKey = ""
    val vods = mutableStateMapOf<String, List<LiveChannel>>()
}

private val ARAB_NAMES = linkedMapOf(
    "EG" to "مصر", "SA" to "السعودية", "AE" to "الإمارات", "KW" to "الكويت", "QA" to "قطر", "BH" to "البحرين",
    "OM" to "عُمان", "JO" to "الأردن", "LB" to "لبنان", "SY" to "سوريا", "IQ" to "العراق", "PS" to "فلسطين",
    "MA" to "المغرب", "DZ" to "الجزائر", "TN" to "تونس", "LY" to "ليبيا", "SD" to "السودان", "YE" to "اليمن",
)

private val CATS = listOf(
    "" to "الكل", "anime" to "🎌 أنمي", "cartoon" to "🧸 كرتون", "kids" to "👶 أطفال", "sports" to "⚽ رياضة", "news" to "📰 أخبار",
    "religious" to "🕌 دين", "movies" to "🎬 أفلام", "series" to "📺 مسلسلات", "documentary" to "🌍 وثائقي",
    "music" to "🎵 موسيقى", "entertainment" to "ترفيه", "general" to "عام", "education" to "تعليم", "cooking" to "طبخ",
)

fun flagOf(cc: String) = if (cc.length == 2 && cc.all { it in 'A'..'Z' })
    String(Character.toChars(0x1F1E6 + (cc[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (cc[1] - 'A'))) else "🌐"

private fun countryName(cc: String) = ARAB_NAMES[cc] ?: runCatching { java.util.Locale("", cc).getDisplayCountry(java.util.Locale("ar")) }.getOrDefault(cc).ifBlank { cc }

@Composable
private fun Logo(ch: LiveChannel, size: androidx.compose.ui.unit.Dp, wide: Boolean = false) {
    val ctx = LocalContext.current
    val shape = RoundedCornerShape(if (wide) 10.dp else 14.dp)
    Box(
        Modifier.then(if (wide) Modifier.fillMaxWidth().aspectRatio(16f / 9f) else Modifier.size(size)).clip(shape).background(Line),
        contentAlignment = Alignment.Center,
    ) {
        Text(ch.name.take(1).uppercase(), color = Accent, fontSize = (size.value / 2.6f).sp)
        if (ch.logo.isNotBlank()) AsyncImage(
            model = ImageRequest.Builder(ctx).data(LiveApi.logoUrl(ch.logo))
                .httpHeaders(NetworkHeaders.Builder().set("Authorization", ServerApi.authHeader).build()).build(),
            contentDescription = null, contentScale = if (wide) ContentScale.Crop else ContentScale.Fit,
            modifier = Modifier.fillMaxSize().padding(if (wide) 0.dp else 6.dp),
        )
    }
}

@Composable
private fun ChannelCard(ch: LiveChannel, row: List<LiveChannel>, onPlay: (LiveChannel, List<LiveChannel>) -> Unit) {
    val wide = !ch.live
    Column(
        Modifier.width(if (wide) 200.dp else 96.dp).clip(RoundedCornerShape(14.dp)).clickable { onPlay(ch, row) }.padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Logo(ch, 84.dp, wide)
        Text(ch.name, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, lineHeight = 15.sp,
            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
        if (ch.sub.isNotBlank()) Text(ch.sub, fontSize = 11.sp, color = Muted, maxLines = 1)
    }
}

@Composable
private fun RowOf(title: String, items: List<LiveChannel>, total: Int = items.size, onAll: (() -> Unit)?, onPlay: (LiveChannel, List<LiveChannel>) -> Unit) {
    if (items.isEmpty()) return
    Column(Modifier.padding(vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontSize = 17.sp, color = Ivory, modifier = Modifier.weight(1f))
            if (onAll != null) TextButton(onClick = onAll) { Text("الكل ($total) ←", color = Accent, fontSize = 13.sp) }
        }
        LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            items(items, key = { it.id + it.urls.firstOrNull()?.url }) { ChannelCard(it, items, onPlay) }
        }
    }
}

/** «📺 بث مباشر»: rows like a TV app, instant search over every channel, and you come back to where you were. */
@Composable
fun LiveScreen(onBack: () -> Unit, onPlay: (LiveChannel, List<LiveChannel>) -> Unit) {
    val context = LocalContext.current
    val st = LiveState
    var home by remember { mutableStateOf(st.home) }
    var error by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<Pair<List<LiveChannel>, Int>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    val favs = remember(tick) { LiveApi.favorites(context) }
    val recents = remember(tick) { LiveApi.recents(context) }
    val play: (LiveChannel, List<LiveChannel>) -> Unit = { ch, row -> LiveApi.played(context, ch); onPlay(ch, row) }

    BackHandler {
        when {
            st.query.isNotBlank() -> st.query = ""
            st.mode == "list" -> st.mode = "home"
            else -> onBack()
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            runCatching { LiveApi.home() }.onSuccess { home = it; st.home = it; error = null }.onFailure { if (home == null) error = it.message }
            if (home?.checking == true && (home?.all ?: 0) == 0) delay(8_000) else break
        }
        if (home?.youtube == true) for (k in listOf("sports", "anime")) if (st.vods[k] == null)
            runCatching { LiveApi.vod(k) }.onSuccess { st.vods[k] = it }
    }
    val listing = st.query.isNotBlank() || st.mode == "list"
    LaunchedEffect(st.query, st.mode, st.country, st.cat) {
        if (!listing) { results = null; return@LaunchedEffect }
        if (st.query.isNotBlank()) delay(250)
        loading = true
        runCatching { LiveApi.list(if (st.query.isNotBlank()) "world" else st.country, if (st.query.isNotBlank()) "" else st.cat, st.query) }
            .onSuccess { results = it; error = null }.onFailure { error = it.message }
        loading = false
        val k = "${st.country}|${st.cat}"
        if (st.query.isBlank() && k != st.listKey) { st.listKey = k; st.listScroll.scrollToItem(0) }
    }

    Column(Modifier.fillMaxSize().background(Bg).statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (st.mode == "list" && st.query.isBlank()) st.mode = "home" else if (st.query.isNotBlank()) st.query = "" else onBack() }) {
                Icon(Icons.Rounded.ArrowForward, "رجوع", tint = Ivory)
            }
            OutlinedTextField(
                st.query, { st.query = it }, Modifier.weight(1f), singleLine = true,
                placeholder = { Text("دوّر في كل القنوات… (عربي أو إنجليزي)", fontSize = 14.sp) },
                leadingIcon = { Icon(Icons.Rounded.Search, null, tint = Muted) },
                trailingIcon = { if (st.query.isNotBlank()) IconButton(onClick = { st.query = "" }) { Icon(Icons.Rounded.Close, "امسح") } },
                shape = RoundedCornerShape(24.dp),
            )
        }
        error?.let { Text(it, color = Accent, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp)) }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)

        if (listing) {
            if (st.query.isBlank()) {
                Text(st.title, fontSize = 20.sp, color = Ivory, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CATS.forEach { (k, label) -> FilterChip(st.cat == k, { st.cat = k }, { Text(label) }) }
                }
            }
            val r = results
            Text(
                if (r == null) "…" else if (r.second == 0) "ملقيتش قنوات" else "${r.second} قناة",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            val favIds = favs.map { it.id }.toSet()
            LazyColumn(state = if (st.query.isBlank()) st.listScroll else rememberLazyListStateCompat(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(r?.first.orEmpty(), key = { it.id }) { ch ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(14.dp))
                            .clickable { play(ch, r!!.first) }.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Logo(ch, 48.dp)
                        Column(Modifier.weight(1f)) {
                            Text(ch.name, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                            Text(
                                listOfNotNull("${flagOf(ch.country)} ${if (ch.country.isBlank()) "عالمي" else countryName(ch.country)}",
                                    ch.cats.firstNotNullOfOrNull { c -> CATS.firstOrNull { it.first == c && c.isNotBlank() }?.second },
                                    if (ch.src == "pluto") "Pluto TV" else if (ch.src == "youtube") "يوتيوب" else null).joinToString(" • "),
                                color = Muted, fontSize = 12.sp, maxLines = 1,
                            )
                        }
                        IconButton(onClick = { LiveApi.toggleFav(context, ch); tick++ }) {
                            Icon(if (ch.id in favIds) Icons.Rounded.Star else Icons.Rounded.StarBorder, "مفضلة", tint = if (ch.id in favIds) Accent else Muted)
                        }
                    }
                }
            }
        } else {
            val h = home
            LazyColumn(state = st.homeScroll, contentPadding = PaddingValues(bottom = 24.dp)) {
                if (h == null && error == null) item { Text("بيحمّل القنوات…", color = Muted, modifier = Modifier.padding(16.dp)) }
                if (h != null && h.checking && h.all == 0) item {
                    Text("أول مرة: السيرفر بيجمع القنوات من كل العالم (دقيقة أو اتنين)…", color = Muted, modifier = Modifier.padding(16.dp))
                }
                item { RowOf("⭐ المفضلة", favs, onAll = null, onPlay = play) }
                item { RowOf("🕘 اتفرجت عليها مؤخراً", recents, onAll = null, onPlay = play) }
                h?.rows?.forEachIndexed { i, row ->
                    item(key = "row$i") {
                        RowOf(row.title, row.items, row.total, onAll = {
                            st.title = row.title; st.country = row.country; st.cat = row.cat; st.mode = "list"
                        }, onPlay = play)
                    }
                    if (row.cat == "sports" && row.country == "arab") item(key = "vod-sports") {
                        RowOf("⚽ ملخصات وأهداف (القنوات الرسمية)", st.vods["sports"].orEmpty(), onAll = null, onPlay = play)
                    }
                    if (row.cat == "anime") item(key = "vod-anime") {
                        RowOf("🎌 حلقات أنمي مجانية (القنوات الرسمية)", st.vods["anime"].orEmpty(), onAll = null, onPlay = play)
                    }
                }
                if (h != null) item(key = "countries") {
                    Column(Modifier.padding(vertical = 8.dp)) {
                        Text("🌍 البلاد", fontSize = 17.sp, color = Ivory, modifier = Modifier.padding(horizontal = 16.dp))
                        val cs = h.countries.toList().sortedWith(compareBy<Pair<String, Int>> { it.first !in ARAB_NAMES }.thenByDescending { it.second })
                        FlowRowCompat(cs) { (cc, n) ->
                            Box(
                                Modifier.clip(RoundedCornerShape(16.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(16.dp))
                                    .clickable { st.title = "${flagOf(cc)} ${countryName(cc)}"; st.country = cc; st.cat = ""; st.mode = "list" }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                            ) { Text("${flagOf(cc)} ${countryName(cc)} ($n)", fontSize = 13.sp, color = Ivory) }
                        }
                    }
                }
                if (h != null && !h.youtube) item {
                    Text("قنوات يوتيوب الرسمية والملخصات محتاجة yt-dlp على السيرفر", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(16.dp))
                }
            }
        }
    }
}

@Composable
private fun rememberLazyListStateCompat() = remember { LazyListState() }


@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> FlowRowCompat(items: List<T>, item: @Composable (T) -> Unit) {
    FlowRow(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEach { item(it) }
    }
}
