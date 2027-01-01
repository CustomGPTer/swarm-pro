// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Swarm Pro 1.2: the records that show what you have done, kept in one encrypted file instead of the database:
 * the torrent list, search history, play positions, files moved to the gallery, saved searches (watchlist),
 * RSS feeds and the items already seen, search sites, and the list of torrents downloaded before.
 *
 * Everything lives in memory while Swarm Pro runs, and each change is written straight away (on a background
 * thread, whole or not at all) with [DataKey]. The DHT index stays in the database: it is a sample of the
 * public DHT that Swarm Pro collects by itself, not a record of what you did.
 *
 * 1.4: with the app lock on, the search history, play positions and downloaded-before list are kept in a second
 * file ("private-locked.dat") encrypted with the vault key, which only the PIN or password opens. [DataKey] opens
 * without the PIN so that downloads can carry on while Swarm Pro is locked, so those three no longer sit under it.
 * While Swarm Pro is locked they are not in memory. A torrent that finishes behind the lock screen is noted in the
 * main file and moved across at the next unlock. The torrent list, feeds, saved searches and search sites stay in
 * the main file, because the downloader needs them while locked. With the app lock off everything is in the main file.
 */
class PrivateStore(private val ctx: Context, val file: File = File(ctx.filesDir, "secure/private.dat")) {
    private companion object { const val AAD = "swarmpro-private-v1" }

    class Torrent(val hash: String, var name: String, val added: Long, var userPaused: Boolean, var seedDone: Boolean, var forceSeed: Boolean,
                  var sorted: Boolean, var completed: Boolean, val source: String)
    class Watch(val id: Long, val query: String, var lastCheck: Long, var seen: String, val filters: String, val dht: Boolean)
    class Feed(val id: Long, val name: String, val url: String, val filter: String, val auto: Boolean, var lastCheck: Long)
    class Source(val id: Long, val type: String, val name: String, val url: String, val apikey: String, var enabled: Boolean)
    class Moved(val hash: String, val idx: Int, val orig: String, val now: String)

