package com.ali.bath

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import java.io.File

/** One playable (or subtitle) file inside a torrent. */
data class TorrentFileEntry(val index: Int, val name: String, val size: Long) {
    val ext get() = name.substringAfterLast('.', "").lowercase()
    val quality get() = qualityOf(name)
}

private val QUALITY_RE = Regex("""(?i)(2160p|4k|uhd|1440p|1080p|720p|576p|540p|480p|360p|240p)""")

/** "1080p", "720p"… guessed from a file or torrent name; null if the name doesn't say. */
fun qualityOf(name: String): String? = QUALITY_RE.find(name)?.value?.lowercase()?.let {
    when (it) { "4k", "uhd" -> "2160p"; else -> it }
}

fun qualityRank(q: String?): Int = q?.removeSuffix("p")?.toIntOrNull() ?: 0

val VIDEO_EXT = setOf("mp4", "mkv", "webm", "m4v", "mov", "avi", "ts", "m2ts", "3gp", "flv", "wmv", "mpg", "mpeg")
val SUB_EXT = setOf("srt", "ass", "ssa", "vtt")

/** Everything the player needs to read a file while it is still downloading. */
class ActiveStream(
    val handle: TorrentHandle,
    val title: String,
    /** This torrent's own folder inside the cache. */
    val dir: File,
    val file: File,
    val fileSize: Long,
    /** Byte offset of this file inside the whole torrent (pieces span files). */
    val torrentOffset: Long,
    val pieceLength: Int,
    val numPieces: Int,
    /** Subtitle files that come with the torrent, downloaded alongside the video. */
    val subtitles: List<TorrentSubtitle>,
) {
    /** How many pieces ahead of the playhead to fetch urgently (bigger in smooth mode). */
    @Volatile var window = 12

    fun pieceAt(filePos: Long): Int =
        ((torrentOffset + filePos) / pieceLength).toInt().coerceIn(0, numPieces - 1)

    val firstPiece get() = pieceAt(0)
    val lastPiece get() = pieceAt((fileSize - 1).coerceAtLeast(0))

    fun prioritizeFrom(filePos: Long, count: Int = window) {
        if (!handle.isValid) return
        val start = pieceAt(filePos)
        val end = minOf(lastPiece, start + count - 1)
        for ((i, p) in (start..end).withIndex()) {
            if (!handle.havePiece(p)) handle.setPieceDeadline(p, 200 + i * 150)
        }
    }

    fun status(): TorrentStatus? = if (handle.isValid) handle.status() else null

    /** True once every wanted byte (video + subtitles) is on disk. */
    fun isComplete(): Boolean {
        val st = status() ?: return false
        return st.state() == TorrentStatus.State.FINISHED || st.state() == TorrentStatus.State.SEEDING ||
            st.progress() >= 0.9999f
    }

    fun subtitleReady(s: TorrentSubtitle): Boolean =
        handle.isValid && (s.firstPiece..s.lastPiece).all { handle.havePiece(it) } && s.file.exists()
}

class TorrentSubtitle(val file: File, val firstPiece: Int, val lastPiece: Int)

/** A torrent the user chose to finish downloading in the background. */
data class BackgroundJob(val stream: ActiveStream, val title: String)

/**
 * Wraps a single libtorrent session. Each torrent downloads into its own hidden
 * folder under the cache. Unfinished data is wiped; finished videos move to the library.
 */
object TorrentEngine {
    private var session: SessionManager? = null
    private lateinit var cacheRoot: File
    lateinit var libraryRoot: File
        private set

    val background = MutableStateFlow<List<BackgroundJob>>(emptyList())

    fun init(context: Context) {
        if (session != null) return
        cacheRoot = File(context.cacheDir, "bath-stream")
        cacheRoot.deleteRecursively()
        cacheRoot.mkdirs()
        libraryRoot = File(context.filesDir, "library").apply { mkdirs() }
        session = SessionManager(false).also { it.start() }
        Settings.init(context)
        applyRateLimit(Settings.rateLimitKb(context))
    }

    /** KB/s; 0 = unlimited. */
    fun applyRateLimit(kb: Int) {
        runCatching { sm.downloadRateLimit(if (kb <= 0) 0 else kb * 1024) }
    }

    fun cacheBytes(): Long = if (::cacheRoot.isInitialized)
        cacheRoot.walkBottomUp().filter { it.isFile }.sumOf { it.length() } else 0L

