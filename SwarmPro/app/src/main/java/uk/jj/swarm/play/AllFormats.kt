// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.play

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.common.util.CodecSpecificDataUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.upstream.Loader
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import uk.jj.swarm.Kind
import uk.jj.swarm.LegacyErase
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * 1.9.7: the all-formats engine saves a video's built-in cover picture, as an ordinary unencrypted file, in a folder
 * that can be named after its artist and album. It has no setting to stop this, so an empty file takes that folder's
 * place and the engine has nowhere to save to. Playing is not affected, and the font list it keeps beside it stays.
 */
internal object CoverCache {
    /** The folder LibVLC takes as its home folder. */
    private const val HOME = "vlc"

    /** Deletes every cover saved by an earlier version and keeps the folder shut. True once that is checked. */
    @Synchronized fun close(ctx: Context): Boolean = try {
        val cache = File(ctx.applicationContext.getDir(HOME, Context.MODE_PRIVATE), ".cache")
        val art = File(cache, "art")
        if (!shut(art)) {
            if (Files.exists(art.toPath(), NOFOLLOW_LINKS)) remove(art)
            cache.mkdirs()
            art.createNewFile()
        }
        shut(art)
    } catch (_: Exception) { false }

    /** The same for a phone where the engine may never have run: its folder is not created just to be checked. */
    fun sweep(ctx: Context): Boolean = !File(ctx.applicationContext.dataDir, "app_$HOME").exists() || close(ctx)

    private fun shut(f: File) = Files.isRegularFile(f.toPath(), NOFOLLOW_LINKS) && f.length() == 0L

    /** Links are removed, never followed. */
    private fun remove(f: File) {
        if (Files.isDirectory(f.toPath(), NOFOLLOW_LINKS)) checkNotNull(f.listFiles()).forEach { remove(it) }
        else if (Files.isRegularFile(f.toPath(), NOFOLLOW_LINKS)) LegacyErase.overwrite(f)
        Files.delete(f.toPath())
    }
}

/**
 * Swarm Pro 1.3: which of the two built-in players opens a file.
 *
 * The main player (Media3) handles the common types and plays while downloading. Anything it can't open or decode goes
 * to the all-formats engine (libVLC), which is also built into Swarm Pro. No other app is ever used.
 */
object Formats {
    /** Types the main player can't open at all, so they go straight to the all-formats engine. */
    val ALL_FORMATS_FIRST = setOf(
        "wmv", "asf", "wtv", "dvr-ms", "rm", "rmvb", "rv", "vob", "mpg", "mpeg", "mpe", "m1v", "m2v", "mpv", "mp2v",
        "m2p", "evo", "vro", "tod", "m2ts", "mts", "m2t", "trp", "divx", "xvid", "ogm", "dv", "dif", "mxf", "gxf", "nsv",
        "amv", "bik", "smk", "nut", "y4m", "ivf", "roq", "264", "h264", "265", "h265", "hevc", "avs", "vc1"
    )

    fun allFormatsFirst(name: String) = Kind.ext(name) in ALL_FORMATS_FIRST

    /**
     * True when the main player stopped because it can't read or decode the file (its container, a codec or the
     * sound format), rather than a disk or download problem. Those go to the all-formats engine.
     */
    fun isFormatError(code: Int) = code in 3000..5999 || code == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK

    /**
     * 1.9.6: also true when the main player itself broke on the file. It reports that as an ordinary read error
     * ("Unexpected ArrayIndexOutOfBoundsException…") or as an unspecified one, so the code alone isn't enough.
     */
    fun isFormatError(error: PlaybackException): Boolean =
        isFormatError(error.errorCode) || error.errorCode == PlaybackException.ERROR_CODE_UNSPECIFIED ||
            generateSequence(error.cause) { it.cause }.take(8).any { it is Loader.UnexpectedLoaderException }

    /** 1.9.8: true when the phone's own decoder gave up, so the all-formats engine should use its built-in one. */
    fun isDecoderError(error: PlaybackException) = error.errorCode in 4000..4999

