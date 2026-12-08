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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.libtorrent4j.TorrentInfo
import java.util.Calendar
import java.util.Locale

/** Something the user handed us: a magnet link or a .torrent file. */
sealed interface Input {
    data class Magnet(val uri: String) : Input
    data class TorrentFile(val uri: Uri) : Input
    /** A video file opened from another app. */
    data class Video(val uri: Uri, val type: String?) : Input
    /** A .torrent file fetched by the browser. */
    class TorrentBytes(val bytes: ByteArray, val name: String) : Input
    /** A torrent already on the user's TorrServer. */
    data class ServerHash(val hash: String) : Input
}

enum class Tab { Home, Browser, Downloads, Library, Settings }

sealed interface Screen {
    data class Main(val tab: Tab) : Screen
    data class Loading(val message: String) : Screen
    data class Pick(val input: Input, val files: List<TorrentFileEntry>) : Screen
    data class Playing(
        val source: PlaySource,
        val versions: List<Version>,
        val current: Int,
        val startPositionMs: Long = 0,
    ) : Screen
    data class Failed(val message: String) : Screen
    data class DlPick(val info: TorrentInfo, val bytes: ByteArray) : Screen
    class ServerPick(val hash: String, val files: List<ServerFile>) : Screen
    class DlPickServer(val hash: String, val name: String, val files: List<ServerFile>) : Screen
    data class Images(val uris: List<Uri>, val start: Int) : Screen
    data object Live : Screen
}

class MainActivity : ComponentActivity() {

