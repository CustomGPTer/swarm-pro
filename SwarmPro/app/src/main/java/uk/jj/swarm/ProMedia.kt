// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import uk.jj.swarm.engine.Net
import uk.jj.swarm.engine.WebGate
import android.util.Log
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import uk.jj.swarm.secure.PrivateDisk
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import kotlin.concurrent.thread

/** Revoke streaming immediately, even when lock/erase was triggered off the main thread. */
object MediaPrivacy {
    private val version = java.util.concurrent.atomic.AtomicLong()
    val generation get() = version.get()
    val blocked get() = AppLock.locked.value || Prefs.recoveryRequired
    fun onLock() = close(false)
    fun onErase() = close(true)
    private fun close(erase: Boolean) {
        version.incrementAndGet()
        Cast.invalidate()
        Covers.wipe()
        uk.jj.swarm.ui.clearMediaThumbnails()
        val release = Runnable {
            runCatching { uk.jj.swarm.play.PlayerActivity.closeForPrivacy() }
            runCatching { if (erase) uk.jj.swarm.play.Music.stop() else uk.jj.swarm.play.Music.onLock() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) release.run() else Handler(Looper.getMainLooper()).postAtFrontOfQueue(release)
    }
}

// ------------------------------------------------------------------------------------------------ album covers

/** Swarm Pro: album covers for the Music tab. The picture inside the file, else cover.jpg / folder.jpg beside it. */
object Covers {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount }
    private val none = HashSet<String>()

    @Volatile private var purge = 0L
    fun wipe() { synchronized(none) { purge++; cache.evictAll(); none.clear() } }

    fun load(path: String, px: Int): Bitmap? {
        val epoch = MediaPrivacy.generation
        val started = purge
        if (MediaPrivacy.blocked) return null
        cache.get(path)?.let { return it }
        synchronized(none) { if (path in none) return null }
        val bytes = try {
            val file = File(path)
            MediaMetadataRetriever().run {
                try {
                    if (PrivateDisk.managed(file)) PrivateDisk.media(file).use { source -> setDataSource(source); embeddedPicture }
                    else { setDataSource(path); embeddedPicture }
                } finally { release() }
            }
        } catch (_: Throwable) { null }
        val bmp = try { (bytes?.let { decode(it, px) }) ?: folderImage(File(path).parentFile, px) }
            finally { bytes?.fill(0) }
        synchronized(none) {
            if (MediaPrivacy.blocked || epoch != MediaPrivacy.generation || started != purge) return null
            if (bmp != null) cache.put(path, bmp) else none += path
            return bmp
        }
    }

    private fun folderImage(dir: File?, px: Int): Bitmap? {
        val files = dir?.listFiles() ?: return null
        val pick = listOf("cover", "folder", "front", "album").firstNotNullOfOrNull { n -> files.firstOrNull { it.nameWithoutExtension.equals(n, true) && it.extension.lowercase() in setOf("jpg", "jpeg", "png", "webp") } }
            ?: files.filter { it.extension.lowercase() in setOf("jpg", "jpeg", "png") && it.length() in 10_000..8_000_000 }.takeIf { it.size in 1..2 }?.first()
        return pick?.takeIf { it.length() in 1..8_000_000 }?.let { try {
            val bytes = PrivateDisk.input(it).use { input -> input.readBytes() }
            try { decode(bytes, px) } finally { bytes.fill(0) }
        } catch (_: Throwable) { null } }
    }

    private fun decode(b: ByteArray, px: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        var s = 1; while (o.outWidth / (s * 2) >= px && o.outHeight / (s * 2) >= px) s *= 2
        return BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s })
    }
}

/** An album cover, or the disc icon when the music has none. */
@Composable
fun Cover(path: String?, size: Dp, corner: Dp = 12.dp, modifier: Modifier = Modifier) {
    var bmp by remember(path) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(path) { if (path != null) bmp = withContext(Dispatchers.IO) { Covers.load(path, 320) } }
    Box(modifier.size(size).clip(RoundedCornerShape(corner)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Filled.Album, null, tint = Color.White, modifier = Modifier.fillMaxSize(0.62f))
    }
}

private val Int.dp get() = androidx.compose.ui.unit.Dp(this.toFloat())

// ------------------------------------------------------------------------------------------------ stats

/** Swarm Pro: how much has been downloaded and uploaded, all time and month by month. Counted on the phone only. */
object Stats {
    private var dl = 0L; private var ul = 0L; private var lastSave = 0L
    private fun month(t: Long = System.currentTimeMillis()) = java.text.SimpleDateFormat("yyyyMM", java.util.Locale.UK).format(java.util.Date(t))