    fun libraryBytes(): Long = if (::libraryRoot.isInitialized)
        libraryRoot.walkBottomUp().filter { it.isFile }.sumOf { it.length() } else 0L

    private val sm get() = session ?: error("engine not started")

    fun fetchMagnet(magnet: String, timeoutSec: Int = 90): TorrentInfo? {
        val tmp = File(cacheRoot, "meta").apply { mkdirs() }
        val data = sm.fetchMagnet(magnet, timeoutSec, tmp) ?: return null
        return TorrentInfo.bdecode(data)
    }

    fun parseTorrent(bytes: ByteArray): TorrentInfo = TorrentInfo.bdecode(bytes)

    /** Like [fetchMagnet] but returns the raw .torrent bytes (kept so downloads survive restarts). */
    fun fetchMagnetBytes(magnet: String, timeoutSec: Int = 90): ByteArray? {
        val tmp = File(cacheRoot, "meta").apply { mkdirs() }
        return sm.fetchMagnet(magnet, timeoutSec, tmp)
    }

    /** Adds a normal (non-streaming) download of [wanted] files into [dir]. */
    fun addDownload(ti: TorrentInfo, wanted: Set<Int>, dir: File): TorrentHandle {
        dir.mkdirs()
        val n = ti.files().numFiles()
        val priorities = Array(n) { if (it in wanted) Priority.DEFAULT else Priority.IGNORE }
        sm.download(ti, dir, null, priorities, null, org.libtorrent4j.swig.torrent_flags_t())
        val h = sm.find(ti.infoHash()) ?: error("torrent not added")
        h.unsetFlags(TorrentFlags.AUTO_MANAGED)
        h.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        h.resume()
        return h
    }

    fun pauseHandle(h: TorrentHandle) {
        runCatching { h.unsetFlags(TorrentFlags.AUTO_MANAGED); h.pause() }
    }

    fun removeHandle(h: TorrentHandle) {
        runCatching { if (h.isValid) sm.remove(h) }
    }

    /** A stream over a file of a running download, without changing what it downloads. */
    fun streamFromDownload(task: DlTask, f: DlFile): ActiveStream? {
        val h = task.handle?.takeIf { it.isValid } ?: return null
        val ti = h.torrentFile() ?: return null
        val fs = ti.files()
        h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        return ActiveStream(
            handle = h, title = f.name, dir = Downloads.dataDir(task.hash),
            file = Downloads.localFile(task, f), fileSize = f.size,
            torrentOffset = fs.fileOffset(f.index), pieceLength = ti.pieceLength(), numPieces = ti.numPieces(),
            subtitles = emptyList(),
        ).also { it.prioritizeFrom(0, 8) }
    }

    private fun entries(ti: TorrentInfo): List<TorrentFileEntry> {
        val fs = ti.files()
        return (0 until fs.numFiles()).map { TorrentFileEntry(it, fs.fileName(it), fs.fileSize(it)) }
    }

    fun videoFiles(ti: TorrentInfo): List<TorrentFileEntry> =
        entries(ti).filter { it.ext in VIDEO_EXT && !it.name.contains("sample", ignoreCase = true) }
            .ifEmpty { entries(ti).filter { it.ext in VIDEO_EXT } }
            .sortedWith(compareByDescending<TorrentFileEntry> { qualityRank(it.quality) }.thenByDescending { it.size })

    /** If this torrent is already running (e.g. finishing in the background), reuse it. */
    private fun existing(ti: TorrentInfo): TorrentHandle? =
        runCatching { sm.find(ti.infoHash())?.takeIf { it.isValid } }.getOrNull()

    /** Starts downloading [fileIndex] (plus subtitle files), in order, and returns a readable stream. */
    fun start(ti: TorrentInfo, fileIndex: Int): ActiveStream {
        val hash = ti.infoHash().toHex()
        val dir = File(cacheRoot, "data/$hash").apply { mkdirs() }
        val all = entries(ti)
        val subs = all.filter { it.ext in SUB_EXT }
        val wanted = subs.map { it.index }.toSet() + fileIndex
        val priorities = Array(all.size) { if (it in wanted) Priority.DEFAULT else Priority.IGNORE }

        existing(ti)?.let { if (Downloads.isDownloadHandle(it)) error("التورنت ده بيتحمّل في «التحميلات»، شغّله من هناك") }
        val handle = existing(ti)?.also { it.prioritizeFiles(priorities) }
            ?: run {
                sm.download(ti, dir, null, priorities, null, TorrentFlags.SEQUENTIAL_DOWNLOAD)
                sm.find(ti.infoHash()) ?: error("torrent not added")
            }
        handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)

