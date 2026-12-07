package com.ali.bath

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/** One file of a torrent on the server (TorrServer numbers files from 1). */
data class ServerFile(val id: Int, val path: String, val size: Long) {
    val name get() = path.substringAfterLast('/')
}

data class ServerStatus(
    val hash: String,
    val title: String,
    val stat: Int,
    val files: List<ServerFile>,
    val speed: Double,
    val activePeers: Int,
    val totalPeers: Int,
    val loaded: Long,
)

/**
 * The user's own TorrServer (on the VPS, reached through the Amnezia VPN).
 * The server does all the torrenting; the phone only receives what it plays.
 */
object ServerApi {
    private lateinit var secure: SharedPreferences

    fun init(c: Context) {
        if (::secure.isInitialized) return
        secure = runCatching {
            val key = MasterKey.Builder(c).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                c, "bath_secure", key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse { c.getSharedPreferences("bath_secure_fallback", Context.MODE_PRIVATE) }
    }

    // ── settings ──
    fun enabled(c: Context) = Settings.serverOn(c)
    var url: String
        get() = secure.getString("url", "http://77.216.199.156:8090")!!.trimEnd('/')
        set(v) = secure.edit().putString("url", v.trim().trimEnd('/')).apply()
    var user: String
        get() = secure.getString("user", "ali")!!
        set(v) = secure.edit().putString("user", v.trim()).apply()
    var password: String
        get() = secure.getString("pass", "")!!
        set(v) = secure.edit().putString("pass", v).apply()

    val authHeader: String
        get() = "Basic " + Base64.encodeToString("$user:$password".toByteArray(), Base64.NO_WRAP)

    // ── HTTP ──
    private fun request(path: String, body: String? = null, timeout: Int = 15_000, contentType: String = "application/json", raw: ByteArray? = null): String {
        val c = URL(url + path).openConnection() as HttpURLConnection
        c.connectTimeout = timeout
        c.readTimeout = timeout
        c.setRequestProperty("Authorization", authHeader)
        if (body != null || raw != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", contentType)
            c.outputStream.use { it.write(raw ?: body!!.toByteArray()) }
        }
        try {
            val code = c.responseCode
            if (code == 401) throw IOException("اليوزر أو الباسورد غلط")
            if (code !in 200..299) throw IOException("السيرفر رد بـ $code")
            return c.inputStream.use { String(it.readBytes()) }
        } finally {
            c.disconnect()
        }
    }

    /** Quick reachability check (VPN on, server up, password right). Returns the version or throws. */
    suspend fun test(): String = withContext(Dispatchers.IO) {
        val v = request("/echo", timeout = 4_000)
        request("/torrents", """{"action":"list"}""", timeout = 4_000)   // checks the password too
        v.trim()
    }

    suspend fun reachable(): Boolean = runCatching { test(); true }.getOrDefault(false)

    private fun parse(o: JSONObject): ServerStatus {
        val fa = o.optJSONArray("file_stats") ?: JSONArray()
        return ServerStatus(
            hash = o.optString("hash"),
            title = o.optString("title").ifBlank { o.optString("name") },
            stat = o.optInt("stat"),
            files = (0 until fa.length()).map { i ->
                val f = fa.getJSONObject(i)
                ServerFile(f.optInt("id"), f.optString("path"), f.optLong("length"))
            },
            speed = o.optDouble("download_speed", 0.0),
            activePeers = o.optInt("active_peers"),
            totalPeers = o.optInt("total_peers"),
            loaded = o.optLong("loaded_size"),
        )
    }

    /** Adds a magnet link; returns its hash. */
    suspend fun addMagnet(magnet: String): String = withContext(Dispatchers.IO) {
        val res = request("/torrents", JSONObject().put("action", "add").put("link", magnet).put("save_to_db", false).toString(), timeout = 6_000)
        parse(JSONObject(res)).hash.ifBlank { throw IOException("السيرفر مرجعش التورنت") }
    }

    /** Uploads a .torrent file; returns its hash. */
    suspend fun addTorrentFile(bytes: ByteArray, name: String): String = withContext(Dispatchers.IO) {
        val boundary = "----bath" + System.currentTimeMillis()
        val head = "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"${name.replace("\"", "")}.torrent\"\r\n" +
            "Content-Type: application/x-bittorrent\r\n\r\n"
        val tail = "\r\n--$boundary--\r\n"
        val body = head.toByteArray() + bytes + tail.toByteArray()
        val res = request("/torrent/upload", contentType = "multipart/form-data; boundary=$boundary", raw = body, timeout = 8_000)
        val json = res.trim()
        val o = if (json.startsWith("[")) JSONArray(json).getJSONObject(0) else JSONObject(json)
        parse(o).hash.ifBlank { throw IOException("السيرفر مرجعش التورنت") }
    }

    suspend fun get(hash: String): ServerStatus? = withContext(Dispatchers.IO) {
        runCatching { parse(JSONObject(request("/torrents", """{"action":"get","hash":"$hash"}""", timeout = 6_000))) }.getOrNull()
    }

    /** Waits until the server has the torrent's file list (metadata). */
    suspend fun waitForFiles(hash: String, timeoutMs: Long = 90_000): ServerStatus? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val st = get(hash)
            if (st != null && st.files.isNotEmpty()) return st
            delay(300)
        }
        return null
    }

    suspend fun remove(hash: String) = withContext(Dispatchers.IO) {
        runCatching { request("/torrents", """{"action":"rem","hash":"$hash"}""") }
    }

    // ── «توفير الباقة»: bath-tx on port 8091 shrinks the video on the server ──
    private val txBase: String
        get() = Uri.parse(url).let { u -> "${u.scheme ?: "http"}://${u.host}:8091" }

    fun txUrl(hash: String, file: ServerFile, profile: String, startSec: Double, audio: Int = 0): String =
        "$txBase/tx?hash=$hash&index=${file.id}&p=$profile&ss=${String.format(java.util.Locale.US, "%.2f", startSec)}&a=$audio"

    private fun headersParam(h: Map<String, String>): String {
        val o = JSONObject(); h.forEach { (k, v) -> o.put(k, v) }
        return android.util.Base64.encodeToString(o.toString().toByteArray(), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
    }

    /** A website's video, shrunk by the server. */
    fun txWebUrl(url: String, headers: Map<String, String>, profile: String, startSec: Double, audio: Int = 0): String =
        "$txBase/txu?u=${java.net.URLEncoder.encode(url, "UTF-8")}&hd=${headersParam(headers)}&p=$profile" +
            "&ss=${String.format(java.util.Locale.US, "%.2f", startSec)}&a=$audio"

    suspend fun infoWeb(url: String, headers: Map<String, String>): TxInfo = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL("$txBase/infou?u=${java.net.URLEncoder.encode(url, "UTF-8")}&hd=${headersParam(headers)}").openConnection() as HttpURLConnection
            c.connectTimeout = 6_000; c.readTimeout = 70_000
            c.setRequestProperty("Authorization", authHeader)
            try {
                val o = JSONObject(c.inputStream.use { String(it.readBytes()) })
                val a = o.optJSONArray("audio")
                TxInfo((o.optDouble("duration", 0.0) * 1000).toLong(), o.optString("vcodec"),
                    (0 until (a?.length() ?: 0)).map { k -> a!!.getJSONObject(k).let { x -> TxAudio(x.optInt("i", k), x.optString("lang"), x.optString("title")) } })
            } finally { c.disconnect() }
        }.getOrDefault(TxInfo(0L, ""))
    }

    /** Video length in ms (asked once; the server probes the file). 0 = unknown. */
    suspend fun duration(hash: String, file: ServerFile): Long = info(hash, file).first

    /** What the server knows about a file: [first] = length in ms, [second] = video codec, and its audio tracks. */
    data class TxInfo(val first: Long, val second: String, val audio: List<TxAudio> = emptyList())
    data class TxAudio(val index: Int, val lang: String, val title: String) {
        val isArabic get() = lang in setOf("ar", "ara", "arb", "arz") || title.contains("arab", true) || title.contains("عرب")
    }

    suspend fun info(hash: String, file: ServerFile): TxInfo = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL("$txBase/info?hash=$hash&index=${file.id}").openConnection() as HttpURLConnection
            c.connectTimeout = 6_000; c.readTimeout = 90_000
            c.setRequestProperty("Authorization", authHeader)
            try {
                val o = JSONObject(c.inputStream.use { String(it.readBytes()) })
                val a = o.optJSONArray("audio")
                val audio = (0 until (a?.length() ?: 0)).map { k ->
                    val x = a!!.getJSONObject(k)
                    TxAudio(x.optInt("i", k), x.optString("lang"), x.optString("title"))
                }
                TxInfo((o.optDouble("duration", 0.0) * 1000).toLong(), o.optString("vcodec"), audio)
            } finally { c.disconnect() }
        }.getOrDefault(TxInfo(0L, ""))
    }

    // ───────────── «بحث في كل حاجة» (Prowlarr on the server, through bath-tx) ─────────────

    data class SearchHit(
        val title: String, val size: Long, val seeders: Int, val leechers: Int, val site: String,
        val date: String, val magnet: String, val dub: Boolean, val grab: String?,
    ) {
        val quality: String? get() = Regex("""(?i)(2160p|1080p|720p|576p|480p|4k)""").find(title)?.value?.lowercase()?.let { if (it == "4k") "2160p" else it }
        val codec: String? get() = when {
            Regex("""(?i)x\.?265|h\.?265|hevc""").containsMatchIn(title) -> "x265"
            Regex("""(?i)x\.?264|h\.?264|\bavc\b""").containsMatchIn(title) -> "x264"
            else -> null
        }
    }

    /** Searches every public torrent site the server knows. Null = search isn't set up / not reachable. */
    suspend fun search(queries: List<String>, dub: Boolean): List<SearchHit>? = withContext(Dispatchers.IO) {
        runCatching {
            val q = java.net.URLEncoder.encode(queries.joinToString("|"), "UTF-8")
            val c = URL("$txBase/search?q=$q&dub=${if (dub) 1 else 0}").openConnection() as HttpURLConnection
            c.connectTimeout = 6_000; c.readTimeout = 120_000
            c.setRequestProperty("Authorization", authHeader)
            try {
                if (c.responseCode != 200) return@runCatching null
                val a = JSONObject(c.inputStream.use { String(it.readBytes()) }).getJSONArray("results")
                (0 until a.length()).map { k ->
                    val x = a.getJSONObject(k)
                    SearchHit(
                        x.optString("title"), x.optLong("size"), x.optInt("seeders"), x.optInt("leechers"),
                        x.optString("site"), x.optString("date"), x.optString("magnet"), x.optBoolean("dub"),
                        x.optString("grab").ifBlank { null },
                    )
                }
            } finally { c.disconnect() }
        }.getOrNull()
    }

    /** Same, but each site's results arrive as they come ([onBatch] on the caller's thread). Null = not set up. */
    suspend fun searchStream(queries: List<String>, dub: Boolean, onBatch: suspend (List<SearchHit>) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val q = java.net.URLEncoder.encode(queries.joinToString("|"), "UTF-8")
                val c = URL("$txBase/search?q=$q&dub=${if (dub) 1 else 0}&stream=1").openConnection() as HttpURLConnection
                c.connectTimeout = 6_000; c.readTimeout = 60_000
                c.setRequestProperty("Authorization", authHeader)
                try {
                    if (c.responseCode != 200) return@runCatching false
                    if (c.contentType?.contains("ndjson") != true) {
                        // Older server: one answer with everything.
                        val a = JSONObject(c.inputStream.use { String(it.readBytes()) }).getJSONArray("results")
                        onBatch(parseHits(a)); return@runCatching true
                    }
                    c.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            if (line.isBlank()) continue
                            val o = JSONObject(line)
                            o.optJSONArray("results")?.let { a -> kotlinx.coroutines.runBlocking { onBatch(parseHits(a)) } }
                            if (o.has("done")) break
                        }
                    }
                    true
                } finally { c.disconnect() }
            }.getOrDefault(false)
        }

    private fun parseHits(a: org.json.JSONArray) = (0 until a.length()).map { k ->
        val x = a.getJSONObject(k)
        SearchHit(
            x.optString("title"), x.optLong("size"), x.optInt("seeders"), x.optInt("leechers"),
            x.optString("site"), x.optString("date"), x.optString("magnet"), x.optBoolean("dub"),
            x.optString("grab").ifBlank { null },
        )
    }

    /** Server checks the audio tracks inside a result: true = has Arabic, false = no, null = couldn't tell. */
    suspend fun probeArabic(magnet: String): Boolean? = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL("$txBase/probe?magnet=${java.net.URLEncoder.encode(magnet, "UTF-8")}").openConnection() as HttpURLConnection
            c.connectTimeout = 6_000; c.readTimeout = 90_000
            c.setRequestProperty("Authorization", authHeader)
            try {
                val o = JSONObject(c.inputStream.use { String(it.readBytes()) })
                if (o.isNull("arabic")) null else o.getBoolean("arabic")
            } finally { c.disconnect() }
        }.getOrNull()
    }

    /** A result that came without a magnet: the server fetches it. → magnet string or .torrent bytes. */
    suspend fun grab(id: String): Any? = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL("$txBase/grab?id=${java.net.URLEncoder.encode(id, "UTF-8")}").openConnection() as HttpURLConnection
            c.connectTimeout = 6_000; c.readTimeout = 60_000
            c.setRequestProperty("Authorization", authHeader)
            try {
                if (c.responseCode != 200) return@runCatching null
                val body = c.inputStream.use { it.readBytes() }
                if (c.contentType?.contains("json") == true) JSONObject(String(body)).optString("magnet").ifBlank { null } else body
            } finally { c.disconnect() }
        }.getOrNull()
    }

    /**
     * Starts the server on a file before the player asks: TorrServer preloads its start and
     * bath-tx probes it, so the first picture comes sooner. Fire-and-forget.
     */
    fun warm(hash: String, file: ServerFile) {
        Thread {
            runCatching {
                val c = URL("$url/stream?link=$hash&index=${file.id}&preload").openConnection() as HttpURLConnection
                c.connectTimeout = 6_000; c.readTimeout = 60_000
                c.setRequestProperty("Authorization", authHeader)
                try { c.responseCode } finally { c.disconnect() }
            }
        }.start()
        Thread {
            runCatching {
                val c = URL("$txBase/info?hash=$hash&index=${file.id}").openConnection() as HttpURLConnection
                c.connectTimeout = 6_000; c.readTimeout = 90_000
                c.setRequestProperty("Authorization", authHeader)
                try { c.responseCode } finally { c.disconnect() }
            }
        }.start()
    }

    suspend fun saverAvailable(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL("$txBase/echo").openConnection() as HttpURLConnection
            c.connectTimeout = 4_000; c.readTimeout = 4_000
            try { c.responseCode == 200 } finally { c.disconnect() }
        }.getOrDefault(false)
    }

    /** Downloads the shrunk version (no resume: it's made on the fly). */
    fun downloadTx(hash: String, file: ServerFile, profile: String, out: File, isCancelled: () -> Boolean, onProgress: (Long) -> Unit) {
        out.parentFile?.mkdirs()
        val c = URL(txUrl(hash, file, profile, 0.0)).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000; c.readTimeout = 120_000
        c.setRequestProperty("Authorization", authHeader)
        try {
            if (c.responseCode !in 200..299) throw IOException("السيرفر رد بـ ${c.responseCode}")
            var done = 0L; var last = 0L
            out.outputStream().use { o ->
                c.inputStream.use { input ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (isCancelled()) return
                        val n = input.read(buf); if (n < 0) break
                        o.write(buf, 0, n); done += n; DataMeter.add(n.toLong())
                        if (done - last > 500_000) { onProgress(done); last = done }
                    }
                }
            }
            onProgress(done)
        } finally { c.disconnect() }
    }

    fun streamUrl(hash: String, file: ServerFile): String =
        "$url/stream/${Uri.encode(file.name)}?link=$hash&index=${file.id}&play"

    /**
     * Downloads a server file over plain HTTP into [out], resuming from what's already there.
     * [onProgress] gets bytes done. Throws on failure; stops early if [isCancelled] says so.
     */
    fun downloadTo(hash: String, file: ServerFile, out: File, isCancelled: () -> Boolean, onProgress: (Long) -> Unit) {
        out.parentFile?.mkdirs()
        var done = if (out.exists()) out.length() else 0L
        if (done >= file.size) { onProgress(done); return }
        val c = URL(streamUrl(hash, file)).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 60_000
        c.setRequestProperty("Authorization", authHeader)
        if (done > 0) c.setRequestProperty("Range", "bytes=$done-")
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IOException("السيرفر رد بـ $code")
            if (code == 200 && done > 0) done = 0   // server ignored the range: start over
            RandomAccessFile(out, "rw").use { raf ->
                raf.setLength(done)
                raf.seek(done)
                c.inputStream.use { input ->
                    val buf = ByteArray(256 * 1024)
                    var last = 0L
                    while (true) {
                        if (isCancelled()) return
                        val n = input.read(buf)
                        if (n < 0) break
                        raf.write(buf, 0, n)
                        done += n
                        DataMeter.add(n.toLong())
                        if (done - last > 1_000_000) { onProgress(done); last = done }
                    }
                }
            }
            onProgress(done)
            if (done < file.size) throw IOException("التحميل اتقطع")
        } finally {
            c.disconnect()
        }
    }

    /** Small file (subtitle) straight into memory. */
    fun fetchSmall(hash: String, file: ServerFile): ByteArray {
        val c = URL(streamUrl(hash, file)).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("Authorization", authHeader)
        try { return c.inputStream.use { it.readBytes() } } finally { c.disconnect() }
    }

    /** First and last 64 KB of a server file (for the OpenSubtitles fingerprint). */
    fun fetchRange(hash: String, file: ServerFile, from: Long, len: Int): ByteArray {
        val c = URL(streamUrl(hash, file)).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 60_000
        c.setRequestProperty("Authorization", authHeader)
        c.setRequestProperty("Range", "bytes=$from-${from + len - 1}")
        try {
            c.inputStream.use { input ->
                val out = ByteArray(len); var off = 0
                while (off < len) { val n = input.read(out, off, len - off); if (n < 0) break; off += n }
                return out
            }
        } finally { c.disconnect() }
    }
}
