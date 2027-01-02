// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.play

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.flow.MutableStateFlow
import uk.jj.swarm.Db
import uk.jj.swarm.MediaPrivacy
import uk.jj.swarm.Prefs
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.StreamInfo
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import uk.jj.swarm.secure.PrivateDisk
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * Lets the video player read a file that is still downloading. When the player asks for a part that has not
 * arrived yet, the read waits and tells the torrent engine to fetch those pieces first.
 */
@UnstableApi
class TorrentDataSource(private val info: StreamInfo) : BaseDataSource(true) {
    private val cache = uk.jj.swarm.engine.PieceCache.of(info)
    private var raf: PrivateDisk.Reader? = null
    private val access = PlaybackAccess(setOf(info.file.absolutePath))
    private var uri: Uri? = null
    private var pos = 0L
    private var remaining = 0L
    private var opened = false
    private var lastPiece = -1
    private val ahead = ReadAhead()

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        ahead.wipe()
        uri = dataSpec.uri
        pos = dataSpec.position
        if (pos > info.size) throw IOException("Position past end of file")
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(dataSpec.length, info.size - pos) else info.size - pos
        if (remaining > 0) waitPiece(((info.fileOffset + pos) / info.pieceLength).toInt())
        var waited = 0
        while (!info.file.exists()) { sleep(200); waited += 200; if (waited > 90000) throw IOException("The file has not started downloading yet") }
        access.checkOpen()
        raf = try { PrivateDisk.reader(info.file) } catch (e: Exception) { throw IOException("Could not open download", e) }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val abs = info.fileOffset + pos
        val piece = (abs / info.pieceLength).toInt()
        waitPiece(piece)
        // Each time the player moves into a new piece, ask for the ones after it, so it rarely has to stop and wait.
        if (piece != lastPiece) { lastPiece = piece; cache.want(piece + 1, info.window, info.lastPiece) }
        val pieceEnd = (piece + 1).toLong() * info.pieceLength - info.fileOffset
        val n = minOf(length.toLong(), remaining, pieceEnd - pos).toInt()
        val f = raf ?: throw IOException("closed")
        var r = -1; var tries = 0
        while (r <= 0) {
            try {
                access.checkOpen()
                // Never past the end of this piece: the next one may not have arrived yet.
                r = ahead.read(buffer, offset, n, minOf(remaining, pieceEnd - pos)) { b, o, l -> f.seek(pos); f.read(b, o, l) }
                access.checkAfter(buffer, offset, r)
            } catch (e: Exception) {
                ahead.wipe()
                buffer.fill(0, offset, offset + n)
                throw IOException("Could not read download", e)
            }
            if (r <= 0) { if (++tries > 100) throw IOException("Could not read downloaded data"); sleep(100) }
        }
        pos += r; remaining -= r
        bytesTransferred(r)
        return r
    }

    private fun waitPiece(p: Int) {
        if (cache.has(p)) return
        cache.want(p, info.window, info.lastPiece)
        StreamStatus.waiting(info, p)
        try {
            var waited = 0
            while (!cache.has(p)) {
                sleep(250); waited += 250
                if (waited % 5000 == 0) cache.want(p, info.window, info.lastPiece)
                if (waited == 20000) cache.urgent(p)
                if (waited > 180000) throw IOException("Timed out waiting for this part of the video. Check seeders and connection.")
            }
        } finally { StreamStatus.arrived(info, p) }
    }

    private fun sleep(ms: Long) { access.checkOpen(); try { Thread.sleep(ms) } catch (e: InterruptedException) { throw InterruptedIOException() } }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        ahead.wipe()
        try { raf?.close() } catch (e: Exception) { }
        raf = null
        if (opened) { opened = false; transferEnded() }
    }
}

/**
 * Swarm Pro 1.2: plays a file sealed in the vault, decrypting a block at a time as the player reads. Nothing plain is
 * written anywhere. If Swarm Pro locks, reading stops at once.
 */