        val fs = ti.files()
        fun pieceOf(offset: Long) = (offset / ti.pieceLength()).toInt().coerceIn(0, ti.numPieces() - 1)
        val subtitles = subs.map {
            val off = fs.fileOffset(it.index)
            TorrentSubtitle(File(dir, fs.filePath(it.index)), pieceOf(off), pieceOf(off + maxOf(it.size - 1, 0)))
        }

        val stream = ActiveStream(
            handle = handle,
            title = fs.fileName(fileIndex),
            dir = dir,
            file = File(dir, fs.filePath(fileIndex)),
            fileSize = fs.fileSize(fileIndex),
            torrentOffset = fs.fileOffset(fileIndex),
            pieceLength = ti.pieceLength(),
            numPieces = ti.numPieces(),
            subtitles = subtitles,
        )
        // Subtitles are tiny: grab them first. Then the start of the video, plus its
        // last pieces (many MP4/MKV files keep their index at the end).
        subtitles.forEach { s -> (s.firstPiece..s.lastPiece).forEach { handle.setPieceDeadline(it, 100) } }
        stream.prioritizeFrom(0, 8)
        for (p in maxOf(stream.firstPiece, stream.lastPiece - 1)..stream.lastPiece) {
            handle.setPieceDeadline(p, 500)
        }
        return stream
    }

    private fun isInBackground(stream: ActiveStream) =
        background.value.any { it.stream.handle == stream.handle }

    /** Stops a torrent and deletes everything it downloaded (unless it's finishing in the background). */
    fun stopAndWipe(stream: ActiveStream?) {
        stream ?: return
        if (isInBackground(stream)) return
        if (Downloads.isDownloadHandle(stream.handle)) {
            // Streaming a file of a normal download: leave the download running.
            runCatching { stream.handle.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) }
            return
        }
        try {
            if (stream.handle.isValid) sm.remove(stream.handle)
        } catch (_: Throwable) {
        }
        stream.dir.deleteRecursively()
    }

    /** Wipes every unfinished download (used when the app is closed for good). */
    fun wipeAllUnfinished() {
        if (background.value.isNotEmpty()) return
        File(cacheRoot, "data").deleteRecursively()
        File(cacheRoot, "meta").deleteRecursively()
    }

    fun sendToBackground(stream: ActiveStream) {
        stream.window = 12
        background.update { jobs -> if (jobs.any { it.stream.handle == stream.handle }) jobs else jobs + BackgroundJob(stream, stream.title) }
    }

    /**
     * Moves a finished video (and its subtitles) into the library, then stops the torrent
     * and deletes what's left of its cache folder. Returns the library folder.
     */
    fun moveToLibrary(stream: ActiveStream): File? {
        val base = stream.title.substringBeforeLast('.').ifBlank { "video" }
        var folder = File(libraryRoot, safeName(base))
        var n = 2
        while (folder.exists()) folder = File(libraryRoot, safeName(base) + " ($n)").also { n++ }
        folder.mkdirs()
        val ok = moveFile(stream.file, File(folder, stream.file.name))
        stream.subtitles.filter { it.file.exists() }.forEach { moveFile(it.file, File(folder, it.file.name)) }
        File(stream.dir, "subs").listFiles().orEmpty().filter { it.isFile }
            .forEach { moveFile(it, File(folder, it.name)) }
        background.update { jobs -> jobs.filterNot { it.stream.handle == stream.handle } }
        try {
            if (stream.handle.isValid) sm.remove(stream.handle)
        } catch (_: Throwable) {
        }
        stream.dir.deleteRecursively()
        return if (ok) folder else { folder.deleteRecursively(); null }
    }

    fun cancelBackground(job: BackgroundJob) {
        background.update { jobs -> jobs.filterNot { it.stream.handle == job.stream.handle } }
        stopAndWipe(job.stream)
    }

    private fun moveFile(from: File, to: File): Boolean {
        if (from.renameTo(to)) return true
        return runCatching { from.copyTo(to, overwrite = true); from.delete(); true }.getOrDefault(false)
    }

    private fun safeName(s: String) = s.replace(Regex("""[\\/:*?"<>|]"""), " ").trim().take(80).ifBlank { "video" }
}
