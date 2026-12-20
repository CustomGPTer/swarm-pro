// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.wifi.WifiManager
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
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import kotlin.concurrent.thread

// ------------------------------------------------------------------------------------------------ album covers

/** Swarm Pro: album covers for the Music tab. The picture inside the file, else cover.jpg / folder.jpg beside it. */
object Covers {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount }
    private val none = HashSet<String>()

    fun load(path: String, px: Int): Bitmap? {
        cache.get(path)?.let { return it }
        synchronized(none) { if (path in none) return null }
        val bytes = try { MediaMetadataRetriever().run { try { setDataSource(path); embeddedPicture } finally { release() } } } catch (t: Throwable) { null }
        val bmp = (bytes?.let { decode(it, px) }) ?: folderImage(File(path).parentFile, px)
        if (bmp != null) cache.put(path, bmp) else synchronized(none) { none += path }
        return bmp
    }

    private fun folderImage(dir: File?, px: Int): Bitmap? {
        val files = dir?.listFiles() ?: return null
        val pick = listOf("cover", "folder", "front", "album").firstNotNullOfOrNull { n -> files.firstOrNull { it.nameWithoutExtension.equals(n, true) && it.extension.lowercase() in setOf("jpg", "jpeg", "png", "webp") } }
            ?: files.filter { it.extension.lowercase() in setOf("jpg", "jpeg", "png") && it.length() in 10_000..8_000_000 }.takeIf { it.size in 1..2 }?.first()
        return pick?.let { try { decode(it.readBytes(), px) } catch (t: Throwable) { null } }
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
        CastOptions.Builder().setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID).build()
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
    private var pending: Pair<File, String>? = null
    private var listening = false

    private fun selector() = MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)).build()

    /** Starts looking for TVs. Call [stopLooking] when the picker closes. */
    fun startLooking(ctx: Context) {
        try {
            CastContext.getSharedInstance(ctx.applicationContext)   // sets up the Cast library the first time
            val r = MediaRouter.getInstance(ctx.applicationContext); router = r
            fun refresh() { devices.value = r.routes.filter { it.matchesSelector(selector()) && !it.isDefault && it.isEnabled }.map { Device(it.id, it.name) } }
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

    fun stopLooking() { try { cb?.let { router?.removeCallback(it) } } catch (t: Throwable) { }; cb = null }

    /** Connects to [d] and plays [file] on it. */
    fun play(ctx: Context, d: Device, file: File, title: String) {
        try {
            val cc = CastContext.getSharedInstance(ctx.applicationContext)
            pending = file to title
            if (!listening) {
                listening = true
                cc.sessionManager.addSessionManagerListener(object : SessionManagerListener<CastSession> {
                    override fun onSessionStarted(s: CastSession, id: String) = load(ctx, s)
                    override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) = load(ctx, s)
                    override fun onSessionEnded(s: CastSession, error: Int) { Server.stop(); status.value = null }
                    override fun onSessionStartFailed(s: CastSession, error: Int) { status.value = "Couldn't connect to the TV"; Server.stop() }
                    override fun onSessionStarting(s: CastSession) { status.value = "Connecting to the TV…" }
                    override fun onSessionEnding(s: CastSession) {}
                    override fun onSessionResumeFailed(s: CastSession, error: Int) {}
                    override fun onSessionSuspended(s: CastSession, reason: Int) {}
                    override fun onSessionResuming(s: CastSession, id: String) {}
                }, CastSession::class.java)
            }
            val current = cc.sessionManager.currentCastSession
            if (current != null && current.isConnected && router?.selectedRoute?.id == d.id) load(ctx, current)
            else router?.routes?.firstOrNull { it.id == d.id }?.let { it.select(); status.value = "Connecting to ${d.name}…" }
        } catch (t: Throwable) { Log.w("SwarmPro", "cast play", t); status.value = "Couldn't start casting" }
    }

    private fun load(ctx: Context, s: CastSession) {
        val (file, title) = pending ?: return
        pending = null
        val ip = wifiAddress(ctx) ?: run { status.value = "Connect the phone to the same Wi-Fi as the TV"; return }
        // Swarm Pro 1.3 security: only the TV may fetch the video, and only over Wi-Fi.
        val tv = try { s.castDevice?.inetAddress } catch (t: Throwable) { null }
        val url = Server.serve(file, ip, tv, Store.isPrivate(ctx, file)) ?: run { status.value = "Couldn't share the video with the TV"; return }
        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply { putString(MediaMetadata.KEY_TITLE, title) }
        val info = MediaInfo.Builder(url).setStreamType(MediaInfo.STREAM_TYPE_BUFFERED).setContentType(mime(file.name)).setMetadata(meta).build()
        s.remoteMediaClient?.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build())
        status.value = "Playing on the TV: $title"
    }

    /** Stops casting and the little web server. */
    fun stop(ctx: Context) {
        try { CastContext.getSharedInstance(ctx.applicationContext).sessionManager.endCurrentSession(true) } catch (t: Throwable) { }
        Server.stop(); status.value = null
    }

    fun mime(name: String) = when (name.substringAfterLast('.', "").lowercase()) { "mp4", "m4v" -> "video/mp4"; "webm" -> "video/webm"; "mkv" -> "video/x-matroska"; "mov" -> "video/quicktime"; "avi" -> "video/x-msvideo"; else -> "video/mp4" }

    private fun wifiAddress(ctx: Context): String? {
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback || ni.name.startsWith("tun") || ni.name.startsWith("rmnet")) continue
                for (a in ni.inetAddresses) if (a is Inet4Address && a.isSiteLocalAddress) return a.hostAddress
            }
        } catch (t: Throwable) { }
        return null
    }

    /**
     * One file, one random path, byte ranges for seeking. Answers nothing else. Since 1.3 it listens only on the
     * phone's Wi-Fi address (not mobile data or a VPN), answers only the TV when the TV's address is known, and stops
     * handing out a private file while Swarm Pro is locked.
     */
    object Server {
        private var sock: ServerSocket? = null
        @Volatile private var file: File? = null
        @Volatile private var token = ""
        @Volatile private var only: java.net.InetAddress? = null
        @Volatile private var private = false

        @Synchronized fun serve(f: File, ip: String, tv: java.net.InetAddress? = null, isPrivate: Boolean = false): String? {
            stop()
            return try {
                val ss = ServerSocket(0, 8, java.net.InetAddress.getByName(ip)); sock = ss; file = f; only = tv?.takeIf { it is java.net.Inet4Address }; private = isPrivate
                token = UUID.randomUUID().toString().replace("-", "")
                thread(name = "swarm-cast-server", isDaemon = true) { while (!ss.isClosed) { try { val c = ss.accept(); thread(isDaemon = true) { answer(c) } } catch (t: Throwable) { } } }
                "http://$ip:${ss.localPort}/$token/" + java.net.URLEncoder.encode(f.name, "UTF-8").replace("+", "%20")
            } catch (t: Throwable) { null }
        }

        @Synchronized fun stop() { try { sock?.close() } catch (t: Throwable) { }; sock = null; file = null }

        private fun answer(c: Socket) {
            c.use { s ->
                val input = BufferedInputStream(s.getInputStream())
                val lines = ArrayList<String>()
                val sb = StringBuilder()
                while (true) { val b = input.read(); if (b < 0) break; if (b == '\n'.code) { val l = sb.toString().trimEnd('\r'); if (l.isEmpty()) break; lines += l; sb.clear() } else sb.append(b.toChar()); if (sb.length > 8192) return }
                val req = lines.firstOrNull()?.split(' ') ?: return
                val out = s.getOutputStream()
                val f = file
                val tv = only
                val allowed = (tv == null || s.inetAddress?.hostAddress == tv.hostAddress) && !(private && uk.jj.swarm.AppLock.locked.value)
                if (f == null || !allowed || req.size < 2 || !req[1].startsWith("/$token/")) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray()); return }
                val len = f.length()
                val range = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter("=")?.substringBefore(',')?.trim()
                var start = 0L; var end = len - 1
                if (range != null) {
                    val a = range.substringBefore('-').trim().toLongOrNull(); val b = range.substringAfter('-').trim().toLongOrNull()
                    if (a == null && b != null) start = maxOf(0L, len - b)          // "bytes=-500": the last 500 bytes
                    else { if (a != null) start = a; if (b != null) end = minOf(b, len - 1) }
                    if (start >= len || start > end) { out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$len\r\nContent-Length: 0\r\n\r\n".toByteArray()); return }
                }
                val head = (if (range != null) "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/$len\r\n" else "HTTP/1.1 200 OK\r\n") +
                    "Content-Type: ${mime(f.name)}\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                out.write(head.toByteArray())
                if (req[0] == "HEAD") return
                RandomAccessFile(f, "r").use { raf ->
                    raf.seek(start); val buf = ByteArray(64 * 1024); var left = end - start + 1
                    while (left > 0) { val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) break; out.write(buf, 0, n); left -= n }
                }
                out.flush()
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
    DisposableEffect(Unit) { Cast.startLooking(ctx); onDispose { Cast.stopLooking() } }
    androidx.compose.material3.AlertDialog(onDismissRequest = onClose, title = { androidx.compose.material3.Text("Cast to TV") }, text = {
        Column {
            androidx.compose.material3.Text(status ?: if (devices.isEmpty()) "Looking for TVs and Chromecasts on your Wi-Fi…" else "Choose where to play \"$title\"",
                fontSize = androidx.compose.ui.unit.TextUnit(14f, androidx.compose.ui.unit.TextUnitType.Sp))
            if (devices.isEmpty() && status == null) androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
            devices.forEach { d ->
                androidx.compose.material3.TextButton(onClick = { Cast.play(ctx, d, file, title) }, modifier = Modifier.fillMaxWidth()) {
                    Icon(androidx.compose.material.icons.Icons.Filled.Tv, null); Spacer(Modifier.width(10.dp)); androidx.compose.material3.Text(d.name, modifier = Modifier.weight(1f))
                }
            }
            androidx.compose.material3.Text("The phone and the TV need to be on the same Wi-Fi. The video plays from the phone, so keep Swarm Pro open nearby. Most TVs play MP4 best.",
                fontSize = androidx.compose.ui.unit.TextUnit(12f, androidx.compose.ui.unit.TextUnitType.Sp), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp))
        }
    }, confirmButton = { androidx.compose.material3.TextButton(onClick = onClose) { androidx.compose.material3.Text("Close") } },
        dismissButton = { if (status?.startsWith("Playing") == true) androidx.compose.material3.TextButton(onClick = { Cast.stop(ctx); onClose() }) { androidx.compose.material3.Text("Stop casting") } })
}