    private val incoming = MutableStateFlow<Input?>(null)
    private val openLibrary = MutableStateFlow(false)
    private val openDownloads = MutableStateFlow(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TorrentEngine.init(applicationContext)
        Settings.init(applicationContext)
        ServerApi.init(applicationContext)
        Downloads.init(applicationContext)
        DataMeter.init(applicationContext)
        Sites.init(applicationContext)
        Browser.init(applicationContext)
        if (Downloads.hasActive()) DownloadService.start(applicationContext)
        runCatching { Watch.schedule(applicationContext) }
        handleIntent(intent)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                BathTheme { App(incoming, openLibrary, openDownloads, ::resetWindow) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        // Automatic tests only (emulator): point the app at a test TorrServer.
        val isEmulator = Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk_gphone") || Build.HARDWARE.contains("ranchu")
        intent.getStringExtra("bath_test_server")?.takeIf { isEmulator }?.let { u ->
            ServerApi.url = u; ServerApi.user = "ali"; ServerApi.password = intent.getStringExtra("bath_test_pass").orEmpty()
            Settings.setServerOn(this, true)
            intent.getStringExtra("bath_test_saver")?.let { Settings.setSaverProfile(this, it) }
            return
        }
        if (intent.getBooleanExtra(DownloadService.EXTRA_OPEN_LIBRARY, false)) {
            openLibrary.value = true
            return
        }
        if (intent.getBooleanExtra(Watch.EXTRA_TG_NEW, false)) {
            Watch.openTgNew = true
            return
        }
        if (intent.getBooleanExtra(DownloadService.EXTRA_OPEN_DOWNLOADS, false) || intent.getBooleanExtra(Watch.EXTRA_DOWNLOADS, false)) {
            openDownloads.value = true
            return
        }
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return
                val type = intent.type ?: runCatching { contentResolver.getType(data) }.getOrNull()
                incoming.value = when {
                    data.scheme == "magnet" -> Input.Magnet(data.toString())
                    type?.startsWith("video/") == true -> Input.Video(data, type)
                    else -> Input.TorrentFile(data)
                }
            }
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                findMagnet(text)?.let { incoming.value = Input.Magnet(it) }
            }
        }
    }

    /** Back to normal: rotation free, system bars visible. */
    private fun resetWindow() {
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    override fun onDestroy() {
        super.onDestroy()
        Browser.dropWebViews()   // the pages belong to this activity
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
fun App(
    incoming: MutableStateFlow<Input?>,
    openLibrary: MutableStateFlow<Boolean>,
    openDownloads: MutableStateFlow<Boolean>,
    resetWindow: () -> Unit,
) {
    var screen by remember { mutableStateOf<Screen>(Screen.Main(Tab.Home)) }
    var askClose by remember { mutableStateOf<ActiveStream?>(null) }
    var lastTab by remember { mutableStateOf(Tab.Home) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val pending by incoming.collectAsState()
    val wantLibrary by openLibrary.collectAsState()
    val wantDownloads by openDownloads.collectAsState()
    LaunchedEffect(Watch.openTgNew) {
        if (Watch.openTgNew) { Browser.tgOpen = true; screen = Screen.Main(Tab.Browser) }
    }
    var showNewDl by remember { mutableStateOf(false) }
    var askTorrent by remember { mutableStateOf<Input?>(null) }
    var askServerClose by remember { mutableStateOf<PlaySource.Server?>(null) }
    var addSite by remember { mutableStateOf(false) }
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
                    is Input.Video, is Input.ServerHash -> null
                    is Input.TorrentBytes -> TorrentEngine.parseTorrent(input.bytes)
                }
            }.getOrNull()
        }?.also { infoCache[input] = it }
    }

    // ───── the user's own TorrServer ─────
    fun serverSubs(hash: String) = java.io.File(context.getExternalFilesDir(null) ?: context.filesDir, "server-subs/$hash")

    fun serverVersions(hash: String, files: List<ServerFile>): List<Version> = files.map { f ->
        val q = qualityOf(f.name) ?: "الأصلية"
        val same = files.count { (qualityOf(it.name) ?: "الأصلية") == q }
        Version(if (same > 1) "$q • ${formatSize(f.size)}" else "$q (${formatSize(f.size)})", Input.ServerHash(hash), f.id)
    }

    fun playServer(hash: String, file: ServerFile, versions: List<Version>, current: Int, pos: Long): Screen =
        Screen.Playing(PlaySource.Server(hash, file, serverSubs(hash)), versions, current.coerceAtLeast(0), pos)

    fun videosOf(files: List<ServerFile>) = files
        .filter { it.name.substringAfterLast('.', "").lowercase() in VIDEO_EXT && !it.name.contains("sample", true) }
        .ifEmpty { files.filter { it.name.substringAfterLast('.', "").lowercase() in VIDEO_EXT } }
        .sortedWith(compareByDescending<ServerFile> { qualityRank(qualityOf(it.name)) }.thenByDescending { it.size })

    /** Hands the torrent to the server; returns its hash (null = couldn't). */
    suspend fun toServer(input: Input): String? = runCatching {
        when (input) {
            is Input.Magnet -> ServerApi.addMagnet(input.uri)
            is Input.TorrentBytes -> ServerApi.addTorrentFile(input.bytes, input.name)
            is Input.TorrentFile -> {
                val bytes = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(input.uri)?.use { it.readBytes() } }
                bytes?.let { ServerApi.addTorrentFile(it, "torrent") }
            }
            is Input.ServerHash -> input.hash
            is Input.Video -> null
        }
    }.getOrNull()

    fun externalVideo(uri: Uri): Screen {
        var name = "video"
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst()) { name = c.getString(0) ?: name; size = c.getLong(1) } }
        }
        if (uri.scheme == "file") uri.path?.let { java.io.File(it) }?.let { name = it.name; size = it.length() }
        val subs = java.io.File(context.getExternalFilesDir(null) ?: context.filesDir, "ext-subs/" + (name + size).hashCode())
        return Screen.Playing(PlaySource.External(uri, name, size, subs), listOf(Version("الأصلية", Input.Magnet(""), null)), 0)
    }

    /** New general download: fetch the torrent, then let the user pick files. */
    fun newDownloadLocal(input: Input) {
        if (Settings.wifiOnly(context) && Settings.isMetered(context)) {
            screen = Screen.Failed("انت على بيانات الموبايل، والتحميل مسموح على الواي فاي بس.\nتقدر تغيّر ده من الإعدادات.")
            return
        }
        scope.launch {
            screen = Screen.Loading(if (input is Input.Magnet) "بيجيب بيانات التورنت…" else "بيقرأ ملف التورنت…")
            val bytes = withContext(Dispatchers.IO) {
                runCatching {
                    when (input) {
                        is Input.Magnet -> TorrentEngine.fetchMagnetBytes(input.uri)
                        is Input.TorrentFile -> context.contentResolver.openInputStream(input.uri)?.use { it.readBytes() }
                        is Input.Video, is Input.ServerHash -> null
                        is Input.TorrentBytes -> input.bytes
                    }
                }.getOrNull()
            }
            val info = bytes?.let { runCatching { TorrentEngine.parseTorrent(it) }.getOrNull() }
            screen = if (bytes == null || info == null)
                Screen.Failed("معرفتش أجيب بيانات التورنت. اتأكد من الرابط أو إن فيه ناس بتشاركه وجرّب تاني.")
            else Screen.DlPick(info, bytes)
        }
    }

    fun newDownload(input: Input) {
        showNewDl = false
        if (Settings.serverOn(context)) {
            scope.launch {
                screen = Screen.Loading("بيبعت للسيرفر…")
                val hash = toServer(input)
                if (hash == null) { toast("السيرفر مش متاح — هيتحمّل من الموبايل"); newDownloadLocal(input); return@launch }
                val st = hash?.let { ServerApi.waitForFiles(it) }
                screen = if (hash == null || st == null) Screen.Failed("السيرفر معرفش يجيب بيانات التورنت.")
                else Screen.DlPickServer(hash, st.title, st.files)
            }
            return
        }
        newDownloadLocal(input)
    }

    fun playDownloadVideo(t: DlTask, f: DlFile) {
        val uri = f.uri?.let { Uri.parse(it) }
        screen = when {
            t.done && uri != null -> externalVideo(uri)
            t.server -> playServer(t.hash, ServerFile(f.index, f.path, f.size), listOf(Version("الأصلية", Input.ServerHash(t.hash), f.index)), 0, 0)
            else -> TorrentEngine.streamFromDownload(t, f)?.let {
                Screen.Playing(PlaySource.Torrent(it), listOf(Version("الأصلية", Input.Magnet(""), null)), 0)
            } ?: run { toast("التحميل ده متوقف — كمّله الأول"); screen }
        }
    }

    fun play(info: TorrentInfo, fileIndex: Int, versions: List<Version>, current: Int, pos: Long): Screen =
        runCatching {
            Screen.Playing(PlaySource.Torrent(TorrentEngine.start(info, fileIndex)), versions, current, pos)
        }.getOrElse { Screen.Failed("حصلت مشكلة وهو بيبدأ التشغيل: ${it.message}") }

    fun versionsOf(input: Input, files: List<TorrentFileEntry>) =
        files.map { Version(versionLabel(it, files), input, it.index) }

    fun openLocal(input: Input) {
        if (input is Input.Video) { screen = externalVideo(input.uri); return }
        if (Settings.wifiOnly(context) && Settings.isMetered(context)) {
            screen = Screen.Failed("انت على بيانات الموبايل، والتحميل مسموح على الواي فاي بس.\nتقدر تغيّر ده من الإعدادات.")
            return
        }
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
            val versions = versionsOf(input, files)
            val pref = Settings.qualityPref(context)
            screen = when {
                files.isEmpty() -> Screen.Failed("التورنت ده مفيهوش ملف فيديو.")
                files.size == 1 -> play(info, files[0].index, versions, 0, 0)
                pref == "best" -> play(info, files[0].index, versions, 0, 0)
                pref == "smallest" -> {
                    val f = files.minBy { it.size }
                    play(info, f.index, versions, versions.indexOfFirst { it.fileIndex == f.index }, 0)
                }
                else -> Screen.Pick(input, files)
            }
        }
    }

    fun open(input: Input) {
        if (!Settings.serverOn(context) || input is Input.Video) { openLocal(input); return }
        scope.launch {
            screen = Screen.Loading("بيبعت للسيرفر…")
            // No separate test: send it straight away; if the server doesn't answer fast, use the phone.
            val hash = toServer(input)
            if (hash == null) { toast("السيرفر مش متاح — شغال من الموبايل"); openLocal(input); return@launch }
            screen = Screen.Loading("السيرفر بيجيب بيانات التورنت…")
            val st = ServerApi.waitForFiles(hash)
            if (st == null) {
                val next = Browser.deadAndNext(input)
                if (next != null) {
                    screen = Screen.Loading("النسخة دي مفيهاش حد بيشاركها — بجرّب نسخة تانية:\n${next.title}")
                    Browser.use(next, play = true, auto = true)
                } else screen = Screen.Failed("السيرفر ملقاش بيانات التورنت. ممكن مفيش ناس بتشاركه دلوقتي — وملقيتش نسخة تانية شغالة.")
                return@launch
            }
            val videos = videosOf(st.files)
            val versions = serverVersions(hash, videos)
            val pref = Settings.qualityPref(context)
            screen = when {
                videos.isEmpty() -> Screen.Failed("التورنت ده مفيهوش فيديو. لو فيه صور أو كتب، حمّله من «التحميلات».")
                videos.size == 1 || pref == "best" -> playServer(hash, videos[0], versions, 0, 0)
                pref == "smallest" -> videos.minBy { it.size }.let { f -> playServer(hash, f, versions, versions.indexOfFirst { it.fileIndex == f.id }, 0) }
                else -> {
                    // Get the biggest file going while the user is still choosing.
                    ServerApi.warm(hash, videos.maxBy { it.size })
                    Screen.ServerPick(hash, videos)
                }
            }
        }
    }

    fun stopCurrent() {
        (screen as? Screen.Playing)?.let { p -> (p.source as? PlaySource.Torrent)?.let { TorrentEngine.stopAndWipe(it.stream) } }
    }

    fun switchTo(versions: List<Version>, index: Int, pos: Long) {
        val v = versions[index]
        stopCurrent()
        val sv = v.input as? Input.ServerHash
        if (sv != null) {
            scope.launch {
                screen = Screen.Loading("بيجهّز جودة ${v.label}…")
                val f = ServerApi.get(sv.hash)?.files?.firstOrNull { it.id == v.fileIndex }
                screen = if (f == null) Screen.Failed("معرفتش أجيب النسخة دي من السيرفر.") else playServer(sv.hash, f, versions, index, pos)
            }
            return
        }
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
        if (current.source is PlaySource.Server) {
            scope.launch {
                screen = Screen.Loading("السيرفر بيجيب النسخة الجديدة…")
                val hash = toServer(input)
                val st = hash?.let { ServerApi.waitForFiles(it) }
                val vids = st?.let { videosOf(it.files) }.orEmpty()
                if (hash == null || vids.isEmpty()) {
                    toast("معرفتش أجيب النسخة دي، رجعتلك للنسخة اللي كنت بتتفرج عليها")
                    switchTo(current.versions, current.current, pos); return@launch
                }
                val nv = (current.versions + serverVersions(hash, vids)).sortedByDescending { qualityRank(qualityOf(it.label)) }
                screen = playServer(hash, vids[0], nv, nv.indexOfFirst { it.input == Input.ServerHash(hash) && it.fileIndex == vids[0].id }, pos)
            }
            return
        }
        scope.launch {
            stopCurrent()
            screen = Screen.Loading("بيجيب النسخة الجديدة…")
            val info = loadInfo(input)
            val files = info?.let { TorrentEngine.videoFiles(it) }.orEmpty()
            if (info == null || files.isEmpty()) {
                toast("معرفتش أجيب النسخة دي، رجعتلك للنسخة اللي كنت بتتفرج عليها")
                switchTo(current.versions, current.current, pos)
                return@launch
            }
            val newVersions = (current.versions + versionsOf(input, files))
                .sortedByDescending { qualityRank(qualityOf(it.label)) }
            val idx = newVersions.indexOfFirst { it.input == input && it.fileIndex == files[0].index }
            screen = play(info, files[0].index, newVersions, idx, pos)
        }
    }

    fun goMain(tab: Tab = lastTab) {
        stopCurrent()
        resetWindow()
        screen = Screen.Main(tab)
    }

    fun showBrowser() { resetWindow(); screen = Screen.Main(Tab.Browser) }

    /** The smart bar: a magnet plays, an address opens, anything else searches your sites. */
    fun smartSubmit(text: String) {
        val t = text.trim()
        val magnet = findMagnet(t)
        when {
            magnet != null -> askTorrent = Input.Magnet(magnet)
            t.startsWith("http://") || t.startsWith("https://") || Regex("""^[\w-]+(\.[\w-]+)+(/\S*)?$""").matches(t) -> { Browser.open(t); showBrowser() }
            t.isNotBlank() -> { Browser.search(t); showBrowser() }
        }
    }

    fun closePlayer(p: Screen.Playing) {
        val src = p.source
        if (src is PlaySource.Local) { goMain(Tab.Library); return }
        if (src is PlaySource.External) { goMain(); return }
        if (src is PlaySource.Web && (src.live || src.url.startsWith("yt:"))) { resetWindow(); screen = Screen.Live; return }
        if (src is PlaySource.Web) { goMain(); return }
        if (src is PlaySource.Server) {
            // Playing a file of a server download from the Downloads tab: just go back there.
            if (Downloads.tasks.value.any { it.hash == src.hash && it.server && !it.library && !it.done }) { goMain(Tab.Downloads); return }
            askServerClose = src; return
        }
        val stream = (src as PlaySource.Torrent).stream
        if (Downloads.isDownloadHandle(stream.handle)) { goMain(Tab.Downloads); return }
        if (stream.isComplete()) {
            resetWindow()
            screen = Screen.Loading("بيحفظ الفيديو في مكتبتي…")
            scope.launch {
                val saved = withContext(Dispatchers.IO) { TorrentEngine.moveToLibrary(stream) }
                toast(if (saved != null) "اتحفظ في مكتبتي" else "معرفتش أحفظ الفيديو")
                screen = Screen.Main(lastTab)
            }
        } else askClose = stream
    }

    LaunchedEffect(pending) {
        pending?.let {
            incoming.value = null
            goMain()
            open(it)
        }
    }
    LaunchedEffect(wantDownloads) {
        if (wantDownloads) {
            openDownloads.value = false
            goMain(Tab.Downloads)
        }
    }
    LaunchedEffect(wantLibrary) {
        if (wantLibrary) {
            openLibrary.value = false
            goMain(Tab.Library)
        }
    }

    Box(Modifier.fillMaxSize().background(Bg)) {
        when (val s = screen) {
            is Screen.Main -> {
                lastTab = s.tab
                // The browser handles «رجوع» itself and never leaves on it.
                if (s.tab != Tab.Home && s.tab != Tab.Browser) BackHandler { screen = Screen.Main(Tab.Home) }
                MainScaffold(tab = s.tab, onTab = { screen = Screen.Main(it) }) {
                    when (s.tab) {
                        Tab.Home -> HomeScreen(
                            onSubmit = ::open,
                            onSmart = ::smartSubmit,
                            onOpenSite = { site -> Browser.open(site.home, site); showBrowser() },
                            onAddSite = { addSite = true },
                            onLibrary = { screen = Screen.Main(Tab.Library) },
                            onPlay = { item -> screen = Screen.Playing(PlaySource.Local(item), listOf(Version("الأصلية", Input.Magnet(""), null)), 0) },
                            onDubPreset = { label, qs -> Browser.searchPreset(label, qs); showBrowser() },
                            onTelegram = { Browser.tgOpen = true; showBrowser() },
                            onLive = { screen = Screen.Live },
                        )
                        Tab.Library -> LibraryScreen(
                            onPlay = { item -> screen = Screen.Playing(PlaySource.Local(item), listOf(Version("الأصلية", Input.Magnet(""), null)), 0) },
                        )
                        Tab.Settings -> SettingsScreen()
                        Tab.Browser -> BrowseScreen(
                            onClose = { screen = Screen.Main(Tab.Home) },
                            onMagnet = { m -> askTorrent = Input.Magnet(m) },
                            onTorrentBytes = { b, n -> askTorrent = Input.TorrentBytes(b, n) },
                            onPlayInput = { i -> open(i) },
                            onDownloadInput = { i -> newDownload(i) },
                            onPlayWeb = { url, headers, title ->
                                val dir = java.io.File(context.cacheDir, "web/subs").apply { mkdirs() }
                                screen = Screen.Playing(PlaySource.Web(url, headers, title, dir), listOf(Version("الأصلية", Input.Magnet(""), null)), 0)
                            },
                        )
                        Tab.Downloads -> DownloadsScreen(
                            onNew = { showNewDl = true },
                            onPlayVideo = ::playDownloadVideo,
                            onImages = { uris, i -> screen = Screen.Images(uris, i) },
                            onPlayPrep = { url, title ->
                                val dir = java.io.File(context.cacheDir, "web/subs").apply { mkdirs() }
                                screen = Screen.Playing(PlaySource.Web(url, emptyMap(), title, dir), listOf(Version("الأصلية", Input.Magnet(""), null)), 0)
                            },
                        )
                    }
                }
            }
            is Screen.Loading -> {
                BackHandler { goMain() }
                LoadingScreen(s.message) { goMain() }
            }
            is Screen.Pick -> {
                BackHandler { goMain() }
                PickScreen(s.files, onBack = { goMain() }) { file ->
                    val info = infoCache[s.input] ?: return@PickScreen
                    val versions = versionsOf(s.input, s.files)
                    screen = play(info, file.index, versions, versions.indexOfFirst { it.fileIndex == file.index }, 0)
                }
            }
            is Screen.Playing -> {
                BackHandler { closePlayer(s) }
                key(s) {
                    PlayerScreen(
                        source = s.source,
                        versions = s.versions,
                        currentVersion = s.current,
                        startPositionMs = s.startPositionMs,
                        onSwitchVersion = { i, pos -> switchTo(s.versions, i, pos) },
                        onAddVersion = { m, pos -> addVersion(s, m, pos) },
                        onSearchVersion = { q ->
                            // The HEVC copy is useless for the saver: drop it from the server and search for x264.
                            (s.source as? PlaySource.Server)?.let { src -> scope.launch { ServerApi.remove(src.hash) } }
                            stopCurrent()
                            resetWindow()
                            smartSubmit(q)
                        },
                        onError = {
                            stopCurrent()
                            resetWindow()
                            screen = Screen.Failed(it)
                        },
                        onBack = { closePlayer(s) },
                        pausedByDialog = askClose != null || askServerClose != null,
                    )
                }
            }
            is Screen.Failed -> {
                BackHandler { goMain() }
                FailedScreen(s.message) { goMain() }
            }
            is Screen.ServerPick -> {
                BackHandler { goMain() }
                PickScreen(s.files.map { TorrentFileEntry(it.id, it.name, it.size) }, onBack = { goMain() }) { file ->
                    val versions = serverVersions(s.hash, s.files)
                    val f = s.files.first { it.id == file.index }
                    screen = playServer(s.hash, f, versions, versions.indexOfFirst { it.fileIndex == f.id }, 0)
                }
            }
            is Screen.DlPickServer -> {
                BackHandler { goMain(Tab.Downloads) }
                DlPickScreen(s.name, s.files.map { DlFile(it.id, it.path, it.size) }, onBack = { goMain(Tab.Downloads) }) { sel ->
                    Downloads.addServer(s.hash, s.name, s.files.filter { it.id in sel })
                    if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    DownloadService.start(context)
                    toast("بدأ التحميل من السيرفر — هيتحفظ في Download/بث")
                    screen = Screen.Main(Tab.Downloads)
                }
            }
            is Screen.DlPick -> {
                BackHandler { goMain(Tab.Downloads) }
                DlPickScreen(s.info.name(), s.info.files().let { fs -> (0 until fs.numFiles()).map { DlFile(it, fs.filePath(it), fs.fileSize(it)) } }, onBack = { goMain(Tab.Downloads) }) { sel ->
                    runCatching { Downloads.add(s.bytes, sel) }
                        .onSuccess {
                            if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            DownloadService.start(context)
                            toast("بدأ التحميل — هيتحفظ في Download/بث")
                        }
                        .onFailure { toast("معرفتش أبدأ التحميل: ${it.message}") }
                    screen = Screen.Main(Tab.Downloads)
                }
            }
            Screen.Live -> {
                BackHandler { goMain() }
                LiveScreen(onBack = { LiveZap.list = emptyList(); goMain() }) { ch, row ->
                    val dir = java.io.File(context.cacheDir, "web/subs").apply { mkdirs() }
                    LiveZap.list = row.filter { it.live == ch.live }
                    LiveZap.index = LiveZap.list.indexOfFirst { it.id == ch.id && it.urls == ch.urls }.coerceAtLeast(0)
                    LiveZap.onPlay = { c ->
                        val u = c.urls.first()
                        screen = Screen.Playing(PlaySource.Web(u.url, u.headers, c.name, dir, live = c.live), listOf(Version("الأصلية", Input.Magnet(""), null)), 0)
                    }
                    LiveZap.onPlay(ch)
                }
            }
            is Screen.Images -> {
                BackHandler { screen = Screen.Main(Tab.Downloads) }
                ImageViewer(s.uris, s.start) { screen = Screen.Main(Tab.Downloads) }
            }
        }
    }

    if (showNewDl) NewDownloadDialog(onDismiss = { showNewDl = false }, onSubmit = ::newDownload)

    if (addSite) AddSiteManualDialog(onDismiss = { addSite = false }) { url ->
        addSite = false
        Browser.open(url); showBrowser()
    }

    askTorrent?.let { input ->
        @kotlin.OptIn(ExperimentalMaterial3Api::class)
        ModalBottomSheet(onDismissRequest = { askTorrent = null }, containerColor = Bg, contentColor = Ivory) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("لقيت تورنت", fontFamily = Ruqaa, fontSize = 24.sp, color = Accent)
                Text(
                    when (input) {
                        is Input.TorrentBytes -> input.name
                        is Input.Magnet -> Regex("dn=([^&]+)").find(input.uri)?.groupValues?.get(1)?.let { Uri.decode(it).replace('+', ' ') } ?: "رابط ماجنت"
                        else -> ""
                    },
                    color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                )
                Button(onClick = { askTorrent = null; open(input) }, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(12.dp)) {
                    Icon(Icons.Rounded.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text("شغّل دلوقتي", fontSize = 17.sp)
                }
                OutlinedButton(onClick = { askTorrent = null; newDownload(input) }, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(12.dp)) {
                    Icon(Icons.Rounded.Download, null, tint = Accent); Spacer(Modifier.width(8.dp)); Text("حمّل (صور، كتب، أي ملفات)", fontSize = 16.sp, color = Ivory)
                }
            }
        }
    }

    askServerClose?.let { src ->
        AlertDialog(
            onDismissRequest = { askServerClose = null },
            containerColor = Bg,
            title = { Text("تحب تعمل إيه في الفيديو ده؟", fontFamily = Ruqaa) },
            text = { Text("«كمّل واحفظ» بيسحب الفيديو من السيرفر لمكتبتي في الخلفية. «امسحه» بيشيله من السيرفر كمان.") },
            confirmButton = {
                Button(onClick = {
                    askServerClose = null
                    scope.launch {
                        // In «توفير الباقة» keep the shrunk version too, so saving doesn't eat the data plan.
                        val p = Settings.saverProfile(context).takeIf { it != "orig" && ServerApi.saverAvailable() }
                        Downloads.addServer(src.hash, src.title, listOf(src.file), library = true, subsDir = src.subsDir.absolutePath, profile = p)
                    }
                    if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    DownloadService.start(context)
                    resetWindow()
                    screen = Screen.Main(lastTab)
                    toast("بيتسحب من السيرفر لمكتبتي — تابعه من «التحميلات»")
                }, shape = RoundedCornerShape(12.dp)) { Text("كمّل واحفظ") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { askServerClose = null }) { Text("رجوع للفيديو") }
                    TextButton(onClick = {
                        askServerClose = null
                        scope.launch { ServerApi.remove(src.hash) }
                        goMain()
                    }) { Text("امسحه", color = Danger) }
                }
            },
        )
    }

    askClose?.let { stream ->
        val pct = ((stream.status()?.progress() ?: 0f) * 100).toInt()
        AlertDialog(
            onDismissRequest = { askClose = null },
            containerColor = Bg,
            title = { Text("الفيديو لسه مكملش ($pct٪)", fontFamily = Ruqaa) },
            text = { Text("تحب تكمّل تحميله في الخلفية وتحفظه في «مكتبتي»؟ هيكمّل حتى لو قفلت التطبيق، وهيوصلك إشعار لما يخلص.") },
            confirmButton = {
                Button(onClick = {
                    askClose = null
                    if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    TorrentEngine.sendToBackground(stream)
                    DownloadService.start(context)
                    resetWindow()
                    screen = Screen.Main(lastTab)
                    toast("بيكمّل التحميل في الخلفية — هتلاقيه في مكتبتي")
                }, shape = RoundedCornerShape(12.dp)) { Text("كمّل واحفظ") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { askClose = null }) { Text("رجوع للفيديو") }
                    TextButton(onClick = { askClose = null; goMain() }) { Text("امسحه", color = Danger) }
                }
            },
        )
    }
}

