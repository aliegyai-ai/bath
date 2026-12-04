package com.ali.bath

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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

data class OnlineSub(
    val releaseName: String,
    val language: String, // "ar", "en"…
    val author: String,
    val path: String,     // SubDL: "/subtitle/123-456.zip?…"; OpenSubtitles: the file id
    val score: Int,
    val source: String = "SubDL",
    /** OpenSubtitles found it by the video's own fingerprint: made for this exact copy. */
    val exact: Boolean = false,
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
    suspend fun search(
        context: Context,
        fileName: String,
        languages: String = "AR,EN",
        hash: (() -> Pair<String, Long>?)? = null,
    ): List<OnlineSub> = withContext(Dispatchers.IO) {
        val subdlKey = Settings.subdlKey(context)
        val osKey = Settings.osKey(context)
        if (subdlKey.isBlank() && osKey.isBlank()) throw NoKey()
        val wanted = tokens(fileName)
        val a = async {
            if (subdlKey.isBlank()) emptyList() else runCatching {
                query(subdlKey, "file_name", fileName, languages).ifEmpty {
                    val title = cleanTitle(fileName)
                    if (title.isBlank()) emptyList() else query(subdlKey, "film_name", title, languages)
                }
            }.getOrDefault(emptyList())
        }
        val b = async {
            if (osKey.isBlank()) emptyList() else runCatching {
                OpenSubs.search(osKey, cleanTitle(fileName), languages.lowercase(), runCatching { hash?.invoke() }.getOrNull())
            }.getOrDefault(emptyList())
        }
        (a.await() + b.await()).map { it.copy(score = rank(it, wanted, languages)) }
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

    /** Downloads the subtitle, converts it to UTF-8 and saves it in [dir]. */
    suspend fun download(context: Context, sub: OnlineSub, dir: File): File = withContext(Dispatchers.IO) {
        dir.mkdirs()
        if (sub.source == "OpenSubtitles") {
            val bytes = OpenSubs.download(Settings.osKey(context), sub.path)
            val base = sub.releaseName.ifBlank { "subtitle" }.replace(Regex("""[\\/:*?"<>|]"""), " ").take(60)
            val out = File(dir, "$base.${sub.language}.srt")
            out.writeBytes(toUtf8(bytes))
            return@withContext out
        }
        val bytes = httpGet(DL + sub.path)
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

    internal fun httpGet(url: String): ByteArray {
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

    private fun rank(s: OnlineSub, wanted: Set<String>, languages: String): Int {
        val first = languages.substringBefore(',').lowercase()
        val lang = if (s.language == first) 1000 else 0
        val exact = if (s.exact) 5000 else 0
        val overlap = tokens(s.releaseName).count { it in wanted } * 10
        return exact + lang + overlap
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

    /**
     * Returns a UTF-8 copy of a subtitle file, with its times shifted by [offsetMs]
     * (positive = subtitles appear later). Returns the same file when nothing changes.
     */
    fun normalized(f: File, cacheDir: File, offsetMs: Long = 0): File {
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return f
        val fixed = toUtf8(bytes)
        if (fixed === bytes && offsetMs == 0L) return f
        var text = String(fixed, Charsets.UTF_8)
        if (offsetMs != 0L) text = shift(text, offsetMs, f.extension.lowercase())
        cacheDir.mkdirs()
        val out = File(cacheDir, "o${offsetMs}-" + f.name)
        out.writeText(text)
        return out
    }

    private val SRT_TIME = Regex("""(\d{1,2}):(\d{2}):(\d{2})([,.])(\d{3})""")
    private val ASS_TIME = Regex("""(\d):(\d{2}):(\d{2})\.(\d{2})""")

    private fun shift(text: String, offset: Long, ext: String): String =
        if (ext == "ass" || ext == "ssa") {
            text.lineSequence().joinToString("\n") { line ->
                if (!line.startsWith("Dialogue:")) line
                else ASS_TIME.replace(line) { m ->
                    val (h, mi, se, cs) = m.destructured
                    val ms = ((h.toLong() * 3600 + mi.toLong() * 60 + se.toLong()) * 1000 + cs.toLong() * 10 + offset).coerceAtLeast(0)
                    String.format(java.util.Locale.US, "%d:%02d:%02d.%02d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000 / 10)
                }
            }
        } else {
            SRT_TIME.replace(text) { m ->
                val (h, mi, se, sep, mss) = m.destructured
                val ms = ((h.toLong() * 3600 + mi.toLong() * 60 + se.toLong()) * 1000 + mss.toLong() + offset).coerceAtLeast(0)
                String.format(java.util.Locale.US, "%02d:%02d:%02d%s%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, sep, ms % 1000)
            }
        }
}
