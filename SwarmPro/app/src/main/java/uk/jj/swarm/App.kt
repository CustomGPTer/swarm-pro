// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uk.jj.swarm.engine.Crawler
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.Notify
import uk.jj.swarm.play.PlayerActivity
import uk.jj.swarm.search.Hit
import uk.jj.swarm.search.Http
import uk.jj.swarm.search.Rss
import uk.jj.swarm.search.Safety
import uk.jj.swarm.search.Search
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.TimeUnit

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        if (!uk.jj.swarm.secure.SecurePrefs.recoveryRequired) {
            try { uk.jj.swarm.secure.PrivateDisk.init(this) }
            catch (_: Throwable) { uk.jj.swarm.secure.SecurePrefs.requireRecovery() }
        }
        Notify.channels(this)
        if (!uk.jj.swarm.secure.SecurePrefs.recoveryRequired) AppLock.init(this)
        val watcher = kotlinx.coroutines.CoroutineScope(Dispatchers.Default)
        watcher.launch {
            uk.jj.swarm.secure.SecurePrefs.recovery.collect { if (it) {
                uk.jj.swarm.engine.WebGate.onRecovery()
                PrivacyHooks.onLock()
                stopService(Intent(this@App, uk.jj.swarm.engine.TorrentService::class.java))
            } }
        }
        if (Prefs.recoveryRequired) return
        // A new installation must not claim an older, similarly named folder.
        if (!Prefs.onboarded) Prefs.setBQuiet("folderReview193", true)
        startAfterSetup()
    }

    private var started = false
    @Synchronized internal fun startAfterSetup() {
        if (started || Prefs.recoveryRequired || Prefs.lockSetupRequired || !Prefs.onboarded) return
        started = true
        // 1.7: web look-ups follow the VPN guard and the SOCKS5 proxy, like the torrent engine.
        uk.jj.swarm.engine.WebGate.init(this)
        Thread { try { if (!SafeExport.recover(this)) Ui.say("Some temporary Gallery files still need cleanup. Check the export folder.")
            if (!Prefs.getB("folderReview193", false)) {
                val report = SharedStorage.review(this, clean = true)
                if (report.occupied > 0) Ui.say("Shared folders contain existing items. Review shared storage in Settings.")
                if (!report.unknown) Prefs.setBQuiet("folderReview193", true)
            }
        } catch (_: Exception) { } }.start()
        if (!Prefs.getB("diagnostics18",false)) {
            val f = File(filesDir,"crash.txt")
            if (!f.exists() || f.delete()) Prefs.setBQuiet("diagnostics18",true)
        }
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                // Exclude exception messages, paths, URLs, request data and thread names.
                val frames = e.stackTrace.filter { it.className.startsWith("uk.jj.swarm.") }.take(18)
                File(filesDir, "crash.txt").writeText("Swarm Pro ${BuildConfig.VERSION_NAME} · ${java.util.Date()}\n${e.javaClass.simpleName}\n" +
                    frames.joinToString("\n") { "${it.className}.${it.methodName} (${it.lineNumber})" })
            } catch (x: Throwable) { }
            prev?.uncaughtException(t, e)
        }
        // Swarm Pro 1.2.2: WebView's page cache and visited-links list can hold search words and sites visited. They are
        // cleared when the browser closes; this catches any left behind if Android closed Swarm Pro first.
        Thread {
            try { File(cacheDir, "WebView").deleteRecursively() } catch (e: Exception) { }
            try { File(applicationInfo.dataDir, "app_webview/Default/Visited Links").delete() } catch (e: Exception) { }
            // 1.9.7: cover pictures that the all-formats player saved before this version.
            uk.jj.swarm.play.CoverCache.sweep(this)
        }.start()
        Workers.schedule(this)
        // 1.0 had a daily GitHub source-list refresh; that list is gone, so make sure its job is too.
        try { androidx.work.WorkManager.getInstance(this).cancelUniqueWork("sourcelist") } catch (e: Exception) { }
        // Labels the DHT index with types for the filters (and translates it, when switched on), in the background.
        if (uk.jj.swarm.engine.BackgroundTransfers.allowed()) Translator.kickIndex(this)
    }
}