// ───────────────────────── Navigation shell ─────────────────────────

@Composable
fun MainScaffold(tab: Tab, onTab: (Tab) -> Unit, content: @Composable () -> Unit) {
    val items = listOf(
        Triple(Tab.Home, Icons.Rounded.Home, "الرئيسية"),
        Triple(Tab.Browser, Icons.Rounded.Public, "المتصفح"),
        Triple(Tab.Downloads, Icons.Rounded.Download, "التحميلات"),
        Triple(Tab.Library, Icons.Rounded.VideoLibrary, "مكتبتي"),
        Triple(Tab.Settings, Icons.Rounded.Settings, "الإعدادات"),
    )
    if (isWide()) {
        Row(Modifier.fillMaxSize().systemBarsPadding()) {
            NavigationRail(containerColor = Card, header = { Spacer(Modifier.height(12.dp)); Emblem(44.dp) }) {
                Spacer(Modifier.height(24.dp))
                items.forEach { (t, ic, label) ->
                    NavigationRailItem(
                        selected = t == tab, onClick = { onTab(t) },
                        icon = { Icon(ic, null) }, label = { Text(label) },
                        colors = NavigationRailItemDefaults.colors(
                            selectedIconColor = OnAccent, selectedTextColor = Accent, indicatorColor = Accent,
                            unselectedIconColor = Muted, unselectedTextColor = Muted,
                        ),
                    )
                    Spacer(Modifier.height(8.dp))
                }
            }
            Box(Modifier.weight(1f).fillMaxHeight()) { content() }
        }
    } else {
        Scaffold(
            containerColor = Bg,
            bottomBar = {
                NavigationBar(containerColor = Card) {
                    items.forEach { (t, ic, label) ->
                        NavigationBarItem(
                            selected = t == tab, onClick = { onTab(t) },
                            icon = { Icon(ic, null) }, label = { Text(label) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = OnAccent, selectedTextColor = Accent, indicatorColor = Accent,
                                unselectedIconColor = Muted, unselectedTextColor = Muted,
                            ),
                        )
                    }
                }
            },
        ) { pad -> Box(Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad)) { content() } }
    }
}

