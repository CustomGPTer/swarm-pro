// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.engine

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.FileStorage
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.AddTorrentAlert
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.ip_filter
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.settings_pack
import uk.jj.swarm.Db
import uk.jj.swarm.Kind
import uk.jj.swarm.Magnet
import uk.jj.swarm.Prefs
import uk.jj.swarm.TRow
import java.io.File
import java.util.Calendar
import uk.jj.swarm.Fmt
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class TState { META, CHECKING, DOWNLOADING, SEEDING, COMPLETE, PAUSED, QUEUED, ERROR }

data class TItem(
    val hash: String, val name: String, val state: TState, val progress: Float, val done: Long, val total: Long,
    val dl: Int, val ul: Int, val seeds: Int, val peers: Int, val eta: Long, val uploaded: Long, val ratio: Float,
    val added: Long, val savePath: String, val error: String?, val hasMeta: Boolean, val sequential: Boolean,
    val completed: Boolean, val swarmSeeds: Int, val swarmPeers: Int,
) {
    val active get() = state == TState.DOWNLOADING || state == TState.META || state == TState.CHECKING || state == TState.QUEUED
}

data class Global(val dl: Long = 0, val ul: Long = 0, val dhtNodes: Long = 0, val downloading: Int = 0, val seeding: Int = 0)
/** One file of a torrent. [gone] is "sealed" or "deleted" for a file taken out of the torrent that way (1.5), else null. */
data class TFile(val index: Int, val path: String, val size: Long, val done: Long, val priority: Int, val gone: String? = null)
data class PeerRow(val ip: String, val client: String, val dl: Int, val ul: Int, val progress: Float)
data class Meta(val name: String, val size: Long, val files: List<Pair<String, Long>>, val seeds: Int = -1, val peers: Int = -1)
data class StreamInfo(val hash: String, val fileIndex: Int, val file: File, val size: Long, val fileOffset: Long, val pieceLength: Int, val numPieces: Int) {
    val firstPiece: Int get() = (fileOffset / pieceLength).toInt()
    val lastPiece: Int get() = ((fileOffset + maxOf(size, 1) - 1) / pieceLength).toInt()
    /**
     * How many pieces to ask for ahead of the player: about 5 MB, whatever the piece size. Kept modest on purpose.
     * Urgent requests jump every queue, and asking one peer for too much at once can stall it.
     */
    val window: Int get() = ((5L * 1024 * 1024 + pieceLength - 1) / pieceLength).toInt().coerceIn(2, 12)
}

/**
 * Which pieces of a torrent have arrived, remembered on this side so the player does not have to ask the
 * engine on every read. Asking is a round trip to the engine's network thread, which is slow when it is busy.
 */
class PieceCache(val hash: String, private val numPieces: Int) {
    private val have = java.util.BitSet(numPieces)
    @Volatile private var handle: TorrentHandle? = null
    @Volatile private var lastRefresh = 0L

    private fun handle(): TorrentHandle? = handle?.takeIf { it.isValid } ?: Engine.find(hash)?.also { handle = it }

    /** One question to the engine brings back every piece that has arrived, so reading on needs no more questions. */
    private fun refresh() {
        val now = System.currentTimeMillis()
        if (now - lastRefresh < 250) return
        lastRefresh = now
        try {
            val bf = handle()?.status(TorrentHandle.QUERY_PIECES)?.pieces() ?: return
            val n = minOf(bf.size(), numPieces)
            synchronized(have) { for (i in 0 until n) if (!have.get(i) && bf.getBit(i)) have.set(i) }
        } catch (t: Throwable) { }
    }

    fun has(piece: Int): Boolean {
        if (synchronized(have) { have.get(piece) }) return true
        refresh()
        return synchronized(have) { have.get(piece) }
    }

    /**
     * Puts these pieces at the front of the ordinary queue. They are not made "urgent" (given a deadline):
     * an urgent piece jumps every queue at once, and on a fast connection that can swamp a peer until it
     * stops answering for a minute, which is what kept the player waiting.
     */
    fun want(from: Int, count: Int, last: Int) {
        try {
            val h = handle() ?: return
            for (p in from..minOf(last, from + count - 1)) {
                if (p < 0 || synchronized(have) { have.get(p) }) continue
                h.piecePriority(p, Priority.TOP_PRIORITY)
            }
        } catch (t: Throwable) { }
    }

    /** Last resort for one piece that still has not come after a long wait: let the engine ask a second peer for it. */
    fun urgent(piece: Int) { try { handle()?.setPieceDeadline(piece, 500) } catch (t: Throwable) { } }

    companion object {
        private val all = HashMap<String, PieceCache>()
        fun of(info: StreamInfo): PieceCache = synchronized(all) { all.getOrPut(info.hash) { PieceCache(info.hash, info.numPieces) } }
        fun forget(hash: String) { synchronized(all) { all.remove(hash) } }
    }
}

object Net {
    @Volatile var connected = false
    @Volatile var metered = false
    /** A VPN that hides your address is on. 1.7: one that doesn't ([VpnCheck]) counts as no VPN. */
    @Volatile var vpn = false
    /** 1.7: any VPN-type app is on, including ad blockers and firewalls that don't hide your address. */
    @Volatile var vpnRaw = false
    /** Swarm Pro: the VPN's network interface (tun0 and the like), for Lock traffic to the VPN. */
    @Volatile var vpnIface: String? = null
    private var cm: ConnectivityManager? = null

    fun init(ctx: Context) {
        if (cm != null) return
        val c = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm = c
        VpnCheck.attach(ctx)
        refresh()
        try {
            c.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = refresh()
                override fun onLost(network: Network) = refresh()
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
            })
        } catch (e: Exception) { Log.w("Swarm Pro", "net callback", e) }
    }

    @Synchronized fun refresh() {
        val c = cm ?: return
        try {
            val n = c.activeNetwork
            val caps = if (n != null) c.getNetworkCapabilities(n) else null
            connected = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val wasMetered = metered
            metered = connected && c.isActiveNetworkMetered
            val was = vpn
            vpnRaw = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            VpnCheck.seen(c, vpnRaw, n, connected)
            vpn = vpnRaw && !VpnCheck.leaky
            val name = if (vpn && n != null) try { c.getLinkProperties(n)?.interfaceName } catch (e: Exception) { null } else null
            if (name != vpnIface) { vpnIface = name; if (Prefs.vpnBind) Prefs.tick.value++ }   // re-applies the engine settings
            // 1.7: opening a port on the router and local discovery depend on the VPN and the kind of network.
            if ((was != vpn || wasMetered != metered) && Prefs.portBoost) Prefs.tick.value++
            // Swarm Pro: act on a dropped VPN at once, not on the next once-a-second check.
            if (was && !vpn) Engine.onVpnLost()
        } catch (e: Exception) { Log.w("Swarm Pro", "net refresh", e) }
    }
}

/**
 * Swarm Pro: pauses everything when a VPN that was on disconnects, and carries on when it is back.
 * The hold survives Swarm Pro being closed and reopened. "Carry on without VPN" lifts it until a VPN is next seen.
 *
 * 1.7: Swarm Pro remembers that you use a VPN (the first time a VPN that hides your address is seen). From then on it
 * also waits for the VPN whenever it starts, or the phone restarts, without one: nothing connects until it's on.
 * "I don't use a VPN any more" forgets it.
 */
object VpnGuard {
    val holding = MutableStateFlow(false)
    /** True while waiting for the VPN you normally use (rather than paused after a drop). */
    @Volatile var waiting = false; private set
    @Volatile private var last: Boolean? = null
    @Volatile private var loaded = false
    /** "Carry on without VPN" was tapped: no hold until a VPN is next seen. */
    @Volatile private var skip = false
    private const val ID = 7701

    @Synchronized fun update(ctx: Context) {
        if (!loaded) { loaded = true; holding.value = Prefs.getB("vpnHold", false); waiting = Prefs.getB("vpnHoldWait", false) }
        // 1.7.1: a VPN that just connected and is still being checked isn't counted yet, either way, so a VPN app
        // that turns out not to hide your address doesn't look like a VPN that came and then dropped.
        if (Net.vpnRaw && VpnCheck.checking) return
        val v = Net.vpn
        val prev = last
        last = v
        if (v) { skip = false; if (!Prefs.vpnUser && VpnCheck.trusted) Prefs.setBQuiet("vpnUser", true) }
        val active = Prefs.vpnMode != 0 && Prefs.vpnPauseOnDrop
        if (!active) { if (holding.value) set(false, false); return }
        if (prev == true && !v && !holding.value && !skip) {
            set(true, false)
            // 1.7.1: a VPN app that turned out not to hide your address has its own notification (VpnCheck).
            if (!(Net.vpnRaw && VpnCheck.leaky)) Notify.alert(ctx, ID, "VPN disconnected: Swarm Pro has paused", "Every download and seed is paused so your IP address isn't shown to other peers. Searching is paused too. They carry on by themselves when your VPN is back.", Notify.CH_VPN)
        } else if (!v && !holding.value && !skip && Prefs.vpnUser && Net.connected && !VpnCheck.checking) {
            set(true, true)
            Notify.alert(ctx, ID, "Waiting for your VPN", "You normally use a VPN, so Swarm Pro won't connect or search until it's on. Open Swarm Pro to carry on without it, or to tell it you don't use a VPN any more.", Notify.CH_VPN)
        } else if (v && holding.value) {
            set(false, false)
            Notify.alert(ctx, ID, "VPN connected: Swarm Pro has carried on", "Your VPN is connected, so downloads, seeding and searching have started again.", Notify.CH_VPN)
        }
    }

    /** True when the VPN settings say nothing should go out right now (Strict mode, Lock to the VPN, a drop, or waiting). */
    fun blocking(): Boolean = (Prefs.vpnMode == 2 && !Net.vpn) || (Prefs.vpnBind && Net.vpnIface == null) || holding.value || VpnCheck.holdingForCheck()

    /** Lifts the hold without a VPN, until a VPN is next seen. */
    fun carryOn() { skip = true; set(false, false) }

    /** For the PC tests: as if Swarm Pro had just started. */
    internal fun restartForTest() { last = null; loaded = false; skip = false }

    /** 1.7: forgets that you use a VPN, so Swarm Pro no longer waits for one when it starts. */
    fun noVpnAnyMore() { Prefs.setB("vpnUser", false); skip = true; set(false, false) }