    /** Called once a second by the engine with the bytes moved in that second. */
    @Synchronized fun add(down: Long, up: Long) {
        if (down <= 0 && up <= 0) return
        dl += down; ul += up
        if (System.currentTimeMillis() - lastSave > 30_000) save()
    }

    @Synchronized fun save() {
        lastSave = System.currentTimeMillis()
        if (dl == 0L && ul == 0L) return
        val m = month()
        Prefs.setLQuiet("st_dl_$m", Prefs.getL("st_dl_$m", 0) + dl); Prefs.setLQuiet("st_ul_$m", Prefs.getL("st_ul_$m", 0) + ul)
        Prefs.setLQuiet("st_dl_all", Prefs.getL("st_dl_all", 0) + dl); Prefs.setLQuiet("st_ul_all", Prefs.getL("st_ul_all", 0) + ul)
        if (Prefs.getL("st_since", 0) == 0L) Prefs.setLQuiet("st_since", System.currentTimeMillis())
        dl = 0; ul = 0
    }

    data class Month(val key: String, val label: String, val down: Long, val up: Long)

    /** The last [n] months, oldest first, including what hasn't been saved yet. */
    @Synchronized fun months(n: Int = 12): List<Month> {
        val cal = java.util.Calendar.getInstance()
        val out = ArrayList<Month>()
        repeat(n) {
            val k = month(cal.timeInMillis)
            val now = k == month()
            out.add(0, Month(k, java.text.SimpleDateFormat("MMM", java.util.Locale.UK).format(cal.time), Prefs.getL("st_dl_$k", 0) + (if (now) dl else 0), Prefs.getL("st_ul_$k", 0) + (if (now) ul else 0)))
            cal.add(java.util.Calendar.MONTH, -1)
        }
        return out
    }

    @Synchronized fun allDown() = Prefs.getL("st_dl_all", 0) + dl
    @Synchronized fun allUp() = Prefs.getL("st_ul_all", 0) + ul
    fun since() = Prefs.getL("st_since", 0)
    @Synchronized fun reset() {
        dl = 0; ul = 0
        val keys = Prefs.all().keys.filter { it.startsWith("st_") }
        for (k in keys) Prefs.setLQuiet(k, 0)
    }
}

// ------------------------------------------------------------------------------------------------ cast

/** Settings for the Cast library: the standard receiver on the TV, nothing else. */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder().setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
            .setResumeSavedSession(false).build()
    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/**
 * Swarm Pro: plays a downloaded video on a Chromecast or Cast-enabled TV on the same Wi-Fi. The phone serves the file
 * to the TV from a small web server that only answers for that one file, at a random address, while casting.
 */
object Cast {
    data class Device(val id: String, val name: String)
    val devices = MutableStateFlow<List<Device>>(emptyList())
    val status = MutableStateFlow<String?>(null)
    private var router: MediaRouter? = null
    private var cb: MediaRouter.Callback? = null
    private data class Request(val file: File, val title: String, val device: String, val route: Long, val epoch: Long)
    @Volatile private var pending: Request? = null
    private var manager: com.google.android.gms.cast.framework.SessionManager? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private const val WAIT = "Casting needs a direct Wi-Fi connection permitted by your privacy settings. Casting stays off on a VPN or proxy."
    @Volatile private var routeEpoch = -1L
    private val registration = WebGate.observe { if (routeEpoch >= 0) invalidate() }

    private fun permitted(epoch: Long) = runCatching {
        !MediaPrivacy.blocked && !Prefs.proxyOn && !Net.vpnRaw && !Net.vpn && !Prefs.vpnBind &&
            Prefs.vpnMode != 2 && !Net.metered && WebGate.epoch == epoch && WebGate.reason() == null
    }.getOrDefault(false)

    /** Revoke a pending or active stream before deleting the selected file. */
    fun revoke(paths: Set<String>) {
        if (pending?.file?.absolutePath?.let { it in paths } == true || Server.serving(paths)) invalidate()
    }