// ───────────────────────── Home ─────────────────────────

private fun greeting(): String {
    val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    return if (h in 5..11) "صباح الخير" else "مساء الخير"
}

/** Ready-made «مدبلج عربي» searches on the home screen. */
val DUB_PRESETS = listOf(
    "كرتون مدبلج" to listOf("كرتون مدبلج", "انمي مدبلج", "Disney Arabic Dubbed", "Pixar Arabic Dubbed", "Animation Arabic Dubbed"),
    "أفلام مدبلجة" to listOf("فيلم مدبلج", "مدبلج للعربية", "Arabic Dubbed 1080p", "Arabic Dubbed 720p"),
    "مسلسلات مدبلجة" to listOf("مسلسل مدبلج", "مسلسل تركي مدبلج", "Arabic Dubbed S01"),
    "📼 الأرشيف العربي" to listOf("مدبلج", "كرتون مدبلج", "سبيستون", "Arabic dubbed cartoon"),
)

@Composable
fun HomeScreen(
    onSubmit: (Input) -> Unit,
    onSmart: (String) -> Unit,
    onOpenSite: (Site) -> Unit,
    onAddSite: () -> Unit,
    onLibrary: () -> Unit,
    onPlay: (LibraryItem) -> Unit,
    onDubPreset: (String, List<String>) -> Unit = { _, _ -> },
    onTelegram: () -> Unit = {},
    onLive: () -> Unit = {},
) {
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf("") }
    val bg by TorrentEngine.background.collectAsState()
    var items by remember { mutableStateOf(Library.items()) }
    LaunchedEffect(Unit) { while (true) { delay(3000); items = Library.items() } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { onSubmit(Input.TorrentFile(it)) }
    }
    val tablet = isTablet()
    val isMagnet = findMagnet(text) != null

    Box(Modifier.fillMaxSize().statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(rememberScrollState()).imePadding()
                .padding(horizontal = 22.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(greeting(), color = Muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
            }
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Emblem(if (tablet) 92.dp else 74.dp)
                Text("بث", fontFamily = Ruqaa, fontSize = if (tablet) 58.sp else 48.sp, color = Accent, lineHeight = 62.sp)
                Ornament()
            }

            // One smart bar: search your sites, open an address, or play a magnet link.
            OutlinedTextField(
                value = text,
                onValueChange = { v ->
                    // Enter on the keyboard = search
                    if (v.contains('\n')) { text = v.replace("\n", ""); onSmart(text) } else text = v
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("دوّر في مواقعك أو حط رابط…", color = Muted, fontSize = 14.sp, maxLines = 1) },
                leadingIcon = { Icon(if (isMagnet) Icons.Rounded.Link else Icons.Rounded.Search, null, tint = Accent) },
                trailingIcon = {
                    Row {
                        IconButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            text = findMagnet(clip) ?: clip
                        }) { Icon(Icons.Rounded.ContentPaste, "لصق", tint = Muted) }
                        IconButton(onClick = { picker.launch(arrayOf("application/x-bittorrent", "application/octet-stream", "*/*")) }) {
                            Icon(Icons.Rounded.FileOpen, "ملف تورنت", tint = Muted)
                        }
                    }
                },
                textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Content, fontSize = 15.sp),
                shape = RoundedCornerShape(28.dp),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { onSmart(text) }),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Accent, unfocusedBorderColor = Line,
                    focusedContainerColor = Card, unfocusedContainerColor = Card,
                ),
            )
            Button(
                onClick = { onSmart(text) },
                enabled = text.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(56.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(if (isMagnet) Icons.Rounded.PlayArrow else Icons.Rounded.TravelExplore, null)
                Spacer(Modifier.width(10.dp))
                Text(if (isMagnet) "شغّل أو حمّل" else "دوّر في كل مواقعي", fontFamily = Ruqaa, fontSize = 20.sp)
            }

            SectionTitle("مواقعي")
            SitesRow(onOpen = onOpenSite, onAdd = onAddSite)

            if (Settings.serverOn(context)) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Card).border(1.dp, Accent, RoundedCornerShape(16.dp))
                        .clickable(onClick = onLive).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("📺", fontSize = 28.sp)
                    Column(Modifier.weight(1f)) {
                        Text("بث مباشر", color = Ivory, fontSize = 17.sp)
                        Text("قنوات مجانية من كل العالم — عربي، أطفال، أخبار، دين… بالتوفير", color = Muted, fontSize = 12.sp)
                    }
                }
                SectionTitle("🎙️ مدبلج عربي")
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DUB_PRESETS.forEach { (label, qs) ->
                        Box(
                            Modifier.clip(RoundedCornerShape(20.dp)).background(Card).border(1.dp, Accent, RoundedCornerShape(20.dp))
                                .clickable { onDubPreset(label, qs) }.padding(horizontal = 16.dp, vertical = 10.dp),
                        ) { Text(label, color = Ivory) }
                    }
                    Box(
                        Modifier.clip(RoundedCornerShape(20.dp)).background(Card).border(1.dp, Accent, RoundedCornerShape(20.dp))
                            .clickable(onClick = onTelegram).padding(horizontal = 16.dp, vertical = 10.dp),
                    ) { Text("✈️ قنواتي في تليجرام", color = Ivory) }
                }
            }

            if (bg.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(12.dp))
                        .clickable(onClick = onLibrary).padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Download, null, tint = Accent)
                    Spacer(Modifier.width(10.dp))
                    Text("${bg.size} فيديو بيكمّل تحميل في الخلفية", modifier = Modifier.weight(1f))
                    Icon(Icons.Rounded.ChevronLeft, null, tint = Muted)
                }
            }

            if (items.isNotEmpty()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    SectionTitle("كمّل المشاهدة", Modifier.weight(1f))
                    TextButton(onClick = onLibrary) { Text("مكتبتي", color = Accent) }
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(items.take(12), key = { it.folder.absolutePath }) { item ->
                        val k = videoKey(item.video.name, item.size)
                        val dur = Settings.duration(context, k)
                        val pos = Settings.position(context, k)
                        PosterTile(
                            item.title,
                            Modifier.width(if (tablet) 150.dp else 120.dp).aspectRatio(2f / 3f).clickable { onPlay(item) },
                            progress = if (dur > 0) pos.toFloat() / dur else null,
                        )
                    }
                }
            }
        }
    }
}

