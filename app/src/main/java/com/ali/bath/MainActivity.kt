package com.ali.bath

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.libtorrent4j.TorrentInfo
import java.util.Locale

val Bg = Color(0xFF0B0E14)
val Card = Color(0xFF151A23)
val Accent = Color(0xFFFF8A3D)
val Muted = Color(0xFF8A93A6)

/** Something the user handed us: a magnet link or a .torrent file. */
sealed interface Input {
    data class Magnet(val uri: String) : Input
    data class TorrentFile(val uri: Uri) : Input
}

sealed interface Screen {
    data object Home : Screen
    data object Library : Screen
    data class Loading(val message: String) : Screen
    data class Pick(val input: Input, val files: List<TorrentFileEntry>) : Screen
    data class Playing(
        val source: PlaySource,
        val versions: List<Version>,
        val current: Int,
        val startPositionMs: Long = 0,
    ) : Screen
    data class Failed(val message: String) : Screen
}

class MainActivity : ComponentActivity() {

    private val incoming = MutableStateFlow<Input?>(null)
    private val openLibrary = MutableStateFlow(false)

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
                    App(incoming, openLibrary, ::setFullscreen)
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
        if (intent.getBooleanExtra(DownloadService.EXTRA_OPEN_LIBRARY, false)) {
            openLibrary.value = true
            return
        }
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
        if (isFinishing) TorrentEngine.wipeAllUnfinished()
    }
}

fun findMagnet(text: String): String? =
    Regex("""magnet:\?[^\s"'<>]+""").find(text)?.value

private fun versionLabel(f: TorrentFileEntry, all: List<TorrentFileEntry>): String {
    val q = f.quality ?: "الأصلية"
    val sameQ = all.count { (it.quality ?: "الأصلية") == q }
    return if (sameQ > 1) "$q • ${formatSize(f.size)}" else "$q (${formatSize(f.size)})"
}

