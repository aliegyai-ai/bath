package com.ali.bath

import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.util.Rational
import android.view.OrientationEventListener
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.content.res.ResourcesCompat
import androidx.core.util.Consumer
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** What the player plays: a torrent that's still downloading, or a saved library video. */
sealed interface PlaySource {
    val uri: Uri
    val fileName: String
    val sizeBytes: Long
    val title: String
    val subsDir: File

    data class Torrent(val stream: ActiveStream) : PlaySource {
        override val uri: Uri get() = Uri.fromFile(stream.file)
        override val fileName get() = stream.file.name
        override val sizeBytes get() = stream.fileSize
        override val title get() = stream.title
        override val subsDir get() = File(stream.dir, "subs")
    }

    data class Local(val item: LibraryItem) : PlaySource {
        override val uri: Uri get() = Uri.fromFile(item.video)
        override val fileName get() = item.video.name
        override val sizeBytes get() = item.video.length()
        override val title get() = item.title
        override val subsDir get() = File(item.folder, "subs")
    }

    /** Streamed from the user's own TorrServer: the server torrents, the phone only plays. */
    data class Server(val hash: String, val file: ServerFile, override val subsDir: File) : PlaySource {
        override val uri: Uri get() = Uri.parse(ServerApi.streamUrl(hash, file))
        override val fileName get() = file.name
        override val sizeBytes get() = file.size
        override val title get() = file.name.substringBeforeLast('.')
    }

    /**
     * A video from a website (the browser's «▶ شغّل في بث», archive.org). [headers] = what the site
     * wants (Referer, User-Agent, Cookie); in «توفير الباقة» the server fetches and shrinks it.
     */
    data class Web(
        val url: String,
        val headers: Map<String, String>,
        override val title: String,
        override val subsDir: File,
        /** A live channel: no resume, no seeking back to a saved spot. */
        val live: Boolean = false,
    ) : PlaySource {
        override val uri: Uri get() = Uri.parse(url)
        override val fileName get() = title.ifBlank { Uri.parse(url).lastPathSegment ?: "video" }
        override val sizeBytes get() = 0L
    }

    /** A finished download or any video opened from another app. */
    data class External(
        override val uri: Uri,
        override val fileName: String,
        override val sizeBytes: Long,
        override val subsDir: File,
    ) : PlaySource {
        override val title get() = fileName.substringBeforeLast('.')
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

private fun looksEnglish(f: File) =
    Regex("""(?i)(\ben\b|eng|english)""").containsMatchIn(f.nameWithoutExtension)

private fun langOf(f: File) = when {
    looksArabic(f) -> "ar"
    looksEnglish(f) -> "en"
    else -> null
}


private fun fmtTime(ms: Long): String {
    val s = (ms.coerceAtLeast(0) / 1000)
    return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    else String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
}

private enum class Sheet { None, Quality, Subs, Speed, Online }

private data class TrackChoice(val label: String, val group: Tracks.Group?, val index: Int, val selected: Boolean)

@kotlin.OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    source: PlaySource,
    versions: List<Version>,
    currentVersion: Int,
    startPositionMs: Long,
    onSwitchVersion: (index: Int, positionMs: Long) -> Unit,
    onAddVersion: (magnet: String, positionMs: Long) -> Unit,
    onSearchVersion: (query: String) -> Unit,
    onError: (String) -> Unit,
    onBack: () -> Unit,
    pausedByDialog: Boolean,
) {
    val context = LocalContext.current
    val activity = context as? ComponentActivity
    val stream = (source as? PlaySource.Torrent)?.stream
    val server = source as? PlaySource.Server
    val web = source as? PlaySource.Web
    // Seek preview: the server cuts one small picture (~6 KB) at the spot you're dragging to.
    DisposableEffect(source) {
        val base = ServerApi.txBase
        SeekPreview.url = when {
            !Settings.serverOn(context) || web?.live == true -> null
            server != null -> { ms -> "$base/frame?hash=${server.hash}&index=${server.file.id}&t=${ms / 1000}" }
            web != null -> { ms -> "$base/frame?u=${java.net.URLEncoder.encode(web.url, "UTF-8")}&hd=${ServerApi.headersParam(web.headers)}&t=${ms / 1000}" }
            else -> null
        }
        onDispose { SeekPreview.url = null; SeekPreview.cache.clear() }
    }
    // Videos from sites: the site's headers for direct playing (never the server's login).
    DisposableEffect(web) { PlayerHeaders.current = web?.headers ?: emptyMap(); onDispose { PlayerHeaders.current = emptyMap() } }
    /** Can the server shrink this one? (a TorrServer file, or a web video while the server is on) */
    val shrinkable = server != null || (web != null && Settings.serverOn(context) && !PrepApi.isPrepared(web.url))
    val live = stream != null || server != null
    // «توفير الباقة»: the server shrinks the video; the stream starts at [txBase] ms.
    var profile by remember { mutableStateOf(if (shrinkable) Settings.saverProfile(context) else "orig") }
    var saverOk by remember { mutableStateOf(true) }
    /** A web/Telegram video that won't play one way gets one more try the other way (server ⇄ direct). */
    var fellBack by remember { mutableStateOf(false) }
    /** Read at call time (also from long-running loops), never a stale copy. */
    // YouTube links only play through the server (the link it gets is tied to the server).
    fun isTx() = shrinkable && (profile != "orig" || web?.url?.startsWith("yt:") == true) && saverOk
    val tx = isTx()
    var txBase by remember {
        mutableLongStateOf(
            if (startPositionMs > 0) startPositionMs
            else if (Settings.resume(context) && (source as? PlaySource.Web)?.live != true) Settings.position(context, videoKey(source.fileName, source.sizeBytes)) else 0L
        )
    }
    var txDuration by remember { mutableLongStateOf(0L) }
    /** The server can't shrink HEVC (x265) fast enough → suggest an x264 copy. */
    var heavyCodec by remember { mutableStateOf(false) }
    /** Audio tracks the server found in the file (saver mode), and the one being sent. */
    var txAudios by remember { mutableStateOf(emptyList<ServerApi.TxAudio>()) }
    var txAudio by remember { mutableIntStateOf(0) }
    /** «فيه صوت عربي» (any mode). */
    var hasArabicAudio by remember { mutableStateOf(false) }
    /** Small x265 files are sent as they are (the phone decodes them in hardware). */
    var passthroughChecked by remember { mutableStateOf(false) }
    /** «جودة تتظبط لوحدها»: dropped to 360p because of stalls; goes back up after a calm stretch. */
    var autoDowned by remember { mutableStateOf(false) }
    val stalls = remember { mutableListOf<Long>() }
    var lastStall by remember { mutableLongStateOf(0L) }
    var everPlayed by remember { mutableStateOf(false) }
    val meterStart = remember { DataMeter.total.value }
    val meter by DataMeter.total.collectAsState()
    var txWasOn by remember { mutableStateOf(false) }

    /** Position in the whole video (in saver mode the stream starts at txBase). */
    fun absPos(p: Player): Long = if (isTx()) txBase + p.currentPosition else p.currentPosition
    fun absDur(p: Player): Long = if (isTx()) txDuration else p.duration.coerceAtLeast(0)
    val key = videoKey(source.fileName, source.sizeBytes)

    var smooth by remember { mutableStateOf(Settings.smoothDefault(context)) }
    var lastPos by remember {
        mutableLongStateOf(if (startPositionMs > 0) startPositionMs else if (Settings.resume(context) && (source as? PlaySource.Web)?.live != true) Settings.position(context, key) else 0L)
    }
    var textScale by remember { mutableFloatStateOf(Settings.subScale(context)) }
    var subOffset by remember { mutableLongStateOf(0L) }
    var torrentSubs by remember { mutableStateOf(emptyList<File>()) }
    val extraSubs = remember { mutableStateListOf<File>() }
    var preferredSub by remember { mutableStateOf<File?>(null) }
    var subsOff by remember { mutableStateOf(Settings.subLang(context) == "off") }
    var stats by remember { mutableStateOf(if (stream != null) "بيتصل بالمصادر…" else if (server != null) "بيتصل بالسيرفر…" else "") }
    var progressPct by remember { mutableIntStateOf(0) }
    var availability by remember { mutableStateOf(BooleanArray(0)) }
    var buffering by remember { mutableStateOf(true) }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var speed by remember { mutableFloatStateOf(Settings.defaultSpeed(context)) }
    var controls by remember { mutableStateOf(true) }
    var touchTick by remember { mutableIntStateOf(0) }
    var locked by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(Sheet.None) }
    var message by remember { mutableStateOf<String?>(null) }
    val prepScope = rememberCoroutineScope()
    var hint by remember { mutableStateOf<String?>(null) }
    var textTracks by remember { mutableStateOf(emptyList<TrackChoice>()) }
    var audioTracks by remember { mutableStateOf(emptyList<TrackChoice>()) }
    var inPip by remember { mutableStateOf(false) }