/**
 * A picture Swarm Pro can show inside itself: a file on the phone (with the torrent it belongs to, when it has one,
 * so an unfinished one can say how far along it is), or one sealed in the vault (decrypted in memory only).
 */
data class Pic(val file: File?, val item: uk.jj.swarm.secure.Vault.Item?, val hash: String? = null, val index: Int = -1) {
    val name: String get() = file?.name ?: item?.name ?: ""
    /** Names it for the in-memory previews: the vault item, or the file with its size and time (so a changed file is new). */
    val key: String get() = item?.let { "vault:" + it.id } ?: file?.let { it.absolutePath + ":" + it.length() + ":" + it.lastModified() } ?: ""
}

/** Pictures to show inside Swarm Pro (1.5: swipe between them), starting at [start]. */
data class ImageToView(val pics: List<Pic>, val start: Int = 0) {
    constructor(file: File?, item: uk.jj.swarm.secure.Vault.Item?) : this(listOf(Pic(file, item)), 0)
}

/** Small pieces of UI state shared between screens. */
object Ui {
    // These closures belong to the current unlocked session and must never enter saved state.
    val pendingExport = MutableStateFlow<(() -> Unit)?>(null)
    fun requestExport(action: () -> Unit) {
        if (Prefs.recoveryRequired || AppLock.locked.value) return
        if (Prefs.lockOn) pendingExport.compareAndSet(null, action) else action()
    }
    val message = MutableStateFlow<String?>(null)     // shown once as a snackbar
    val tab = MutableStateFlow(0)                     // bottom tab: 0 Torrents, 1 Search, 2 DHT, 3 Video, 4 Music
    val openHash = MutableStateFlow<String?>(null)    // torrent to open from a notification
    val go = MutableStateFlow<String?>(null)          // screen to open ("back" goes back)
    @Volatile var helpTopic: String? = null           // help topic to open first, or null for the list
    @Volatile var browserUrl: String? = null          // page the browser should open next, instead of its start page
    @Volatile var hit: Hit? = null                    // search result being viewed
    val viewImage = MutableStateFlow<ImageToView?>(null)   // Swarm Pro 1.2: a picture shown inside Swarm Pro (private or sealed)
    val sealNotice = MutableStateFlow(false)          // Swarm Pro 1.6: the one-time "your download is in the vault" notice
    @Volatile var hitEnglish: String? = null          // its English title, when it has been translated
    fun say(s: String) { message.value = s }
    @Volatile var messageOpens: String? = null        // torrent the current message's View button opens
    /** A message with a View button that opens that torrent. */
    fun say(s: String, opens: String?) { messageOpens = opens; message.value = s }

