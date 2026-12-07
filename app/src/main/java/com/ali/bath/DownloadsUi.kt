package com.ali.bath

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.libtorrent4j.TorrentInfo

fun kindIcon(k: Kind): ImageVector = when (k) {
    Kind.Video -> Icons.Rounded.Movie
    Kind.Image -> Icons.Rounded.Image
    Kind.Book -> Icons.Rounded.MenuBook
    Kind.Audio -> Icons.Rounded.MusicNote
    Kind.Other -> Icons.Rounded.InsertDriveFile
}

/** Opens a finished file in another app (books, documents, anything). */
fun openExternally(context: Context, uri: Uri, name: String) {
    val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeOf(name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    runCatching { context.startActivity(Intent.createChooser(i, "افتح بـ")) }
        .onFailure { Toast.makeText(context, "مفيش تطبيق على الموبايل يفتح الملف ده", Toast.LENGTH_LONG).show() }
}

// ───────────────────────── Downloads tab ─────────────────────────

@Composable
fun DownloadsScreen(
    onNew: () -> Unit,
    onPlayVideo: (DlTask, DlFile) -> Unit,
    onImages: (List<Uri>, Int) -> Unit,
    onPlayPrep: (String, String) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val tasks by Downloads.tasks.collectAsState()
    var tick by remember { mutableIntStateOf(0) }
    var filter by remember { mutableStateOf<Kind?>(null) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var deleteFor by remember { mutableStateOf<DlTask?>(null) }
    LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }

    val shown = tasks.filter { t -> filter == null || t.files.any { it.kind == filter } }.reversed()

    LazyColumn(
        Modifier.fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("التحميلات", fontFamily = Ruqaa, fontSize = 36.sp, color = Accent, modifier = Modifier.weight(1f))
                Button(onClick = onNew, shape = RoundedCornerShape(12.dp)) {
                    Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(6.dp)); Text("تحميل جديد")
                }
            }
        }
        item { PrepSection(onPlayPrep) }
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterPill("الكل", null, filter == null) { filter = null }
                Kind.entries.forEach { k -> FilterPill(k.label, kindIcon(k), filter == k) { filter = k } }
            }
        }
        if (shown.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(top = 50.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.CloudDownload, null, tint = Line, modifier = Modifier.size(64.dp))
                Spacer(Modifier.height(10.dp))
                Text(
                    "مفيش تحميلات لسه.\nدوس «تحميل جديد» وحط رابط ماجنت أو ملف تورنت لصور أو كتب أو أي حاجة.",
                    color = Muted, textAlign = TextAlign.Center,
                )
            }
        }
        items(shown, key = { it.hash }) { t ->
            key(tick) {
                val (done, total) = Downloads.progress(t)
                val pct = (done * 100 / total.coerceAtLeast(1)).toInt()
                val open = expanded == t.hash
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).border(1.dp, Line, RoundedCornerShape(14.dp))
                        .clickable { expanded = if (open) null else t.hash }.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(kindIcon(t.files.groupBy { it.kind }.maxByOrNull { it.value.sumOf { f -> f.size } }?.key ?: Kind.Other), null, tint = Accent)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(t.name, fontFamily = Ruqaa, fontSize = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                            Text(
                                "${t.files.size} ملف • ${formatSize(t.totalSize)}", color = Muted, fontSize = 12.sp,
                            )
                        }
                        if (!t.done) IconButton(onClick = { if (t.paused) Downloads.resume(t) else Downloads.pause(t) }) {
                            Icon(if (t.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, if (t.paused) "كمّل" else "إيقاف مؤقت", tint = Accent)
                        }
                        IconButton(onClick = { deleteFor = t }) { Icon(Icons.Rounded.Delete, "امسح", tint = Muted) }
                    }
                    if (!t.done) {
                        LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(3.dp)), color = Accent, trackColor = Card2)
                        Text(
                            when {
                                t.paused -> "متوقف • $pct٪"
                                t.error != null -> "$pct٪ • مستني السيرفر… (${t.error})"
                                else -> "$pct٪ • ${formatSize(done)} من ${formatSize(total)} • ${formatSpeed(Downloads.speed(t))}" +
                                    (if (t.server) " • من السيرفر" else "") + (if (t.library) " • لمكتبتي" else "")
                            },
                            color = Muted, fontSize = 12.sp,
                        )
                    } else {
                        Text(if (t.library) "خلص • اتحفظ في مكتبتي" else "خلص • محفوظ في Download/بث", color = Accent, fontSize = 13.sp)
                    }
                    if (open) {
                        HorizontalDivider(color = Line)
                        val images = t.files.filter { it.kind == Kind.Image && it.uri != null }
                        t.files.forEach { f ->
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                Icon(kindIcon(f.kind), null, tint = Muted, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(f.name, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                                    Text(formatSize(f.size), color = Muted, fontSize = 11.sp)
                                }
                                val uri = f.uri?.let { Uri.parse(it) }
                                when {
                                    f.kind == Kind.Video && (t.done && uri != null || !t.done) ->
                                        TextButton(onClick = { onPlayVideo(t, f) }) { Text("شغّل", color = Accent) }
                                    f.kind == Kind.Image && uri != null ->
                                        TextButton(onClick = { onImages(images.map { Uri.parse(it.uri) }, images.indexOf(f)) }) { Text("اعرض", color = Accent) }
                                    uri != null ->
                                        TextButton(onClick = { openExternally(context, uri, f.name) }) { Text("افتح", color = Accent) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    deleteFor?.let { t ->
        var alsoFiles by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { deleteFor = null },
            containerColor = Bg,
            title = { Text("تمسح التحميل ده؟", fontFamily = Ruqaa) },
            text = {
                Column {
                    Text(t.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (t.done) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { alsoFiles = !alsoFiles }) {
                        Checkbox(checked = alsoFiles, onCheckedChange = { alsoFiles = it })
                        Text("امسح الملفات من الموبايل كمان")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { Downloads.remove(t, alsoFiles); deleteFor = null }) { Text("امسح", color = Danger) } },
            dismissButton = { TextButton(onClick = { deleteFor = null }) { Text("لا") } },
        )
    }
}

@Composable
private fun FilterPill(text: String, icon: ImageVector?, on: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.height(38.dp).clip(RoundedCornerShape(19.dp)).background(if (on) Accent else Card)
            .border(1.dp, if (on) Accent else Line, RoundedCornerShape(19.dp)).clickable(onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { Icon(icon, null, tint = if (on) OnAccent else Accent, modifier = Modifier.size(17.dp)); Spacer(Modifier.width(6.dp)) }
        Text(text, color = if (on) OnAccent else Ivory, fontSize = 14.sp)
    }
}

// ───────────────────────── New download ─────────────────────────

@Composable
fun NewDownloadDialog(onDismiss: () -> Unit, onSubmit: (Input) -> Unit) {
    val context = LocalContext.current
    var link by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { onSubmit(Input.TorrentFile(it)) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Bg,
        title = { Text("تحميل جديد", fontFamily = Ruqaa) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("صور، كتب، صوتيات، أو أي حاجة — هتتحفظ في فولدر Download/بث.", color = Muted, fontSize = 13.sp)
                OutlinedTextField(
                    value = link, onValueChange = { link = it; error = null },
                    placeholder = { Text("magnet:?…") }, maxLines = 3,
                    textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                    isError = error != null, supportingText = error?.let { { Text(it) } },
                    shape = RoundedCornerShape(12.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton(Icons.Rounded.ContentPaste, "لصق") {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                        link = findMagnet(text) ?: text
                    }
                    PillButton(Icons.Rounded.FileOpen, "ملف تورنت") {
                        picker.launch(arrayOf("application/x-bittorrent", "application/octet-stream", "*/*"))
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                val m = findMagnet(link.trim())
                if (m == null) error = "ده مش رابط ماجنت صحيح" else onSubmit(Input.Magnet(m))
            }, shape = RoundedCornerShape(12.dp)) { Text("كمّل") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } },
    )
}

/** Choose which files of the torrent to download. */
@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
fun DlPickScreen(name: String, all: List<DlFile>, onBack: () -> Unit, onStart: (Set<Int>) -> Unit) {
    var selected by remember(all) { mutableStateOf(all.map { it.index }.toSet()) }
    val kinds = all.map { it.kind }.distinct()
    val chosenSize = all.filter { it.index in selected }.sumOf { it.size }

    Box(Modifier.fillMaxSize().statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxSize().padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.Rounded.ChevronRight, "رجوع", tint = Ivory) }
                Text("اختار الملفات", fontFamily = Ruqaa, fontSize = 28.sp, color = Accent)
            }
            Text(name, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
            Spacer(Modifier.height(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val allOn = selected.size == all.size
                FilterPill(if (allOn) "شيل الكل" else "اختار الكل", Icons.Rounded.DoneAll, allOn) {
                    selected = if (allOn) emptySet() else all.map { it.index }.toSet()
                }
                if (kinds.size > 1) kinds.forEach { k ->
                    val ofKind = all.filter { it.kind == k }.map { it.index }.toSet()
                    val on = ofKind.all { it in selected }
                    FilterPill("كل الـ${k.label}", kindIcon(k), on) {
                        selected = if (on) selected - ofKind else selected + ofKind
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(all, key = { it.index }) { f ->
                    val on = f.index in selected
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (on) Card2 else Card)
                            .clickable { selected = if (on) selected - f.index else selected + f.index }.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = on, onCheckedChange = { selected = if (on) selected - f.index else selected + f.index },
                            colors = CheckboxDefaults.colors(checkedColor = Accent, checkmarkColor = OnAccent, uncheckedColor = Muted))
                        Icon(kindIcon(f.kind), null, tint = Accent, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(f.name, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content))
                            Text(formatSize(f.size), color = Muted, fontSize = 11.sp)
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { onStart(selected) }, enabled = selected.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().height(56.dp), shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Rounded.Download, null); Spacer(Modifier.width(8.dp))
                Text("ابدأ التحميل (${selected.size} ملف • ${formatSize(chosenSize)})", fontSize = 16.sp)
            }
        }
    }
}

// ───────────────────────── Image viewer ─────────────────────────

@Composable
fun ImageViewer(uris: List<Uri>, start: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val pager = rememberPagerState(initialPage = start.coerceIn(0, (uris.size - 1).coerceAtLeast(0))) { uris.size }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize()) { page -> ZoomableImage(uris[page]) }
        Row(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().background(Color(0x88000000)).padding(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.Rounded.ChevronRight, "رجوع", tint = Ivory) }
            Text("${pager.currentPage + 1} من ${uris.size}", color = Ivory, modifier = Modifier.weight(1f))
            IconButton(onClick = { openExternally(context, uris[pager.currentPage], "image.jpg") }) {
                Icon(Icons.Rounded.OpenInNew, "افتح بتطبيق تاني", tint = Ivory)
            }
        }
    }
}

@Composable
private fun ZoomableImage(uri: Uri) {
    val context = LocalContext.current
    var bmp by remember(uri) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(uri) { mutableStateOf(false) }
    LaunchedEffect(uri) {
        bmp = withContext(Dispatchers.IO) {
            runCatching {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                var sample = 1
                while (opts.outWidth / sample > 2400 || opts.outHeight / sample > 2400) sample *= 2
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                }
            }.getOrNull()
        }
        failed = bmp == null
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val state = rememberTransformableState { z, pan, _ ->
        scale = (scale * z).coerceIn(1f, 6f)
        offset = if (scale > 1f) offset + pan else androidx.compose.ui.geometry.Offset.Zero
    }
    Box(
        Modifier.fillMaxSize()
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { if (scale > 1f) { scale = 1f; offset = androidx.compose.ui.geometry.Offset.Zero } else scale = 2.5f }) }
            .transformable(state, canPan = { scale > 1f }),
        contentAlignment = Alignment.Center,
    ) {
        val b = bmp
        when {
            b != null -> Image(
                b.asImageBitmap(), null, contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
                },
            )
            failed -> Text("معرفتش أعرض الصورة دي", color = Muted)
            else -> CircularProgressIndicator(color = Accent)
        }
    }
}