    /** Stop accepted sockets now. Route and Cast framework operations run on Android's main thread. */
    fun invalidate() {
        val inUse = routeEpoch >= 0
        routeEpoch = -1L
        pending = null
        Server.stop()
        devices.value = emptyList()
        status.value = null
        if (!inUse) return
        val release = Runnable {
            if (routeEpoch < 0) {
                stopLooking()
                runCatching { manager?.endCurrentSession(true) }
                if (!MediaPrivacy.blocked) status.value = WAIT
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) release.run() else main.postAtFrontOfQueue(release)
    }

    private fun selector() = MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)).build()

    /** Starts looking for TVs. Call [stopLooking] when the picker closes. */
    fun startLooking(ctx: Context) {
        stopLooking()
        val epoch = WebGate.epoch
        if (wifiAddress(ctx, epoch, null) == null) { invalidate(); status.value = WAIT; return }
        routeEpoch = epoch
        if (!Server.running) status.value = null
        try {
            CastContext.getSharedInstance(ctx.applicationContext)   // sets up the Cast library the first time
            val r = MediaRouter.getInstance(ctx.applicationContext); router = r
            fun refresh() { if (routeEpoch != epoch || !permitted(epoch)) return; devices.value = r.routes.filter { it.matchesSelector(selector()) && !it.isDefault && it.isEnabled }.map { Device(it.id, it.name) } }
            val c = object : MediaRouter.Callback() {
                override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
                override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
                override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
            }
            cb = c
            r.addCallback(selector(), c, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
            refresh()
        } catch (t: Throwable) { Log.w("SwarmPro", "cast", t); status.value = "Casting isn't available on this phone (it needs Google Play services)" }
    }

    fun stopLooking() {
        try { cb?.let { router?.removeCallback(it) } } catch (_: Throwable) { }
        cb = null
        devices.value = emptyList()
        if (!Server.running && pending == null) routeEpoch = -1L
    }

    /** Connect only to the route the user selected in this session. */
    fun play(ctx: Context, d: Device, file: File, title: String) {
        val epoch = routeEpoch
        val app = ctx.applicationContext
        if (wifiAddress(app, epoch, null) == null || d !in devices.value || !file.isFile) {
            invalidate(); status.value = WAIT; return
        }
        try {
            val cc = CastContext.getSharedInstance(app)
            Server.stop()
            pending = Request(file, title, d.id, epoch, MediaPrivacy.generation)
            if (manager == null) {
                cc.sessionManager.addSessionManagerListener(object : SessionManagerListener<CastSession> {
                    override fun onSessionStarted(s: CastSession, id: String) = load(app, s)
                    override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) = load(app, s)
                    override fun onSessionEnded(s: CastSession, error: Int) { Server.stop(); status.value = null }
                    override fun onSessionStartFailed(s: CastSession, error: Int) { pending = null; status.value = "Couldn't connect to the TV"; Server.stop() }
                    override fun onSessionStarting(s: CastSession) { status.value = "Connecting to the TV…" }
                    override fun onSessionEnding(s: CastSession) { Server.stop() }
                    override fun onSessionResumeFailed(s: CastSession, error: Int) { pending = null; Server.stop() }
                    override fun onSessionSuspended(s: CastSession, reason: Int) { pending = null; Server.stop(); status.value = "Casting paused. Choose the TV again to resume." }
                    override fun onSessionResuming(s: CastSession, id: String) { Server.stop() }
                }, CastSession::class.java)
                manager = cc.sessionManager
            }
            val current = cc.sessionManager.currentCastSession
            if (current != null && current.isConnected && router?.selectedRoute?.id == d.id) load(app, current)
            else {
                val route = router?.routes?.firstOrNull { it.id == d.id && it.isEnabled } ?: error("No receiver")
                status.value = "Connecting to ${d.name}…"; route.select()
            }
        } catch (_: Throwable) { pending = null; Server.stop(); status.value = "Couldn't start casting" }
    }

    private fun load(ctx: Context, s: CastSession) {
        val job = pending ?: return
        pending = null
        val tv = runCatching { s.castDevice?.inetAddress as? Inet4Address }.getOrNull()
        if (tv == null || !s.isConnected || router?.selectedRoute?.id != job.device || job.epoch != MediaPrivacy.generation) {
            Server.stop(); status.value = "Couldn't verify the selected TV."; return
        }
        val local = wifiAddress(ctx, job.route, tv) ?: run { Server.stop(); status.value = WAIT; return }
        try {
            val client = s.remoteMediaClient ?: error("No receiver")
            val privateFile = Store.isPrivate(ctx, job.file)
            val url = Server.serve(job.file, local, tv) {
                job.epoch == MediaPrivacy.generation && job.route == routeEpoch && permitted(job.route)
            } ?: error("Connection unavailable")
            val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                putString(MediaMetadata.KEY_TITLE, if (privateFile) "Private video" else job.title)
            }
            val info = MediaInfo.Builder(url).setStreamType(MediaInfo.STREAM_TYPE_BUFFERED).setContentType(mime(job.file.name)).setMetadata(meta).build()
            if (!Server.running || !permitted(job.route)) error("Connection changed")
            client.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build())
            status.value = if (privateFile) "Playing private video on the TV" else "Playing on the TV: ${job.title}"
            val current = Server.id
            main.postDelayed(object : Runnable {
                override fun run() {
                    if (!Server.running || current != Server.id) return
                    val valid = runCatching { s.isConnected && s.castDevice?.inetAddress == tv && router?.selectedRoute?.id == job.device &&
                        wifiAddress(ctx, job.route, tv) == local }.getOrDefault(false)
                    if (valid) main.postDelayed(this, 1000) else invalidate()
                }
            }, 1000)
        } catch (_: Throwable) { Server.stop(); status.value = "Couldn't share the video with the TV" }
    }

    fun stop(ctx: Context) {
        pending = null
        Server.stop()
        runCatching { manager?.endCurrentSession(true) }
        status.value = null
    }

    fun mime(name: String) = when (name.substringAfterLast('.', "").lowercase()) { "mp4", "m4v" -> "video/mp4"; "webm" -> "video/webm"; "mkv" -> "video/x-matroska"; "mov" -> "video/quicktime"; "avi" -> "video/x-msvideo"; else -> "video/mp4" }

    private fun wifiAddress(ctx: Context, epoch: Long, receiver: Inet4Address?): Inet4Address? {
        return try {
            if (!permitted(epoch)) return null
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
            val network = cm.activeNetwork ?: return null
            if (network != Net.selected || cm.boundNetworkForProcess?.let { it != network } == true) return null
            val caps = cm.getNetworkCapabilities(network) ?: return null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return null
            val props = cm.getLinkProperties(network) ?: return null
            val link = props.linkAddresses.firstOrNull { item ->
                val a = item.address as? Inet4Address ?: return@firstOrNull false
                a.isSiteLocalAddress && (receiver == null || sameSubnet(a, receiver, item.prefixLength))
            }
            link?.address as? Inet4Address
        } catch (_: Throwable) { null }
    }

    internal fun sameSubnet(local: Inet4Address, remote: Inet4Address, prefix: Int): Boolean {
        if (prefix !in 8..30 || !local.isSiteLocalAddress || !remote.isSiteLocalAddress || local == remote) return false
        val a = java.nio.ByteBuffer.wrap(local.address).int
        val b = java.nio.ByteBuffer.wrap(remote.address).int
        val mask = -1 shl (32 - prefix)
        val host = b and mask.inv()
        return (a and mask) == (b and mask) && host != 0 && host != mask.inv()
    }

    /** Each transfer has an immutable receiver, file and random path. Stop closes all accepted clients too. */
    object Server {
        private class Session(val socket: ServerSocket, val file: File, val source: PrivateDisk.Reader, val tv: Inet4Address,
            val path: String, val permitted: () -> Boolean) {
            val clients = HashSet<Socket>()
        }
        @Volatile private var session: Session? = null
        fun serving(paths: Set<String>) = session?.file?.absolutePath?.let { it in paths } == true
        val running get() = session != null
        val id get() = session?.path

        @Synchronized internal fun serve(f: File, ip: Inet4Address, tv: Inet4Address?, allowed: () -> Boolean): String? {
            stop()
            if (tv == null || !allowed() || !f.isFile || f.length() <= 0) return null
            val ss = try { ServerSocket(0, 8, ip) } catch (_: Exception) { return null }
            return try {
                val path = "/${UUID.randomUUID()}/video"
                val item = Session(ss, f, PrivateDisk.reader(f), tv, path, allowed)
                session = item
                if (!allowed()) { stop(); return null }
                thread(name = "swarm-cast-server", isDaemon = true) {
                    while (session === item && !ss.isClosed) {
                        val client = try { ss.accept() } catch (_: Exception) { break }
                        if (!register(item, client)) { runCatching { client.close() }; continue }
                        thread(name = "swarm-cast-response", isDaemon = true) {
                            try { answer(item, client) } catch (_: Exception) { }
                            finally { runCatching { client.close() }; synchronized(this@Server) { item.clients.remove(client) } }
                        }
                    }
                    synchronized(this@Server) { if (session === item) stop() }
                }
                "http://${ip.hostAddress}:${ss.localPort}$path"
            } catch (_: Exception) { stop(); runCatching { ss.close() }; null }
        }

        @Synchronized private fun register(item: Session, c: Socket): Boolean {
            if (session !== item || c.inetAddress != item.tv || item.clients.size >= 8) return false
            item.clients += c
            return true
        }

        @Synchronized fun stop() {
            val current = session ?: return
            session = null
            runCatching { current.socket.close() }
            for (client in current.clients) runCatching { client.close() }
            current.clients.clear()
            runCatching { current.source.close() }
        }

        private fun answer(item: Session, c: Socket) {
            fun active() = session === item && item.permitted() && !c.isClosed && c.inetAddress == item.tv
            c.use { s ->
                if (!active()) return
                s.soTimeout = 8000
                val input = BufferedInputStream(s.getInputStream())
                val lines = ArrayList<String>()
                val sb = StringBuilder()
                while (true) { val b = input.read(); if (b < 0) break; if (b == '\n'.code) { val l = sb.toString().trimEnd('\r'); if (l.isEmpty()) break; lines += l; sb.clear() } else sb.append(b.toChar()); if (sb.length > 8192 || lines.size > 80) return }
                val req = lines.firstOrNull()?.split(' ') ?: return
                val out = s.getOutputStream()
                val f = item.file
                if (!active() || !f.isFile || req.size < 2 || req[0] !in setOf("GET", "HEAD") || req[1] != item.path) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray()); return
                }
                val len = item.source.length()
                val range = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter("=")?.substringBefore(',')?.trim()
                var start = 0L; var end = len - 1
                if (range != null) {
                    val a = range.substringBefore('-').trim().toLongOrNull(); val b = range.substringAfter('-').trim().toLongOrNull()
                    if (a == null && b != null) start = maxOf(0L, len - b)          // "bytes=-500": the last 500 bytes
                    else { if (a != null) start = a; if (b != null) end = minOf(b, len - 1) }
                    if (start < 0 || start >= len || start > end) { out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$len\r\nContent-Length: 0\r\n\r\n".toByteArray()); return }
                }
                val head = (if (range != null) "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/$len\r\n" else "HTTP/1.1 200 OK\r\n") +
                    "Content-Type: ${mime(f.name)}\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\nAccess-Control-Allow-Origin: *\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
                out.write(head.toByteArray())
                if (req[0] == "HEAD") return
                val buf = ByteArray(64 * 1024)
                try {
                    var pos = start
                    while (pos <= end && active()) {
                        val n = synchronized(item.source) {
                            item.source.seek(pos)
                            item.source.read(buf, 0, minOf(buf.size.toLong(), end - pos + 1).toInt())
                        }
                        if (n <= 0 || !active()) return
                        out.write(buf, 0, n)
                        pos += n
                    }
                    out.flush()
                } finally { buf.fill(0) }
            }
        }
    }
}