    /**
     * Swarm Pro 1.3 security: a torrent sent by another app or a web page waits here until you say Add, so nothing
     * can start a download behind your back (or while Swarm Pro is locked).
     */
    data class Incoming(val text: String?, val uri: android.net.Uri?, val label: String, val originHost: String? = null) {
        fun describe(): String {
            val t = text?.trim()
            val what = when {
                uri != null -> "A .torrent file" + (uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
                t == null -> ""
                t.contains("magnet:", true) -> {
                    val m = Regex("magnet:\\?[^\\s\"'<>]+", RegexOption.IGNORE_CASE).find(t)?.value ?: t
                    val dn = Regex("[?&]dn=([^&]+)").find(m)?.groupValues?.get(1)?.let { try { java.net.URLDecoder.decode(it, "UTF-8") } catch (e: Exception) { it } }
                    dn ?: ("Magnet link " + (Magnet.hash(m) ?: m.take(80)))
                }
                t.startsWith("http", true) -> try { val u = android.net.Uri.parse(t); "A .torrent file from " + (u.host ?: t.take(80)) } catch (e: Exception) { t.take(120) }
                else -> t.take(200)
            }
            return what.take(300)
        }
    }
    val incoming = MutableStateFlow<Incoming?>(null)
}

object Actions {
    /** Adds whatever the user gave us: a magnet link, a bare info-hash, or a web address of a .torrent file. */
    suspend fun addAny(ctx: Context, input: String, source: String = ""): String = withContext(Dispatchers.IO) {
        val text = input.trim()
        Engine.start(ctx)
        waitReady()
        val magnet = Regex("magnet:\\?[^\\s\"'<>]+", RegexOption.IGNORE_CASE).find(text)?.value
        when {
            magnet != null -> if (Engine.addMagnet(magnet, source) != null) Engine.addedNote() else "That magnet link is not valid"
            Magnet.isHash(text) -> if (Engine.addMagnet(Magnet.build(text.lowercase(), null), source) != null) Engine.addedNote() else "That hash is not valid"
            text.startsWith("http://", true) || text.startsWith("https://", true) -> {
                val (m, bytes) = Http.resolve(text)
                when {
                    m != null -> if (Engine.addMagnet(m, source) != null) Engine.addedNote() else "That magnet link is not valid"
                    bytes != null -> if (Engine.addTorrentBytes(bytes, source) != null) Engine.addedNote() else "That is not a valid .torrent file"
                    // The .torrent file couldn't be fetched (mirrors like itorrents.org are often blocked), but its address holds the info-hash.
                    else -> uk.jj.swarm.search.SiteReader.hashInUrl(text)?.let { hash ->
                        if (Engine.addMagnet(Magnet.build(hash, null), source) != null) Engine.addedNote() else null
                    } ?: "No torrent found at that address"
                }
            }
            else -> "Paste a magnet link, an info-hash, or the address of a .torrent file"
        }
    }

    suspend fun addUri(ctx: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        // Swarm Pro 1.3 security: never read Swarm Pro's own private files because another app named them.
        if (uri.scheme == "file") {
            val p = try { File(uri.path ?: "").canonicalPath } catch (e: Exception) { "" }
            val own = listOfNotNull(ctx.applicationInfo.dataDir, ctx.filesDir.parentFile?.canonicalPath, Store.legacyFiles(ctx)?.parentFile?.canonicalPath)
            if (p.isEmpty() || own.any { p.startsWith(it) }) return@withContext "Could not read that file"
        }
        Engine.start(ctx); waitReady()
        try {
            // A real .torrent file is small: anything over 20 MB is refused rather than filling the phone's memory.
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { uk.jj.swarm.search.Http.readUpTo(it, uk.jj.swarm.search.Http.MAX_TORRENT) } ?: return@withContext "Could not read that file"
            if (Engine.addTorrentBytes(bytes, "File") != null) Engine.addedNote() else "That is not a valid .torrent file"
        } catch (e: Exception) { "Could not read that file" }
    }

    /** Prefers the .torrent file when a source offers one (it carries web seeds and trackers), otherwise the magnet. */
    /** Adds a result and says how it went, with a View button when it is in Torrents. */
    suspend fun addHitAndSay(ctx: Context, h: Hit, only: Set<String>? = null): String {
        val m = addHit(ctx, h, only)
        if (m.startsWith("Added") || m.startsWith("Already")) Ui.say(m, lastAdded) else Ui.say(m)
        return m
    }

    /** Info-hash of the torrent the last addHit added (or found already added). */
    @Volatile var lastAdded: String? = null