@Composable
fun App(incoming: MutableStateFlow<Input?>, openLibrary: MutableStateFlow<Boolean>, setFullscreen: (Boolean) -> Unit) {
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    var askClose by remember { mutableStateOf<ActiveStream?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val pending by incoming.collectAsState()
    val wantLibrary by openLibrary.collectAsState()
    val infoCache = remember { mutableMapOf<Input, TorrentInfo>() }

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_LONG).show()

    suspend fun loadInfo(input: Input): TorrentInfo? {
        infoCache[input]?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                when (input) {
                    is Input.Magnet -> TorrentEngine.fetchMagnet(input.uri)
                    is Input.TorrentFile -> context.contentResolver.openInputStream(input.uri)
                        ?.use { TorrentEngine.parseTorrent(it.readBytes()) }
                }
            }.getOrNull()
        }?.also { infoCache[input] = it }
    }

    fun play(info: TorrentInfo, fileIndex: Int, versions: List<Version>, current: Int, pos: Long): Screen =
        runCatching {
            Screen.Playing(PlaySource.Torrent(TorrentEngine.start(info, fileIndex)), versions, current, pos)
        }.getOrElse { Screen.Failed("حصلت مشكلة وهو بيبدأ التشغيل: ${it.message}") }

    /** Versions offered by a torrent: one per video file, best quality first. */
    fun versionsOf(input: Input, files: List<TorrentFileEntry>) =
        files.map { Version(versionLabel(it, files), input, it.index) }

    fun open(input: Input) {
        scope.launch {
            screen = Screen.Loading(
                if (input is Input.Magnet) "بيدوّر على مصادر ويجيب بيانات التورنت…" else "بيقرأ ملف التورنت…"
            )
            val info = loadInfo(input)
            if (info == null) {
                screen = Screen.Failed("معرفتش أجيب بيانات التورنت. اتأكد من الرابط أو إن فيه ناس بتشاركه (Seeders) وجرّب تاني.")
                return@launch
            }
            val files = TorrentEngine.videoFiles(info)
            screen = when {
                files.isEmpty() -> Screen.Failed("التورنت ده مفيهوش ملف فيديو.")
                files.size == 1 -> play(info, files[0].index, versionsOf(input, files), 0, 0)
                else -> Screen.Pick(input, files)
            }
        }
    }

    fun stopCurrent() {
        (screen as? Screen.Playing)?.let { p -> (p.source as? PlaySource.Torrent)?.let { TorrentEngine.stopAndWipe(it.stream) } }
    }

    /** Switches to another quality, continuing from [pos]. */
    fun switchTo(versions: List<Version>, index: Int, pos: Long) {
        val v = versions[index]
        stopCurrent()
        scope.launch {
            screen = Screen.Loading("بيجهّز جودة ${v.label}…")
            val info = loadInfo(v.input)
            if (info == null) {
                screen = Screen.Failed("معرفتش أجيب النسخة دي.")
                return@launch
            }
            val fileIndex = v.fileIndex ?: TorrentEngine.videoFiles(info).firstOrNull()?.index
            screen = if (fileIndex == null) Screen.Failed("النسخة دي مفيهاش فيديو.")
            else play(info, fileIndex, versions, index, pos)
        }
    }

    fun addVersion(current: Screen.Playing, magnet: String, pos: Long) {
        val input = Input.Magnet(magnet)
        scope.launch {
            val playing = current
            stopCurrent()
            screen = Screen.Loading("بيجيب النسخة الجديدة…")
            val info = loadInfo(input)
            val files = info?.let { TorrentEngine.videoFiles(it) }.orEmpty()
            if (info == null || files.isEmpty()) {
                toast("معرفتش أجيب النسخة دي، رجعتلك للنسخة اللي كنت بتتفرج عليها")
                switchTo(playing.versions, playing.current, pos)
                return@launch
            }
            val newVersions = (playing.versions + versionsOf(input, files))
                .sortedByDescending { qualityRank(qualityOf(it.label)) }
            val idx = newVersions.indexOfFirst { it.input == input && it.fileIndex == files[0].index }
            screen = play(info, files[0].index, newVersions, idx, pos)
        }
    }

    fun goHome(to: Screen = Screen.Home) {
        stopCurrent()
        setFullscreen(false)
        screen = to
    }

    /** Leaving the player: save if finished, otherwise ask. */
    fun closePlayer(p: Screen.Playing) {
        val src = p.source
        if (src is PlaySource.Local) {
            goHome(Screen.Library); return
        }
        val stream = (src as PlaySource.Torrent).stream
        if (stream.isComplete()) {
            setFullscreen(false)
            screen = Screen.Loading("بيحفظ الفيديو في مكتبتي…")
            scope.launch {
                val saved = withContext(Dispatchers.IO) { TorrentEngine.moveToLibrary(stream) }
                toast(if (saved != null) "اتحفظ في مكتبتي ✅" else "معرفتش أحفظ الفيديو")
                screen = Screen.Home
            }
        } else {
            askClose = stream
        }
    }

    LaunchedEffect(pending) {
        pending?.let {
            incoming.value = null
            goHome()
            open(it)
        }
    }
    LaunchedEffect(wantLibrary) {
        if (wantLibrary) {
            openLibrary.value = false
            goHome(Screen.Library)
        }
    }

    Box(Modifier.fillMaxSize().background(Bg)) {
        when (val s = screen) {
            Screen.Home -> HomeScreen(onSubmit = ::open, onLibrary = { screen = Screen.Library })
            Screen.Library -> {
                BackHandler { screen = Screen.Home }
                LibraryScreen(
                    onBack = { screen = Screen.Home },
                    onPlay = { item ->
                        screen = Screen.Playing(PlaySource.Local(item), listOf(Version("الأصلية", Input.Magnet(""), null)), 0)
                    },
                )
            }
            is Screen.Loading -> {
                BackHandler { goHome() }
                LoadingScreen(s.message)
            }
            is Screen.Pick -> {
                BackHandler { goHome() }
                PickScreen(s.files) { file ->
                    val info = infoCache[s.input] ?: return@PickScreen
                    val versions = versionsOf(s.input, s.files)
                    screen = play(info, file.index, versions, versions.indexOfFirst { it.fileIndex == file.index }, 0)
                }
            }
            is Screen.Playing -> {
                BackHandler { closePlayer(s) }
                LaunchedEffect(Unit) { (context as? android.app.Activity)?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
                key(s) {
                    PlayerScreen(
                        source = s.source,
                        versions = s.versions,
                        currentVersion = s.current,
                        startPositionMs = s.startPositionMs,
                        onSwitchVersion = { i, pos -> switchTo(s.versions, i, pos) },
                        onAddVersion = { m, pos -> addVersion(s, m, pos) },
                        onError = {
                            stopCurrent()
                            setFullscreen(false)
                            screen = Screen.Failed(it)
                        },
                        pausedByDialog = askClose != null,
                    )
                }
            }
            is Screen.Failed -> {
                BackHandler { goHome() }
                FailedScreen(s.message) { goHome() }
            }
        }
    }

    askClose?.let { stream ->
        val pct = ((stream.status()?.progress() ?: 0f) * 100).toInt()
        AlertDialog(
            onDismissRequest = { askClose = null },
            title = { Text("الفيديو لسه مكملش ($pct٪)") },
            text = { Text("تحب تكمّل تحميله في الخلفية وتحفظه في «مكتبتي»؟ هيكمّل حتى لو قفلت التطبيق، وهيوصلك إشعار لما يخلص.") },
            confirmButton = {
                TextButton(onClick = {
                    askClose = null
                    if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    TorrentEngine.sendToBackground(stream)
                    DownloadService.start(context)
                    setFullscreen(false)
                    screen = Screen.Home
                    toast("بيكمّل التحميل في الخلفية — هتلاقيه في مكتبتي")
                }) { Text("كمّل واحفظ") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { askClose = null }) { Text("رجوع للفيديو") }
                    TextButton(onClick = {
                        askClose = null
                        goHome()
                    }) { Text("امسحه", color = Color(0xFFFF6B6B)) }
                }
            },
        )
    }
}