    /** What the main player should do once it has listed a file's picture and sound. */
    enum class Plan { PLAY, HAND_OVER, HAND_OVER_BUILT_IN }

    /**
     * 1.9.8: whether the main player can really show this file.
     *
     * It leaves a picture format it doesn't know off its list without saying so, and then plays the sound over a black
     * screen. And when the phone's decoder isn't made for a picture (10-bit or 4:2:2 colour), it tries it all the same,
     * which is often a black screen too. Both go to the all-formats engine: the second with that engine's built-in
     * decoder, because the phone's has already been ruled out. [decodes] answers for a picture on this phone.
     */
    fun plan(tracks: Tracks, name: String, decodes: (Format) -> Boolean): Plan {
        if (tracks.isEmpty) return Plan.PLAY
        val picture = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (picture.isEmpty()) { if (!Kind.isAudio(name)) return Plan.HAND_OVER }
        else if (!tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) return Plan.HAND_OVER
        else if (picture.none { g -> (0 until g.length).any { g.isTrackSupported(it, true) && decodes(g.getTrackFormat(it)) } }) return Plan.HAND_OVER_BUILT_IN
        if (tracks.containsType(C.TRACK_TYPE_AUDIO) && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO, true)) return Plan.HAND_OVER
        return Plan.PLAY
    }

    /**
     * True for a picture with more than ordinary 8-bit 4:2:0 colour, from the codec text in the file ("avc1.6E0028" is
     * 10-bit H.264). Only these are checked against the decoder's list: phones are made for the ordinary ones, and some
     * leave those off the list.
     */
    fun isDemanding(codecs: String?): Boolean {
        val p = codecs?.trim()?.split('.') ?: return false
        val profile = p.getOrNull(1) ?: return false
        return when (p[0]) {
            "avc1", "avc2", "avc3", "avc4" -> profile.take(2).toIntOrNull(16)?.let { it !in setOf(66, 77, 88, 100) } ?: false
            "hvc1", "hev1" -> profile.trimStart('A', 'B', 'C') !in setOf("1", "3")
            "vp09" -> profile != "00"
            "av01" -> (p.getOrNull(3) ?: "08") != "08" || profile != "0"
            else -> false
        }
    }

    /** Whether a decoder on this phone is made for this picture. */
    fun phoneDecodes(f: Format): Boolean {
        if (!isDemanding(f.codecs)) return true
        // A decoder for plain 10-bit also shows HDR, though not every phone lists that separately.
        return listOf(f, f.buildUpon().setColorInfo(null).build()).any { g ->
            CodecSpecificDataUtil.getCodecProfileAndLevel(g) != null && try {
                MediaCodecUtil.getDecoderInfosSoftMatch(MediaCodecSelector.DEFAULT, g, false, false).any { it.isFormatFunctionallySupported(g) }
            } catch (_: MediaCodecUtil.DecoderQueryException) { true }
        }
    }

    /** How much of the start of a file [isLinkList] looks at. */
    const val HEAD = 4096

    private val LINK_STARTS = listOf("#", "<", "[", "http:", "https:", "rtsp", "rtmp", "mms:", "mmsh:", "pnm:", "ftp:", "smb:", "nfs:",
        "sftp:", "udp:", "rtp:", "srt:", "file:", "upnp:", "sgi", "smiltext", "v=0")

    /**
     * Swarm Pro 1.3 security: true when a "video" is really a text file of links: a streaming playlist (HLS, DASH,
     * Smooth), a playlist (M3U, PLS, ASX, XSPF, WPL, SMIL) or a stream description (SDP). The all-formats engine would
     * follow the links and connect to whatever server they name, which could reveal your real IP address to a stranger.
     * Real video files are binary, so these are refused before the engine sees them.
     */
    fun isLinkList(head: ByteArray, n: Int = head.size): Boolean {
        if (n <= 0) return false
        var i = 0
        // Byte-order marks: UTF-8, or UTF-16 (no video file starts with these).
        if (n >= 2 && ((head[0] == 0xFF.toByte() && head[1] == 0xFE.toByte()) || (head[0] == 0xFE.toByte() && head[1] == 0xFF.toByte()))) return true
        if (n >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) i = 3
        while (i < n && (head[i] == ' '.code.toByte() || head[i] == '\t'.code.toByte() || head[i] == '\r'.code.toByte() || head[i] == '\n'.code.toByte())) i++
        val start = String(head, i, minOf(16, n - i), Charsets.ISO_8859_1).lowercase()
        if (LINK_STARTS.any { start.startsWith(it) }) return true
        // Otherwise: a file with no control bytes and mostly plain characters in its first few KB is text, not a video.
        var high = 0
        for (j in 0 until n) { val b = head[j].toInt() and 0xFF; if (b < 0x09 || b in 0x0E..0x1F || b == 0x7F) return false; if (b >= 0x80) high++ }
        return high * 10 < n * 3
    }
}

