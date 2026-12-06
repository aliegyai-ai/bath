package com.ali.bath

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A site the user searches in. [search] holds {q} where the search words go; null = bookmark only. */
data class Site(val id: String, val name: String, val home: String, val search: String?) {
    val host: String get() = runCatching { Uri.parse(home).host.orEmpty().removePrefix("www.") }.getOrDefault("")
    fun searchUrl(q: String) = search?.replace("{q}", URLEncoder.encode(q, "UTF-8"))
}

object Sites {
    val list = MutableStateFlow<List<Site>>(emptyList())

    private val DEFAULTS = listOf(
        Site("archive", "أرشيف الإنترنت", "https://archive.org", "https://archive.org/search?query={q}"),
        Site("gutenberg", "كتب جوتنبرج", "https://www.gutenberg.org", "https://www.gutenberg.org/ebooks/search/?query={q}"),
        Site("commons", "صور ويكيميديا", "https://commons.wikimedia.org", "https://commons.wikimedia.org/w/index.php?search={q}"),
    )

    fun init(c: Context) {
        val json = Settings.sitesJson(c)
        list.value = if (json == null) DEFAULTS else runCatching {
            val a = JSONArray(json)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Site(o.getString("id"), o.getString("name"), o.getString("home"), o.optString("search").ifBlank { null })
            }
        }.getOrDefault(DEFAULTS)
    }

    private fun save(c: Context) {
        val a = JSONArray()
        list.value.forEach { s ->
            a.put(JSONObject().put("id", s.id).put("name", s.name).put("home", s.home).put("search", s.search ?: ""))
        }
        Settings.setSitesJson(c, a.toString())
    }

    fun add(c: Context, s: Site) {
        list.value = list.value.filterNot { it.id == s.id || (it.host == s.host && it.search == s.search) } + s
        save(c)
    }

    fun remove(c: Context, s: Site) { list.value = list.value.filterNot { it.id == s.id }; save(c) }

    fun move(c: Context, s: Site, by: Int) {
        val l = list.value.toMutableList()
        val i = l.indexOf(s); val j = (i + by).coerceIn(0, l.size - 1)
        if (i < 0 || i == j) return
        l.removeAt(i); l.add(j, s); list.value = l; save(c)
    }

    private val SEARCH_KEYS = listOf("q", "query", "search", "s", "keyword", "keywords", "k", "term", "search_query", "searchterm", "text", "f_search", "name", "title", "wd")

    /**
     * Works out a site's search link from a page the user reached by searching on it:
     * the search words in the address are replaced by {q}. [words] helps when known.
     */
    fun detectTemplate(url: String, words: String? = null): String? {
        val uri = Uri.parse(url)
        if (!words.isNullOrBlank()) {
            val enc = URLEncoder.encode(words, "UTF-8")
            listOf(enc, enc.replace("+", "%20"), Uri.encode(words), words).forEach { w ->
                if (url.contains(w)) return url.replace(w, "{q}")
            }
        }
        for (k in SEARCH_KEYS) {
            val v = runCatching { uri.getQueryParameter(k) }.getOrNull()
            if (!v.isNullOrBlank()) {
                val b = uri.buildUpon().clearQuery()
                uri.queryParameterNames.forEach { n ->
                    if (n == k) b.appendQueryParameter(n, "QQQ") else uri.getQueryParameter(n)?.let { b.appendQueryParameter(n, it) }
                }
                return b.build().toString().replace("QQQ", "{q}")
            }
        }
        // Path-style search: /search/<words>/…
        val segs = uri.pathSegments
        val i = segs.indexOfFirst { it.equals("search", true) || it.equals("s", true) || it.equals("find", true) }
        if (i >= 0 && i + 1 < segs.size) {
            val b = uri.buildUpon().path("")
            segs.forEachIndexed { j, seg -> b.appendPath(if (j == i + 1) "QQQ" else seg) }
            return b.build().toString().replace("QQQ", "{q}")
        }
        return null
    }
}


// ───────────────────────── Ad & popup blocking ─────────────────────────