// ───────────────────────── Home ─────────────────────────

@Composable
fun HomeScreen(onSubmit: (Input) -> Unit, onLibrary: () -> Unit) {
    val context = LocalContext.current
    var link by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val bg by TorrentEngine.background.collectAsState()
    var showSettings by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { onSubmit(Input.TorrentFile(it)) }
    }
    if (showSettings) SettingsDialog { showSettings = false }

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

        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = onLibrary,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(14.dp),
        ) {
            Text(if (bg.isEmpty()) "📚  مكتبتي" else "📚  مكتبتي  •  ${bg.size} بيتحمّل")
        }
        TextButton(onClick = { showSettings = true }) { Text("⚙  الإعدادات", color = Muted) }

        Spacer(Modifier.height(24.dp))
        Text(
            "🔒 اللي بتتفرج عليه بيتمسح أول ما تقفله — إلا لو اخترت تحفظه في مكتبتي.",
            color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center,
        )
    }
}

@Composable
fun SettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var key by remember { mutableStateOf(Settings.subdlKey(context)) }
    var auto by remember { mutableStateOf(Settings.autoSubs(context)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("الإعدادات") },
        text = {
            Column {
                Text("مفتاح SubDL (لجلب الترجمة من النت)", fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = key, onValueChange = { key = it }, singleLine = true,
                    placeholder = { Text("subdl_…") },
                    textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                )
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("جيب ترجمة عربي تلقائي")
                        Text("لو الفيديو مفيهوش ترجمة عربي، هيدوّر وينزّل الأنسب لوحده", color = Muted, fontSize = 12.sp)
                    }
                    Switch(checked = auto, onCheckedChange = { auto = it })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                Settings.setSubdlKey(context, key)
                Settings.setAutoSubs(context, auto)
                onDismiss()
            }) { Text("حفظ") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } },
    )
}

// ───────────────────────── Library ─────────────────────────

