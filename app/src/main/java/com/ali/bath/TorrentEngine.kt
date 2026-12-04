package com.ali.bath

import android.content.Context
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import java.io.File

/** One video file inside a torrent. */
data class VideoFile(val index: Int, val name: String, val size: Long)

/** Everything the player needs to read a file while it is still downloading. */
class ActiveStream(
    val handle: TorrentHandle,
    val file: File,
    val fileSize: Long,
    /** Byte offset of this file inside the whole torrent (pieces span files). */
    val torrentOffset: Long,
    val pieceLength: Int,
    val numPieces: Int,
) {
    fun pieceAt(filePos: Long): Int =
        ((torrentOffset + filePos) / pieceLength).toInt().coerceIn(0, numPieces - 1)

    val firstPiece get() = pieceAt(0)
    val lastPiece get() = pieceAt((fileSize - 1).coerceAtLeast(0))

    /** Ask libtorrent to fetch the next [count] pieces from [filePos] first, urgently. */
    fun prioritizeFrom(filePos: Long, count: Int = 12) {
        val start = pieceAt(filePos)
        val end = minOf(lastPiece, start + count - 1)
        for ((i, p) in (start..end).withIndex()) {
            if (!handle.havePiece(p)) handle.setPieceDeadline(p, 200 + i * 150)
        }
    }
}

/**
 * Wraps a single libtorrent session. Downloads go into a hidden temporary cache
 * folder that is wiped when playback ends and every time the app starts.
 */
object TorrentEngine {
    private var session: SessionManager? = null
    private lateinit var cacheRoot: File

    val VIDEO_EXT = setOf("mp4", "mkv", "webm", "m4v", "mov", "avi", "ts", "m2ts", "3gp", "flv", "wmv", "mpg", "mpeg")

    fun init(context: Context) {
        if (session != null) return
        cacheRoot = File(context.cacheDir, "bath-stream")
        cacheRoot.deleteRecursively()
        cacheRoot.mkdirs()
        session = SessionManager(false).also { it.start() }
    }

    private val sm get() = session ?: error("engine not started")

    /** Downloads only the metadata of a magnet link (blocking, call off the main thread). */
    fun fetchMagnet(magnet: String, timeoutSec: Int = 90): TorrentInfo? {
        val tmp = File(cacheRoot, "meta").apply { mkdirs() }
        val data = sm.fetchMagnet(magnet, timeoutSec, tmp) ?: return null
        return TorrentInfo.bdecode(data)
    }

    fun parseTorrent(bytes: ByteArray): TorrentInfo = TorrentInfo.bdecode(bytes)

    fun videoFiles(ti: TorrentInfo): List<VideoFile> {
        val fs = ti.files()
        return (0 until fs.numFiles())
            .map { VideoFile(it, fs.fileName(it), fs.fileSize(it)) }
            .filter { it.name.substringAfterLast('.', "").lowercase() in VIDEO_EXT }
            .sortedByDescending { it.size }
    }

    /** Starts downloading only [fileIndex], in order, and returns a readable stream. */
    fun start(ti: TorrentInfo, fileIndex: Int): ActiveStream {
        val saveDir = File(cacheRoot, "data").apply { mkdirs() }
        val fs = ti.files()
        val priorities = Array(fs.numFiles()) { if (it == fileIndex) Priority.DEFAULT else Priority.IGNORE }
        sm.download(ti, saveDir, null, priorities, null, TorrentFlags.SEQUENTIAL_DOWNLOAD)
        val handle = sm.find(ti.infoHash()) ?: error("torrent not added")
        handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)

        val stream = ActiveStream(
            handle = handle,
            file = File(saveDir, fs.filePath(fileIndex)),
            fileSize = fs.fileSize(fileIndex),
            torrentOffset = fs.fileOffset(fileIndex),
            pieceLength = ti.pieceLength(),
            numPieces = ti.numPieces(),
        )
        // Beginning first, plus the last pieces: many MP4/MKV files keep their index at the end.
        stream.prioritizeFrom(0, 8)
        for (p in maxOf(stream.firstPiece, stream.lastPiece - 1)..stream.lastPiece) {
            handle.setPieceDeadline(p, 500)
        }
        return stream
    }

    /** Stops everything and deletes all downloaded data. */
    fun stopAndWipe(stream: ActiveStream?) {
        try {
            if (stream != null && stream.handle.isValid) sm.remove(stream.handle)
        } catch (_: Throwable) {
        }
        File(cacheRoot, "data").deleteRecursively()
        File(cacheRoot, "meta").deleteRecursively()
    }

    fun cacheBytes(): Long = if (::cacheRoot.isInitialized)
        cacheRoot.walkBottomUp().filter { it.isFile }.sumOf { it.length() } else 0L
}