/** "Add site": type its address, it opens in the browser, then ⭐ saves it. */
@Composable
fun AddSiteManualDialog(onDismiss: () -> Unit, onOpen: (String) -> Unit) {
    var url by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Bg,
        title = { Text("ضيف موقع", fontFamily = Ruqaa) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("1) اكتب عنوان الموقع وهيفتح في المتصفح.\n2) دوّر فيه على أي كلمة.\n3) دوس ⭐ فوق — وكده بقى من مواقع البحث بتاعتك.", color = Muted, fontSize = 13.sp)
                OutlinedTextField(
                    value = url, onValueChange = { url = it }, singleLine = true, placeholder = { Text("example.com") },
                    textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                )
            }
        },
        confirmButton = { Button(onClick = { if (url.isNotBlank()) onOpen(url.trim()) }, shape = RoundedCornerShape(12.dp)) { Text("افتحه") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } },
    )
}

@Composable
private fun OutlineAction(icon: ImageVector, text: String, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier.height(50.dp).clip(RoundedCornerShape(12.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = Accent, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, fontSize = 15.sp)
    }
}

// ───────────────────────── Library ─────────────────────────

@Composable
fun LibraryScreen(onPlay: (LibraryItem) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf(Library.items()) }
    val bg by TorrentEngine.background.collectAsState()
    var tick by remember { mutableIntStateOf(0) }
    var menuFor by remember { mutableStateOf<LibraryItem?>(null) }
    var saveFor by remember { mutableStateOf<LibraryItem?>(null) }
    var deleteFor by remember { mutableStateOf<LibraryItem?>(null) }
    var exporting by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var used by remember { mutableLongStateOf(0L) }
    var free by remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) {
        while (true) {
            used = withContext(Dispatchers.IO) { TorrentEngine.libraryBytes() }
            free = context.filesDir.usableSpace
            items = Library.items()
            tick++
            delay(1500)
        }
    }

    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (isTablet()) 170.dp else 150.dp),
        modifier = Modifier.fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(18.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("مكتبتي", fontFamily = Ruqaa, fontSize = 36.sp, color = Accent)
                Row(Modifier.fillMaxWidth()) {
                    Text("المساحة المستخدمة", color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text("${formatSize(used)} • فاضي ${formatSize(free)}", color = Muted, fontSize = 13.sp)
                }
                LinearProgressIndicator(
                    progress = { if (used + free > 0) used.toFloat() / (used + free) else 0f },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                    color = Accent, trackColor = Card2,
                )
            }
        }
        items(bg, key = { "bg-" + it.stream.handle.hashCode() }, span = { GridItemSpan(maxLineSpan) }) { job ->
            key(tick) {
                val st = job.stream.status()
                val p = ((st?.progress() ?: 0f) * 100).toInt()
                Column(
                    Modifier.fillMaxWidth().background(Card, RoundedCornerShape(12.dp)).border(1.dp, Line, RoundedCornerShape(12.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(job.title, fontFamily = Ruqaa, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f), style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                        TextButton(onClick = { TorrentEngine.cancelBackground(job) }) { Text("إلغاء", color = Accent) }
                    }
                    LinearProgressIndicator(progress = { p / 100f }, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(3.dp)), color = Accent, trackColor = Card2)
                    Text("بيكمّل في الخلفية • $p٪ • ${formatSpeed(st?.downloadRate()?.toLong() ?: 0)}", color = Muted, fontSize = 12.sp)
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Ornament() } }
        if (items.isEmpty() && bg.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    "مكتبتك فاضية.\nأي فيديو تكمّله للآخر أو تختار تكمّل تحميله هيتحفظ هنا.",
                    color = Muted, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 40.dp),
                )
            }
        }
        items(items, key = { it.folder.absolutePath }) { item ->
            val k = videoKey(item.video.name, item.size)
            val dur = Settings.duration(context, k)
            val pos = Settings.position(context, k)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PosterTile(
                    item.title, Modifier.fillMaxWidth().aspectRatio(2f / 3f).clickable { onPlay(item) },
                    progress = if (dur > 0) pos.toFloat() / dur else null,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        formatSize(item.size) + if (item.subtitles.isNotEmpty()) " • مترجم" else "",
                        color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f),
                    )
                    Box {
                        IconButton(onClick = { menuFor = item }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.MoreVert, "خيارات", tint = Muted)
                        }
                        DropdownMenu(expanded = menuFor == item, onDismissRequest = { menuFor = null }, containerColor = Card) {
                            DropdownMenuItem(text = { Text("شغّل") }, leadingIcon = { Icon(Icons.Rounded.PlayArrow, null, tint = Accent) },
                                onClick = { menuFor = null; onPlay(item) })
                            DropdownMenuItem(text = { Text("احفظ على الموبايل") }, leadingIcon = { Icon(Icons.Rounded.SaveAlt, null, tint = Accent) },
                                onClick = { menuFor = null; saveFor = item })
                            DropdownMenuItem(text = { Text("امسح", color = Danger) }, leadingIcon = { Icon(Icons.Rounded.Delete, null, tint = Danger) },
                                onClick = { menuFor = null; deleteFor = item })
                        }
                    }
                }
            }
        }
    }

    saveFor?.let { item ->
        AlertDialog(
            onDismissRequest = { saveFor = null },
            containerColor = Bg,
            title = { Text("احفظ على الموبايل", fontFamily = Ruqaa) },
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
                                Toast.makeText(context, if (ok) "اتحفظ في الاستوديو (Movies/بث)" else "معرفتش أحفظه على الموبايل", Toast.LENGTH_LONG).show()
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
            containerColor = Bg,
            title = { Text("تمسح الفيديو ده؟", fontFamily = Ruqaa) },
            text = { Text(item.title) },
            confirmButton = { TextButton(onClick = { Library.delete(item); deleteFor = null; items = Library.items() }) { Text("امسح", color = Danger) } },
            dismissButton = { TextButton(onClick = { deleteFor = null }) { Text("لا") } },
        )
    }
    exporting?.let { (title, p) ->
        AlertDialog(
            onDismissRequest = {},
            containerColor = Bg,
            title = { Text("بيحفظ على الموبايل…", fontFamily = Ruqaa) },
            text = {
                Column {
                    Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(10.dp))
                    if (p > 0) LinearProgressIndicator(progress = { p / 100f }, modifier = Modifier.fillMaxWidth(), color = Accent)
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Accent)
                    if (p > 0) Text("$p٪", color = Muted)
                }
            },
            confirmButton = {},
        )
    }
}