private val AD_HOSTS = listOf(
    "doubleclick.net", "googlesyndication.com", "googleadservices.com", "google-analytics.com", "googletagmanager.com",
    "adservice.google.com", "popads.net", "popcash.net", "propellerads.com", "propellerclick.com", "exoclick.com",
    "exosrv.com", "adsterra.com", "adsterratools.com", "juicyads.com", "trafficjunky.net", "hilltopads.net",
    "adcash.com", "onclickads.net", "onclkds.com", "clickadu.com", "mgid.com", "taboola.com", "outbrain.com",
    "revcontent.com", "zedo.com", "adnxs.com", "rubiconproject.com", "pubmatic.com", "criteo.com", "criteo.net",
    "amazon-adsystem.com", "adform.net", "smartadserver.com", "yllix.com", "a-ads.com", "coinzilla.com",
    "bitmedia.io", "ad-maven.com", "admaven.com", "monetag.com", "galaksion.com", "richpush.co", "pushame.com",
    "evadav.com", "realsrv.com", "tsyndicate.com", "lijit.com", "33across.com", "scorecardresearch.com",
    "moatads.com", "adskeeper.com", "highperformanceformat.com", "profitabledisplaynetwork.com", "dolohen.com",
    "betterads.co", "ads.yahoo.com", "media.net", "infolinks.com", "bidvertiser.com",
)

private fun isAd(host: String?): Boolean {
    val h = host?.lowercase() ?: return false
    return AD_HOSTS.any { h == it || h.endsWith(".$it") }
}

private fun rootDomain(host: String?): String {
    val parts = host.orEmpty().lowercase().removePrefix("www.").split('.')
    return if (parts.size >= 2) parts.takeLast(2).joinToString(".") else host.orEmpty()
}

private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"

// ───────────────────────── Browse screen ─────────────────────────

/** One open tab: a site (or a plain address) and where it currently is. */
class BrowseTab(val title: String, val site: Site?, startUrl: String) {
    var url by mutableStateOf(startUrl)
    var webView: WebView? = null
    var loading by mutableStateOf(true)
}

/** Kept by the app while you go to the player and back, so the browser comes back as it was. */
class BrowseState(val query: String?, val tabs: List<BrowseTab>) {
    var selected by mutableIntStateOf(0)
    var second by mutableIntStateOf(if (tabs.size > 1) 1 else -1)
}

fun browseSearch(query: String, sites: List<Site>): BrowseState =
    BrowseState(query, sites.filter { it.search != null }.map { BrowseTab(it.name, it, it.searchUrl(query)!!) })

