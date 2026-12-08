package com.ali.bath

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/** One result of the merged search. */
data class Hit(
    val title: String, val url: String, val siteId: String, val siteName: String,
    val size: String?, val quality: String?, val codec: String?,
) {
    val isMagnet get() = url.startsWith("magnet:")
}

/**
 * One open tab. A web page (with its own back history inside the WebView), the merged
 * results of a search ([query] != null), or a start page (empty url).
 */
/** A watch page found on the web. */
data class WebHit(val title: String, val url: String, val host: String)

class BrowseTab(
    title: String, val site: Site?, startUrl: String, val query: String? = null,
    /** «مدبلج عربي» search, and ready-made searches (several queries at once) from the home chips. */
    val dub: Boolean = false, val queries: List<String>? = null,
    /** «بحث ذكي»: the film/series picked from TMDB (only its releases are shown). */
    chosen: TmdbPick? = null,
) {
    var chosen by mutableStateOf(chosen)
    /** TMDB's matches for the words typed, to pick from. "" not asked · "…" · "ok" · "none" */
    val picks = mutableStateListOf<TmdbPick>()
    var pickState by mutableStateOf("")
    /** Show everything the sites returned, not only releases that match the picked film. */
    var showAll by mutableStateOf(false)
    /** Videos this page is playing (caught from its requests) → «▶ شغّل في بث». */
    val media = mutableStateListOf<String>()
    /** Internet Archive results. */
    val archive = mutableStateListOf<ArchiveHit>()
    /** Telegram results (the server's backup account). "" not asked · "…" · "ok" · "off" */
    val tg = mutableStateListOf<TgHit>()
    val tgChannels = mutableStateListOf<TgChannel>()
    var tgState by mutableStateOf("")
    var tgMore by mutableStateOf(false)
    /** «🌐 من النت»: watch pages found on Google (or DuckDuckGo). "" · "…" · "ok" */
    val web = mutableStateListOf<WebHit>()
    var webState by mutableStateOf("")
    var webMore by mutableStateOf(false)
    /** «مدبلج» mode hides what isn't dubbed; this shows it anyway. */
    var showNonDub by mutableStateOf(false)
    /** Results nobody shares (0 sources, or known dead) are hidden; this shows them anyway. */
    var showDead by mutableStateOf(false)
    /** Arabic audio found inside a result (server checked): magnet → true/false/null(checking). */
    val arabic = mutableStateMapOf<String, Boolean?>()
    val id = nextId++
    var title by mutableStateOf(title)
    var url by mutableStateOf(startUrl)
    var loading by mutableStateOf(false)
    /** Kept alive while you visit other parts of the app, so the page doesn't reload. */
    var webView: WebView? = null
    val isResults get() = query != null
    val isStart get() = query == null && url.isBlank()

    // Merged search
    val hits = mutableStateListOf<Hit>()
    val siteStatus = mutableStateMapOf<String, String>()   // site id → "…" / count / "✗"
    var searching by mutableStateOf(false)
    var searched = false

    // «بحث في كل حاجة» (the server's search engine)
    val found = mutableStateListOf<ServerApi.SearchHit>()
    /** "" not yet · "…" searching · "ok" · "off" (no server search → your sites instead) */
    var engine by mutableStateOf("")
    var sitesSearched by mutableStateOf(false)

    companion object { private var nextId = 1L }
}

/** The browser lives here (not in a screen), so it stays as it was while you use the rest of the app. */
object Browser {
    val tabs = mutableStateListOf<BrowseTab>()
    var selected by mutableIntStateOf(0)
    /** Tabs in the order you visited them: «رجوع» on a tab's first page goes to the one before. */
    private val visits = mutableListOf<Long>()

    val history = mutableStateListOf<Pair<String, String>>()     // title, url (newest first)
    val bookmarks = mutableStateListOf<Pair<String, String>>()

    // The screen points these at the app; pages call them.
    var onMagnet: (String) -> Unit = {}
    var onTorrentBytes: (ByteArray, String) -> Unit = { _, _ -> }
    /** Straight to playing / downloading (the result cards' ▶ and ⬇). */
    var onPlayInput: (Input) -> Unit = {}
    var onDownloadInput: (Input) -> Unit = {}
    /** Play a website's video in the app's player: (url, headers, title). */
    var onPlayWeb: (String, Map<String, String>, String) -> Unit = { _, _, _ -> }
    var message by mutableStateOf<String?>(null)
    /** «قنواتي في تليجرام» window, and the channel open in it. */
    var tgOpen by mutableStateOf(false)
    var tgChannel by mutableStateOf<TgChannel?>(null)
    /** A link you long-pressed (shows the link menu). */
    var linkMenu by mutableStateOf<String?>(null)