    val librarySubs = (source as? PlaySource.Local)?.item?.subtitles.orEmpty()
    val allSubs = librarySubs + torrentSubs + extraSubs
    val subsDir = source.subsDir

    /** The video's OpenSubtitles fingerprint, once its first and last 64 KB are on disk. */
    val hashOf: () -> Pair<String, Long>? = {
        when (source) {
            is PlaySource.Torrent -> {
                val st = source.stream
                val need = listOf(st.pieceAt(0), st.pieceAt(65_535), st.pieceAt(st.fileSize - 65_536), st.lastPiece)
                if (st.handle.isValid && need.all { st.handle.havePiece(it) }) OpenSubs.hashOfFile(st.file, st.fileSize) else null
            }
            is PlaySource.Local -> OpenSubs.hashOfFile(source.item.video)
            is PlaySource.External -> OpenSubs.hashOfUri(context, source.uri)
            is PlaySource.Server -> runCatching {
                val f = source.file
                OpenSubs.hashOfBytes(
                    ServerApi.fetchRange(source.hash, f, 0, 65_536),
                    ServerApi.fetchRange(source.hash, f, f.size - 65_536, 65_536), f.size,
                )
            }.getOrNull()
            is PlaySource.Web -> null
        }
    }

    val subPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        val f = Library.importSubtitle(context, uri, subsDir)
        if (f != null) { extraSubs += f; preferredSub = f; subsOff = false } else message = "معرفتش أفتح ملف الترجمة"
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
        val renderers = NextRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)
        ExoPlayer.Builder(context, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(RoutingDataSource.Factory(context, stream)))
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
    }

    // (Re)load whenever the subtitle list, the chosen one or the timing changes; keeps the position.
    LaunchedEffect(player, allSubs, preferredSub, subOffset, subsOff, tx, txBase, txAudio) {
        val wantLang = Settings.subLang(context).takeIf { it != "off" } ?: "ar"
        val chosen = preferredSub?.takeIf { it in allSubs }
            ?: allSubs.firstOrNull { langOf(it) == wantLang } ?: allSubs.firstOrNull()
        val dir = File(context.cacheDir, "subs-utf8")
        // In saver mode the stream restarts at txBase, so subtitles shift back by it.
        val shift = subOffset - (if (tx) txBase else 0L)
        val fixed = withContext(Dispatchers.IO) { allSubs.map { OnlineSubs.normalized(it, dir, shift) } }
        val configs = allSubs.mapIndexed { i, f ->
            MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(fixed[i]))
                .setMimeType(subtitleMime(f))
                .setLabel(f.nameWithoutExtension)
                .setLanguage(langOf(f))
                .setSelectionFlags(if (f == chosen) C.SELECTION_FLAG_DEFAULT else 0)
                .build()
        }
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subsOff)
            .setPreferredTextLanguage(chosen?.let { langOf(it) } ?: wantLang)
            .apply { if (Settings.arabicAudio(context)) setPreferredAudioLanguages("ar", "ara") }
            .build()
        val wasPlaying = player.playWhenReady || player.mediaItemCount == 0
        if (tx) {
            val url = if (server != null) ServerApi.txUrl(server.hash, server.file, profile, txBase / 1000.0, txAudio)
                else ServerApi.txWebUrl(web!!.url, web.headers, profile, txBase / 1000.0, txAudio)
            val item = MediaItem.Builder()
                .setUri(url)
                .setMimeType(MimeTypes.VIDEO_MP2T)
                .setSubtitleConfigurations(configs).build()
            player.setMediaItem(item, 0)
        } else {
            val item = MediaItem.Builder().setUri(source.uri).setSubtitleConfigurations(configs)
                .apply { if (web != null && web.url.substringBefore('?').endsWith(".m3u8", true)) setMimeType(MimeTypes.APPLICATION_M3U8) }
                .build()
            if (player.currentPosition > 0 && !txWasOn) lastPos = player.currentPosition
            player.setMediaItem(item, lastPos)
        }
        txWasOn = tx
        player.setPlaybackSpeed(speed)
        player.prepare()
        player.playWhenReady = wasPlaying
    }

    // Saver mode: make sure the server's shrinking service is there, and learn the video length.
    LaunchedEffect(server, web, profile) {
        if (server == null && web == null) return@LaunchedEffect
        if (profile == "orig") return@LaunchedEffect
        if (!ServerApi.saverAvailable()) {
            saverOk = false
            message = "«توفير الباقة» مش متركّب على السيرفر — شغال بالجودة الأصلية"
            return@LaunchedEffect
        }
        val info = if (server != null) ServerApi.info(server.hash, server.file) else ServerApi.infoWeb(web!!.url, web.headers)
        if (txDuration == 0L) txDuration = info.first
        heavyCodec = info.second == "hevc"
        txAudios = info.audio
        if (info.audio.any { it.isArabic }) {
            hasArabicAudio = true
            val ar = info.audio.first { it.isArabic }
            if (Settings.arabicAudio(context) && txAudio != ar.index) {
                txBase = absPos(player)
                txAudio = ar.index
                message = "🎙️ فيه صوت عربي — شغّلته"
            }
        }
        val durSec = info.first / 1000.0
        if (server != null && heavyCodec && !passthroughChecked && durSec > 60 && server.file.size > 0) {
            passthroughChecked = true
            val mbPerHour = server.file.size / 1_000_000.0 / (durSec / 3600)
            // ≈ 700 MB/hour or less: about what 480p costs anyway, so don't shrink it.
            if (mbPerHour <= 700) {
                lastPos = absPos(player)
                profile = "orig"
                heavyCodec = false
                message = "النسخة دي x265 صغيرة (حوالي ${mbPerHour.toInt()} ميجا/ساعة) — شغالة زي ما هي"
            }
        }
    }

    // Arabic subtitle from the internet if none came with the video.
    LaunchedEffect(source) {
        if (!Settings.autoSubs(context) || (Settings.subdlKey(context).isBlank() && Settings.osKey(context).isBlank()) || subsOff) return@LaunchedEffect
        delay(2500)
        val lang = Settings.subLang(context).let { if (it == "en") "EN" else "AR" }
        val existing = librarySubs + torrentSubs + extraSubs
        if (existing.any { langOf(it) == lang.lowercase() }) return@LaunchedEffect
        runCatching {
            val best = OnlineSubs.search(context, source.fileName, lang, hashOf).firstOrNull() ?: return@runCatching
            val f = OnlineSubs.download(context, best, subsDir)
            extraSubs += f
            preferredSub = f
            message = "اتجابت ترجمة من النت"
        }
    }

    // Subtitle files that come with the torrent on the server: fetch them (they're tiny).
    LaunchedEffect(server) {
        val sv = server ?: return@LaunchedEffect
        val st = ServerApi.get(sv.hash) ?: return@LaunchedEffect
        val subs = st.files.filter { it.name.substringAfterLast('.', "").lowercase() in SUB_EXT }
        val got = withContext(Dispatchers.IO) {
            subs.mapNotNull { f ->
                runCatching {
                    val out = File(subsDir, f.name)
                    if (!out.exists()) { subsDir.mkdirs(); out.writeBytes(ServerApi.fetchSmall(sv.hash, f)) }
                    out
                }.getOrNull()
            }
        }
        got.forEach { if (it !in extraSubs) extraSubs += it }
    }

    LaunchedEffect(pausedByDialog) { if (pausedByDialog) player.pause() }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) everPlayed = true
                if (state == Player.STATE_BUFFERING && everPlayed && isTx()) {
                    val now = System.currentTimeMillis()
                    lastStall = now
                    stalls.removeAll { now - it > 90_000 }
                    stalls += now
                    if (profile == "480" && stalls.size >= 2) {
                        stalls.clear()
                        everPlayed = false
                        autoDowned = true
                        txBase = absPos(player)
                        profile = "360"
                        message = "النت ضعيف — نزلت لـ 360p عشان ميقطّعش"
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onTracksChanged(tracks: Tracks) {
                fun list(type: Int, fallback: String) = tracks.groups.filter { it.type == type }.flatMap { g ->
                    (0 until g.length).filter { g.isTrackSupported(it) }.map { i ->
                        val f = g.getTrackFormat(i)
                        val name = f.label ?: f.language?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale("ar")) } ?: fallback
                        TrackChoice(name, g, i, g.isTrackSelected(i))
                    }
                }
                textTracks = list(C.TRACK_TYPE_TEXT, "ترجمة")
                audioTracks = list(C.TRACK_TYPE_AUDIO, "صوت")
                val arabicHere = tracks.groups.any { g ->
                    g.type == C.TRACK_TYPE_AUDIO && (0 until g.length).any { i ->
                        val f = g.getTrackFormat(i)
                        f.language?.lowercase()?.startsWith("ar") == true || f.label?.contains("arab", true) == true || f.label?.contains("عرب") == true
                    }
                }
                if (arabicHere && !hasArabicAudio) {
                    hasArabicAudio = true
                    if (Settings.arabicAudio(context)) message = "🎙️ فيه صوت عربي — شغّلته"
                }
                val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                if (audioGroups.isNotEmpty() && audioGroups.none { g -> (0 until g.length).any { g.isTrackSupported(it) } }) {
                    message = "صوت الفيديو ده بصيغة مش مدعومة على جهازك"
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (web != null && !fellBack && Settings.serverOn(context) && saverOk) {
                    fellBack = true
                    if (isTx()) { profile = "orig"; message = "التوفير مش نافع مع الفيديو ده — بجرّب الأصلية" }
                    else { profile = Settings.saverProfile(context).takeIf { it != "orig" } ?: "480"; message = "الفيديو مش راضي يشتغل مباشر — بجرّب من خلال السيرفر…" }
                    return
                }
                onError("الفيديو مش راضي يشتغل (${error.errorCodeName}). ممكن نوع الملف مش مدعوم.")
            }
        }
        player.addListener(listener)
        onDispose {
            Settings.savePosition(context, key, absPos(player), absDur(player))
            player.removeListener(listener)
            player.release()
        }
    }

    // Clock: position, stats, subtitles that finished downloading, resume point.
    LaunchedEffect(player) {
        var n = 0
        while (true) {
            position = absPos(player)
            duration = absDur(player)
            if (position > 0) lastPos = position
            if (++n % 10 == 0 && position > 0) Settings.savePosition(context, key, position, duration)
            if (autoDowned && isTx() && playing && lastStall > 0 && System.currentTimeMillis() - lastStall > 300_000) {
                autoDowned = false
                stalls.clear()
                everPlayed = false
                txBase = absPos(player)
                profile = "480"
                message = "النت اتحسن — رجعت لـ 480p"
            }
            if (server != null && n % 4 == 0) runCatching {
                ServerApi.get(server.hash)?.let { st ->
                    stats = "السيرفر: ${formatSpeed(st.speed.toLong())}  •  ${st.activePeers}/${st.totalPeers} مصدر  •  سحبت ${formatSize(meter - meterStart)}"
                }
                // Show how far ahead the player has buffered from the server.
                val d = if (isTx()) 0L else player.duration
                if (d > 0) {
                    val upTo = (player.bufferedPosition.toDouble() / d * 120).toInt()
                    availability = BooleanArray(120) { it <= upTo }
                }
            }
            if (stream != null && n % 2 == 0) runCatching {
                val st = stream.status()
                if (st != null) {
                    progressPct = (st.progress() * 100).toInt()
                    stats = "${formatSpeed(st.downloadRate().toLong())}  •  ${st.numPeers()} مصدر  •  اتحمّل $progressPct٪"
                }
                val (ready, avail) = withContext(Dispatchers.Default) {
                    val r = stream.subtitles.filter { stream.subtitleReady(it) }.map { it.file }
                    val first = stream.firstPiece; val last = stream.lastPiece
                    val buckets = 120
                    val a = BooleanArray(buckets) { b ->
                        val p = first + ((last - first).toLong() * b / (buckets - 1)).toInt()
                        stream.handle.isValid && stream.handle.havePiece(p)
                    }
                    r to a
                }
                if (ready != torrentSubs) torrentSubs = ready
                availability = avail
            }
            delay(500)
        }
    }

    // Controls hide themselves after a few seconds of playback.
    LaunchedEffect(controls, playing, touchTick, sheet) {
        if (controls && playing && sheet == Sheet.None) {
            delay(3500); controls = false
        }
    }
    LaunchedEffect(message) { if (message != null) { delay(3000); message = null } }
    LaunchedEffect(hint) { if (hint != null) { delay(900); hint = null } }

    // Picture-in-picture
    DisposableEffect(activity) {
        val l = Consumer<PictureInPictureModeChangedInfo> { inPip = it.isInPictureInPictureMode }
        activity?.addOnPictureInPictureModeChangedListener(l)
        onDispose { activity?.removeOnPictureInPictureModeChangedListener(l) }
    }
    fun enterPip() {
        activity ?: return
        runCatching {
            activity.enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build())
        }.onFailure { message = "الجهاز ده مش بيدعم صورة جوه صورة" }
    }

    // ── Small vs full screen ──
    val tablet = isTablet()
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var manualFull by remember { mutableStateOf(false) }
    val full = inPip || manualFull || (isLandscape && !tablet)
    var lockedUntil by remember { mutableStateOf<String?>(null) }

    fun goFull(on: Boolean) {
        if (tablet) { manualFull = on; return }
        activity ?: return
        if (on) {
            // Full screen by button: stay landscape (either side) however the phone tilts,
            // until the user shrinks it with the button or Back.
            manualFull = true
            lockedUntil = null
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            manualFull = false
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            lockedUntil = "portrait"
        }
    }

    DisposableEffect(lockedUntil) {
        val target = lockedUntil
        val listener = if (activity != null && target != null) object : OrientationEventListener(activity) {
            override fun onOrientationChanged(angle: Int) {
                if (angle == ORIENTATION_UNKNOWN) return
                val portrait = angle < 25 || angle > 335
                val landscape = angle in 65..115 || angle in 245..295
                if ((target == "portrait" && portrait) || (target == "landscape" && landscape)) {
                    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    lockedUntil = null
                }
            }
        }.also { it.enable() } else null
        onDispose { listener?.disable() }
    }

    DisposableEffect(full) {
        val window = activity?.window
        if (window != null) {
            val c = WindowCompat.getInsetsController(window, window.decorView)
            if (full) {
                c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(WindowInsetsCompat.Type.systemBars())
            } else c.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { }
    }
    // Restore the system brightness when leaving.
    DisposableEffect(Unit) {
        onDispose {
            activity?.window?.let { w ->
                w.attributes = w.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
            }
        }
    }

    BackHandler(enabled = full && !inPip) { goFull(false) }
    BackHandler(enabled = sheet != Sheet.None) { sheet = Sheet.None }

    // ── Pieces of UI ──
    val subColor = if (Settings.subColor(context) == "yellow") android.graphics.Color.rgb(255, 221, 87) else android.graphics.Color.WHITE
    val subBg = if (Settings.subBackground(context)) 0x8C000000.toInt() else android.graphics.Color.TRANSPARENT
    val naskhTypeface = remember { runCatching { ResourcesCompat.getFont(context, R.font.naskh) }.getOrNull() }

    val video: @Composable (Modifier) -> Unit = { mod ->
        Box(mod.background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        keepScreenOn = true
                        setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                        subtitleView?.setApplyEmbeddedFontSizes(false)
                        subtitleView?.setApplyEmbeddedStyles(false)
                    }
                },
                update = { view ->
                    view.player = player
                    view.subtitleView?.apply {
                        setStyle(CaptionStyleCompat(subColor, subBg, android.graphics.Color.TRANSPARENT,
                            CaptionStyleCompat.EDGE_TYPE_OUTLINE, android.graphics.Color.BLACK, naskhTypeface))
                        setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * textScale * (if (full) 1f else 1.15f))
                        setBottomPaddingFraction(if (controls && !inPip) 0.16f else 0.06f)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (!inPip) VideoOverlay(
                title = source.title,
                full = full,
                controls = controls,
                locked = locked,
                playing = playing,
                buffering = buffering,
                smooth = smooth,
                position = position,
                duration = duration,
                availability = availability,
                hint = hint,
                onToggleControls = { controls = !controls; touchTick++ },
                onTouch = { touchTick++ },
                onPlayPause = { if (player.isPlaying) player.pause() else { if (player.playbackState == Player.STATE_ENDED) { if (isTx()) txBase = 0 else player.seekTo(0) }; player.play() }; touchTick++ },
                onSeekBy = { d ->
                    val target = (absPos(player) + d).coerceIn(0, maxOf(0, absDur(player)))
                    if (isTx()) txBase = target else player.seekTo(target)
                    hint = if (d > 0) "+10 ثواني" else "-10 ثواني"
                    touchTick++
                },
                onSeekTo = { if (isTx()) txBase = it else player.seekTo(it); touchTick++ },
                onVolume = { delta ->
                    val am = context.getSystemService(AudioManager::class.java)
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val next = (cur + delta).coerceIn(0, max)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                    hint = "الصوت ${next * 100 / max}٪"
                },
                onBrightness = { delta ->
                    activity?.window?.let { w ->
                        val now = w.attributes.screenBrightness.let { if (it < 0) 0.5f else it }
                        val next = (now + delta).coerceIn(0.02f, 1f)
                        w.attributes = w.attributes.apply { screenBrightness = next }
                        hint = "الإضاءة ${(next * 100).toInt()}٪"
                    }
                },
                onLock = { locked = !locked; controls = true; touchTick++ },
                onPip = { enterPip() },
                onFull = { goFull(!full) },
                onBack = { if (full) goFull(false) else onBack() },
                onSheet = { sheet = it; touchTick++ },
                qualityLabel = if (tx) "توفير\u00A0${profile}p" else versions.getOrNull(currentVersion)?.label,
                speed = speed,
            )
            message?.let {
                Text(
                    it, color = Ivory, fontSize = 14.sp,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 56.dp)
                        .background(Color(0xE62A0C11), RoundedCornerShape(12.dp))
                        .border(1.dp, Accent, RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }

    val details: @Composable (Modifier) -> Unit = { mod ->
        Column(mod.verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                source.title, fontFamily = Ruqaa, fontSize = 24.sp, lineHeight = 32.sp, color = Ivory, maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
            )
            if (live) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Rounded.Download, null, tint = Accent, modifier = Modifier.size(18.dp))
                    Text(stats, color = Muted, fontSize = 14.sp)
                }
                if (buffering) Text(if (smooth) "وضع سلس: بيحمّل جزء كبير قدام…" else "بيجهّز الجزء الجاي…", color = Accent, fontSize = 13.sp)
            }
            if (hasArabicAudio) Text(
                "🎙️ فيه صوت عربي" + if (Settings.arabicAudio(context)) " — شغال" else " — اختاره من زرار الترجمة ← الصوت",
                color = Accent, fontSize = 14.sp,
                modifier = Modifier.border(1.dp, Accent, RoundedCornerShape(10.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
            )
            if (tx && heavyCodec) {
                Column(
                    Modifier.fillMaxWidth().background(Card, RoundedCornerShape(12.dp)).border(1.dp, Accent, RoundedCornerShape(12.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("النسخة دي HEVC (x265)", fontFamily = Ruqaa, fontSize = 18.sp, color = Accent)
                    Text("السيرفر مش هيلاحق يصغّرها فهتقطّع. نسخة x264 (والأحسن 720p) هتشتغل سلسة.", color = Ivory, fontSize = 14.sp)
                    Button(onClick = { onSearchVersion(x264Query(source.title.ifBlank { source.fileName })) }, shape = RoundedCornerShape(12.dp)) {
                        Text("دوّر على نسخة x264")
                    }
                }
            }
            Ornament()
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (live || versions.size > 1) PillButton(
                    Icons.Rounded.HighQuality,
                    if (tx) "توفير ${profile}p" else "الجودة ${versions.getOrNull(currentVersion)?.label?.substringBefore(" ") ?: ""}",
                    active = tx,
                ) { sheet = Sheet.Quality }
                PillButton(Icons.Rounded.ClosedCaption, if (subsOff) "الترجمة: مقفولة" else "الترجمة", active = !subsOff && allSubs.isNotEmpty()) { sheet = Sheet.Subs }
                PillButton(Icons.Rounded.Language, "ترجمات من النت") { sheet = Sheet.Online }
                PillButton(Icons.Rounded.Speed, String.format(Locale.US, "%.2gx", speed)) { sheet = Sheet.Speed }
                if (live) PillButton(Icons.Rounded.SlowMotionVideo, "سلس", active = smooth) {
                    lastPos = absPos(player)
                    if (isTx()) txBase = lastPos
                    smooth = !smooth
                    message = if (smooth) "وضع التشغيل السلس شغال" else "رجع للوضع العادي"
                }
                PillButton(Icons.Rounded.PictureInPictureAlt, "صورة جوه صورة") { enterPip() }
                PillButton(Icons.Rounded.Fullscreen, "ملء الشاشة") { goFull(true) }
            }
            if (versions.size > 1 || live) {
                Column(
                    Modifier.fillMaxWidth().background(Card, RoundedCornerShape(12.dp)).border(1.dp, Line, RoundedCornerShape(12.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("الجودات المتاحة", fontFamily = Ruqaa, fontSize = 18.sp)
                        TextButton(onClick = { sheet = Sheet.Quality }) { Text("أضف نسخة", color = Accent, fontSize = 13.sp) }
                    }
                    versions.forEachIndexed { i, v ->
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = i != currentVersion) { onSwitchVersion(i, absPos(player)) }.padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(v.label.substringBefore(" ") + if (i == currentVersion) " — النسخة الحالية" else "", color = if (i == currentVersion) Accent else Ivory, fontSize = 15.sp)
                            Text(v.label.substringAfter("(", "").removeSuffix(")").substringAfter("• "), color = Muted, fontSize = 14.sp)
                        }
                    }
                }
            }
            Text("اضغط مرتين على الجنب للتقديم والترجيع 10 ثواني • اسحب على اليمين للصوت وعلى الشمال للإضاءة", color = Muted, fontSize = 12.sp)
        }
    }

    Box(Modifier.fillMaxSize().background(if (full) Color.Black else Bg)) {
        when {
            full -> video(Modifier.fillMaxSize())
            tablet && isLandscape -> Row(Modifier.fillMaxSize().systemBarsPadding()) {
                Column(Modifier.weight(1.7f).fillMaxHeight().padding(16.dp), verticalArrangement = Arrangement.Center) {
                    video(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(14.dp)))
                }
                details(Modifier.weight(1f).fillMaxHeight())
            }
            else -> Column(Modifier.fillMaxSize().statusBarsPadding()) {
                video(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                details(Modifier.fillMaxWidth().weight(1f))
            }
        }
    }

    // ── Sheets ──
    if (sheet == Sheet.Online) {
        OnlineSubsDialog(
            videoName = source.fileName,
            subsDir = subsDir,
            hash = hashOf,
            onPicked = { f ->
                sheet = Sheet.None
                extraSubs += f; preferredSub = f; subsOff = false
                message = "اتضافت الترجمة"
            },
            onDismiss = { sheet = Sheet.None },
        )
    }
    if (sheet == Sheet.Quality || sheet == Sheet.Subs || sheet == Sheet.Speed) {
        ModalBottomSheet(onDismissRequest = { sheet = Sheet.None }, containerColor = Bg, contentColor = Ivory) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
                when (sheet) {
                    Sheet.Speed -> {
                        SectionTitle("سرعة التشغيل")
                        Spacer(Modifier.height(8.dp))
                        listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f).forEach { s ->
                            SheetRow(String.format(Locale.US, "%sx", if (s == 1f) "1.0" else s.toString()) + if (s == 1f) "  (عادي)" else "", selected = s == speed) {
                                speed = s; player.setPlaybackSpeed(s); sheet = Sheet.None
                            }
                        }
                    }
                    Sheet.Subs -> {
                        SectionTitle("الترجمة")
                        Spacer(Modifier.height(6.dp))
                        SheetRow("بدون ترجمة", selected = subsOff) { subsOff = true; sheet = Sheet.None }
                        textTracks.forEach { t ->
                            SheetRow(t.label, selected = !subsOff && t.selected) {
                                subsOff = false
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                    .setOverrideForType(TrackSelectionOverride(t.group!!.mediaTrackGroup, t.index))
                                    .build()
                                sheet = Sheet.None
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PillButton(Icons.Rounded.Language, "من النت") { sheet = Sheet.Online }
                            PillButton(Icons.Rounded.FolderOpen, "من الموبايل") { sheet = Sheet.None; subPicker.launch(arrayOf("*/*")) }
                        }
                        Spacer(Modifier.height(14.dp))
                        Text("حجم الخط", color = Muted)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            PillButton(Icons.Rounded.Remove, "أصغر") { textScale = (textScale - 0.15f).coerceAtLeast(0.6f) }
                            Text("${(textScale * 100).toInt()}٪", fontSize = 16.sp)
                            PillButton(Icons.Rounded.Add, "أكبر") { textScale = (textScale + 0.15f).coerceAtMost(2.2f) }
                        }
                        Spacer(Modifier.height(14.dp))
                        Text("توقيت الترجمة (لو مش ظابطة مع الكلام)", color = Muted)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            PillButton(Icons.Rounded.Remove, "أبدر ½ ثانية") { subOffset -= 500 }
                            Text(String.format(Locale.US, "%+.1f ث", subOffset / 1000.0), fontSize = 16.sp)
                            PillButton(Icons.Rounded.Add, "أتأخر ½ ثانية") { subOffset += 500 }
                        }
                        if (tx && txAudios.size > 1) {
                            Spacer(Modifier.height(16.dp))
                            SectionTitle("الصوت")
                            txAudios.forEach { a ->
                                val name = when {
                                    a.isArabic -> "عربي 🎙️"
                                    a.lang.isNotBlank() -> Locale.forLanguageTag(a.lang).getDisplayLanguage(Locale("ar")).ifBlank { a.lang }
                                    else -> "صوت ${a.index + 1}"
                                } + (if (a.title.isNotBlank()) " — ${a.title}" else "")
                                SheetRow(name, selected = txAudio == a.index) {
                                    txBase = absPos(player)
                                    txAudio = a.index
                                    sheet = Sheet.None
                                }
                            }
                        } else if (audioTracks.size > 1) {
                            Spacer(Modifier.height(16.dp))
                            SectionTitle("الصوت")
                            audioTracks.forEach { t ->
                                SheetRow(t.label, selected = t.selected) {
                                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                        .setOverrideForType(TrackSelectionOverride(t.group!!.mediaTrackGroup, t.index))
                                        .build()
                                    sheet = Sheet.None
                                }
                            }
                        }
                    }
                    Sheet.Quality -> if (shrinkable) {
                        SectionTitle("توفير الباقة")
                        Text("السيرفر بيصغّر الفيديو قبل ما يبعتهولك", color = Muted, fontSize = 13.sp)
                        Spacer(Modifier.height(6.dp))
                        listOf("orig" to "الأصلية — بتسحب كتير", "480" to "موفّر 480p — حوالي 300 ميجا/ساعة", "360" to "موفّر جداً 360p — حوالي 150 ميجا/ساعة").forEach { (p, label) ->
                            SheetRow(label, selected = (if (saverOk) profile else "orig") == p) {
                                val at = absPos(player)
                                saverOk = true
                                autoDowned = false
                                if (p != "orig") txBase = at else lastPos = at
                                profile = p
                                Settings.setSaverProfile(context, p)
                                sheet = Sheet.None
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        SectionTitle("📦 جهّزلي")
                        Text("السيرفر يضغطه على مهله بأحسن ضغط (حوالي نص الحجم)، ويبعتلك إشعار لما يجهز — تلاقيه في «التحميلات»", color = Muted, fontSize = 13.sp)
                        listOf("480" to "جهّزه 480p — حوالي 200 ميجا/ساعة", "360" to "جهّزه 360p — حوالي 120 ميجا/ساعة", "720" to "جهّزه 720p — حوالي 450 ميجا/ساعة").forEach { (p, label) ->
                            SheetRow(label, selected = false) {
                                sheet = Sheet.None
                                prepScope.launch {
                                    message = runCatching {
                                        if (server != null) PrepApi.addTorrent(server.hash, server.file.id, source.title, p, txAudio)
                                        else PrepApi.addWeb(web!!.url, web.headers, source.title, p, txAudio)
                                        "📦 اتضاف لـ «جهّزلي» — هيبعتلك إشعار لما يخلص"
                                    }.getOrElse { "معرفتش أضيفه: ${it.message}" }
                                }
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        HorizontalDivider(color = Line)
                        Spacer(Modifier.height(10.dp))
                        QualitySheetContent(
                            versions = versions, current = currentVersion,
                            onPick = { i -> sheet = Sheet.None; if (i != currentVersion) onSwitchVersion(i, absPos(player)) },
                            onAdd = { m -> sheet = Sheet.None; onAddVersion(m, absPos(player)) },
                        )
                    } else QualitySheetContent(
                        versions = versions,
                        current = currentVersion,
                        onPick = { i -> sheet = Sheet.None; if (i != currentVersion) onSwitchVersion(i, absPos(player)) },
                        onAdd = { m -> sheet = Sheet.None; onAddVersion(m, absPos(player)) },
                    )
                    else -> {}
                }
            }
        }
    }
}