fun browseUrl(url: String, site: Site? = null): BrowseState {
    val u = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
    return BrowseState(null, listOf(BrowseTab(site?.name ?: Uri.parse(u).host.orEmpty().removePrefix("www."), site, u)))
}

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowseScreen(
    state: BrowseState,
    onClose: () -> Unit,
    onNewSearch: (String) -> Unit,
    onMagnet: (String) -> Unit,
    onTorrentBytes: (ByteArray, String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var desktop by remember { mutableStateOf(Settings.desktopMode(context)) }
    var stay by remember { mutableStateOf(Settings.stayOnSite(context)) }
    var addSiteFor by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var field by remember { mutableStateOf(state.query ?: state.tabs.firstOrNull()?.url.orEmpty()) }
    var split by remember { mutableStateOf(false) }
    val wide = isWide()
    val current = state.tabs.getOrNull(state.selected)

    LaunchedEffect(message) { if (message != null) { kotlinx.coroutines.delay(2500); message = null } }

    fun fetchTorrent(url: String, referer: String?) {
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching {
                    val c = URL(url).openConnection() as HttpURLConnection
                    c.setRequestProperty("User-Agent", if (desktop) DESKTOP_UA else WebSettings.getDefaultUserAgent(context))
                    CookieManager.getInstance().getCookie(url)?.let { c.setRequestProperty("Cookie", it) }
                    referer?.let { c.setRequestProperty("Referer", it) }
                    c.instanceFollowRedirects = true
                    c.inputStream.use { it.readBytes() }.takeIf { it.isNotEmpty() && it[0] == 'd'.code.toByte() }
                }.getOrNull()
            }
            if (bytes != null) onTorrentBytes(bytes, Uri.parse(url).lastPathSegment ?: "torrent")
            else message = "معرفتش أجيب ملف التورنت ده"
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun makeWebView(ctx: Context, tab: BrowseTab): WebView = WebView(ctx).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.setSupportMultipleWindows(true)   // so we can refuse popups
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.mediaPlaybackRequiresUserGesture = true
        if (desktop) settings.userAgentString = DESKTOP_UA
        setBackgroundColor(android.graphics.Color.parseColor("#2A0C11"))
        val home = rootDomain(Uri.parse(tab.site?.home ?: tab.url).host)

        webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                // Popups: never open a new window. If the user tapped a real link, open it here instead.
                if (isUserGesture) {
                    val href = view?.hitTestResult?.extra
                    if (href != null && (href.startsWith("http") || href.startsWith("magnet:"))) {
                        if (href.startsWith("magnet:")) onMagnet(href) else if (!isAd(Uri.parse(href).host)) view.loadUrl(href)
                    }
                }
                return false
            }
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                val s = u.toString()
                return when {
                    u.scheme == "magnet" -> { onMagnet(s); true }
                    u.path?.endsWith(".torrent", true) == true -> { fetchTorrent(s, view.url); true }
                    u.scheme != "http" && u.scheme != "https" -> true          // intent://, market:// …
                    isAd(u.host) -> true
                    // "Stay on the site": block automatic redirects to other sites.
                    stay && !request.hasGesture() && rootDomain(u.host) != home && request.isForMainFrame -> {
                        message = "منعت تحويل لموقع تاني"; true
                    }
                    else -> false
                }
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (isAd(request.url.host)) WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))) else null

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) { tab.loading = true; tab.url = url }
            override fun onPageFinished(view: WebView, url: String) {
                tab.loading = false; tab.url = url
                // In «توفير الباقة», make the copies the server can shrink stand out.
                if (Settings.serverOn(view.context) && Settings.saverProfile(view.context) != "orig") view.evaluateJavascript(SAVER_MARK_JS, null)
            }
        }
        setDownloadListener { url, _, _, mime, _ ->
            if (mime == "application/x-bittorrent" || url.endsWith(".torrent", true)) fetchTorrent(url, this.url)
            else message = "الملف ده مش تورنت"
        }
        loadUrl(tab.url)
        tab.webView = this
    }

    @Composable
    fun Pane(tab: BrowseTab, modifier: Modifier) {
        Box(modifier) {
            key(tab, desktop, stay) {
                AndroidView(factory = { makeWebView(it, tab) }, modifier = Modifier.fillMaxSize(),
                    onRelease = { it.stopLoading(); it.destroy(); if (tab.webView === it) tab.webView = null })
            }
            if (tab.loading) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter), color = Accent, trackColor = Color.Transparent)
        }
    }

    androidx.activity.compose.BackHandler {
        val wv = current?.webView
        if (wv != null && wv.canGoBack()) wv.goBack() else onClose()
    }

    Column(Modifier.fillMaxSize().background(Bg).systemBarsPadding().imePadding()) {
        // Search / address bar
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "اقفل المتصفح", tint = Ivory) }
            OutlinedTextField(
                value = field, onValueChange = { field = it },
                modifier = Modifier.weight(1f).height(52.dp),
                singleLine = true,
                leadingIcon = { Icon(Icons.Rounded.Search, null, tint = Muted) },
                textStyle = LocalTextStyle.current.copy(fontSize = 14.sp, textDirection = TextDirection.Content),
                shape = RoundedCornerShape(26.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { if (field.isNotBlank()) onNewSearch(field.trim()) }),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent, unfocusedBorderColor = Line,
                    focusedContainerColor = Card, unfocusedContainerColor = Card),
            )
        }
        // Tools
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { current?.webView?.takeIf { it.canGoBack() }?.goBack() }) { Icon(Icons.Rounded.ChevronRight, "رجوع", tint = Ivory) }
            IconButton(onClick = { current?.webView?.takeIf { it.canGoForward() }?.goForward() }) { Icon(Icons.Rounded.ChevronLeft, "تقديم", tint = Ivory) }
            IconButton(onClick = { current?.webView?.reload() }) { Icon(Icons.Rounded.Refresh, "تحديث", tint = Ivory) }
            Text(
                current?.url?.let { Uri.parse(it).host?.removePrefix("www.") }.orEmpty(), color = Muted, fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { addSiteFor = current?.url }) { Icon(Icons.Rounded.StarBorder, "ضيفه لمواقع البحث", tint = Accent) }
            IconButton(onClick = {
                stay = !stay; Settings.setStayOnSite(context, stay)
                message = if (stay) "«خليك في الموقع» شغال: مفيش تحويل لمواقع تانية" else "«خليك في الموقع» مقفول"
            }) { Icon(if (stay) Icons.Rounded.Shield else Icons.Rounded.RemoveModerator, "خليك في الموقع", tint = if (stay) Accent else Muted) }
            IconButton(onClick = {
                desktop = !desktop; Settings.setDesktopMode(context, desktop)
                message = if (desktop) "نسخة الكمبيوتر" else "نسخة الموبايل"
            }) { Icon(if (desktop) Icons.Rounded.DesktopWindows else Icons.Rounded.PhoneAndroid, "نسخة الكمبيوتر", tint = if (desktop) Accent else Ivory) }
            if (wide && state.tabs.size > 1) IconButton(onClick = { split = !split }) {
                Icon(Icons.Rounded.VerticalSplit, "موقعين جنب بعض", tint = if (split) Accent else Ivory)
            }
        }
        // One tab per site
        if (state.tabs.size > 1) {
            ScrollableTabRow(
                selectedTabIndex = state.selected, containerColor = Bg, contentColor = Accent, edgePadding = 8.dp,
                divider = { HorizontalDivider(color = Line) },
            ) {
                state.tabs.forEachIndexed { i, t ->
                    Tab(selected = i == state.selected, onClick = { state.selected = i }, text = {
                        Text(t.title, color = if (i == state.selected) Accent else Ivory, maxLines = 1)
                    })
                }
            }
        }
        if (state.tabs.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("مفيش مواقع فيها بحث لسه.\nافتح موقع ودوّر فيه، وبعدين دوس ⭐.", color = Muted)
            }
        } else if (split && wide && state.tabs.size > 1) {
            val other = (if (state.second == state.selected || state.second < 0) (state.selected + 1) % state.tabs.size else state.second)
            Row(Modifier.fillMaxSize()) {
                Pane(state.tabs[state.selected], Modifier.weight(1f).fillMaxHeight())
                VerticalDivider(color = Line)
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Row(Modifier.fillMaxWidth().background(Card).padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(state.tabs[other].title, color = Accent, modifier = Modifier.weight(1f))
                        TextButton(onClick = { state.second = (other + 1) % state.tabs.size }) { Text("الموقع اللي بعده", color = Muted) }
                    }
                    Pane(state.tabs[other], Modifier.fillMaxSize())
                }
            }
        } else {
            current?.let { Pane(it, Modifier.fillMaxSize()) }
        }
    }

    message?.let {
        Box(Modifier.fillMaxSize().padding(bottom = 40.dp), contentAlignment = Alignment.BottomCenter) {
            Text(it, color = Ivory, modifier = Modifier.background(Color(0xE62A0C11), RoundedCornerShape(12.dp))
                .border(1.dp, Accent, RoundedCornerShape(12.dp)).padding(horizontal = 16.dp, vertical = 8.dp))
        }
    }

    addSiteFor?.let { url ->
        AddSiteDialog(url = url, words = state.query, onDismiss = { addSiteFor = null }) { site ->
            Sites.add(context, site); addSiteFor = null
            message = if (site.search != null) "اتضاف «${site.name}» لمواقع البحث" else "اتضاف «${site.name}» لمواقعك"
        }
    }
}

