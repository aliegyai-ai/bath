package com.ali.bath

import android.net.Uri
import android.view.View
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** What the player plays: a torrent that's still downloading, or a saved library video. */
sealed interface PlaySource {
    val video: File
    val title: String

    data class Torrent(val stream: ActiveStream) : PlaySource {
        override val video get() = stream.file
        override val title get() = stream.title
    }

    data class Local(val item: LibraryItem) : PlaySource {
        override val video get() = item.video
        override val title get() = item.title
    }
}

/** One quality the user can switch to (another file in the same torrent, or another torrent). */
data class Version(val label: String, val input: Input, val fileIndex: Int?)

private fun subtitleMime(f: File) = when (f.extension.lowercase()) {
    "ass", "ssa" -> MimeTypes.TEXT_SSA
    "vtt" -> MimeTypes.TEXT_VTT
    else -> MimeTypes.APPLICATION_SUBRIP
}

private fun looksArabic(f: File) =
    Regex("""(?i)(\bar\b|ara|arab|عرب)""").containsMatchIn(f.nameWithoutExtension)

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    source: PlaySource,
    versions: List<Version>,
    currentVersion: Int,
    startPositionMs: Long,
    onSwitchVersion: (index: Int, positionMs: Long) -> Unit,
    onAddVersion: (magnet: String, positionMs: Long) -> Unit,
    onError: (String) -> Unit,
    pausedByDialog: Boolean,
) {
    val context = LocalContext.current
    val stream = (source as? PlaySource.Torrent)?.stream

    var smooth by remember { mutableStateOf(false) }
    var lastPos by remember { mutableLongStateOf(startPositionMs) }
    var textScale by remember { mutableFloatStateOf(1f) }
    var controlsVisible by remember { mutableStateOf(true) }
    var torrentSubs by remember { mutableStateOf(emptyList<File>()) }
    val extraSubs = remember { mutableStateListOf<File>() }
    var stats by remember { mutableStateOf(if (stream != null) "بيتصل بالمصادر…" else "") }
    var buffering by remember { mutableStateOf(true) }
    var showQuality by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    val librarySubs = (source as? PlaySource.Local)?.item?.subtitles.orEmpty()
    val allSubs = librarySubs + torrentSubs + extraSubs

    val subPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        val dir = stream?.dir ?: (source as PlaySource.Local).item.folder
        val f = Library.importSubtitle(context, uri, File(dir, "subs"))
        if (f != null) extraSubs += f else message = "معرفتش أفتح ملف الترجمة"
    }

    val player = remember(source, smooth) {
        stream?.window = if (smooth) 40 else 12
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (smooth) 60_000 else 20_000,
                if (smooth) 180_000 else 120_000,
                if (smooth) 8_000 else 1_500,
                if (smooth) 15_000 else 3_000,
            ).build()
        ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(RoutingDataSource.Factory(stream)))
            .build().apply {
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setPreferredTextLanguage("ar")
                    .build()
            }
    }

    // (Re)load whenever the subtitle list changes; keeps the current position.
    LaunchedEffect(player, allSubs) {
        val firstDefault = allSubs.indexOfFirst { looksArabic(it) }.let { if (it == -1) 0 else it }
        val configs = allSubs.mapIndexed { i, f ->
            MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(f))
                .setMimeType(subtitleMime(f))
                .setLabel(f.nameWithoutExtension)
                .setLanguage(if (looksArabic(f)) "ar" else null)
                .setSelectionFlags(if (i == firstDefault) C.SELECTION_FLAG_DEFAULT else 0)
                .build()
        }
        val item = MediaItem.Builder().setUri(Uri.fromFile(source.video)).setSubtitleConfigurations(configs).build()
        val wasPlaying = player.playWhenReady || player.mediaItemCount == 0
        player.setMediaItem(item, lastPos)
        player.prepare()
        player.playWhenReady = wasPlaying
    }

    LaunchedEffect(pausedByDialog) { if (pausedByDialog) player.pause() }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
            }

            override fun onPlayerError(error: PlaybackException) {
                onError("الفيديو مش راضي يشتغل (${error.errorCodeName}). ممكن نوع الملف مش مدعوم.")
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(player) {
        while (true) {
            if (player.currentPosition > 0) lastPos = player.currentPosition
            if (stream != null) runCatching {
                val st = stream.status()
                if (st != null) {
                    val p = (st.progress() * 100).toInt()
                    stats = "⬇ ${formatSpeed(st.downloadRate().toLong())}  •  ${st.numPeers()} مصدر  •  اتحمّل $p٪"
                }
                val ready = withContext(Dispatchers.Default) {
                    stream.subtitles.filter { stream.subtitleReady(it) }.map { it.file }
                }
                if (ready != torrentSubs) torrentSubs = ready
            }
            delay(1000)
        }
    }

    LaunchedEffect(message) { if (message != null) { delay(3000); message = null } }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    keepScreenOn = true
                    setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                    setShowSubtitleButton(true)
                    setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
                        controlsVisible = v == View.VISIBLE
                    })
                    subtitleView?.apply {
                        setApplyEmbeddedFontSizes(false)
                        setStyle(
                            CaptionStyleCompat(
                                android.graphics.Color.WHITE, 0x66000000, android.graphics.Color.TRANSPARENT,
                                CaptionStyleCompat.EDGE_TYPE_OUTLINE, android.graphics.Color.BLACK, null,
                            )
                        )
                    }
                }
            },
            update = { view ->
                view.player = player
                view.subtitleView?.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * textScale)
            },
            modifier = Modifier.fillMaxSize(),
        )

        // Download stats (top start)
        if (stream != null && (controlsVisible || buffering)) {
            Column(
                Modifier.align(Alignment.TopStart).padding(12.dp)
                    .background(Color(0x99000000), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    source.title, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 300.dp),
                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                )
                Text(stats, color = Color(0xFFCCCCCC), fontSize = 12.sp)
                if (buffering) Text(if (smooth) "وضع سلس: بيحمّل جزء كبير قدام…" else "بيجهّز الجزء الجاي…", color = Accent, fontSize = 12.sp)
            }
        }

        // Our own buttons (top end), shown with the player's controls
        if (controlsVisible) {
            Row(
                Modifier.align(Alignment.TopEnd).padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (stream != null || versions.size > 1) {
                    Chip("🎚 ${versions.getOrNull(currentVersion)?.label ?: "الجودة"}") { showQuality = true }
                }
                Chip("💬 ترجمة من الموبايل") { subPicker.launch(arrayOf("*/*")) }
                Chip("🔤 الخط ${(textScale * 100).toInt()}٪") {
                    textScale = when {
                        textScale < 0.9f -> 1f
                        textScale < 1.2f -> 1.35f
                        textScale < 1.6f -> 1.7f
                        else -> 0.8f
                    }
                }
                if (stream != null) {
                    Chip(if (smooth) "🐢 سلس ✓" else "🐢 سلس", active = smooth) {
                        lastPos = player.currentPosition
                        smooth = !smooth
                        message = if (smooth) "وضع التشغيل السلس شغال: هيحمّل جزء أكبر قبل ما يكمّل" else "رجع للوضع العادي"
                    }
                }
            }
        }

        message?.let {
            Text(
                it, color = Color.White,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 90.dp)
                    .background(Color(0xCC000000), RoundedCornerShape(12.dp)).padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    }

    if (showQuality) {
        QualityDialog(
            versions = versions,
            current = currentVersion,
            onPick = { i ->
                showQuality = false
                if (i != currentVersion) onSwitchVersion(i, player.currentPosition)
            },
            onAdd = { magnet ->
                showQuality = false
                onAddVersion(magnet, player.currentPosition)
            },
            onDismiss = { showQuality = false },
        )
    }
}

@Composable
private fun Chip(text: String, active: Boolean = false, onClick: () -> Unit) {
    Text(
        text,
        color = if (active) Color.Black else Color.White,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .background(if (active) Accent else Color(0xAA000000), RoundedCornerShape(20.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun QualityDialog(
    versions: List<Version>,
    current: Int,
    onPick: (Int) -> Unit,
    onAdd: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var link by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("الجودة") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                versions.forEachIndexed { i, v ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onPick(i) }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = i == current, onClick = { onPick(i) })
                        Text(v.label)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text("أضف نسخة بجودة تانية", fontWeight = FontWeight.Bold)
                Text("حط رابط ماجنت لنفس الفيلم بجودة مختلفة، والفيديو هيكمّل من نفس الدقيقة.", fontSize = 13.sp, color = Muted)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = link, onValueChange = { link = it; error = null },
                    placeholder = { Text("magnet:?…") },
                    textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                    isError = error != null, supportingText = error?.let { { Text(it) } },
                    maxLines = 3,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val m = findMagnet(link.trim())
                if (m == null) error = "ده مش رابط ماجنت صحيح" else onAdd(m)
            }) { Text("أضف وشغّل") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إغلاق") } },
    )
}