    private fun set(on: Boolean, wait: Boolean) {
        holding.value = on; waiting = on && wait
        try { Prefs.setBQuiet("vpnHold", on); Prefs.setBQuiet("vpnHoldWait", on && wait) } catch (e: Exception) { }
    }
}

/** Swarm Pro: whether the second speed limits apply right now. Kept outside [Engine] so it can be checked without the torrent library. */
object AltSpeed {
    fun active(hour: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): Boolean {
        if (!Prefs.altOn) return false
        if (Prefs.altNow) return true
        if (!Prefs.altSched) return false
        val s = Prefs.altStart; val e = Prefs.altEnd
        return if (s == e) true else if (s < e) hour in s until e else (hour >= s || hour < e)
    }
}

object Power {
    @Volatile var charging = false
    @Volatile var level = 100
    fun refresh(ctx: Context) {
        try {
            val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
            val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
            val l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val s = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (l >= 0 && s > 0) level = l * 100 / s
        } catch (e: Exception) { }
    }
}

/** The monthly mobile-data limit (Settings > Bandwidth). Counts what Swarm moves while on mobile data this calendar month. */
object DataCap {
    @Volatile private var used = -1L
    @Volatile private var monthKey = ""
    private fun month() = java.text.SimpleDateFormat("yyyyMM", java.util.Locale.UK).format(java.util.Date())

    @Synchronized private fun load() {
        val m = month()
        if (used >= 0 && m == monthKey) return
        if (Prefs.getS("capMonth", "") != m) { Prefs.setQuiet("capMonth", m); Prefs.setLQuiet("capUsed", 0) }
        monthKey = m; used = Prefs.getL("capUsed", 0)
    }

    /** Bytes used on mobile data so far this month. */
    fun used(): Long { load(); return used }
    @Synchronized fun add(bytes: Long) { load(); if (bytes > 0) used += bytes }
    fun save() { if (used >= 0) Prefs.setLQuiet("capUsed", used) }
    @Synchronized fun reset() { load(); used = 0; save() }
    val limitBytes: Long get() = Prefs.dataCapMb.toLong() * 1024 * 1024
    fun reached(): Boolean = Prefs.dataCapMb > 0 && used() >= limitBytes
}

object Engine {
    private const val TAG = "Swarm Pro"
    val sm = SessionManager(false)
    lateinit var app: Context
        private set
    private lateinit var db: Db
    private lateinit var resumeDir: File
    private val reg = ConcurrentHashMap<String, TRow>()
    /** Files chosen before a download started (paths inside the torrent), applied once the torrent's file list is known. */
    private val pendingFiles = ConcurrentHashMap<String, Set<String>>()
    private val startedFlag = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val torrents = MutableStateFlow<List<TItem>>(emptyList())
    val global = MutableStateFlow(Global())
    val blocked = MutableStateFlow<String?>(null)
    val vpnWarn = MutableStateFlow(false)
    val ready = MutableStateFlow(false)
    val events = MutableStateFlow<String?>(null)      // one-shot messages for the UI

    /** Last two minutes of total download / upload speed, newest last. */
    val speedHistory = MutableStateFlow<List<Pair<Long, Long>>>(emptyList())
    private val perTorrentHistory = ConcurrentHashMap<String, ArrayDeque<Int>>()
    @Volatile private var completedThisSession = 0
    @Volatile private var hadWork = false
    @Volatile private var lastPrefsTick = -1
    @Volatile private var stopping = false
    @Volatile private var inTick = false
    /** Torrents being put back into the session after Swarm opened, until the session has each one. */
    private val restoring: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Torrents deleted before the session had put them back (true: with their files). */
    private val goneWhileLoading = ConcurrentHashMap<String, Boolean>()

    val isStarted get() = startedFlag.get()

    fun start(ctx: Context) {
        if (!startedFlag.compareAndSet(false, true)) return
        app = ctx.applicationContext
        Prefs.init(app)
        db = Db.get(app)
        resumeDir = File(app.filesDir, "resume").apply { mkdirs() }
        History.init(db)
        Net.init(app); Power.refresh(app)
        scope.launch(Dispatchers.IO) {
            try {
                val stateFile = File(app.filesDir, "session.state")
                val params = try { if (stateFile.exists()) SessionParams(uk.jj.swarm.secure.SecureFiles.read(app, stateFile)) else SessionParams() } catch (e: Throwable) { SessionParams() }
                // 1.7.1: the VPN rules are looked at before the session starts, so nothing (not even the DHT) connects
                // in the moment between starting and the first check.
                try { VpnGuard.update(app) } catch (e: Throwable) { }
                params.settings = settingsPack()
                try { params.setPosixDiskIO() } catch (e: Throwable) { }
                sm.addListener(listener)
                sm.start(params)
                lastPrefsTick = Prefs.tick.value
                try { gate() } catch (e: Throwable) { Log.w(TAG, "first gate", e) }
                restore()
                // Swarm Pro 1.2: encrypt any resume files and session state left plain by 1.1.3 and earlier.
                try { uk.jj.swarm.secure.SecureFiles.upgrade(app, (resumeDir.listFiles()?.toList() ?: emptyList()) + listOf(File(app.filesDir, "session.state"), pendingFile())) } catch (e: Throwable) { Log.w(TAG, "encrypt old files", e) }
                try { Blocklist.applyCached(app) } catch (e: Throwable) { Log.w(TAG, "blocklist", e) }
                ready.value = true
                loop()
            } catch (t: Throwable) {
                Log.e(TAG, "engine start failed", t)
                events.value = "Torrent engine failed to start: ${t.message}"
            }
        }
    }

