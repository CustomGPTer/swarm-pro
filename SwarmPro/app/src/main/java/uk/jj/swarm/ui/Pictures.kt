// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package uk.jj.swarm.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.navigation.NavHostController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.swarm.AppLock
import uk.jj.swarm.ImageToView
import uk.jj.swarm.Pic
import uk.jj.swarm.Prefs
import uk.jj.swarm.Store
import uk.jj.swarm.Ui
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.TFile
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.PrivateDisk
import uk.jj.swarm.secure.Vault
import java.io.File
import java.nio.ByteBuffer

/**
 * Swarm Pro 1.5: pictures, shown inside Swarm Pro only.
 *
 * Every picture is decoded straight into memory: nothing is copied, cached on disk or handed to another app, and the
 * phone's gallery never sees a private or sealed one. Previews live in a small memory cache that is emptied the moment
 * Swarm Pro locks, and the viewer closes then too. With the app lock on, the viewer blocks screenshots and the
 * recent-apps preview, like the rest of Swarm Pro.
 */
object Pictures {
    /** Biggest picture the vault will decrypt into memory to show (bigger ones are copied out to view). */
    const val VAULT_LIMIT = 200L * 1024 * 1024
    /** Biggest sealed picture a preview is made for: a preview means decrypting the whole picture. */
    const val VAULT_PREVIEW_LIMIT = 30L * 1024 * 1024
    private const val PREVIEW_PX = 256

