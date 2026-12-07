package com.ali.bath

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import coil3.compose.AsyncImage

private fun looksLikeUrl(t: String) =
    t.startsWith("http://") || t.startsWith("https://") || Regex("""^[\w-]+(\.[\w-]+)+(/\S*)?$""").matches(t)

private fun copy(ctx: Context, text: String) {
    ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("link", text))
}

/**
 * The browser. It has its own place in the bottom bar and keeps its tabs while you use the
 * rest of the app; «رجوع» only moves inside it. You leave it with ✕ (closes all tabs) or the bar.
 */
@kotlin.OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun BrowseScreen(
    onClose: () -> Unit,
    onMagnet: (String) -> Unit,
    onTorrentBytes: (ByteArray, String) -> Unit,
    onPlayInput: (Input) -> Unit,
    onDownloadInput: (Input) -> Unit,
    onPlayWeb: (String, Map<String, String>, String) -> Unit,
) {
    val context = LocalContext.current
    SideEffect {
        Browser.onMagnet = onMagnet; Browser.onTorrentBytes = onTorrentBytes
        Browser.onPlayInput = onPlayInput; Browser.onDownloadInput = onDownloadInput; Browser.onPlayWeb = onPlayWeb
    }
    val tabs = Browser.tabs
    val current = Browser.current
    var stay by remember { mutableStateOf(Settings.stayOnSite(context)) }
    var desktop by remember { mutableStateOf(Settings.desktopMode(context)) }
    var addSiteFor by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    var showBookmarks by remember { mutableStateOf(false) }
    var confirmClose by remember { mutableStateOf(false) }
    var finding by remember { mutableStateOf(false) }
    var findText by remember { mutableStateOf("") }
    var findCount by remember { mutableStateOf("") }
    var split by remember { mutableStateOf(false) }
    var second by remember { mutableIntStateOf(-1) }
    val wide = isWide()

    var field by remember { mutableStateOf("") }
    var fieldFocused by remember { mutableStateOf(false) }
    LaunchedEffect(current?.id, current?.url, current?.query) {
        if (!fieldFocused) field = current?.query ?: current?.url.orEmpty()
    }
    // «توفير في المتصفح»: go through the server when it answers (rechecked now and then).
    LaunchedEffect(Unit) { while (true) { BrowserSaver.refresh(context); kotlinx.coroutines.delay(45_000) } }
    var showSaver by remember { mutableStateOf(false) }
    LaunchedEffect(Browser.message) { if (Browser.message != null) { kotlinx.coroutines.delay(2500); Browser.message = null } }
    // A restored search tab runs its search again when you look at it.
    LaunchedEffect(current?.id) { current?.takeIf { it.isResults && !it.searched }?.let { Browser.runSearch(it) } }

    // «رجوع» never leaves the browser.
    val navState = rememberNavigationEventState(currentInfo = NavigationEventInfo.None)
    NavigationBackHandler(state = navState, isBackEnabled = true, onBackCompleted = {
        val wv = current?.webView
        when {
            Browser.linkMenu != null -> Browser.linkMenu = null
            finding -> { finding = false; wv?.clearMatches() }
            wv != null && wv.canGoBack() && current?.isResults != true -> wv.goBack()
            Browser.backToPreviousTab() -> {}
            else -> Browser.message = "انت في أول صفحة — عشان تخرج دوس ✕ أو اختار من الشريط تحت"
        }
    })

    @Composable
    fun WebPane(tab: BrowseTab, modifier: Modifier) {
        Box(modifier) {
            key(tab.id) {
                AndroidView(
                    factory = { ctx ->
                        val wv = Browser.webViewFor(ctx, tab)
                        (wv.parent as? ViewGroup)?.removeView(wv)
                        SwipeRefreshLayout(ctx).apply {
                            setColorSchemeColors(android.graphics.Color.parseColor("#E2B45A"))
                            setProgressBackgroundColorSchemeColor(android.graphics.Color.parseColor("#3A1118"))
                            addView(wv, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                            setOnRefreshListener { wv.reload() }
                            setOnChildScrollUpCallback { _, _ -> wv.scrollY > 0 }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                    // Keep the page alive (don't destroy): just take it out of this screen.
                    onRelease = { it.removeAllViews() },
                )
            }
            if (tab.loading) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter), color = Accent, trackColor = Color.Transparent)
        }
    }

    @Composable
    fun Pane(tab: BrowseTab, modifier: Modifier) {
        when {
            tab.isResults -> ResultsPane(tab, modifier)
            tab.isStart -> StartPane(modifier, onOpen = { url, site -> Browser.go(url).also { if (site != null) current?.title = site.name } })
            else -> WebPane(tab, modifier)
        }
    }

    Column(Modifier.fillMaxSize().background(Bg)) {
        // Search / address bar
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (tabs.isEmpty()) onClose() else confirmClose = true }) { Icon(Icons.Rounded.Close, "اقفل المتصفح", tint = Ivory) }
            OutlinedTextField(
                value = field, onValueChange = { field = it },
                modifier = Modifier.weight(1f).height(52.dp).onFocusChanged { fieldFocused = it.isFocused },
                singleLine = true,
                leadingIcon = { Icon(Icons.Rounded.Search, null, tint = Muted) },
                placeholder = { Text("دوّر في مواقعك أو اكتب عنوان", fontSize = 14.sp) },
                textStyle = LocalTextStyle.current.copy(fontSize = 14.sp, textDirection = TextDirection.Content),
                shape = RoundedCornerShape(26.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    val t = field.trim()
                    when {
                        t.isBlank() -> {}
                        t.startsWith("magnet:") -> onMagnet(t)
                        looksLikeUrl(t) -> Browser.go(t)
                        else -> Browser.search(t)
                    }
                }),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Accent, unfocusedBorderColor = Line,
                    focusedContainerColor = Card, unfocusedContainerColor = Card),
            )
            if (BrowserSaver.active) IconButton(onClick = { showSaver = true }) {
                Icon(Icons.Rounded.Bolt, "توفير في المتصفح شغال", tint = Accent)
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "المزيد", tint = Ivory) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Card) {
                    val cur = current
                    val url = if (cur != null && cur.webView != null && !cur.isResults && cur.url.isNotBlank()) cur.url else null
                    if (cur != null && url != null) {
                        DropdownMenuItem(
                            text = { Text(if (Browser.isBookmarked(url)) "شيلها من المفضلة" else "ضيفها للمفضلة") },
                            leadingIcon = { Icon(if (Browser.isBookmarked(url)) Icons.Rounded.Star else Icons.Rounded.StarBorder, null, tint = Accent) },
                            onClick = { menu = false; Browser.toggleBookmark(cur.title, url) },
                        )
                        DropdownMenuItem(text = { Text("ضيفه لمواقع البحث") }, leadingIcon = { Icon(Icons.Rounded.AddLink, null) },
                            onClick = { menu = false; addSiteFor = url })
                        DropdownMenuItem(text = { Text("بحث جوّه الصفحة") }, leadingIcon = { Icon(Icons.Rounded.FindInPage, null) },
                            onClick = { menu = false; finding = true })
                        DropdownMenuItem(text = { Text("انسخ الرابط") }, leadingIcon = { Icon(Icons.Rounded.ContentCopy, null) },
                            onClick = { menu = false; copy(context, url); Browser.message = "اتنسخ الرابط" })
                        HorizontalDivider(color = Line)
                    }
                    DropdownMenuItem(text = { Text("المفضلة") }, leadingIcon = { Icon(Icons.Rounded.Bookmarks, null) },
                        onClick = { menu = false; showBookmarks = true })
                    DropdownMenuItem(text = { Text("السجل") }, leadingIcon = { Icon(Icons.Rounded.History, null) },
                        onClick = { menu = false; showHistory = true })
                    HorizontalDivider(color = Line)
                    DropdownMenuItem(
                        text = { Text("خليك في الموقع") },
                        leadingIcon = { Icon(if (stay) Icons.Rounded.Shield else Icons.Rounded.RemoveModerator, null, tint = if (stay) Accent else Muted) },
                        trailingIcon = { Switch(checked = stay, onCheckedChange = null) },
                        onClick = {
                            stay = !stay; Settings.setStayOnSite(context, stay)
                            Browser.message = if (stay) "«خليك في الموقع» شغال: مفيش تحويل لمواقع تانية" else "«خليك في الموقع» مقفول"
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("نسخة الكمبيوتر") },
                        leadingIcon = { Icon(Icons.Rounded.DesktopWindows, null) },
                        trailingIcon = { Switch(checked = desktop, onCheckedChange = null) },
                        onClick = { desktop = !desktop; Settings.setDesktopMode(context, desktop); Browser.setDesktop(desktop) },
                    )
                    if (wide && tabs.size > 1) DropdownMenuItem(
                        text = { Text("تبويبين جنب بعض") },
                        leadingIcon = { Icon(Icons.Rounded.VerticalSplit, null) },
                        trailingIcon = { Switch(checked = split, onCheckedChange = null) },
                        onClick = { split = !split; menu = false },
                    )
                }
            }
        }

        // Page tools
        if (current != null && !current.isResults && !current.isStart) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { current.webView?.takeIf { it.canGoBack() }?.goBack() }) { Icon(Icons.Rounded.ChevronRight, "رجوع", tint = Ivory) }
                IconButton(onClick = { current.webView?.takeIf { it.canGoForward() }?.goForward() }) { Icon(Icons.Rounded.ChevronLeft, "تقديم", tint = Ivory) }
                IconButton(onClick = { current.webView?.reload() }) { Icon(Icons.Rounded.Refresh, "تحديث", tint = Ivory) }
                Text(
                    Uri.parse(current.url).host?.removePrefix("www.").orEmpty(), color = Muted, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (Browser.isBookmarked(current.url)) Icon(Icons.Rounded.Star, null, tint = Accent, modifier = Modifier.padding(end = 10.dp).size(18.dp))
            }
        }

        // Find in page
        if (finding && current?.webView != null) {
            val wv = current.webView!!
            DisposableEffect(wv) {
                wv.setFindListener { active, total, done -> if (done) findCount = if (total == 0) "مفيش" else "${active + 1}/$total" }
                onDispose { wv.setFindListener(null) }
            }
            Row(Modifier.fillMaxWidth().background(Card).padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = findText, onValueChange = { findText = it; wv.findAllAsync(it) },
                    modifier = Modifier.weight(1f).height(50.dp), singleLine = true,
                    placeholder = { Text("دوّر في الصفحة", fontSize = 13.sp) },
                    textStyle = LocalTextStyle.current.copy(fontSize = 14.sp, textDirection = TextDirection.Content),
                )
                Text(findCount, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 6.dp))
                IconButton(onClick = { wv.findNext(false) }) { Icon(Icons.Rounded.KeyboardArrowUp, "اللي قبله", tint = Ivory) }
                IconButton(onClick = { wv.findNext(true) }) { Icon(Icons.Rounded.KeyboardArrowDown, "اللي بعده", tint = Ivory) }
                IconButton(onClick = { finding = false; wv.clearMatches() }) { Icon(Icons.Rounded.Close, "اقفل", tint = Ivory) }
            }
        }

        // Tabs (each with ×), and + for a new one
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                tabs.forEachIndexed { i, t ->
                    val sel = i == Browser.selected
                    Row(
                        Modifier.clip(RoundedCornerShape(16.dp)).background(if (sel) Velvet else Card)
                            .border(1.dp, if (sel) Accent else Line, RoundedCornerShape(16.dp))
                            .clickable { Browser.select(i) }.padding(start = 10.dp, end = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (t.isResults) Icon(Icons.Rounded.ManageSearch, null, tint = Accent, modifier = Modifier.size(16.dp))
                        Text(t.title.ifBlank { "صفحة" }, color = if (sel) Accent else Ivory, fontSize = 13.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 130.dp).padding(horizontal = 4.dp))
                        IconButton(onClick = { Browser.close(i) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Rounded.Close, "اقفل التبويب", tint = Muted, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }
            IconButton(onClick = { Browser.newStartTab() }) { Icon(Icons.Rounded.Add, "تبويب جديد", tint = Accent) }
        }
        HorizontalDivider(color = Line)

        when {
            current == null -> StartPane(Modifier.fillMaxSize(), onOpen = { url, site -> Browser.open(url, site) })
            split && wide && tabs.size > 1 -> {
                val other = (if (second == Browser.selected || second !in tabs.indices) (Browser.selected + 1) % tabs.size else second)
                Row(Modifier.fillMaxSize()) {
                    Pane(current, Modifier.weight(1f).fillMaxHeight())
                    VerticalDivider(color = Line)
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Row(Modifier.fillMaxWidth().background(Card).padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(tabs[other].title, color = Accent, modifier = Modifier.weight(1f), maxLines = 1)
                            TextButton(onClick = {
                                var n = (other + 1) % tabs.size
                                if (n == Browser.selected) n = (n + 1) % tabs.size
                                second = n
                            }) { Text("اللي بعده", color = Muted) }
                        }
                        Pane(tabs[other], Modifier.fillMaxSize())
                    }
                }
            }
            else -> Pane(current, Modifier.fillMaxSize())
        }
    }

    // «▶ شغّل في بث»: the page is playing a video → play it in the app's player (no site ads, saver).
    var mediaPick by remember { mutableStateOf(false) }
    val pageMedia = current?.media
    if (current != null && !current.isResults && !pageMedia.isNullOrEmpty()) {
        Box(Modifier.fillMaxSize().padding(bottom = 76.dp), contentAlignment = Alignment.BottomCenter) {
            Button(
                onClick = { if (pageMedia.size == 1) Browser.playMedia(current, pageMedia[0]) else mediaPick = true },
                shape = RoundedCornerShape(24.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Bg),
                elevation = ButtonDefaults.buttonElevation(defaultElevation = 6.dp),
            ) {
                Icon(Icons.Rounded.PlayArrow, null); Spacer(Modifier.width(6.dp))
                Text("شغّل في بث" + if (pageMedia.size > 1) " (${pageMedia.size})" else "", fontSize = 16.sp)
            }
        }
    }
    if (mediaPick && current != null && !pageMedia.isNullOrEmpty()) AlertDialog(
        onDismissRequest = { mediaPick = false },
        containerColor = Bg,
        title = { Text("فيه أكتر من فيديو في الصفحة", fontFamily = Ruqaa) },
        text = {
            Column {
                pageMedia.forEachIndexed { i, u ->
                    val kind = if (u.substringBefore('?').endsWith(".m3u8", true)) "بث (كل الجودات)" else u.substringBefore('?').substringAfterLast('.').uppercase()
                    MenuRow(Icons.Rounded.PlayCircle, "فيديو ${i + 1} — $kind • ${Uri.parse(u).host?.removePrefix("www.").orEmpty()}") {
                        mediaPick = false; Browser.playMedia(current, u)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { mediaPick = false }) { Text("إلغاء") } },
    )

    Browser.message?.let {
        Box(Modifier.fillMaxSize().padding(bottom = 24.dp, start = 16.dp, end = 16.dp), contentAlignment = Alignment.BottomCenter) {
            Text(it, color = Ivory, modifier = Modifier.background(Color(0xE62A0C11), RoundedCornerShape(12.dp))
                .border(1.dp, Accent, RoundedCornerShape(12.dp)).padding(horizontal = 16.dp, vertical = 8.dp))
        }
    }

    Browser.linkMenu?.let { link ->
        val isTorrent = link.startsWith("magnet:") || Uri.parse(link).path?.endsWith(".torrent", true) == true
        AlertDialog(
            onDismissRequest = { Browser.linkMenu = null },
            containerColor = Bg,
            title = { Text(link, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr)) },
            text = {
                Column {
                    if (isTorrent) MenuRow(Icons.Rounded.PlayCircle, "شغّل / حمّل التورنت") {
                        Browser.linkMenu = null
                        if (link.startsWith("magnet:")) onMagnet(link) else Browser.fetchTorrent(link, current?.url)
                    }
                    MenuRow(Icons.Rounded.OpenInNew, "افتح في تبويب جديد") { Browser.linkMenu = null; Browser.open(link) }
                    MenuRow(Icons.Rounded.Language, "افتح هنا") { Browser.linkMenu = null; Browser.go(link) }
                    MenuRow(Icons.Rounded.ContentCopy, "انسخ الرابط") { Browser.linkMenu = null; copy(context, link); Browser.message = "اتنسخ الرابط" }
                }
            },
            confirmButton = { TextButton(onClick = { Browser.linkMenu = null }) { Text("إلغاء") } },
        )
    }

    if (showSaver) {
        var stats by remember { mutableStateOf<Pair<Long, Long>?>(null) }
        LaunchedEffect(Unit) { stats = BrowserSaver.todayStats() }
        AlertDialog(
            onDismissRequest = { showSaver = false },
            containerColor = Bg,
            icon = { Icon(Icons.Rounded.Bolt, null, tint = Accent) },
            title = { Text("توفير في المتصفح", fontFamily = Ruqaa) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("المتصفح بيعدّي من سيرفرك: الصور بتتصغّر والصفحات بتتضغط قبل ما توصلك.")
                    val st = stats
                    if (st == null) Text("بيجيب أرقام النهارده…", color = Muted)
                    else if (st.first <= 0) Text("لسه مفيش تصفح النهارده.", color = Muted)
                    else {
                        val pct = ((1 - st.second.toDouble() / st.first) * 100).toInt().coerceAtLeast(0)
                        Text("النهارده: المواقع بعتت ${formatSize(st.first)} — وصلك ${formatSize(st.second)}", color = Ivory)
                        Text("وفّرت $pct٪ (${formatSize(st.first - st.second)})", color = Accent, fontSize = 18.sp)
                    }
                    Text("مواقع البنوك والحسابات بتعدّي من غير ما تتلمس.", color = Muted, fontSize = 12.sp)
                }
            },
            confirmButton = { TextButton(onClick = { showSaver = false }) { Text("تمام") } },
        )
    }

    if (Browser.tgOpen) TgDialog()
    if (confirmClose) AlertDialog(
        onDismissRequest = { confirmClose = false },
        containerColor = Bg,
        title = { Text("تقفل المتصفح؟", fontFamily = Ruqaa) },
        text = { Text("كل التبويبات المفتوحة (${tabs.size}) هتتقفل. لو عايز ترجعلها بعدين، اختار أي حاجة من الشريط تحت بدل ✕.") },
        confirmButton = { Button(onClick = { confirmClose = false; Browser.closeAll(); onClose() }, shape = RoundedCornerShape(12.dp)) { Text("اقفل") } },
        dismissButton = { TextButton(onClick = { confirmClose = false }) { Text("خليك") } },
    )

    if (showHistory) LinksSheet(
        title = "السجل", items = Browser.history, empty = "لسه مفيش صفحات",
        onOpen = { showHistory = false; Browser.open(it) }, onDismiss = { showHistory = false },
        extra = { TextButton(onClick = { Browser.clearHistory() }) { Text("امسح السجل", color = Danger) } },
    )
    if (showBookmarks) LinksSheet(
        title = "المفضلة", items = Browser.bookmarks, empty = "مفيش صفحات مفضلة — من ⋮ دوس «ضيفها للمفضلة»",
        onOpen = { showBookmarks = false; Browser.open(it) }, onDismiss = { showBookmarks = false },
    )

    addSiteFor?.let { url ->
        AddSiteDialog(url = url, words = tabs.lastOrNull { it.isResults }?.query, onDismiss = { addSiteFor = null }) { site ->
            Sites.add(context, site); addSiteFor = null
            Browser.message = if (site.search != null) "اتضاف «${site.name}» لمواقع البحث" else "اتضاف «${site.name}» لمواقعك"
        }
    }
}