// ───────────────────────── Settings ─────────────────────────

@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    fun changed() { tick++ }
    var editKey by remember { mutableStateOf(false) }
    var editOsKey by remember { mutableStateOf(false) }
    var editTmdb by remember { mutableStateOf(false) }
    var cacheSize by remember { mutableLongStateOf(0L) }
    var libSize by remember { mutableLongStateOf(0L) }
    LaunchedEffect(tick) {
        withContext(Dispatchers.IO) { cacheSize = TorrentEngine.cacheBytes(); libSize = TorrentEngine.libraryBytes() }
    }

    Box(Modifier.fillMaxSize().statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
        key(tick) {
            Column(
                Modifier.widthIn(max = 720.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("الإعدادات", fontFamily = Ruqaa, fontSize = 36.sp, color = Accent)

                SettingsGroup("التشغيل", Icons.Rounded.PlayCircle) {
                    ChoiceRow(
                        "لو التورنت فيه أكتر من جودة",
                        listOf("ask" to "اسألني", "best" to "أعلى جودة", "smallest" to "أقل حجم"),
                        Settings.qualityPref(context),
                    ) { Settings.setQualityPref(context, it); changed() }
                    ChoiceRow(
                        "سرعة التشغيل الافتراضية",
                        listOf("0.75" to "0.75x", "1.0" to "1x", "1.25" to "1.25x", "1.5" to "1.5x"),
                        Settings.defaultSpeed(context).toString(),
                    ) { Settings.setDefaultSpeed(context, it.toFloat()); changed() }
                    SwitchRow("الوضع السلس دايماً", "يحمّل جزء أكبر قبل ما يشغّل عشان التقطيع يقل", Settings.smoothDefault(context)) {
                        Settings.setSmoothDefault(context, it); changed()
                    }
                    SwitchRow("الصوت العربي لوحده", "لو الفيلم فيه صوت عربي (مدبلج)، يشتغل بيه على طول", Settings.arabicAudio(context)) {
                        Settings.setArabicAudio(context, it); changed()
                    }
                    SwitchRow("إشعار بالجديد في قنوات تليجرام", "كل ربع ساعة تقريباً: لو نزل فيديو جديد في قنواتك يبعتلك إشعار", Settings.tgNotify(context)) {
                        Settings.setTgNotify(context, it); changed()
                    }
                    SwitchRow("كمّل من آخر دقيقة وقفت عندها", null, Settings.resume(context)) {
                        Settings.setResume(context, it); changed()
                    }
                }

                SettingsGroup("الترجمة", Icons.Rounded.ClosedCaption) {
                    ChoiceRow(
                        "لغة الترجمة المفضّلة",
                        listOf("ar" to "عربي", "en" to "إنجليزي", "off" to "من غير ترجمة"),
                        Settings.subLang(context),
                    ) { Settings.setSubLang(context, it); changed() }
                    ChoiceRow(
                        "حجم الخط",
                        listOf("0.85" to "صغير", "1.0" to "عادي", "1.3" to "كبير", "1.6" to "كبير جداً"),
                        Settings.subScale(context).toString(),
                    ) { Settings.setSubScale(context, it.toFloat()); changed() }
                    ChoiceRow(
                        "لون الخط",
                        listOf("white" to "أبيض", "yellow" to "أصفر"),
                        Settings.subColor(context),
                    ) { Settings.setSubColor(context, it); changed() }
                    SwitchRow("خلفية غامقة ورا الترجمة", "بتخليها أوضح فوق المشاهد الفاتحة", Settings.subBackground(context)) {
                        Settings.setSubBackground(context, it); changed()
                    }
                    SwitchRow("جيب ترجمة من النت تلقائي", "لو الفيديو مفيهوش ترجمة باللغة المفضّلة", Settings.autoSubs(context)) {
                        Settings.setAutoSubs(context, it); changed()
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("مفتاح OpenSubtitles")
                            Text(if (Settings.osKey(context).isBlank()) "مش متحط" else "متحط ✓ • بيجيب ترجمة متظبطة على النسخة بالظبط", color = Muted, fontSize = 12.sp)
                        }
                        TextButton(onClick = { editOsKey = true }) { Text("تعديل", color = Accent) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("مفتاح TMDB (البحث الذكي)")
                            Text(if (Settings.tmdbKey(context).isBlank()) "مش متحط • بيخلّي البحث يلاقي الفيلم بالظبط حتى لو كتبته بالعربي" else "متحط ✓", color = Muted, fontSize = 12.sp)
                        }
                        TextButton(onClick = { editTmdb = true }) { Text("تعديل", color = Accent) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("مفتاح SubDL")
                            Text(if (Settings.subdlKey(context).isBlank()) "مش متحط" else "متحط ✓", color = Muted, fontSize = 12.sp)
                        }
                        TextButton(onClick = { editKey = true }) { Text("تعديل", color = Accent) }
                    }
                }

                SettingsGroup("التحميل", Icons.Rounded.Download) {
                    ChoiceRow(
                        "أقصى سرعة تحميل",
                        listOf("0" to "من غير حد", "500" to "500 ك.ب/ث", "1024" to "1 م.ب/ث", "3072" to "3 م.ب/ث"),
                        Settings.rateLimitKb(context).toString(),
                    ) {
                        Settings.setRateLimitKb(context, it.toInt()); TorrentEngine.applyRateLimit(it.toInt()); changed()
                    }
                    SwitchRow("حمّل على الواي فاي بس", "عشان ميسحبش من باقة الموبايل", Settings.wifiOnly(context)) {
                        Settings.setWifiOnly(context, it); changed()
                    }
                }

                SettingsGroup("السيرفر (TorrServer)", Icons.Rounded.Dns) {
                    SwitchRow("شغّل من السيرفر", "السيرفر هو اللي بيحمّل التورنت، والموبايل بيتفرج بس — محتاج Amnezia شغال", Settings.serverOn(context)) {
                        Settings.setServerOn(context, it); changed()
                    }
                    ChoiceRow(
                        "توفير الباقة (السيرفر بيصغّر الفيديو)",
                        listOf("orig" to "الأصلية", "480" to "موفّر 480p", "360" to "موفّر جداً 360p"),
                        Settings.saverProfile(context),
                    ) { Settings.setSaverProfile(context, it); changed() }
                    SwitchRow(
                        "توفير في المتصفح",
                        "متصفح «بث» يعدّي من السيرفر، والسيرفر بيصغّر الصور ويضغط الصفحات (محتاج VPN شغال)",
                        Settings.browserSaver(context),
                    ) { Settings.setBrowserSaver(context, it); changed() }
                    var meterTick by remember { mutableIntStateOf(0) }
                    val thisMonth = remember(meterTick) { DataMeter.month(0) }
                    val lastMonth = remember(meterTick) { DataMeter.month(1) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("استهلاك الباقة من السيرفر")
                            Text("الشهر ده: ${formatSize(thisMonth)}  •  اللي فات: ${formatSize(lastMonth)}", color = Muted, fontSize = 12.sp)
                        }
                        TextButton(onClick = { DataMeter.reset(); meterTick++ }) { Text("صفّر", color = Accent) }
                    }
                    var url by remember { mutableStateOf(ServerApi.url) }
                    var user by remember { mutableStateOf(ServerApi.user) }
                    var pass by remember { mutableStateOf(ServerApi.password) }
                    var testMsg by remember { mutableStateOf<String?>(null) }
                    val sc = rememberCoroutineScope()
                    OutlinedTextField(value = url, onValueChange = { url = it; ServerApi.url = it }, label = { Text("العنوان") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr))
                    OutlinedTextField(value = user, onValueChange = { user = it; ServerApi.user = it }, label = { Text("اليوزر") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr))
                    OutlinedTextField(value = pass, onValueChange = { pass = it; ServerApi.password = it }, label = { Text("الباسورد") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = {
                            testMsg = "بيجرّب…"
                            sc.launch {
                                testMsg = runCatching { "متصل ✓ — " + ServerApi.test() }
                                    .getOrElse { "مش متصل: " + (it.message ?: "اتأكد إن Amnezia شغال") }
                            }
                        }, shape = RoundedCornerShape(12.dp)) { Text("اختبار الاتصال", color = Ivory) }
                        Spacer(Modifier.width(10.dp))
                        testMsg?.let { Text(it, color = if (it.startsWith("متصل")) Accent else Muted, fontSize = 13.sp, modifier = Modifier.weight(1f)) }
                    }
                }

                SettingsGroup("التخزين", Icons.Rounded.Storage) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("مكتبتي")
                            Text(formatSize(libSize), color = Muted, fontSize = 12.sp)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("الملفات المؤقتة")
                            Text(formatSize(cacheSize), color = Muted, fontSize = 12.sp)
                        }
                        TextButton(onClick = {
                            TorrentEngine.wipeAllUnfinished()
                            java.io.File(context.cacheDir, "subs-utf8").deleteRecursively()
                            changed()
                            Toast.makeText(context, "اتمسحت الملفات المؤقتة", Toast.LENGTH_SHORT).show()
                        }) { Text("امسحها", color = Accent) }
                    }
                }

                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Ornament() }
                Text("بث • نسخة ${appVersion(context)}", color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
        }
    }

    if (editTmdb) KeyDialog("مفتاح TMDB", Settings.tmdbKey(context), onSave = { Settings.setTmdbKey(context, it); editTmdb = false; changed() }) { editTmdb = false }
    if (editOsKey) KeyDialog("مفتاح OpenSubtitles", Settings.osKey(context), onSave = { Settings.setOsKey(context, it); editOsKey = false; changed() }) { editOsKey = false }
    if (editKey) {
        var key by remember { mutableStateOf(Settings.subdlKey(context)) }
        AlertDialog(
            onDismissRequest = { editKey = false },
            containerColor = Bg,
            title = { Text("مفتاح SubDL", fontFamily = Ruqaa) },
            text = {
                OutlinedTextField(
                    value = key, onValueChange = { key = it }, singleLine = true,
                    placeholder = { Text("subdl_…") },
                    textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                )
            },
            confirmButton = { TextButton(onClick = { Settings.setSubdlKey(context, key); editKey = false; changed() }) { Text("حفظ", color = Accent) } },
            dismissButton = { TextButton(onClick = { editKey = false }) { Text("إلغاء") } },
        )
    }
}

