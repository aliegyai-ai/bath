package com.ali.bath

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A free live channel (from iptv-org, checked daily by the server). */
data class LiveChannel(
    val id: String, val name: String, val country: String, val cats: List<String>,
    val url: String, val referrer: String, val ua: String, val quality: String,
) {
    val headers: Map<String, String>
        get() = buildMap {
            if (referrer.isNotBlank()) put("Referer", referrer)
            if (ua.isNotBlank()) put("User-Agent", ua)
        }
}

data class LivePage(val items: List<LiveChannel>, val total: Int, val all: Int, val checking: Boolean, val countries: Map<String, Int>)

object LiveApi {
    suspend fun list(country: String, cat: String, q: String): LivePage = withContext(Dispatchers.IO) {
        val enc = { s: String -> URLEncoder.encode(s, "UTF-8") }
        val c = URL("${ServerApi.txBase}/live/list?country=${enc(country)}&cat=${enc(cat)}&q=${enc(q)}&limit=600").openConnection() as HttpURLConnection
        c.connectTimeout = 6_000; c.readTimeout = 30_000
        c.setRequestProperty("Authorization", ServerApi.authHeader)
        try {
            if (c.responseCode == 404) throw java.io.IOException("البث المباشر مش متركّب على السيرفر — حدّث bath-tx")
            val o = JSONObject(c.inputStream.use { String(it.readBytes()) })
            val a = o.optJSONArray("items")
            val items = (0 until (a?.length() ?: 0)).map { i ->
                val x = a!!.getJSONObject(i)
                val cats = x.optJSONArray("cats")
                LiveChannel(x.optString("id"), x.optString("name"), x.optString("country"),
                    (0 until (cats?.length() ?: 0)).map { cats!!.getString(it) },
                    x.optString("url"), x.optString("ref"), x.optString("ua"), x.optString("q"))
            }
            val cs = o.optJSONObject("countries")
            LivePage(items, o.optInt("total"), o.optInt("all"), o.optBoolean("checking"),
                cs?.keys()?.asSequence()?.associateWith { cs.optInt(it) } ?: emptyMap())
        } finally { c.disconnect() }
    }

    fun favorites(c: Context): Set<String> = c.getSharedPreferences("live", Context.MODE_PRIVATE).getStringSet("fav", emptySet())!!
    fun toggleFav(c: Context, ch: LiveChannel) {
        val p = c.getSharedPreferences("live", Context.MODE_PRIVATE)
        val favs = favorites(c).toMutableSet()
        val json = JSONObject().put("id", ch.id).put("name", ch.name).put("country", ch.country).put("url", ch.url)
            .put("ref", ch.referrer).put("ua", ch.ua).put("q", ch.quality).toString()
        if (favs.removeIf { runCatching { JSONObject(it).optString("id") }.getOrNull() == ch.id }.not()) favs += json
        p.edit().putStringSet("fav", favs).apply()
    }
    fun favoriteChannels(c: Context): List<LiveChannel> = favorites(c).mapNotNull {
        runCatching {
            val x = JSONObject(it)
            LiveChannel(x.optString("id"), x.optString("name"), x.optString("country"), emptyList(),
                x.optString("url"), x.optString("ref"), x.optString("ua"), x.optString("q"))
        }.getOrNull()
    }.sortedBy { it.name.lowercase() }
}

private val ARAB_NAMES = linkedMapOf(
    "EG" to "مصر", "SA" to "السعودية", "AE" to "الإمارات", "KW" to "الكويت", "QA" to "قطر", "BH" to "البحرين",
    "OM" to "عُمان", "JO" to "الأردن", "LB" to "لبنان", "SY" to "سوريا", "IQ" to "العراق", "PS" to "فلسطين",
    "MA" to "المغرب", "DZ" to "الجزائر", "TN" to "تونس", "LY" to "ليبيا", "SD" to "السودان", "YE" to "اليمن",
)

private val CATS = listOf(
    "" to "الكل", "kids" to "👶 أطفال", "animation" to "كرتون", "news" to "📰 أخبار", "sports" to "⚽ رياضة",
    "religious" to "🕌 دين", "movies" to "🎬 أفلام", "series" to "مسلسلات", "documentary" to "وثائقي",
    "music" to "🎵 موسيقى", "entertainment" to "ترفيه", "general" to "عام", "education" to "تعليم", "cooking" to "طبخ",
)

