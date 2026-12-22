// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.search

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import uk.jj.swarm.Db
import uk.jj.swarm.Prefs
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Swarm Pro: a health check for every search source (built in and your own). Each is tried with the word "ubuntu".
 * Green: results came back. Amber: slow, or it answers with nothing readable (still searched). Red: no answer, left out
 * of searches until a later check finds it working. Run only when requested.
 *
 * The check runs on its own, apart from any screen, so leaving the Sources screen doesn't stop it. Eight sources are
 * checked at a time and each gets at most [limitMs]; the rest show "Waiting".
 */
object SourceHealth {
    enum class Health { UNKNOWN, WAITING, CHECKING, GOOD, SLOW, DEAD }
    data class Check(val health: Health, val ms: Long = 0, val results: Int = -1, val at: Long = 0, val note: String = "")

    const val AT_ONCE = 8
    /** Longest any one source may take. A var only so the tests can shorten it. */
    @Volatile var limitMs = 40_000L

    val checks = MutableStateFlow<Map<String, Check>>(emptyMap())
    val running = MutableStateFlow(false)
    /** Sources finished and the total, while a check is running. */
    val progress = MutableStateFlow(0 to 0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean(false)
    @Volatile private var loaded = false
    private var file: File? = null

    /** The key a source is known by: its kind and name for built-ins, its address for your own. */
    fun keyOf(p: Provider): String = when (p) { is SiteProvider -> "url:" + p.url; is TorznabProvider -> "url:" + p.url; else -> "name:" + p.name }
    fun keyOf(r: uk.jj.swarm.SourceRow): String = "url:" + r.url
    fun keyOfBuiltIn(name: String): String = if (name == "Linux Tracker") "url:" + Search.LINUX_TRACKER_URL else "name:$name"

    private fun inProgress(h: Health) = h == Health.CHECKING || h == Health.WAITING

    @Volatile private var app: Context? = null

    fun init(ctx: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            app = ctx.applicationContext
            file = File(ctx.filesDir, "source-health.json")
            val m = HashMap<String, Check>()
            try {
                // Swarm Pro 1.2.2: kept encrypted (it names your search sites); a plain one from before is still read.
                val o = JSONObject(uk.jj.swarm.secure.SecureFiles.readText(ctx, file!!))
                for (k in o.keys()) { val c = o.getJSONObject(k); m[k] = Check(Health.valueOf(c.getString("h")).let { if (inProgress(it)) Health.UNKNOWN else it }, c.optLong("ms"), c.optInt("n", -1), c.optLong("at"), c.optString("note")) }
            } catch (e: Exception) { }
            checks.value = m
            loaded = true
        }
    }

    @Synchronized private fun put(key: String, c: Check) { checks.value = checks.value + (key to c) }

    @Synchronized private fun save() {
        if (uk.jj.swarm.secure.SecurePrefs.networkBlocked) return
        try {
            val o = JSONObject()
            for ((k, c) in checks.value) if (!inProgress(c.health)) o.put(k, JSONObject().put("h", c.health.name).put("ms", c.ms).put("n", c.results).put("at", c.at).put("note", c.note))
            val f = file; val c = app
            if (f != null && c != null) uk.jj.swarm.secure.SecureFiles.writeText(c, f, o.toString())
        } catch (e: Exception) { }
    }

    @Synchronized internal fun erase(ctx: Context) {
        checks.value = emptyMap()
        // Detach any in-progress result before deleting its backing file.
        file = null
        app = null
        val old = File(ctx.filesDir, "source-health.json")
        check(!old.exists() || old.delete())
    }

    fun isDead(p: Provider) = checks.value[keyOf(p)]?.health == Health.DEAD

    /**
     * Checks every switched-on source, [AT_ONCE] at a time. [force] ignores the once-a-day gap. The work carries on if the
     * caller goes away (for example the Sources screen is closed); the caller just stops waiting for the summary.
     */
    internal suspend fun checkAll(ctx: Context, force: Boolean, providers: List<Provider>? = null): String {
        init(ctx)
        if (running.value) return "Already checking"
        if (!force && System.currentTimeMillis() - Prefs.getL("healthAt", 0) < 24 * 3600_000L) return "Checked today"
        return scope.async { runAll(ctx.applicationContext, providers) }.await()
    }

