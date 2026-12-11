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
 */
class PrivateStore(private val ctx: Context, val file: File = File(ctx.filesDir, "secure/private.dat")) {
    class Torrent(val hash: String, var name: String, val added: Long, var userPaused: Boolean, var seedDone: Boolean, var forceSeed: Boolean,
                  var sorted: Boolean, var completed: Boolean, val source: String)
    class Watch(val id: Long, val query: String, var lastCheck: Long, var seen: String, val filters: String, val dht: Boolean)
    class Feed(val id: Long, val name: String, val url: String, val filter: String, val auto: Boolean, var lastCheck: Long)
    class Source(val id: Long, val type: String, val name: String, val url: String, val apikey: String, var enabled: Boolean)
    class Moved(val hash: String, val idx: Int, val orig: String, val now: String)

    private val lock = Any()
    val torrents = LinkedHashMap<String, Torrent>()
    val history = LinkedHashMap<String, Long>()          // search words to when last used
    val positions = LinkedHashMap<String, LongArray>()   // path to [position, duration]
    val moved = LinkedHashMap<String, Moved>()           // "hash/idx"
    val watches = ArrayList<Watch>()
    val feeds = ArrayList<Feed>()
    val rssSeen = LinkedHashSet<String>()
    val sources = ArrayList<Source>()
    val downloaded = LinkedHashMap<String, Pair<String, Long>>()   // hash to (name, when)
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
        val o = try { JSONObject(String(Crypto.gcmDecrypt(file.readBytes(), DataKey.get(ctx), "swarmpro-private-v1"), Charsets.UTF_8)) } catch (e: Exception) {
            // Can't be read (damaged, or the key is gone): keep it aside rather than stop Swarm Pro opening, and start empty.
            android.util.Log.w("SwarmPro", "private store unreadable", e)
            file.renameTo(File(file.parentFile, file.name + ".unreadable-" + System.currentTimeMillis()))
            return
        }
        nextId = o.optLong("nextId", 1)
        o.optJSONArray("torrents")?.forEachObj { t -> torrents[t.getString("h")] = Torrent(t.getString("h"), t.optString("n"), t.optLong("a"), t.optBoolean("up"), t.optBoolean("sd"), t.optBoolean("fs"), t.optBoolean("so"), t.optBoolean("co"), t.optString("src")) }
        o.optJSONArray("history")?.forEachObj { history[it.getString("q")] = it.optLong("t") }
        o.optJSONArray("positions")?.forEachObj { positions[it.getString("p")] = longArrayOf(it.optLong("pos"), it.optLong("dur")) }
        o.optJSONArray("moved")?.forEachObj { m -> val x = Moved(m.getString("h"), m.getInt("i"), m.optString("o"), m.optString("n")); moved["${x.hash}/${x.idx}"] = x }
        o.optJSONArray("watch")?.forEachObj { w -> watches += Watch(w.getLong("id"), w.getString("q"), w.optLong("l"), w.optString("s"), w.optString("f"), w.optBoolean("d", true)) }
        o.optJSONArray("feeds")?.forEachObj { f -> feeds += Feed(f.getLong("id"), f.optString("n"), f.getString("u"), f.optString("f"), f.optBoolean("a"), f.optLong("l")) }
        o.optJSONArray("rssSeen")?.let { a -> for (i in 0 until a.length()) rssSeen += a.getString(i) }
        o.optJSONArray("sources")?.forEachObj { s -> sources += Source(s.getLong("id"), s.getString("t"), s.optString("n"), s.getString("u"), s.optString("k"), s.optBoolean("e", true)) }
        o.optJSONArray("downloaded")?.forEachObj { d -> downloaded[d.getString("h")] = d.optString("n") to d.optLong("t") }
    }

    private fun snapshot(): ByteArray = synchronized(lock) {
        // Long-running lists are capped so the file stays small: the newest are kept.
        while (rssSeen.size > 5000) rssSeen.remove(rssSeen.first())
        while (positions.size > 3000) positions.remove(positions.keys.first())
        while (history.size > 200) history.remove(history.entries.minByOrNull { it.value }!!.key)
        val o = JSONObject().put("v", 1).put("nextId", nextId)
        o.put("torrents", JSONArray().apply { torrents.values.forEach { t -> put(JSONObject().put("h", t.hash).put("n", t.name).put("a", t.added).put("up", t.userPaused).put("sd", t.seedDone).put("fs", t.forceSeed).put("so", t.sorted).put("co", t.completed).put("src", t.source)) } })
        o.put("history", JSONArray().apply { history.forEach { (q, t) -> put(JSONObject().put("q", q).put("t", t)) } })
        o.put("positions", JSONArray().apply { positions.forEach { (p, v) -> put(JSONObject().put("p", p).put("pos", v[0]).put("dur", v[1])) } })
        o.put("moved", JSONArray().apply { moved.values.forEach { m -> put(JSONObject().put("h", m.hash).put("i", m.idx).put("o", m.orig).put("n", m.now)) } })
        o.put("watch", JSONArray().apply { watches.forEach { w -> put(JSONObject().put("id", w.id).put("q", w.query).put("l", w.lastCheck).put("s", w.seen).put("f", w.filters).put("d", w.dht)) } })
        o.put("feeds", JSONArray().apply { feeds.forEach { f -> put(JSONObject().put("id", f.id).put("n", f.name).put("u", f.url).put("f", f.filter).put("a", f.auto).put("l", f.lastCheck)) } })
        o.put("rssSeen", JSONArray(rssSeen.toList()))
        o.put("sources", JSONArray().apply { sources.forEach { s -> put(JSONObject().put("id", s.id).put("t", s.type).put("n", s.name).put("u", s.url).put("k", s.apikey).put("e", s.enabled)) } })
        o.put("downloaded", JSONArray().apply { downloaded.forEach { (h, v) -> put(JSONObject().put("h", h).put("n", v.first).put("t", v.second)) } })
        o.toString().toByteArray(Charsets.UTF_8)
    }

    /** Writes soon, on the store's own thread. Several changes close together are written once. */
    fun save() {
        if (pending) return
        pending = true
        writer.execute { pending = false; writeNow() }
    }

    private fun writeNow(): Boolean = try { Crypto.atomicWrite(file, Crypto.gcmEncrypt(snapshot(), DataKey.get(ctx), "swarmpro-private-v1")); fresh = false; true }
        catch (e: Exception) { android.util.Log.w("SwarmPro", "private store", e); false }

    /** Writes now and waits (before the app closes, and in tests). True when the encrypted file was written. */
    fun flush(): Boolean = try { writer.submit<Boolean> { writeNow() }.get(20, TimeUnit.SECONDS) } catch (e: Exception) { false }

    /** True when the file on disk opens and holds as many torrents as are in memory: checked before old copies are deleted. */
    fun verifyOnDisk(): Boolean = try { PrivateStore(ctx, file).torrents.size == read { torrents.size } } catch (e: Exception) { false }

    /**
     * Forgets the history (after too many wrong PINs, with Erase turned on): searches, saved searches, play positions,
     * RSS items seen and the downloaded-before list. The torrent list, feeds and search sites stay.
     */
    fun eraseHistory() = change { history.clear(); positions.clear(); watches.clear(); rssSeen.clear(); downloaded.clear() }

    private inline fun JSONArray.forEachObj(f: (JSONObject) -> Unit) { for (i in 0 until length()) f(getJSONObject(i)) }
}
