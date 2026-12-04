package com.ali.bath

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.view.OrientationEventListener
import android.view.View
import androidx.activity.compose.BackHandler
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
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
import kotlinx.coroutines.launch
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

private fun looksEnglish(f: File) =
    Regex("""(?i)(\ben\b|eng|english)""").containsMatchIn(f.nameWithoutExtension)

private fun langOf(f: File) = when {
    looksArabic(f) -> "ar"
    looksEnglish(f) -> "en"
    else -> null
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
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
    var preferredSub by remember { mutableStateOf<File?>(null) }
    var showOnline by remember { mutableStateOf(false) }
    val subsDir = File(stream?.dir ?: (source as PlaySource.Local).item.folder, "subs")
    var stats by remember { mutableStateOf(if (stream != null) "بيتصل بالمصادر…" else "") }
    var buffering by remember { mutableStateOf(true) }
    var showQuality by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    val librarySubs = (source as? PlaySource.Local)?.item?.subtitles.orEmpty()
    val allSubs = librarySubs + torrentSubs + extraSubs

    val subPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        val f = Library.importSubtitle(context, uri, subsDir)
        if (f != null) { extraSubs += f; preferredSub = f } else message = "معرفتش أفتح ملف الترجمة"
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
    LaunchedEffect(player, allSubs, preferredSub) {
        val chosen = preferredSub?.takeIf { it in allSubs }
            ?: allSubs.firstOrNull { looksArabic(it) } ?: allSubs.firstOrNull()
        // Arabic subtitles are often not UTF-8; convert copies so the text isn't garbled.
        val utf8Dir = File(context.cacheDir, "subs-utf8")
        val fixed = withContext(Dispatchers.IO) { allSubs.map { OnlineSubs.normalized(it, utf8Dir) } }
        val configs = allSubs.mapIndexed { i, f ->
            MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(fixed[i]))
                .setMimeType(subtitleMime(f))
                .setLabel(f.nameWithoutExtension)
                .setLanguage(langOf(f))
                .setSelectionFlags(if (f == chosen) C.SELECTION_FLAG_DEFAULT else 0)
                .build()
        }
        chosen?.let { c ->
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setPreferredTextLanguage(langOf(c) ?: "ar")
                .build()
        }
        val item = MediaItem.Builder().setUri(Uri.fromFile(source.video)).setSubtitleConfigurations(configs).build()
        val wasPlaying = player.playWhenReady || player.mediaItemCount == 0
        player.setMediaItem(item, lastPos)
        player.prepare()
        player.playWhenReady = wasPlaying
    }

    // Fetch an Arabic subtitle from the internet automatically if none came with the video.
    LaunchedEffect(source) {
        if (!Settings.autoSubs(context) || Settings.subdlKey(context).isBlank()) return@LaunchedEffect
        delay(2500)
        val existing = librarySubs + torrentSubs + extraSubs
        if (existing.any { looksArabic(it) }) return@LaunchedEffect
        runCatching {
            val best = OnlineSubs.search(context, source.video.name, "AR").firstOrNull() ?: return@runCatching
            val f = OnlineSubs.download(best, subsDir)
            extraSubs += f
            preferredSub = f
            message = "🌐 اتجابت ترجمة عربي من النت"
        }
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

    val playerChips: @Composable () -> Unit = {
        if (stream != null || versions.size > 1) {
            Chip("🎚 ${versions.getOrNull(currentVersion)?.label ?: "الجودة"}") { showQuality = true }
        }
        Chip("🌐 ترجمات من النت") { showOnline = true }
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

    // ── Small (portrait) vs full screen (landscape) ──
    val activity = context as? Activity
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val full = isLandscape
    // After a button press we lock the orientation until the phone is physically turned
    // the same way, then unlock so turning the phone works again.
    var lockedUntil by remember { mutableStateOf<String?>(null) }

    fun goFull(on: Boolean) {
        activity ?: return
        if (on) {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            lockedUntil = "landscape"
        } else {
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
            } else {
                c.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose { }
    }

    // In full screen, Back just shrinks the video (like YouTube).
    BackHandler(enabled = full) { goFull(false) }

    Column(
        Modifier.fillMaxSize().background(if (full) Color.Black else Bg)
            .then(if (full) Modifier else Modifier.statusBarsPadding())
    ) {
        Box(
            (if (full) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                .background(Color.Black)
        ) {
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
                    view.setFullscreenButtonState(full)
                    view.setFullscreenButtonClickListener { wantFull -> goFull(wantFull) }
                    view.subtitleView?.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * textScale)
                },
                modifier = Modifier.fillMaxSize(),
            )

            // In full screen the info and buttons float over the video while the controls show.
            if (full && stream != null && (controlsVisible || buffering)) {
                StatsBox(source.title, stats, buffering, smooth, Modifier.align(Alignment.TopStart).padding(12.dp))
            }
            if (full && controlsVisible) {
                Row(Modifier.align(Alignment.TopEnd).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    playerChips()
                }
            }
            message?.let {
                Text(
                    it, color = Color.White,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 70.dp)
                        .background(Color(0xCC000000), RoundedCornerShape(12.dp)).padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }

        // Small mode: details and buttons under the video, like YouTube.
        if (!full) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
                Text(
                    source.title, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                )
                if (stream != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(stats, color = Muted, fontSize = 13.sp)
                    if (buffering) Text(if (smooth) "وضع سلس: بيحمّل جزء كبير قدام…" else "بيجهّز الجزء الجاي…", color = Accent, fontSize = 13.sp)
                }
                Spacer(Modifier.height(14.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    playerChips()
                    Chip("⛶ ملء الشاشة") { goFull(true) }
                }
                Spacer(Modifier.height(18.dp))
                Text("💡 لف الموبايل بالعرض أو دوس ⛶ عشان يملا الشاشة.", color = Muted, fontSize = 12.sp)
            }
        }
    }

    if (showOnline) {
        OnlineSubsDialog(
            videoName = source.video.name,
            subsDir = subsDir,
            onPicked = { f ->
                showOnline = false
                extraSubs += f
                preferredSub = f
                message = "✅ اتضافت الترجمة"
            },
            onDismiss = { showOnline = false },
        )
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
private fun StatsBox(title: String, stats: String, buffering: Boolean, smooth: Boolean, modifier: Modifier) {
    Column(
        modifier.background(Color(0x99000000), RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            title, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 300.dp),
            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
        )
        Text(stats, color = Color(0xFFCCCCCC), fontSize = 12.sp)
        if (buffering) Text(if (smooth) "وضع سلس: بيحمّل جزء كبير قدام…" else "بيجهّز الجزء الجاي…", color = Accent, fontSize = 12.sp)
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


@Composable
private fun OnlineSubsDialog(videoName: String, subsDir: File, onPicked: (File) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var hasKey by remember { mutableStateOf(Settings.subdlKey(context).isNotBlank()) }
    var keyInput by remember { mutableStateOf("") }
    var lang by remember { mutableStateOf("AR") }
    var results by remember { mutableStateOf<List<OnlineSub>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(hasKey, lang) {
        if (!hasKey) return@LaunchedEffect
        results = null; error = null
        try {
            results = OnlineSubs.search(context, videoName, lang)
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
                                            onPicked(OnlineSubs.download(sub, subsDir))
                                        } catch (e: Exception) {
                                            error = "معرفتش أنزّل الترجمة دي، جرّب غيرها"
                                        }
                                        busy = false
                                    }
                                }.padding(vertical = 8.dp)
                            ) {
                                Text(
                                    (if (i == 0) "⭐ " else "") + sub.releaseName,
                                    fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                                )
                                Text(
                                    (if (sub.language == "ar") "عربي" else if (sub.language == "en") "إنجليزي" else sub.language) +
                                        (if (sub.author.isNotBlank()) " • ${sub.author}" else ""),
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