    private suspend fun runAll(ctx: Context, providers: List<Provider>?): String {
        if (!busy.compareAndSet(false, true)) return "Already checking"
        val ps = (providers ?: Search.providers(ctx, includeDead = true)).distinctBy { keyOf(it) }
        if (ps.isEmpty()) { busy.set(false); return "No sources are switched on" }
        val before = checks.value
        running.value = true
        progress.value = 0 to ps.size
        var finished = false
        try {
            synchronized(this) { checks.value = checks.value + ps.associate { keyOf(it) to (before[keyOf(it)]?.copy(health = Health.WAITING) ?: Check(Health.WAITING)) } }
            val gate = Semaphore(AT_ONCE)
            coroutineScope {
                ps.map { p ->
                    async {
                        gate.withPermit {
                            val k = keyOf(p)
                            put(k, (before[k] ?: Check(Health.UNKNOWN)).copy(health = Health.CHECKING))
                            put(k, checkOne(ctx, p))
                            synchronized(this@SourceHealth) { progress.value = (progress.value.first + 1) to ps.size }
                        }
                    }
                }.awaitAll()
            }
            finished = true
            Prefs.setLQuiet("healthAt", System.currentTimeMillis())
            val dead = ps.count { checks.value[keyOf(it)]?.health == Health.DEAD }
            return "${ps.size} source${if (ps.size == 1) "" else "s"} checked" + if (dead > 0) " · $dead not working" else " · all answering"
        } finally {
            // A check that was stopped part-way puts back what was known before, so nothing is left showing "Checking".
            if (!finished) synchronized(this) { checks.value = checks.value.mapValues { (k, c) -> if (inProgress(c.health)) before[k] ?: Check(Health.UNKNOWN) else c } }
            save()
            running.value = false
            busy.set(false)
        }
    }

    /** Checks one source you have just added, so its dot shows straight away. Carries on if the dialog closes. */
    fun checkRow(ctx: Context, r: uk.jj.swarm.SourceRow) {
        init(ctx)
        val app = ctx.applicationContext
        val p = if (r.type == "torznab") TorznabProvider(r) else SiteProvider(r, app)
        val k = keyOf(p)
        put(k, Check(Health.CHECKING))
        scope.launch {
            try { put(k, checkOne(app, p)) }
            finally { if (checks.value[k]?.health?.let { inProgress(it) } == true) put(k, Check(Health.UNKNOWN)); save() }
        }
    }

    /** One source, with a hard limit of [limitMs]: the network work is interrupted when the time is up. */
    suspend fun checkOne(ctx: Context?, p: Provider): Check {
        val t0 = System.currentTimeMillis()
        val code = AtomicInteger(-1)
        // The work runs apart from this check, so when the time is up the check moves on at once. A network read that
        // can't be interrupted then ends by itself within its own short limits, in the background.
        val work = scope.async {
            runInterruptible {
                try {
                    if (p is SiteProvider) p.check("ubuntu").let { (h, c) -> code.set(c); h } else p.search("ubuntu")
                } catch (x: InterruptedException) { throw x } catch (x: Exception) { emptyList() }
            }
        }
        val hits = withTimeoutOrNull(limitMs) { work.await() }
        if (hits == null) work.cancel()
        val ms = System.currentTimeMillis() - t0
        val now = System.currentTimeMillis()
        if (hits == null) {
            val c = code.get()
            return if (c != -1) Check(Health.SLOW, ms, 0, now, "Answers, but gave no results within ${limitMs / 1000} seconds")
            else Check(Health.DEAD, ms, -1, now, "No answer within ${limitMs / 1000} seconds")
        }
        if (hits.isEmpty()) {
            // Nothing came back: see whether the site answers at all, so a slow or unreadable site isn't taken for a dead one.
            val c = if (p is SiteProvider) code.get() else scope.async { Http.get(if (p is TorznabProvider) p.url else "https://archive.org/", fast = true, allowRedirect = false).code }.let { probe ->
                withTimeoutOrNull(20_000) { probe.await() } ?: -1.also { probe.cancel() }
            }
            return if (c in 200..399 || (c in 400..499 && c != 404 && c != 410)) Check(Health.SLOW, ms, 0, now, "Answers, but gave no results Swarm Pro could read")
            else Check(Health.DEAD, ms, -1, now, if (c == -1) "No answer" else "Error $c")
        }
        return when {
            ms > 20_000 -> Check(Health.SLOW, ms, hits.size, now, "Slow: ${ms / 1000} seconds")
            else -> Check(Health.GOOD, ms, hits.size, now, "${hits.size} results in ${"%.1f".format(ms / 1000.0)} s")
        }
    }

    /** Forgets a removed source. */
    fun forget(r: uk.jj.swarm.SourceRow) { synchronized(this) { checks.value = checks.value - keyOf(r) }; save() }
}
