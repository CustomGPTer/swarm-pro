// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class TRow(
    val hash: String, var name: String, val added: Long, var userPaused: Boolean, var seedDone: Boolean,
    var forceSeed: Boolean, var sorted: Boolean, var completed: Boolean, val source: String,
)

data class DhtRow(
    val hash: String, val name: String, val size: Long, val nfiles: Int, val files: String,
    val firstSeen: Long, val seeders: Int, val leechers: Int, val kind: String = "", val english: String = "",
) {
    /** The stored file list as (path, size) pairs (the first 40 files at most). */
    val fileList: List<Pair<String, Long>> get() = files.lines().filter { it.isNotBlank() }.map { l -> l.substringBefore('\t') to (l.substringAfter('\t', "0").toLongOrNull() ?: 0L) }
}

data class SourceRow(val id: Long, val type: String, val name: String, val url: String, val apikey: String, val enabled: Boolean)
data class WatchRow(val id: Long, val query: String, val lastCheck: Long, val seen: String, val filter: Filter = Filter(), val dht: Boolean = true)
data class RssRow(val id: Long, val name: String, val url: String, val filter: String, val auto: Boolean, val lastCheck: Long)

class Db private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "swarm.db", null, 3) {
    private val appCtx: Context = ctx.applicationContext
    companion object {
        @Volatile private var inst: Db? = null
        private const val DHT_WORDS = "CREATE VIRTUAL TABLE dht_fts USING fts4(name, files, tokenize=unicode61)"
        fun get(ctx: Context): Db {
            val application = ctx.applicationContext
            inst?.takeIf { it.owner === application }?.let { return it }
            return synchronized(this) {
                inst?.takeIf { it.owner === application } ?: Db(application).also { inst = it }
            }
        }
    }