@Composable
private fun KeyDialog(title: String, initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var key by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Bg,
        title = { Text(title, fontFamily = Ruqaa) },
        text = {
            OutlinedTextField(
                value = key, onValueChange = { key = it }, singleLine = true,
                textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
            )
        },
        confirmButton = { TextButton(onClick = { onSave(key) }) { Text("حفظ", color = Accent) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } },
    )
}

private fun appVersion(c: Context): String =
    runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: ""

@Composable
private fun SettingsGroup(title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(Card, RoundedCornerShape(14.dp)).border(1.dp, Line, RoundedCornerShape(14.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = Accent)
            Spacer(Modifier.width(8.dp))
            Text(title, fontFamily = Ruqaa, fontSize = 21.sp, color = Accent)
        }
        content()
    }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChoiceRow(title: String, options: List<Pair<String, String>>, selected: String, onPick: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (value, label) ->
                val on = value == selected || (value.toFloatOrNull() != null && value.toFloatOrNull() == selected.toFloatOrNull())
                Text(
                    label, color = if (on) OnAccent else Ivory, fontSize = 14.sp,
                    modifier = Modifier.clip(RoundedCornerShape(18.dp)).background(if (on) Accent else Card2)
                        .border(1.dp, if (on) Accent else Line, RoundedCornerShape(18.dp))
                        .clickable { onPick(value) }.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(title: String, sub: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { onChange(!checked) }) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (sub != null) Text(sub, color = Muted, fontSize = 12.sp)
        }
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedThumbColor = OnAccent, checkedTrackColor = Accent, uncheckedTrackColor = Card2, uncheckedBorderColor = Line),
        )
    }
}

