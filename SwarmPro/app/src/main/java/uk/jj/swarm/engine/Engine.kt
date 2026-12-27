// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.engine

import uk.jj.swarm.secure.PrivateDisk
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaScannerConnection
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
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.settings_pack
import uk.jj.swarm.Db
import uk.jj.swarm.SharedStorage
import uk.jj.swarm.Store
import uk.jj.swarm.MediaPrivacy
import uk.jj.swarm.secure.SecureFiles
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

/** Reconcile saved file priorities with newer removals before libtorrent can request payload. */
internal fun protectFileSelection(params: AddTorrentParams, only: Set<String>?, gone: Set<Int>) {
    if (only == null && gone.isEmpty()) return
    // In libtorrent 2.1 saved piece priorities (including playback boosts) are applied last.
    params.piecePriorities(emptyArray())
    val fs = params.torrentInfo?.files()
    if (only != null) {
        // A magnet may already have explicit priorities via its "so" parameter. Hold all
        // payload until metadata arrives and we can resolve the user's selected paths.
        if (fs == null) {
            params.filePriorities(emptyArray())
            params.flags = params.flags.or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD)
        } else params.filePriorities(selectedFiles(fs, only, gone))
        return
    }
    val saved = params.filePriorities()
    val fallback = if (params.flags.and_(TorrentFlags.DEFAULT_DONT_DOWNLOAD).non_zero()) Priority.IGNORE else Priority.DEFAULT
    // A magnet has no file count yet. Exclude known indexes up front and leave its
    // existing default in force beyond the list, including magnet "so" restrictions.
    val count = fs?.numFiles() ?: maxOf(saved.size, Math.addExact(gone.maxOrNull()!!, 1))
    params.filePriorities(Array(count) { i ->
        if (i in gone) Priority.IGNORE else saved.getOrElse(i) { fallback }
    })
}