/** The list of TVs to cast to, with a Stop casting button while one is playing. */
@Composable
fun CastPicker(file: File, title: String, onClose: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val devices by Cast.devices.collectAsState()
    val status by Cast.status.collectAsState()
    var confirm by remember(file) { mutableStateOf<Cast.Device?>(null) }
    val privateFile = remember(file) { Store.isPrivate(ctx, file) }
    confirm?.let { device ->
        ConfirmItsYou({
            confirm = null
            if (!MediaPrivacy.blocked) Cast.play(ctx, device, file, title)
        }, { confirm = null })
    }
    DisposableEffect(Unit) { Cast.startLooking(ctx); onDispose { Cast.stopLooking() } }
    androidx.compose.material3.AlertDialog(onDismissRequest = onClose, title = { androidx.compose.material3.Text("Cast to TV") }, text = {
        Column {
            androidx.compose.material3.Text(status ?: if (devices.isEmpty()) "Looking for TVs and Chromecasts on your Wi-Fi…" else "Choose where to play \"$title\"",
                fontSize = androidx.compose.ui.unit.TextUnit(14f, androidx.compose.ui.unit.TextUnitType.Sp))
            if (devices.isEmpty() && status == null) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
            devices.forEach { d ->
                androidx.compose.material3.TextButton(onClick = { if (privateFile) confirm = d else Cast.play(ctx, d, file, title) }, modifier = Modifier.fillMaxWidth()) {
                    Icon(androidx.compose.material.icons.Icons.Filled.Tv, null); Spacer(Modifier.width(10.dp)); androidx.compose.material3.Text(d.name, modifier = Modifier.weight(1f))
                }
            }
            androidx.compose.material3.Text("Choosing a TV sends the video over unencrypted local Wi-Fi. Only use a trusted network and TV. Locking Swarm Pro or changing networks stops the stream. The TV may keep playing buffered video.",
                fontSize = androidx.compose.ui.unit.TextUnit(12f, androidx.compose.ui.unit.TextUnitType.Sp), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp))
        }
    }, confirmButton = { androidx.compose.material3.TextButton(onClick = onClose) { androidx.compose.material3.Text("Close") } },
        dismissButton = { if (status?.startsWith("Playing") == true) androidx.compose.material3.TextButton(onClick = { Cast.stop(ctx); onClose() }) { androidx.compose.material3.Text("Stop casting") } })
}