/**
 * 1.9.8: before its first picture the all-formats engine makes a list of the phone's own fonts, for subtitles. It said it
 * was playing while it did, so the screen stayed black, for a long time on some phones, and closing it started the job
 * again. Now the list is made first, with a message on the screen, and kept. It holds the names of the phone's fonts
 * and nothing about any video.
 */
internal object FontList {
    @Volatile private var made = false

    /** True if this phone has no list yet, so making it will take a while. */
    fun isFirst(ctx: Context) = File(ctx.applicationContext.dataDir, "app_vlc/.cache/fontconfig").list().isNullOrEmpty()

    /** Makes the list if there isn't one, which can take a while; otherwise only checks it. Not for the main thread. */
    @Synchronized fun make(ctx: Context) {
        if (made) return
        try {
            check(CoverCache.close(ctx))
            val l = LibVLC(ctx.applicationContext, ArrayList(ENGINE_OPTIONS))
            try { made = l.buildFontCache() } finally { l.release() }
        } catch (_: Throwable) { }   // the engine then makes it while playing, as before
    }
}

/** Options for every start of the all-formats engine. */
internal val ENGINE_OPTIONS = listOf(
    "--no-metadata-network-access",   // never looks anything up online
    "--no-auto-preparse",             // reads nothing it wasn't asked to play
    "--no-playlist-autostart",        // never plays on into other items a file points to
    "--no-sub-autodetect-file",       // subtitles are added by Swarm Pro itself
    "--no-video-title-show", "--no-snapshot-preview", "--no-stats", "--quiet"
)

/**
 * 1.9.8: notices a player that is running with nothing to see. It is asked every [step] ms, and answers true once there
 * has been no picture for too long.
 */
internal class NoPicture(private val step: Long = 500) {
    private var soundOnly = 0L
    private var waiting = 0L

    /**
     * [playing]: the clock is moving, and there is a picture that hasn't appeared. [stalled]: it isn't moving, though the
     * file has been read and nothing is being waited for.
     */
    fun tooLong(playing: Boolean, stalled: Boolean): Boolean {
        if (playing) soundOnly += step
        waiting = if (stalled) waiting + step else 0
        return soundOnly >= PLAYING || waiting >= STALLED
    }

    companion object { const val PLAYING = 4_000L; const val STALLED = 10_000L }
}

/**
 * Lets the all-formats engine read from any of Swarm Pro's own data sources (a file still downloading, or a file sealed
 * in the vault) at any position. Reading on from where the last read ended keeps the source open; a jump reopens it.
 */
@UnstableApi
class SeqReader(val size: Long, open: () -> DataSource) : Closeable {
    /** 1.9.9: forgotten once closed, because it knows the file's name. */
    @Volatile private var source: (() -> DataSource)? = open
    private var ds: DataSource? = null
    private var at = -1L
    @Volatile private var closed = false
    var opens = 0; private set