@UnstableApi
class VaultDataSource(private val ctx: Context, private val item: uk.jj.swarm.secure.Vault.Item) : BaseDataSource(false) {
    private var reader: uk.jj.swarm.secure.Vault.Reader? = null
    private var uri: Uri? = null
    private var pos = 0L
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        pos = dataSpec.position
        if (pos > item.size) throw IOException("Position past end of file")
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(dataSpec.length, item.size - pos) else item.size - pos
        reader = try { uk.jj.swarm.secure.Vault.reader(ctx, item) }
        catch (e: Exception) { throw IOException("Could not open sealed media", e) }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val r = reader ?: throw IOException("closed")
        val n = try { r.read(pos, buffer, offset, minOf(length.toLong(), remaining).toInt()) }
        catch (e: Exception) { throw IOException("Could not read sealed media", e) }
        if (n <= 0) return C.RESULT_END_OF_INPUT
        pos += n; remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        reader?.close(); reader = null
        if (opened) { opened = false; transferEnded() }
    }
}

/** What the player is waiting for, so the screen can say so and not just spin. */
object StreamStatus {
    @Volatile private var info: StreamInfo? = null
    @Volatile private var piece = -1
    @Volatile private var since = 0L

    fun waiting(i: StreamInfo, p: Int) { info = i; piece = p; since = System.currentTimeMillis() }
    fun arrived(i: StreamInfo, p: Int) { if (piece == p) piece = -1 }
    fun clear() { piece = -1; info = null }

    /** Two short lines for the screen, or null when nothing is being waited for. */
    fun text(): String? {
        val i = info ?: return null
        val p = piece
        if (p < 0) return null
        val tailFrom = i.lastPiece - ((8L * 1024 * 1024) / i.pieceLength).toInt().coerceAtLeast(1)
        val what = when {
            p - i.firstPiece <= i.window -> "Getting the start of the video"
            p >= tailFrom -> "Getting the index at the end of the file"
            else -> "Waiting for the next part to download"
        }
        val t = Engine.torrents.value.firstOrNull { it.hash == i.hash }
        val secs = (System.currentTimeMillis() - since) / 1000
        val blocked = Engine.blocked.value
        val swarm = when {
            blocked != null -> "Downloads are on hold: $blocked. Change this in Settings to watch now."
            t == null -> ""
            t.state == uk.jj.swarm.engine.TState.PAUSED -> "The torrent is paused. Resume it to carry on."
            t.state == uk.jj.swarm.engine.TState.ERROR -> "The torrent has a problem: ${t.error ?: "unknown"}"
            t.seeds + t.peers == 0 -> "Not connected to anyone sharing it right now"
            else -> "${t.seeds + t.peers} connected · ${uk.jj.swarm.Fmt.speed(t.dl.toLong())}"
        }
        return what + (if (secs >= 5) " (${secs}s)" else "…") + (if (swarm.isEmpty()) "" else "\n" + swarm)
    }
}