    private var app: Context? = null
    private var prefs: SharedPreferences? = null
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val current: BrowseTab? get() = tabs.getOrNull(selected)

    fun init(c: Context) {
        if (app != null) return
        app = c.applicationContext
        prefs = c.getSharedPreferences("browser", Context.MODE_PRIVATE)
        runCatching {
            val a = JSONArray(prefs!!.getString("tabs", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val site = Sites.list.value.firstOrNull { it.id == o.optString("s") }
                tabs += BrowseTab(
                    o.optString("t"), site, o.optString("u"), o.optString("q").ifBlank { null },
                    o.optBoolean("d"), o.optString("qs").ifBlank { null }?.split("|"),
                )
            }
            selected = prefs!!.getInt("sel", 0).coerceIn(0, (tabs.size - 1).coerceAtLeast(0))
        }
        history.addAll(readPairs("history"))
        bookmarks.addAll(readPairs("bookmarks"))
    }

    private fun readPairs(key: String): List<Pair<String, String>> = runCatching {
        val a = JSONArray(prefs!!.getString(key, "[]"))
        (0 until a.length()).map { a.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } }
    }.getOrDefault(emptyList())

    private fun writePairs(key: String, l: List<Pair<String, String>>) {
        val a = JSONArray(); l.forEach { a.put(JSONArray().put(it.first).put(it.second)) }
        prefs?.edit()?.putString(key, a.toString())?.apply()
    }

    fun save() {
        val a = JSONArray()
        tabs.forEach { t ->
            a.put(JSONObject().put("t", t.title).put("s", t.site?.id ?: "").put("u", t.url).put("q", t.query ?: "")
                .put("d", t.dub).put("qs", t.queries?.joinToString("|") ?: ""))
        }
        prefs?.edit()?.putString("tabs", a.toString())?.putInt("sel", selected)?.apply()
    }

    fun select(i: Int) {
        if (i !in tabs.indices) return
        current?.let { visits.remove(it.id); visits += it.id }
        selected = i
        save()
    }

    /** «رجوع» on a tab's first page: the tab you were on before. False if there's none. */
    fun backToPreviousTab(): Boolean {
        val cur = current ?: return false
        visits.remove(cur.id)
        while (visits.isNotEmpty()) {
            val id = visits.removeAt(visits.size - 1)
            val i = tabs.indexOfFirst { it.id == id }
            if (i >= 0) { selected = i; save(); return true }
        }
        return false
    }

    fun open(url: String, site: Site? = null, title: String? = null) {
        val u = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        add(BrowseTab(title ?: site?.name ?: Uri.parse(u).host.orEmpty().removePrefix("www."), site, u))
    }

    fun newStartTab() = add(BrowseTab("تبويب جديد", null, ""))

    /** Loads [url] in the current page tab, or a new tab if the current one isn't a page. */
    fun go(url: String) {
        val t = current
        val u = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        if (t != null && !t.isResults) {
            t.url = u
            t.title = Uri.parse(u).host.orEmpty().removePrefix("www.")
            t.webView?.loadUrl(u)
            save()
        } else open(u)
    }

    /** A search in its own tab (reusing a start-page tab): the server's engine, or your sites. */
    fun search(q: String, dub: Boolean = false) {
        val t = BrowseTab((if (dub) "🎙️ " else "بحث: ") + q, null, "", q, dub)
        val cur = current
        if (cur != null && cur.isStart) {
            tabs[selected] = t; save()
        } else add(t)
        runSearch(t)
    }

    /** Ready-made searches (home chips like «كرتون مدبلج»): several queries, dubbed first. */
    fun searchPreset(label: String, queries: List<String>) {
        val t = BrowseTab("🎙️ $label", null, "", label, false, queries)
        add(t)
        runSearch(t)
    }

    /** Same search again with «مدبلج عربي» on/off (replaces the tab). */
    fun toggleDub(tab: BrowseTab) {
        val i = tabs.indexOf(tab).takeIf { it >= 0 } ?: return
        val t = BrowseTab((if (!tab.dub) "🎙️ " else "بحث: ") + (tab.chosen?.title ?: tab.query), null, "", tab.query, !tab.dub, tab.queries, tab.chosen)
        t.pickState = tab.pickState
        tabs[i] = t; save()
        runSearch(t)
    }

