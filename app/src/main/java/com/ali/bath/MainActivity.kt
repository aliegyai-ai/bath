package com.ali.bath

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.libtorrent4j.TorrentInfo
import java.util.Locale

private val Bg = Color(0xFF0B0E14)
private val Card = Color(0xFF151A23)
private val Accent = Color(0xFFFF8A3D)
private val Muted = Color(0xFF8A93A6)

/** Something the user handed us: a magnet link or a .torrent file. */
sealed interface Input {
    data class Magnet(val uri: String) : Input
    data class TorrentFile(val uri: Uri) : Input
}

sealed interface Screen {
    data object Home : Screen
    data class Loading(val message: String) : Screen
    data class Pick(val info: TorrentInfo, val files: List<VideoFile>) : Screen
    data class Playing(val stream: ActiveStream, val title: String) : Screen
    data class Failed(val message: String) : Screen
}

class MainActivity : ComponentActivity() {

    private val incoming = MutableStateFlow<Input?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TorrentEngine.init(applicationContext)
        handleIntent(intent)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(
                    colorScheme = darkColorScheme(
                        primary = Accent, background = Bg, surface = Card,
                        onPrimary = Color.Black, onBackground = Color.White, onSurface = Color.White,
                    )
                ) {
                    App(incoming, ::setFullscreen)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return
                incoming.value = if (data.scheme == "magnet") Input.Magnet(data.toString())
                else Input.TorrentFile(data)
            }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                findMagnet(text)?.let { incoming.value = Input.Magnet(it) }
            }
        }
    }

    private fun setFullscreen(on: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) TorrentEngine.stopAndWipe(null)
    }
}

fun findMagnet(text: String): String? =
    Regex("""magnet:\?[^\s"'<>]+""").find(text)?.value

@Composable
fun App(incoming: MutableStateFlow<Input?>, setFullscreen: (Boolean) -> Unit) {
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val pending by incoming.collectAsState()

    fun open(input: Input) {
        scope.launch {
            screen = Screen.Loading(
                if (input is Input.Magnet) "بيدوّر على مصادر ويجيب بيانات التورنت…" else "بيقرأ ملف التورنت…"
            )
            val info = withContext(Dispatchers.IO) {
                runCatching {
                    when (input) {
                        is Input.Magnet -> TorrentEngine.fetchMagnet(input.uri)
                        is Input.TorrentFile -> context.contentResolver.openInputStream(input.uri)
                            ?.use { TorrentEngine.parseTorrent(it.readBytes()) }
                    }
                }.getOrNull()
            }
            if (info == null) {
                screen = Screen.Failed("معرفتش أجيب بيانات التورنت. اتأكد من الرابط أو إن فيه ناس بتشاركه (Seeders) وجرّب تاني.")
                return@launch
            }
            val files = TorrentEngine.videoFiles(info)
            screen = when {
                files.isEmpty() -> Screen.Failed("التورنت ده مفيهوش ملف فيديو.")
                files.size == 1 -> startPlaying(info, files[0])
                else -> Screen.Pick(info, files)
            }
        }
    }

    LaunchedEffect(pending) {
        pending?.let {
            incoming.value = null
            (screen as? Screen.Playing)?.let { p -> TorrentEngine.stopAndWipe(p.stream) }
            setFullscreen(false)
            open(it)
        }
    }

    fun goHome() {
        (screen as? Screen.Playing)?.let { TorrentEngine.stopAndWipe(it.stream) }
        setFullscreen(false)
        screen = Screen.Home
    }

    Box(Modifier.fillMaxSize().background(Bg)) {
        when (val s = screen) {
            Screen.Home -> HomeScreen(onSubmit = ::open)
            is Screen.Loading -> {
                BackHandler { goHome() }
                LoadingScreen(s.message)
            }
            is Screen.Pick -> {
                BackHandler { goHome() }
                PickScreen(s.files) { file -> screen = startPlaying(s.info, file) }
            }
            is Screen.Playing -> {
                BackHandler { goHome() }
                LaunchedEffect(s) { setFullscreen(true) }
                PlayerScreen(s.stream, s.title, onError = {
                    TorrentEngine.stopAndWipe(s.stream)
                    setFullscreen(false)
                    screen = Screen.Failed(it)
                })
            }
            is Screen.Failed -> {
                BackHandler { goHome() }
                FailedScreen(s.message) { goHome() }
            }
        }
    }
}

private fun startPlaying(info: TorrentInfo, file: VideoFile): Screen =
    runCatching { Screen.Playing(TorrentEngine.start(info, file.index), file.name) }
        .getOrElse { Screen.Failed("حصلت مشكلة وهو بيبدأ التشغيل: ${it.message}") }

// ───────────────────────── Home ─────────────────────────