    /** Changes whenever the previews are wiped, so anything still holding one lets go of it. */
    val generation = MutableStateFlow(0)
    private val previews = object : LruCache<String, Bitmap>(24 * 1024 * 1024) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount }
    /** Where pictures are decoded: a few at a time, off the main thread. (Tests on a PC decode on the main thread instead.) */
    @Volatile var work: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO.limitedParallelism(3)

    /** Wipes every preview from memory. Called when Swarm Pro locks. */
    fun wipe() { synchronized(previews) { previews.evictAll(); generation.value = generation.value + 1 } }

    fun isPicture(name: String) = uk.jj.swarm.Kind.ext(name) in uk.jj.swarm.Kind.IMAGE

    /** A small preview of [p], from memory if it was made already. Null when it can't be made (or shouldn't be). */
    suspend fun preview(ctx: Context, p: Pic): Bitmap? {
        val epoch = generation.value
        val key = p.key.ifEmpty { return null }
        previews.get(key)?.let { return it }
        if (p.item != null && (p.item.size > VAULT_PREVIEW_LIMIT || !Keyring.unlocked)) return null
        if (p.file != null && !p.file.isFile) return null
        return withContext(work) {
            val image = decode(ctx, p, PREVIEW_PX) ?: return@withContext null
            synchronized(previews) {
                if (epoch != generation.value || (p.item != null && (!Keyring.unlocked || !Vault.available(ctx, p.item.id))) || p.file?.isFile == false) null
                else image.also { previews.put(key, it) }
            }
        }
    }

    /** Decodes [p] into memory, no bigger than [maxSide] pixels on its longest side. Null if it can't be shown. */
    fun decode(ctx: Context, p: Pic, maxSide: Int): Bitmap? {
        var bytes: ByteArray? = null
        return try {
            if (p.item != null) {
                if (p.item.size > VAULT_LIMIT) return null
                bytes = readSealed(ctx, p.item)
            } else if (p.file != null && PrivateDisk.managed(p.file)) {
                // Bound memory use when sampling large encrypted originals.
                if (p.file.length() > 16L * 1024 * 1024) {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    PrivateDisk.input(p.file).use { BitmapFactory.decodeStream(it, null, opts) }
                    if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
                    opts.inJustDecodeBounds = false
                    var sample = 1
                    while (maxOf(opts.outWidth, opts.outHeight) / sample > maxSide) sample *= 2
                    opts.inSampleSize = sample
                    return PrivateDisk.input(p.file).use { BitmapFactory.decodeStream(it, null, opts) }
                }
                bytes = PrivateDisk.input(p.file).use { it.readBytes() }
            }
            decodeAny(p.file, bytes, maxSide)
        } catch (t: Throwable) { null } finally { bytes?.fill(0) }
    }

    private fun readSealed(ctx: Context, item: Vault.Item): ByteArray = Vault.reader(ctx, item).use { r ->
        val out = ByteArray(item.size.toInt()); var p = 0
        try {
            while (p < out.size) { val n = r.read(p.toLong(), out, p, out.size - p); check(n > 0); p += n }
            out
        } catch (error: Throwable) { out.fill(0); throw error }
    }

    /** The phone's own decoder first (it turns photos the right way up and reads HEIC); the older one if it can't. */
    fun decodeAny(file: File?, bytes: ByteArray?, maxSide: Int): Bitmap? {
        try {
            val src = if (bytes != null) ImageDecoder.createSource(ByteBuffer.wrap(bytes)) else ImageDecoder.createSource(file!!)
            return ImageDecoder.decodeBitmap(src) { d, info, _ ->
                val w = info.size.width; val h = info.size.height
                val s = maxSide.toFloat() / maxOf(w, h, 1)
                if (s < 1f) d.setTargetSize(maxOf(1, (w * s).toInt()), maxOf(1, (h * s).toInt()))
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (t: Throwable) { }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) else BitmapFactory.decodeFile(file!!.absolutePath, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var s = 1; while (o.outWidth / s > maxSide || o.outHeight / s > maxSide) s *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = s }
        return if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2) else BitmapFactory.decodeFile(file!!.absolutePath, o2)
    }

    /** One picture in a grid, with its torrent file when it belongs to one (for how far along it is). */
    data class Cell(val pic: Pic, val tfile: TFile?, val private: Boolean)

    /** Every picture file of one torrent, in the torrent's order. */
    fun ofTorrent(ctx: Context, hash: String): List<Cell> = Engine.files(hash).filter { isPicture(it.path) }.mapNotNull { f ->
        val file = Engine.filePath(hash, f.index) ?: return@mapNotNull null
        Cell(Pic(file, null, hash, f.index), f, try { Store.isPrivate(ctx, file) } catch (t: Throwable) { true })
    }

    /** Every finished picture Swarm Pro downloaded, newest first: those kept privately and those in the gallery. */
    fun downloaded(ctx: Context): List<Cell> = swarmFiles(ctx) { isPicture(it) }.map { Cell(Pic(File(it.path), null, it.hash, it.index), null, it.private) }

    /** Pictures sealed in the vault (only while it is open). */
    fun sealed(ctx: Context): List<Cell> = if (!Prefs.lockOn || !Keyring.unlocked) emptyList()
        else try { Vault.list(ctx).filter { isPicture(it.name) }.map { Cell(Pic(null, it), null, true) } } catch (e: Exception) { emptyList() }

    /** Opens the viewer on [cells], at [start]. */
    fun open(cells: List<Cell>, start: Int) { if (cells.isNotEmpty()) Ui.viewImage.value = ImageToView(cells.map { it.pic }, start.coerceIn(0, cells.lastIndex)) }
}