    /** Fills [buf] from [offset]; returns how many bytes were read (fewer only at the end of the file). */
    @Synchronized fun read(offset: Long, buf: ByteArray, len: Int): Int {
        if (closed) throw IOException("closed")
        if (len <= 0 || offset >= size) return 0
        if (ds == null || offset != at) reopen(offset)
        val want = minOf(len.toLong(), size - offset).toInt()
        var got = 0
        val d = ds ?: throw IOException("closed")
        while (got < want) {
            if (closed) throw IOException("closed")
            val n = d.read(buf, got, want - got)
            if (n == C.RESULT_END_OF_INPUT) break
            if (n <= 0) throw IOException("No media data")
            got += n; at += n
        }
        return got
    }

    private fun reopen(offset: Long) {
        try { ds?.close() } catch (e: Exception) { }
        ds = null
        val d = (source ?: throw IOException("closed"))(); opens++
        try {
            d.open(DataSpec.Builder().setUri(Uri.parse("swarm://play")).setPosition(offset).build())
            ds = d; at = offset
        } catch (e: Exception) {
            runCatching { d.close() }
            throw e
        }
    }

    /** Stops any read in progress from carrying on (the read itself is ended by interrupting its thread). */
    fun abort() { closed = true }

    override fun close() {
        closed = true
        synchronized(this) { try { ds?.close() } catch (e: Exception) { }; ds = null; source = null }
    }
}

/**
 * A private, in-memory file handle for the all-formats engine. Android hands the engine a file descriptor whose reads
 * come straight back into Swarm Pro; nothing is written anywhere and no network socket is opened, so no other app on
 * the phone can reach the video. Vault files are decrypted a block at a time, exactly as in the main player.
 */
@UnstableApi
class SecureFd(ctx: Context, private val reader: SeqReader, private val owner: SecureFd? = null) : Closeable {
    /** Handles on this thread that Android hasn't finished with yet: this one and its subtitles. */
    private val open = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var closing = false
    // Sidecar descriptors share the movie's worker. Never start a thread per subtitle.
    private val thread: HandlerThread = owner?.thread ?: HandlerThread("swarm-secure-read").apply { start() }
    val pfd: ParcelFileDescriptor = try {
        ctx.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
            ParcelFileDescriptor.MODE_READ_ONLY,
            object : ProxyFileDescriptorCallback() {
                override fun onGetSize(): Long = reader.size
                /** Android reads into the same few buffers every time. They hold the video, so they are blanked at the end. */
                private val buffers = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ByteArray, Boolean>())
                override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                    if (buffers.size < 8) buffers += data
                    return try { reader.read(offset, data, size) } catch (t: Throwable) {
                        data.fill(0)
                        throw ErrnoException("onRead", OsConstants.EIO)
                    }
                }
                override fun onRelease() { reader.close(); buffers.forEach { it.fill(0) }; buffers.clear(); (owner ?: this@SecureFd).released() }
            },
            Handler(thread.looper)
        ).also { (owner ?: this).open.incrementAndGet() }
    } catch (e: Exception) {
        reader.close()
        if (owner == null) thread.quitSafely()
        throw e
    }

    /** Ends a read that is waiting for the torrent, so the engine can stop straight away. */
    fun abort() { reader.abort(); if (owner == null) thread.interrupt() }

    override fun close() {
        abort()
        try { pfd.close() } catch (e: Exception) { }
        reader.close()
        if (owner != null) return
        // 1.9.9: the thread stays until Android has said it is finished with the file. Stopping it first meant that message
        // was lost, and Android kept hold of this handle, with the file's name, until Swarm Pro itself was closed.
        closing = true
        if (open.get() <= 0) thread.quitSafely()
        else thread.looper?.let { Handler(it).postDelayed({ thread.quitSafely() }, 10_000) }   // null once it has already stopped
    }

    private fun released() { if (open.decrementAndGet() <= 0 && closing) thread.quitSafely() }

    companion object {
        /**
         * 1.9.9: a file handle's contents pass through buffers that belong to Android. This reads blanks through them, so the
         * last of a vault video isn't what is left there.
         */
        fun rinse(ctx: Context) {
            val thread = HandlerThread("swarm-rinse").apply { start() }
            try {
                val size = 2L * 1024 * 1024
                repeat(2) {
                    val gone = java.util.concurrent.CountDownLatch(1)
                    ctx.getSystemService(StorageManager::class.java).openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, object : ProxyFileDescriptorCallback() {
                        override fun onGetSize(): Long = size
                        override fun onRead(offset: Long, size: Int, data: ByteArray): Int { data.fill(0); return size }
                        override fun onRelease() { gone.countDown() }
                    }, Handler(thread.looper)).use { p ->
                        val b = ByteArray(256 * 1024)
                        java.io.FileInputStream(p.fileDescriptor).let { i -> while (i.read(b) > 0) { } }
                    }
                    gone.await(2, java.util.concurrent.TimeUnit.SECONDS)
                }
            } catch (_: Exception) { } finally { thread.quitSafely() }
        }
    }
}