@Composable
private fun MenuRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(vertical = 12.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Accent)
        Spacer(Modifier.width(12.dp))
        Text(label, fontSize = 15.sp)
    }
}

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LinksSheet(
    title: String, items: List<Pair<String, String>>, empty: String,
    onOpen: (String) -> Unit, onDismiss: () -> Unit, extra: (@Composable () -> Unit)? = null,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Bg, contentColor = Ivory) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontFamily = Ruqaa, fontSize = 22.sp, color = Accent, modifier = Modifier.weight(1f))
                extra?.invoke()
            }
            if (items.isEmpty()) Text(empty, color = Muted, modifier = Modifier.padding(vertical = 20.dp))
            LazyColumn(Modifier.heightIn(max = 520.dp)) {
                items(items) { (t, u) ->
                    Column(Modifier.fillMaxWidth().clickable { onOpen(u) }.padding(vertical = 10.dp)) {
                        Text(t, maxLines = 1, overflow = TextOverflow.Ellipsis, style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                        Text(Uri.parse(u).host.orEmpty().removePrefix("www."), color = Muted, fontSize = 12.sp)
                    }
                    HorizontalDivider(color = Line)
                }
            }
        }
    }
}

/** A new tab: your sites and favourites. */
@Composable
private fun StartPane(modifier: Modifier, onOpen: (String, Site?) -> Unit) {
    Column(modifier.verticalScrollSafe().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SectionTitle("مواقعك")
        SitesRow(onOpen = { s -> onOpen(s.home, s) }, onAdd = { Browser.message = "افتح الموقع ودوّر فيه، وبعدين من ⋮ اختار «ضيفه لمواقع البحث»" })
        if (Browser.bookmarks.isNotEmpty()) {
            SectionTitle("المفضلة")
            Browser.bookmarks.take(12).forEach { (t, u) ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Card).clickable { onOpen(u, null) }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Star, null, tint = Accent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(t, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun Modifier.verticalScrollSafe(): Modifier = this.then(Modifier.verticalScroll(rememberScrollState()))

/** The merged results of a search over all your sites. */
@kotlin.OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ResultsPane(tab: BrowseTab, modifier: Modifier) {
    val context = LocalContext.current
    val sites by Sites.list.collectAsState()
    val saver = Settings.serverOn(context) && Settings.saverProfile(context) != "orig"
    var qual by remember(tab.id) { mutableStateOf<String?>(null) }
    val pick = tab.chosen
    val forFilm = tab.found.filter { pick == null || tab.showAll || Tmdb.matches(it.title, pick) }
    val hidden = tab.found.size - forFilm.size
    val deadSet = Settings.dead(context)
    fun alive(h: ServerApi.SearchHit) = h.seeders != 0 && Browser.deadKey(h) !in deadSet
    val deadCount = forFilm.count { !alive(it) }
    val byQual = forFilm.filter { (qual == null || it.quality == qual) && (tab.showDead || alive(it)) }
    val dubMode = tab.dub || tab.queries != null
    fun dubbed(h: ServerApi.SearchHit) = h.dub || tab.arabic.containsKey(h.magnet) && tab.arabic[h.magnet] != false
    val nonDub = if (dubMode) byQual.count { !dubbed(it) } else 0
    val shown = if (dubMode && !tab.showNonDub) byQual.filter { dubbed(it) } else byQual
    LazyColumn(modifier, state = rememberLazyListState(), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("«${tab.query}»", fontFamily = Ruqaa, fontSize = 20.sp, color = Accent, modifier = Modifier.weight(1f),
                    style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                if (tab.engine == "…" || tab.searching) CircularProgressIndicator(Modifier.size(20.dp), color = Accent, strokeWidth = 2.dp)
                else IconButton(onClick = { Browser.runSearch(tab) }) { Icon(Icons.Rounded.Refresh, "دوّر تاني", tint = Ivory) }
            }
        }

        if (tab.pickState == "…") item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Accent, strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp)); Text("بيدوّر على الفيلم…", color = Muted)
            }
        }
        if (tab.pickState == "ok" && pick == null) {
            item { Text("قصدك أنهي؟", fontFamily = Ruqaa, fontSize = 18.sp, color = Ivory) }
            items(tab.picks, key = { "p" + it.tv + it.id }) { p -> PickRow(p) { Browser.choose(tab, p) } }
            item {
                TextButton(onClick = { Browser.skipPick(tab) }) { Text("مش موجود — دوّر بالكلام ده زي ما هو", color = Accent) }
            }
        }
        if (pick != null) item {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Velvet).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AsyncImage(model = pick.poster, contentDescription = null,
                    modifier = Modifier.size(46.dp, 68.dp).clip(RoundedCornerShape(6.dp)).background(Card))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(pick.title.ifBlank { pick.english }, color = Accent, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${pick.english}${pick.year?.let { " ($it)" } ?: ""} • ${if (pick.tv) "مسلسل" else "فيلم"}", color = Muted, fontSize = 12.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TextButton(onClick = { tab.chosen = null; tab.found.clear(); tab.engine = "" }) { Text("غيّر", color = Ivory) }
            }
        }

        if (tab.engine != "off" && tab.engine != "") {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (tab.queries == null) FilterChip(
                            selected = tab.dub, onClick = { Browser.toggleDub(tab) },
                            label = { Text("🎙️ مدبلج عربي") },
                            colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Velvet, selectedLabelColor = Accent),
                        )
                        listOf(null to "كل الجودات", "720p" to "720p", "1080p" to "1080p", "2160p" to "4K").forEach { (v, l) ->
                            FilterChip(
                                selected = qual == v, onClick = { qual = v }, label = { Text(l) },
                                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Velvet, selectedLabelColor = Accent),
                            )
                        }
                    }
                    Text(
                        when (tab.engine) {
                            "…" -> if (tab.dub || tab.queries != null) "بيدوّر على المدبلج في كل المواقع… (ممكن ياخد نص دقيقة)" else "بيدوّر في كل المواقع… (ممكن ياخد نص دقيقة)"
                            else -> "لقيت ${tab.found.size} نتيجة — الأكثر مصادر الأول" + (if (saver) "، وx264 قبل x265" else "") +
                                (if (dubMode) " — بعرض المدبلج بس (${tab.found.size - nonDub})" else "")
                        },
                        color = Muted, fontSize = 12.sp,
                    )
                }
            }
            if (pick != null && hidden > 0) item {
                TextButton(onClick = { tab.showAll = !tab.showAll }) {
                    Text(if (tab.showAll) "اعرض الفيلم ده بس" else "خبّيت $hidden نتيجة مش للفيلم ده — اعرضهم", color = Accent, fontSize = 13.sp)
                }
            }
            if (dubMode) extraSections(tab)
            if (dubMode && tab.engine == "ok" && shown.isEmpty()) item {
                Text(
                    "ملقيتش تورنت مدبلج لـ «${pick?.title?.ifBlank { null } ?: pick?.english ?: tab.query}»" +
                        (if (tab.arabic.values.any { it == null }) " لسه — بيكشف الصوت جوّه النسخ…" else "") + " — بص على تليجرام والأرشيف فوق",
                    color = Ivory, fontSize = 14.sp, modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            if (dubMode && nonDub > 0) item {
                TextButton(onClick = { tab.showNonDub = !tab.showNonDub }) {
                    Text(if (tab.showNonDub) "خبّي اللي مش مدبلج" else "اعرض $nonDub نتيجة مش مدبلجة", color = Accent, fontSize = 13.sp)
                }
            }
            if (deadCount > 0 && tab.engine == "ok") item {
                TextButton(onClick = { tab.showDead = !tab.showDead }) {
                    Text(if (tab.showDead) "خبّي النتايج الميتة" else "اعرض $deadCount نتيجة ميتة (محدش بيشاركها)", color = Muted, fontSize = 12.sp)
                }
            }
            if (!dubMode && tab.engine == "ok" && shown.isEmpty()) item {
                Text("ملقيتش نتايج" + (if (qual != null) " بالجودة دي" else "") + ". جرّب كلمات أقل، أو اسم الفيلم بالإنجليزي.",
                    color = Muted, modifier = Modifier.padding(vertical = 16.dp))
            }
            items(shown, key = { "e" + it.magnet + it.grab + it.title }) { h ->
                EngineCard(h, saver, if (tab.arabic.containsKey(h.magnet)) tab.arabic[h.magnet] ?: NULL_CHECKING else null)
            }
            if (!dubMode) extraSections(tab)
            if (tab.engine == "ok" && !tab.sitesSearched) item {
                OutlinedButton(onClick = { Browser.runSiteSearch(tab) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                    Icon(Icons.Rounded.TravelExplore, null, tint = Accent); Spacer(Modifier.width(8.dp)); Text("دوّر في مواقعي كمان", color = Ivory)
                }
            }
        }

        if (tab.sitesSearched) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (tab.engine == "off") Text(
                        if (Settings.serverOn(context)) "البحث في كل المواقع مش متركّب على السيرفر — بدوّر في مواقعك" else "بدوّر في مواقعك (البحث في كل المواقع محتاج السيرفر)",
                        color = Muted, fontSize = 12.sp,
                    )
                    SectionTitle("من مواقعي")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        sites.filter { it.search != null }.forEach { s ->
                            val st = tab.siteStatus[s.id] ?: "…"
                            Row(
                                Modifier.clip(RoundedCornerShape(14.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(14.dp))
                                    .clickable { Browser.open(s.searchUrl(tab.query!!)!!, s) }.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(s.name, fontSize = 12.sp)
                                Spacer(Modifier.width(6.dp))
                                Text(st, fontSize = 12.sp, color = when (st) { "✗" -> Danger; "…" -> Muted; else -> Accent })
                            }
                        }
                    }
                }
            }
            if (!tab.searching && tab.hits.isEmpty()) item {
                Text(
                    if (sites.none { it.search != null }) "مفيش مواقع فيها بحث لسه. افتح موقع ودوّر فيه، وبعدين من ⋮ اختار «ضيفه لمواقع البحث»."
                    else "ملقيتش نتايج واضحة في مواقعك. افتح صفحة البحث في أي موقع من فوق.",
                    color = Muted, modifier = Modifier.padding(vertical = 12.dp),
                )
            }
            items(tab.hits, key = { "s" + it.url }) { h ->
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card)
                        .border(1.dp, if (saver && h.codec == "x264") Accent else Line, RoundedCornerShape(14.dp))
                        .combinedClickable(
                            onClick = { if (h.isMagnet) Browser.onMagnet(h.url) else Browser.open(h.url, sites.firstOrNull { it.id == h.siteId }, h.siteName) },
                            onLongClick = { Browser.linkMenu = h.url },
                        )
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(h.title, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        h.quality?.let { Tag(it, Ivory) }
                        h.codec?.let { Tag(it, if (it == "x264") Accent else Muted) }
                        h.size?.let { Tag(it, Ivory) }
                        if (h.isMagnet) Icon(Icons.Rounded.Link, "ماجنت", tint = Accent, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.weight(1f))
                        Text(h.siteName, color = Muted, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

/** Telegram and the Internet Archive (above the torrents in «مدبلج» mode: that's where dubbed stuff mostly lives). */
@kotlin.OptIn(ExperimentalFoundationApi::class)
private fun androidx.compose.foundation.lazy.LazyListScope.extraSections(tab: BrowseTab) {
    if (tab.tgState == "…" || tab.tgState == "ok") item { TgResults(tab) }
    if (tab.webState == "…" || tab.web.isNotEmpty()) item {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("🌐 من النت", Modifier.weight(1f))
                if (tab.webState == "…") CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Accent)
            }
            if (tab.web.isNotEmpty()) Text("افتح الصفحة وشغّل الفيلم — هيظهرلك «▶ شغّل في بث»", color = Muted, fontSize = 12.sp)
            tab.web.take(if (tab.webMore) 30 else 6).forEach { w ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(14.dp))
                        .clickable { Browser.open(w.url, null, w.title) }.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(w.title, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                        Text(w.host, color = Muted, fontSize = 12.sp, maxLines = 1)
                    }
                    Icon(Icons.Rounded.OpenInBrowser, "افتح", tint = Accent)
                }
            }
            if (!tab.webMore && tab.web.size > 6) TextButton(onClick = { tab.webMore = true }) { Text("اعرض الـ ${tab.web.size} صفحة", color = Accent, fontSize = 13.sp) }
        }
    }
    if (tab.archive.isNotEmpty()) {
        item { SectionTitle("📼 من أرشيف الإنترنت") }
        items(tab.archive, key = { "a" + it.id }) { h ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(14.dp))
                    .combinedClickable(onClick = { Browser.playArchive(h) }, onLongClick = { Browser.open(h.page, null, "الأرشيف") })
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(h.title, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                    Text("أرشيف الإنترنت • ${h.downloads} مشاهدة" + (if (h.year.isNotBlank()) " • ${h.year}" else ""), color = Muted, fontSize = 12.sp)
                }
                FilledIconButton(onClick = { Browser.playArchive(h) },
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Accent, contentColor = Bg)) {
                    Icon(Icons.Rounded.PlayArrow, "شغّل")
                }
            }
        }
    }
}

