package com.ali.bath

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import java.io.File
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** What kind of file it is, for icons, filters and how to open it. */
enum class Kind(val label: String) {
    Video("فيديو"), Image("صور"), Book("كتب"), Audio("صوت"), Other("تانية");

    companion object {
        private val IMG = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif")
        private val BOOK = setOf("pdf", "epub", "mobi", "azw3", "djvu", "cbz", "cbr", "fb2", "txt", "doc", "docx")
        private val AUD = setOf("mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "wma")
        fun of(name: String): Kind = when (name.substringAfterLast('.', "").lowercase()) {
            in VIDEO_EXT -> Video
            in IMG -> Image
            in BOOK -> Book
            in AUD -> Audio
            else -> Other
        }
    }
}

fun mimeOf(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

/** One file of a download. [uri] is set once it has been saved to the phone's Download folder. */
data class DlFile(val index: Int, val path: String, val size: Long, var uri: String? = null) {
    val name get() = path.substringAfterLast('/')
    val kind get() = Kind.of(name)
}

class DlTask(
    val hash: String,
    val name: String,
    val files: List<DlFile>,
    var paused: Boolean = false,
    var done: Boolean = false,
    /** Downloaded from the user's TorrServer over plain HTTP (no torrenting on the phone). */
    val server: Boolean = false,
    /** Goes to «مكتبتي» (a video kept from the player) instead of Download/بث. */
    val library: Boolean = false,
    /** Subtitles to keep with a library video. */
    val subsDir: String? = null,
    /** Save the shrunk server version ("480"/"360") instead of the original. */
    val profile: String? = null,
) {
    @Volatile @Transient var finished = false
    @Transient var estTotal: Long = 0
    @Transient var handle: TorrentHandle? = null
    @Volatile @Transient var doneBytes: Long = 0
    @Transient var worker: kotlinx.coroutines.Job? = null
    @Transient var lastBytes: Long = 0
    @Transient var lastTime: Long = 0
    @Transient var error: String? = null
    val totalSize get() = files.sumOf { it.size }
}

/**
 * General torrent downloads (pictures, books, anything). Each one downloads into the app's
 * own storage, then every file is copied to the phone's Download/بث folder when it finishes.
 * The list survives app restarts.
 */
object Downloads {
    val tasks = MutableStateFlow<List<DlTask>>(emptyList())
    private lateinit var root: File
    private lateinit var listFile: File
    private lateinit var appContext: Context

    fun init(context: Context) {
        if (::root.isInitialized) return
        appContext = context.applicationContext
        root = File(context.getExternalFilesDir(null) ?: context.filesDir, "downloads").apply { mkdirs() }
        listFile = File(context.filesDir, "downloads.json")
        tasks.value = load()
        // Resume unfinished ones.
        tasks.value.filter { !it.done && !it.server }.forEach { t -> runCatching { attach(t) } }
        tasks.value.filter { !it.done && it.server }.forEach { t ->
            t.doneBytes = t.files.sumOf { f -> localFile(t, f).let { if (it.exists()) it.length() else 0L } }
            if (!t.paused) startWorker(t)
        }
    }

    fun hasActive() = tasks.value.any { !it.done && !it.paused }
    fun isDownloadHandle(h: TorrentHandle) = tasks.value.any { it.handle == h }

    private fun torrentFile(hash: String) = File(root, "$hash.torrent")
    fun dataDir(hash: String) = File(root, hash)

    /** Adds a new download of the chosen files. */
    fun add(bytes: ByteArray, selected: Set<Int>): DlTask {
        val ti = TorrentInfo.bdecode(bytes)
        val hash = ti.infoHash().toHex()
        tasks.value.firstOrNull { it.hash == hash }?.let { return it }
        torrentFile(hash).writeBytes(bytes)
        val fs = ti.files()
        val files = selected.sorted().map { DlFile(it, fs.filePath(it), fs.fileSize(it)) }
        val task = DlTask(hash, ti.name(), files)
        attach(task, ti)
        tasks.value = tasks.value + task
        save()
        return task
    }

    private fun attach(task: DlTask, info: TorrentInfo? = null) {
        val ti = info ?: TorrentInfo.bdecode(torrentFile(task.hash).readBytes())
        val wanted = task.files.map { it.index }.toSet()
        task.handle = TorrentEngine.addDownload(ti, wanted, dataDir(task.hash))
        if (task.paused) task.handle?.pause()
    }

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /** Adds a download whose files come from the user's TorrServer. */
    fun addServer(hash: String, name: String, files: List<ServerFile>, library: Boolean = false, subsDir: String? = null, profile: String? = null): DlTask {
        tasks.value.firstOrNull { it.hash == hash && it.library == library }?.let { if (!it.done) return it }
        val task = DlTask(hash, name, files.map { DlFile(it.id, it.path, it.size) }, server = true, library = library, subsDir = subsDir, profile = profile)
        tasks.value = tasks.value.filterNot { it.hash == hash && it.library == library } + task
        save()
        startWorker(task)
        return task
    }

    private fun startWorker(t: DlTask) {
        if (t.worker?.isActive == true) return
        t.worker = scope.launch {
            while (isActive && !t.paused && !t.done) {
                try {
                    val p = t.profile
                    if (p != null) {
                        // Shrunk version: made on the fly, so start over each time.
                        val f = t.files.first()
                        val sf = ServerFile(f.index, f.path, f.size)
                        if (t.estTotal == 0L) {
                            val ms = ServerApi.duration(t.hash, sf)
                            t.estTotal = ms / 1000 * (if (p == "360") 44_000L else 78_000L)
                        }
                        ServerApi.downloadTx(t.hash, sf, p, localFile(t, f), isCancelled = { !isActive || t.paused }) { got -> t.doneBytes = got }
                        if (!isActive || t.paused) return@launch
                        t.finished = true
                        t.error = null
                        return@launch
                    }
                    var before = 0L
                    for (f in t.files) {
                        val out = localFile(t, f)
                        val base = before
                        ServerApi.downloadTo(t.hash, ServerFile(f.index, f.path, f.size), out,
                            isCancelled = { !isActive || t.paused }) { got -> t.doneBytes = base + got }
                        if (!isActive || t.paused) return@launch
                        before += f.size
                    }
                    t.doneBytes = t.totalSize
                    t.error = null
                    return@launch
                } catch (e: Exception) {
                    t.error = e.message
                    kotlinx.coroutines.delay(10_000)   // server or VPN hiccup: try again
                }
            }
        }
    }

    fun pause(t: DlTask) {
        t.paused = true
        t.handle?.let { TorrentEngine.pauseHandle(it) }
        changed()
    }

    fun resume(t: DlTask) {
        t.paused = false
        if (t.server) { startWorker(t); changed(); DownloadService.start(appContext); return }
        if (t.handle?.isValid != true) runCatching { attach(t) }
        t.handle?.resume()
        changed()
        DownloadService.start(appContext)
    }

    /** Removes a download. [deleteFiles] also deletes what was saved to the phone. */
    fun remove(t: DlTask, deleteFiles: Boolean) {
        t.worker?.cancel()
        if (t.server && !t.done) scope.launch { ServerApi.remove(t.hash) }
        t.handle?.let { TorrentEngine.removeHandle(it) }
        dataDir(t.hash).deleteRecursively()
        torrentFile(t.hash).delete()
        if (deleteFiles) t.files.mapNotNull { it.uri }.forEach { u ->
            runCatching { appContext.contentResolver.delete(Uri.parse(u), null, null) }
        }
        tasks.value = tasks.value.filterNot { it.hash == t.hash }
        save()
    }

    /** Bytes done / wanted for a task. */
    fun progress(t: DlTask): Pair<Long, Long> {
        if (t.done) return t.totalSize to t.totalSize
        if (t.server && t.profile != null) {
            if (t.finished) return t.doneBytes to t.doneBytes.coerceAtLeast(1)
            return t.doneBytes to maxOf(t.estTotal, t.doneBytes + 1)
        }
        if (t.server) return t.doneBytes to t.totalSize.coerceAtLeast(1)
        val st = t.handle?.takeIf { it.isValid }?.status() ?: return 0L to t.totalSize
        return st.totalWantedDone() to st.totalWanted().coerceAtLeast(1)
    }

    fun speed(t: DlTask): Long {
        if (t.server) {
            val now = System.currentTimeMillis()
            val dt = now - t.lastTime
            if (t.lastTime == 0L || dt > 3000) { t.lastTime = now; t.lastBytes = t.doneBytes; return 0 }
            return if (dt > 0) ((t.doneBytes - t.lastBytes) * 1000 / dt).coerceAtLeast(0) else 0
        }
        return t.handle?.takeIf { it.isValid && !t.done }?.status()?.downloadRate()?.toLong() ?: 0
    }

    /** Local file of a download while it's still in the app (for playing videos as they download). */
    fun localFile(t: DlTask, f: DlFile) = File(dataDir(t.hash), f.path)

    /**
     * Called regularly by the download service. Finished downloads are copied to the
     * phone's Download/بث folder, then their app copy is deleted. Returns names just finished.
     */
    fun tick(): List<String> {
        val finished = mutableListOf<String>()
        for (t in tasks.value) {
            if (t.done || t.paused) continue
            val (done, total) = progress(t)
            if ((t.profile == null && total > 0 && done >= total) || t.finished) {
                if (t.library) saveToLibrary(t) else exportAll(t)
                if (t.server) scope.launch { ServerApi.remove(t.hash) }
                t.handle?.let { TorrentEngine.removeHandle(it) }
                t.handle = null
                t.done = true
                dataDir(t.hash).deleteRecursively()
                finished += t.name
                changed()
            }
        }
        return finished
    }

    /** A video kept from the player: moves into «مكتبتي» with its subtitles. */
    private fun saveToLibrary(t: DlTask) {
        val video = t.files.maxByOrNull { it.size } ?: return
        val src = localFile(t, video)
        if (!src.exists()) return
        val base = video.name.substringBeforeLast('.').replace(Regex("""[\\/:*?"<>|]"""), " ").take(80)
        var folder = File(TorrentEngine.libraryRoot, base)
        var n = 2
        while (folder.exists()) folder = File(TorrentEngine.libraryRoot, "$base ($n)").also { n++ }
        folder.mkdirs()
        if (!src.renameTo(File(folder, video.name))) { src.copyTo(File(folder, video.name), true); src.delete() }
        t.subsDir?.let { File(it).listFiles().orEmpty().filter { f -> f.isFile }.forEach { f -> f.copyTo(File(folder, f.name), true) } }
    }

    private fun exportAll(t: DlTask) {
        for (f in t.files) {
            val src = localFile(t, f)
            if (!src.exists()) continue
            f.uri = runCatching { copyToDownloads(src, f.path) }.getOrNull()
        }
    }

    private fun copyToDownloads(src: File, path: String): String? {
        // Multi-file torrents keep their own folder; single files go straight into Download/بث.
        val parent = path.substringBeforeLast('/', "")
        val relative = Environment.DIRECTORY_DOWNLOADS + "/بث" + (if (parent.isBlank()) "" else "/$parent")
        val name = path.substringAfterLast('/')
        return if (Build.VERSION.SDK_INT >= 29) {
            val r = appContext.contentResolver
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: return null
            r.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out, 1 shl 20) } }
            v.clear(); v.put(MediaStore.MediaColumns.IS_PENDING, 0)
            r.update(uri, v, null, null)
            uri.toString()
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), relative.removePrefix(Environment.DIRECTORY_DOWNLOADS + "/"))
            dir.mkdirs()
            val out = File(dir, name)
            src.copyTo(out, overwrite = true)
            Uri.fromFile(out).toString()
        }
    }

    private fun safe(s: String) = s.replace(Regex("""[\\/:*?"<>|]"""), " ").trim().take(80).ifBlank { "torrent" }

    private fun changed() {
        tasks.value = tasks.value.toList()
        save()
    }

    private fun save() {
        val arr = JSONArray()
        tasks.value.forEach { t ->
            arr.put(JSONObject().apply {
                put("hash", t.hash); put("name", t.name); put("paused", t.paused); put("done", t.done)
                put("server", t.server); put("library", t.library); t.subsDir?.let { put("subs", it) }; t.profile?.let { put("profile", it) }
                put("files", JSONArray().apply {
                    t.files.forEach { f ->
                        put(JSONObject().apply {
                            put("i", f.index); put("p", f.path); put("s", f.size); f.uri?.let { put("u", it) }
                        })
                    }
                })
            })
        }
        runCatching { listFile.writeText(arr.toString()) }
    }

    private fun load(): List<DlTask> = runCatching {
        val arr = JSONArray(listFile.readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val fa = o.getJSONArray("files")
            DlTask(
                hash = o.getString("hash"),
                name = o.getString("name"),
                files = (0 until fa.length()).map { j ->
                    val f = fa.getJSONObject(j)
                    DlFile(f.getInt("i"), f.getString("p"), f.getLong("s"), f.optString("u").ifBlank { null })
                },
                paused = o.optBoolean("paused"),
                done = o.optBoolean("done"),
                server = o.optBoolean("server"),
                library = o.optBoolean("library"),
                subsDir = o.optString("subs").ifBlank { null },
                profile = o.optString("profile").ifBlank { null },
            )
        }
    }.getOrDefault(emptyList())
}