    fun settingsPack(): SettingsPack {
        val sp = SettingsPack()
        val port = Prefs.port
        sp.setString(settings_pack.string_types.user_agent.swigValue(), "Swarm/" + uk.jj.swarm.BuildConfig.VERSION_NAME)
        val p = if (port in 1024..65535) port else 0
        val iface = Net.vpnIface
        if (Prefs.vpnBind && iface != null) {
            // Swarm Pro: torrent traffic only through the VPN's own connection, so nothing can leave on the normal one.
            sp.listenInterfaces("$iface:$p")
            sp.setString(settings_pack.string_types.outgoing_interfaces.swigValue(), iface)
        } else if (Prefs.vpnBind) {
            // Locked to the VPN but none is connected: tie the engine to the phone's own loopback, which can't reach the internet.
            sp.listenInterfaces("127.0.0.1:$p")
            sp.setString(settings_pack.string_types.outgoing_interfaces.swigValue(), "lo")
        } else {
            sp.listenInterfaces("0.0.0.0:$p,[::]:$p")
            sp.setString(settings_pack.string_types.outgoing_interfaces.swigValue(), "")
        }
        // Swarm Pro: optional SOCKS5 proxy for peers, trackers and names.
        if (Prefs.proxyOn && Prefs.proxyHost.isNotBlank() && Prefs.proxyPort in 1..65535) {
            val pw = Prefs.proxyUser.isNotBlank()
            sp.setInteger(settings_pack.int_types.proxy_type.swigValue(), (if (pw) settings_pack.proxy_type_t.socks5_pw else settings_pack.proxy_type_t.socks5).swigValue())
            sp.setString(settings_pack.string_types.proxy_hostname.swigValue(), Prefs.proxyHost.trim())
            sp.setInteger(settings_pack.int_types.proxy_port.swigValue(), Prefs.proxyPort)
            sp.setString(settings_pack.string_types.proxy_username.swigValue(), Prefs.proxyUser.trim())
            sp.setString(settings_pack.string_types.proxy_password.swigValue(), Prefs.proxyPass)
            sp.setBoolean(settings_pack.bool_types.proxy_hostnames.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.proxy_peer_connections.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.proxy_tracker_connections.swigValue(), true)
        } else {
            sp.setInteger(settings_pack.int_types.proxy_type.swigValue(), settings_pack.proxy_type_t.none.swigValue())
        }
        // 1.7.1: the DHT is only switched on here when the VPN rules allow traffic; gate() starts and stops it after that.
        sp.setEnableDht(!VpnGuard.blocking())
        // 1.7: local discovery tells everyone on the same Wi-Fi which torrents are running, and UPnP / NAT-PMP ask the
        // router to open a port on your real address. All three are off unless "Faster connections on home Wi-Fi" is
        // on, and even then only on Wi-Fi with no VPN, no proxy and the engine not locked to a VPN.
        val boost = Prefs.portBoost && Net.connected && !Net.metered && !Net.vpnRaw && !Prefs.vpnBind && !Prefs.proxyOn
        sp.setEnableLsd(boost)
        sp.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), boost)
        sp.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), boost)
        val alt = altActive()
        altApplied = alt
        sp.downloadRateLimit((if (alt) Prefs.altDlKb else Prefs.dlLimitKb) * 1024)
        sp.uploadRateLimit((if (alt) Prefs.altUlKb else Prefs.ulLimitKb) * 1024)
        val lim = Prefs.activeLimit
        sp.activeDownloads(if (lim <= 0) -1 else lim)
        sp.activeSeeds(-1)
        sp.activeLimit(-1)
        sp.connectionsLimit(Prefs.maxConnections)
        sp.alertQueueSize(10000)
        // The DHT's own speed cap is 8 KB/s by default, which starves the crawler's look-ups. This is a ceiling, not a target.
        val dht = uk.jj.swarm.Dht.now
        sp.setInteger(settings_pack.int_types.dht_upload_rate_limit.swigValue(), dht.dhtKb * 1000)
        sp.setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), uk.jj.swarm.Dht.BOOTSTRAP)
        // A larger routing table (bigger buckets near this node) on the higher DHT steps: more nodes held, more of the DHT seen.
        sp.setBoolean(settings_pack.bool_types.dht_extended_routing_table.swigValue(), Prefs.dhtLevel >= 3)
        // Ask more nodes at once on each lookup on the higher steps. libtorrent's default is 5.
        sp.setInteger(settings_pack.int_types.dht_search_branching.swigValue(), if (Prefs.dhtLevel >= 3) 10 else 5)
        val mask = Alert.STATUS_NOTIFICATION.or_(Alert.ERROR_NOTIFICATION).or_(Alert.STORAGE_NOTIFICATION)
            .or_(Alert.DHT_NOTIFICATION).or_(Alert.DHT_OPERATION_NOTIFICATION)
        sp.setInteger(settings_pack.int_types.alert_mask.swigValue(), mask.to_int())
        val pol = when (Prefs.encryption) {
            0 -> settings_pack.enc_policy.pe_disabled
            2 -> settings_pack.enc_policy.pe_forced
            else -> settings_pack.enc_policy.pe_enabled
        }.swigValue()
        sp.setInteger(settings_pack.int_types.out_enc_policy.swigValue(), pol)
        sp.setInteger(settings_pack.int_types.in_enc_policy.swigValue(), pol)
        sp.setInteger(settings_pack.int_types.allowed_enc_level.swigValue(), settings_pack.enc_level.pe_both.swigValue())
        return sp
    }

    fun baseDir(): File {
        // Private by default: inside Swarm's own storage, out of sight of the gallery and other apps.
        if (Prefs.privateDownloads) return uk.jj.swarm.Store.privateRoot(app)
        val f = File(Prefs.baseDir)
        if (canWrite(f)) return f
        val fb = File(app.getExternalFilesDir(null) ?: app.filesDir, "Downloads")
        fb.mkdirs()
        return fb
    }

    fun usingFallbackDir(): Boolean = !canWrite(File(Prefs.baseDir))

    private fun canWrite(dir: File): Boolean = try {
        dir.mkdirs()
        val t = File(dir, ".swarm-write-test"); t.writeText("x"); t.delete(); true
    } catch (e: Exception) { false }

    // ------------------------------------------------------------------ adding

    private fun handle(): SessionHandle = SessionHandle(sm.swig())

    fun find(hash: String): TorrentHandle? = try {
        val h = if (stopping && !sm.isRunning) null else sm.find(Sha1Hash.parseHex(hash)); if (h != null && h.isValid) h else null
    } catch (e: Throwable) { null }

    fun has(hash: String) = reg.containsKey(hash)

    /** Remembers which files to fetch, for a torrent being added with only some of its files ticked. */
    private fun choose(hash: String, only: Set<String>?) {
        if (only.isNullOrEmpty()) return
        pendingFiles[hash] = only
        try { uk.jj.swarm.secure.SecureFiles.writeText(app, File(resumeDir, "$hash.only"), only.joinToString("\n")) } catch (t: Throwable) { }
    }

    /** Applies a choice of files made before the download started: everything else is set to Don't download. */
    private fun applyChoice(hash: String, h: TorrentHandle) {
        val only = pendingFiles[hash] ?: return
        val ti = h.torrentFile() ?: return
        try {
            val fs = ti.files()
            val prios = Array(fs.numFiles()) { i -> if (fs.filePath(i) in only) Priority.DEFAULT else Priority.IGNORE }
            if (prios.any { it == Priority.DEFAULT }) h.prioritizeFiles(prios)
        } catch (t: Throwable) { Log.w(TAG, "choose files", t) }
        pendingFiles.remove(hash)
        File(resumeDir, "$hash.only").delete()
    }

    /** Adds a magnet link. Returns the info-hash, or null if the link is not valid. [only] limits it to those files. */
    fun addMagnet(uri: String, source: String = "", only: Set<String>? = null): String? {
        return try {
            val p = AddTorrentParams.parseMagnetUri(uri.trim())
            val hash = p.infoHashes.best.toHex()
            addNote = null
            if (duplicateNote(hash)) return hash
            restoring.remove(hash); goneWhileLoading.remove(hash)
            sm.find(p.infoHashes.best)?.let { tmp -> if (tmp.isValid) { sm.remove(tmp, SessionHandle.DELETE_FILES); Thread.sleep(400) } }
            p.savePath = baseDir().absolutePath
            if (Prefs.addTrackers) p.trackers = (p.trackers + Prefs.trackerList()).distinct()
            if (Prefs.sequentialDefault) p.flags = p.flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            val row = TRow(hash, p.name?.takeIf { it.isNotBlank() } ?: Magnet.name(uri) ?: "Fetching details…", System.currentTimeMillis(), false, false, false, false, false, source)
            reg[hash] = row; db.saveTorrent(row)
            choose(hash, only)
            uk.jj.swarm.secure.SecureFiles.writeText(app, File(resumeDir, "$hash.magnet"), uri.trim())
            handle().asyncAddTorrent(p)
            hadWork = true
            TorrentService.sync(app, true)
            hash
        } catch (t: Throwable) { Log.w(TAG, "addMagnet", t); null }
    }

    fun addTorrentBytes(bytes: ByteArray, source: String = "", seedFrom: File? = null, only: Set<String>? = null): String? {
        return try {
            val ti = TorrentInfo.bdecode(bytes)
            val hash = ti.infoHash().toHex()
            addNote = null
            if (duplicateNote(hash)) return hash
            restoring.remove(hash); goneWhileLoading.remove(hash)
            val p = AddTorrentParams()
            p.torrentInfo = ti
            var sorted = false
            if (seedFrom != null) { p.savePath = seedFrom.absolutePath; sorted = true }
            else if (Prefs.autoSort) { p.savePath = File(baseDir(), folderFor(ti)).apply { mkdirs() }.absolutePath; sorted = true }
            else { p.savePath = baseDir().absolutePath; sorted = true }
            if (Prefs.addTrackers && !ti.isPrivate) p.trackers = (p.trackers + Prefs.trackerList()).distinct()
            if (Prefs.sequentialDefault) p.flags = p.flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            val row = TRow(hash, ti.name() ?: hash, System.currentTimeMillis(), false, false, seedFrom != null, sorted, false, source)
            reg[hash] = row; db.saveTorrent(row)
            choose(hash, only)
            if (pendingFiles.containsKey(hash)) {
                val fs = ti.files()
                val only = pendingFiles[hash]!!
                p.filePriorities(Array(fs.numFiles()) { i -> if (fs.filePath(i) in only) Priority.DEFAULT else Priority.IGNORE })
            }
            uk.jj.swarm.secure.SecureFiles.write(app, File(resumeDir, "$hash.torrent"), bytes)
            handle().asyncAddTorrent(p)
            hadWork = true
            TorrentService.sync(app, true)
            hash
        } catch (t: Throwable) { Log.w(TAG, "addTorrent", t); null }
    }

    private fun folderFor(ti: TorrentInfo): String {
        val fs = ti.files()
        var best = 0; var bestSize = -1L
        for (i in 0 until fs.numFiles()) { val s = fs.fileSize(i); if (s > bestSize) { bestSize = s; best = i } }
        val list = (0 until minOf(fs.numFiles(), 400)).filter { !fs.padFileAt(it) }.map { fs.filePath(it) to fs.fileSize(it) }
        return Kind.folder(ti.name() ?: "", if (fs.numFiles() > 0) fs.fileName(best) else "", list)
    }

    /** Turns a saved resume file back into something the session can load. */
    internal fun paramsFromResume(bytes: ByteArray): AddTorrentParams {
        val ec = error_code()
        val sp = libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(bytes), ec)
        if (ec.value() != 0) throw IllegalStateException(ec.message())
        return AddTorrentParams(sp)
    }

    private fun restore() {
        for (r in db.torrents()) reg[r.hash] = r
        for ((hash, idx, now) in db.movedFiles()) renamed.getOrPut(hash) { ConcurrentHashMap() }[idx] = now
        finishPendingWipe()
        for (r in reg.values) File(resumeDir, "${r.hash}.only").takeIf { it.isFile }?.let { f -> pendingFiles[r.hash] = uk.jj.swarm.secure.SecureFiles.readText(app, f).lines().filter { it.isNotBlank() }.toSet() }
        for (r in reg.values) {
            try {
                val rf = File(resumeDir, "${r.hash}.resume")
                val tf = File(resumeDir, "${r.hash}.torrent")
                val mf = File(resumeDir, "${r.hash}.magnet")
                if (rf.exists() || tf.exists() || mf.exists()) restoring.add(r.hash)
                when {
                    rf.exists() -> handle().asyncAddTorrent(paramsFromResume(uk.jj.swarm.secure.SecureFiles.read(app, rf)))
                    tf.exists() -> {
                        val p = AddTorrentParams(); p.torrentInfo = TorrentInfo.bdecode(uk.jj.swarm.secure.SecureFiles.read(app, tf)); p.savePath = baseDir().absolutePath
                        handle().asyncAddTorrent(p)
                    }
                    mf.exists() -> {
                        val p = AddTorrentParams.parseMagnetUri(uk.jj.swarm.secure.SecureFiles.readText(app, mf)); p.savePath = baseDir().absolutePath
                        handle().asyncAddTorrent(p)
                    }
                }
            } catch (t: Throwable) { restoring.remove(r.hash); Log.w(TAG, "restore ${r.hash}", t) }
        }
        if (reg.values.any { !it.userPaused && !(it.completed && it.seedDone) }) { hadWork = true; TorrentService.sync(app, true) }
    }

    // ------------------------------------------------------------------ alerts

    private val listener = object : AlertListener {
        override fun types(): IntArray? = null
        override fun alert(a: Alert<*>) { try { onAlert(a) } catch (t: Throwable) { Log.w(TAG, "alert", t) } }
    }

    private fun ours(h: TorrentHandle?): String? {
        if (h == null || !h.isValid) return null
        val hash = h.infoHash().toHex()
        return if (reg.containsKey(hash)) hash else null
    }

    private fun onAlert(a: Alert<*>) {
        when (a.type()) {
            AlertType.ADD_TORRENT -> {
                val al = a as AddTorrentAlert
                if (al.error().isError) { try { restoring.remove(al.params().infoHashes.best.toHex()) } catch (t: Throwable) { }; return }
                val h = al.handle()
                // A torrent deleted while Swarm was still putting it back: take it straight out again, files and all.
                val hex = try { h.infoHash().toHex() } catch (t: Throwable) { null }
                if (hex != null && restoring.remove(hex) && !reg.containsKey(hex)) {
                    val del = goneWhileLoading.remove(hex) == true
                    try { if (del) sm.remove(h, SessionHandle.DELETE_FILES.or_(SessionHandle.DELETE_PARTFILE)) else sm.remove(h) } catch (t: Throwable) { }
                    return
                }
                val hash = ours(h)
                if (hash != null) { if (h.torrentFile() != null) applyChoice(hash, h); h.saveResumeData(TorrentHandle.SAVE_INFO_DICT) }
            }
            AlertType.METADATA_RECEIVED -> {
                val h = (a as TorrentAlert<*>).handle(); val hash = ours(h) ?: return
                val row = reg[hash] ?: return
                h.torrentFile()?.name()?.let { n -> if (n.isNotBlank()) { row.name = n; db.saveTorrent(row) } }
                applyChoice(hash, h)
                h.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
            }
            AlertType.SAVE_RESUME_DATA -> {
                val al = a as SaveResumeDataAlert
                val hash = ours(al.handle()) ?: return
                uk.jj.swarm.secure.SecureFiles.write(app, File(resumeDir, "$hash.resume"), AddTorrentParams.writeResumeDataBuf(al.params()))
            }
            AlertType.TORRENT_FINISHED, AlertType.TORRENT_PAUSED, AlertType.TORRENT_RESUMED, AlertType.STORAGE_MOVED, AlertType.TORRENT_CHECKED -> {
                val h = (a as TorrentAlert<*>).handle(); if (ours(h) != null) h.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
                if (a.type() == AlertType.STORAGE_MOVED && ours(h) != null) scan(h)
            }
            AlertType.DHT_ANNOUNCE, AlertType.DHT_GET_PEERS, AlertType.DHT_SAMPLE_INFOHASHES -> Crawler.onAlert(a)
            else -> {}
        }
    }

    // ------------------------------------------------------------------ main loop

    private suspend fun loop() {
        var n = 0
        while (!stopping) {
            inTick = true
            try { if (!stopping) tick(n) } catch (t: Throwable) { Log.w(TAG, "tick", t) } finally { inTick = false }
            delay(1000); n++
        }
    }

    // ---------------------------------------------------------------- Swarm Pro extras

    @Volatile private var altApplied = false
    val altState = MutableStateFlow(false)

    /** True when the second speed limits are in use: switched on by hand, or inside their hours. */
    fun altActive(): Boolean = AltSpeed.active()

    /** Free space where downloads go, in bytes. */
    fun freeBytes(): Long = try { android.os.StatFs(baseDir().absolutePath).availableBytes.takeIf { it > 0 } ?: Long.MAX_VALUE } catch (t: Throwable) { Long.MAX_VALUE }   // 0 means the phone did not say

    /** Torrents downloaded before (info-hash, name, date), so adding one again can say so. */
    object History {
        @Volatile private var db: Db? = null
        fun init(d: Db) { db = d }
        fun add(hash: String, name: String) { db?.markDownloaded(hash, name) }
        fun get(hash: String): Pair<String, Long>? = db?.downloadedBefore(hash)
    }

    /** Says so when a torrent being added is already in the list, or was downloaded before. */
    private fun duplicateNote(hash: String): Boolean {
        if (reg.containsKey(hash)) { addNote = "That torrent is already in your list"; return true }
        History.get(hash)?.let { (name, t) -> addNote = "You downloaded \"$name\" before, on ${java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.UK).format(java.util.Date(t))}. Added again." }
        return false
    }
    @Volatile private var addNote: String? = null
    /** The message to show after adding a torrent: "Added to Torrents", or a note that it is a duplicate. */
    fun addedNote(): String = addNote?.also { addNote = null } ?: "Added to Torrents"

    /** Adds any .torrent file saved in the watch folder, then renames it so it is only added once. */
    private fun scanWatchFolder() {
        if (!Prefs.watchOn) return
        val dir = File(Prefs.watchDir)
        val files = try { dir.listFiles { f -> f.isFile && f.name.endsWith(".torrent", true) } } catch (t: Throwable) { null } ?: return
        for (f in files.take(20)) {
            try {
                val bytes = f.readBytes()
                val h = addTorrentBytes(bytes, "Watch folder")
                // 1.7: an added .torrent is deleted (Swarm Pro keeps its own encrypted copy), so the public folder doesn't
                // build up a list of everything you've added. One that couldn't be added is kept as .invalid to look at.
                if (h != null) { if (!f.delete()) f.renameTo(File(dir, f.name + ".added")) else uk.jj.swarm.Store.unindex(app, listOf(f.absolutePath)) }
                else f.renameTo(File(dir, f.name + ".invalid"))
                if (h != null) uk.jj.swarm.Ui.say("Added from your watch folder: ${f.nameWithoutExtension}")
            } catch (t: Throwable) { Log.w(TAG, "watch folder", t) }
        }
    }

    private fun inWindow(): Boolean {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val s = Prefs.schedStart; val e = Prefs.schedEnd
        return if (s == e) true else if (s < e) h in s until e else (h >= s || h < e)
    }

    private fun gate() {
        var reason: String? = null
        val netBlock: Boolean
        VpnGuard.update(app)
        if (Prefs.vpnMode == 2 && !Net.vpn) { reason = "Strict mode: nothing connects until a VPN is on"; netBlock = true }
        else if (Prefs.vpnBind && Net.vpnIface == null) { reason = "Locked to the VPN: waiting for a VPN to connect"; netBlock = true }
        else if (VpnCheck.holdingForCheck()) { reason = VPN_CHECK; netBlock = true }
        else if (VpnGuard.holding.value) { reason = if (Net.vpnRaw && VpnCheck.leaky) VPN_LEAKY else if (VpnGuard.waiting) VPN_WAIT else VPN_HOLD; netBlock = true }
        else if (Net.connected && Prefs.wifiOnly && Net.metered) { reason = "Waiting for Wi-Fi"; netBlock = true }
        else if (Net.connected && Net.metered && DataCap.reached()) { reason = "Mobile data limit reached for this month"; netBlock = true }
        else {
            netBlock = false
            if (Prefs.batterySaver > 0 && !Power.charging && Power.level < Prefs.batterySaver) reason = "Battery saver: below ${Prefs.batterySaver}%"
            else if (Prefs.chargingOnly && !Power.charging) reason = "Waiting for charger"
            else if (Prefs.minFreeMb > 0 && reg.values.any { !it.completed && !it.userPaused } && freeBytes() < Prefs.minFreeMb * 1024L * 1024L)
                reason = "Storage almost full: paused with less than ${Fmt.size(Prefs.minFreeMb * 1024L * 1024L)} free"
            else if (Prefs.schedOn && !inWindow()) reason = "Outside scheduled hours (${Prefs.schedStart}:00–${Prefs.schedEnd}:00)"
        }
        vpnWarn.value = Prefs.vpnMode == 1 && Net.connected && !Net.vpn
        if (reason != blocked.value) {
            blocked.value = reason
            if (reason != null) sm.pause() else sm.resume()
        }
        try {
            if (netBlock && sm.isDhtRunning) sm.stopDht()
            if (!netBlock && !sm.isDhtRunning) sm.startDht()
        } catch (t: Throwable) { }
    }

    const val VPN_HOLD = "Paused: your VPN disconnected. Everything carries on when it's back."
    /** 1.7: waiting at start for the VPN you normally use. */
    const val VPN_WAIT = "Waiting for your VPN. You normally use one, so nothing connects until it's on."
    /** 1.7.1: a VPN app that doesn't hide your address is connected. */
    const val VPN_LEAKY = "Paused: your VPN app isn't hiding your IP address. Connect a real VPN, or carry on without one."
    /** 1.7.1: a few seconds while a VPN that just connected is checked. */
    const val VPN_CHECK = "Checking that your VPN hides your address…"

    /** Swarm Pro: called the moment the VPN goes. Pauses everything straight away; the next check takes it from there. */
    fun onVpnLost() {
        if (!isStarted) return
        try {
            VpnGuard.update(app)
            if (VpnGuard.holding.value && sm.isRunning) { blocked.value = if (Net.vpnRaw && VpnCheck.leaky) VPN_LEAKY else if (VpnGuard.waiting) VPN_WAIT else VPN_HOLD; sm.pause(); if (sm.isDhtRunning) sm.stopDht() }
        } catch (t: Throwable) { Log.w(TAG, "vpn lost", t) }
    }

    /** True when the network rules allow any torrent traffic at all (used by the DHT crawler). */
    fun networkAllowed(): Boolean = Net.connected && !(Prefs.wifiOnly && Net.metered) && !(Prefs.vpnMode == 2 && !Net.vpn) && !(Prefs.vpnBind && Net.vpnIface == null) && !VpnGuard.holding.value && !VpnCheck.holdingForCheck() && !(Net.metered && DataCap.reached())

    private fun tick(n: Int) {
        if (!sm.isRunning) return
        val t0 = System.currentTimeMillis(); var t1 = t0; var t2 = t0; var t3 = t0
        if (n % 10 == 0) { Net.refresh(); Power.refresh(app) }
        val pt = Prefs.tick.value
        if (pt != lastPrefsTick || (n % 20 == 0 && altActive() != altApplied)) { lastPrefsTick = pt; try { sm.applySettings(settingsPack()) } catch (t: Throwable) { Log.w(TAG, "apply", t) } }
        altState.value = altApplied
        if (n % 30 == 5) scanWatchFolder()
        gate()
        t1 = System.currentTimeMillis()

        val out = ArrayList<TItem>(reg.size)
        var downloading = 0; var seeding = 0
        val seedBlocked = Prefs.seedWifiOnly && Net.metered
        for (row in reg.values) {
            val h = find(row.hash)
            if (h == null) {
                out += TItem(row.hash, row.name, TState.CHECKING, 0f, 0, 0, 0, 0, 0, 0, -1, 0, 0f, row.added, "", null, false, false, row.completed, 0, 0)
                continue
            }
            val st = h.status()
            val flags = st.flags()
            val paused = flags.and_(TorrentFlags.PAUSED).non_zero()
            val auto = flags.and_(TorrentFlags.AUTO_MANAGED).non_zero()
            val seq = flags.and_(TorrentFlags.SEQUENTIAL_DOWNLOAD).non_zero()
            val hasMeta = st.hasMetadata()
            val total = st.totalWanted(); val done = st.totalWantedDone()
            val ls = st.state()
            val finished = hasMeta && total > 0 && (ls == TorrentStatus.State.FINISHED || ls == TorrentStatus.State.SEEDING) && done >= total

            if (hasMeta && !row.sorted) sortNow(row, h)
            if (hasMeta && (row.name.isBlank() || row.name == "Fetching details…")) { st.name()?.takeIf { it.isNotBlank() }?.let { row.name = it; db.saveTorrent(row) } }

            if (finished && !row.completed) {
                row.completed = true
                if (Prefs.seedMode == 0 && !row.forceSeed) row.seedDone = true
                db.saveTorrent(row)
                completedThisSession++
                History.add(row.hash, row.name)
                scan(h)
                Notify.completed(app, row.name, row.hash)
            }
            if (!finished && row.completed && hasMeta && ls == TorrentStatus.State.DOWNLOADING) { row.completed = false; row.seedDone = false; db.saveTorrent(row) }
            val uploaded = st.allTimeUpload()
            val ratio = if (done > 0) uploaded.toFloat() / done else 0f
            if (row.completed && !row.seedDone && !row.forceSeed && Prefs.seedMode == 1 && ratio >= Prefs.seedRatio) { row.seedDone = true; db.saveTorrent(row) }
            if (row.completed && !row.seedDone && !row.forceSeed && Prefs.seedMode == 0) { row.seedDone = true; db.saveTorrent(row) }
            // Settings > Seeding > Stop seeding after: a time limit on top of the ratio (or instead of Keep seeding).
            if (row.completed && !row.seedDone && !row.forceSeed && Prefs.seedHours > 0 && Prefs.seedMode != 0) {
                val secs = try { st.seedingDuration() } catch (t: Throwable) { 0L }
                if (secs >= Prefs.seedHours * 3600L) { row.seedDone = true; db.saveTorrent(row) }
            }

            val wantRun = !row.userPaused && !(row.completed && (row.seedDone || seedBlocked))
            try {
                // A torrent being watched runs whatever the queue says, so the player is never left waiting for a turn.
                if (playing.containsKey(row.hash) && !row.completed) { if (auto) h.unsetFlags(TorrentFlags.AUTO_MANAGED); if (paused) h.resume() }
                else if (wantRun && paused && !auto) h.setFlags(TorrentFlags.AUTO_MANAGED)
                if (!wantRun && (!paused || auto) && !playing.containsKey(row.hash)) { h.unsetFlags(TorrentFlags.AUTO_MANAGED); h.pause() }
            } catch (t: Throwable) { }

            val err = st.errorCode()
            val state = when {
                err != null && err.isError -> TState.ERROR
                row.userPaused -> TState.PAUSED
                row.completed && (row.seedDone || seedBlocked) -> TState.COMPLETE
                !hasMeta -> TState.META
                paused && auto -> if (row.completed) TState.COMPLETE else TState.QUEUED
                paused -> if (row.completed) TState.COMPLETE else TState.PAUSED
                ls == TorrentStatus.State.CHECKING_FILES || ls == TorrentStatus.State.CHECKING_RESUME_DATA -> TState.CHECKING
                ls == TorrentStatus.State.DOWNLOADING_METADATA -> TState.META
                ls == TorrentStatus.State.SEEDING || ls == TorrentStatus.State.FINISHED -> TState.SEEDING
                else -> TState.DOWNLOADING
            }
            val dl = st.downloadPayloadRate(); val ul = st.uploadPayloadRate()
            val eta = if (!finished && dl > 0 && total > done) (total - done) / dl else -1
            if (state == TState.DOWNLOADING || state == TState.META || state == TState.CHECKING) downloading++
            if (state == TState.SEEDING) seeding++
            val hist = perTorrentHistory.getOrPut(row.hash) { ArrayDeque() }
            hist.addLast(dl); while (hist.size > 60) hist.removeFirst()
            out += TItem(row.hash, row.name.ifBlank { st.name() ?: row.hash }, state, if (total > 0) done.toFloat() / total else 0f, done, total,
                dl, ul, st.numSeeds(), st.numPeers(), eta, uploaded, ratio, row.added, h.savePath() ?: "", if (err != null && err.isError) err.message else null,
                hasMeta, seq, row.completed, st.numComplete(), st.numIncomplete())
        }
        out.sortByDescending { it.added }
        t2 = System.currentTimeMillis()
        torrents.value = out
        val g = Global(sm.downloadRate(), sm.uploadRate(), sm.dhtNodes(), downloading, seeding)
        // Count what moves on mobile data for the monthly limit (rates are per second and this runs about once a second).
        if (Net.connected && Net.metered) DataCap.add(g.dl.toLong() + g.ul.toLong())
        if (n % 20 == 19) DataCap.save()
        global.value = g
        uk.jj.swarm.Stats.add(g.dl, g.ul)   // Swarm Pro: totals for the Stats screen (the speeds are bytes in the last second)
        speedHistory.value = (speedHistory.value + (g.dl to g.ul)).takeLast(120)

        if (n % 30 == 29) for (row in reg.values) { val h = find(row.hash) ?: continue; try { if (h.needSaveResumeData()) h.saveResumeData(TorrentHandle.SAVE_INFO_DICT) } catch (t: Throwable) { } }
        if (n % 300 == 299) saveState()

        // Swarm Pro: take finished, done-seeding torrents off the list (files kept), if switched on.
        // Swarm Pro 1.4: finished private downloads are sealed into the vault (AutoSeal); those are left on the list until sealed.
        if (n % 10 == 3) try { uk.jj.swarm.AutoSeal.tick(app, reg.values.toList()) } catch (t: Throwable) { }
        if (Prefs.autoRemove) for (r in reg.values.filter { it.completed && it.seedDone && !playing.containsKey(it.hash) && !uk.jj.swarm.AutoSeal.wants(app, it) }) { try { remove(r.hash, false) } catch (t: Throwable) { } }
        val need = reg.values.any { !it.userPaused && !(it.completed && it.seedDone) }
        if (need) hadWork = true
        TorrentService.sync(app, need || Crawler.running.value)
        Notify.progress(app, g, blocked.value, need)
        if (n % 5 == 0) SwarmWidget.refresh(app)

        t3 = System.currentTimeMillis()
        if (t3 - t0 > 700) Log.w(TAG, "slow tick: gate ${t1 - t0} ms, torrents ${t2 - t1} ms, rest ${t3 - t2} ms")
        if (Prefs.autoShutdown && hadWork && completedThisSession > 0 && out.none { !it.completed && it.state != TState.PAUSED && it.state != TState.ERROR }) {
            shutdown()
        }
    }

    private fun sortNow(row: TRow, h: TorrentHandle) {
        try {
            row.sorted = true
            if (Prefs.autoSort) {
                val ti = h.torrentFile()
                if (ti != null) {
                    val target = File(baseDir(), folderFor(ti)).apply { mkdirs() }
                    if (File(h.savePath()).absolutePath != target.absolutePath) h.moveStorage(target.absolutePath)
                }
            }
            db.saveTorrent(row)
        } catch (t: Throwable) { Log.w(TAG, "sort", t) }
    }

    /** Lists finished files in the phone's media list, unless they are private (the gallery never sees those). */
    private fun scan(h: TorrentHandle) {
        try {
            val ti = h.torrentFile() ?: return
            val fs = ti.files()
            val paths = (0 until fs.numFiles()).map { abs(h, fs, it) }.filter { !uk.jj.swarm.Store.isPrivate(app, it) }.map { it.absolutePath }.toTypedArray()
            if (paths.isNotEmpty()) MediaScannerConnection.scanFile(app, paths, null, null)
        } catch (t: Throwable) { }
    }

    /**
     * Files moved out of their torrent's folder (added to the gallery, or made private while the rest stays public):
     * info-hash to file index to where it is now. libtorrent knows too, but the file list it hands back keeps the
     * original names, so Swarm keeps its own note (saved in the database, so it survives a restart).
     */
    private val renamed = ConcurrentHashMap<String, ConcurrentHashMap<Int, String>>()

    /** Where a torrent's file is on the phone. */
    private fun abs(h: TorrentHandle, fs: FileStorage, i: Int): File {
        val hash = try { h.infoHash().toHex() } catch (t: Throwable) { null }
        hash?.let { renamed[it]?.get(i) }?.let { return File(it) }
        val p = fs.filePath(i)
        return if (p.startsWith("/")) File(p) else File(h.savePath(), p)
    }

    /** Every file of a torrent, wherever each one is now (including files added to the gallery). */
    fun allFiles(hash: String): List<File> {
        val h = find(hash) ?: return emptyList()
        val ti = try { h.torrentFile() } catch (t: Throwable) { null } ?: return emptyList()
        val fs = ti.files()
        return (0 until fs.numFiles()).filter { !fs.padFileAt(it) }.map { abs(h, fs, it) }
    }

    /** The torrent and file index a path belongs to, if any torrent in the list has it. */
    fun locate(path: String): Pair<String, Int>? {
        val want = try { File(path).canonicalPath } catch (e: Exception) { path }
        for (row in reg.values) {
            val h = find(row.hash) ?: continue
            val ti = try { h.torrentFile() } catch (t: Throwable) { null } ?: continue
            val fs = ti.files()
            for (i in 0 until fs.numFiles()) {
                val f = abs(h, fs, i)
                if ((try { f.canonicalPath } catch (e: Exception) { f.absolutePath }) == want) return row.hash to i
            }
        }
        return null
    }

    /**
     * Waits for a file to finish moving (libtorrent moves files in the background), and for the torrent to have
     * noted its new place.
     */
    private fun waitMoved(from: File, to: File, secs: Int): Boolean {
        var waited = 0
        while (waited < secs * 10) { if (to.exists() && !from.exists()) return true; Thread.sleep(100); waited++ }
        return to.exists() && !from.exists()
    }

    /**
     * Adds one file of a torrent to the phone's gallery (Movies/Swarm, Music/Swarm or Pictures/Swarm).
     * The torrent keeps track of it there, so it carries on seeding. Returns the new place, or null.
     */
    fun toGallery(hash: String, index: Int): File? {
        val h = find(hash) ?: return null
        val ti = h.torrentFile() ?: return null
        val fs = ti.files()
        val from = abs(h, fs, index)
        if (!from.exists()) return null
        val dir = uk.jj.swarm.Store.galleryDir(from.name).apply { mkdirs() }
        val to = uk.jj.swarm.Store.freeName(dir, from.name)
        h.renameFile(index, to.absolutePath)
        if (!waitMoved(from, to, 600)) return null
        renamed.getOrPut(hash) { ConcurrentHashMap() }[index] = to.absolutePath
        db.setMoved(hash, index, fs.filePath(index), to.absolutePath)
        db.movePath(from.absolutePath, to.absolutePath)
        MediaScannerConnection.scanFile(app, arrayOf(to.absolutePath), null, null)
        uk.jj.swarm.Store.pruneEmpty(app, from.parentFile)
        return to
    }

    /** Takes a file out of the gallery into Swarm's private storage (back where it was, when it came from there). */
    fun toPrivate(hash: String, index: Int): File? {
        val h = find(hash) ?: return null
        val ti = h.torrentFile() ?: return null
        val fs = ti.files()
        val from = abs(h, fs, index)
        if (!from.exists()) return null
        val back = fs.filePath(index).takeIf { !it.startsWith("/") } ?: from.name
        val savePrivate = uk.jj.swarm.Store.isPrivate(app, File(h.savePath()))
        // A torrent saved in a public folder keeps its other files there; this one alone moves into private storage.
        val dest = if (savePrivate) File(h.savePath(), back) else uk.jj.swarm.Store.freeName(File(baseDirPrivate(), back).parentFile!!.apply { mkdirs() }, File(back).name)
        h.renameFile(index, if (savePrivate) back else dest.absolutePath)
        if (!waitMoved(from, dest, 600)) return null
        if (savePrivate) { renamed[hash]?.remove(index); db.forgetOrigin(hash, index) }
        else { renamed.getOrPut(hash) { ConcurrentHashMap() }[index] = dest.absolutePath; db.setMoved(hash, index, back, dest.absolutePath) }
        db.movePath(from.absolutePath, dest.absolutePath)
        uk.jj.swarm.Store.unindex(app, listOf(from.absolutePath))
        uk.jj.swarm.Store.pruneEmpty(app, from.parentFile)
        return dest
    }

    /**
     * Deletes one file of a torrent and leaves no trace of it. The torrent stops fetching it and stops sharing (it can't
     * share a file that is gone). If nothing else of the torrent is wanted, the whole torrent goes, as with Delete.
     */
    fun deleteFile(hash: String, index: Int, why: String = "deleted"): List<File> {
        val h = find(hash) ?: return emptyList()
        val ti = h.torrentFile() ?: return emptyList()
        val fs = ti.files()
        val f = abs(h, fs, index)
        val others = (0 until fs.numFiles()).any { it != index && !fs.padFileAt(it) && h.filePriority(it) != Priority.IGNORE }
        if (!others) return remove(hash, true).left
        h.filePriority(index, Priority.IGNORE)
        reg[hash]?.let { if (it.completed) { it.seedDone = true; it.forceSeed = false; db.saveTorrent(it) } }
        db.forgetOrigin(hash, index); renamed[hash]?.remove(index)
        db.markGone(hash, index, why)   // 1.5: the Files tab says "In vault" or "Deleted", and Download all leaves it out
        return uk.jj.swarm.Store.wipe(app, listOf(f))
    }

    private fun baseDirPrivate(): File = uk.jj.swarm.Store.privateRoot(app)

    /**
     * Moves every torrent kept in a public folder (such as Download/Swarm) into Swarm's private storage and takes its
     * files out of the gallery. Files you added to the gallery yourself stay there. Returns how many torrents moved.
     */
    fun makeAllPrivate(): Int {
        var n = 0
        val oldBase = File(Prefs.baseDir).absolutePath
        for (row in reg.values) {
            val h = find(row.hash) ?: continue
            val save = h.savePath() ?: continue
            if (uk.jj.swarm.Store.isPrivate(app, File(save))) continue
            val rel = if (save.startsWith(oldBase)) save.removePrefix(oldBase).trimStart('/') else File(save).name
            val target = File(baseDirPrivate(), rel).apply { mkdirs() }
            val before = allFiles(row.hash).filter { it.absolutePath.startsWith(save) }.map { it.absolutePath }
            h.moveStorage(target.absolutePath)
            // The gallery forgets them once they have moved.
            Thread { var w = 0; while (w < 600 && before.any { File(it).exists() }) { Thread.sleep(500); w++ }; uk.jj.swarm.Store.unindex(app, before); before.forEach { db.movePath(it, it.replaceFirst(save, target.absolutePath)) }; uk.jj.swarm.Store.pruneEmpty(app, File(save)) }.start()
            n++
        }
        return n
    }

    /** True when a torrent is saved in Swarm Pro's private storage. */
    fun isPrivate(hash: String): Boolean = try { find(hash)?.savePath()?.let { uk.jj.swarm.Store.isPrivate(app, File(it)) } ?: false } catch (t: Throwable) { false }

    /**
     * Erases every private file of every torrent (after too many wrong PINs, with Erase turned on). Files in the gallery
     * or a public folder are left alone: a torrent whose files are all private goes completely; one with some files in
     * the gallery keeps those, and just stops fetching and sharing the private ones.
     */
    fun erasePrivate() {
        for (row in reg.values.toList()) {
            try {
                val h = find(row.hash) ?: continue
                val ti = h.torrentFile()
                if (ti == null) { if (isPrivate(row.hash)) remove(row.hash, true); continue }
                val fs = ti.files()
                val real = (0 until fs.numFiles()).filter { !fs.padFileAt(it) }
                val priv = real.filter { uk.jj.swarm.Store.isPrivate(app, abs(h, fs, it)) }
                when {
                    priv.isEmpty() -> {}
                    priv.size == real.size -> remove(row.hash, true)
                    else -> for (i in priv) { if (find(row.hash) == null) break; deleteFile(row.hash, i) }
                }
            } catch (t: Throwable) { Log.w(TAG, "erase", t) }
        }
    }

    /** How many torrents and loose files are still in the private folder 1.1.3 and earlier used (visible to a computer over USB). */
    fun oldPrivateCount(): Int {
        val old = uk.jj.swarm.Store.oldPrivateRoot(app)?.takeIf { it.isDirectory } ?: return 0
        return old.walkTopDown().count { it.isFile && it.name != ".nomedia" && !it.name.endsWith(".parts") }
    }

    /**
     * Swarm Pro 1.2: moves private downloads out of the folder 1.1.3 and earlier used (Android/data/…, which a computer
     * plugged in by USB can see) into Swarm Pro's internal storage, which nothing else can see. Torrents keep downloading
     * and sharing while they move. Returns how many torrents and loose files are moving.
     */
    fun movePrivateInside(): Int {
        val old = uk.jj.swarm.Store.oldPrivateRoot(app)?.takeIf { it.isDirectory } ?: return 0
        val oldPath = old.absolutePath
        val new = uk.jj.swarm.Store.privateRoot(app)
        var n = 0
        for (row in reg.values) {
            val h = find(row.hash) ?: continue
            val save = h.savePath() ?: continue
            // Single files of this torrent moved into the old private folder on their own (made private from a public torrent).
            renamed[row.hash]?.forEach { (idx, now) ->
                if (now.startsWith(oldPath)) {
                    val to = File(new, now.removePrefix(oldPath).trimStart('/'))
                    to.parentFile?.mkdirs()
                    h.renameFile(idx, to.absolutePath)
                    if (waitMoved(File(now), to, 600)) {
                        renamed[row.hash]?.set(idx, to.absolutePath)
                        val ti = h.torrentFile()
                        if (ti != null) db.setMoved(row.hash, idx, ti.files().filePath(idx), to.absolutePath)
                        db.movePath(now, to.absolutePath); n++
                    }
                }
            }
            if (!save.startsWith(oldPath)) continue
            val target = File(new, save.removePrefix(oldPath).trimStart('/')).apply { mkdirs() }
            val before = allFiles(row.hash).filter { it.absolutePath.startsWith(save) }.map { it.absolutePath }
            h.moveStorage(target.absolutePath)
            Thread { var w = 0; while (w < 1200 && before.any { File(it).exists() }) { Thread.sleep(500); w++ }; before.forEach { db.movePath(it, it.replaceFirst(save, target.absolutePath)) }; uk.jj.swarm.Store.pruneEmpty(app, File(save)) }.start()
            n++
        }
        // Files left there by torrents removed earlier.
        val known = reg.keys.flatMap { allFiles(it) }.map { it.absolutePath }.toSet()
        for (f in old.walkTopDown().filter { it.isFile && it.name != ".nomedia" && !it.name.endsWith(".parts") && it.absolutePath !in known }.toList()) {
            val to = uk.jj.swarm.Store.freeName(File(new, f.parentFile!!.absolutePath.removePrefix(oldPath).trimStart('/')).apply { mkdirs() }, f.name)
            if (uk.jj.swarm.Store.moveLoose(app, f, to)) { uk.jj.swarm.Store.pruneEmpty(app, f.parentFile); n++ }
        }
        return n
    }

    fun saveState() { try { uk.jj.swarm.secure.SecureFiles.write(app, File(app.filesDir, "session.state"), sm.saveState()) } catch (t: Throwable) { } }

    /** Stops everything that talks to the torrent session, saves progress, then closes the session. */
    fun stopSession(closeNative: Boolean = true) {
        try { uk.jj.swarm.Stats.save() } catch (t: Throwable) { }   // also runs on Exit, which calls this before ending the process
        if (stopping) return
        stopping = true
        try {
            Crawler.stopAll()
            var waited = 0
            while ((inTick || peeking.isNotEmpty()) && waited < 3000) { Thread.sleep(100); waited += 100 }
            if (sm.isRunning) {
                for (row in reg.values) find(row.hash)?.let { try { it.saveResumeData(TorrentHandle.SAVE_INFO_DICT) } catch (t: Throwable) { } }
                Thread.sleep(600)
                saveState()
                if (closeNative) { sm.removeListener(listener); sm.stop() }
            }
        } catch (t: Throwable) { Log.w(TAG, "stop", t) }
    }

    fun shutdown() {
        // The process is killed straight after, so the native session is not torn down first: progress is already saved.
        stopSession(closeNative = false)
        try { TorrentService.sync(app, false); app.stopService(Intent(app, TorrentService::class.java)); Notify.cancelProgress(app) } catch (t: Throwable) { }
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    // ------------------------------------------------------------------ actions

    fun pause(hash: String) { val r = reg[hash] ?: return; r.userPaused = true; db.saveTorrent(r) }

    fun resume(hash: String) {
        val r = reg[hash] ?: return
        r.userPaused = false
        if (r.completed && r.seedDone) { r.seedDone = false; r.forceSeed = true }
        db.saveTorrent(r)
        find(hash)?.let { try { it.swig().clear_error() } catch (t: Throwable) { } }
        hadWork = true
        TorrentService.sync(app, true)
    }

    fun pauseAll() { for (r in reg.values) if (!r.completed) { r.userPaused = true; db.saveTorrent(r) } }
    fun resumeAll() { for (r in reg.values) if (r.userPaused) { r.userPaused = false; db.saveTorrent(r) }; TorrentService.sync(app, true) }

    /** What a delete did: how many downloaded files it deleted, and any it could not delete. */
    data class Removed(val files: Int, val left: List<File>)

    /**
     * Removes a torrent. With [deleteFiles], everything it downloaded goes too and leaves no trace: the files (wherever
     * they are, the gallery included), the half-finished pieces file, their entries and thumbnails in the phone's media
     * list, Swarm's play positions for them, its "Download complete" notification, and the folders they leave empty.
     * Runs to the end before it returns, so the caller can say what happened. Call it off the main thread.
     */
    fun remove(hash: String, deleteFiles: Boolean): Removed {
        // When Swarm has just opened, torrents are still being put back into the session in the background. Wait for
        // this one (up to 15 seconds) so its files can be found, rather than taking it off the list and leaving them.
        var h = find(hash)
        var waited = 0
        while (h == null && hash in restoring && waited < 150 && !stopping) { Thread.sleep(100); waited++; h = find(hash) }
        // If it still isn't in the session (it failed to load), its files are found from what Swarm saved for it.
        val fromSession = if (deleteFiles && h != null) allFiles(hash) else emptyList()
        val saved = if (h == null || (deleteFiles && fromSession.isEmpty())) savedLayout(hash) else null
        val files = if (!deleteFiles) emptyList() else fromSession.ifEmpty { saved?.files ?: emptyList() }
        val save = (try { h?.savePath() } catch (t: Throwable) { null }) ?: saved?.save
        if (h == null && hash in restoring) goneWhileLoading[hash] = deleteFiles
        val parts = if (deleteFiles && save != null) listOf(File(save, ".$hash.parts")) else emptyList()
        val existed = files.count { it.exists() }
        // Written down first, so if Swarm is closed part-way the rest is deleted the next time it opens.
        if (deleteFiles) pendingWipe(files + parts)
        reg.remove(hash); db.deleteTorrent(hash); perTorrentHistory.remove(hash); PieceCache.forget(hash); pendingFiles.remove(hash); db.forgetOrigins(hash); renamed.remove(hash)
        for (ext in listOf("resume", "magnet", "torrent", "only")) File(resumeDir, "$hash.$ext").delete()
        Notify.cancelDone(app, hash)
        try {
            if (h != null) { if (deleteFiles) sm.remove(h, SessionHandle.DELETE_FILES.or_(SessionHandle.DELETE_PARTFILE)) else sm.remove(h) }
        } catch (t: Throwable) { Log.w(TAG, "remove", t) }
        if (!deleteFiles) { db.tidy(); return Removed(0, emptyList()) }
        db.forgetPaths(files.map { it.absolutePath })
        // libtorrent deletes in the background; give it a moment, then sweep up whatever is left and check it has gone.
        var w = 0
        while (w < 50 && files.any { it.exists() }) { Thread.sleep(100); w++ }
        val left = try { uk.jj.swarm.Store.wipe(app, files + parts) } catch (t: Throwable) { Log.w(TAG, "wipe", t); (files + parts).filter { it.exists() } }
        donePendingWipe(files + parts)
        db.tidy()
        return Removed(existed, left.filter { f -> f.name != ".$hash.parts" })
    }

    /** Where a torrent's files are, from what Swarm saved for it: for a torrent that isn't loaded in the session. */
    private class Layout(val files: List<File>, val save: String?)

    private fun savedLayout(hash: String): Layout? = try {
        val rf = File(resumeDir, "$hash.resume"); val tf = File(resumeDir, "$hash.torrent")
        var ti: TorrentInfo? = null; var save: String? = null
        if (rf.isFile) try { val p = paramsFromResume(uk.jj.swarm.secure.SecureFiles.read(app, rf)); ti = p.torrentInfo; save = p.savePath } catch (t: Throwable) { }
        if (ti == null && tf.isFile) try { ti = TorrentInfo.bdecode(uk.jj.swarm.secure.SecureFiles.read(app, tf)) } catch (t: Throwable) { }
        val moved = renamed[hash]
        val fs = ti?.files()
        if (fs == null) Layout(emptyList(), save)
        else {
            fun at(dir: String) = (0 until fs.numFiles()).filter { !fs.padFileAt(it) }.map { i -> moved?.get(i)?.let { File(it) } ?: fs.filePath(i).let { p -> if (p.startsWith("/")) File(p) else File(dir, p) } }
            // Without saved progress the folder isn't recorded: try the download folder and its sorted folder, and take
            // whichever holds the files.
            val dirs = if (!save.isNullOrBlank()) listOf(save!!) else listOf(baseDir().absolutePath, File(baseDir(), folderFor(ti!!)).absolutePath)
            val best = dirs.maxByOrNull { d -> at(d).count { it.exists() } }!!
            Layout(at(best), best)
        }
    } catch (t: Throwable) { Log.w(TAG, "savedLayout", t); null }

    /** Files a delete is working on, kept until it has finished, so a delete cut short by Swarm closing is finished later. */
    private fun pendingFile() = File(app.filesDir, "pending-delete.txt")

    @Synchronized private fun pendingWipe(files: List<File>) {
        try {
            val f = pendingFile()
            val old = if (f.exists()) uk.jj.swarm.secure.SecureFiles.readText(app, f) else ""
            uk.jj.swarm.secure.SecureFiles.writeText(app, f, old + files.joinToString("") { it.absolutePath + "\n" })
        } catch (t: Throwable) { }
    }

    @Synchronized private fun donePendingWipe(files: List<File>) {
        try {
            val f = pendingFile(); if (!f.exists()) return
            val done = files.map { it.absolutePath }.toSet()
            val rest = uk.jj.swarm.secure.SecureFiles.readText(app, f).lines().filter { it.isNotBlank() && it !in done }
            if (rest.isEmpty()) f.delete() else uk.jj.swarm.secure.SecureFiles.writeText(app, f, rest.joinToString("") { it + "\n" })
        } catch (t: Throwable) { }
    }

    /** Finishes any delete that was cut short last time, leaving alone anything that belongs to a torrent still in the list. */
    private fun finishPendingWipe() {
        try {
            val f = pendingFile(); if (!f.exists()) return
            val paths = uk.jj.swarm.secure.SecureFiles.readText(app, f).lines().filter { it.isNotBlank() }.distinct()
            val keep = reg.keys.flatMap { savedLayout(it)?.files ?: emptyList() }.map { it.absolutePath }.toSet()
            val todo = paths.filter { it !in keep }.map { File(it) }
            if (todo.any { it.exists() }) uk.jj.swarm.Store.wipe(app, todo)
            f.delete()
            db.tidy()
        } catch (t: Throwable) { Log.w(TAG, "finish delete", t) }
    }

    fun magnetOf(hash: String): String = try { find(hash)?.makeMagnetUri() ?: Magnet.build(hash, reg[hash]?.name) } catch (t: Throwable) { Magnet.build(hash, reg[hash]?.name) }

    fun setSequential(hash: String, on: Boolean) { find(hash)?.let { if (on) it.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) else it.unsetFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD) } }
    fun recheck(hash: String) { PieceCache.forget(hash); find(hash)?.forceRecheck() }
    fun reannounce(hash: String) { find(hash)?.let { it.forceReannounce(); it.forceDHTAnnounce() } }
    fun limits(hash: String): Pair<Int, Int> { val h = find(hash) ?: return 0 to 0; return (h.downloadLimit.coerceAtLeast(0) / 1024) to (h.uploadLimit.coerceAtLeast(0) / 1024) }
    fun setLimits(hash: String, dlKb: Int, ulKb: Int) { find(hash)?.let { it.downloadLimit = if (dlKb <= 0) -1 else dlKb * 1024; it.uploadLimit = if (ulKb <= 0) -1 else ulKb * 1024 } }
    fun history(hash: String): List<Int> = perTorrentHistory[hash]?.toList() ?: emptyList()
    fun queueUp(hash: String) { find(hash)?.queuePositionUp() }
    /** Swarm Pro: [hashes] sorted by their place in the download queue (finished ones last). */
    fun queueOrder(hashes: List<String>): List<String> = hashes.sortedBy { h -> try { find(h)?.queuePosition()?.takeIf { it >= 0 } ?: Int.MAX_VALUE } catch (t: Throwable) { Int.MAX_VALUE } }
    /** Swarm Pro: puts the queue in this order (after a drag on the Downloading list). */
    fun queueApply(order: List<String>) { scope.launch { order.forEachIndexed { i, h -> try { find(h)?.queuePositionSet(i) } catch (t: Throwable) { } } } }
    fun queueDown(hash: String) { find(hash)?.queuePositionDown() }

    fun files(hash: String): List<TFile> {
        val h = find(hash) ?: return emptyList()
        val ti = h.torrentFile() ?: return emptyList()
        val fs = ti.files()
        val prog = try { h.fileProgress() } catch (t: Throwable) { LongArray(0) }
        val prios = try { h.filePriorities() } catch (t: Throwable) { emptyArray<Priority>() }
        val gone = try { db.goneFiles(hash) } catch (t: Throwable) { emptyMap() }
        return (0 until fs.numFiles()).filter { !fs.padFileAt(it) }.map { i ->
            val p = prios.getOrNull(i)?.swig()?.toInt() ?: 4
            TFile(i, fs.filePath(i), fs.fileSize(i), prog.getOrElse(i) { 0 }, p, if (p == 0) gone[i] else null)
        }
    }

    fun setFilePriority(hash: String, index: Int, wanted: Boolean, high: Boolean = false) {
        find(hash)?.filePriority(index, if (!wanted) Priority.IGNORE else if (high) Priority.TOP_PRIORITY else Priority.DEFAULT)
        if (wanted) db.forgetGone(hash, listOf(index))
    }

    /**
     * 1.5: sets many files at once (Download all, Skip all, and the Select bar), in one change to the torrent.
     * Returns how many files changed.
     */
    fun setFilePriorities(hash: String, indexes: Collection<Int>, wanted: Boolean, high: Boolean = false): Int {
        val h = find(hash) ?: return 0
        val cur = try { h.filePriorities() } catch (t: Throwable) { return 0 }
        val to = if (!wanted) Priority.IGNORE else if (high) Priority.TOP_PRIORITY else Priority.DEFAULT
        val next = cur.copyOf()
        var n = 0
        for (i in indexes) if (i in next.indices && next[i] != to) { next[i] = to; n++ }
        if (n > 0) try { h.prioritizeFiles(next) } catch (t: Throwable) { return 0 }
        if (wanted) db.forgetGone(hash, indexes)
        return n
    }

    fun peers(hash: String): List<PeerRow> = try {
        find(hash)?.peerInfo()?.map { PeerRow(it.ip(), it.client() ?: "", it.downSpeed(), it.upSpeed(), it.progress()) } ?: emptyList()
    } catch (t: Throwable) { emptyList() }

    fun trackers(hash: String): List<String> = try { find(hash)?.trackers()?.map { it.url() } ?: emptyList() } catch (t: Throwable) { emptyList() }
    fun addTracker(hash: String, url: String) { try { find(hash)?.addTracker(AnnounceEntry(url.trim())) } catch (t: Throwable) { } }

    /** Piece map squeezed into [buckets] values from 0 (none) to 1 (all pieces in the bucket present). */
    fun pieceMap(hash: String, buckets: Int): FloatArray {
        val h = find(hash) ?: return FloatArray(0)
        return try {
            val bf = h.status(TorrentHandle.QUERY_PIECES).pieces()
            val n = bf.size(); if (n <= 0) return FloatArray(0)
            val b = minOf(buckets, n)
            FloatArray(b) { i ->
                val from = i.toLong() * n / b; val to = maxOf(from + 1, (i + 1).toLong() * n / b)
                var have = 0; for (p in from until to) if (bf.getBit(p.toInt())) have++
                have.toFloat() / (to - from)
            }
        } catch (t: Throwable) { FloatArray(0) }
    }

    fun filePath(hash: String, index: Int): File? {
        val h = find(hash) ?: return null
        val ti = h.torrentFile() ?: return null
        return abs(h, ti.files(), index)
    }

    // ------------------------------------------------------------------ streaming support

    fun stream(hash: String, index: Int): StreamInfo? {
        val h = find(hash) ?: return null
        val ti = h.torrentFile() ?: return null
        val fs = ti.files()
        if (index !in 0 until fs.numFiles()) return null
        try {
            // The file must be wanted, but not at top priority: that level is kept for the pieces the player needs next.
            if (h.filePriority(index) == Priority.IGNORE || h.filePriority(index) == Priority.TOP_PRIORITY) h.filePriority(index, Priority.DEFAULT)
            h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        } catch (t: Throwable) { }
        val info = StreamInfo(hash, index, abs(h, fs, index), fs.fileSize(index), fs.fileOffset(index), ti.pieceLength(), ti.numPieces())
        // A player reads the start of a file and then, for most films, an index kept at the very end. Ask for both
        // straight away so the end is already on its way while the start is being read.
        val cache = PieceCache.of(info)
        val tail = ((3L * 1024 * 1024 + info.pieceLength - 1) / info.pieceLength).toInt().coerceIn(1, 6)
        cache.want(info.firstPiece, minOf(info.window, 4), info.lastPiece)
        cache.want(maxOf(info.firstPiece, info.lastPiece - tail + 1), tail, info.lastPiece)
        return info
    }

    /** How many video players are reading a torrent that is still downloading. The crawler stands aside for them. */
    val streaming = java.util.concurrent.atomic.AtomicInteger(0)

    /** Torrents a player is reading now. They skip the queue (the active torrent limit) and are never left paused by it. */
    private val playing = ConcurrentHashMap<String, Int>()

    fun isPlaying(hash: String) = playing.containsKey(hash)
    /** True once every torrent has been put back into the session after a start. */
    fun settled(): Boolean = restoring.isEmpty()

    /** A player has started reading [hash]. Resumes it if it was paused and takes it out of the queue. */
    fun playBegin(hash: String) {
        playing.merge(hash, 1, Int::plus)
        val r = reg[hash]
        if (r != null && r.userPaused) resume(hash)
        find(hash)?.let { h -> try { h.unsetFlags(TorrentFlags.AUTO_MANAGED); h.resume() } catch (t: Throwable) { } }
        hadWork = true
        TorrentService.sync(app, true)
    }

    /** The player has closed. The torrent goes back into the ordinary queue. */
    fun playEnd(hash: String) {
        val left = playing.computeIfPresent(hash) { _, n -> if (n <= 1) null else n - 1 }
        if (left == null) find(hash)?.let { h -> try { if (reg[hash]?.userPaused != true) h.setFlags(TorrentFlags.AUTO_MANAGED) } catch (t: Throwable) { } }
    }

    /** The torrent and file index a path on the phone belongs to, if it is part of a torrent that has not finished. */
    fun locate(file: File): Pair<String, Int>? {
        val want = try { file.canonicalPath } catch (e: Exception) { file.absolutePath }
        for (row in reg.values) {
            if (row.completed) continue
            val h = find(row.hash) ?: continue
            val ti = try { h.torrentFile() } catch (t: Throwable) { null } ?: continue
            val fs = ti.files()
            for (i in 0 until fs.numFiles()) {
                val f = abs(h, fs, i)
                val p = try { f.canonicalPath } catch (e: Exception) { f.absolutePath }
                if (p == want) return if (fileComplete(row.hash, i)) null else row.hash to i
            }
        }
        return null
    }

    fun havePiece(hash: String, piece: Int): Boolean = try { find(hash)?.havePiece(piece) ?: false } catch (t: Throwable) { false }

    fun wantPieces(hash: String, from: Int, count: Int, numPieces: Int) {
        val h = find(hash) ?: return
        try { for (i in 0 until count) { val p = from + i; if (p in 0 until numPieces && !h.havePiece(p)) h.setPieceDeadline(p, 200 + i * 150) } } catch (t: Throwable) { }
    }

    fun fileComplete(hash: String, index: Int): Boolean {
        val h = find(hash) ?: return false
        return try { val ti = h.torrentFile() ?: return false; h.fileProgress()[index] >= ti.files().fileSize(index) } catch (t: Throwable) { false }
    }

    // ------------------------------------------------------------------ metadata peek / create

    private val peeking: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Fetches a torrent's name and file list from the swarm without downloading any of its content.
     * Blocks for up to [seconds]. Works for old (v1), new (v2) and hybrid torrents.
     */
    fun peek(magnet: String, seconds: Int, withTrackers: Boolean = false): Meta? {
        val p = try { AddTorrentParams.parseMagnetUri(magnet.trim()) } catch (t: Throwable) { return null }
        if (withTrackers && Prefs.addTrackers) try { p.trackers = (p.trackers + Prefs.trackerList()).distinct() } catch (t: Throwable) { }
        val sha = p.infoHashes.best
        val hash = sha.toHex()
        fun read(h: TorrentHandle): Meta? {
            val ti = h.torrentFile() ?: return null
            val fs = ti.files()
            val files = ArrayList<Pair<String, Long>>()
            for (i in 0 until fs.numFiles()) if (!fs.padFileAt(i)) files += fs.filePath(i) to fs.fileSize(i)
            var seeds = -1; var peers = -1
            try { val st = h.status(); seeds = maxOf(st.listSeeds(), st.numSeeds()); peers = maxOf(st.listPeers(), st.numPeers(), seeds) } catch (t: Throwable) { }
            return Meta(ti.name() ?: "", files.sumOf { it.second }, files, seeds, peers)
        }
        return try {
            if (reg.containsKey(hash)) return find(hash)?.let { read(it) }
            if (!peeking.add(hash)) return null
            try {
                p.savePath = File(app.cacheDir, "meta").apply { mkdirs() }.absolutePath
                p.flags = p.flags.and_(TorrentFlags.AUTO_MANAGED.inv()).and_(TorrentFlags.PAUSED.inv()).or_(TorrentFlags.UPLOAD_MODE).or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD)
                handle().asyncAddTorrent(p)
                val end = System.currentTimeMillis() + seconds * 1000L
                var out: Meta? = null
                while (System.currentTimeMillis() < end && !stopping) {
                    Thread.sleep(250)
                    val h = sm.find(sha) ?: continue
                    if (!h.isValid) continue
                    if (h.status().hasMetadata()) { out = read(h); break }
                }
                // Never remove a torrent the user added in the meantime.
                if (!stopping && !reg.containsKey(hash)) sm.find(sha)?.let { if (it.isValid) sm.remove(it, SessionHandle.DELETE_FILES) }
                out
            } finally { peeking.remove(hash) }
        } catch (t: Throwable) { Log.w(TAG, "peek", t); null }
    }

    fun dhtPeers(hash: String, seconds: Int): Int = try { sm.dhtGetPeers(Sha1Hash.parseHex(hash), seconds).size } catch (t: Throwable) { -1 }

    /** Builds a .torrent for [src], saves it next to the source, and starts seeding it. Returns the magnet link. */
    fun create(src: File, trackers: List<String>, privateFlag: Boolean, comment: String): String? {
        return try {
            val b = TorrentBuilder().path(src).creator("Swarm Pro").comment(comment).setPrivate(privateFlag)
            trackers.forEachIndexed { i, t -> b.addTracker(t, i) }
            val bytes = b.generate().entry().bencode()
            File(src.parentFile, src.name + ".torrent").writeBytes(bytes)
            val hash = addTorrentBytes(bytes, "Created", src.parentFile) ?: return null
            Magnet.build(hash, src.name, trackers)
        } catch (t: Throwable) { Log.w(TAG, "create", t); null }
    }

    fun registry(): List<TRow> = reg.values.toList()
}

