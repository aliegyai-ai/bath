package com.ali.bath

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

/** A movie or series from TMDB, for «بحث ذكي». */
data class TmdbPick(
    val id: Long, val tv: Boolean, val title: String, val original: String, val year: Int?,
    val poster: String?, val overview: String,
) {
    /** The name torrents use: TMDB's English title (filled when picked). */
    var english: String = original
}

/** TMDB: turns «توي ستوري ٥» into «Toy Story 5 (2026)» so the search finds the right film only. */
object Tmdb {
    private const val API = "https://api.themoviedb.org/3"

    private fun open(c: Context, path: String): JSONObject? {
        val key = Settings.tmdbKey(c).trim()
        if (key.isBlank()) return null
        val sep = if (path.contains("?")) "&" else "?"
        // A v3 key goes in the address, a v4 token in a header.
        val url = if (key.length > 40) "$API$path" else "$API$path${sep}api_key=$key"
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8_000; conn.readTimeout = 12_000
        if (key.length > 40) conn.setRequestProperty("Authorization", "Bearer $key")
        return try {
            if (conn.responseCode != 200) null else JSONObject(conn.inputStream.use { String(it.readBytes()) })
        } finally { conn.disconnect() }
    }

    suspend fun search(c: Context, q: String): List<TmdbPick>? = withContext(Dispatchers.IO) {
        runCatching {
            val o = open(c, "/search/multi?query=${URLEncoder.encode(normalizeDigits(q), "UTF-8")}&language=ar&include_adult=false")
                ?: return@runCatching null
            val a = o.getJSONArray("results")
            (0 until a.length()).mapNotNull { i ->
                val x = a.getJSONObject(i)
                val type = x.optString("media_type")
                if (type != "movie" && type != "tv") return@mapNotNull null
                val tv = type == "tv"
                val date = x.optString(if (tv) "first_air_date" else "release_date")
                TmdbPick(
                    x.optLong("id"), tv,
                    x.optString(if (tv) "name" else "title"),
                    x.optString(if (tv) "original_name" else "original_title"),
                    date.take(4).toIntOrNull(),
                    x.optString("poster_path").takeIf { it.isNotBlank() && it != "null" }?.let { "https://image.tmdb.org/t/p/w154$it" },
                    x.optString("overview"),
                )
            }.take(12)
        }.getOrNull()
    }

    /** Fills [TmdbPick.english] (torrent names are in English). */
    suspend fun english(c: Context, p: TmdbPick) = withContext(Dispatchers.IO) {
        runCatching {
            open(c, "/${if (p.tv) "tv" else "movie"}/${p.id}?language=en-US")?.let { o ->
                o.optString(if (p.tv) "name" else "title").takeIf { it.isNotBlank() }?.let { p.english = it }
            }
        }
    }

    /** «٥» → «5», so Arabic digits work. */
    fun normalizeDigits(s: String) = s.map { ch -> if (ch in '٠'..'٩') ('0' + (ch - '٠')) else ch }.joinToString("")

    private val STOP = setOf("the", "a", "an", "and", "of", "&")
    private fun norm(t: String) = t.lowercase().replace("&", " and ").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    /** Is this release really [p]? All the title's words, and (films) a year close to the right one. */
    fun matches(release: String, p: TmdbPick): Boolean {
        val rel = " " + norm(release) + " "
        val words = norm(p.english).split(" ").filter { it.isNotBlank() && it !in STOP }
        if (words.isEmpty() || !words.all { rel.contains(" $it ") }) return false
        if (!p.tv && p.year != null) {
            val years = Regex("""\b(19|20)\d{2}\b""").findAll(release).map { it.value.toInt() }.toList()
            if (years.isNotEmpty() && years.none { abs(it - p.year) <= 1 }) return false
        }
        return true
    }
}