// ───────────────────────── Overlay controls ─────────────────────────

@Composable
private fun VideoOverlay(
    title: String,
    full: Boolean,
    controls: Boolean,
    locked: Boolean,
    playing: Boolean,
    buffering: Boolean,
    smooth: Boolean,
    position: Long,
    duration: Long,
    availability: BooleanArray,
    hint: String?,
    onToggleControls: () -> Unit,
    onTouch: () -> Unit,
    onPlayPause: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onSeekTo: (Long) -> Unit,
    onVolume: (Int) -> Unit,
    onBrightness: (Float) -> Unit,
    onLock: () -> Unit,
    onPip: () -> Unit,
    onFull: () -> Unit,
    onBack: () -> Unit,
    onSheet: (Sheet) -> Unit,
    qualityLabel: String?,
    speed: Float,
) {
    // Gestures work on the physical screen sides, whatever the text direction.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(
            Modifier.fillMaxSize()
                .pointerInput(locked) {
                    detectTapGestures(
                        onTap = { onToggleControls() },
                        onDoubleTap = { o -> if (!locked) onSeekBy(if (o.x < size.width / 2) -10_000 else 10_000) },
                    )
                }
                .pointerInput(locked) {
                    if (locked) return@pointerInput
                    var right = false
                    var acc = 0f
                    detectVerticalDragGestures(
                        onDragStart = { o -> right = o.x > size.width / 2; acc = 0f; onTouch() },
                        onVerticalDrag = { _, dy ->
                            acc += -dy
                            val step = size.height / 16f
                            if (right) {
                                while (acc > step) { onVolume(1); acc -= step }
                                while (acc < -step) { onVolume(-1); acc += step }
                            } else {
                                onBrightness(-dy / size.height)
                            }
                        },
                    )
                }
        ) {
            if (buffering) CircularProgressIndicator(Modifier.align(Alignment.Center).size(46.dp), color = Accent, strokeWidth = 3.dp)

            hint?.let {
                Text(
                    it, color = Ivory, fontSize = 15.sp,
                    modifier = Modifier.align(Alignment.Center).padding(bottom = 110.dp)
                        .background(Color(0xCC000000), RoundedCornerShape(10.dp)).padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }

            AnimatedVisibility(controls && locked, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.CenterStart)) {
                IconCircle(Icons.Rounded.Lock, "فك القفل", Modifier.padding(16.dp), onClick = onLock)
            }

            AnimatedVisibility(controls && !locked, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(listOf(Color(0xB3000000), Color(0x33000000), Color(0x33000000), Color(0xCC000000)))
                    )
                ) {
                    // Top bar
                    Row(
                        Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconPlain(Icons.Rounded.KeyboardArrowDown, "رجوع", onClick = onBack)
                        if (LiveZap.active) {
                            IconPlain(Icons.Rounded.SkipPrevious, "القناة اللي قبلها") { LiveZap.zap(-1) }
                            IconPlain(Icons.Rounded.SkipNext, "القناة اللي بعدها") { LiveZap.zap(1) }
                        }
                        Text(
                            title, color = Ivory, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                        )
                        if (full) {
                            IconPlain(Icons.Rounded.HighQuality, "الجودة") { onSheet(Sheet.Quality) }
                            IconPlain(Icons.Rounded.ClosedCaption, "الترجمة") { onSheet(Sheet.Subs) }
                            IconPlain(Icons.Rounded.Speed, "السرعة") { onSheet(Sheet.Speed) }
                        }
                        IconPlain(Icons.Rounded.LockOpen, "قفل الشاشة", onClick = onLock)
                        IconPlain(Icons.Rounded.PictureInPictureAlt, "صورة جوه صورة", onClick = onPip)
                    }
                    // Center
                    Row(
                        Modifier.align(Alignment.Center),
                        horizontalArrangement = Arrangement.spacedBy(if (full) 56.dp else 34.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconPlain(Icons.Rounded.Replay10, "رجوع 10 ثواني", size = 34.dp) { onSeekBy(-10_000) }
                        Box(
                            Modifier.size(if (full) 72.dp else 62.dp).clip(CircleShape)
                                .background(Color(0x66000000)).border(1.5.dp, Accent, CircleShape)
                                .clickable(onClick = onPlayPause),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                if (playing) "إيقاف مؤقت" else "تشغيل", tint = Accent, modifier = Modifier.size(36.dp),
                            )
                        }
                        IconPlain(Icons.Rounded.Forward10, "تقديم 10 ثواني", size = 34.dp) { onSeekBy(10_000) }
                    }
                    // Bottom: time + seek bar + full screen
                    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${fmtTime(position)} / ${fmtTime(duration)}", color = Ivory, fontSize = 12.sp)
                            if (qualityLabel != null) Text(
                                "  " + qualityLabel.substringBefore(" "), color = Accent, fontSize = 12.sp,
                            )
                            if (speed != 1f) Text(String.format(Locale.US, "  %.2gx", speed), color = Accent, fontSize = 12.sp)
                            if (smooth) Text("  سلس", color = Accent, fontSize = 12.sp)
                            Spacer(Modifier.weight(1f))
                            IconPlain(if (full) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen, "ملء الشاشة", onClick = onFull)
                        }
                        SeekBar(position, duration, availability, onSeekTo, onTouch)
                    }
                }
            }
        }
    }
}