/**
 * The all-formats player screen: the engine's picture with Swarm Pro's own controls (play/pause, 10-second skips, seek
 * bar, sound track, subtitles, speed and picture size). It only plays what PlayerActivity gives it.
 */
@OptIn(UnstableApi::class)
@SuppressLint("ClickableViewAccessibility", "SetTextI18n")
class AllFormatsPlayer(private val act: Activity, private val title: String, private val secure: Boolean, private val builtIn: Boolean, private val cb: Callbacks) {
    interface Callbacks {
        fun ended(); fun failed(message: String); fun playing(on: Boolean)
        /** The phone's decoder gives the engine no picture: start again with the engine's built-in one. */
        fun noPicture()
    }

    private var lib: LibVLC? = null
    private var mp: MediaPlayer? = null
    private val keep = ArrayList<Closeable>()
    private val ui = Handler(Looper.getMainLooper())
    private val d = act.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    @Volatile var buffering = true; private set
    /** The engine has somewhere to draw, and something to draw there. */
    private var picture = false
    private val noPicture = NoPicture()
    private var length = 0L
    private var time = 0L
    private var dragging = false
    private var controlsAllowed = true
    private var lostFocusWhilePlaying = false
    private var scaleIx = 0
    private var speedIx = 2

    val root = FrameLayout(act).apply { setBackgroundColor(0xFF000000.toInt()) }
    private val video = VLCVideoLayout(act)
    private val controls = FrameLayout(act)
    private val spinner = ProgressBar(act).apply { isIndeterminate = true }
    private val playBtn = button(androidx.media3.ui.R.drawable.exo_icon_pause, "Pause", 64)
    private val seek = SeekBar(act)
    private val timeText = label("0:00")
    private val lengthText = label("0:00")
    private val note = label("").apply { gravity = Gravity.CENTER; visibility = View.GONE }
    private val hide = Runnable { showControls(false) }
    private val pictureTick = object : Runnable { override fun run() { if (lookForPicture()) ui.postDelayed(this, 500) } }

    private val scales = listOf(
        MediaPlayer.ScaleType.SURFACE_BEST_FIT to "Fit to screen", MediaPlayer.ScaleType.SURFACE_FILL to "Fill screen",
        MediaPlayer.ScaleType.SURFACE_16_9 to "16:9", MediaPlayer.ScaleType.SURFACE_4_3 to "4:3",
        MediaPlayer.ScaleType.SURFACE_ORIGINAL to "Original size"
    )
    private val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