    private val lock = Any()
    private val ioLock = Any()
    private val lockedFile = File(file.parentFile, file.name.removeSuffix(".dat") + "-locked.dat")
    /** True when the search history, play positions and downloaded-before list in memory are the whole of them. */
    @Volatile private var sectionLoaded = true
    /** Set while the app lock is being turned off, so the section is kept in memory to go back into the main file. */
    @Volatile private var leaving = false
    private fun lockedMode(): Boolean = try { Keyring.configured } catch (e: Throwable) { false }
    private fun vaultKey(): ByteArray? = try { Keyring.key() } catch (e: Throwable) { null }
    /** True when history, positions and the downloaded-before list are available (always, unless the app lock is on and locked). */
    val sectionOpen: Boolean get() = sectionLoaded
    val torrents = LinkedHashMap<String, Torrent>()
    val history = LinkedHashMap<String, Long>()          // search words to when last used
    val positions = LinkedHashMap<String, LongArray>()   // path to [position, duration]
    val moved = LinkedHashMap<String, Moved>()           // "hash/idx"
    val watches = ArrayList<Watch>()
    val feeds = ArrayList<Feed>()
    val rssSeen = LinkedHashSet<String>()
    val sources = ArrayList<Source>()
    val downloaded = LinkedHashMap<String, Pair<String, Long>>()   // hash to (name, when)
    // A locked history cannot be rewritten without unlocking. Store only keyed
    // deletion markers, apply them before publishing the unlocked snapshot,
    // and retire them after the updated protected section reaches disk.
    private val forgetOnUnlock = HashSet<String>()
    private fun marker(kind: String, value: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(DataKey.get(ctx), "HmacSHA256"))
        return android.util.Base64.encodeToString(mac.doFinal("swarm-forget-v1/$kind/$value".toByteArray()), android.util.Base64.NO_WRAP)
    }

    /** Forgets only exact matches. A generic search or a different file with
     * the same basename in another directory is independent of this deletion. */
    fun forgetRecords(paths: Collection<String> = emptyList(), hash: String = "", title: String = ""): Boolean =
        synchronized(ioLock) {
            try {
                synchronized(lock) {
                    val exact = listOf(hash, title).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                    if (!sectionLoaded) {
                        paths.forEach { forgetOnUnlock.add(marker("path", it)) }
                        if (hash.isNotBlank()) forgetOnUnlock.add(marker("hash", hash.lowercase()))
                        exact.forEach { forgetOnUnlock.add(marker("query", it)) }
                    }
                    paths.forEach { positions.remove(it) }
                    if (hash.isNotBlank()) downloaded.keys.removeAll { it.equals(hash, true) }
                    if (exact.isNotEmpty()) history.keys.removeAll { it.trim().lowercase() in exact }
                }
                writeNow()
            } catch (_: Exception) { false }
        }

    var nextId = 1L
    /** True when the store had nothing saved yet, so the old database tables should be copied in. */
    var fresh = false; private set

    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "swarm-private-store").apply { isDaemon = true } }
    @Volatile private var pending = false

    init { load() }

    fun <T> read(block: PrivateStore.() -> T): T = synchronized(lock) { block() }
    fun <T> change(block: PrivateStore.() -> T): T { val r = synchronized(lock) { block() }; save(); return r }
    fun newId(): Long = nextId++

    private fun load() {
        if (!file.isFile) { fresh = true; return }
        val o = try { JSONObject(String(DataKey.open(ctx, file.readBytes(), AAD), Charsets.UTF_8)) } catch (e: Exception) {
            SecurePrefs.requireRecovery()
            return
        }
        nextId = o.optLong("nextId", 1)
        o.optJSONArray("forget")?.let { a -> for (i in 0 until a.length()) forgetOnUnlock.add(a.getString(i)) }
        o.optJSONArray("torrents")?.forEachObj { t -> torrents[t.getString("h")] = Torrent(t.getString("h"), t.optString("n"), t.optLong("a"), t.optBoolean("up"), t.optBoolean("sd"), t.optBoolean("fs"), t.optBoolean("so"), t.optBoolean("co"), t.optString("src")) }
        o.optJSONArray("history")?.forEachObj { history[it.getString("q")] = it.optLong("t") }
        o.optJSONArray("positions")?.forEachObj { positions[it.getString("p")] = longArrayOf(it.optLong("pos"), it.optLong("dur")) }
        o.optJSONArray("moved")?.forEachObj { m -> val x = Moved(m.getString("h"), m.getInt("i"), m.optString("o"), m.optString("n")); moved["${x.hash}/${x.idx}"] = x }
        o.optJSONArray("watch")?.forEachObj { w -> watches += Watch(w.getLong("id"), w.getString("q"), w.optLong("l"), w.optString("s"), w.optString("f"), w.optBoolean("d", true)) }
        o.optJSONArray("feeds")?.forEachObj { f -> feeds += Feed(f.getLong("id"), f.optString("n"), f.getString("u"), f.optString("f"), f.optBoolean("a"), f.optLong("l")) }
        o.optJSONArray("rssSeen")?.let { a -> for (i in 0 until a.length()) rssSeen += a.getString(i) }
        o.optJSONArray("sources")?.forEachObj { s -> sources += Source(s.getLong("id"), s.getString("t"), s.optString("n"), s.getString("u"), s.optString("k"), s.optBoolean("e", true)) }
        o.optJSONArray("downloaded")?.forEachObj { d -> downloaded[d.getString("h")] = d.optString("n") to d.optLong("t") }
        // 1.4: when the PIN-protected file exists, what was just read for those three is only what was noted while locked.
        sectionLoaded = !lockedFile.isFile
    }

    private fun sectionJson(): JSONObject = JSONObject().put("v", 1)
        .put("history", JSONArray().apply { history.forEach { (q, t) -> put(JSONObject().put("q", q).put("t", t)) } })
        .put("positions", JSONArray().apply { positions.forEach { (p, v) -> put(JSONObject().put("p", p).put("pos", v[0]).put("dur", v[1])) } })
        .put("downloaded", JSONArray().apply { downloaded.forEach { (h, v) -> put(JSONObject().put("h", h).put("n", v.first).put("t", v.second)) } })

    /**
     * After an unlock: brings the PIN-protected section into memory, adds anything noted while locked, and writes it
     * back. Also moves the section out of the main file the first time (after an update, or when the lock is turned on).
     */
    fun unlockSection() {
        val key = vaultKey() ?: return
        try {
            synchronized(ioLock) {
                if (!sectionLoaded && lockedFile.isFile) {
                    val o = try { JSONObject(String(Crypto.gcmDecrypt(lockedFile.readBytes(), key, "swarmpro-private-locked-v1"), Charsets.UTF_8)) } catch (e: Exception) {
                        SecurePrefs.requireRecovery()
                        return
                    }
                    synchronized(lock) {
                        // What was noted while locked is newer, so it is laid over what was saved.
                        val h = LinkedHashMap(history); val p = LinkedHashMap(positions); val d = LinkedHashMap(downloaded)
                        history.clear(); positions.clear(); downloaded.clear()
                        o?.optJSONArray("history")?.forEachObj { history[it.getString("q")] = it.optLong("t") }
                        o?.optJSONArray("positions")?.forEachObj { positions[it.getString("p")] = longArrayOf(it.optLong("pos"), it.optLong("dur")) }
                        o?.optJSONArray("downloaded")?.forEachObj { x -> downloaded[x.getString("h")] = x.optString("n") to x.optLong("t") }
                        if (forgetOnUnlock.isNotEmpty()) {
                            positions.keys.removeAll { marker("path", it) in forgetOnUnlock }
                            downloaded.keys.removeAll { marker("hash", it.lowercase()) in forgetOnUnlock }
                            history.keys.removeAll { marker("query", it.trim().lowercase()) in forgetOnUnlock }
                        }
                        history.putAll(h); positions.putAll(p); for ((k2, v) in d) if (k2 !in downloaded) downloaded[k2] = v
                    }
                }
                sectionLoaded = true
            }
        } finally { key.fill(0) }
        save()
    }

    /** Just before Swarm Pro locks: writes the PIN-protected section while its key is still there, then forgets it. */
    fun lockSection() {
        if (leaving || !lockedMode()) return
        synchronized(ioLock) {
            if (!sectionLoaded) return
            if (!writeNow()) return          // keep it in memory if it couldn't be written; it stays in the main file's care
            if (!lockedFile.isFile) return   // not moved across yet (no key): leave as it is
            synchronized(lock) { history.clear(); positions.clear(); downloaded.clear() }
            sectionLoaded = false
        }
    }

    /** Before the app lock is turned off: makes sure the section is in memory, so it can go back into the main file. */
    fun leaveLockedMode() { unlockSection(); leaving = true }
    /** After the app lock has been turned off: the section is written into the main file and the PIN-protected file removed. */
    fun finishLeaving() { synchronized(ioLock) { leaving = false; sectionLoaded = true; if (writeNow()) lockedFile.delete() } }

    private fun snapshot(withSection: Boolean = true): ByteArray = synchronized(lock) {
        // Long-running lists are capped so the file stays small: the newest are kept.
        while (rssSeen.size > 5000) rssSeen.remove(rssSeen.first())
        while (positions.size > 3000) positions.remove(positions.keys.first())
        while (history.size > 200) history.remove(history.entries.minByOrNull { it.value }!!.key)
        val o = JSONObject().put("v", 1).put("nextId", nextId)
        if (forgetOnUnlock.isNotEmpty()) o.put("forget", JSONArray(forgetOnUnlock.toList()))
        o.put("torrents", JSONArray().apply { torrents.values.forEach { t -> put(JSONObject().put("h", t.hash).put("n", t.name).put("a", t.added).put("up", t.userPaused).put("sd", t.seedDone).put("fs", t.forceSeed).put("so", t.sorted).put("co", t.completed).put("src", t.source)) } })
        if (withSection) o.put("history", JSONArray().apply { history.forEach { (q, t) -> put(JSONObject().put("q", q).put("t", t)) } })
        if (withSection) o.put("positions", JSONArray().apply { positions.forEach { (p, v) -> put(JSONObject().put("p", p).put("pos", v[0]).put("dur", v[1])) } })
        o.put("moved", JSONArray().apply { moved.values.forEach { m -> put(JSONObject().put("h", m.hash).put("i", m.idx).put("o", m.orig).put("n", m.now)) } })
        o.put("watch", JSONArray().apply { watches.forEach { w -> put(JSONObject().put("id", w.id).put("q", w.query).put("l", w.lastCheck).put("s", w.seen).put("f", w.filters).put("d", w.dht)) } })
        o.put("feeds", JSONArray().apply { feeds.forEach { f -> put(JSONObject().put("id", f.id).put("n", f.name).put("u", f.url).put("f", f.filter).put("a", f.auto).put("l", f.lastCheck)) } })
        o.put("rssSeen", JSONArray(rssSeen.toList()))
        o.put("sources", JSONArray().apply { sources.forEach { s -> put(JSONObject().put("id", s.id).put("t", s.type).put("n", s.name).put("u", s.url).put("k", s.apikey).put("e", s.enabled)) } })
        if (withSection) o.put("downloaded", JSONArray().apply { downloaded.forEach { (h, v) -> put(JSONObject().put("h", h).put("n", v.first).put("t", v.second)) } })
        o.toString().toByteArray(Charsets.UTF_8)
    }

    /** Writes soon, on the store's own thread. Several changes close together are written once. */
    fun save() {
        if (pending) return
        pending = true
        writer.execute { pending = false; writeNow() }
    }

    private fun writeNow(): Boolean = synchronized(ioLock) {
        if (SecurePrefs.recoveryRequired) return@synchronized false
        try {
            // The three PIN-protected lists go in their own file when the app lock is on, they are all in memory, and
            // the vault key is to hand. Otherwise what is in memory for them (everything with the lock off; only what
            // was noted while locked with it on) stays in the main file.
            val key = if (lockedMode() && sectionLoaded && !leaving) vaultKey() else null
            if (key != null) {
                try { Crypto.atomicWrite(lockedFile, Crypto.gcmEncrypt(synchronized(lock) { sectionJson().toString().toByteArray(Charsets.UTF_8) }, key, "swarmpro-private-locked-v1")) } finally { key.fill(0) }
                synchronized(lock) { forgetOnUnlock.clear() }
            }
            Crypto.atomicWrite(file, Crypto.gcmEncrypt(snapshot(withSection = key == null), DataKey.get(ctx), AAD)); fresh = false; true
        } catch (e: Exception) { android.util.Log.w("SwarmPro", "private store", e); false }
    }

    /** Writes now and waits (before the app closes, and in tests). True when the encrypted file was written. */
    fun flush(): Boolean = try { writer.submit<Boolean> { writeNow() }.get(20, TimeUnit.SECONDS) } catch (e: Exception) { false }

    /** True when the file on disk opens and holds as many torrents as are in memory: checked before old copies are deleted. */
    fun verifyOnDisk(): Boolean = try { PrivateStore(ctx, file).torrents.size == read { torrents.size } } catch (e: Exception) { false }

    /**
     * Forgets the history (after too many wrong PINs, with Erase turned on): searches, saved searches, play positions,
     * RSS items seen and the downloaded-before list. The torrent list, feeds and search sites stay.
     */
    fun eraseHistory() { synchronized(ioLock) { lockedFile.delete(); sectionLoaded = true }; change { history.clear(); positions.clear(); watches.clear(); rssSeen.clear(); downloaded.clear(); forgetOnUnlock.clear() } }

    /** Called only after the engine is quiescent. Retain the public torrent list. */
    fun eraseSensitive(): Boolean = synchronized(ioLock) {
        if (lockedFile.exists() && !lockedFile.delete()) return@synchronized false
        sectionLoaded = true
        synchronized(lock) {
            history.clear(); positions.clear(); watches.clear(); rssSeen.clear(); downloaded.clear(); forgetOnUnlock.clear()
            sources.clear(); feeds.clear()
            moved.entries.removeAll { (_, record) -> record.hash !in torrents }
        }
        if (!writeNow() || lockedFile.exists()) return@synchronized false
        try {
            val bytes = DataKey.open(ctx, file.readBytes(), AAD)
            val json = try { JSONObject(String(bytes, Charsets.UTF_8)) } finally { bytes.fill(0) }
            listOf("history", "positions", "watch", "rssSeen", "downloaded", "sources", "feeds", "forget")
                .all { !json.has(it) || json.getJSONArray(it).length() == 0 }
        } catch (_: Exception) { false }
    }

    /** 1.9.7: writes the file again under the data key in use now, and checks it opens with that key alone. */
    fun renew(): Boolean = synchronized(ioLock) { writeNow() && DataKey.current(ctx, file.readBytes(), AAD) }

    private inline fun JSONArray.forEachObj(f: (JSONObject) -> Unit) { for (i in 0 until length()) f(getJSONObject(i)) }
}