    fun runSearch(tab: BrowseTab) {
        val ctx = app ?: return
        val q = tab.query ?: return
        tab.searched = true
        if (!Settings.serverOn(ctx)) { tab.engine = "off"; runSiteSearch(tab); return }
        // «بحث ذكي»: first find which film/series it is (unless already picked or a ready-made search).
        if (tab.chosen == null && tab.queries == null && Settings.tmdbKey(ctx).isNotBlank() && tab.pickState != "skip") {
            tab.pickState = "…"
            scope.launch {
                val r = Tmdb.search(ctx, q)
                if (r.isNullOrEmpty()) { tab.pickState = "none"; runEngine(tab, ctx) }
                else { tab.picks.clear(); tab.picks.addAll(r); tab.pickState = "ok" }
            }
            return
        }
        runEngine(tab, ctx)
    }

    /** The user picked the film: search its English name (+ year) and keep only its releases. */
    fun choose(tab: BrowseTab, p: TmdbPick) {
        val ctx = app ?: return
        scope.launch {
            Tmdb.english(ctx, p)
            tab.chosen = p
            tab.title = (if (tab.dub) "🎙️ " else "") + p.title.ifBlank { p.english }
            save()
            runEngine(tab, ctx)
        }
    }

    /** Search the words as typed (no film picked). */
    fun skipPick(tab: BrowseTab) {
        val ctx = app ?: return
        tab.pickState = "skip"
        runEngine(tab, ctx)
    }

    private fun runEngine(tab: BrowseTab, ctx: Context) {
        val q = tab.query ?: return
        val p = tab.chosen
        val queries = tab.queries ?: when {
            p == null -> listOf(Tmdb.normalizeDigits(q))
            p.tv -> listOf(p.english)
            else -> listOfNotNull("${p.english} ${p.year ?: ""}".trim(), p.english.takeIf { p.year != null })
        }
        tab.engine = "…"
        tab.found.clear()
        tab.arabic.clear()
        tab.archive.clear()
        // The Internet Archive, alongside (Arabic names too).
        scope.launch {
            val aq = (listOfNotNull(p?.title, p?.english, if (p == null) q else null) + (tab.queries ?: emptyList()))
                .flatMap { if (tab.dub) listOf("$it مدبلج", it) else listOf(it) }
            val r = ArchiveOrg.search(aq.distinct(), arabicOnly = tab.dub || tab.queries != null)
            tab.archive.clear(); tab.archive.addAll(r)
        }
        // Watch pages on the web, alongside.
        runWebSearch(tab, listOfNotNull(p?.title?.ifBlank { null }, if (p == null) Tmdb.normalizeDigits(q) else null, p?.english).first())
        // Telegram (the server's backup account), alongside.
        tab.tg.clear(); tab.tgChannels.clear(); tab.tgMore = false
        if (Settings.serverOn(ctx)) {
            tab.tgState = "…"
            scope.launch {
                val tq = (listOfNotNull(p?.title, p?.english, if (p == null) Tmdb.normalizeDigits(q) else null) + (tab.queries ?: emptyList())).distinct()
                val r = TgApi.search(tq, tab.dub || tab.queries != null)
                if (r == null) { tab.tgState = "off"; return@launch }
                tab.tg.addAll(r.first); tab.tgChannels.addAll(r.second)
                tab.tgState = "ok"
            }
        } else tab.tgState = "off"
        scope.launch {
            val ok = ServerApi.searchStream(queries, tab.dub) { batch ->
                withContext(Dispatchers.Main) {
                    val keep = tab.found.toMutableList().apply { addAll(batch) }
                    tab.found.clear(); tab.found.addAll(sortFound(keep, ctx, dubFirst = tab.dub || tab.queries != null))
                }
            }
            if (!ok && tab.found.isEmpty()) { tab.engine = "off"; runSiteSearch(tab); return@launch }
            tab.engine = "ok"
            probeArabic(tab, ctx)
        }
    }

    /** Releases that often carry several audio tracks (so maybe an Arabic one): checked first. */
    private val MAYBE_ARABIC = Regex("""(?i)multi|remux|dual|arab|\bar\b|عرب""")

    /** The server looks inside the best few results for an Arabic audio track. */
    private fun probeArabic(tab: BrowseTab, ctx: Context) {
        if (!Settings.arabicAudio(ctx) && !tab.dub && tab.queries == null) return
        val p = tab.chosen
        val cands = tab.found.filter { it.magnet.isNotBlank() && (p == null || tab.showAll || Tmdb.matches(it.title, p)) }
            .sortedWith(compareBy<ServerApi.SearchHit> { if (MAYBE_ARABIC.containsMatchIn(it.title)) 0 else 1 }.thenByDescending { it.seeders })
            .take(15)
        cands.forEach { tab.arabic[it.magnet] = null }
        val sem = kotlinx.coroutines.sync.Semaphore(3)
        cands.forEach { h ->
            scope.launch {
                sem.acquire()
                try {
                    val r = ServerApi.probeArabic(h.magnet)
                    tab.arabic[h.magnet] = r
                    if (r == true) {
                        val l = tab.found.toList()
                        tab.found.clear(); tab.found.addAll(sortFound(l, ctx, dubFirst = true, arabic = tab.arabic))
                    }
                } finally { sem.release() }
            }
        }
    }

