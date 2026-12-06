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
    companion object {
        @Volatile private var inst: Db? = null
        fun get(ctx: Context): Db = inst ?: synchronized(this) { inst ?: Db(ctx.applicationContext).also { inst = it } }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
        // Deleted rows are overwritten, not just marked free, so a deleted torrent's name can't be read back later.
        try { if (android.os.Build.VERSION.SDK_INT >= 30) db.execPerConnectionSQL("PRAGMA secure_delete=ON", null) else db.rawQuery("PRAGMA secure_delete=ON", null).use { it.moveToFirst() } } catch (e: Exception) { }
    }

    /** Folds the write-ahead log back into the database, so nothing deleted lingers in the log file. */
    fun tidy() { try { writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } } catch (e: Exception) { } }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE torrents(hash TEXT PRIMARY KEY, name TEXT, added INTEGER, user_paused INTEGER DEFAULT 0, seed_done INTEGER DEFAULT 0, force_seed INTEGER DEFAULT 0, sorted INTEGER DEFAULT 0, completed INTEGER DEFAULT 0, source TEXT DEFAULT '')")
        db.execSQL("CREATE TABLE dht(id INTEGER PRIMARY KEY AUTOINCREMENT, hash TEXT UNIQUE, name TEXT, size INTEGER, nfiles INTEGER, files TEXT, first_seen INTEGER, seeders INTEGER DEFAULT -1, leechers INTEGER DEFAULT -1, scraped INTEGER DEFAULT 0)")
        db.execSQL("CREATE INDEX dht_seen ON dht(first_seen)")
        db.execSQL("CREATE VIRTUAL TABLE dht_fts USING fts4(name, files, tokenize=unicode61)")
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
    fun torrents(): List<TRow> = writableDatabase.rawQuery("SELECT hash,name,added,user_paused,seed_done,force_seed,sorted,completed,source FROM torrents ORDER BY added DESC", null).use { c ->
        buildList { while (c.moveToNext()) add(TRow(c.getString(0), c.getString(1) ?: "", c.getLong(2), c.getInt(3) != 0, c.getInt(4) != 0, c.getInt(5) != 0, c.getInt(6) != 0, c.getInt(7) != 0, c.getString(8) ?: "")) }
    }

    fun saveTorrent(r: TRow) {
        val v = ContentValues().apply {
            put("hash", r.hash); put("name", r.name); put("added", r.added); put("user_paused", if (r.userPaused) 1 else 0)
            put("seed_done", if (r.seedDone) 1 else 0); put("force_seed", if (r.forceSeed) 1 else 0)
            put("sorted", if (r.sorted) 1 else 0); put("completed", if (r.completed) 1 else 0); put("source", r.source)
        }
        writableDatabase.insertWithOnConflict("torrents", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteTorrent(hash: String) { writableDatabase.delete("torrents", "hash=?", arrayOf(hash)) }

    // ---- DHT index
    fun dhtHas(hash: String): Boolean = writableDatabase.rawQuery("SELECT 1 FROM dht WHERE hash=?", arrayOf(hash)).use { it.moveToFirst() }

    fun dhtTries(hash: String): Int = writableDatabase.rawQuery("SELECT tries FROM dht_tried WHERE hash=?", arrayOf(hash)).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun dhtMarkTried(hash: String) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO dht_tried(hash,tries,last) VALUES(?, COALESCE((SELECT tries FROM dht_tried WHERE hash=?),0)+1, ?)", arrayOf<Any>(hash, hash, System.currentTimeMillis()))
    }

    fun dhtInsert(hash: String, name: String, size: Long, nfiles: Int, files: String): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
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
    fun trGet(srcs: Collection<String>): Map<String, String> {
        if (srcs.isEmpty()) return emptyMap()
        val out = HashMap<String, String>()
        for (chunk in srcs.chunked(200)) writableDatabase.rawQuery("SELECT src,en FROM tr_cache WHERE src IN (${chunk.joinToString(",") { "?" }})", chunk.toTypedArray()).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getString(1) ?: ""
        }
        return out
    }
    fun trPut(m: Map<String, String>) {
        val db = writableDatabase; db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            for ((k, v) in m) db.execSQL("INSERT OR REPLACE INTO tr_cache(src,en,t) VALUES(?,?,?)", arrayOf<Any>(k, v, now))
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

    /** How many index entries there are of each type. */
    fun dhtKinds(): Map<String, Long> = writableDatabase.rawQuery("SELECT kind, COUNT(*) FROM dht GROUP BY kind", null).use { c -> buildMap { while (c.moveToNext()) put(c.getString(0) ?: "", c.getLong(1)) } }

    // ---- sources
    fun sources(): List<SourceRow> = writableDatabase.rawQuery("SELECT id,type,name,url,apikey,enabled FROM sources ORDER BY id", null).use { c ->
        buildList { while (c.moveToNext()) add(SourceRow(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4) ?: "", c.getInt(5) != 0)) }
    }
    fun addSource(type: String, name: String, url: String, apikey: String) {
        writableDatabase.insert("sources", null, ContentValues().apply { put("type", type); put("name", name); put("url", url); put("apikey", apikey); put("enabled", 1) })
    }
    fun setSourceEnabled(id: Long, on: Boolean) { writableDatabase.execSQL("UPDATE sources SET enabled=? WHERE id=?", arrayOf<Any>(if (on) 1 else 0, id)) }
    fun deleteSource(id: Long) { writableDatabase.delete("sources", "id=?", arrayOf(id.toString())) }

    // ---- watchlist
    fun watches(): List<WatchRow> = writableDatabase.rawQuery("SELECT id,query,last_check,seen,filters,dht FROM watch ORDER BY id", null).use { c ->
        buildList { while (c.moveToNext()) add(WatchRow(c.getLong(0), c.getString(1), c.getLong(2), c.getString(3) ?: "", Filter.fromJson(c.getString(4)), c.isNull(5) || c.getInt(5) != 0)) }
    }
    fun addWatch(q: String, f: Filter = Filter()) { writableDatabase.insert("watch", null, ContentValues().apply { put("query", q); put("filters", if (f.isEmpty) "" else f.toJson()); put("dht", 1) }) }
    fun updateWatch(id: Long, seen: String) { writableDatabase.execSQL("UPDATE watch SET seen=?, last_check=? WHERE id=?", arrayOf<Any>(seen, System.currentTimeMillis(), id)) }
    fun deleteWatch(id: Long) { writableDatabase.delete("watch", "id=?", arrayOf(id.toString())) }

    // ---- rss
    fun feeds(): List<RssRow> = writableDatabase.rawQuery("SELECT id,name,url,filter,auto,last_check FROM rss ORDER BY id", null).use { c ->
        buildList { while (c.moveToNext()) add(RssRow(c.getLong(0), c.getString(1), c.getString(2), c.getString(3) ?: "", c.getInt(4) != 0, c.getLong(5))) }
    }
    fun addFeed(name: String, url: String, filter: String, auto: Boolean) {
        writableDatabase.insert("rss", null, ContentValues().apply { put("name", name); put("url", url); put("filter", filter); put("auto", if (auto) 1 else 0) })
    }
    fun deleteFeed(id: Long) { writableDatabase.delete("rss", "id=?", arrayOf(id.toString())) }
    fun touchFeed(id: Long) { writableDatabase.execSQL("UPDATE rss SET last_check=? WHERE id=?", arrayOf<Any>(System.currentTimeMillis(), id)) }
    fun rssSeen(k: String): Boolean = writableDatabase.rawQuery("SELECT 1 FROM rss_seen WHERE k=?", arrayOf(k)).use { it.moveToFirst() }
    fun rssMark(k: String) { writableDatabase.execSQL("INSERT OR IGNORE INTO rss_seen(k) VALUES(?)", arrayOf(k)) }

    // ---- files moved out of their torrent's folder (into the gallery, or into private storage)
    fun setMoved(hash: String, idx: Int, orig: String, now: String) { writableDatabase.execSQL("INSERT OR REPLACE INTO moved(hash,idx,orig,now) VALUES(?,?,?,?)", arrayOf<Any>(hash, idx, orig, now)) }
    fun movedFiles(): List<Triple<String, Int, String>> = writableDatabase.rawQuery("SELECT hash,idx,now FROM moved WHERE now IS NOT NULL", null).use { c ->
        buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getInt(1), c.getString(2))) }
    }
    fun forgetOrigin(hash: String, idx: Int) { writableDatabase.execSQL("DELETE FROM moved WHERE hash=? AND idx=?", arrayOf<Any>(hash, idx)) }
    fun forgetOrigins(hash: String) { writableDatabase.execSQL("DELETE FROM moved WHERE hash=?", arrayOf<Any>(hash)) }

    /** A file moved: its play position goes with it. */
    fun movePath(from: String, to: String) { writableDatabase.execSQL("UPDATE OR REPLACE positions SET path=? WHERE path=?", arrayOf<Any>(to, from)) }
    /** Files deleted: Swarm forgets everything it knew about them. */
    fun forgetPaths(paths: Collection<String>) {
        for (chunk in paths.chunked(200)) writableDatabase.execSQL("DELETE FROM positions WHERE path IN (${chunk.joinToString(",") { "?" }})", chunk.toTypedArray())
    }

    // ---- playback positions
    fun position(path: String): Long = writableDatabase.rawQuery("SELECT pos FROM positions WHERE path=?", arrayOf(path)).use { if (it.moveToFirst()) it.getLong(0) else 0 }
    fun savePosition(path: String, pos: Long, dur: Long) { writableDatabase.execSQL("INSERT OR REPLACE INTO positions(path,pos,dur) VALUES(?,?,?)", arrayOf<Any>(path, pos, dur)) }

    // ---- search history
    fun history(): List<String> = writableDatabase.rawQuery("SELECT q FROM history ORDER BY t DESC LIMIT 20", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    fun addHistory(q: String) { writableDatabase.execSQL("INSERT OR REPLACE INTO history(q,t) VALUES(?,?)", arrayOf<Any>(q, System.currentTimeMillis())) }
    fun clearHistory() { writableDatabase.execSQL("DELETE FROM history") }
}

/** Turns free text into an FTS4 MATCH expression: every word must appear, last word is a prefix. */
fun ftsQuery(q: String): String? {
    val words = q.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotBlank() }
    if (words.isEmpty()) return null
    return words.mapIndexed { i, w -> if (i == words.lastIndex) "$w*" else w }.joinToString(" ")
}