/** One result from «بحث في كل حاجة»: seeders, size, quality, dubbed — and ▶ / ⬇ right here. */
@Composable
private fun EngineCard(h: ServerApi.SearchHit, saver: Boolean, arabic: Any?) {
    val good = Color(0xFF7BC67E)
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card)
            .border(1.dp, if (h.dub || arabic == true) Accent else if (saver && h.codec == "x264") Accent.copy(alpha = 0.6f) else Line, RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(h.title, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            when (arabic) {
                true -> Tag("🎙️ فيه صوت عربي ✓", Accent)
                NULL_CHECKING -> Tag("🔎 بيكشف الصوت…", Muted)
            }
            if (h.dub && arabic != true) Tag("🎙️ مدبلج", Accent)
            h.quality?.let { Tag(it, Ivory) }
            h.codec?.let { Tag(it, if (it == "x264") Accent else Muted) }
            if (h.size > 0) Tag(formatSize(h.size), Ivory)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (h.seeders < 0) Text("● محركك", color = good, fontSize = 13.sp)
            else {
                Text("● ${h.seeders}", color = if (h.seeders > 0) good else Danger, fontSize = 13.sp)
                Text(" مصدر", color = Muted, fontSize = 12.sp)
            }
            Spacer(Modifier.width(10.dp))
            Text(h.site + (if (h.date.isNotBlank()) " • ${h.date}" else ""), color = Muted, fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            IconButton(onClick = { Browser.use(h, play = false) }) { Icon(Icons.Rounded.Download, "حمّل", tint = Ivory) }
            FilledIconButton(onClick = { Browser.use(h, play = true) },
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = Accent, contentColor = Bg)) {
                Icon(Icons.Rounded.PlayArrow, "شغّل")
            }
        }
    }
}

@Composable
private fun Tag(text: String, color: Color) {
    Text(text, color = color, fontSize = 11.sp,
        modifier = Modifier.border(1.dp, color.copy(alpha = 0.6f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp))
}


/** Marker: the server is still checking this result's audio. */
private object NULL_CHECKING

@Composable
private fun PickRow(p: TmdbPick, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(model = p.poster, contentDescription = null,
            modifier = Modifier.size(54.dp, 80.dp).clip(RoundedCornerShape(8.dp)).background(Velvet))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(p.title.ifBlank { p.original }, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("${p.original}${p.year?.let { " • $it" } ?: ""} • ${if (p.tv) "مسلسل" else "فيلم"}", color = Muted, fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (p.overview.isNotBlank()) Text(p.overview, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