private fun flag(cc: String) = if (cc.length == 2 && cc.all { it in 'A'..'Z' })
    String(Character.toChars(0x1F1E6 + (cc[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (cc[1] - 'A'))) else "📺"

private fun countryName(cc: String) = ARAB_NAMES[cc] ?: runCatching { java.util.Locale("", cc).getDisplayCountry(java.util.Locale("ar")) }.getOrDefault(cc).ifBlank { cc }

/** «📺 بث مباشر»: free channels from all over the world, played through the server's saver. */
@Composable
fun LiveScreen(onBack: () -> Unit, onPlay: (LiveChannel) -> Unit) {
    val context = LocalContext.current
    var country by remember { mutableStateOf("arab") }
    var cat by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var page by remember { mutableStateOf<LivePage?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var favTick by remember { mutableIntStateOf(0) }
    var pickCountry by remember { mutableStateOf(false) }
    val favs = remember(favTick) { LiveApi.favorites(context).mapNotNull { runCatching { JSONObject(it).optString("id") }.getOrNull() }.toSet() }

    LaunchedEffect(country, cat, query) {
        if (country == "fav") { page = null; return@LaunchedEffect }
        delay(if (query.isBlank()) 0 else 400)
        loading = true
        while (true) {
            runCatching { LiveApi.list(if (country == "world") "" else country, cat, query) }
                .onSuccess { page = it; error = null }.onFailure { error = it.message }
            if (page?.checking == true && (page?.all ?: 0) == 0) delay(10_000) else break
        }
        loading = false
    }

    Column(Modifier.fillMaxSize().background(Bg).statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Rounded.ArrowForward, "رجوع", tint = Ivory) }
            OutlinedTextField(query, { query = it }, Modifier.weight(1f), singleLine = true,
                placeholder = { Text("📺 دوّر على قناة…", fontSize = 14.sp) },
                leadingIcon = { Icon(Icons.Rounded.Search, null, tint = Muted) })
        }
        // Where
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("fav" to "⭐ المفضلة", "arab" to "🌙 عربي", "EG" to "${flag("EG")} مصر", "SA" to "${flag("SA")} السعودية", "AE" to "${flag("AE")} الإمارات", "world" to "🌍 العالم كله")
                .forEach { (k, label) -> FilterChip(country == k, { country = k }, { Text(label) }) }
            val other = country.length == 2 && country !in setOf("EG", "SA", "AE")
            FilterChip(other, { pickCountry = true }, { Text(if (other) "${flag(country)} ${countryName(country)}" else "بلد تاني…") })
        }
        if (country != "fav") Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CATS.forEach { (k, label) -> FilterChip(cat == k, { cat = k }, { Text(label) }) }
        }
        val list = if (country == "fav") LiveApi.favoriteChannels(context).also { favTick.hashCode() } else page?.items.orEmpty()
        Text(
            when {
                error != null -> error!!
                country == "fav" -> if (list.isEmpty()) "لسه مفيش مفضلة — دوس ☆ جنب أي قناة" else "${list.size} قناة"
                page == null -> "بيحمّل القنوات…"
                page!!.checking && page!!.all > 0 -> "${page!!.total} قناة — السيرفر بيجرّب الروابط دلوقتي، الواقفة هتختفي بعد شوية"
                page!!.checking -> "أول مرة: السيرفر بيجمع القنوات من كل العالم… (دقيقة أو اتنين)"
                else -> "${page!!.total} قناة شغالة" + if (page!!.total > list.size) " (أول ${list.size} — دوّر بالاسم عشان توصل لأي قناة)" else ""
            },
            color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)
        LazyColumn(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(list, key = { it.id }) { ch ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(14.dp))
                        .clickable { onPlay(ch) }.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.size(40.dp).clip(CircleShape).background(Line), contentAlignment = Alignment.Center) {
                        Text(ch.name.take(1).uppercase(), color = Accent, fontSize = 18.sp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(ch.name, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull("${flag(ch.country)} ${countryName(ch.country)}", ch.quality.ifBlank { null },
                                ch.cats.firstOrNull()?.let { c -> CATS.firstOrNull { it.first == c }?.second }).joinToString(" • "),
                            color = Muted, fontSize = 12.sp, maxLines = 1,
                        )
                    }
                    IconButton(onClick = { LiveApi.toggleFav(context, ch); favTick++ }) {
                        Icon(if (ch.id in favs) Icons.Rounded.Star else Icons.Rounded.StarBorder, "مفضلة", tint = if (ch.id in favs) Accent else Muted)
                    }
                }
            }
        }
    }

    if (pickCountry) AlertDialog(
        onDismissRequest = { pickCountry = false },
        confirmButton = { TextButton(onClick = { pickCountry = false }) { Text("قفل") } },
        title = { Text("اختار البلد") },
        text = {
            val cs = page?.countries.orEmpty().filterKeys { it.isNotBlank() }.toList().sortedByDescending { it.second }
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(cs, key = { it.first }) { (cc, n) ->
                    Text("${flag(cc)} ${countryName(cc)}  ($n)", Modifier.fillMaxWidth().clickable { country = cc; pickCountry = false }.padding(vertical = 10.dp))
                }
            }
        },
        containerColor = Bg,
    )
}
