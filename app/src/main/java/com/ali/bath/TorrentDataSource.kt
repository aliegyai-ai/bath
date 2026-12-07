package com.ali.bath

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile

/**
 * Lets ExoPlayer read a file that is still being downloaded. When the player asks
 * for bytes whose piece hasn't arrived yet, we push that piece to the front of the
 * queue and wait (the player shows its buffering spinner meanwhile). Seeking simply
 * opens at a new position, which re-prioritizes pieces from there.
 */
@OptIn(UnstableApi::class)
class TorrentDataSource(private val stream: ActiveStream) : BaseDataSource(true) {

    private var raf: RandomAccessFile? = null
    private var uri: Uri? = null
    private var position = 0L
    private var bytesRemaining = 0L
    private var opened = false
    @Volatile private var closed = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        closed = false
        transferInitializing(dataSpec)
        position = dataSpec.position
        if (position > stream.fileSize) throw IOException("position beyond end of file")
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length
        else stream.fileSize - position
        stream.prioritizeFrom(position)
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val piece = stream.pieceAt(position)
        waitForPiece(piece)

        // Never read past the end of the piece we know we have.
        val pieceEndInTorrent = (piece + 1).toLong() * stream.pieceLength
        val availableInPiece = pieceEndInTorrent - (stream.torrentOffset + position)
        val toRead = minOf(length.toLong(), bytesRemaining, availableInPiece).toInt()

        val file = raf ?: openFileWhenReady().also { raf = it }
        file.seek(position)
        val n = file.read(buffer, offset, toRead)
        if (n == -1) return C.RESULT_END_OF_INPUT
        position += n
        bytesRemaining -= n
        bytesTransferred(n)
        // Keep the window ahead of the playhead hot.
        if (n > 0 && stream.pieceAt(position) != piece) stream.prioritizeFrom(position)
        return n
    }

    private fun waitForPiece(piece: Int) {
        var nudged = false
        while (!stream.handle.havePiece(piece)) {
            if (closed) throw InterruptedIOException("closed")
            if (!stream.handle.isValid) throw IOException("torrent stopped")
            if (!nudged) {
                stream.handle.setPieceDeadline(piece, 0)
                nudged = true
            }
            try {
                Thread.sleep(80)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("interrupted")
            }
        }
    }

    private fun openFileWhenReady(): RandomAccessFile {
        // libtorrent creates the file as soon as it writes the first piece.
        var tries = 0
        while (!stream.file.exists()) {
            if (closed || tries++ > 600) throw IOException("file not created")
            try {
                Thread.sleep(50)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("interrupted")
            }
        }
        return RandomAccessFile(stream.file, "r")
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        closed = true
        uri = null
        try {
            raf?.close()
        } catch (_: IOException) {
        }
        raf = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    class Factory(private val stream: ActiveStream) : DataSource.Factory {
        override fun createDataSource(): DataSource = TorrentDataSource(stream)
    }
}

/**
 * Sends reads of the torrent video to [TorrentDataSource] and everything else
 * (subtitle files, library videos) to a plain file reader.
 */
@OptIn(UnstableApi::class)
class RoutingDataSource(private val context: android.content.Context, private val stream: ActiveStream?) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var current: DataSource? = null
    private var counted = false   // server traffic → «عدّاد الاستهلاك»

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
    }

    override fun open(dataSpec: DataSpec): Long {
        val isTorrent = stream != null && dataSpec.uri.path == stream.file.absolutePath
        val scheme = dataSpec.uri.scheme
        val ds: DataSource = when {
            isTorrent -> TorrentDataSource(stream!!)
            // Streaming from the user's own TorrServer (needs the login)
            // The user's own server gets the login; any other site gets only its own headers.
            scheme == "http" || scheme == "https" -> DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(
                    if (dataSpec.uri.host == Uri.parse(ServerApi.url).host) mapOf("Authorization" to ServerApi.authHeader)
                    else PlayerHeaders.current,
                )
                .apply { PlayerHeaders.current["User-Agent"]?.let { setUserAgent(it) } }
                .setConnectTimeoutMs(20_000).setReadTimeoutMs(60_000)
                .setAllowCrossProtocolRedirects(true)
                .createDataSource()
            else -> DefaultDataSource(context, false)
        }
        listeners.forEach { ds.addTransferListener(it) }
        current = ds
        counted = !isTorrent && (scheme == "http" || scheme == "https")
        DataMeter.init(context)
        return ds.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = current?.read(buffer, offset, length) ?: return C.RESULT_END_OF_INPUT
        if (counted && n > 0) DataMeter.add(n.toLong())
        return n
    }

    override fun getUri(): Uri? = current?.uri

    override fun close() {
        if (counted) DataMeter.flush()
        current?.close()
        current = null
    }

    class Factory(private val context: android.content.Context, private val stream: ActiveStream?) : DataSource.Factory {
        override fun createDataSource(): DataSource = RoutingDataSource(context, stream)
    }
}
