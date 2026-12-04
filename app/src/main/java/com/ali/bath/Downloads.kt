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
) {
    @Transient var handle: TorrentHandle? = null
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
        tasks.value.filter { !it.done }.forEach { t -> runCatching { attach(t) } }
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

    fun pause(t: DlTask) {
        t.paused = true
        t.handle?.let { TorrentEngine.pauseHandle(it) }
        changed()
    }

    fun resume(t: DlTask) {
        t.paused = false
        if (t.handle?.isValid != true) runCatching { attach(t) }
        t.handle?.resume()
        changed()
        DownloadService.start(appContext)
    }

    /** Removes a download. [deleteFiles] also deletes what was saved to the phone. */
    fun remove(t: DlTask, deleteFiles: Boolean) {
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
        val st = t.handle?.takeIf { it.isValid }?.status() ?: return 0L to t.totalSize
        return st.totalWantedDone() to st.totalWanted().coerceAtLeast(1)
    }

    fun speed(t: DlTask): Long = t.handle?.takeIf { it.isValid && !t.done }?.status()?.downloadRate()?.toLong() ?: 0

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
            if (total > 0 && done >= total) {
                exportAll(t)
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
            )
        }
    }.getOrDefault(emptyList())
}