    suspend fun addHit(ctx: Context, h: Hit, only: Set<String>? = null): String = withContext(Dispatchers.IO) {
        Engine.start(ctx); waitReady()
        if (!Engine.ready.value) return@withContext "The torrent engine is still starting. Try again in a moment."
        val hash = h.hash ?: h.magnet?.let { Magnet.hash(it) } ?: h.torrentUrl?.let { uk.jj.swarm.search.SiteReader.hashInUrl(it) }
        if (hash != null && Engine.has(hash)) { lastAdded = hash; return@withContext "Already in Torrents" }
        // With the info-hash known, a magnet link starts straight away: no waiting on a site that may be slow or blocked.
        if (hash != null) {
            val mg = h.magnet ?: Magnet.build(hash, h.title)
            if (Engine.addMagnet(mg, h.source, only, allowPublicTrackers = h.publicLookup) != null) { lastAdded = hash; return@withContext Engine.addedNote() }
        }
        if (h.pageOnly) {
            // The listing gave no download link, so look on the result's own page. If the page only shows its
            // link after a tap, open it in Swarm's browser, which picks the link up when the user taps it.
            Ui.say("Getting the download link from ${h.source}…")
            val full = try { uk.jj.swarm.search.SiteProvider.resolve(ctx, h) } catch (e: Exception) { null }
            if (full != null && !full.pageOnly) return@withContext addHit(ctx, full, only)
            Ui.browserUrl = h.page
            Ui.go.value = "browser"
            return@withContext "Tap the page's own download or magnet link and Swarm Pro will pick it up"
        }
        if (h.torrentUrl != null) {
            Ui.say("Getting the download link from ${h.source}…")
            val (m, bytes) = Http.resolve(h.torrentUrl)
            if (bytes != null) Engine.addTorrentBytes(bytes, h.source, only = only, allowPublicTrackers = h.publicLookup)?.let { lastAdded = it; return@withContext Engine.addedNote() }
            if (m != null) Engine.addMagnet(m, h.source, only, allowPublicTrackers = h.publicLookup)?.let { lastAdded = it; return@withContext Engine.addedNote() }
            // The .torrent link didn't work (sites like this are often blocked): try the result's own page for a magnet link.
            if (h.page != null) {
                val full = try { uk.jj.swarm.search.SiteProvider.resolve(ctx, h.copy(magnet = null, torrentUrl = null, hash = null)) } catch (e: Exception) { null }
                if (full != null && (full.magnet != null || full.hash != null)) return@withContext addHit(ctx, full.copy(torrentUrl = null), only)
                Ui.browserUrl = h.page
                Ui.go.value = "browser"
                return@withContext "The download link didn't work on this connection. Tap the magnet link on the page and Swarm Pro will pick it up."
            }
        }
        "Could not get a download link from this source"
    }

    private suspend fun waitReady() { var n = 0; while (!Engine.ready.value && n++ < 100) delay(100) }