@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {
    private var status: android.widget.TextView? = null
    private var streaming = false
    private var opened = false
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private val statusTick = object : Runnable {
        override fun run() {
            val p = player; val v = vlc
            val busy = if (v != null) v.buffering else (p == null || p.playbackState == Player.STATE_BUFFERING || p.playbackState == Player.STATE_IDLE)
            val t = if (!opened || openNote != null) (openNote ?: "Opening…") else if (busy && streaming) StreamStatus.text() else null
            status?.let { v -> v.text = t ?: ""; v.visibility = if (t == null) android.view.View.GONE else android.view.View.VISIBLE }
            if (p != null && nothingToSee(p)) switchToAllFormats(startAt, builtIn = true)
            ui.postDelayed(this, 500)
        }
    }
    private var player: ExoPlayer? = null
    /** Swarm Pro 1.3: the built-in all-formats engine, used when the main player can't open or decode a file. */
    @Volatile private var vlc: AllFormatsPlayer? = null
    private var switched = false
    /** 1.9.8: for noticing a main player that never shows its picture. */
    private val parsers = Parsers()
    private val noPicture = NoPicture()
    private var firstPicture = false
    private var startAt = 0L
    private var fileName = ""

    /**
     * True once the main player has had long enough and there is still nothing on the screen: sound over a black picture,
     * a decoder that took the video and gave nothing back, or a parser that has stopped getting anywhere. Waiting for
     * a download is none of these, and neither is playing on with the screen off.
     */
    private fun nothingToSee(p: ExoPlayer): Boolean {
        if (firstPicture || switched || !opened || !p.playWhenReady || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return false
        val all = p.totalBufferedDuration >= 3000 || (p.duration > 0 && p.bufferedPosition >= p.duration)
        return noPicture.tooLong(
            playing = p.isPlaying && p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO),
            stalled = p.playbackState == Player.STATE_BUFFERING && (all || parsers.stuckFor() > 1000)
        )
    }
    private var isPrivate = false
    private var inVault: uk.jj.swarm.secure.Vault.Item? = null
    private var inStream: StreamInfo? = null
    private var inSubs: List<File> = emptyList()
    private var path = ""
    @Volatile private var playHash: String? = null
    @Volatile private var openNote: String? = null

    /**
     * Gets the file ready to play from the torrent. A torrent added a moment ago may not have its file list yet:
     * wait for it (saying so on screen) rather than falling back to reading a file that is still empty.
     */
    private fun waitStream(hash: String, index: Int): StreamInfo? {
        // Make sure it is running and not waiting in the queue. Ended in onDestroy.
        if (playHash == null) { playHash = hash; Engine.playBegin(hash) }
        var waited = 0
        while (!isFinishing && !isDestroyed) {
            Engine.stream(hash, index)?.let { openNote = null; return it }
            openNote = "Getting the torrent's details…"
            if (waited > 120_000) break
            Thread.sleep(500); waited += 500
        }
        openNote = null
        return null
    }
    private var musicWasPlaying = false

    companion object {
        // Keep weak references because a new player can be opened before Android destroys the old one.
        private val activities = java.util.WeakHashMap<PlayerActivity, Unit>()

        /** Revoke only media being deleted. May be called from a storage worker. */
        fun revokePaths(paths: Collection<String>) {
            if (paths.isEmpty()) return
            val removing = paths.toSet()
            PlaybackAccess.revoke(removing)
            val release = Runnable {
                if (pending?.let { it in removing } == true) pending = null
                if (showing?.let { it in removing } == true) showing = null
                activities.keys.toList().filter { activity ->
                    activity.path in removing || activity.inSubs.any { it.absolutePath in removing }
                }.forEach { it.closeImmediately() }
                Music.revokePaths(removing)
            }
            val main = android.os.Looper.getMainLooper()
            if (main == android.os.Looper.myLooper()) release.run()
            else android.os.Handler(main).postAtFrontOfQueue(release)
        }

        fun closeForPrivacy() {
            pending = null
            showing = null
            activities.keys.toList().forEach { it.closeImmediately() }
        }

        fun startUri(ctx: Context, uri: Uri) {
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra("path", uri.toString()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }

        @Volatile private var lastStart = 0L
        @Volatile private var pending: String? = null     // asked to open, not on screen yet
        @Volatile private var showing: String? = null     // on screen now
        /** True while [path] is open in the player or about to be (1.4: auto-seal leaves such a file alone). */
        fun isShowing(path: String): Boolean = showing == path || pending == path

        /** Swarm Pro 1.2: plays a file sealed in the vault. */
        fun startVault(ctx: Context, item: uk.jj.swarm.secure.Vault.Item) {
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra("path", "vault:" + item.id)   // 1.9.9: not its name, which Android would keep
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).apply { if (ctx !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        }

        fun start(ctx: Context, file: File, title: String, hash: String? = null, index: Int = -1) {
            // A second tap while the player is opening, or already showing the same file, must not open another one.
            val now = android.os.SystemClock.elapsedRealtime()
            val path = file.absolutePath
            if (showing == path || (pending == path && now - lastStart < 8000)) return
            lastStart = now; pending = path
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra("path", path).putExtra("title", title).putExtra("hash", hash).putExtra("index", index)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .apply { if (ctx !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        }
    }

    private fun closeImmediately() {
        musicWasPlaying = false
        opened = false
        window.decorView.visibility = android.view.View.INVISIBLE
        sniff?.interrupt()
        val p = player; player = null
        val v = vlc; vlc = null
        runCatching { p?.release() }
        runCatching { v?.release() }
        inVault = null; fileName = ""
        finish()
    }

    /** The screen stays on while a video plays, or is waiting for more of it to arrive, and may go off as usual once it is paused. */
    private fun stayAwake(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onResume() {
        super.onResume()
        if (MediaPrivacy.blocked) closeImmediately()
        else if (Prefs.lockOn) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val p = intent.getStringExtra("path") ?: return
        if (p == path) return            // the same video is already on screen
        setIntent(intent); recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (MediaPrivacy.blocked) { pending = null; finish(); return }
        activities[this] = Unit
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars()); systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        path = intent.getStringExtra("path") ?: run { finish(); return }
        val hash = intent.getStringExtra("hash")
        val index = intent.getIntExtra("index", -1)
        val file = File(path)
        val isContent = path.startsWith("content://")
        // Swarm Pro 1.2: a sealed file plays straight from the vault. With the app lock on, the player is kept out of
        // screenshots and the recent-apps preview, and closes as soon as Swarm Pro locks.
        val fromVault = path.startsWith("vault:")
        val private = fromVault || (!isContent && uk.jj.swarm.Store.isPrivate(this, file))
        isPrivate = private
        if (private || Prefs.lockOn) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        lockWatch = ui.let { h -> object : Runnable { override fun run() { if (MediaPrivacy.blocked) closeImmediately() else h.postDelayed(this, 300) } } }.also { ui.post(it) }
        val mediaUri = if (isContent) Uri.parse(path) else Uri.fromFile(file)

        musicWasPlaying = Music.isPlaying()
        if (musicWasPlaying) Music.pause()

        val p = ExoPlayer.Builder(this, DefaultRenderersFactory(this).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON))
            .setMediaSourceFactory(DefaultMediaSourceFactory(this, parsers))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true).build()
        player = p
        val view = PlayerView(this)
        view.player = p
        view.setShowSubtitleButton(true)
        view.setShowNextButton(false); view.setShowPreviousButton(false)
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
        view.controllerShowTimeoutMs = 3500
        if (private || Prefs.lockOn) (view.videoSurfaceView as? android.view.SurfaceView)?.setSecure(true)
        setContentView(view)

        // Status line under the spinner: says what is being waited for.
        val st = android.widget.TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt()); textSize = 14f; gravity = android.view.Gravity.CENTER_HORIZONTAL
            setShadowLayer(4f, 0f, 1f, 0xFF000000.toInt()); text = "Opening…"
        }
        status = st
        val d = resources.displayMetrics.density
        addContentView(st, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.CENTER).apply { topMargin = (86 * d).toInt(); leftMargin = (24 * d).toInt(); rightMargin = (24 * d).toInt() })
        showing = path; if (pending == path) pending = null
        ui.post(statusTick)

        p.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (switched || !events.containsAny(Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) return
                val busy = player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING
                if (busy || !player.playWhenReady) stayAwake(player.playWhenReady)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (isFinishing || player !== p) return
                // Swarm Pro 1.3: a type or codec the main player can't handle goes to the built-in all-formats engine.
                if (!switched && Formats.isFormatError(error)) { switchToAllFormats(p.currentPosition.coerceAtLeast(0), Formats.isDecoderError(error)); return }
                cantPlay(error.cause?.message ?: error.message ?: "Unknown error")
            }
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                // The picture or the sound is in a format the main player can't decode, or didn't even list (it would play
                // silently or with a black screen): let the all-formats engine play it instead.
                if (switched || player !== p) return
                val plan = Formats.plan(tracks, fileName, Formats::phoneDecodes)
                if (plan != Formats.Plan.PLAY) ui.post { if (!switched && player === p) switchToAllFormats(p.currentPosition.coerceAtLeast(0), plan == Formats.Plan.HAND_OVER_BUILT_IN) }
            }
            override fun onRenderedFirstFrame() { firstPicture = true }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) { Db.get(this@PlayerActivity).savePosition(path, 0, p.duration.coerceAtLeast(0)); finish() }
            }
        })

        // Asking the engine about the file, and the database for the place last reached, can both take a moment
        // when the phone is busy. Neither may hold up the screen, so they run on their own thread.
        Thread({
            // A video opened from the Video tab or another app may still be downloading. If it belongs to one of
            // Swarm's torrents, read it through the torrent so it plays now rather than once it has finished.
            var h = hash; var ix = index
            if (fromVault) {
                val vaultItem = try { uk.jj.swarm.secure.Vault.find(this, path.removePrefix("vault:")) }
                    catch (_: Exception) { null }
                if (vaultItem == null) {
                    ui.post { if (!isDestroyed && !isFinishing && player === p) finish() }
                    return@Thread
                }
                val saved = try { Db.get(this).position(path) } catch (t: Throwable) { 0L }
                ui.post {
                    if (MediaPrivacy.blocked || isFinishing || isDestroyed || player !== p) return@post
                    inVault = vaultItem; fileName = vaultItem.name; startAt = saved
                    if (Formats.allFormatsFirst(vaultItem.name)) { opened = true; switchToAllFormats(saved); return@post }
                    p.setMediaSource(ProgressiveMediaSource.Factory(DataSource.Factory { VaultDataSource(applicationContext, vaultItem) }, parsers)
                        .createMediaSource(MediaItem.Builder().setUri(Uri.parse("vault://" + vaultItem.id)).build()))
                    if (saved > 5000) p.seekTo(saved)
                    p.prepare(); p.playWhenReady = true; opened = true
                }
                return@Thread
            }
            if (!isContent && (h == null || ix < 0)) try { Engine.locate(file)?.let { h = it.first; ix = it.second } } catch (t: Throwable) { }
            val stream = try { if (!isContent && h != null && ix >= 0 && !Engine.fileComplete(h!!, ix)) waitStream(h!!, ix) else null } catch (t: Throwable) { null }
            val subs = ArrayList<MediaItem.SubtitleConfiguration>()
            if (stream == null && !isContent) try {
                val base = file.nameWithoutExtension
                file.parentFile?.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.startsWith(base) && f != file && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
                        val mime = when (f.extension.lowercase()) { "srt" -> MimeTypes.APPLICATION_SUBRIP; "vtt" -> MimeTypes.TEXT_VTT; "ass", "ssa" -> MimeTypes.TEXT_SSA; else -> null }
                        if (mime != null) subs += MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(f)).setMimeType(mime).setLabel(f.name.removePrefix(base).trim('.', ' ').ifBlank { "Subtitles" }).setSelectionFlags(0).build()
                    }
                }
            } catch (t: Throwable) { }
            val saved = try { Db.get(this).position(path) } catch (t: Throwable) { 0L }
            // The file's own name decides the engine; a video shared from another app is looked up by its display name.
            val name = if (isContent) try {
                contentResolver.query(mediaUri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            } catch (t: Throwable) { null } ?: "" else file.name
            ui.post {
                if (MediaPrivacy.blocked || isFinishing || isDestroyed || player !== p) return@post
                inStream = stream; inSubs = subs.mapNotNull { it.uri.path?.let(::File) }; fileName = name; startAt = saved
                if (stream != null) {
                    streaming = true; Engine.streaming.incrementAndGet()
                    if (playHash == null) { playHash = stream.hash; Engine.playBegin(stream.hash) }
                    Toast.makeText(this, "Playing while it downloads. It may pause to wait for data.", Toast.LENGTH_LONG).show()
                }
                if (Formats.allFormatsFirst(name)) { opened = true; switchToAllFormats(saved); return@post }
                if (stream != null) {
                    p.setMediaSource(ProgressiveMediaSource.Factory(DataSource.Factory { TorrentDataSource(stream) }, parsers).createMediaSource(MediaItem.fromUri(Uri.fromFile(file))))
                } else {
                    val b = MediaItem.Builder().setUri(mediaUri)
                    if (subs.isNotEmpty()) b.setSubtitleConfigurations(subs)
                    if (private) {
                        // Route sidecar subtitles through the same private reader as the video.
                        val allowed = (inSubs + file).associateBy { Uri.fromFile(it) }
                        val access = PlaybackAccess(allowed.values.map { it.absolutePath }.toSet())
                        val source = DefaultMediaSourceFactory(DataSource.Factory { PrivatePlayback(allowed, access) }, parsers)
                        p.setMediaSource(source.createMediaSource(b.build()))
                    } else p.setMediaItem(b.build())
                }
                if (saved > 5000) p.seekTo(saved)
                p.prepare()
                p.playWhenReady = true
                opened = true
            }
        }, "swarm-player-open").start()
    }

    /** The "Can't play" message. Private files never leave Swarm Pro. */
    private fun cantPlay(message: String) {
        stayAwake(false)
        if (isFinishing) return
        val isContent = path.startsWith("content://")
        val b = AlertDialog.Builder(this)
            .setTitle("Can't play this video")
            .setMessage(message + if (isPrivate) "\n\nPrivate files only open inside Swarm Pro. To try another player app, use Copy out first." else "\n\nYou can try another player app.")
        if (!isPrivate && inVault == null) b.setPositiveButton("Open with…") { _, _ -> if (isContent) try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(path), "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } catch (e: Exception) { } else uk.jj.swarm.Actions.openExternal(this, File(path)); finish() }
        b.setNegativeButton("Close") { _, _ -> finish() }
            .setOnCancelListener { finish() }.show()
    }

    /**
     * Swarm Pro 1.3: hands the video to the built-in all-formats engine, carrying on from [at]. A file still downloading
     * or sealed in the vault is read through Swarm Pro's own private file handle (no copies, no network socket).
     * [builtIn]: with the engine's own decoder, because the phone's can't show this one.
     */
    private fun switchToAllFormats(at: Long, builtIn: Boolean = false) {
        if (MediaPrivacy.blocked || switched || isFinishing || isDestroyed) return
        switched = true
        // Forgotten first: a main player that is slow to let go reports that as an error, which has nothing to do with this video now.
        val old = player; player = null
        old?.release()
        playAllFormats(at, builtIn)
    }

    private fun playAllFormats(at: Long, builtIn: Boolean) {
        val title = intent.getStringExtra("title") ?: inVault?.name ?: File(path).name
        val v = AllFormatsPlayer(this, title, isPrivate || Prefs.lockOn, builtIn, object : AllFormatsPlayer.Callbacks {
            override fun ended() { Db.get(this@PlayerActivity).savePosition(path, 0, vlc?.duration ?: 0); finish() }
            override fun failed(message: String) { cantPlay(message) }
            override fun playing(on: Boolean) = stayAwake(on)
            override fun noPicture() {
                if (MediaPrivacy.blocked || isFinishing || isDestroyed) return
                vlc?.release(); vlc = null
                playAllFormats(at, builtIn = true)
            }
        })
        vlc = v
        setContentView(v.root)
        status?.let { st -> (st.parent as? android.view.ViewGroup)?.removeView(st); addStatus(st) }
        val vault = inVault; val stream = inStream; val subs = inSubs
        val app = applicationContext
        // Swarm Pro 1.3 security: look at the start of the file first, off the screen's thread (a downloading file may
        // have to wait for its first piece). A text file of links is refused: see Formats.isLinkList.
        sniff = Thread({
            var reader: SeqReader? = null
            try {
                // 1.9.8: the first time on a phone this takes a while, so say so. Nothing of the video is open yet.
                val first = FontList.isFirst(app)
                val say = Runnable { openNote = if (first) "Getting the player ready. This is only needed once…" else "Getting the player ready…" }
                ui.postDelayed(say, 1000)
                try { FontList.make(app) } finally { ui.removeCallbacks(say); ui.post { openNote = null } }
                if (MediaPrivacy.blocked || isFinishing || isDestroyed || vlc !== v) return@Thread
                val head = ByteArray(Formats.HEAD); var n = 0
                when {
                    vault != null -> { reader = SeqReader(vault.size) { VaultDataSource(app, vault) }; n = reader.read(0, head, head.size) }
                    stream != null -> { reader = SeqReader(stream.size) { TorrentDataSource(stream) }; n = reader.read(0, head, head.size) }
                    path.startsWith("content://") -> contentResolver.openInputStream(Uri.parse(path))?.use { s -> while (n < head.size) { val r = s.read(head, n, head.size - n); if (r < 0) break; n += r } }
                    isPrivate -> {
                        val input = File(path)
                        val access = PlaybackAccess((subs + input).map { it.absolutePath }.toSet())
                        reader = SeqReader(input.length()) { PrivatePlayback(input, access) }
                        n = reader.read(0, head, head.size)
                    }
                    else -> PrivateDisk.input(File(path)).use { f -> n = maxOf(0, f.read(head, 0, head.size)) }
                }
                val links = try { Formats.isLinkList(head, n) } finally { head.fill(0) }
                val r = reader
                ui.post {
                    if (MediaPrivacy.blocked || isFinishing || isDestroyed || vlc !== v) { r?.close(); return@post }
                    if (links) { r?.close(); cantPlay("This file isn't a real video: it's a list of web links (a playlist). Swarm Pro doesn't open these, because following the links could show your real IP address to whoever made it."); return@post }
                    try {
                        v.start({ l, keep ->
                            when {
                                r != null -> AllFormatsPlayer.secureMedia(app, l, keep, r, subs)
                                path.startsWith("content://") -> AllFormatsPlayer.contentMedia(app, l, keep, Uri.parse(path))
                                else -> AllFormatsPlayer.fileMedia(l, File(path), subs)
                            }
                        }, at)
                        opened = true
                    } catch (t: Throwable) {
                        r?.close()
                        try { v.release() } catch (e: Throwable) { }
                        vlc = null
                        cantPlay("Swarm Pro couldn't start its all-formats player on this phone.")
                    }
                }
            } catch (t: Throwable) {
                reader?.close()
                ui.post { if (!isFinishing && !isDestroyed && vlc === v) cantPlay(if (t is java.io.InterruptedIOException) "Stopped." else (t.message ?: "This file couldn't be read.")) }
            }
        }, "swarm-allformats-open").also { it.start() }
    }

    @Volatile private var sniff: Thread? = null

    private fun addStatus(st: android.widget.TextView) {
        val d = resources.displayMetrics.density
        addContentView(st, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.CENTER).apply { topMargin = (86 * d).toInt(); leftMargin = (24 * d).toInt(); rightMargin = (24 * d).toInt() })
    }

    private fun savePos() {
        if (!opened || MediaPrivacy.blocked) return
        val epoch = MediaPrivacy.generation
        val v = vlc; val p = player
        if (v == null && p == null) return
        val pos = v?.position ?: p!!.currentPosition; val dur = v?.duration ?: p!!.duration
        val at = path; val app = applicationContext
        // The database can be busy. Never make the screen wait for it.
        Thread {
            if (epoch != MediaPrivacy.generation || MediaPrivacy.blocked) return@Thread
            try { if (dur > 0) Db.get(app).savePosition(at, if (pos > dur - 15000) 0 else pos, dur) else if (pos > 0) Db.get(app).savePosition(at, pos, 0) } catch (t: Throwable) { }
        }.start()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (MediaPrivacy.blocked || isPrivate) return
        if (player?.isPlaying == true || vlc?.isPlaying == true) try { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) } catch (e: Exception) { }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        (findViewById<android.view.View>(android.R.id.content) as? android.view.ViewGroup)?.getChildAt(0)?.let { v -> (v as? PlayerView)?.useController = !isInPictureInPictureMode }
        vlc?.allowControls(!isInPictureInPictureMode)
    }

    override fun onStop() {
        super.onStop()
        savePos()
        if (!Prefs.bgVideo && !isInPictureInPictureMode) { player?.pause(); vlc?.pause() }
    }

    private var lockWatch: Runnable? = null

    override fun onDestroy() {
        activities.remove(this)
        savePos()
        ui.removeCallbacksAndMessages(null)
        if (showing == path) showing = null
        if (streaming) { streaming = false; Engine.streaming.decrementAndGet(); StreamStatus.clear() }
        playHash?.let { Engine.playEnd(it) }; playHash = null
        sniff?.interrupt(); sniff = null
        val old = player; player = null
        old?.release()
        vlc?.release(); vlc = null
        if (!MediaPrivacy.blocked && musicWasPlaying && Prefs.resumeMusic) Music.resume()
        super.onDestroy()
    }
}