private fun selectedFiles(fs: FileStorage, only: Set<String>, gone: Set<Int>) =
    Array(fs.numFiles()) { i ->
        if (i !in gone && !fs.padFileAt(i) && fs.filePath(i) in only) Priority.DEFAULT else Priority.IGNORE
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

    private val routeLock = Any()
    @Volatile private var appliedRoute = -1L
    @Volatile private var sessionMuted = true
    @Volatile private var demandUntil = 0L

    fun start(ctx: Context) {
        Prefs.init(ctx.applicationContext)
        if (Prefs.lockSetupRequired || Prefs.recoveryRequired || BackgroundTransfers.stopped() || stopping) return
        if (!startedFlag.compareAndSet(false, true)) return
        app = ctx.applicationContext
        Prefs.init(app)
        db = Db.get(app)
        resumeDir = File(app.filesDir, "resume").apply { mkdirs() }
        History.init(db)
        Net.interruptEngine = ::interruptTraffic
        WebGate.init(app); Power.refresh(app)
        scope.launch(Dispatchers.IO) {
            try {
                PrivateDisk.start(app)
                uk.jj.swarm.secure.TrustedRoots.start()
                val stateFile = File(app.filesDir, "session.state")
                val params = try { if (stateFile.exists()) SessionParams(uk.jj.swarm.secure.SecureFiles.read(app, stateFile)) else SessionParams() } catch (e: Throwable) { SessionParams() }
                // Start isolated. Restored torrents stay paused until a valid route has been applied.
                params.settings = settingsPack(true)
                params.setPosixDiskIO()
                synchronized(routeLock) {
                    if (stopping || Prefs.recoveryRequired) return@launch
                    sm.addListener(listener)
                    sm.start(params)
                    sm.pause()
                    sessionMuted = true
                    HomeNetwork.use(HomeNetwork.filter())
                }
                if (stopping || Prefs.recoveryRequired) return@launch
                restore()
                if (stopping || Prefs.recoveryRequired) return@launch
                gate()
                // Swarm Pro 1.2: encrypt any resume files and session state left plain by 1.1.3 and earlier.
                try { uk.jj.swarm.secure.SecureFiles.upgrade(app, (resumeDir.listFiles()?.toList() ?: emptyList()) + listOf(File(app.filesDir, "session.state"), pendingFile())) } catch (e: Throwable) { Log.w(TAG, "encrypt old files", e) }
                try { Blocklist.applyCached(app) } catch (e: Throwable) { Log.w(TAG, "blocklist", e) }
                ready.value = true
                loop()
            } catch (t: Throwable) {
                Log.e(TAG, "engine start failed", t)
                events.value = "Private storage or the torrent engine could not start. Close Swarm Pro and try again."
            }
        }
    }

    fun settingsPack(isolate: Boolean = false): SettingsPack {
        val sp = SettingsPack()
        // The desktop loopback fixture has no Linux interface-change monitor.
        // Keep the Android notifier and app route checks unchanged on devices.
        if (uk.jj.swarm.secure.Crypto.testRun) {
            sp.setBoolean(settings_pack.bool_types.enable_ip_notifier.swigValue(), false)
        }
        val port = Prefs.port
        sp.setString(settings_pack.string_types.user_agent.swigValue(), "Swarm/" + uk.jj.swarm.BuildConfig.VERSION_NAME)
        val p = if (port in 1024..65535) port else 0
        val proxy = if (isolate) null else ProxySettings.read()
        val offline = isolate || !routeAllowed() || proxy?.valid == false
        val iface = when {
            offline -> "lo"
            Net.vpn -> checkNotNull(Net.vpnIface)
            else -> ""
        }
        sp.listenInterfaces(when {
            offline || uk.jj.swarm.secure.Crypto.testRun -> "127.0.0.1:$p"
            iface.isNotBlank() -> "$iface:$p"
            else -> "0.0.0.0:$p,[::]:$p"
        })
        sp.setString(settings_pack.string_types.outgoing_interfaces.swigValue(), iface)
        if (!offline && proxy != null) {
            val pw = proxy.user.isNotBlank()
            sp.setInteger(settings_pack.int_types.proxy_type.swigValue(), (if (pw) settings_pack.proxy_type_t.socks5_pw else settings_pack.proxy_type_t.socks5).swigValue())
            sp.setString(settings_pack.string_types.proxy_hostname.swigValue(), proxy.host)
            sp.setInteger(settings_pack.int_types.proxy_port.swigValue(), proxy.port)
            sp.setString(settings_pack.string_types.proxy_username.swigValue(), proxy.user)
            sp.setString(settings_pack.string_types.proxy_password.swigValue(), proxy.password)
            sp.setBoolean(settings_pack.bool_types.proxy_hostnames.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.proxy_peer_connections.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.proxy_tracker_connections.swigValue(), true)
        } else {
            sp.setInteger(settings_pack.int_types.proxy_type.swigValue(), settings_pack.proxy_type_t.none.swigValue())
            sp.setString(settings_pack.string_types.proxy_hostname.swigValue(), "")
            sp.setString(settings_pack.string_types.proxy_username.swigValue(), "")
            sp.setString(settings_pack.string_types.proxy_password.swigValue(), "")
        }
        // On a new route, defer peer discovery until the native session has acknowledged its bindings.
        sp.setEnableDht(!offline && !sessionMuted && wantsDht())
        val boost = !offline && Prefs.portBoost && Net.wifiTrusted && proxy == null && !Net.vpnRaw && !Prefs.vpnBind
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
        // 1.9.4: a torrent's own trackers and the public ones are in separate tiers. Ask one from each.
        sp.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
        // The filter always holds the home network's addresses (see submit). Trackers follow it only with a blocklist on.
        sp.setBoolean(settings_pack.bool_types.apply_ip_filter_to_trackers.swigValue(), Blocklist.rules > 0)
        sp.alertQueueSize(10000)
        // The DHT's own speed cap is 8 KB/s by default, which starves the crawler's look-ups. This is a ceiling, not a target.
        val dht = uk.jj.swarm.Dht.now
        sp.setInteger(settings_pack.int_types.dht_upload_rate_limit.swigValue(), dht.dhtKb * 1000)
        sp.setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), if (offline) "" else uk.jj.swarm.Dht.BOOTSTRAP)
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

    fun baseDir(): File = Store.privateRoot(app)

    // A session can run without a UI (including at boot). Enforce this here too.
    private fun submit(params: AddTorrentParams) {
        check(TransferStorage.permits(app, params)) { "Transfer requires private storage" }
        // 1.9.4: a web link may not lead to this phone or the home network. The engine's filter checks where each
        // one really goes. A torrent with no web links and no blocklist doesn't need the filter, so people on the
        // same Wi-Fi can still share it.
        val web = TorrentLinks.webLinks(params)
        params.urlSeeds = web
        params.flags = if (web.isNotEmpty() || Blocklist.rules > 0) params.flags.or_(TorrentFlags.APPLY_IP_FILTER)
            else params.flags.and_(TorrentFlags.APPLY_IP_FILTER.inv())
        handle().asyncAddTorrent(params)
    }

    /** After the blocklist changes: which torrents follow the filter, and whether trackers do. */
    internal fun refilter() {
        lastPrefsTick = -1
        if (!startedFlag.get()) return
        for (hash in reg.keys) try {
            val h = find(hash) ?: continue
            if (Blocklist.rules > 0 || h.urlSeeds().isNotEmpty()) h.setFlags(TorrentFlags.APPLY_IP_FILTER) else h.unsetFlags(TorrentFlags.APPLY_IP_FILTER)
        } catch (t: Throwable) { }
    }

    private val held = ConcurrentHashMap.newKeySet<String>()
    val heldCount = MutableStateFlow(0)
    private fun hold(row: TRow) {
        row.userPaused = true
        db.saveTorrent(row)
        held.add(row.hash)
        heldCount.value = held.size
    }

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
            val prios = selectedFiles(fs, only, db.goneFiles(hash).keys)
            if (!prios.contentEquals(h.filePriorities())) h.prioritizeFiles(prios)
        } catch (t: Throwable) { Log.w(TAG, "choose files", t) }
    }

    /** Preview handles must release the hash before the real add. Never unlink any of their paths. */
    private fun registerNew(row: TRow): Boolean = synchronized(peeking) {
        val hash = row.hash
        if (duplicateNote(hash)) return@synchronized false
        check(hash !in restoring) { "Previous session removal still pending" }
        find(hash)?.let { stale ->
            sm.remove(stale)
            var waits = 0
            while (stale.isValid && waits++ < 100) Thread.sleep(20)
            check(!stale.isValid && find(hash) == null) { "Previous handle still active" }
        }
        goneWhileLoading.remove(hash)
        reg[hash] = row
        true
    }

    /** Adds a magnet link. Returns the info-hash, or null if the link is not valid. [only] limits it to those files. */
    fun addMagnet(uri: String, source: String = "", only: Set<String>? = null, allowPublicTrackers: Boolean = true): String? {
        if (stopping || Prefs.lockSetupRequired || Prefs.recoveryRequired) return null
        return try {
            val p = AddTorrentParams.parseMagnetUri(uri.trim())
            val hash = p.infoHashes.best.toHex()
            addNote = null
            p.savePath = baseDir().absolutePath
            if (allowPublicTrackers && Prefs.addTrackers) p.trackers = (p.trackers + Prefs.trackerList()).distinct()
            if (Prefs.sequentialDefault) p.flags = p.flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            val row = TRow(hash, p.name?.takeIf { it.isNotBlank() } ?: Magnet.name(uri) ?: "Fetching details…", System.currentTimeMillis(), false, false, false, false, false, source)
            if (!registerNew(row)) return hash
            db.saveTorrent(row)
            choose(hash, only)
            protectFileSelection(p, pendingFiles[hash], db.goneFiles(hash).keys)
            uk.jj.swarm.secure.SecureFiles.writeText(app, File(resumeDir, "$hash.magnet"), uri.trim())
            submit(p)
            hadWork = true
            TorrentService.sync(app, true)
            hash
        } catch (t: Throwable) { Log.w(TAG, "addMagnet", t); null }
    }

    fun addTorrentBytes(bytes: ByteArray, source: String = "", seedFrom: File? = null, only: Set<String>? = null, allowPublicTrackers: Boolean = true): String? {
        if (stopping || Prefs.lockSetupRequired || Prefs.recoveryRequired) return null
        return try {
            val p = TorrentLinks.params(bytes)
            val ti = checkNotNull(p.torrentInfo)
            val hash = ti.infoHash().toHex()
            addNote = null
            var sorted = false
            if (seedFrom != null) {
                require(TransferStorage.privatePath(app, seedFrom))
                p.savePath = seedFrom.absolutePath
                sorted = true
            }
            else if (Prefs.autoSort) { p.savePath = TransferStorage.child(baseDir(), folderFor(ti)).apply { mkdirs() }.absolutePath; sorted = true }
            else { p.savePath = baseDir().absolutePath; sorted = true }
            if (allowPublicTrackers && Prefs.addTrackers && !ti.isPrivate) TorrentLinks.addTrackers(p, Prefs.trackerList())
            if (Prefs.sequentialDefault) p.flags = p.flags.or_(TorrentFlags.SEQUENTIAL_DOWNLOAD)
            val row = TRow(hash, ti.name() ?: hash, System.currentTimeMillis(), false, false, seedFrom != null, sorted, false, source)
            if (!registerNew(row)) return if (seedFrom == null) hash else null
            try {
                // Record the private path before starting. A crash must never re-add a
                // created torrent in a different folder and download a second copy.
                if (seedFrom != null) SecureFiles.write(app, File(resumeDir, "$hash.resume"), AddTorrentParams.writeResumeDataBuf(p))
                SecureFiles.write(app, File(resumeDir, "$hash.torrent"), bytes)
                db.saveTorrent(row)
            } catch (t: Throwable) {
                reg.remove(hash, row)
                throw t
            }
            choose(hash, only)
            protectFileSelection(p, pendingFiles[hash], db.goneFiles(hash).keys)
            submit(p)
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

    private fun wanted(r: TRow) = r.hash !in held && !r.userPaused && !(r.completed && (r.seedDone || BackgroundTransfers.bootOnly))

    private fun putLinksBack(params: AddTorrentParams, saved: File) {
        if (!saved.exists()) return
        try {
            val file = TorrentLinks.params(SecureFiles.read(app, saved))
            if (file.infoHashes.best.toHex() == params.infoHashes.best.toHex()) TorrentLinks.putBack(params, file)
        } catch (t: Throwable) { Log.w(TAG, "Saved torrent file could not be read") }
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
                val params = when {
                    // 1.9.4: versions before this left a .torrent file's trackers and web links out. Its saved copy still has them.
                    rf.exists() -> paramsFromResume(uk.jj.swarm.secure.SecureFiles.read(app, rf)).also { putLinksBack(it, tf) }
                    tf.exists() -> TorrentLinks.params(uk.jj.swarm.secure.SecureFiles.read(app, tf)).apply { savePath = baseDir().absolutePath }
                    mf.exists() -> AddTorrentParams.parseMagnetUri(uk.jj.swarm.secure.SecureFiles.readText(app, mf)).apply {
                        savePath = baseDir().absolutePath
                    }
                    else -> { hold(r); continue }
                }
                if ((rf.exists() && params.infoHashes.best.toHex() != r.hash && params.torrentInfo?.infoHash()?.toHex() != r.hash) ||
                    !TransferStorage.permits(app, params, renamed[r.hash].orEmpty()) ||
                    (!rf.exists() && r.source == "Created")) {
                    hold(r)
                    continue
                }
                // The database records the user's most recent choice even when a process
                // died before libtorrent could write matching fast-resume flags.
                protectFileSelection(params, pendingFiles[r.hash], db.goneFiles(r.hash).keys)
                if (!wanted(r)) params.flags = params.flags.and_(TorrentFlags.AUTO_MANAGED.inv()).or_(TorrentFlags.PAUSED)
                if (stopping || Prefs.recoveryRequired || BackgroundTransfers.stopped()) return
                restoring.add(r.hash)
                submit(params)
            } catch (t: Throwable) {
                restoring.remove(r.hash)
                hold(r)
                Log.w(TAG, "Transfer needs review")
            }
        }
        if (reg.values.any(::wanted)) { hadWork = true; TorrentService.sync(app, true) }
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
                    goneWhileLoading.remove(hex)
                    try { sm.remove(h) } catch (t: Throwable) { }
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
                val params = al.params()
                uk.jj.swarm.secure.SecureFiles.write(app, File(resumeDir, "$hash.resume"), AddTorrentParams.writeResumeDataBuf(params))
                // prioritizeFiles is asynchronous. Retain the path selection across process
                // death until a matching resume snapshot has actually been persisted.
                val only = pendingFiles[hash] ?: return
                val fs = params.torrentInfo?.files() ?: return
                if (selectedFiles(fs, only, db.goneFiles(hash).keys).contentEquals(params.filePriorities()) &&
                    pendingFiles.remove(hash, only)) File(resumeDir, "$hash.only").delete()
            }
            AlertType.FILE_PRIO, AlertType.TORRENT_FINISHED, AlertType.TORRENT_PAUSED, AlertType.TORRENT_RESUMED, AlertType.STORAGE_MOVED, AlertType.TORRENT_CHECKED -> {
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

    private fun scanWatchFolder() {
        SharedStorage.scan { bytes ->
            if (runCatching { TorrentInfo.bdecode(bytes) }.isFailure) return@scan true
            val added = addTorrentBytes(bytes, "Watch folder") != null
            if (added) uk.jj.swarm.Ui.say("Added from your watch folder")
            added
        }
    }

    private fun inWindow(): Boolean {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val s = Prefs.schedStart; val e = Prefs.schedEnd
        return if (s == e) true else if (s < e) h in s until e else (h >= s || h < e)
    }

    const val VPN_HOLD = "Paused: your VPN disconnected. Transfers resume when it returns."
    const val VPN_WAIT = "Waiting for your VPN. Transfers and searches are paused."
    private const val ROUTE_FAILED = "Paused: unable to apply the protected connection. Retrying…"

    private fun wantsDht() = Crawler.running.value || peeking.isNotEmpty() ||
        System.currentTimeMillis() < demandUntil || reg.values.any(::wanted)

    private fun routeAllowed(): Boolean = try {
        !stopping && WebGate.reason() == null && !(Prefs.wifiOnly && Net.metered) && !(Net.metered && DataCap.reached())
    } catch (_: Exception) { false }

    fun networkAllowed() = !sessionMuted && appliedRoute == WebGate.epoch && routeAllowed()

    /** Called on the network callback thread, even when the regular engine loop is busy. */
    private fun interruptTraffic() {
        synchronized(routeLock) {
            sessionMuted = true
            appliedRoute = -1L
            lastPrefsTick = -1
            blocked.value = "Paused: checking the network"
            if (!stopping && sm.isRunning) {
                runCatching { sm.pause() }
                runCatching { if (sm.isDhtRunning) sm.stopDht() }
                runCatching { sm.applySettings(settingsPack(true)) }
            }
        }
    }

    /** libtorrent applies settings on its own thread. Read them back before releasing
     * a paused session. A mismatch (or no session) leaves it isolated for the next retry. */
    private fun applyRoute(wanted: SettingsPack) {
        HomeNetwork.route(wanted.getInteger(settings_pack.int_types.proxy_type.swigValue()) != settings_pack.proxy_type_t.none.swigValue())
        sm.applySettings(wanted)
        val actual = checkNotNull(sm.settings())
        check(actual.listenInterfaces() == wanted.listenInterfaces())
        for (key in listOf(settings_pack.string_types.outgoing_interfaces, settings_pack.string_types.proxy_hostname,
                settings_pack.string_types.proxy_username, settings_pack.string_types.proxy_password)) {
            check(actual.getString(key.swigValue()) == wanted.getString(key.swigValue()))
        }
        val proxyType = settings_pack.int_types.proxy_type.swigValue()
        check(actual.getInteger(proxyType) == wanted.getInteger(proxyType))
        if (wanted.getInteger(proxyType) != settings_pack.proxy_type_t.none.swigValue()) {
            val port = settings_pack.int_types.proxy_port.swigValue()
            check(actual.getInteger(port) == wanted.getInteger(port))
            for (key in listOf(settings_pack.bool_types.proxy_peer_connections, settings_pack.bool_types.proxy_tracker_connections,
                    settings_pack.bool_types.proxy_hostnames)) check(actual.getBoolean(key.swigValue()))
        }
    }

    private fun gate(recheckSpeed: Boolean = false) = synchronized(routeLock) {
        if (stopping || !sm.isRunning) return@synchronized
        try {
            val epoch = WebGate.epoch
            val pt = Prefs.tick.value
            val reason = when {
                Prefs.recoveryRequired -> "Paused: privacy settings need recovery"
                Prefs.vpnMode == 2 && !Net.vpn -> "Strict mode: waiting for a VPN"
                Prefs.vpnBind && (!Net.vpn || Net.vpnIface == null) -> "Locked to the VPN: waiting for a VPN to connect"
                VpnGuard.holding.value -> if (VpnGuard.waiting) VPN_WAIT else VPN_HOLD
                !routeAllowed() -> WebGate.reason()?.let { "Paused: $it" } ?:
                    if (Prefs.wifiOnly && Net.metered) "Waiting for Wi-Fi" else "Mobile data limit reached for this month"
                Prefs.batterySaver > 0 && !Power.charging && Power.level < Prefs.batterySaver -> "Battery saver: below ${Prefs.batterySaver}%"
                Prefs.chargingOnly && !Power.charging -> "Waiting for charger"
                Prefs.minFreeMb > 0 && reg.values.any { it.hash !in held && !it.completed && !it.userPaused } && freeBytes() < Prefs.minFreeMb * 1024L * 1024L ->
                    "Storage almost full: paused with less than ${Fmt.size(Prefs.minFreeMb * 1024L * 1024L)} free"
                Prefs.schedOn && !inWindow() -> "Outside scheduled hours (${Prefs.schedStart}:00–${Prefs.schedEnd}:00)"
                else -> null
            }
            vpnWarn.value = Prefs.vpnMode != 2 && Net.connected && !Net.vpn
            if (reason != null) {
                if (!sessionMuted || blocked.value != reason) {
                    sm.pause()
                    sessionMuted = true
                    appliedRoute = -1L
                    if (sm.isDhtRunning) sm.stopDht()
                    sm.applySettings(settingsPack(true))
                }
                blocked.value = reason
                return@synchronized
            }
            if (epoch != appliedRoute || pt != lastPrefsTick || (recheckSpeed && altActive() != altApplied)) {
                if (epoch != appliedRoute && !sessionMuted) { sm.pause(); sessionMuted = true }
                applyRoute(settingsPack())
                check(epoch == WebGate.epoch && routeAllowed() && pt == Prefs.tick.value)
                lastPrefsTick = pt
                appliedRoute = epoch
            }
            check(epoch == WebGate.epoch && routeAllowed())
            if (sessionMuted) { sm.resume(); sessionMuted = false }
            if (wantsDht()) { if (!sm.isDhtRunning) sm.startDht() }
            else if (sm.isDhtRunning) sm.stopDht()
            blocked.value = null
        } catch (_: Throwable) {
            // No successful revision recorded. The next tick must retry before resuming.
            interruptTraffic()
            blocked.value = ROUTE_FAILED
        }
    }

    private fun tick(n: Int) {
        if (!sm.isRunning) return
        val t0 = System.currentTimeMillis(); var t1 = t0; var t2 = t0; var t3 = t0
        Net.refresh()
        if (n % 10 == 0) Power.refresh(app)
        gate(n % 20 == 0)
        if (Prefs.lockSetupRequired || Prefs.recoveryRequired || BackgroundTransfers.stopped() || stopping) return
        altState.value = altApplied
        if (n % 30 == 5 && !BackgroundTransfers.bootOnly) scanWatchFolder()
        t1 = System.currentTimeMillis()

        val out = ArrayList<TItem>(reg.size)
        var downloading = 0; var seeding = 0
        val seedBlocked = Prefs.seedWifiOnly && Net.metered
        for (row in reg.values) {
            val h = find(row.hash)
            if (h == null) {
                if (row.hash in held) {
                    out += TItem(row.hash, row.name, TState.PAUSED, 0f, 0, 0, 0, 0, 0, 0, -1, 0, 0f,
                        row.added, "Previous location", "Review older downloads in Settings", false, false, row.completed, 0, 0)
                    continue
                }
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

            val wantRun = wanted(row) && !(row.completed && seedBlocked)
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
        if (Prefs.autoRemove) for (r in reg.values.filter { it.hash !in held && it.completed && it.seedDone && !playing.containsKey(it.hash) && !uk.jj.swarm.AutoSeal.wants(app, it) }) { try { remove(r.hash, false) } catch (t: Throwable) { } }
        val need = reg.values.any(::wanted)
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
                    // A settings change must never move an existing private marker into shared storage.
                    val source = File(h.savePath())
                    check(TransferStorage.privatePath(app, source))
                    val root = baseDir()
                    val target = TransferStorage.child(root, folderFor(ti)).apply { mkdirs() }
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
            uk.jj.swarm.Store.scan(app, paths.asList())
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
        val gone = db.goneFiles(hash)
        return (0 until fs.numFiles()).filter { !fs.padFileAt(it) && it !in gone }.map { abs(h, fs, it) }
    }

    /** The torrent and file index a path belongs to, if any torrent in the list has it. */
    fun locate(path: String): Pair<String, Int>? {
        val want = try { File(path).canonicalPath } catch (e: Exception) { path }
        for (row in reg.values) {
            val h = find(row.hash) ?: continue
            val ti = try { h.torrentFile() } catch (t: Throwable) { null } ?: continue
            val fs = ti.files()
            val gone = db.goneFiles(row.hash)
            for (i in 0 until fs.numFiles()) {
                if (i in gone) continue
                val f = abs(h, fs, i)
                if ((try { f.canonicalPath } catch (e: Exception) { f.absolutePath }) == want) return row.hash to i
            }
        }
        return null
    }

    /**
     * Adds one file of a torrent to the phone's gallery (Movies/Swarm, Music/Swarm or Pictures/Swarm).
     * A protected file is exported and removed from the transfer. Returns the new place, or null.
     */
    fun toGallery(hash: String, index: Int): File? {
        val h = find(hash) ?: return null
        val ti = h.torrentFile() ?: return null
        val fs = ti.files()
        val from = abs(h, fs, index)
        if (!from.exists()) return null
        if (uk.jj.swarm.Store.isPrivate(app, from)) {
            // A native rename would publish a sparse marker instead of the file.
            val entry = files(hash).firstOrNull { it.index == index } ?: return null
            if (entry.done < entry.size || from.length() != entry.size) return null
            val out = uk.jj.swarm.VaultActions.copyOut(app, from) ?: return null
            if (deleteFile(hash, index).isNotEmpty()) {
                uk.jj.swarm.Ui.say("Saved a Gallery copy. Check the private original because cleanup was incomplete.")
                return null
            }
            return out
        }
        return null // A native handle never targets shared storage.
    }

    /**
     * Deletes one file and checks its private record. The torrent stops fetching it and stops sharing (it can't
     * share a file that is gone). If nothing else of the torrent is wanted, the whole torrent goes, as with Delete.
     */
    fun deleteFile(hash: String, index: Int, why: String = "deleted"): List<File> {
        val h = find(hash) ?: return listOf(File(app.filesDir,"unverified"))
        val ti = h.torrentFile() ?: return listOf(File(app.filesDir,"unverified"))
        val fs = ti.files()
        if (index !in 0 until fs.numFiles()) return listOf(File(app.filesDir,"unverified"))
        val f = abs(h, fs, index)
        val others = (0 until fs.numFiles()).any { it != index && !fs.padFileAt(it) && h.filePriority(it) != Priority.IGNORE }
        // A single-file action does not authorise deleting other skipped downloads.
        if (!others) return removeSelection(hash, true, f).left
        if (!pendingWipe(listOf(f))) return listOf(f)
        h.filePriority(index, Priority.IGNORE)
        reg[hash]?.let { if (it.completed) { it.seedDone = true; it.forceSeed = false; db.saveTorrent(it) } }
        if (!db.markGone(hash, index, why)) {
            events.value = "Could not save the file selection. Review the torrent before resuming."
            return listOf(f)
        }
        // markGone already replaced the move record. Removing that record here
        // would erase the deletion marker and allow the next bulk download.
        renamed[hash]?.remove(index)
        h.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
        PieceCache.forget(hash)
        val left = uk.jj.swarm.Store.wipe(app, listOf(f))
        if (f.exists() || !donePendingWipe(listOf(f))) return (left + f).distinct()
        return left
    }

    data class Imported(val copied: Int, val restarted: Int, val left: Int)

    /** Explicit copy-in. Rebuild the handle from metadata, never from external
     * resume paths, verified piece flags or old absolute rename overrides. */
    private val importing = java.util.concurrent.atomic.AtomicBoolean()
    fun importHeld(): Imported {
        if (!importing.compareAndSet(false, true)) return Imported(0, 0, held.size)
        val epoch = MediaPrivacy.generation
        fun active() = !MediaPrivacy.blocked && !stopping && epoch == MediaPrivacy.generation
        var count = 0
        var restarted = 0
        try {
            for (hash in held.toList()) {
                if (!active()) break
                val row = reg[hash] ?: continue
                var pending: File? = null
                try {
                    val record = File(resumeDir, "$hash.resume")
                    val previous = paramsFromResume(SecureFiles.read(app, record))
                    val ti = previous.torrentInfo
                    if (ti == null) {
                        // 1.9.4: a magnet that never got its file list. It has no files, so there is nothing to copy.
                        if (restartHeld(hash, row, previous, record, ::active)) restarted++
                        continue
                    }
                    putLinksBack(previous, File(resumeDir, "$hash.torrent"))
                    require(ti.infoHash().toHex() == hash || ti.infoHashes().best.toHex() == hash)
                    val moves = previous.swig().get_renamed_files().toMap().mapValues { (_, path) ->
                        if (File(path).isAbsolute) path else TransferStorage.child(File(previous.savePath), path).absolutePath
                    } + renamed[hash].orEmpty()
                    val gone = db.goneFiles(hash).keys
                    val dir = TransferStorage.snapshot(app, ti, File(previous.savePath), moves, gone, active = ::active)
                    pending = dir
                    val params = AddTorrentParams().apply {
                        torrentInfo = ti
                        infoHashes = ti.infoHashes()
                        savePath = dir.absolutePath
                        trackers = previous.trackers
                        trackerTiers = previous.trackerTiers
                        urlSeeds = previous.urlSeeds
                        filePriorities(previous.filePriorities())
                        flags = flags.and_(TorrentFlags.AUTO_MANAGED.inv()).or_(TorrentFlags.PAUSED)
                    }
                    protectFileSelection(params, pendingFiles[hash], gone)
                    check(TransferStorage.permits(app, params))
                    synchronized(held) {
                        check(active() && hash in held && reg[hash] === row)
                        row.userPaused = true
                        row.sorted = true
                        db.saveTorrent(row)
                        SecureFiles.write(app, record, AddTorrentParams.writeResumeDataBuf(params))
                        pending = null
                        db.clearMovedPaths(hash)
                        renamed.remove(hash)
                        submit(params)
                        held.remove(hash)
                        heldCount.value = held.size
                        count++
                    }
                } catch (_: Exception) {
                    pending?.let { TransferStorage.discard(app, it) }
                }
            }
        } finally { importing.set(false) }
        return Imported(count, restarted, held.size)
    }

    /** Sets a magnet up again from its saved link, in private storage. It stays paused until resumed. */
    private fun restartHeld(hash: String, row: TRow, previous: AddTorrentParams, record: File, active: () -> Boolean): Boolean {
        val saved = File(resumeDir, "$hash.magnet")
        val link = if (saved.isFile) SecureFiles.readText(app, saved) else Magnet.build(hash, row.name, previous.trackers)
        val params = AddTorrentParams.parseMagnetUri(link)
        require(params.infoHashes.best.toHex() == hash)
        params.savePath = baseDir().absolutePath
        params.trackers = (params.trackers + previous.trackers).distinct()
        params.flags = params.flags.and_(TorrentFlags.AUTO_MANAGED.inv()).or_(TorrentFlags.PAUSED)
        protectFileSelection(params, pendingFiles[hash], db.goneFiles(hash).keys)
        check(TransferStorage.permits(app, params))
        synchronized(held) {
            check(active() && hash in held && reg[hash] === row)
            row.userPaused = true
            db.saveTorrent(row)
            SecureFiles.write(app, record, AddTorrentParams.writeResumeDataBuf(params))
            db.clearMovedPaths(hash)
            renamed.remove(hash)
            submit(params)
            held.remove(hash)
            heldCount.value = held.size
        }
        return true
    }

    fun isPrivate(hash: String): Boolean = try { find(hash)?.savePath()?.let { uk.jj.swarm.Store.isPrivate(app, File(it)) } ?: false } catch (t: Throwable) { false }

    /**
     * Stop traffic and native writes before the private-root sweep. Mixed torrents lose
     * their resume record too, so they cannot fetch a deleted private file on restart.
     * No public file is removed. Ambiguous entries are removed from the queue without touching public files.
     */
    fun erasePrivate(ctx: Context): Boolean = runCatching {
        if (!Prefs.recoveryRequired) return false
        WebGate.onRecovery()
        val c = ctx.applicationContext
        val database = Db.get(c)
        val resume = File(c.filesDir, "resume")
        val moved = database.movedFiles().groupBy { it.first }
        val known = HashMap<String, String>()
        if (isStarted) {
            synchronized(routeLock) {
                if (sm.isRunning) {
                    sm.pause()
                    for (row in reg.values) find(row.hash)?.savePath()?.let { known[row.hash] = it }
                }
            }
            stopSession()
            if (sm.isRunning || inTick || peeking.isNotEmpty()) return false
        } else stopping = true
        ready.value = false
        torrents.value = emptyList()
        global.value = Global()
        val kept = HashSet<String>()
        val remove = ArrayList<String>()
        for (row in database.torrents()) {
            val h = row.hash
            if (!h.matches(Regex("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}"))) return false
            val path = known[h] ?: runCatching { File(resume, "$h.resume").takeIf { it.isFile }?.let {
                paramsFromResume(uk.jj.swarm.secure.SecureFiles.read(c, it)).savePath
            } }.getOrNull()
            // Unknown ownership: discard only the app's record, never touch public files.
            val private = path == null || !File(path).isAbsolute || uk.jj.swarm.Store.isPrivate(c, File(path)) ||
                moved[h].orEmpty().any { uk.jj.swarm.Store.isPrivate(c, File(it.third)) }
            if (private) remove += h else kept += h
        }
        // The caller verifies each private download directory after this. Clear the
        // encrypted queue, orphan resume data and session state, without replaying deletes.
        for (h in remove) {
            database.deleteTorrent(h)
            database.forgetOrigins(h)
            reg.remove(h)
            pendingFiles.remove(h)
            renamed.remove(h)
            PieceCache.forget(h)
            Notify.cancelDone(c, h)
        }
        if (database.torrents().any { it.hash !in kept }) return false
        if (resume.exists()) {
            for (f in checkNotNull(resume.listFiles())) {
                if (f.name.substringBefore('.') !in kept && !f.delete()) return false
            }
            if (checkNotNull(resume.listFiles()).any { it.name.substringBefore('.') !in kept }) return false
        }
        for (name in listOf("session.state", "pending-delete.txt")) {
            val f = File(c.filesDir, name)
            if (f.exists() && !f.delete()) return false
        }
        true
    }.getOrDefault(false)

    /** How many torrents and loose files are still in the private folder 1.1.3 and earlier used (visible to a computer over USB). */
    fun oldPrivateCount(): Int {
        val old = uk.jj.swarm.Store.oldPrivateRoot(app)?.takeIf { it.isDirectory } ?: return 0
        return old.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }.count { it.isFile && it.name != ".nomedia" && !it.name.endsWith(".parts") }
    }

    /** Old external transfers stay held until their own explicit copy-in. Only
     * untracked legacy files may be moved and verified here. */
    fun movePrivateInside(): Int {
        if (!ready.value || held.isNotEmpty() || importing.get()) return 0
        val old = Store.oldPrivateRoot(app)?.takeIf { it.isDirectory } ?: return 0
        val root = baseDir()
        var count = 0
        val epoch = MediaPrivacy.generation
        for (f in old.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }) {
            if (MediaPrivacy.blocked || epoch != MediaPrivacy.generation || stopping) break
            if (f.name == ".nomedia" || f.name.endsWith(".parts") ||
                !java.nio.file.Files.isRegularFile(f.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue
            val dest = TransferStorage.child(root, f.relativeTo(old).path)
            val to = Store.freeName(checkNotNull(dest.parentFile), dest.name)
            if (TransferStorage.privatePath(app, to) && Store.moveLoose(app, f, to)) {
                Store.pruneEmpty(app, f.parentFile)
                count++
            }
        }
        return count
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
        if (!::app.isInitialized) return
        BackgroundTransfers.stop(app)
        // The process is killed straight after, so the native session is not torn down first: progress is already saved.
        stopSession(closeNative = false)
        try { TorrentService.sync(app, false); app.stopService(Intent(app, TorrentService::class.java)); Notify.cancelProgress(app) } catch (t: Throwable) { }
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    // ------------------------------------------------------------------ actions

    fun pause(hash: String) { val r = reg[hash] ?: return; r.userPaused = true; db.saveTorrent(r) }

    fun resume(hash: String) {
        if (hash in held) {
            uk.jj.swarm.Ui.say("Review older downloads in Settings before resuming.")
            return
        }
        val r = reg[hash] ?: return
        r.userPaused = false
        if (r.completed && r.seedDone) { r.seedDone = false; r.forceSeed = true }
        db.saveTorrent(r)
        find(hash)?.let { try { it.swig().clear_error() } catch (t: Throwable) { } }
        hadWork = true
        TorrentService.sync(app, true)
    }

    fun pauseAll() { for (r in reg.values) if (!r.completed) { r.userPaused = true; db.saveTorrent(r) } }
    fun resumeAll() { for (r in reg.values) if (r.userPaused && r.hash !in held) { r.userPaused = false; db.saveTorrent(r) }; TorrentService.sync(app, true) }

    /** What a delete did: how many downloaded files it deleted, and any it could not delete. */
    data class Removed(val files: Int, val left: List<File>)

    /**
     * Removes a torrent. With [deleteFiles], remove its managed files and report unverified cleanup for the files (wherever
     * they are, the gallery included), the half-finished pieces file, their entries and thumbnails in the phone's media
     * list, Swarm's play positions for them, its "Download complete" notification, and the folders they leave empty.
     * Runs to the end before it returns, so the caller can say what happened. Call it off the main thread.
     */
    fun remove(hash: String, deleteFiles: Boolean): Removed = removeSelection(hash, deleteFiles, null)

    private fun removeSelection(hash: String, deleteFiles: Boolean, single: File?): Removed {
        synchronized(held) {
            if (hash in held) {
                // No removal of unchecked legacy data through stale save paths.
                if (deleteFiles) return Removed(0, listOf(File(app.filesDir, "older downloads")))
                held.remove(hash)
                heldCount.value = held.size
            }
        }
        // When Swarm has just opened, torrents are still being put back into the session in the background. Wait for
        // this one (up to 15 seconds) so its files can be found, rather than taking it off the list and leaving them.
        var h = find(hash)
        var waited = 0
        while (h == null && hash in restoring && waited < 150 && !stopping) { Thread.sleep(100); waited++; h = find(hash) }
        // If it still isn't in the session (it failed to load), its files are found from what Swarm saved for it.
        val fromSession = if (deleteFiles && h != null) allFiles(hash) else emptyList()
        val saved = if (h == null || (deleteFiles && fromSession.isEmpty())) savedLayout(hash) else null
        val files = if (!deleteFiles) emptyList() else if (single != null) listOf(single) else fromSession.ifEmpty { saved?.files ?: emptyList() }
        val save = (try { h?.savePath() } catch (t: Throwable) { null }) ?: saved?.save
        if (h == null && hash in restoring) goneWhileLoading[hash] = deleteFiles
        val parts = if (deleteFiles && save != null) {
            val ids = listOfNotNull(hash, runCatching { h?.infoHash()?.toHex() }.getOrNull()).distinct()
            ids.map { File(save, ".$it.parts") }
        } else emptyList()
        val existed = files.count { it.exists() }
        // Written down first, so if Swarm is closed part-way the rest is deleted the next time it opens.
        val targets = (files + parts).distinct()
        val failures = linkedSetOf<File>()
        val status = File(app.filesDir, "download records")
        if (deleteFiles && files.isEmpty() && reg[hash]?.completed == true) failures += status
        if (deleteFiles && !pendingWipe(targets)) return Removed(0, listOf(status))
        reg.remove(hash)
        if (!db.deleteTorrent(hash)) failures += status
        perTorrentHistory.remove(hash); PieceCache.forget(hash); pendingFiles.remove(hash); db.forgetOrigins(hash); renamed.remove(hash)
        Notify.cancelDone(app, hash)
        // The app owns the erasure sequence. A native DELETE_FILES request can
        // unlink the sparse marker before the per-file key has been destroyed.
        if (h != null) {
            try {
                h.unsetFlags(TorrentFlags.AUTO_MANAGED)
                h.pause()
                sm.remove(h)
                var waits = 0
                while (h.isValid && waits++ < 100) Thread.sleep(50)
                if (h.isValid) failures += status
            } catch (_: Throwable) { failures += status }
        }
        for (ext in listOf("resume", "magnet", "torrent", "only")) {
            val record = File(resumeDir, "$hash.$ext")
            if (record.exists() && (!record.delete() || record.exists())) failures += status
        }
        if (deleteFiles) {
            val left = try { uk.jj.swarm.Store.wipe(app, targets) }
                catch (_: Throwable) { targets.ifEmpty { listOf(status) } }
            failures.addAll(left)
            if (!donePendingWipe(targets.filter { !it.exists() })) failures += status
        }
        db.tidy()
        return Removed(existed, failures.toList())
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
            val gone = db.goneFiles(hash)
            fun at(dir: String) = (0 until fs.numFiles()).filter { !fs.padFileAt(it) && it !in gone }.map { i -> moved?.get(i)?.let { File(it) } ?: fs.filePath(i).let { p -> if (p.startsWith("/")) File(p) else File(dir, p) } }
            // Without saved progress the folder isn't recorded: try the download folder and its sorted folder, and take
            // whichever holds the files.
            val dirs = if (!save.isNullOrBlank()) listOf(save!!) else listOf(baseDir().absolutePath, File(baseDir(), folderFor(ti!!)).absolutePath)
            val best = dirs.maxByOrNull { d -> at(d).count { it.exists() } }!!
            Layout(at(best), best)
        }
    } catch (t: Throwable) { Log.w(TAG, "savedLayout", t); null }

    /** Files a delete is working on, kept until it has finished, so a delete cut short by Swarm closing is finished later. */
    private fun pendingFile() = File(app.filesDir, "pending-delete.txt")

    @Synchronized private fun pendingWipe(files: List<File>): Boolean =
        files.isEmpty() || runCatching { PendingDelete(app, pendingFile()).remember(files) }.getOrDefault(false)

    @Synchronized private fun donePendingWipe(files: List<File>): Boolean =
        runCatching { PendingDelete(app, pendingFile()).completed(files) }.getOrDefault(false)

    /** Preserve every file and part store still owned by a registered torrent.
     * Defer unclaimed receipts if any active layout cannot be determined. */
    @Synchronized private fun finishPendingWipe() {
        val journal = pendingFile()
        if (!journal.exists()) return
        val complete = runCatching {
            val keep = hashSetOf<String>()
            var uncertain = false
            for (hash in reg.keys) {
                val layout = savedLayout(hash)
                if (layout == null || layout.files.isEmpty()) uncertain = true
                layout?.files?.forEach { file -> keep += file.absolutePath; keep += file.canonicalPath }
                layout?.save?.let { save -> keep += File(save, ".$hash.parts").absolutePath }
                renamed[hash]?.values?.forEach { keep += it }
            }
            val parts = reg.keys.flatMap { listOf(".$it.parts", ".${it.take(40)}.parts") }.toSet()
            PendingDelete(app, journal).finish(keep, uncertain, parts)
        }.getOrDefault(false)
        if (!complete) events.value = "Some cleanup could not be verified. Review downloads and shared folders."
        db.tidy()
    }

    /** The link to give to other people or keep in a backup. It never holds a private tracker's key. */
    fun shareLink(hash: String): Magnet.Shared {
        val plain = Magnet.Shared(Magnet.build(hash, reg[hash]?.name), false)
        return try {
            val h = find(hash) ?: return plain
            Magnet.shareable(h.makeMagnetUri(), h.torrentFile()?.isPrivate == true)
        } catch (t: Throwable) { plain }
    }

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
            val p = if (i in gone) 0 else prios.getOrNull(i)?.swig()?.toInt() ?: 4
            TFile(i, fs.filePath(i), fs.fileSize(i), prog.getOrElse(i) { 0 }, p, gone[i])
        }
    }

    fun setFilePriority(hash: String, index: Int, wanted: Boolean, high: Boolean = false) {
        val h = find(hash) ?: return
        h.filePriority(index, if (!wanted) Priority.IGNORE else if (high) Priority.TOP_PRIORITY else Priority.DEFAULT)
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
        for (i in db.goneFiles(hash).keys) if (i in next.indices) next[i] = Priority.IGNORE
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
        if (index in db.goneFiles(hash)) return null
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
            val gone = db.goneFiles(row.hash)
            for (i in 0 until fs.numFiles()) {
                if (i in gone) continue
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
        if (!networkAllowed()) return null
        demandUntil = System.currentTimeMillis() + (seconds + 2) * 1000L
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
            synchronized(peeking) {
                if (reg.containsKey(hash)) return find(hash)?.let { read(it) }
                if (!peeking.add(hash)) return null
            }
            try {
                // A metadata preview is never allowed to download payload.
                p.savePath = File(app.cacheDir, "meta").apply { mkdirs() }.absolutePath
                p.urlSeeds = emptyList()
                p.flags = p.flags.and_(TorrentFlags.AUTO_MANAGED.inv()).and_(TorrentFlags.PAUSED.inv()).or_(TorrentFlags.UPLOAD_MODE).or_(TorrentFlags.DEFAULT_DONT_DOWNLOAD)
                if (Blocklist.rules == 0) p.flags = p.flags.and_(TorrentFlags.APPLY_IP_FILTER.inv())
                synchronized(peeking) {
                    if (reg.containsKey(hash)) return find(hash)?.let { read(it) }
                    check(File(p.savePath).canonicalFile == File(app.cacheDir.canonicalFile, "meta"))
                    check(p.swig().get_renamed_files().isEmpty())
                    handle().asyncAddTorrent(p)
                }
                val end = System.currentTimeMillis() + seconds * 1000L
                var out: Meta? = null
                while (System.currentTimeMillis() < end && !stopping) {
                    Thread.sleep(250)
                    val h = sm.find(sha) ?: continue
                    if (!h.isValid) continue
                    if (h.status().hasMetadata()) { out = read(h); break }
                }
                // Never remove a torrent the user added in the meantime.
                synchronized(peeking) {
                    if (!stopping && !reg.containsKey(hash)) sm.find(sha)?.let { if (it.isValid) sm.remove(it) }
                }
                out
            } finally { peeking.remove(hash) }
        } catch (t: Throwable) { Log.w(TAG, "peek", t); null }
    }

    fun dhtPeers(hash: String, seconds: Int): Int {
        if (!networkAllowed()) return -1
        demandUntil = System.currentTimeMillis() + (seconds + 2) * 1000L
        gate()
        return try { if (networkAllowed()) sm.dhtGetPeers(Sha1Hash.parseHex(hash), seconds).size else -1 } catch (t: Throwable) { -1 }
    }

    /** Create and seed an encrypted private snapshot. Never place metadata next to the source. */
    fun create(src: File, trackers: List<String>, privateFlag: Boolean, comment: String): String? {
        val epoch = MediaPrivacy.generation
        fun active() = !stopping && !MediaPrivacy.blocked && epoch == MediaPrivacy.generation
        var staging: File? = null
        var id: String? = null
        try {
            require(active() && SharedStorage.shared(src))
            require(src.walkTopDown().onEnter { check(SharedStorage.shared(it)); true }
                .onFail { _, e -> throw e }.all { SharedStorage.shared(it) && (it.isFile || it.isDirectory) })
            val b = TorrentBuilder().path(src).creator("Swarm Pro").comment(comment).setPrivate(privateFlag)
            trackers.forEachIndexed { i, t -> b.addTracker(t, i) }
            val bytes = b.generate().entry().bencode()
            val ti = TorrentInfo.bdecode(bytes)
            val hash = ti.infoHash().toHex()
            if (has(hash)) return null
            id = hash
            val privateDir = TransferStorage.snapshot(app, ti, checkNotNull(src.parentFile), emptyMap(), emptySet(), src, ::active)
            staging = privateDir
            if (!active() || addTorrentBytes(bytes, "Created", privateDir) == null) return null
            staging = null
            return Magnet.shareable(Magnet.build(hash, src.name, trackers), privateFlag).link
        } catch (_: Exception) { return null }
        finally {
            staging?.let { if (id == null || !has(id)) TransferStorage.discard(app, it) }
        }
    }

    fun copyCreatedTorrent(magnet: String): File? = runCatching {
        val hash = checkNotNull(Magnet.hash(magnet))
        val row = checkNotNull(reg[hash])
        check(row.source == "Created" && !MediaPrivacy.blocked)
        val bytes = SecureFiles.read(app, File(resumeDir, "$hash.torrent"))
        try {
            val name = row.name.take(100).replace('/', '_') + ".torrent"
            uk.jj.swarm.SafeExport.write(app, Store.galleryDir(name), name, bytes.size.toLong()) { it.write(bytes) }
        } finally { bytes.fill(0) }
    }.getOrNull()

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

    fun clear(ctx: Context) { file(ctx).delete(); rules = 0; try { HomeNetwork.use(HomeNetwork.filter()) } catch (t: Throwable) { }; Engine.refilter() }

    fun applyCached(ctx: Context): Int {
        val f = file(ctx); if (!f.exists()) return 0
        val filter = HomeNetwork.filter(); var n = 0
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
        HomeNetwork.use(filter)
        rules = n
        Engine.refilter()
        return n
    }

    private fun norm(ip: String) = ip.split('.').joinToString(".") { it.toInt().toString() }
}