    private fun sortFound(
        l: List<ServerApi.SearchHit>, ctx: Context, dubFirst: Boolean, arabic: Map<String, Boolean?> = emptyMap(),
    ): List<ServerApi.SearchHit> {
        val saver = Settings.serverOn(ctx) && Settings.saverProfile(ctx) != "orig"
        return l.sortedWith(
            compareBy<ServerApi.SearchHit> { if (arabic[it.magnet] == true) 0 else 1 }
                .thenBy { if (dubFirst && it.dub) 0 else 1 }
                .thenBy { if (saver && (it.codec == "x265" || it.quality == "2160p")) 1 else 0 }
                .thenByDescending { it.seeders },
        )
    }

    /** The key a torrent is remembered by when it's dead: its info-hash, or title+size. */
    fun deadKey(h: ServerApi.SearchHit) = btih(h.magnet) ?: "t:${h.title}|${h.size}"
    private fun btih(magnet: String) = Regex("""(?i)btih:([a-z0-9]{32,40})""").find(magnet)?.groupValues?.get(1)?.lowercase()
    fun isDead(ctx: Context, h: ServerApi.SearchHit) = deadKey(h) in Settings.dead(ctx)

    /** What ▶ last played from the results (to find another version if it turns out dead). */
    private var lastHit: Pair<BrowseTab, ServerApi.SearchHit>? = null
    private var autoTries = 0

    /**
     * The torrent just opened has nobody sharing it: remember it as dead and pick the next best
     * version of the same film from the same results. null = nothing else to try.
     */
    fun deadAndNext(input: Input?): ServerApi.SearchHit? {
        val ctx = app ?: return null
        val (tab, h) = lastHit ?: return null
        val inHash = (input as? Input.Magnet)?.let { btih(it.uri) }
        if (inHash != null && btih(h.magnet) != null && inHash != btih(h.magnet)) return null   // not from the results
        Settings.addDead(ctx, deadKey(h))
        if (++autoTries > 3) return null
        val pick = tab.chosen
        val dead = Settings.dead(ctx)
        val ok = tab.found.filter { it.seeders != 0 && deadKey(it) !in dead && (pick == null || Tmdb.matches(it.title, pick)) }
        val next = ok.firstOrNull { it.quality == h.quality } ?: ok.firstOrNull() ?: return null
        lastHit = tab to next
        return next
    }

    /** A result card's ▶ / ⬇: its magnet, or the server fetches it first. */
    fun use(h: ServerApi.SearchHit, play: Boolean, auto: Boolean = false) {
        if (!auto) autoTries = 0
        current?.let { lastHit = it to h }
        scope.launch {
            val input: Input? = if (h.magnet.isNotBlank()) Input.Magnet(h.magnet) else h.grab?.let { g ->
                message = "بيجيب الرابط من الموقع…"
                when (val r = ServerApi.grab(g)) {
                    is String -> Input.Magnet(r)
                    is ByteArray -> Input.TorrentBytes(r, h.title)
                    else -> null
                }
            }
            if (input == null) {
                val next = if (play) deadAndNext(null) else null
                if (next != null) { message = "الموقع ده مرجّعش رابط — بجرّب نسخة تانية: ${next.title.take(60)}"; use(next, play = true, auto = true) }
                else message = "الموقع ده مرجّعش رابط — جرّب نتيجة تانية"
            }
            else if (play) onPlayInput(input) else onDownloadInput(input)
        }
    }

    private fun add(t: BrowseTab) {
        current?.let { visits.remove(it.id); visits += it.id }
        tabs += t
        selected = tabs.size - 1
        save()
    }

    fun close(i: Int) {
        val t = tabs.getOrNull(i) ?: return
        t.webView?.let { (it.parent as? ViewGroup)?.removeView(it); it.destroy() }
        t.webView = null
        visits.remove(t.id)
        tabs.removeAt(i)
        if (selected >= tabs.size) selected = (tabs.size - 1).coerceAtLeast(0)
        else if (i < selected) selected--
        save()
    }