    fun copy(ctx: Context, text: String, label: String = "Copied") {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Swarm", text).apply {
            description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        })
        Ui.say(label)
    }

    /** Says why a link has fewer trackers than the torrent does. */
    const val KEY_NOTE = "Your private tracker key was left out. Others need to download this torrent from the tracker's own site."

    fun shareLinks(ctx: Context, hashes: List<String>) {
        val links = hashes.map(Engine::shareLink)
        share(ctx, links.joinToString("\n\n") { it.link })
        if (links.any { it.trimmed }) Toast.makeText(ctx, KEY_NOTE, Toast.LENGTH_LONG).show()
    }

    fun copyLink(ctx: Context, hash: String) {
        val s = Engine.shareLink(hash)
        copy(ctx, s.link, if (s.trimmed) "Magnet link copied. $KEY_NOTE" else "Magnet link copied")
    }

    fun share(ctx: Context, text: String) = Ui.requestExport {
        try { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
    }

    fun clipboardMagnet(ctx: Context): String? = try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim()
        t?.takeIf { it.startsWith("magnet:", true) || Magnet.isHash(it) || (it.startsWith("http", true) && it.substringBefore('?').endsWith(".torrent", true)) }
    } catch (e: Exception) { null }

    /** Opens a downloaded file: built-in player for video, music player for audio, otherwise another app. */
    fun open(ctx: Context, file: File, hash: String? = null, index: Int = -1) {
        when {
            Safety.refuseOpen(file.name) && Prefs.safety -> Ui.say("Swarm Pro won't open .${Kind.ext(file.name)} files. Program files from torrents are a common way to get malware.")
            Kind.isVideo(file.name) -> PlayerActivity.start(ctx, file, file.name, hash, index)
            !file.exists() -> Ui.say("This file has not downloaded yet")
            Kind.isAudio(file.name) -> uk.jj.swarm.play.Music.play(ctx, listOf(uk.jj.swarm.play.Track(file.nameWithoutExtension, "", "", file.absolutePath, 0)), 0)
            Kind.ext(file.name) in Kind.IMAGE -> Ui.viewImage.value = ImageToView(file, null)
            else -> openExternal(ctx, file)
        }
    }

    /** Swarm Pro 1.2: private downloads open only inside Swarm Pro. Says so, and returns true, for one. */
    fun refusePrivate(ctx: Context, file: File): Boolean {
        if (!Store.isPrivate(ctx, file)) return false
        Ui.say("Private files open only inside Swarm Pro. Use Copy out or Move out to put it in your gallery first.")
        return true
    }

    /** Shares a downloaded file with another app, without it ever going into the gallery. Not for private files. */
    fun shareFile(ctx: Context, file: File) = Ui.requestExport {
        if (refusePrivate(ctx, file)) return@requestExport
        try {
            val uri = FileProvider.getUriForFile(ctx, BuildConfig.APPLICATION_ID + ".files", file)
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(Kind.ext(file.name)) ?: "*/*"
            ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { Toast.makeText(ctx, "Could not share this file", Toast.LENGTH_SHORT).show() }
    }

    fun openExternal(ctx: Context, file: File) {
        if (refusePrivate(ctx, file)) return
        try {
            val uri = FileProvider.getUriForFile(ctx, BuildConfig.APPLICATION_ID + ".files", file)
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(Kind.ext(file.name)) ?: "*/*"
            ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Open with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { Toast.makeText(ctx, "No app can open this file", Toast.LENGTH_SHORT).show() }
    }

    // ---- export / import (torrent list, sources, feeds, watchlist, settings)

    /** Settings never put in a backup file, nor taken from one: the lock, the proxy password and running counters. */
    val BACKUP_SKIP = setOf("lockOn", "lockHash", "lockSalt", "lockLen", "lockType", "lockBio", "bioAsked12", "proxyPass", "vpnHold", "healthAt", "capUsed", "capMonth", "altNow", "disguise", "vpnUser", "vpnHoldWait", "ipSeen_wifi", "ipSeen_cell", "ipSeen_eth")

    fun exportJson(ctx: Context): String {
        val db = Db.get(ctx)
        val o = JSONObject()
        o.put("app", "Swarm Pro"); o.put("version", 2)
        // Swarm Pro: never put the app-lock PIN, the proxy password or the running counters in a backup file.
        val skip = BACKUP_SKIP
        o.put("settings", JSONObject(Prefs.all().filterKeys { it in Prefs.RESTORABLE && it !in skip }))
        // 1.9.4: without any private tracker's key. Private torrents are added again from their .torrent files.
        o.put("torrents", JSONArray(Engine.registry().map { Engine.shareLink(it.hash).link }))
        o.put("sources", JSONArray(db.sources().map { JSONObject().put("type", it.type).put("name", it.name).put("url", it.url).put("apikey", it.apikey).put("enabled", it.enabled) }))
        o.put("feeds", JSONArray(db.feeds().map { JSONObject().put("name", it.name).put("url", it.url).put("filter", it.filter).put("auto", it.auto) }))
        o.put("watch", JSONArray(db.watches().map { JSONObject().put("query", it.query).put("filters", if (it.filter.isEmpty) "" else it.filter.toJson()) }))
        return o.toString(2)
    }

    fun importJson(ctx: Context, json: String, legacy: Boolean = false): String {
        return try {
            val o = JSONObject(json)
            if (o.optString("app") != "Swarm Pro" && o.optString("app") != "Swarm") return "That is not a Swarm or Swarm Pro backup file"
            if (Prefs.recoveryRequired || AppLock.locked.value) return "Unlock Swarm Pro before restoring."
            if (o.optInt("version",1) != (if (legacy) 1 else 2)) return "Unsupported backup version."
            fun stillOpen() = !AppLock.locked.value && !Prefs.recoveryRequired
            val session = uk.jj.swarm.secure.Keyring.epoch
            fun requireSession() { check(stillOpen() && session == uk.jj.swarm.secure.Keyring.epoch) }
            val db = Db.get(ctx)
            var skipped = 0
            requireSession()
            val skipIn = BACKUP_SKIP
            o.optJSONObject("settings")?.let { s -> Prefs.importAll(s.keys().asSequence().filter { it in Prefs.RESTORABLE && it !in skipIn }.associateWith { k -> s.get(k) }) }
            val have = db.sources().map { it.url }.toSet()
            o.optJSONArray("sources")?.let { a -> for (i in 0 until a.length()) {
                requireSession()
                val s = a.getJSONObject(i)
                val url = s.getString("url")
                if (!uk.jj.swarm.search.WebPolicy.secureUrl(url)) { skipped++; continue }
                if (url !in have) db.addSource(s.getString("type"), s.getString("name"), url, s.optString("apikey"), !legacy && s.optBoolean("enabled",false))
            } }
            val feeds = db.feeds().map { it.url }.toSet()
            o.optJSONArray("feeds")?.let { a -> for (i in 0 until a.length()) {
                requireSession()
                val s = a.getJSONObject(i)
                val url = s.getString("url")
                if (!uk.jj.swarm.search.WebPolicy.secureUrl(url) || legacy) { skipped++; continue }
                if (url !in feeds) db.addFeed(s.getString("name"), url, s.optString("filter"), s.optBoolean("auto"))
            } }
            val w = db.watches().map { it.query }.toSet()
            o.optJSONArray("watch")?.let { a ->
                for (i in 0 until a.length()) {
                    // Exports before 1.5 hold just the words; later ones also hold the filters.
                    requireSession()
                    val item = a.opt(i)
                    val q = if (item is JSONObject) item.optString("query") else a.getString(i)
                    val f = if (item is JSONObject) Filter.fromJson(item.optString("filters")) else Filter()
                    if (q.isNotBlank() && q !in w) db.addWatch(q, f)
                }
            }
            var n = 0
            if (!legacy) o.optJSONArray("torrents")?.let { a -> for (i in 0 until a.length()) {
                requireSession()
                if (Engine.addMagnet(a.getString(i), "Import", allowPublicTrackers = false) != null) n++
            } }
            "Imported. $n torrents added." + if (skipped > 0) " Skipped $skipped unsupported or unencrypted sources or feeds." else ""
        } catch (e: Exception) { "Could not read that file" }
    }
}

/** Looks at the latest GitHub release and tells the user when a newer version is there to download. */
object Updater {
    val available = MutableStateFlow<Pair<String, String>?>(null)   // version to download address

    fun newer(latest: String, current: String): Boolean {
        val a = latest.trim().trimStart('v', 'V').split('.', '-').map { it.toIntOrNull() ?: 0 }
        val b = current.trim().trimStart('v', 'V').split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) { val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }; if (x != y) return x > y }
        return false
    }

    /** Reads the signed TorusApps catalogue (at most every 12 hours unless [force]). Sets [available] to version and page. */
    suspend fun check(force: Boolean = false) = withContext(Dispatchers.IO) {
        val last = Prefs.getS("updateChecked", "0").toLongOrNull() ?: 0
        if (uk.jj.swarm.engine.WebGate.reason()!=null || Prefs.recoveryRequired) return@withContext
        if (!force && System.currentTimeMillis() - last < 12 * 3600_000L) return@withContext
        Prefs.setS("updateChecked", System.currentTimeMillis().toString())
        val v = TorusLinks.latestVersionNow() ?: return@withContext
        available.value = if (newer(v, BuildConfig.VERSION_NAME)) v to TorusLinks.PAGE else null
    }
}

