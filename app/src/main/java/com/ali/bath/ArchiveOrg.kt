package com.ali.bath

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A video on the Internet Archive (lots of Arabic-dubbed cartoons and films live there). */
data class ArchiveHit(val id: String, val title: String, val downloads: Int, val year: String) {
    val page get() = "https://archive.org/details/$id"
}

object ArchiveOrg {
    private fun get(url: String): JSONObject? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8_000; c.readTimeout = 20_000
        return try { if (c.responseCode == 200) JSONObject(c.inputStream.use { String(it.readBytes()) }) else null } finally { c.disconnect() }
    }

    /** Videos whose title/subject has the words; most watched first. */
    suspend fun search(queries: List<String>, arabicOnly: Boolean): List<ArchiveHit> = withContext(Dispatchers.IO) {
        val seen = HashSet<String>()
        val out = ArrayList<ArchiveHit>()
        for (q in queries.map { it.trim() }.filter { it.isNotBlank() }.distinct()) {
            runCatching {
                val clean = q.replace(Regex("""[():"\\]"""), " ")
                val query = "(title:($clean) OR subject:($clean)) AND mediatype:(movies)"
                val url = "https://archive.org/advancedsearch.php?q=${URLEncoder.encode(query, "UTF-8")}" +
                    "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=downloads&fl%5B%5D=year&rows=40&sort%5B%5D=downloads+desc&output=json"
                val docs = get(url)?.getJSONObject("response")?.getJSONArray("docs") ?: return@runCatching
                for (i in 0 until docs.length()) {
                    val d = docs.getJSONObject(i)
                    val id = d.optString("identifier")
                    val title = d.optString("title")
                    if (id.isBlank() || !seen.add(id)) continue
                    if (arabicOnly && !Regex("""[؀-ۿ]|arab|dub""", RegexOption.IGNORE_CASE).containsMatchIn(title)) continue
                    out += ArchiveHit(id, title, d.optInt("downloads"), d.optString("year"))
                }
            }
        }
        out.sortedByDescending { it.downloads }.take(30)
    }

    /** The item's biggest video file → a direct link the player (or the server) can stream. */
    suspend fun videoUrl(id: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val files = get("https://archive.org/metadata/${URLEncoder.encode(id, "UTF-8")}")?.getJSONArray("files") ?: return@runCatching null
            val vids = (0 until files.length()).map { files.getJSONObject(it) }.filter { f ->
                val n = f.optString("name").lowercase()
                n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".avi") || n.endsWith(".webm") || n.endsWith(".ogv") || n.endsWith(".m4v")
            }
            val best = vids.maxByOrNull { it.optString("size").toLongOrNull() ?: 0L } ?: return@runCatching null
            "https://archive.org/download/$id/" + best.optString("name").split("/").joinToString("/") { Uri.encode(it) }
        }.getOrNull()
    }
}