/** Where the seek preview pictures come from (set by the player for server-played videos). */
object SeekPreview {
    var url: ((Long) -> String)? = null
    /** 5-second bucket → picture, for this video. */
    val cache = java.util.concurrent.ConcurrentHashMap<Long, androidx.compose.ui.graphics.ImageBitmap>()

    suspend fun frame(ms: Long): androidx.compose.ui.graphics.ImageBitmap? {
        val make = url ?: return null
        val bucket = ms / 5000
        cache[bucket]?.let { return it }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val c = java.net.URL(make(bucket * 5000 + 2500)).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 5_000; c.readTimeout = 20_000
                c.setRequestProperty("Authorization", ServerApi.authHeader)
                try {
                    if (c.responseCode != 200) null
                    else c.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) }?.let {
                        DataMeter.add(c.contentLengthLong.coerceAtLeast(0))
                        val b = it.asImageBitmap(); cache[bucket] = b; b
                    }
                } finally { c.disconnect() }
            }.getOrNull()
        }
    }
}

@Composable
private fun SeekBar(position: Long, duration: Long, availability: BooleanArray, onSeekTo: (Long) -> Unit, onTouch: () -> Unit) {
    var dragFrac by remember { mutableStateOf<Float?>(null) }
    val frac = dragFrac ?: if (duration > 0) position.toFloat() / duration else 0f
    // The picture for where the finger is (asked for once the finger rests a moment).
    var preview by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    val dragMs = dragFrac?.let { (it * duration).toLong() }
    val bucket = dragMs?.div(5000)
    LaunchedEffect(bucket) {
        if (dragMs == null || SeekPreview.url == null) { preview = null; return@LaunchedEffect }
        SeekPreview.cache[bucket]?.let { preview = it; return@LaunchedEffect }
        kotlinx.coroutines.delay(350)
        SeekPreview.frame(dragMs)?.let { preview = it }
    }
    if (dragFrac != null) BoxWithConstraints(Modifier.fillMaxWidth().height(0.dp)) {
        val w = 150.dp
        val x = (maxWidth * frac - w / 2).coerceIn(0.dp, (maxWidth - w).coerceAtLeast(0.dp))
        Column(
            Modifier.offset(x = x, y = (-112).dp).width(w).clip(RoundedCornerShape(10.dp)).background(Color(0xCC000000))
                .border(1.dp, Accent, RoundedCornerShape(10.dp)),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.fillMaxWidth().height(84.dp), contentAlignment = Alignment.Center) {
                val pic = preview
                if (pic != null) androidx.compose.foundation.Image(pic, null, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                else if (SeekPreview.url != null) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Accent)
            }
            Text(fmtTime(dragMs ?: 0), color = Ivory, fontSize = 13.sp, modifier = Modifier.padding(vertical = 3.dp))
        }
    }
    Box(
        Modifier.fillMaxWidth().height(28.dp)
            .pointerInput(duration) {
                detectTapGestures { o -> if (duration > 0) onSeekTo((o.x / size.width * duration).toLong()) }
            }
            .pointerInput(duration) {
                detectHorizontalDragGestures(
                    onDragStart = { o -> dragFrac = (o.x / size.width).coerceIn(0f, 1f); onTouch() },
                    onHorizontalDrag = { c, _ -> dragFrac = (c.position.x / size.width).coerceIn(0f, 1f); onTouch() },
                    onDragEnd = { dragFrac?.let { if (duration > 0) onSeekTo((it * duration).toLong()) }; dragFrac = null },
                    onDragCancel = { dragFrac = null },
                )
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Canvas(Modifier.fillMaxWidth().height(14.dp)) {
            val y = size.height / 2
            val h = if (dragFrac != null) 6.dp.toPx() else 4.dp.toPx()
            drawRoundRect(Color(0x40FFFFFF), Offset(0f, y - h / 2), Size(size.width, h), CornerRadius(h))
            // Downloaded parts of the torrent
            if (availability.isNotEmpty()) {
                val bw = size.width / availability.size
                availability.forEachIndexed { i, ok ->
                    if (ok) drawRect(Color(0x80F7EBD8), Offset(i * bw, y - h / 2), Size(bw + 0.5f, h))
                }
            }
            drawRoundRect(Accent, Offset(0f, y - h / 2), Size(size.width * frac, h), CornerRadius(h))
            drawCircle(Accent, if (dragFrac != null) 9.dp.toPx() else 6.dp.toPx(), Offset(size.width * frac, y))
        }
    }
}