@Composable
fun LibraryScreen(onBack: () -> Unit, onPlay: (LibraryItem) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf(Library.items()) }
    val bg by TorrentEngine.background.collectAsState()
    var tick by remember { mutableIntStateOf(0) }
    var saveFor by remember { mutableStateOf<LibraryItem?>(null) }
    var deleteFor by remember { mutableStateOf<LibraryItem?>(null) }
    var exporting by remember { mutableStateOf<Pair<String, Int>?>(null) }

    // Refresh progress of background downloads and pick up newly finished ones.
    LaunchedEffect(Unit) {
        while (true) {
            delay(1500)
            tick++
            items = Library.items()
        }
    }

    Column(Modifier.fillMaxSize().systemBarsPadding().padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("→", fontSize = 26.sp, modifier = Modifier.clickable(onClick = onBack).padding(end = 12.dp))
            Text("مكتبتي", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(16.dp))

        if (bg.isEmpty() && items.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "مكتبتك فاضية.\nأي فيديو تكمّله للآخر أو تختار تكمّل تحميله هيتحفظ هنا.",
                    color = Muted, textAlign = TextAlign.Center,
                )
            }
            return@Column
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(bg, key = { "bg-" + it.stream.handle.hashCode() }) { job ->
                key(tick) {
                    val p = ((job.stream.status()?.progress() ?: 0f) * 100).toInt()
                    val speed = job.stream.status()?.downloadRate()?.toLong() ?: 0
                    RowCard {
                        Column(Modifier.weight(1f)) {
                            Text(job.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                            Spacer(Modifier.height(6.dp))
                            LinearProgressIndicator(progress = { p / 100f }, modifier = Modifier.fillMaxWidth())
                            Text("بيتحمّل $p٪ • ${formatSpeed(speed)}", color = Muted, fontSize = 13.sp)
                        }
                        Spacer(Modifier.width(10.dp))
                        TextButton(onClick = { TorrentEngine.cancelBackground(job) }) { Text("إلغاء", color = Color(0xFFFF6B6B)) }
                    }
                }
            }
            items(items, key = { it.folder.absolutePath }) { item ->
                RowCard {
                    Text("▶", color = Accent, fontSize = 22.sp, modifier = Modifier.clickable { onPlay(item) }.padding(end = 12.dp))
                    Column(Modifier.weight(1f).clickable { onPlay(item) }) {
                        Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                        Text(
                            formatSize(item.size) + (if (item.subtitles.isNotEmpty()) " • فيه ترجمة" else ""),
                            color = Muted, fontSize = 13.sp,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        TextButton(onClick = { saveFor = item }) { Text("💾 احفظ على الموبايل", fontSize = 13.sp) }
                        TextButton(onClick = { deleteFor = item }) { Text("🗑 امسح", fontSize = 13.sp, color = Color(0xFFFF6B6B)) }
                    }
                }
            }
        }
    }

    saveFor?.let { item ->
        AlertDialog(
            onDismissRequest = { saveFor = null },
            title = { Text("احفظ على الموبايل") },
            text = {
                Column {
                    Text("هيتحفظ في الاستوديو في فولدر Movies/بث. اختار الجودة:", color = Muted)
                    Spacer(Modifier.height(8.dp))
                    listOf<Pair<String, Int?>>(
                        "الأصلية (${formatSize(item.size)})" to null,
                        "720p — مساحة أقل" to 720,
                        "480p — أقل مساحة" to 480,
                    ).forEach { (label, h) ->
                        TextButton(onClick = {
                            saveFor = null
                            exporting = item.title to 0
                            scope.launch {
                                val ok = Library.saveToPhone(context, item, h) { p -> exporting = item.title to p }
                                exporting = null
                                Toast.makeText(
                                    context,
                                    if (ok) "اتحفظ في الاستوديو (Movies/بث) ✅" else "معرفتش أحفظه على الموبايل",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        }) { Text(label) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { saveFor = null }) { Text("إلغاء") } },
        )
    }

    deleteFor?.let { item ->
        AlertDialog(
            onDismissRequest = { deleteFor = null },
            title = { Text("تمسح الفيديو ده؟") },
            text = { Text(item.title) },
            confirmButton = {
                TextButton(onClick = {
                    Library.delete(item); deleteFor = null; items = Library.items()
                }) { Text("امسح", color = Color(0xFFFF6B6B)) }
            },
            dismissButton = { TextButton(onClick = { deleteFor = null }) { Text("لا") } },
        )
    }

    exporting?.let { (title, p) ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("بيحفظ على الموبايل…") },
            text = {
                Column {
                    Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(10.dp))
                    if (p > 0) LinearProgressIndicator(progress = { p / 100f }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    if (p > 0) Text("$p٪", color = Muted)
                }
            },
            confirmButton = {},
        )
    }
}

@Composable
private fun RowCard(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .background(Card, RoundedCornerShape(14.dp))
            .border(1.dp, Color(0xFF232A36), RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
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
fun PickScreen(files: List<TorrentFileEntry>, onPick: (TorrentFileEntry) -> Unit) {
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(20.dp)) {
        Text("اختار الفيديو", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("التورنت فيه أكتر من فيديو — مترتبين من أعلى جودة", color = Muted)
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
                    Text(
                        f.quality ?: "▶",
                        color = Color.Black, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.background(Accent, RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
                    )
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