@Composable
fun HomeScreen(onSubmit: (Input) -> Unit) {
    val context = LocalContext.current
    var link by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { onSubmit(Input.TorrentFile(it)) }
    }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(84.dp).background(
                Brush.linearGradient(listOf(Accent, Color(0xFFFF5E62))), RoundedCornerShape(26.dp)
            ),
            contentAlignment = Alignment.Center,
        ) { Text("▶", fontSize = 36.sp, color = Color.White) }
        Spacer(Modifier.height(18.dp))
        Text("بث", fontSize = 34.sp, fontWeight = FontWeight.Bold)
        Text("اتفرّج على التورنت على طول من غير ما يتحفظ", color = Muted, fontSize = 15.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(32.dp))

        OutlinedTextField(
            value = link,
            onValueChange = { link = it; error = null },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("حط رابط الماجنت هنا (magnet:?…)", color = Muted) },
            textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
            maxLines = 3,
            shape = RoundedCornerShape(16.dp),
            isError = error != null,
            supportingText = error?.let { { Text(it) } },
        )
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                    link = findMagnet(text) ?: text
                    error = null
                },
                modifier = Modifier.weight(1f).height(52.dp),
                shape = RoundedCornerShape(14.dp),
            ) { Text("📋  لصق") }
            OutlinedButton(
                onClick = { picker.launch(arrayOf("application/x-bittorrent", "application/octet-stream", "*/*")) },
                modifier = Modifier.weight(1f).height(52.dp),
                shape = RoundedCornerShape(14.dp),
            ) { Text("📂  ملف تورنت") }
        }
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = {
                val magnet = findMagnet(link.trim())
                if (magnet == null) error = "ده مش رابط ماجنت صحيح" else onSubmit(Input.Magnet(magnet))
            },
            modifier = Modifier.fillMaxWidth().height(58.dp),
            shape = RoundedCornerShape(16.dp),
        ) { Text("شغّل ▶", fontSize = 18.sp, fontWeight = FontWeight.Bold) }

        Spacer(Modifier.height(28.dp))
        Text(
            "🔒 مفيش حاجة بتتحفظ على موبايلك — كل اللي بيتحمّل مؤقت وبيتمسح أول ما تقفل الفيديو.",
            color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center,
        )
    }
}

// ───────────────────────── Loading / errors / file picker ─────────────────────────

@Composable
fun LoadingScreen(message: String) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator(color = Accent)
        Spacer(Modifier.height(20.dp))
        Text(message, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text("ممكن ياخد لحد دقيقة حسب عدد الناس اللي بتشاركه", color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center)
    }
}

@Composable
fun FailedScreen(message: String, onBack: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("⚠️", fontSize = 42.sp)
        Spacer(Modifier.height(12.dp))
        Text(message, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        Button(onClick = onBack, shape = RoundedCornerShape(14.dp)) { Text("رجوع") }
    }
}

@Composable
fun PickScreen(files: List<VideoFile>, onPick: (VideoFile) -> Unit) {
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(20.dp)) {
        Text("اختار الفيديو", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("التورنت فيه أكتر من فيديو", color = Muted)
        Spacer(Modifier.height(16.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(files) { f ->
                Row(
                    Modifier.fillMaxWidth()
                        .background(Card, RoundedCornerShape(14.dp))
                        .border(1.dp, Color(0xFF232A36), RoundedCornerShape(14.dp))
                        .clickable { onPick(f) }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("▶", color = Accent, fontSize = 20.sp)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            f.name, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                        )
                        Text(formatSize(f.size), color = Muted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

// ───────────────────────── Player ─────────────────────────

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(stream: ActiveStream, title: String, onError: (String) -> Unit) {
    val context = LocalContext.current
    val player = remember(stream) {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 120_000, 1_500, 3_000)
            .build()
        ExoPlayer.Builder(context).setLoadControl(loadControl).build().apply {
            val source = ProgressiveMediaSource.Factory(TorrentDataSource.Factory(stream))
                .createMediaSource(MediaItem.fromUri(Uri.fromFile(stream.file)))
            setMediaSource(source)
            prepare()
            playWhenReady = true
        }
    }
    var stats by remember { mutableStateOf("بيتصل بالمصادر…") }
    var buffering by remember { mutableStateOf(true) }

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

    LaunchedEffect(stream) {
        while (true) {
            runCatching {
                val st = stream.handle.status()
                val have = (stream.firstPiece..stream.lastPiece).count { stream.handle.havePiece(it) }
                val total = stream.lastPiece - stream.firstPiece + 1
                stats = "⬇ ${formatSpeed(st.downloadRate().toLong())}  •  ${st.numPeers()} مصدر  •  اتحمّل ${have * 100 / total}٪"
            }
            delay(1000)
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    keepScreenOn = true
                    setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        Column(
            Modifier.align(Alignment.TopStart).padding(16.dp)
                .background(Color(0x99000000), RoundedCornerShape(10.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Text(
                title, color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 360.dp),
                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
            )
            Text(stats, color = Color(0xFFCCCCCC), fontSize = 12.sp)
            if (buffering) Text("بيجهّز الجزء الجاي…", color = Accent, fontSize = 12.sp)
        }
    }
}

// ───────────────────────── helpers ─────────────────────────

fun formatSize(bytes: Long): String {
    val gb = bytes / 1_073_741_824.0
    return if (gb >= 1) String.format(Locale.US, "%.2f جيجا", gb)
    else String.format(Locale.US, "%.0f ميجا", bytes / 1_048_576.0)
}

fun formatSpeed(bytesPerSec: Long): String {
    val mb = bytesPerSec / 1_048_576.0
    return if (mb >= 1) String.format(Locale.US, "%.1f م.ب/ث", mb)
    else String.format(Locale.US, "%.0f ك.ب/ث", bytesPerSec / 1024.0)
}