    /** The activity is going away for good: let go of the pages (tabs stay and reload later). */
    fun dropWebViews() {
        tabs.forEach { t -> t.webView?.let { (it.parent as? ViewGroup)?.removeView(it); it.destroy() }; t.webView = null }
    }

    fun closeAll() {
        while (tabs.isNotEmpty()) close(tabs.size - 1)
        visits.clear()
        save()
    }

    fun isBookmarked(url: String?) = url != null && bookmarks.any { it.second == url }

    fun toggleBookmark(title: String, url: String) {
        val i = bookmarks.indexOfFirst { it.second == url }
        if (i >= 0) { bookmarks.removeAt(i); message = "اتشالت من المفضلة" } else { bookmarks.add(0, title to url); message = "اتضافت للمفضلة ⭐" }
        writePairs("bookmarks", bookmarks)
    }

    fun clearHistory() { history.clear(); writePairs("history", history) }

    private fun addHistory(title: String, url: String) {
        if (url.isBlank() || url.startsWith("about:")) return
        if (history.firstOrNull()?.second == url) return
        history.removeAll { it.second == url }
        history.add(0, title.ifBlank { url } to url)
        while (history.size > 300) history.removeAt(history.size - 1)
        writePairs("history", history)
    }

    fun setDesktop(on: Boolean) {
        tabs.forEach { t -> t.webView?.let { wv -> wv.settings.userAgentString = if (on) DESKTOP_UA else null; wv.reload() } }
    }

    // ───────────────────────── Pages ─────────────────────────

    fun fetchTorrent(url: String, referer: String?) {
        val ctx = app ?: return
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching {
                    val c = URL(url).openConnection() as HttpURLConnection
                    c.setRequestProperty("User-Agent", if (Settings.desktopMode(ctx)) DESKTOP_UA else WebSettings.getDefaultUserAgent(ctx))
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

    /** Their result links bounce through them to the site: always allowed. */
    private val SEARCH_ENGINES = Regex("""(^|\.)(google|bing|duckduckgo|yandex|yahoo)\.""")

    /** The tab's WebView, made once and kept (survives leaving the browser screen). */
    @SuppressLint("SetJavaScriptEnabled")
    fun webViewFor(ctx: Context, tab: BrowseTab): WebView {
        tab.webView?.let { return it }
        val wv = WebView(ctx).apply {   // the activity: page pop-ups (like <select>) need it
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.setSupportMultipleWindows(true)   // so we can refuse popups
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.mediaPlaybackRequiresUserGesture = true
            if (Settings.desktopMode(ctx)) settings.userAgentString = DESKTOP_UA
            setBackgroundColor(android.graphics.Color.parseColor("#2A0C11"))
            // The site you're on (follows you when you go to another site yourself).
            var home = rootDomain(Uri.parse(tab.site?.home ?: tab.url).host)
            var onSearch = SEARCH_ENGINES.containsMatchIn(Uri.parse(tab.url).host.orEmpty())
            // Some sites (Google's results) open links from script, so the tap isn't marked as one: remember taps.
            var lastTap = 0L
            setOnTouchListener { _, e -> if (e.action == android.view.MotionEvent.ACTION_UP) lastTap = System.currentTimeMillis(); false }

            webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                    // Popups never open a window. A real tapped link opens here instead.
                    if (isUserGesture) {
                        val href = view?.hitTestResult?.extra
                        if (href != null && (href.startsWith("http") || href.startsWith("magnet:"))) {
                            if (href.startsWith("magnet:")) onMagnet(href) else if (!isAd(Uri.parse(href).host)) view.loadUrl(href)
                        }
                    }
                    return false
                }

                override fun onReceivedTitle(view: WebView, title: String?) {
                    if (!title.isNullOrBlank() && !title.startsWith("http")) tab.title = title.take(40)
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
                        // «خليك في الموقع»: no automatic redirects to other sites.
                        Settings.stayOnSite(ctx) && !request.hasGesture() && request.isForMainFrame && rootDomain(u.host) != home &&
                            System.currentTimeMillis() - lastTap > 4_000 && !onSearch -> {
                            message = "منعت تحويل لموقع تاني"; true
                        }
                        else -> false
                    }
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (isAd(request.url.host)) return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    noteMedia(tab, request.url.toString())
                    return null
                }

                override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError) {
                    if (BrowserSaver.trusts(error)) handler.proceed() else handler.cancel()
                }

                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    if (url != tab.url) tab.media.clear()
                    tab.loading = true; tab.url = url
                }