    private val audio = act.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        .setOnAudioFocusChangeListener({ change ->
            val p = mp ?: return@setOnAudioFocusChangeListener
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> { lostFocusWhilePlaying = false; p.pause() }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> { if (p.isPlaying) { lostFocusWhilePlaying = true; p.pause() } }
                AudioManager.AUDIOFOCUS_GAIN -> { if (lostFocusWhilePlaying) { lostFocusWhilePlaying = false; p.play() } }
            }
        }, ui).build()
    private val noisy = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { mp?.let { if (it.isPlaying) it.pause() } } }
    private var noisyOn = false

    init { build() }

    private fun label(t: String) = TextView(act).apply {
        text = t; setTextColor(0xFFFFFFFF.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); setShadowLayer(3f, 0f, 1f, 0xFF000000.toInt())
    }

    private fun button(icon: Int, what: String, sizeDp: Int = 48) = ImageButton(act).apply {
        setImageResource(icon); contentDescription = what
        background = null; scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        setPadding(dp(10), dp(10), dp(10), dp(10))
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    /** With the app lock on, the picture's own surface is marked secure too: no screenshots or screen recording. */
    private fun secureSurfaces(v: View) {
        if (v is android.view.SurfaceView) v.setSecure(true)
        if (v is ViewGroup) for (i in 0 until v.childCount) secureSurfaces(v.getChildAt(i))
    }

    private fun build() {
        root.addView(video, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(spinner, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        root.addView(note, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
            .apply { topMargin = dp(86); leftMargin = dp(24); rightMargin = dp(24) })

        // Top: title and the four option buttons.
        val top = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(8), dp(24))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xB0000000.toInt(), 0x00000000))
        }
        top.addView(label(title).apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(button(androidx.media3.ui.R.drawable.exo_ic_audiotrack, "Sound track").apply { setOnClickListener { pickTrack(audio = true) } })
        top.addView(button(androidx.media3.ui.R.drawable.exo_ic_subtitle_on, "Subtitles").apply { setOnClickListener { pickTrack(audio = false) } })
        top.addView(button(androidx.media3.ui.R.drawable.exo_ic_speed, "Speed").apply { setOnClickListener { pickSpeed() } })
        top.addView(button(androidx.media3.ui.R.drawable.exo_ic_fullscreen_enter, "Picture size").apply { setOnClickListener { nextScale() } })
        controls.addView(top, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        // Middle: back 10 s, play/pause, forward 10 s.
        val mid = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        mid.addView(button(androidx.media3.ui.R.drawable.exo_icon_rewind, "Back 10 seconds", 56).apply { setOnClickListener { skip(-10_000) } })
        mid.addView(playBtn.apply { (layoutParams as LinearLayout.LayoutParams).setMargins(dp(28), 0, dp(28), 0); setOnClickListener { toggle() } })
        mid.addView(button(androidx.media3.ui.R.drawable.exo_icon_fastforward, "Forward 10 seconds", 56).apply { setOnClickListener { skip(10_000) } })
        controls.addView(mid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // Bottom: time, seek bar, length.
        val bottom = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(16))
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xB0000000.toInt(), 0x00000000))
        }
        bottom.addView(timeText)
        bottom.addView(seek, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bottom.addView(lengthText)
        controls.addView(bottom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        root.addView(controls, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, v: Int, fromUser: Boolean) { if (fromUser) timeText.text = clock(v.toLong()) }
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true; ui.removeCallbacks(hide) }
            override fun onStopTrackingTouch(s: SeekBar) { dragging = false; mp?.setTime(s.progress.toLong(), false); time = s.progress.toLong(); later() }
        })
        // A tap on the picture shows or hides the controls; a tap on the dimmed controls area hides them again.
        root.setOnClickListener { showControls(controls.visibility != View.VISIBLE) }
        controls.setOnClickListener { showControls(false) }
    }

    /** Starts playing. [makeMedia] builds the engine's media; anything it opens goes in [keep] and is closed on release. */
    fun start(makeMedia: (LibVLC, MutableList<Closeable>) -> Media, startAt: Long) {
        // 1.9.7: without this the engine would leave the video's cover picture on the phone unencrypted.
        check(CoverCache.close(act)) { "The player's folder could not be closed" }
        val l = LibVLC(act, ArrayList(ENGINE_OPTIONS))
        lib = l
        val p = MediaPlayer(l)
        mp = p
        p.attachViews(video, null, true, false)
        // The engine only adds the surfaces it draws on in the line above, so this has to come after it.
        if (secure) secureSurfaces(video)
        p.setEventListener { e -> onEvent(e) }
        val m = makeMedia(l, keep)
        if (builtIn) m.setHWDecoderEnabled(false, false)
        if (startAt > 5000) m.addOption(":start-time=" + (startAt / 1000.0))
        p.media = m
        m.release()
        audio.requestAudioFocus(focus)
        ContextCompat.registerReceiver(act, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED); noisyOn = true
        p.play()
        showControls(true)
        ui.postDelayed(pictureTick, 500)
    }

    /** False once there is nothing left to look for: a picture has appeared, or the screen says why there is none. */
    private fun lookForPicture(): Boolean {
        val p = mp ?: return false
        if (picture) return false
        // Nothing to draw on while the screen is off or another app is in front.
        if (!p.isPlaying || buffering || !video.isShown || !act.hasWindowFocus() && !act.isInPictureInPictureMode) return true
        if (!noPicture.tooLong(playing = true, stalled = false)) return true
        val has = p.videoTracksCount > 0
        if (has && !builtIn) { cb.noPicture(); return false }
        note.text = if (has) "Swarm Pro can't show this video's picture, so this is the sound only." else "This file has sound only, and no picture."
        note.visibility = View.VISIBLE
        spin()
        return false
    }

    /** The spinner stays until there is something to see, not only something to hear. */
    private fun spin() { spinner.visibility = if (buffering || (!picture && note.visibility != View.VISIBLE)) View.VISIBLE else View.GONE }

    private fun onEvent(e: MediaPlayer.Event) {
        when (e.type) {
            MediaPlayer.Event.Vout -> if (e.voutCount > 0) { picture = true; note.visibility = View.GONE; spin() }
            MediaPlayer.Event.Playing -> { buffering = false; spin(); playBtn.setImageResource(androidx.media3.ui.R.drawable.exo_icon_pause); playBtn.contentDescription = "Pause"; later(); cb.playing(true) }
            MediaPlayer.Event.Paused -> { playBtn.setImageResource(androidx.media3.ui.R.drawable.exo_icon_play); playBtn.contentDescription = "Play"; ui.removeCallbacks(hide); cb.playing(false) }
            MediaPlayer.Event.Buffering -> { buffering = e.buffering < 100f; spin() }
            MediaPlayer.Event.TimeChanged -> { time = e.timeChanged; if (buffering) { buffering = false; spin() }; if (!dragging) { seek.progress = time.toInt(); timeText.text = clock(time) } }
            MediaPlayer.Event.LengthChanged -> { length = e.lengthChanged; seek.max = length.toInt().coerceAtLeast(1); lengthText.text = clock(length) }
            // 1.9.8: it also says "ended" straight away for a file it can do nothing with. Don't just close on that.
            MediaPlayer.Event.EndReached -> if (picture || time > 0) cb.ended() else cb.failed(UNREADABLE)
            MediaPlayer.Event.EncounteredError -> cb.failed(UNREADABLE)
        }
    }

    private fun clock(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0); val h = s / 3600; val m = (s / 60) % 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun later() { ui.removeCallbacks(hide); if (mp?.isPlaying == true) ui.postDelayed(hide, 3500) }

    private fun showControls(on: Boolean) {
        controls.visibility = if (on && controlsAllowed) View.VISIBLE else View.GONE
        if (on) later()
    }

    /** Off in picture-in-picture. */
    fun allowControls(on: Boolean) { controlsAllowed = on; if (!on) controls.visibility = View.GONE }

    private fun toggle() { mp?.let { if (it.isPlaying) it.pause() else { audio.requestAudioFocus(focus); it.play() } }; later() }

    private fun skip(by: Long) {
        val p = mp ?: return
        val to = (p.time + by).coerceIn(0, if (length > 0) length - 1000 else Long.MAX_VALUE)
        p.setTime(to, false); time = to; seek.progress = to.toInt(); timeText.text = clock(to); later()
    }

    private fun pickTrack(audio: Boolean) {
        val p = mp ?: return
        val tracks = (if (audio) p.audioTracks else p.spuTracks) ?: emptyArray()
        if (tracks.isEmpty()) { Toast.makeText(act, if (audio) "This video has no sound tracks" else "This video has no subtitles", Toast.LENGTH_SHORT).show(); return }
        val cur = if (audio) p.audioTrack else p.spuTrack
        val names = tracks.map { if (it.id < 0) "Off" else it.name ?: "Track ${it.id}" }.toTypedArray()
        AlertDialog.Builder(act).setTitle(if (audio) "Sound track" else "Subtitles")
            .setSingleChoiceItems(names, tracks.indexOfFirst { it.id == cur }) { dlg, w -> if (audio) p.audioTrack = tracks[w].id else p.spuTrack = tracks[w].id; dlg.dismiss() }
            .show()
    }

    private fun pickSpeed() {
        val p = mp ?: return
        val names = speeds.map { if (it == 1f) "Normal" else "${it}×" }.toTypedArray()
        AlertDialog.Builder(act).setTitle("Speed").setSingleChoiceItems(names, speedIx) { dlg, w -> speedIx = w; p.rate = speeds[w]; dlg.dismiss() }.show()
    }

    private fun nextScale() {
        val p = mp ?: return
        scaleIx = (scaleIx + 1) % scales.size
        p.videoScale = scales[scaleIx].first
        Toast.makeText(act, scales[scaleIx].second, Toast.LENGTH_SHORT).show()
        later()
    }

    val isPlaying: Boolean get() = mp?.isPlaying == true
    val position: Long get() = time
    val duration: Long get() = length
    fun pause() { mp?.pause() }

    fun release() {
        ui.removeCallbacksAndMessages(null)
        // First unblock any read that is waiting for the torrent, so the engine can stop at once.
        keep.forEach { (it as? SecureFd)?.abort() }
        try { audio.abandonAudioFocusRequest(focus) } catch (t: Throwable) { }
        if (noisyOn) { noisyOn = false; try { act.unregisterReceiver(noisy) } catch (t: Throwable) { } }
        mp?.let { p ->
            try { p.setEventListener(null) } catch (t: Throwable) { }
            try { p.stop() } catch (t: Throwable) { }
            try { p.detachViews() } catch (t: Throwable) { }
            try { p.release() } catch (t: Throwable) { }
        }
        mp = null
        try { lib?.release() } catch (t: Throwable) { }
        lib = null
        keep.forEach { try { it.close() } catch (t: Throwable) { } }
        keep.clear()
    }

    companion object {
        private const val UNREADABLE = "This file couldn't be read. It may be damaged, or not a video."

        /** The engine's media for a file on the phone, with any subtitle files that sit next to it. */
        fun fileMedia(l: LibVLC, f: File, subs: List<File>): Media = Media(l, f.absolutePath).also { m ->
            subs.forEach { s -> m.addSlave(IMedia.Slave(IMedia.Slave.Type.Subtitle, 4, Uri.fromFile(s).toString())) }
        }

        /** The engine's media read through Swarm Pro's own reader (downloading or vault files). */
        fun secureMedia(ctx: Context, l: LibVLC, keep: MutableList<Closeable>, reader: SeqReader, subs: List<File> = emptyList()): Media {
            val s = SecureFd(ctx, reader)
            keep += s
            val movie = Media(l, s.pfd.fileDescriptor)
            try {
                // Each local sidecar gets a private, seekable descriptor. Never
                // write decrypted text to a temp file or listen on a socket.
                for (file in subs) {
                    val access = PlaybackAccess(setOf(file.absolutePath))
                    val sub = SecureFd(ctx, SeqReader(file.length()) { PrivatePlayback(file, access) }, s)
                    keep += sub
                    movie.addSlave(IMedia.Slave(IMedia.Slave.Type.Subtitle, 4, "fd://" + sub.pfd.fd))
                }
                return movie
            } catch (e: Exception) {
                movie.release()
                throw e
            }
        }

        /** The engine's media for a video another app shared with Swarm Pro. */
        fun contentMedia(ctx: Context, l: LibVLC, keep: MutableList<Closeable>, uri: Uri): Media {
            val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("Couldn't open the file")
            keep += pfd
            return Media(l, pfd.fileDescriptor)
        }
    }
}