@Composable
fun AddSiteDialog(url: String, words: String?, onDismiss: () -> Unit, onSave: (Site) -> Unit) {
    val uri = Uri.parse(url)
    val home = "${uri.scheme ?: "https"}://${uri.host.orEmpty()}"
    var name by remember { mutableStateOf(uri.host.orEmpty().removePrefix("www.").substringBefore('.').replaceFirstChar { it.uppercase() }) }
    var template by remember { mutableStateOf(Sites.detectTemplate(url, words).orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Bg,
        title = { Text("ضيف الموقع لمواقعك", fontFamily = Ruqaa) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("الاسم") }, singleLine = true)
                if (template.isNotBlank()) {
                    Text("لقيت طريقة البحث في الموقع ده ✓ — هيدخل في البحث الموحّد.", color = Accent, fontSize = 13.sp)
                } else {
                    Text(
                        "عشان الموقع يدخل في البحث: دوّر فيه على أي كلمة الأول، وبعدين دوس ⭐ تاني من صفحة النتايج. ولو ضفته دلوقتي هيتحفظ كموقع مفضّل بس.",
                        color = Muted, fontSize = 13.sp,
                    )
                }
                OutlinedTextField(
                    value = template, onValueChange = { template = it }, label = { Text("رابط البحث ({q} = كلمة البحث)") },
                    textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr, fontSize = 12.sp), maxLines = 3,
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                val t = template.trim().takeIf { it.contains("{q}") }
                onSave(Site("u" + (home + (t ?: "")).hashCode(), name.ifBlank { uri.host.orEmpty() }, home, t))
            }, shape = RoundedCornerShape(12.dp)) { Text("حفظ") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } },
    )
}