    private val owner = ctx.applicationContext

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
        // Deleted rows are overwritten, not just marked free, so a deleted torrent's name can't be read back later.
        // 1.9.5: set on the main connection, which makes every change. The transaction makes sure of that connection.
        // As a per-connection setting it returned a row, and Android 11 and 12 then refused every other connection, so
        // opening Settings or the DHT tab closed the app.
        try { overwriteDeleted(db, true) } catch (e: Exception) { android.util.Log.w("SwarmPro", "secure delete", e) }
    }

    private fun overwriteDeleted(db: SQLiteDatabase, on: Boolean) {
        db.beginTransactionNonExclusive()
        try { db.rawQuery("PRAGMA secure_delete=" + (if (on) "ON" else "OFF"), null).use { it.moveToFirst() }; db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    /**
     * Swarm Pro 1.2: the torrent list, histories, watchlist, feeds and search sites are kept encrypted in [store]
     * rather than in this database. The first time 1.2 runs, what 1.1 kept here is copied across and deleted.
     */
    val store: uk.jj.swarm.secure.PrivateStore by lazy {
        val s = uk.jj.swarm.secure.PrivateStore(appCtx)
        if (s.fresh) try { copyIntoStore(s) } catch (e: Exception) { android.util.Log.w("SwarmPro", "store upgrade", e) }
        s
    }

    private fun copyIntoStore(s: uk.jj.swarm.secure.PrivateStore) {
        val db = writableDatabase
        s.change {
            db.rawQuery("SELECT hash,name,added,user_paused,seed_done,force_seed,sorted,completed,source FROM torrents ORDER BY added ASC", null).use { c ->
                while (c.moveToNext()) torrents[c.getString(0)] = uk.jj.swarm.secure.PrivateStore.Torrent(c.getString(0), c.getString(1) ?: "", c.getLong(2), c.getInt(3) != 0, c.getInt(4) != 0, c.getInt(5) != 0, c.getInt(6) != 0, c.getInt(7) != 0, c.getString(8) ?: "")
            }
            db.rawQuery("SELECT q,t FROM history", null).use { c -> while (c.moveToNext()) history[c.getString(0)] = c.getLong(1) }
            db.rawQuery("SELECT path,pos,dur FROM positions", null).use { c -> while (c.moveToNext()) positions[c.getString(0)] = longArrayOf(c.getLong(1), c.getLong(2)) }
            db.rawQuery("SELECT hash,idx,orig,now FROM moved", null).use { c -> while (c.moveToNext()) { val m = uk.jj.swarm.secure.PrivateStore.Moved(c.getString(0), c.getInt(1), c.getString(2) ?: "", c.getString(3) ?: ""); moved["${m.hash}/${m.idx}"] = m } }
            var top = 0L
            db.rawQuery("SELECT id,query,last_check,seen,filters,dht FROM watch ORDER BY id", null).use { c -> while (c.moveToNext()) { watches += uk.jj.swarm.secure.PrivateStore.Watch(c.getLong(0), c.getString(1), c.getLong(2), c.getString(3) ?: "", c.getString(4) ?: "", c.isNull(5) || c.getInt(5) != 0); top = maxOf(top, c.getLong(0)) } }
            db.rawQuery("SELECT id,name,url,filter,auto,last_check FROM rss ORDER BY id", null).use { c -> while (c.moveToNext()) { feeds += uk.jj.swarm.secure.PrivateStore.Feed(c.getLong(0), c.getString(1) ?: "", c.getString(2), c.getString(3) ?: "", c.getInt(4) != 0, c.getLong(5)); top = maxOf(top, c.getLong(0)) } }
            db.rawQuery("SELECT k FROM rss_seen", null).use { c -> while (c.moveToNext()) rssSeen += c.getString(0) }
            db.rawQuery("SELECT id,type,name,url,apikey,enabled FROM sources ORDER BY id", null).use { c -> while (c.moveToNext()) { sources += uk.jj.swarm.secure.PrivateStore.Source(c.getLong(0), c.getString(1), c.getString(2) ?: "", c.getString(3), c.getString(4) ?: "", c.getInt(5) != 0); top = maxOf(top, c.getLong(0)) } }
            // The list of torrents downloaded before, which 1.1 kept in a plain text file.
            val old = java.io.File(appCtx.filesDir, "downloaded.txt")
            try { if (old.isFile) old.forEachLine { l -> val p = l.split('\t'); if (p.size >= 3) downloaded[p[0]] = p[2] to (p[1].toLongOrNull() ?: 0L) } } catch (e: Exception) { }
            nextId = top + 1
        }
        // Only once the encrypted copy is safely written, and reads back, are the plain ones removed (secure_delete
        // overwrites them). If it couldn't be written, the old tables stay and are copied again next time.
        if (!s.flush() || !s.verifyOnDisk()) return
        for (t in listOf("torrents", "history", "positions", "moved", "watch", "rss", "rss_seen", "sources")) db.execSQL("DELETE FROM $t")
        tidy()
        try { db.execSQL("VACUUM") } catch (e: Exception) { }
        java.io.File(appCtx.filesDir, "downloaded.txt").delete()
    }

    /** Folds the write-ahead log back into the database, so nothing deleted lingers in the log file. */
    fun tidy() { try { writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } } catch (e: Exception) { } }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE torrents(hash TEXT PRIMARY KEY, name TEXT, added INTEGER, user_paused INTEGER DEFAULT 0, seed_done INTEGER DEFAULT 0, force_seed INTEGER DEFAULT 0, sorted INTEGER DEFAULT 0, completed INTEGER DEFAULT 0, source TEXT DEFAULT '')")
        db.execSQL("CREATE TABLE dht(id INTEGER PRIMARY KEY AUTOINCREMENT, hash TEXT UNIQUE, name TEXT, size INTEGER, nfiles INTEGER, files TEXT, first_seen INTEGER, seeders INTEGER DEFAULT -1, leechers INTEGER DEFAULT -1, scraped INTEGER DEFAULT 0)")
        db.execSQL("CREATE INDEX dht_seen ON dht(first_seen)")
        db.execSQL(DHT_WORDS)
        db.execSQL("CREATE TABLE dht_tried(hash TEXT PRIMARY KEY, tries INTEGER, last INTEGER)")
        db.execSQL("CREATE TABLE sources(id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT, name TEXT, url TEXT, apikey TEXT DEFAULT '', enabled INTEGER DEFAULT 1)")
        db.execSQL("CREATE TABLE watch(id INTEGER PRIMARY KEY AUTOINCREMENT, query TEXT, last_check INTEGER DEFAULT 0, seen TEXT DEFAULT '')")
        db.execSQL("CREATE TABLE rss(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, url TEXT, filter TEXT DEFAULT '', auto INTEGER DEFAULT 0, last_check INTEGER DEFAULT 0)")
        db.execSQL("CREATE TABLE rss_seen(k TEXT PRIMARY KEY)")
        db.execSQL("CREATE TABLE positions(path TEXT PRIMARY KEY, pos INTEGER, dur INTEGER)")
        db.execSQL("CREATE TABLE history(q TEXT PRIMARY KEY, t INTEGER)")
        v2(db); v3(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) { if (o < 2) v2(db); if (o < 3) v3(db) }

    /** Version 3 (Swarm 1.5.1): where each file added to the gallery came from, so Make private puts it back. */
    private fun v3(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS moved(hash TEXT, idx INTEGER, orig TEXT, now TEXT, PRIMARY KEY(hash, idx))")
    }

    /**
     * Version 2 (Swarm 1.5): each DHT entry's type (kind) for the filters, its language and English title for translation,
     * the filters a saved search was made with, and a cache of translated search-result titles.
     */
    private fun v2(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE dht ADD COLUMN kind TEXT")
        db.execSQL("ALTER TABLE dht ADD COLUMN lang TEXT")
        db.execSQL("ALTER TABLE dht ADD COLUMN title_en TEXT")
        db.execSQL("CREATE INDEX dht_kind ON dht(kind)")
        db.execSQL("CREATE INDEX dht_lang ON dht(lang, title_en)")
        db.execSQL("ALTER TABLE watch ADD COLUMN filters TEXT DEFAULT ''")
        db.execSQL("ALTER TABLE watch ADD COLUMN dht INTEGER DEFAULT 1")
        db.execSQL("CREATE TABLE IF NOT EXISTS tr_cache(src TEXT PRIMARY KEY, en TEXT, t INTEGER)")
    }

    // ---- torrents registry
    fun torrents(): List<TRow> = store.read { torrents.values.sortedByDescending { it.added }.map { TRow(it.hash, it.name, it.added, it.userPaused, it.seedDone, it.forceSeed, it.sorted, it.completed, it.source) } }

    fun saveTorrent(r: TRow) { store.change { torrents[r.hash] = uk.jj.swarm.secure.PrivateStore.Torrent(r.hash, r.name, r.added, r.userPaused, r.seedDone, r.forceSeed, r.sorted, r.completed, r.source) } }

    fun deleteTorrent(hash: String): Boolean {
        val title = store.change {
            moved.keys.removeAll { it.startsWith("$hash/") }
            torrents.remove(hash)?.name ?: downloaded[hash]?.first.orEmpty()
        }
        return store.forgetRecords(hash = hash, title = title)
    }

    /** Clear user translation history and any legacy tables left by a partially
     * completed migration. The independently collected public DHT index remains. */
    fun clearPrivateCaches(): Boolean = try {
        val db = writableDatabase
        val tables = listOf("tr_cache", "torrents", "history", "positions", "moved", "watch", "rss", "rss_seen", "sources")
        db.beginTransaction()
        try {
            for (table in tables) db.execSQL("DELETE FROM $table")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        tidy()
        val old = java.io.File(appCtx.filesDir, "downloaded.txt")
        (!old.exists() || old.delete()) && tables.all { table ->
            db.rawQuery("SELECT 1 FROM $table LIMIT 1", null).use { !it.moveToFirst() }
        }
    } catch (_: Exception) { false }

    // ---- DHT index
    fun dhtHas(hash: String): Boolean = writableDatabase.rawQuery("SELECT 1 FROM dht WHERE hash=?", arrayOf(hash)).use { it.moveToFirst() }

    fun dhtTries(hash: String): Int = writableDatabase.rawQuery("SELECT tries FROM dht_tried WHERE hash=?", arrayOf(hash)).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun dhtMarkTried(hash: String) {
        if (uk.jj.swarm.secure.SecurePrefs.networkBlocked) return
        writableDatabase.execSQL("INSERT OR REPLACE INTO dht_tried(hash,tries,last) VALUES(?, COALESCE((SELECT tries FROM dht_tried WHERE hash=?),0)+1, ?)", arrayOf<Any>(hash, hash, System.currentTimeMillis()))
    }

    fun dhtInsert(hash: String, name: String, size: Long, nfiles: Int, files: String): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // A fetch that finishes late must not put anything back once an erase has started.
            if (uk.jj.swarm.secure.SecurePrefs.networkBlocked) return false
            val list = files.lines().filter { it.isNotBlank() }.map { l -> l.substringBefore('\t') to (l.substringAfter('\t', "0").toLongOrNull() ?: 0L) }
            val v = ContentValues().apply { put("hash", hash); put("name", name); put("size", size); put("nfiles", nfiles); put("files", files); put("first_seen", System.currentTimeMillis()); put("kind", Kind.category(name, list)) }
            val id = db.insertWithOnConflict("dht", null, v, SQLiteDatabase.CONFLICT_IGNORE)
            if (id <= 0) return false
            db.insert("dht_fts", null, ContentValues().apply { put("docid", id); put("name", name); put("files", files) })
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }

    fun dhtCount(): Long = writableDatabase.rawQuery("SELECT COUNT(*) FROM dht", null).use { it.moveToFirst(); it.getLong(0) }

    private fun dhtRows(sql: String, args: Array<String>): List<DhtRow> = writableDatabase.rawQuery(sql, args).use { c ->
        buildList { while (c.moveToNext()) add(DhtRow(c.getString(0), c.getString(1) ?: "", c.getLong(2), c.getInt(3), c.getString(4) ?: "", c.getLong(5), c.getInt(6), c.getInt(7), c.getString(8) ?: "", c.getString(9) ?: "")) }
    }

    private val cols = "d.hash,d.name,d.size,d.nfiles,d.files,d.first_seen,d.seeders,d.leechers,d.kind,d.title_en"

    private fun dhtOrder(sort: Int) = when (sort) { 1 -> "d.seeders DESC, d.first_seen DESC"; 2 -> "d.size DESC"; else -> "d.first_seen DESC" }

    fun dhtRecent(limit: Int, sort: Int = 0): List<DhtRow> = dhtRows("SELECT $cols FROM dht d ORDER BY ${dhtOrder(sort)} LIMIT $limit", emptyArray())

    fun dhtGet(hash: String): DhtRow? = dhtRows("SELECT $cols FROM dht d WHERE d.hash=?", arrayOf(hash)).firstOrNull()

    /** sort: 0 newest, 1 seeders, 2 size */
    fun dhtSearch(query: String, sort: Int, limit: Int): List<DhtRow> = dhtSearch(query, sort, limit, Filter())

    /**
     * Searches the index with the filters applied. Type, size, age and seeders are checked by the database; quality and
     * left-out words are checked here on a wider batch, so a narrow filter still fills the list.
     */
    fun dhtSearch(query: String, sort: Int, limit: Int, f: Filter, now: Long = System.currentTimeMillis()): List<DhtRow> {
        val where = ArrayList<String>(); val args = ArrayList<String>()
        val m = ftsQuery(query)
        if (m != null) { where += "d.id IN (SELECT docid FROM dht_fts WHERE dht_fts MATCH ?)"; args += m }
        if (f.type != "All") { where += "d.kind=?"; args += f.type }
        if (f.minSize > 0) where += "d.size>=${f.minBytes}"
        if (f.maxSize < Filter.SIZES.lastIndex) where += "d.size<=${f.maxBytes}"
        if (f.ageDays > 0) where += "d.first_seen>=${now - f.ageDays * 86_400_000L}"
        if (f.minSeeds > 0) where += "d.seeders>=${f.minSeeds}"
        val sql = "SELECT $cols FROM dht d" + (if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")) + " ORDER BY ${dhtOrder(sort)}"
        val needLocal = f.quality.isNotEmpty() || f.words.isNotEmpty()
        return try {
            if (!needLocal) dhtRows("$sql LIMIT $limit", args.toTypedArray())
            else dhtRows("$sql LIMIT ${limit * 15}", args.toTypedArray()).filter { r -> f.matches(r.name, r.english, r.kind, r.size, r.seeders, r.firstSeen, now = now) }.take(limit)
        } catch (e: Exception) { emptyList() }
    }

    /** Entries found after [since] that match a saved search, for the watchlist. */
    fun dhtSince(query: String, f: Filter, since: Long, limit: Int): List<DhtRow> =
        dhtSearch(query, 0, limit, f).filter { it.firstSeen > since }

    // ---- type and language labels for the DHT index (filled in the background)
    fun dhtUnlabelled(limit: Int): List<Triple<Long, String, String>> = writableDatabase.rawQuery("SELECT id,name,files FROM dht WHERE kind IS NULL OR lang IS NULL LIMIT $limit", null).use { c ->
        buildList { while (c.moveToNext()) add(Triple(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "")) }
    }
    fun dhtSetLabels(rows: List<Triple<Long, String, String>>) {
        val db = writableDatabase; db.beginTransaction()
        try {
            for ((id, kind, lang) in rows) db.execSQL("UPDATE dht SET kind=?, lang=?, title_en=CASE WHEN ?='' THEN '' ELSE title_en END WHERE id=?", arrayOf<Any>(kind, lang, lang, id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun dhtUntranslated(lang: String, limit: Int): List<Pair<Long, String>> = writableDatabase.rawQuery("SELECT id,name FROM dht WHERE lang=? AND title_en IS NULL ORDER BY first_seen DESC LIMIT $limit", arrayOf(lang)).use { c ->
        buildList { while (c.moveToNext()) add(c.getLong(0) to (c.getString(1) ?: "")) }
    }
    fun dhtUntranslatedCount(): Long = writableDatabase.rawQuery("SELECT COUNT(*) FROM dht WHERE lang IS NULL OR (lang<>'' AND title_en IS NULL)", null).use { it.moveToFirst(); it.getLong(0) }
    fun dhtTranslatedCount(): Long = writableDatabase.rawQuery("SELECT COUNT(*) FROM dht WHERE title_en IS NOT NULL AND title_en<>''", null).use { it.moveToFirst(); it.getLong(0) }

    /** Saves English titles and adds them to the search index, so English words find foreign entries. */
    fun dhtSetEnglish(rows: List<Pair<Long, String>>) {
        val db = writableDatabase; db.beginTransaction()
        try {
            for ((id, en) in rows) {
                db.execSQL("UPDATE dht SET title_en=? WHERE id=?", arrayOf<Any>(en, id))
                if (en.isNotEmpty()) db.execSQL("UPDATE dht_fts SET name=(SELECT name FROM dht WHERE id=?) || ' ' || ? WHERE docid=?", arrayOf<Any>(id, en, id))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Forgets every English title, so they are all translated again. */
    fun dhtClearEnglish() {
        writableDatabase.execSQL("UPDATE dht_fts SET name=(SELECT name FROM dht WHERE dht.id=dht_fts.docid) WHERE docid IN (SELECT id FROM dht WHERE title_en IS NOT NULL AND title_en<>'')")
        writableDatabase.execSQL("UPDATE dht SET title_en=NULL WHERE lang<>''")
        writableDatabase.execSQL("DELETE FROM tr_cache")
    }

    // ---- translated search-result titles
    // 1.7: kept encrypted with the data key. The title itself is never stored: rows are found by a keyed hash of it,
    // and the English is encrypted. Titles cached in plain text by 1.6 and earlier are deleted once.
    private fun trKey(k: ByteArray, src: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256"); mac.init(javax.crypto.spec.SecretKeySpec(k, "HmacSHA256"))
        return "h:" + mac.doFinal(("tr:" + src).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
    @Volatile private var trTidied = false
    private fun trTidy() {
        if (trTidied) return
        trTidied = true
        if (Prefs.getB("trCache17", false)) return
        try { writableDatabase.execSQL("DELETE FROM tr_cache WHERE src NOT LIKE 'h:%'"); writableDatabase.execSQL("VACUUM") } catch (e: Exception) { }
        Prefs.setBQuiet("trCache17", true)
    }
    fun trGet(srcs: Collection<String>): Map<String, String> {
        if (srcs.isEmpty()) return emptyMap()
        trTidy()
        val k = uk.jj.swarm.secure.DataKey.get(appCtx)
        val byKey = srcs.associateBy { trKey(k, it) }
        val out = HashMap<String, String>()
        for (chunk in byKey.keys.chunked(200)) writableDatabase.rawQuery("SELECT src,en FROM tr_cache WHERE src IN (${chunk.joinToString(",") { "?" }})", chunk.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0); val src = byKey[key] ?: continue
                val en = try { String(uk.jj.swarm.secure.Crypto.gcmDecrypt(android.util.Base64.decode(c.getString(1) ?: "", android.util.Base64.NO_WRAP), k, "swarmpro-tr-v1:$key"), Charsets.UTF_8) } catch (e: Exception) { continue }
                out[src] = en
            }
        }
        return out
    }
    fun trPut(m: Map<String, String>) {
        if (uk.jj.swarm.secure.SecurePrefs.networkBlocked) return
        trTidy()
        val k = uk.jj.swarm.secure.DataKey.get(appCtx)
        val db = writableDatabase; db.beginTransaction()
        try {
            if (uk.jj.swarm.secure.SecurePrefs.networkBlocked) return
            val now = System.currentTimeMillis()
            for ((src, v) in m) {
                val key = trKey(k, src)
                val enc = android.util.Base64.encodeToString(uk.jj.swarm.secure.Crypto.gcmEncrypt(v.toByteArray(Charsets.UTF_8), k, "swarmpro-tr-v1:$key"), android.util.Base64.NO_WRAP)
                db.execSQL("INSERT OR REPLACE INTO tr_cache(src,en,t) VALUES(?,?,?)", arrayOf<Any>(key, enc, now))
            }
            db.execSQL("DELETE FROM tr_cache WHERE src IN (SELECT src FROM tr_cache ORDER BY t DESC LIMIT -1 OFFSET 20000)")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun dhtNeedScrape(limit: Int): List<String> = writableDatabase.rawQuery("SELECT hash FROM dht WHERE scraped=0 ORDER BY first_seen DESC LIMIT $limit", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    fun dhtSetScrape(hash: String, seeders: Int, leechers: Int) {
        writableDatabase.execSQL("UPDATE dht SET seeders=?, leechers=?, scraped=? WHERE hash=?", arrayOf<Any>(seeders, leechers, System.currentTimeMillis(), hash))
    }

    /** What the swarm itself showed when the details were fetched. Does not count as a tracker lookup. */
    fun dhtSetSwarm(hash: String, seeders: Int, leechers: Int) {
        writableDatabase.execSQL("UPDATE dht SET seeders=?, leechers=? WHERE hash=?", arrayOf<Any>(seeders, leechers, hash))
    }

    fun dhtMarkScraped(hash: String) {
        writableDatabase.execSQL("UPDATE dht SET scraped=? WHERE hash=?", arrayOf<Any>(System.currentTimeMillis(), hash))
    }

    fun dhtPrune(max: Int) {
        val n = dhtCount()
        if (n <= max) return
        val db = writableDatabase
        val cut = n - max
        db.execSQL("DELETE FROM dht_fts WHERE docid IN (SELECT id FROM dht ORDER BY first_seen ASC LIMIT $cut)")
        db.execSQL("DELETE FROM dht WHERE id IN (SELECT id FROM dht ORDER BY first_seen ASC LIMIT $cut)")
        db.execSQL("DELETE FROM dht_tried WHERE last < ?", arrayOf<Any>(System.currentTimeMillis() - 7L * 86400000))
    }

    fun dhtClear() { writableDatabase.apply { execSQL("DELETE FROM dht"); execSQL("DELETE FROM dht_fts"); execSQL("DELETE FROM dht_tried") } }

    /**
     * 1.9.7: empties the DHT index as part of an erase, gives its space back and checks that it is empty.
     * The index can be hundreds of MB. Overwriting each deleted page goes through the log first, which needs that much
     * free space again, so it is switched off here: the file is rebuilt without the old pages and cut short instead.
     * The word table is dropped and made again because deleting its rows one at a time can take minutes.
     */
    fun dhtErase(): Boolean = try {
        val db = writableDatabase
        try {
            overwriteDeleted(db, false)
            db.beginTransaction()
            try {
                db.execSQL("DROP TABLE dht_fts"); db.execSQL(DHT_WORDS)
                db.execSQL("DELETE FROM dht"); db.execSQL("DELETE FROM dht_tried")
                db.execSQL("DELETE FROM sqlite_sequence WHERE name='dht'")
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            db.execSQL("VACUUM")
        } finally { overwriteDeleted(db, true) }
        folded(db) && listOf("dht", "dht_fts", "dht_tried").all { t -> db.rawQuery("SELECT 1 FROM $t LIMIT 1", null).use { !it.moveToFirst() } }
    } catch (e: Exception) { android.util.Log.w("SwarmPro", "erase index", e); false }

    /** Folds the log back into the database and empties it. Another thread may still be finishing a read, so it waits a little. */
    private fun folded(db: SQLiteDatabase): Boolean {
        repeat(40) {
            if (db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() && it.getInt(0) == 0 }) return true
            Thread.sleep(250)
        }
        return false
    }

    /** How many index entries there are of each type. */
    fun dhtKinds(): Map<String, Long> = writableDatabase.rawQuery("SELECT kind, COUNT(*) FROM dht GROUP BY kind", null).use { c -> buildMap { while (c.moveToNext()) put(c.getString(0) ?: "", c.getLong(1)) } }

    // ---- sources (search sites)
    fun sources(): List<SourceRow> = store.read { sources.sortedBy { it.id }.map { SourceRow(it.id, it.type, it.name, it.url, it.apikey, it.enabled) } }
    fun addSource(type: String, name: String, url: String, apikey: String, enabled: Boolean = true) { store.change { sources += uk.jj.swarm.secure.PrivateStore.Source(newId(), type, name, url, apikey, enabled) } }
    fun setSourceEnabled(id: Long, on: Boolean) { store.change { sources.find { it.id == id }?.enabled = on } }
    fun deleteSource(id: Long) { store.change { sources.removeAll { it.id == id } } }

    // ---- watchlist
    fun watches(): List<WatchRow> = store.read { watches.sortedBy { it.id }.map { WatchRow(it.id, it.query, it.lastCheck, it.seen, Filter.fromJson(it.filters), it.dht) } }
    fun addWatch(q: String, f: Filter = Filter()) { store.change { watches += uk.jj.swarm.secure.PrivateStore.Watch(newId(), q, 0, "", if (f.isEmpty) "" else f.toJson(), true) } }
    fun updateWatch(id: Long, seen: String) { store.change { watches.find { it.id == id }?.let { it.seen = seen; it.lastCheck = System.currentTimeMillis() } } }
    fun deleteWatch(id: Long) { store.change { watches.removeAll { it.id == id } } }

    // ---- rss
    fun feeds(): List<RssRow> = store.read { feeds.sortedBy { it.id }.map { RssRow(it.id, it.name, it.url, it.filter, it.auto, it.lastCheck) } }
    fun addFeed(name: String, url: String, filter: String, auto: Boolean) { store.change { feeds += uk.jj.swarm.secure.PrivateStore.Feed(newId(), name, url, filter, auto, 0) } }
    fun deleteFeed(id: Long) { store.change { feeds.removeAll { it.id == id } } }
    fun touchFeed(id: Long) { store.change { feeds.find { it.id == id }?.lastCheck = System.currentTimeMillis() } }
    fun rssSeen(k: String): Boolean = store.read { k in rssSeen }
    fun rssMark(k: String) { store.change { rssSeen += k } }

    // ---- files moved out of their torrent's folder (into the gallery, or into private storage)
    fun setMoved(hash: String, idx: Int, orig: String, now: String) { store.change { moved["$hash/$idx"] = uk.jj.swarm.secure.PrivateStore.Moved(hash, idx, orig, now) } }
    fun movedFiles(): List<Triple<String, Int, String>> = store.read { moved.values.filter { it.now.isNotEmpty() }.map { Triple(it.hash, it.idx, it.now) } }
    fun clearMovedPaths(hash: String) {
        store.change { moved.entries.removeAll { it.value.hash == hash && it.value.now.isNotEmpty() } }
        check(store.flush())
    }
    fun forgetOrigin(hash: String, idx: Int) { store.change { moved.remove("$hash/$idx") } }
    fun forgetOrigins(hash: String) { store.change { moved.keys.removeAll { it.startsWith("$hash/") } } }

    // ---- 1.5: files of a torrent that were sealed into the vault or deleted (kept beside the moved records, with an
    // empty "now" so they are never taken for a moved file). The Files tab shows them, and Download all leaves them out.
    fun markGone(hash: String, idx: Int, why: String): Boolean {
        val title = store.change {
            moved["$hash/$idx"] = uk.jj.swarm.secure.PrivateStore.Moved(hash, idx, "#$why", "")
            torrents[hash]?.name.orEmpty()
        }
        return store.forgetRecords(hash = hash, title = title)
    }
    fun goneFiles(hash: String): Map<Int, String> = store.read {
        moved.values.filter { it.hash == hash && it.now.isEmpty() && it.orig.startsWith("#") }.associate { it.idx to it.orig.removePrefix("#") }
    }
    fun forgetGone(hash: String, idx: Collection<Int>) { store.change { idx.forEach { i -> moved["$hash/$i"]?.takeIf { it.now.isEmpty() && it.orig.startsWith("#") }?.let { moved.remove("$hash/$i") } } } }

    /** A file moved: its play position goes with it. */
    fun movePath(from: String, to: String) { store.change { positions.remove(from)?.let { positions[to] = it } } }
    /** Files deleted: Swarm forgets everything it knew about them. */
    fun forgetPaths(paths: Collection<String>): Boolean = store.forgetRecords(paths)

    // ---- playback positions
    fun position(path: String): Long = store.read { positions[path]?.get(0) ?: 0L }
    fun savePosition(path: String, pos: Long, dur: Long) {
        // A delayed callback from a player closing after deletion must not
        // recreate the removed path.
        store.change {
            val missing = when {
                path.startsWith("vault:") -> !java.io.File(uk.jj.swarm.secure.Vault.root(appCtx), path.substringAfter("vault:") + ".data").isFile
                path.startsWith(appCtx.filesDir.absolutePath + "/") || path.startsWith("/storage/") -> !java.io.File(path).isFile
                else -> false
            }
            positions.remove(path)
            if (!missing) positions[path] = longArrayOf(pos, dur)
        }
    }

    // ---- search history
    fun history(): List<String> = store.read { history.entries.sortedByDescending { it.value }.take(20).map { it.key } }
    fun addHistory(q: String) { store.change { history[q] = System.currentTimeMillis() } }
    fun clearHistory() {
        store.change { history.clear() }
        if (!store.flush()) Ui.say("Could not verify removal of search history. Try clearing it again.")
    }

    // ---- torrents downloaded before (for the duplicate warning)
    fun downloadedBefore(hash: String): Pair<String, Long>? = store.read { downloaded[hash] }
    fun markDownloaded(hash: String, name: String) { store.change { if (hash !in downloaded && moved.values.none { it.hash == hash && it.orig == "#deleted" }) downloaded[hash] = name.replace('\t', ' ').replace('\n', ' ') to System.currentTimeMillis() } }
}

/** Turns free text into an FTS4 MATCH expression: every word must appear, last word is a prefix. */
fun ftsQuery(q: String): String? {
    val words = q.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() }
    if (words.isEmpty()) return null
    return words.mapIndexed { i, w -> if (i == words.lastIndex) "$w*" else w }.joinToString(" ")
}