                override fun onPageFinished(view: WebView, url: String) {
                    tab.loading = false; tab.url = url
                    rootDomain(Uri.parse(url).host).takeIf { it.isNotBlank() }?.let { home = it }
                    onSearch = SEARCH_ENGINES.containsMatchIn(Uri.parse(url).host.orEmpty())
                    (view.parent as? androidx.swiperefreshlayout.widget.SwipeRefreshLayout)?.isRefreshing = false
                    addHistory(view.title.orEmpty(), url)
                    save()
                    // In «توفير الباقة», make the copies the server can shrink stand out.
                    if (Settings.serverOn(ctx) && Settings.saverProfile(ctx) != "orig") view.evaluateJavascript(SAVER_MARK_JS, null)
                }
            }
            setDownloadListener { url, _, _, mime, _ ->
                if (mime == "application/x-bittorrent" || url.endsWith(".torrent", true)) fetchTorrent(url, this.url)
                else message = "الملف ده مش تورنت"
            }
            // Long-press a link → menu (new tab, copy, play).
            setOnLongClickListener {
                val r = hitTestResult
                when (r.type) {
                    WebView.HitTestResult.SRC_ANCHOR_TYPE -> { linkMenu = r.extra; r.extra != null }
                    WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                        val m = main.obtainMessage()
                        requestFocusNodeHref(m)
                        linkMenu = m.data.getString("url") ?: r.extra
                        linkMenu != null
                    }
                    else -> false
                }
            }
            if (tab.url.isNotBlank()) loadUrl(tab.url)
        }
        tab.webView = wv
        return wv
    }

    // ───────────────────────── Videos in pages ─────────────────────────

    private val MEDIA = Regex("""\.(m3u8|mp4|webm|mkv|m4v|mov)(\?|$)""", RegexOption.IGNORE_CASE)

    /** A page asked for a video file (also inside its frames): remember it for «▶ شغّل في بث». */
    private fun noteMedia(tab: BrowseTab, url: String) {
        val path = url.substringBefore('?').lowercase()
        if (!MEDIA.containsMatchIn(url.substringBefore('#')) || path.endsWith(".ts")) return
        if (Regex("""(preview|thumb|sprite|poster|trailer-ad|/ads?/)""").containsMatchIn(path)) return
        main.post {
            if (url !in tab.media) {
                // A master playlist (m3u8) first: it has every quality.
                if (path.endsWith(".m3u8")) tab.media.add(0, url) else tab.media.add(url)
                while (tab.media.size > 12) tab.media.removeAt(tab.media.size - 1)
            }
        }
    }

    /** Plays [url] (caught in [tab]'s page) in the app's player, with the page's headers. */
    fun playMedia(tab: BrowseTab, url: String) {
        val ctx = app ?: return
        val headers = buildMap {
            put("Referer", tab.url)
            Uri.parse(tab.url).let { u -> if (u.scheme != null && u.host != null) put("Origin", "${u.scheme}://${u.host}") }
            put("User-Agent", if (Settings.desktopMode(ctx)) DESKTOP_UA else WebSettings.getDefaultUserAgent(ctx))
            CookieManager.getInstance().getCookie(url)?.let { put("Cookie", it) }
        }
        tab.webView?.evaluateJavascript("document.querySelectorAll('video,audio').forEach(function(v){try{v.pause()}catch(e){}})", null)
        onPlayWeb(url, headers, tab.title)
    }

    /** A Telegram video: the server streams it (and shrinks it in saver mode). */
    fun playTelegram(h: TgHit) {
        tgOpen = false; tgChannel = null
        onPlayWeb(TgApi.fileUrl(h), emptyMap(), h.title)
    }

    /** An Internet Archive result: find its video file and play it. */
    fun playArchive(h: ArchiveHit) {
        scope.launch {
            message = "بيجيب الفيديو من الأرشيف…"
            val url = ArchiveOrg.videoUrl(h.id)
            if (url == null) { message = "ملقيتش فيديو في الصفحة دي"; return@launch }
            message = null
            onPlayWeb(url, emptyMap(), h.title)
        }
    }

    // ───────────────────────── «🌐 من النت» ─────────────────────────

    private val WEB_JS = "(function(){var o=[];document.querySelectorAll('a h3, a.result__a').forEach(function(e){" +
        "var a=e.closest('a')||e;var t=(e.innerText||'').trim();if(t&&a.href)o.push({t:t,u:a.href})});return JSON.stringify(o)})()"

    /** Not watch pages: shops, info sites, socials, paid services (DRM), YouTube (has its own place). */
    private val NOT_WATCH = Regex("""(^|\.)(google|youtube|youtu|justwatch|imdb|wikipedia|facebook|instagram|twitter|x|tiktok|elcinema|netflix|disneyplus|disney|apple|amazon|primevideo|osn|shahid|watchit|yango|pinterest|reddit|quora|duckduckgo|bing|rottentomatoes|letterboxd|themoviedb|fandom)\.""", RegexOption.IGNORE_CASE)

    private fun realUrl(u: String): String {
        val uri = Uri.parse(u)
        return uri.getQueryParameter("uddg") ?: (if (uri.host?.contains("google.") == true && uri.path == "/url") uri.getQueryParameter("q") ?: uri.getQueryParameter("url") else null) ?: u
    }

    /** Searches the web for watch pages (in a hidden page: Google refuses searches from servers). */
    @SuppressLint("SetJavaScriptEnabled")
    fun runWebSearch(tab: BrowseTab, name: String, engine: Int = 0) {
        val ctx = app ?: return
        if (engine == 0) { tab.web.clear(); tab.webState = "…" }
        val q = "$name ${if (tab.dub || tab.queries != null) "مدبلج " else ""}مشاهدة اون لاين"
        val url = if (engine == 0) "https://www.google.com/search?hl=ar&gl=eg&num=20&q=${Uri.encode(q)}"
            else "https://html.duckduckgo.com/html/?kl=xa-ar&q=${Uri.encode(q)}"
        val wv = WebView(ctx)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        var done = false
        fun finish(raw: String?) {
            if (done) return
            done = true
            wv.stopLoading(); wv.destroy()
            val json = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
            val a = runCatching { JSONArray(json) }.getOrNull()
            val seen = tab.web.map { it.url }.toHashSet()
            val hosts = HashMap<String, Int>()
            for (i in 0 until (a?.length() ?: 0)) {
                val o = a!!.optJSONObject(i) ?: continue
                val u = realUrl(o.optString("u"))
                val host = Uri.parse(u).host?.removePrefix("www.") ?: continue
                if (!u.startsWith("http") || NOT_WATCH.containsMatchIn(host) || !seen.add(u)) continue
                if ((hosts[host] ?: 0) >= 2) continue           // a couple per site
                hosts[host] = (hosts[host] ?: 0) + 1
                tab.web += WebHit(o.optString("t").replace(Regex("\\s+"), " ").trim().take(120), u, host)
            }
            if (tab.web.isEmpty() && engine == 0) runWebSearch(tab, name, 1)     // Google said no (consent/captcha) → DuckDuckGo
            else tab.webState = "ok"
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (isAd(request.url.host)) WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))) else null
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme != "http" && request.url.scheme != "https"
            override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError) {
                if (BrowserSaver.trusts(error)) handler.proceed() else handler.cancel()
            }
            override fun onPageFinished(view: WebView, url: String) {
                main.postDelayed({ if (!done) view.evaluateJavascript(WEB_JS) { r -> if (r != null && r.length > 8) finish(r) } }, 1200)
            }
        }
        main.postDelayed({ if (!done) wv.evaluateJavascript(WEB_JS) { finish(it) } }, 15_000)
        main.postDelayed({ if (!done) finish(null) }, 18_000)
        wv.loadUrl(url)
    }

    // ───────────────────────── Merged search ─────────────────────────

    private val RELEASE = Regex("""(?i)(2160p|1080p|720p|576p|480p|4k|x\.?26[45]|h\.?26[45]|hevc|xvid|web-?dl|webrip|blu-?ray|brrip|bdrip|hdtv|\bs\d{1,2}e\d{1,2}\b|\b(19|20)\d{2}\b|\.(mkv|mp4|avi|epub|pdf))""")
    private val SIZE = Regex("""(?i)(\d+(?:[.,]\d+)?)\s?(TB|GB|MB|GiB|MiB|TiB)\b""")

    /** Your own sites: loads each one's search page in a hidden page and pulls the result links out. */
    @SuppressLint("SetJavaScriptEnabled")
    fun runSiteSearch(tab: BrowseTab) {
        val ctx = app ?: return
        val q = tab.query ?: return
        tab.searched = true
        tab.sitesSearched = true
        tab.hits.clear(); tab.siteStatus.clear()
        val sites = Sites.list.value.filter { it.search != null }
        if (sites.isEmpty()) { tab.searching = false; return }
        tab.searching = true
        var pending = sites.size
        val words = q.lowercase().split(Regex("\\s+")).filter { it.length >= 2 }
        val seen = HashSet<String>()

        sites.forEach { site ->
            tab.siteStatus[site.id] = "…"
            val wv = WebView(ctx)
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            if (Settings.desktopMode(ctx)) wv.settings.userAgentString = DESKTOP_UA
            var done = false
            var attempt: Runnable? = null

            fun finish(raw: String?, final: Boolean) {
                if (done) return
                val found = parseHits(raw, site, words).filter { seen.add(it.url) }
                if (found.isEmpty() && !final) return       // maybe a "checking your browser" page — wait
                done = true
                tab.hits += found
                tab.siteStatus[site.id] = if (found.isNotEmpty()) found.size.toString() else "✗"
                wv.stopLoading(); wv.destroy()
                if (--pending == 0) {
                    tab.searching = false
                    sortHits(tab, ctx)
                }
            }

            wv.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    if (isAd(request.url.host)) WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))) else null

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    request.url.scheme != "http" && request.url.scheme != "https"

                override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError) {
                    if (BrowserSaver.trusts(error)) handler.proceed() else handler.cancel()
                }

                override fun onPageFinished(view: WebView, url: String) {
                    attempt?.let { main.removeCallbacks(it) }
                    attempt = Runnable { if (!done) view.evaluateJavascript(EXTRACT_JS) { finish(it, false) } }
                    main.postDelayed(attempt!!, 1800)
                }
            }
            // Give up waiting after 20 s, taking whatever is there.
            main.postDelayed({ if (!done) wv.evaluateJavascript(EXTRACT_JS) { finish(it, true) } }, 20_000)
            main.postDelayed({ if (!done) finish(null, true) }, 25_000)
            wv.loadUrl(site.searchUrl(q)!!)
        }
    }

    private fun parseHits(raw: String?, site: Site, words: List<String>): List<Hit> {
        val json = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull() ?: return emptyList()
        val a = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Hit>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val title = o.optString("t").replace(Regex("\\s+"), " ").trim()
            val href = o.optString("h")
            val ctxText = o.optString("c")
            if (title.length < 6 || href.isBlank()) continue
            val lower = title.lowercase()
            val matched = words.count { lower.contains(it) || lower.replace('.', ' ').contains(it) }
            if (words.isNotEmpty() && matched * 2 < words.size) continue          // not about what you searched
            if (!RELEASE.containsMatchIn(title) && !href.startsWith("magnet:") && matched < words.size) continue
            val q = Regex("""(?i)(2160p|1080p|720p|576p|480p|4k)""").find(title)?.value?.lowercase()?.let { if (it == "4k") "2160p" else it }
            val codec = when {
                Regex("""(?i)x\.?265|h\.?265|hevc""").containsMatchIn(title) -> "x265"
                Regex("""(?i)x\.?264|h\.?264|\bavc\b""").containsMatchIn(title) -> "x264"
                else -> null
            }
            val size = SIZE.find(ctxText)?.let { m -> m.groupValues[1].replace(',', '.') + " " + m.groupValues[2].uppercase().replace("I", "i").replace("GiB", "GB").replace("MiB", "MB") }
            out += Hit(title, href, site.id, site.name, size, q, codec)
            if (out.size >= 40) break
        }
        return out
    }

    /** In «توفير الباقة», 720p x264 first and x265/4K last — the server shrinks x264 easily. */
    private fun sortHits(tab: BrowseTab, ctx: Context) {
        if (!(Settings.serverOn(ctx) && Settings.saverProfile(ctx) != "orig")) return
        fun rank(h: Hit): Int = when {
            h.quality == "2160p" -> 8
            h.codec == "x265" -> 7
            h.codec == "x264" && h.quality == "720p" -> 0
            h.codec == "x264" && h.quality == "1080p" -> 1
            h.codec == "x264" -> 2
            h.quality == "720p" -> 3
            h.quality == "480p" -> 4
            else -> 5
        }
        val sorted = tab.hits.sortedBy { rank(it) }
        tab.hits.clear(); tab.hits.addAll(sorted)
    }
}

/** Pulls likely result links (with the text around them, for the size) out of a search page. */
private const val EXTRACT_JS = """
(function(){
  var out = [], seen = {};
  var as = document.querySelectorAll('a[href]');
  for (var i = 0; i < as.length && out.length < 300; i++) {
    var a = as[i], h = a.href || '';
    if (!h || h.indexOf('javascript:') === 0 || h.indexOf('#') === h.length - 1) continue;
    var t = (a.textContent || a.getAttribute('title') || '').replace(/\s+/g, ' ').trim();
    if (t.length < 6 || t.length > 240) continue;
    if (seen[h]) continue; seen[h] = 1;
    var row = a.closest('tr, li, article, .card, .item, .result, .torrent, div');
    var c = row ? (row.innerText || '').slice(0, 400) : '';
    out.push({t: t, h: h, c: c});
  }
  return JSON.stringify(out);
})();
"""