/** The row of the user's sites on the home screen. */
@kotlin.OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun SitesRow(onOpen: (Site) -> Unit, onAdd: () -> Unit) {
    val context = LocalContext.current
    val sites by Sites.list.collectAsState()
    var editing by remember { mutableStateOf<Site?>(null) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        sites.forEach { s ->
            Row(
                Modifier.clip(RoundedCornerShape(20.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(20.dp))
                    .combinedClickable(onClick = { onOpen(s) }, onLongClick = { editing = s })
                    .padding(start = 6.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(26.dp).clip(CircleShape).background(Velvet), contentAlignment = Alignment.Center) {
                    Text(s.name.take(1), color = Ivory, fontSize = 13.sp)
                }
                Spacer(Modifier.width(8.dp))
                Text(s.name, fontSize = 14.sp)
                if (s.search == null) { Spacer(Modifier.width(4.dp)); Icon(Icons.Rounded.Bookmark, null, tint = Muted, modifier = Modifier.size(14.dp)) }
            }
        }
        Row(
            Modifier.clip(RoundedCornerShape(20.dp)).border(1.dp, Accent, RoundedCornerShape(20.dp)).clickable(onClick = onAdd)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Add, null, tint = Accent, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text("ضيف موقع", color = Accent, fontSize = 14.sp)
        }
    }
    editing?.let { s ->
        AlertDialog(
            onDismissRequest = { editing = null },
            containerColor = Bg,
            title = { Text(s.name, fontFamily = Ruqaa) },
            text = { Text(if (s.search != null) "بيدخل في البحث الموحّد" else "موقع مفضّل (من غير بحث)", color = Muted) },
            confirmButton = {
                Row {
                    TextButton(onClick = { Sites.move(context, s, -1); editing = null }) { Text("قدّمه", color = Accent) }
                    TextButton(onClick = { Sites.move(context, s, 1); editing = null }) { Text("أخّره", color = Accent) }
                }
            },
            dismissButton = { TextButton(onClick = { Sites.remove(context, s); editing = null }) { Text("امسحه", color = Danger) } },
        )
    }
}


/**
 * Highlights x264 copies (720p in gold) and fades x265/HEVC/4K ones, which the server can't
 * shrink fast enough. Re-runs when the page adds results later.
 */
private const val SAVER_MARK_JS = """
(function(){
  if (window.__bathMark) return; window.__bathMark = 1;
  var good = /x\.?264|h\.?264|avc/i, best = /720p/i, bad = /x\.?265|h\.?265|hevc|2160p|\b4k\b|uhd/i;
  function mark(){
    var as = document.querySelectorAll('a:not([data-bath])');
    for (var i = 0; i < as.length; i++) {
      var a = as[i], t = (a.textContent || '') + ' ' + (a.getAttribute('title') || '');
      a.setAttribute('data-bath', '1');
      if (t.length < 8) continue;
      if (bad.test(t)) { a.style.opacity = '0.45'; }
      else if (good.test(t)) {
        a.style.outline = best.test(t) ? '2px solid #E2B45A' : '1px dashed #E2B45A';
        a.style.borderRadius = '4px';
      }
    }
  }
  mark();
  new MutationObserver(function(){ clearTimeout(window.__bathT); window.__bathT = setTimeout(mark, 300); })
    .observe(document.body, {childList: true, subtree: true});
})();
"""