@Composable
private fun IconPlain(icon: ImageVector, desc: String, size: Dp = 24.dp, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(size + 20.dp)) {
        Icon(icon, desc, tint = Ivory, modifier = Modifier.size(size))
    }
}

@Composable
private fun IconCircle(icon: ImageVector, desc: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.size(48.dp).clip(CircleShape).background(Color(0x99000000)).border(1.dp, Accent, CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, desc, tint = Accent) }
}

@Composable
fun PillButton(icon: ImageVector, text: String, active: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.height(40.dp).clip(RoundedCornerShape(20.dp))
            .background(if (active) Accent else Card)
            .border(1.dp, if (active) Accent else Line, RoundedCornerShape(20.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, tint = if (active) OnAccent else Accent, modifier = Modifier.size(18.dp))
        Text(text, color = if (active) OnAccent else Ivory, fontSize = 14.sp)
    }
}

@Composable
private fun SheetRow(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(vertical = 12.dp, horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = if (selected) Accent else Ivory, fontSize = 16.sp, modifier = Modifier.weight(1f),
            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
        if (selected) Icon(Icons.Rounded.Check, null, tint = Accent)
    }
}

@Composable
private fun QualitySheetContent(versions: List<Version>, current: Int, onPick: (Int) -> Unit, onAdd: (String) -> Unit) {
    var link by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    SectionTitle("الجودة")
    Spacer(Modifier.height(6.dp))
    versions.forEachIndexed { i, v -> SheetRow(v.label, selected = i == current) { onPick(i) } }
    Spacer(Modifier.height(14.dp))
    Text("أضف نسخة بجودة تانية", fontFamily = Ruqaa, fontSize = 18.sp)
    Text("حط رابط ماجنت لنفس الفيلم بجودة مختلفة، والفيديو هيكمّل من نفس الدقيقة.", color = Muted, fontSize = 13.sp)
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = link, onValueChange = { link = it; error = null },
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text("magnet:?…") },
        textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
        isError = error != null, supportingText = error?.let { { Text(it) } },
        maxLines = 3, shape = RoundedCornerShape(12.dp),
    )
    Spacer(Modifier.height(8.dp))
    Button(onClick = {
        val m = findMagnet(link.trim())
        if (m == null) error = "ده مش رابط ماجنت صحيح" else onAdd(m)
    }, shape = RoundedCornerShape(12.dp)) { Text("أضف وشغّل") }
}