/** A square preview of a picture, from memory; an icon until it's ready, or if it can't be made. */
@Composable
fun PicThumb(p: Pic?, modifier: Modifier, iconSize: Int = 22) {
    val ctx = LocalContext.current
    val gen by Pictures.generation.collectAsState()
    var bmp by remember(p?.key, gen) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(p?.key, gen) { if (p != null) bmp = try { Pictures.preview(ctx, p) } catch (t: Throwable) { null } }
    Box(modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Filled.Image, null, Modifier.size(iconSize.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

/** The picture viewer: full screen, swipe between pictures, pinch or double-tap to zoom, tap to show or hide the bar. */
@Composable
fun ImageViewerHost() {
    val ctx = LocalContext.current
    val v by Ui.viewImage.collectAsState()
    val target = v ?: return
    val locked by AppLock.locked.collectAsState()
    LaunchedEffect(locked) { if (locked) Ui.viewImage.value = null }
    if (locked || target.pics.isEmpty()) return
    val close = { Ui.viewImage.value = null }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
        securePolicy = if (Prefs.lockOn) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit)) {
        val pics = target.pics
        val pager = rememberPagerState(initialPage = target.start.coerceIn(0, pics.lastIndex)) { pics.size }
        var zoomed by remember { mutableStateOf(false) }
        var bar by remember { mutableStateOf(true) }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(pager, Modifier.fillMaxSize().testTag("picture-viewer"), userScrollEnabled = !zoomed, beyondViewportPageCount = 1, key = { pics[it].key.ifEmpty { "p$it" } }) { page ->
                PicPage(pics[page], pager.currentPage == page, { z -> if (pager.currentPage == page) zoomed = z }, { bar = !bar })
            }
            if (bar) {
                val p = pics[pager.currentPage.coerceIn(0, pics.lastIndex)]
                Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent)))
                    .statusBarsPadding().padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = close) { Icon(Icons.Filled.Close, "Close picture", tint = Color.White) }
                    Column(Modifier.weight(1f).padding(start = 4.dp)) {
                        Text(p.name, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text((if (pics.size > 1) "${pager.currentPage + 1} of ${pics.size}" else "") +
                            (if (p.item != null) (if (pics.size > 1) " · " else "") + "Sealed in vault" else if (p.file != null && Store.isPrivate(ctx, p.file)) (if (pics.size > 1) " · " else "") + "Private" else ""),
                            color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

/** What one page of the viewer can show. */
private sealed class PageState {
    object Checking : PageState()
    class Unfinished(val f: TFile) : PageState()
    class Gone(val why: String) : PageState()
    object Missing : PageState()
    object Ready : PageState()
}

@Composable
private fun PicPage(p: Pic, active: Boolean, onZoomed: (Boolean) -> Unit, onTap: () -> Unit) {
    val ctx = LocalContext.current
    val conf = LocalConfiguration.current
    val density = LocalDensity.current
    // Big enough to zoom in a little before it softens, small enough that three pages fit in memory together.
    val maxSide = with(density) { (maxOf(conf.screenWidthDp, conf.screenHeightDp).dp.toPx() * 1.5f).toInt() }.coerceIn(1024, 2560)
    var state by remember(p.key) { mutableStateOf<PageState>(PageState.Checking) }
    var bmp by remember(p.key) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(p.key) { mutableStateOf(false) }

    // A picture from a torrent opens once it has finished; until then the page says how far along it is.
    LaunchedEffect(p.key, active) {
        while (true) {
            val s = withContext(Dispatchers.IO) {
                val f = if (p.hash != null && p.index >= 0) Engine.files(p.hash).firstOrNull { it.index == p.index } else null
                when {
                    p.item != null -> PageState.Ready
                    f?.gone != null -> PageState.Gone(f.gone)
                    f != null && !FileList.complete(f) -> PageState.Unfinished(f)
                    p.file == null || !p.file.isFile -> PageState.Missing
                    else -> PageState.Ready
                }
            }
            state = s
            if (s !is PageState.Unfinished || !active) break
            delay(2000)
        }
    }
    LaunchedEffect(p.key, state is PageState.Ready) {
        if (state is PageState.Ready && bmp == null) {
            bmp = withContext(Pictures.work) { Pictures.decode(ctx, p, maxSide) }
            failed = bmp == null
        }
    }
    DisposableEffect(p.key) { onDispose { bmp = null } }

    var scale by remember(p.key) { mutableFloatStateOf(1f) }
    var offset by remember(p.key) { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(scale > 1.01f) { onZoomed(scale > 1.01f) }
    LaunchedEffect(active) { if (!active) { scale = 1f; offset = Offset.Zero } }

    // How far the zoomed picture can be dragged: to its own edges, never off into empty black.
    fun clamp(o: Offset, s: Float): Offset {
        val b = bmp ?: return Offset.Zero
        if (box.width == 0 || box.height == 0) return o
        val fit = minOf(box.width.toFloat() / b.width, box.height.toFloat() / b.height)
        val maxX = maxOf(0f, (b.width * fit * s - box.width) / 2f); val maxY = maxOf(0f, (b.height * fit * s - box.height) / 2f)
        return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
    }

    Box(Modifier.fillMaxSize().onSizeChanged { box = it }
        .pointerInput(p.key) {
            detectTapGestures(onTap = { onTap() }, onDoubleTap = { pos ->
                if (bmp == null) return@detectTapGestures
                if (scale > 1.01f) { scale = 1f; offset = Offset.Zero }
                else { val s = 2.5f; val c = Offset(size.width / 2f, size.height / 2f); scale = s; offset = clamp((c - pos) * (s - 1f), s) }
            })
        }
        .pointerInput(p.key) {
            // Two fingers always zoom; one finger drags only once zoomed in, so swiping to the next picture still works.
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                do {
                    val ev = awaitPointerEvent()
                    val fingers = ev.changes.count { it.pressed }
                    if (bmp != null && (fingers >= 2 || scale > 1.01f)) {
                        val zoom = ev.calculateZoom(); val pan = ev.calculatePan(); val cen = ev.calculateCentroid(useCurrent = false)
                        val ns = (scale * zoom).coerceIn(1f, 6f)
                        val c = Offset(size.width / 2f, size.height / 2f)
                        val no = if (cen == Offset.Unspecified) offset + pan else (cen - c) - (cen - c - offset) * (ns / scale) + pan
                        scale = ns; offset = if (ns <= 1.01f) Offset.Zero else clamp(no, ns)
                        ev.changes.forEach { if (it.positionChanged()) it.consume() }
                    }
                } while (ev.changes.any { it.pressed })
            }
        }, contentAlignment = Alignment.Center) {
        val b = bmp
        val st = state
        when {
            b != null -> Image(b.asImageBitmap(), p.name, Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y }, contentScale = ContentScale.Fit)
            st is PageState.Unfinished -> Unfinished(st.f, p.hash!!)
            st is PageState.Gone -> Notice(Icons.Filled.EnhancedEncryption, if (st.why == "sealed") "This picture was sealed into the vault." else "This picture was deleted.",
                if (st.why == "sealed") "Open it from the vault in the menu." else "Tick it in the torrent's Files tab to download it again.")
            st is PageState.Missing -> Notice(Icons.Filled.HideImage, "This picture isn't on this phone any more.", "")
            failed -> Notice(Icons.Filled.BrokenImage, "Swarm Pro can't show this picture.",
                if (p.item != null && p.item.size > Pictures.VAULT_LIMIT) "It's too big to open here. Use Copy out to open it in another app." else "It may be damaged, or in a type the phone can't read. Use Copy out to open it in another app.")
            else -> CircularProgressIndicator(color = Color.White)
        }
    }
}

@Composable
private fun Notice(icon: androidx.compose.ui.graphics.vector.ImageVector, line1: String, line2: String, content: @Composable ColumnScope.() -> Unit = {}) {
    Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(48.dp), tint = Color.White.copy(alpha = 0.8f))
        Text(line1, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 14.dp))
        if (line2.isNotEmpty()) Text(line2, color = Color.White.copy(alpha = 0.75f), fontSize = 14.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
        content()
    }
}

