package com.ali.bath

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** A finished video saved inside the app. */
data class LibraryItem(val folder: File, val video: File, val subtitles: List<File>) {
    val title get() = folder.name
    val size get() = video.length()
}

object Library {

    fun items(): List<LibraryItem> {
        val root = TorrentEngine.libraryRoot
        return root.listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { dir ->
            val files = dir.listFiles().orEmpty()
            val video = files.filter { it.extension.lowercase() in VIDEO_EXT }.maxByOrNull { it.length() }
                ?: return@mapNotNull null
            val subs = (files.toList() + File(dir, "subs").listFiles().orEmpty())
                .filter { it.isFile && it.extension.lowercase() in SUB_EXT }
            LibraryItem(dir, video, subs)
        }.sortedByDescending { it.folder.lastModified() }
    }

    fun delete(item: LibraryItem) {
        item.folder.deleteRecursively()
    }

    /** Copies an external subtitle file the user picked into [dir]. */
    fun importSubtitle(context: Context, uri: Uri, dir: File): File? = runCatching {
        val name = queryName(context, uri) ?: "subtitle.srt"
        val ext = name.substringAfterLast('.', "srt").lowercase().takeIf { it in SUB_EXT } ?: "srt"
        dir.mkdirs()
        val out = File(dir, name.substringBeforeLast('.') + "." + ext)
        context.contentResolver.openInputStream(uri)!!.use { input -> out.outputStream().use { input.copyTo(it) } }
        out
    }.getOrNull()

    private fun queryName(context: Context, uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }

    /**
     * Saves a library video to the phone's Movies/بث folder. [height] = null keeps the
     * original; otherwise the video is shrunk to that height first. [onProgress] gets 0..100.
     */
    suspend fun saveToPhone(
        context: Context,
        item: LibraryItem,
        height: Int?,
        onProgress: (Int) -> Unit,
    ): Boolean {
        val source: File
        var temp: File? = null
        if (height == null) {
            source = item.video
        } else {
            temp = File(context.cacheDir, "export-${System.currentTimeMillis()}.mp4")
            val ok = transcode(context, item.video, temp, height, onProgress)
            if (!ok) {
                temp.delete()
                return false
            }
            source = temp
        }
        val name = item.title + (if (height != null) " ${height}p" else "") + "." +
            (if (height != null) "mp4" else item.video.extension)
        val ok = withContext(Dispatchers.IO) { copyToMovies(context, source, name) }
        temp?.delete()
        return ok
    }

    private fun mimeFor(name: String) = when (name.substringAfterLast('.').lowercase()) {
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        else -> "video/mp4"
    }

    private fun copyToMovies(context: Context, src: File, name: String): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/بث")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
            resolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out, 1 shl 20) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "بث").apply { mkdirs() }
            src.copyTo(File(dir, name), overwrite = true)
        }
        true
    }.getOrDefault(false)

    @OptIn(UnstableApi::class)
    private suspend fun transcode(
        context: Context,
        input: File,
        output: File,
        height: Int,
        onProgress: (Int) -> Unit,
    ): Boolean = withContext(Dispatchers.Main) {
        val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    done.complete(true)
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    done.complete(false)
                }
            })
            .build()
        val edited = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
            .setEffects(Effects(emptyList(), listOf(Presentation.createForHeight(height))))
            .build()
        transformer.start(edited, output.absolutePath)
        val holder = ProgressHolder()
        try {
            while (!done.isCompleted) {
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress)
                delay(500)
            }
            done.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            transformer.cancel()
            throw e
        }
    }
}
