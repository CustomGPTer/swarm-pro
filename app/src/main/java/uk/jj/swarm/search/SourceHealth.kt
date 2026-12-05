package uk.jj.swarm.search

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import uk.jj.swarm.Db
import uk.jj.swarm.Prefs
import java.io.File

/**
 * Swarm Pro: a health check for every search source (built in and your own). Each is tried with the word "ubuntu".
 * Green: results came back. Amber: slow, or it answers with nothing readable (still searched). Red: no answer, left out
 * of searches until a later check finds it working. Checked when Swarm Pro opens (at most once a day), after a source is
 * added, and with Check sources.
 */
object SourceHealth {
    enum class Health { UNKNOWN, CHECKING, GOOD, SLOW, DEAD }
    data class Check(val health: Health, val ms: Long = 0, val results: Int = -1, val at: Long = 0, val note: String = "")

    val checks = MutableStateFlow<Map<String, Check>>(emptyMap())
    val running = MutableStateFlow(false)
    @Volatile private var loaded = false
    private var file: File? = null

    /** The key a source is known by: its kind and name for built-ins, its address for your own. */
    fun keyOf(p: Provider): String = when (p) { is SiteProvider -> "url:" + p.url; is TorznabProvider -> "url:" + p.url; else -> "name:" + p.name }
    fun keyOf(r: uk.jj.swarm.SourceRow): String = "url:" + r.url
    fun keyOfBuiltIn(name: String): String = if (name == "Linux Tracker") "url:" + Search.LINUX_TRACKER_URL else "name:$name"

    fun init(ctx: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            file = File(ctx.filesDir, "source-health.json")
            val m = HashMap<String, Check>()
            try {
                val o = JSONObject(file!!.readText())
                for (k in o.keys()) { val c = o.getJSONObject(k); m[k] = Check(Health.valueOf(c.getString("h")).let { if (it == Health.CHECKING) Health.UNKNOWN else it }, c.optLong("ms"), c.optInt("n", -1), c.optLong("at"), c.optString("note")) }
            } catch (e: Exception) { }
            checks.value = m
            loaded = true
        }
    }

    private fun save() {
        try {
            val o = JSONObject()
            for ((k, c) in checks.value) if (c.health != Health.CHECKING) o.put(k, JSONObject().put("h", c.health.name).put("ms", c.ms).put("n", c.results).put("at", c.at).put("note", c.note))
            file?.writeText(o.toString())
        } catch (e: Exception) { }
    }

    fun isDead(p: Provider) = checks.value[keyOf(p)]?.health == Health.DEAD

    /** Checks every switched-on source, four at a time. [force] ignores the once-a-day gap. */
    suspend fun checkAll(ctx: Context, force: Boolean): String = withContext(Dispatchers.IO) {
        init(ctx)
        if (running.value) return@withContext "Already checking"
        if (!force && System.currentTimeMillis() - Prefs.getL("healthAt", 0) < 24 * 3600_000L) return@withContext "Checked today"
        val ps = Search.providers(ctx, includeDead = true)
        if (ps.isEmpty()) return@withContext "No sources are switched on"
        running.value = true
        Prefs.setLQuiet("healthAt", System.currentTimeMillis())
        try {
            checks.value = checks.value + ps.associate { keyOf(it) to (checks.value[keyOf(it)]?.copy(health = Health.CHECKING) ?: Check(Health.CHECKING)) }
            val gate = Semaphore(4)
            coroutineScope {
                ps.map { p -> async { gate.withPermit { val c = checkOne(ctx, p); synchronized(this@SourceHealth) { checks.value = checks.value + (keyOf(p) to c) } } } }.awaitAll()
            }
            save()
            val dead = ps.count { checks.value[keyOf(it)]?.health == Health.DEAD }
            "${ps.size} source${if (ps.size == 1) "" else "s"} checked" + if (dead > 0) " · $dead not working" else " · all answering"
        } finally { running.value = false }
    }

    /** Checks one source you have just added, so its dot shows straight away. */
    suspend fun checkRow(ctx: Context, r: uk.jj.swarm.SourceRow) = withContext(Dispatchers.IO) {
        init(ctx)
        val p = if (r.type == "torznab") TorznabProvider(r) else SiteProvider(r, ctx)
        checks.value = checks.value + (keyOf(p) to Check(Health.CHECKING))
        val c = checkOne(ctx, p)
        checks.value = checks.value + (keyOf(p) to c); save()
    }

    suspend fun checkOne(ctx: Context?, p: Provider): Check {
        val t0 = System.currentTimeMillis()
        val hits = withTimeoutOrNull(45_000) { try { p.search("ubuntu") } catch (x: Exception) { null } }
        val ms = System.currentTimeMillis() - t0
        val now = System.currentTimeMillis()
        if (hits == null || hits.isEmpty()) {
            // Nothing came back: see whether the site answers at all, so a slow or unreadable site isn't taken for a dead one.
            val probeUrl = when (p) { is SiteProvider -> p.url.replace("{query}", "ubuntu"); is TorznabProvider -> p.url; else -> "https://archive.org/" }
            val probe = Http.get(probeUrl)
            return if (probe.code in 200..399 || (probe.code in 400..499 && probe.code != 404 && probe.code != 410)) Check(Health.SLOW, ms, 0, now, "Answers, but gave no results Swarm Pro could read")
            else Check(Health.DEAD, ms, -1, now, if (probe.code == -1) "No answer" else "Error ${probe.code}")
        }
        return when {
            ms > 15_000 -> Check(Health.SLOW, ms, hits.size, now, "Slow: ${ms / 1000} seconds")
            else -> Check(Health.GOOD, ms, hits.size, now, "${hits.size} results in ${"%.1f".format(ms / 1000.0)} s")
        }
    }

    /** Forgets a removed source. */
    fun forget(r: uk.jj.swarm.SourceRow) { checks.value = checks.value - keyOf(r); save() }
}