@Composable
private fun Unfinished(f: TFile, hash: String) {
    val pct = FileList.percent(f)
    val skipped = f.priority == 0
    Notice(Icons.Filled.Downloading, if (skipped) "This picture is skipped." else "This picture is $pct% downloaded.",
        if (skipped) "It isn't being downloaded. Download it to see it here." else "It opens here once it has finished.") {
        if (!skipped) LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.padding(top = 16.dp).width(200.dp), color = Color.White, trackColor = Color.White.copy(alpha = 0.25f))
        if (skipped || f.priority != 7) Button(onClick = {
            Engine.setFilePriority(hash, f.index, true, true)
            Ui.say(if (skipped) "Downloading it first" else "Downloading it first, before the rest of the torrent")
        }, modifier = Modifier.padding(top = 18.dp)) { Text(if (skipped) "Download it first" else "Download first") }
        else Text("Downloading first", color = Color.White.copy(alpha = 0.75f), fontSize = 13.sp, modifier = Modifier.padding(top = 16.dp))
    }
}

/**
 * The Pictures screen: every picture Swarm Pro downloaded (opened from the side menu, with [hash] null), or the
 * pictures of one torrent (from its Files tab). A grid of previews; tap one to open it, press and hold for more.
 */
@Composable
fun PicturesScreen(nav: NavHostController, hash: String?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var cells by remember { mutableStateOf<List<Pictures.Cell>>(emptyList()) }
    var sealed by remember { mutableStateOf<List<Pictures.Cell>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var tab by remember { mutableIntStateOf(0) }
    var fileJob by remember { mutableStateOf<FileJob?>(null) }
    var vaultJob by remember { mutableStateOf<VaultJob?>(null) }
    var deleting by remember { mutableStateOf<Pictures.Cell?>(null) }
    val torrents by Engine.torrents.collectAsState()
    val torrent = hash?.let { h -> torrents.firstOrNull { it.hash == h } }
    val vaultOn = Prefs.lockOn && Keyring.unlocked
    if (hash == null) VaultScreens.Track()   // 1.9.9: this list includes the vault's pictures

    LaunchedEffect(reload, hash) {
        while (true) {
            val (c, s) = withContext(Dispatchers.IO) { if (hash != null) Pictures.ofTorrent(ctx, hash) to emptyList() else Pictures.downloaded(ctx) to Pictures.sealed(ctx) }
            cells = c; sealed = s; loaded = true
            if (hash == null || c.none { it.tfile != null && it.tfile.gone == null && !FileList.complete(it.tfile) }) break
            delay(3000)   // a torrent still downloading: keep its progress up to date
        }
    }

    val priv = cells.filter { it.private }; val gal = cells.filter { !it.private }
    val shown = when { hash != null -> cells; tab == 0 -> priv; tab == 1 -> gal; else -> sealed }

    BackPage(if (hash != null) "Pictures in this torrent" else "Pictures", { nav.popBackStack() }) {
        if (hash != null) Text(torrent?.name ?: "", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 22.dp, vertical = 8.dp))
        else SubTabs(listOfNotNull("In Swarm Pro (${priv.size})", "In Gallery (${gal.size})", if (vaultOn) "Vault (${sealed.size})" else null), tab) { tab = it }
        when {
            !loaded -> Box(Modifier.fillMaxWidth().padding(top = 60.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            shown.isEmpty() -> when {
                hash != null -> EmptyState("This torrent has no pictures.", "")
                tab == 0 -> EmptyState("No pictures kept in Swarm Pro yet.", "Pictures you download are kept here, private, out of your gallery. They open only inside Swarm Pro.")
                tab == 1 -> EmptyState("No Swarm Pro pictures in your gallery.", "Press and hold a picture in Swarm Pro, then Copy out or Move out.")
                else -> EmptyState("No pictures sealed in the vault.", "Press and hold a private picture, then Seal into vault.")
            }
            else -> LazyVerticalGrid(GridCells.Adaptive(108.dp), Modifier.weight(1f), contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(shown, key = { _, c -> c.pic.key.ifEmpty { c.pic.name } }) { i, c ->
                    var menu by remember { mutableStateOf(false) }
                    val f = c.tfile
                    val done = f == null || FileList.complete(f)
                    Box(Modifier.aspectRatio(1f).clip(RoundedCornerShape(6.dp)).semantics { contentDescription = c.pic.name }
                        .combinedClickable(onClick = { Pictures.open(shown, i) }, onLongClick = { if (done) menu = true })) {
                        if (done) PicThumb(c.pic, Modifier.fillMaxSize(), 26)
                        else Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(if (f?.gone != null) Icons.Filled.EnhancedEncryption else Icons.Filled.Image, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(f?.let { FileList.stateText(it) } ?: "", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                        if (c.pic.item != null) Icon(Icons.Filled.EnhancedEncryption, null, Modifier.align(Alignment.BottomEnd).padding(5.dp).size(16.dp), tint = Color.White)
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Open") }, { menu = false; Pictures.open(shown, i) }, leadingIcon = { Icon(Icons.Filled.Image, null) })
                            val file = c.pic.file
                            when {
                                c.pic.item != null -> {
                                    DropdownMenuItem({ Text("Copy out to Gallery") }, { menu = false; vaultJob = VaultJob(OutKind.COPY, c.pic.item) }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) })
                                    DropdownMenuItem({ Text("Move out to Gallery") }, { menu = false; vaultJob = VaultJob(OutKind.MOVE, c.pic.item) }, leadingIcon = { Icon(Icons.Filled.Output, null) })
                                    DropdownMenuItem({ Text("Delete") }, { menu = false; vaultJob = VaultJob(OutKind.DELETE, c.pic.item) }, leadingIcon = { Icon(Icons.Filled.Delete, null) })
                                }
                                file != null && c.private -> {
                                    DropdownMenuItem({ Text("Copy out to Gallery") }, { menu = false; fileJob = FileJob(OutKind.COPY, file, c.pic.hash, c.pic.index) }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) })
                                    DropdownMenuItem({ Text("Move out to Gallery") }, { menu = false; fileJob = FileJob(OutKind.MOVE, file, c.pic.hash, c.pic.index) }, leadingIcon = { Icon(Icons.Filled.PhotoLibrary, null) })
                                    DropdownMenuItem({ Text("Seal into vault") }, { menu = false; fileJob = FileJob(OutKind.SEAL, file, c.pic.hash, c.pic.index) }, leadingIcon = { Icon(Icons.Filled.EnhancedEncryption, null) })
                                    DropdownMenuItem({ Text("Delete") }, { menu = false; deleting = c }, leadingIcon = { Icon(Icons.Filled.Delete, null) })
                                }
                                file != null -> {
                                    DropdownMenuItem({ Text("Share") }, { menu = false; uk.jj.swarm.Actions.shareFile(ctx, file) }, leadingIcon = { Icon(Icons.Filled.Share, null) })
                                    DropdownMenuItem({ Text("Delete") }, { menu = false; deleting = c }, leadingIcon = { Icon(Icons.Filled.Delete, null) })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    fileJob?.let { j -> RunFileJob(j) { fileJob = null; reload++ } }
    vaultJob?.let { j -> RunVaultJob(j) { vaultJob = null; reload++ } }
    deleting?.let { c ->
        val file = c.pic.file ?: return@let
        val h = c.pic.hash
        val whole = h != null && Engine.files(h).count { it.priority > 0 } <= 1
        ChoiceDialog("Delete this picture?", "Cancel", "Delete", { deleting = null }, {
            deleting = null
            scope.launch { VaultJobs.during {
                val left = withContext(Dispatchers.IO) { if (h != null && c.pic.index >= 0) Engine.deleteFile(h, c.pic.index) else Store.wipe(ctx, listOf(file)) }
                delay(400); reload++
                Ui.say(if (left.isEmpty()) "Picture deleted" else "Picture cleanup could not be verified. Check the original folder.")
            } }
        }) {
            Text(file.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
            Text(when {
                whole -> "Delete the picture and remove its torrent. Separate copies and backups remain."
                h != null -> "Delete this picture and leave the rest of the torrent in place. Separate copies and backups remain."
                else -> "Delete this picture from its current folder. Separate copies and backups remain."
            }, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
        }
    }
}