data class Track(val title: String, val artist: String, val album: String, val path: String, val duration: Long)
data class MusicState(val title: String = "", val artist: String = "", val playing: Boolean = false, val active: Boolean = false, val position: Long = 0, val duration: Long = 0)

/**
 * A queue with any private files is kept off the service player. An opaque ID alone would not
 * prevent embedded tags, album art or the next track in a mixed queue from reaching MediaSession.
 * Playback controls in Swarm Pro continue to use the active player for both kinds of queue.
 */
object Music {
    private var servicePlayer: ExoPlayer? = null
    private var local: ExoPlayer? = null
    private var labels = emptyList<Pair<String, String>>()
    private var trackPaths = emptySet<String>()
    internal fun revokePaths(paths: Set<String>) {
        if (trackPaths.any { it in paths }) stop()
    }
    private val player: ExoPlayer? get() = local ?: servicePlayer
    private var controller: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    val state = MutableStateFlow(MusicState())

    @OptIn(UnstableApi::class)
    private fun create(ctx: Context): ExoPlayer {
        val p = ExoPlayer.Builder(ctx.applicationContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(ctx.applicationContext, Parsers()))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true).build()
        p.addListener(object : Player.Listener {
            override fun onEvents(pl: Player, events: Player.Events) {
                if (pl === player) publish()
            }
        })
        return p
    }

    /** A service starting late can never attach to the private player. */
    fun get(ctx: Context): ExoPlayer = servicePlayer ?: create(ctx).also { servicePlayer = it }

    fun publish() {
        val p = player
        if (p == null || p.mediaItemCount == 0 || (p === local && MediaPrivacy.blocked)) {
            state.value = MusicState()
            return
        }
        val text = if (p === local) labels.getOrNull(p.currentMediaItemIndex) ?: ("Private audio" to "")
            else p.mediaMetadata.let { it.title?.toString().orEmpty() to it.artist?.toString().orEmpty() }
        state.value = MusicState(text.first, text.second, p.isPlaying, true, p.currentPosition.coerceAtLeast(0), p.duration.coerceAtLeast(0))
    }

    private fun connect(ctx: Context) {
        if (controller == null) try {
            controller = MediaController.Builder(ctx.applicationContext, SessionToken(ctx.applicationContext, ComponentName(ctx.applicationContext, MusicService::class.java))).buildAsync()
        } catch (_: Exception) { }
    }

    fun playUri(ctx: Context, uri: Uri) {
        if (MediaPrivacy.blocked || uri.scheme != "content") return
        stop()
        val p = get(ctx)
        p.setMediaItem(MediaItem.Builder().setUri(uri).setMediaId(java.util.UUID.randomUUID().toString()).build())
        p.prepare(); p.play()
        connect(ctx)
    }

    @OptIn(UnstableApi::class)
    fun play(ctx: Context, tracks: List<Track>, index: Int) {
        if (MediaPrivacy.blocked || tracks.isEmpty()) return
        val privateQueue = tracks.any {
            runCatching { uk.jj.swarm.Store.isPrivate(ctx, File(it.path)) }.getOrDefault(true)
        }
        if (MediaPrivacy.blocked) return
        stop()
        val p = if (privateQueue) {
            labels = tracks.map { it.title to it.artist }
            create(ctx).also { local = it }
        } else get(ctx)
        trackPaths = tracks.map { File(it.path).absolutePath }.toSet()
        val items = tracks.map { t ->
            val metadata = if (privateQueue) MediaMetadata.Builder().setTitle("Private audio").build()
                else MediaMetadata.Builder().setTitle(t.title).setArtist(t.artist).setAlbumTitle(t.album).build()
            MediaItem.Builder().setUri(Uri.fromFile(File(t.path))).setMediaId(java.util.UUID.randomUUID().toString())
                .setMediaMetadata(metadata).build()
        }
        val startAt = index.coerceIn(0, tracks.lastIndex)
        if (privateQueue) {
            val access = PlaybackAccess(trackPaths)
            val allowed = tracks.map { File(it.path) }.associateBy { Uri.fromFile(it) }
            val factory = ProgressiveMediaSource.Factory(DataSource.Factory { PrivatePlayback(allowed, access) }, Parsers())
            p.setMediaSources(items.map { factory.createMediaSource(it) }, startAt, 0)
        } else p.setMediaItems(items, startAt, 0)
        if (MediaPrivacy.blocked) { stop(); return }
        p.prepare(); p.play()
        if (!privateQueue) connect(ctx)
    }

    fun isPlaying() = player?.isPlaying == true
    fun pause() { player?.pause() }
    fun resume() { if (!MediaPrivacy.blocked) player?.play() }
    fun toggle() { if (!MediaPrivacy.blocked) player?.let { if (it.isPlaying) it.pause() else it.play() } }
    fun next() { player?.let { if (it.hasNextMediaItem()) it.seekToNextMediaItem() } }
    fun prev() { player?.let { if (it.currentPosition > 4000 || !it.hasPreviousMediaItem()) it.seekTo(0) else it.seekToPreviousMediaItem() } }
    fun seek(ms: Long) { player?.seekTo(ms) }
    fun shuffle(on: Boolean) { player?.shuffleModeEnabled = on }
    fun onLock() { if (local != null) stop() }
    fun stop() {
        val old = local
        local = null
        labels = emptyList()
        trackPaths = emptySet()
        state.value = MusicState()
        runCatching { old?.release() }
        servicePlayer?.let { it.stop(); it.clearMediaItems() }
    }
}

class MusicService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        session = MediaSession.Builder(this, Music.get(this)).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        session?.release(); session = null
        super.onDestroy()
    }
}