object Workers {
    fun schedule(ctx: Context) {
        try {
            val wm = WorkManager.getInstance(ctx)
            wm.enqueueUniquePeriodicWork("watch", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<WatchWorker>(1, TimeUnit.HOURS).setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
            wm.enqueueUniquePeriodicWork("crawl", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<CrawlWorker>(15, TimeUnit.MINUTES).setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresCharging(true).build()).build())
        } catch (e: Exception) { }
    }
}

/** Runs only while the phone is charging on Wi-Fi: lets the DHT index grow overnight. */
class CrawlWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        if (!uk.jj.swarm.engine.BackgroundTransfers.allowed()) return Result.success()
        if (Prefs.crawlMode != 1 && Prefs.crawlMode != 3) return Result.success()
        Engine.start(applicationContext)
        Crawler.want("worker", true)
        try { delay(9 * 60 * 1000L) } finally { Crawler.want("worker", false) }
        return Result.success()
    }
}

/** Hourly: re-runs saved searches and checks RSS feeds. */
class WatchWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!uk.jj.swarm.engine.BackgroundTransfers.allowed()) return@withContext Result.success()
        val ctx = applicationContext
        val db = Db.get(ctx)
        // 1.7: saved searches and feeds follow the VPN guard: skipped while it says nothing may go out.
        if (uk.jj.swarm.engine.WebGate.reason() != null) return@withContext Result.success()
        try {
            for (w in db.watches()) {
                if (!uk.jj.swarm.engine.BackgroundTransfers.allowed()) return@withContext Result.success()
                val f = w.filter
                val fromSources = Search.all(ctx, w.query) { _, _, _ -> }
                    .filter { f.matches(it.title, null, Search.categoryOf(it), it.size, it.seeders, it.published, it.note.startsWith("Web seeded")) }
                // New finds in the DHT index count too: the crawler keeps adding to it in the background.
                val fromDht = if (w.dht) db.dhtSearch(w.query, 0, 60, f).map { r -> Hit("DHT", r.name, Magnet.build(r.hash, r.name), null, r.hash, r.size, r.seeders, r.leechers, r.firstSeen, null, r.kind, files = r.nfiles) } else emptyList()
                val hits = fromSources + fromDht
                val seen = w.seen.split('\n').filter { it.isNotBlank() }.toMutableSet()
                val fresh = hits.filter { it.key !in seen && (it.source != "DHT" || it.published > w.lastCheck) }
                if (!uk.jj.swarm.engine.BackgroundTransfers.allowed()) return@withContext Result.success()
                if (w.lastCheck > 0 && fresh.isNotEmpty()) Notify.alert(ctx, 5000 + w.id.toInt(), "${fresh.size} new for \"${w.query}\"", fresh.take(5).joinToString("\n") { it.title }, private = true)
                seen.addAll(hits.map { it.key })
                db.updateWatch(w.id, seen.toList().takeLast(800).joinToString("\n"))
            }
            for (f in db.feeds()) {
                if (!uk.jj.swarm.engine.BackgroundTransfers.allowed()) return@withContext Result.success()
                val xml = Http.text(f.url) ?: continue
                if (!uk.jj.swarm.engine.BackgroundTransfers.allowed()) return@withContext Result.success()
                val items = Rss.parse(xml).filter { Rss.matches(f.filter, it.title) }
                val fresh = items.filter { !db.rssSeen(f.id.toString() + "|" + it.link) }
                if (f.lastCheck > 0 && fresh.isNotEmpty()) {
                    if (f.auto) {
                        var n = 0
                        for (it in fresh.take(10)) if (Actions.addAny(ctx, it.link, f.name).startsWith("Added")) n++
                        if (n > 0) Notify.alert(ctx, 6000 + f.id.toInt(), "${f.name}: $n new download${if (n == 1) "" else "s"} started", fresh.take(5).joinToString("\n") { it.title }, private = true)
                    } else Notify.alert(ctx, 6000 + f.id.toInt(), "${f.name}: ${fresh.size} new", fresh.take(5).joinToString("\n") { it.title }, private = true)
                }
                if (!uk.jj.swarm.engine.BackgroundTransfers.allowed()) return@withContext Result.success()
                for (it in items) db.rssMark(f.id.toString() + "|" + it.link)
                db.touchFeed(f.id)
            }
        } catch (e: Exception) { }
        Result.success()
    }
}