// ───────────────────────── Loading / errors / file picker ─────────────────────────

@Composable
fun LoadingScreen(message: String, onCancel: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Emblem(70.dp)
        Spacer(Modifier.height(22.dp))
        CircularProgressIndicator(color = Accent)
        Spacer(Modifier.height(20.dp))
        var secs by remember(message) { mutableIntStateOf(0) }
        LaunchedEffect(message) { while (true) { delay(1000); secs++ } }
        Text(message, textAlign = TextAlign.Center, fontSize = 17.sp)
        Text("$secs ث", color = Accent, fontSize = 14.sp)
        Spacer(Modifier.height(6.dp))
        Text("ممكن ياخد لحد دقيقة حسب عدد الناس اللي بتشاركه", color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        TextButton(onClick = onCancel) { Text("إلغاء", color = Accent) }
    }
}

@Composable
fun FailedScreen(message: String, onBack: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Rounded.ErrorOutline, null, tint = Accent, modifier = Modifier.size(54.dp))
        Spacer(Modifier.height(14.dp))
        Text(message, textAlign = TextAlign.Center, fontSize = 16.sp)
        Spacer(Modifier.height(22.dp))
        Button(onClick = onBack, shape = RoundedCornerShape(12.dp)) { Text("رجوع") }
    }
}

@Composable
fun PickScreen(files: List<TorrentFileEntry>, onBack: () -> Unit, onPick: (TorrentFileEntry) -> Unit) {
    Box(Modifier.fillMaxSize().statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.Rounded.ChevronRight, "رجوع", tint = Ivory) }
                Text("اختار الفيديو", fontFamily = Ruqaa, fontSize = 28.sp, color = Accent)
            }
            Text("التورنت فيه أكتر من فيديو — مترتبين من أعلى جودة", color = Muted)
            Spacer(Modifier.height(16.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(files) { f ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Card)
                            .border(1.dp, Line, RoundedCornerShape(12.dp)).clickable { onPick(f) }.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            f.quality ?: "فيديو", color = OnAccent, fontSize = 12.sp,
                            modifier = Modifier.background(Accent, RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(f.name, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                            Text(formatSize(f.size), color = Muted, fontSize = 13.sp)
                        }
                        Icon(Icons.Rounded.PlayCircle, null, tint = Accent)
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