/** Optional IP blocklist (P2P or DAT format, plain or .gz). */
object Blocklist {
    private fun file(ctx: Context) = File(ctx.filesDir, "blocklist.txt")
    @Volatile var rules = 0

    fun download(ctx: Context, url: String): Int {
        val bytes = uk.jj.swarm.search.Http.bytes(url) ?: return -1
        val text = try {
            if (bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) java.util.zip.GZIPInputStream(bytes.inputStream()).readBytes() else bytes
        } catch (e: Exception) { return -1 }
        file(ctx).writeBytes(text)
        return applyCached(ctx)
    }

    fun clear(ctx: Context) { file(ctx).delete(); rules = 0; try { Engine.sm.swig().set_ip_filter(ip_filter()) } catch (t: Throwable) { } }

    fun applyCached(ctx: Context): Int {
        val f = file(ctx); if (!f.exists()) return 0
        val filter = ip_filter(); var n = 0
        val range = Regex("(\\d{1,3}(?:\\.\\d{1,3}){3})\\s*-\\s*(\\d{1,3}(?:\\.\\d{1,3}){3})")
        f.useLines { lines ->
            for (line in lines) {
                if (line.startsWith("#")) continue
                val m = range.find(line) ?: continue
                val ec = error_code()
                val a = org.libtorrent4j.swig.address.from_string(norm(m.groupValues[1]), ec); if (ec.value() != 0) continue
                val b = org.libtorrent4j.swig.address.from_string(norm(m.groupValues[2]), ec); if (ec.value() != 0) continue
                filter.add_rule(a, b, 1); n++
            }
        }
        Engine.sm.swig().set_ip_filter(filter)
        rules = n
        return n
    }

    private fun norm(ip: String) = ip.split('.').joinToString(".") { it.toInt().toString() }
}
