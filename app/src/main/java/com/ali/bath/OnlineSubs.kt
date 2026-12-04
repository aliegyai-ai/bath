package com.ali.bath

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

/** App settings kept on the phone only (never in the public code). */
object Settings {
    private fun prefs(c: Context) = c.getSharedPreferences("bath", Context.MODE_PRIVATE)
    fun subdlKey(c: Context): String = prefs(c).getString("subdl_key", "").orEmpty()
    fun setSubdlKey(c: Context, key: String) = prefs(c).edit().putString("subdl_key", key.trim()).apply()
    fun autoSubs(c: Context): Boolean = prefs(c).getBoolean("auto_subs", true)
    fun setAutoSubs(c: Context, on: Boolean) = prefs(c).edit().putBoolean("auto_subs", on).apply()
}

data class OnlineSub(
    val releaseName: String,
    val language: String, // "ar", "en"…
    val author: String,
    val path: String,     // "/subtitle/123-456.zip?api_key=…"
    val score: Int,
)

/** Subtitle search & download through the SubDL API. */
object OnlineSubs {

    private const val API = "https://api.subdl.com/api/v1/subtitles"
    private const val DL = "https://dl.subdl.com"

    class NoKey : Exception()

    /**
     * Searches by the video's file name (SubDL guesses the movie/episode from it),
     * falling back to a cleaned-up title. Arabic first, then English.
     */
    suspend fun search(context: Context, fileName: String, languages: String = "AR,EN"): List<OnlineSub> =
        withContext(Dispatchers.IO) {
            val key = Settings.subdlKey(context).ifBlank { throw NoKey() }
            val byFile = query(key, "file_name", fileName, languages)
            val results = byFile.ifEmpty {
                val title = cleanTitle(fileName)
                if (title.isBlank()) emptyList() else query(key, "film_name", title, languages)
            }
            val wanted = tokens(fileName)
            results.map { it.copy(score = rank(it, wanted)) }
                .sortedByDescending { it.score }
        }

    private fun query(key: String, param: String, value: String, languages: String): List<OnlineSub> {
        val url = "$API?api_key=${enc(key)}&$param=${enc(value)}&languages=$languages&subs_per_page=30"
        val json = JSONObject(httpGet(url).toString(Charsets.UTF_8))
        if (!json.optBoolean("status")) {
            val err = json.optString("error")
            if (err.contains("api", ignoreCase = true) && err.contains("key", ignoreCase = true)) throw NoKey()
            return emptyList()
        }
        val arr = json.optJSONArray("subtitles") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            OnlineSub(
                releaseName = o.optString("release_name").ifBlank { o.optString("name") },
                language = o.optString("language").lowercase().ifBlank { o.optString("lang").take(2) },
                author = o.optString("author"),
                path = o.optString("url"),
                score = 0,
            )
        }.filter { it.path.isNotBlank() }
    }

    /** Downloads the zip, extracts the subtitle, converts it to UTF-8 and saves it in [dir]. */
    suspend fun download(sub: OnlineSub, dir: File): File = withContext(Dispatchers.IO) {
        val bytes = httpGet(DL + sub.path)
        dir.mkdirs()
        var found: File? = null
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                val name = e.name.substringAfterLast('/')
                val ext = name.substringAfterLast('.', "").lowercase()
                if (!e.isDirectory && ext in SUB_EXT && found == null) {
                    val base = name.substringBeforeLast('.').take(60)
                    val out = File(dir, "$base.${sub.language}.$ext")
                    out.writeBytes(toUtf8(zip.readBytes()))
                    found = out
                }
            }
        }
        found ?: throw IllegalStateException("no subtitle in zip")
    }

    private fun httpGet(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "Bath/1.0")
        c.setRequestProperty("Accept", "application/json")
        try {
            val stream = if (c.responseCode in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
            return stream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private val NOISE = Regex("""(?i)\b(2160p|1080p|720p|480p|4k|uhd|hdr|x264|x265|h264|h265|hevc|bluray|brrip|bdrip|web-?dl|webrip|hdtv|dvdrip|aac|dts|ddp?5\.1|10bit|remux|proper|repack)\b.*""")

    fun cleanTitle(fileName: String): String =
        fileName.substringBeforeLast('.')
            .replace(Regex("""[._]"""), " ")
            .replace(NOISE, "")
            .replace(Regex("""\[.*?]|\(.*?\)"""), " ")
            .replace(Regex("""\s+"""), " ").trim()

    private fun tokens(s: String) = s.lowercase().split(Regex("""[^a-z0-9]+""")).filter { it.length > 1 }.toSet()

    private fun rank(s: OnlineSub, wanted: Set<String>): Int {
        val lang = if (s.language == "ar") 1000 else 0
        val overlap = tokens(s.releaseName).count { it in wanted } * 10
        return lang + overlap
    }

    /** Many Arabic subtitles are saved as Windows-1256; the player needs UTF-8. */
    fun toUtf8(bytes: ByteArray): ByteArray {
        var b = bytes
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) return b
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, Charsets.UTF_16LE).toByteArray()
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, Charsets.UTF_16BE).toByteArray()
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(b)); b
        } catch (_: CharacterCodingException) {
            String(b, Charset.forName("windows-1256")).toByteArray(Charsets.UTF_8)
        }
    }

    /** Returns a UTF-8 version of a subtitle file (the same file if it already is). */
    fun normalized(f: File, cacheDir: File): File {
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return f
        val fixed = toUtf8(bytes)
        if (fixed === bytes) return f
        cacheDir.mkdirs()
        val out = File(cacheDir, "utf8-" + f.name)
        if (!out.exists() || out.length() != fixed.size.toLong()) out.writeBytes(fixed)
        return out
    }
}
