package com.ali.bath

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** OpenSubtitles.com: search by the video's fingerprint (exact match) and by title. */
object OpenSubs {
    private const val API = "https://api.opensubtitles.com/api/v1"
    private const val UA = "Bath v1.0"
    private const val CHUNK = 65536L

    /**
     * The OpenSubtitles fingerprint: file size + the sum of the first and last 64 KB read
     * as little-endian 64-bit numbers. Returns (hash, size).
     */
    fun hashOf(channel: FileChannel, size: Long): Pair<String, Long>? {
        if (size < CHUNK * 2) return null
        var h = size
        fun sum(pos: Long) {
            val buf = ByteBuffer.allocate(CHUNK.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            channel.position(pos)
            while (buf.hasRemaining()) if (channel.read(buf) < 0) break
            buf.flip()
            while (buf.remaining() >= 8) h += buf.long
        }
        sum(0)
        sum(size - CHUNK)
        return String.format(java.util.Locale.US, "%016x", h) to size
    }

    /** Same fingerprint from the first and last 64 KB fetched over HTTP. */
    fun hashOfBytes(first: ByteArray, last: ByteArray, size: Long): Pair<String, Long>? {
        if (first.size < CHUNK || last.size < CHUNK) return null
        var h = size
        for (b in listOf(first, last)) {
            val buf = ByteBuffer.wrap(b, 0, CHUNK.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            while (buf.remaining() >= 8) h += buf.long
        }
        return String.format(java.util.Locale.US, "%016x", h) to size
    }

    fun hashOfFile(f: File, size: Long = f.length()): Pair<String, Long>? =
        runCatching { RandomAccessFile(f, "r").use { hashOf(it.channel, size) } }.getOrNull()

    fun hashOfUri(context: Context, uri: Uri): Pair<String, Long>? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).channel.use { ch -> hashOf(ch, ch.size()) }
        }
    }.getOrNull()

    fun search(key: String, title: String, languages: String, hash: Pair<String, Long>?): List<OnlineSub> {
        val langs = languages.split(',').map { it.trim().lowercase() }.filter { it.isNotBlank() }.joinToString(",")
        val results = mutableListOf<OnlineSub>()
        // Parameters must be in alphabetical order or the API redirects.
        if (hash != null) results += query(key, "languages=${enc(langs)}&moviehash=${hash.first}")
        if (title.isNotBlank()) results += query(key, "languages=${enc(langs)}&query=${enc(title.lowercase())}")
        return results.distinctBy { it.path }
    }

    private fun query(key: String, params: String): List<OnlineSub> {
        val json = JSONObject(String(request("$API/subtitles?$params", key), Charsets.UTF_8))
        val data = json.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            val a = data.getJSONObject(i).optJSONObject("attributes") ?: return@mapNotNull null
            val file = a.optJSONArray("files")?.optJSONObject(0) ?: return@mapNotNull null
            OnlineSub(
                releaseName = a.optString("release").ifBlank { file.optString("file_name") },
                language = a.optString("language").take(2).lowercase(),
                author = a.optJSONObject("uploader")?.optString("name").orEmpty(),
                path = file.optLong("file_id").toString(),
                score = 0,
                source = "OpenSubtitles",
                exact = a.optBoolean("moviehash_match"),
            )
        }
    }

    fun download(key: String, fileId: String): ByteArray {
        val res = JSONObject(String(request("$API/download", key, """{"file_id": $fileId}"""), Charsets.UTF_8))
        val link = res.optString("link")
        if (link.isBlank()) throw IllegalStateException(res.optString("message").ifBlank { "download refused" })
        return OnlineSubs.httpGet(link)
    }

    private fun request(url: String, key: String, body: String? = null): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("Api-Key", key)
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept", "application/json")
        if (body != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        try {
            val s = if (c.responseCode in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
            return s.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