@Composable
private fun OnlineSubsDialog(videoName: String, subsDir: File, hash: () -> Pair<String, Long>?, onPicked: (File) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var hasKey by remember { mutableStateOf(Settings.subdlKey(context).isNotBlank() || Settings.osKey(context).isNotBlank()) }
    var keyInput by remember { mutableStateOf("") }
    var lang by remember { mutableStateOf("AR") }
    var results by remember { mutableStateOf<List<OnlineSub>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(hasKey, lang) {
        if (!hasKey) return@LaunchedEffect
        results = null; error = null
        try {
            results = OnlineSubs.search(context, videoName, lang, hash)
        } catch (_: OnlineSubs.NoKey) {
            hasKey = false
            error = "مفتاح SubDL مش شغال، حطه تاني"
        } catch (e: Exception) {
            error = "مفيش نت أو الموقع مش بيرد. جرّب تاني."
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ترجمات من النت") },
        text = {
            Column(Modifier.heightIn(max = 420.dp)) {
                if (!hasKey) {
                    Text("حط مفتاح SubDL مرة واحدة بس، وهيتحفظ على موبايلك.", color = Muted, fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = keyInput, onValueChange = { keyInput = it },
                        placeholder = { Text("subdl_…") }, singleLine = true,
                        textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                    )
                    error?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 13.sp) }
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = {
                        if (keyInput.isNotBlank()) { Settings.setSubdlKey(context, keyInput); hasKey = true }
                    }) { Text("احفظ المفتاح") }
                    return@Column
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("AR" to "عربي", "EN" to "إنجليزي", "AR,EN" to "الاتنين").forEach { (code, label) ->
                        FilterChip(selected = lang == code, onClick = { lang = code }, label = { Text(label) })
                    }
                }
                Spacer(Modifier.height(8.dp))
                when {
                    busy -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp)); Spacer(Modifier.width(10.dp)); Text("بينزّل الترجمة…")
                    }
                    error != null -> Text(error!!, color = Color(0xFFFF6B6B))
                    results == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp)); Spacer(Modifier.width(10.dp)); Text("بيدوّر…")
                    }
                    results!!.isEmpty() -> Text("ملقتش ترجمة للفيديو ده.", color = Muted)
                    else -> Column(Modifier.verticalScroll(rememberScrollState())) {
                        results!!.forEachIndexed { i, sub ->
                            Column(
                                Modifier.fillMaxWidth().clickable {
                                    busy = true
                                    scope.launch {
                                        try {
                                            onPicked(OnlineSubs.download(context, sub, subsDir))
                                        } catch (e: Exception) {
                                            error = "معرفتش أنزّل الترجمة دي، جرّب غيرها"
                                        }
                                        busy = false
                                    }
                                }.padding(vertical = 8.dp)
                            ) {
                                Text(
                                    (if (sub.exact) "🎯 " else if (i == 0) "⭐ " else "") + sub.releaseName,
                                    fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                                )
                                Text(
                                    (if (sub.language == "ar") "عربي" else if (sub.language == "en") "إنجليزي" else sub.language) +
                                        (if (sub.author.isNotBlank()) " • ${sub.author}" else "") + " • ${sub.source}" +
                                        (if (sub.exact) " • متظبطة على النسخة دي بالظبط" else ""),
                                    color = Muted, fontSize = 12.sp,
                                )
                            }
                            HorizontalDivider(color = Color(0xFF232A36))
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("إغلاق") } },
    )
}


/** "The.Odyssey.2026.1080p.BluRay.HEVC…" → "The Odyssey 2026 720p x264" (keeps S01E03 for episodes). */
internal fun x264Query(name: String): String {
    val n = name.replace(Regex("""\.(mkv|mp4|avi|m4v|ts|webm)$""", RegexOption.IGNORE_CASE), "").replace(Regex("[._]"), " ")
    val cut = Regex("""(?i)\b(2160p|1440p|1080p|720p|576p|480p|4k|uhd|x26[45]|h\.?26[45]|hevc|web-?(dl|rip)?|blu-?ray|brrip|bdrip|hdtv|10bit|hdr|remux)\b""").find(n)
    val base = (if (cut != null) n.substring(0, cut.range.first) else n).replace(Regex("""[\[\(\-\s]+$"""), "").replace(Regex("\\s+"), " ").trim()
    return "$base 720p x264"
}


/** The site's headers for a web video being played directly (Referer, User-Agent, Cookie). */
object PlayerHeaders {
    @Volatile var current: Map<String, String> = emptyMap()
}
