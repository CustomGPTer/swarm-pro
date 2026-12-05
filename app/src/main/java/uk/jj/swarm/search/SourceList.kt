package uk.jj.swarm.search

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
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
import uk.jj.swarm.Prefs
import uk.jj.swarm.SourceRow
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Swarm Pro's search-source list, kept as a plain text file on GitHub that its owner edits by hand.
 *
 * One source per line:  Name | address
 *  - Website: the address of the site's results page after searching for the word test (or with {query} where the word goes).
 *  - Torznab / Jackett / Prowlarr:  Name | address | API key   (or any address ending in /api or containing torznab).
 *  - Lines starting with # and empty lines are ignored.
 *
 * Bad edits never break the app: a line that can't be read is skipped and reported by its line number, and if a source
 * of the same name was in the last list that worked, that older copy is kept. If the whole file can't be fetched or has
 * no usable line, the last list that worked stays in use.
 */
object SourceList {
    const val DEFAULT_URL = "https://raw.githubusercontent.com/CustomGPTer/swarm-pro/main/sources.txt"
    const val EDIT_URL = "https://github.com/CustomGPTer/swarm-pro/edit/main/sources.txt"

    data class Entry(val name: String, val type: String, val url: String, val key: String, val line: Int)
    data class Problem(val line: Int, val text: String)
    enum class Health { UNKNOWN, CHECKING, GOOD, SLOW, DEAD }
    data class Check(val health: Health, val ms: Long = 0, val results: Int = -1, val at: Long = 0, val note: String = "")

    data class State(
        val entries: List<Entry> = emptyList(),
        val problems: List<Problem> = emptyList(),
        val fetchedAt: Long = 0,           // last successful download of the file
        val triedAt: Long = 0,             // last attempt
        val error: String? = null,         // why the last attempt didn't update the list
        val refreshing: Boolean = false,
        val checks: Map<String, Check> = emptyMap(),
    )

    val state = MutableStateFlow(State())
    @Volatile private var loaded = false

    val url: String get() = Prefs.getS("srcListUrl", DEFAULT_URL).ifBlank { DEFAULT_URL }
    val auto: Boolean get() = Prefs.getB("srcListAuto", true)
    fun isOn(name: String) = Prefs.getB("lsrc_on_$name", true)
    fun setOn(name: String, on: Boolean) = Prefs.setB("lsrc_on_$name", on)

    // ----------------------------------------------------------------------------------------- reading the file

    private val TORZNAB_HINT = Regex("(/api/?(\\?|$))|torznab", RegexOption.IGNORE_CASE)

    /** Reads one line. Returns the entry, or a problem in plain words. Null for blank and # lines. */
    fun parseLine(raw: String, line: Int): Any? {
        val s = raw.trim().removePrefix("﻿")
        if (s.isEmpty() || s.startsWith("#")) return null
        val parts = s.split('|').map { it.trim() }
        if (parts.size < 2) return Problem(line, "No | between the name and the address")
        val name = parts[0]
        val addr = parts[1]
        val key = parts.getOrNull(2).orEmpty()
        if (name.isEmpty()) return Problem(line, "The name is missing")
        if (name.length > 60) return Problem(line, "The name is too long (60 letters at most)")
        if (addr.isEmpty()) return Problem(line, "The address is missing for $name")
        if (!addr.startsWith("http://", true) && !addr.startsWith("https://", true)) return Problem(line, "The address for $name must start with https://")
        val host = addr.substringAfter("://").substringBefore('/').substringBefore('?')
        if (host.isEmpty() || !host.contains('.') || host.contains(' ')) return Problem(line, "The address for $name isn't a web address")
        if (addr.contains(' ')) return Problem(line, "The address for $name has a space in it")
        val torznab = key.isNotEmpty() || TORZNAB_HINT.containsMatchIn(addr)
        if (torznab) return Entry(name, "torznab", addr, key, line)
        val template = SiteReader.toTemplate(addr) ?: return Problem(line, "The address for $name has no search word. Search the site for the word test and paste that results page address")
        return Entry(name, "site", template, "", line)
    }

    /** Reads the whole file. [previous] is the last list that worked: a bad line keeps its older copy when the name matches. */
    fun parse(text: String, previous: List<Entry> = emptyList()): Pair<List<Entry>, List<Problem>> {
        val out = ArrayList<Entry>()
        val problems = ArrayList<Problem>()
        val seen = HashSet<String>()
        text.lines().forEachIndexed { i, raw ->
            val n = i + 1
            when (val r = parseLine(raw, n)) {
                is Entry -> if (seen.add(r.name.lowercase())) out += r else problems += Problem(n, "${r.name} is listed twice, so this line is skipped")
                is Problem -> {
                    val name = raw.split('|').firstOrNull()?.trim().orEmpty()
                    val old = previous.firstOrNull { it.name.equals(name, true) }
                    if (old != null && seen.add(old.name.lowercase())) { out += old.copy(line = n); problems += r.copy(text = r.text + ". Using the last version that worked") }
                    else problems += r
                }
            }
        }
        return out to problems
    }

    /** As search sources. Negative ids so they never clash with the user's own sources. */
    fun rows(): List<SourceRow> {
        ensureLoaded()
        val st = state.value
        return st.entries.mapIndexed { i, e -> SourceRow(-100L - i, e.type, e.name, e.url, e.key, isOn(e.name)) }
    }

    /** The ones a search should use: switched on, not found dead by the last check, and not already one of the user's own. */
    fun searchRows(own: List<SourceRow>): List<SourceRow> {
        val ownUrls = own.map { it.url.trim().lowercase() }.toSet()
        val checks = state.value.checks
        return rows().filter { it.enabled && checks[it.name]?.health != Health.DEAD && it.url.trim().lowercase() !in ownUrls }
    }

    // ----------------------------------------------------------------------------------------- saving

    private lateinit var dir: File
    private fun file(n: String) = File(dir, n)

    fun init(ctx: Context) {
        if (::dir.isInitialized) return
        dir = File(ctx.filesDir, "sourcelist").apply { mkdirs() }
    }

    @Synchronized fun ensureLoaded() {
        if (loaded || !::dir.isInitialized) return
        loaded = true
        val text = try { file("last-good.txt").takeIf { it.exists() }?.readText() } catch (e: Exception) { null }
        val (entries, problems) = if (text != null) parse(text) else emptyList<Entry>() to emptyList()
        val checks = HashMap<String, Check>()
        try {
            val o = JSONObject(file("checks.json").readText())
            for (k in o.keys()) { val c = o.getJSONObject(k); checks[k] = Check(Health.valueOf(c.getString("h")), c.optLong("ms"), c.optInt("n", -1), c.optLong("at"), c.optString("note")) }
        } catch (e: Exception) { }
        state.value = State(entries, problems, Prefs.getL("srcListFetched", 0), Prefs.getL("srcListTried", 0), Prefs.getS("srcListError", "").ifBlank { null }, false,
            checks.mapValues { if (it.value.health == Health.CHECKING) it.value.copy(health = Health.UNKNOWN) else it.value })
    }

    private fun saveChecks(m: Map<String, Check>) {
        try {
            val o = JSONObject()
            for ((k, c) in m) if (c.health != Health.CHECKING) o.put(k, JSONObject().put("h", c.health.name).put("ms", c.ms).put("n", c.results).put("at", c.at).put("note", c.note))
            file("checks.json").writeText(o.toString())
        } catch (e: Exception) { }
    }

    // ----------------------------------------------------------------------------------------- refreshing

    private fun fetch(u: String): Http.Resp {
        val bust = (if (u.contains('?')) "&" else "?") + "t=" + System.currentTimeMillis() / 60000
        return Http.get(u + bust)
    }

    /**
     * Downloads the list, keeps what works, then checks each source. [force] ignores the 10-minute gap between automatic
     * refreshes. Returns a short message for the screen.
     */
    suspend fun refresh(ctx: Context, force: Boolean): String = withContext(Dispatchers.IO) {
        init(ctx); ensureLoaded()
        val st0 = state.value
        if (st0.refreshing) return@withContext "Already refreshing"
        if (!force && System.currentTimeMillis() - st0.triedAt < 10 * 60_000L) return@withContext "Up to date"
        state.value = st0.copy(refreshing = true)
        val now = System.currentTimeMillis()
        Prefs.setLQuiet("srcListTried", now)
        val r = fetch(url)
        val msg: String
        if (r.code !in 200..299 || r.body == null) {
            val why = when { r.code == -1 -> "Couldn't reach GitHub. Check the connection"; r.code == 404 -> "GitHub says the list isn't there (404). Check the list address"; else -> "GitHub answered with error ${r.code}" }
            Prefs.setQuiet("srcListError", why)
            state.value = state.value.copy(triedAt = now, error = why, refreshing = false)
            msg = "$why. Still using the last list that worked."
        } else {
            val (entries, problems) = parse(r.body, st0.entries)
            if (entries.isEmpty() && st0.entries.isNotEmpty()) {
                val why = "The list on GitHub has no line Swarm Pro can read" + (problems.firstOrNull()?.let { " (line ${it.line}: ${it.text})" } ?: "")
                Prefs.setQuiet("srcListError", why)
                state.value = state.value.copy(triedAt = now, error = why, problems = problems, refreshing = false)
                msg = "$why. Still using the last list that worked."
            } else {
                // Keep the lines that worked as the new "last good" copy, rewritten from the entries so a later bad edit can fall back to them.
                try { file("last-good.txt").writeText(entries.joinToString("\n") { e -> listOf(e.name, e.url, e.key).filter { it.isNotEmpty() }.joinToString(" | ") }) } catch (e: Exception) { }
                Prefs.setLQuiet("srcListFetched", now); Prefs.setQuiet("srcListError", "")
                val keep = state.value.checks.filterKeys { k -> entries.any { it.name == k } }
                state.value = State(entries, problems, now, now, null, false, keep)
                saveChecks(keep)
                msg = "${entries.size} source${if (entries.size == 1) "" else "s"} from your list" + if (problems.isNotEmpty()) " · ${problems.size} line${if (problems.size == 1) "" else "s"} to fix" else ""
            }
        }
        try { checkAll(ctx) } catch (e: Exception) { }
        msg
    }

    /** Tries every source in the list with the word "ubuntu", four at a time. Green: results back. Amber: slow or nothing readable. Red: no answer. */
    suspend fun checkAll(ctx: Context) = coroutineScope {
        val entries = state.value.entries
        if (entries.isEmpty()) return@coroutineScope
        val gate = Semaphore(4)
        state.value = state.value.copy(checks = state.value.checks + entries.associate { it.name to (state.value.checks[it.name]?.copy(health = Health.CHECKING) ?: Check(Health.CHECKING)) })
        entries.map { e ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    val c = checkOne(ctx, e)
                    synchronized(this@SourceList) { state.value = state.value.copy(checks = state.value.checks + (e.name to c)) }
                }
            }
        }.awaitAll()
        saveChecks(state.value.checks)
    }

    suspend fun checkOne(ctx: Context?, e: Entry): Check {
        val row = SourceRow(0, e.type, e.name, e.url, e.key, true)
        val t0 = System.currentTimeMillis()
        val hits = withTimeoutOrNull(45_000) { try { (if (e.type == "torznab") TorznabProvider(row) else SiteProvider(row, ctx)).search("ubuntu") } catch (x: Exception) { null } }
        val ms = System.currentTimeMillis() - t0
        val now = System.currentTimeMillis()
        if (hits == null) {
            // No results at all: see whether the site answers, so a slow or unreadable site isn't mistaken for a dead one.
            val probe = Http.get(e.url.replace("{query}", "ubuntu"))
            return if (probe.code in 200..399) Check(Health.SLOW, ms, 0, now, "Answers, but gave no results Swarm Pro could read")
            else Check(Health.DEAD, ms, -1, now, if (probe.code == -1) "No answer" else "Error ${probe.code}")
        }
        return when {
            hits.isEmpty() -> Check(Health.SLOW, ms, 0, now, "Answers, but gave no results Swarm Pro could read")
            ms > 15_000 -> Check(Health.SLOW, ms, hits.size, now, "Slow: ${ms / 1000} seconds")
            else -> Check(Health.GOOD, ms, hits.size, now, "${hits.size} results in ${"%.1f".format(ms / 1000.0)} s")
        }
    }

    /** Daily refresh in the background, on any network. Replaced (not doubled) when called again. */
    fun schedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        if (!auto) { wm.cancelUniqueWork("sourcelist"); return }
        val req = PeriodicWorkRequestBuilder<SourceListWorker>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        wm.enqueueUniquePeriodicWork("sourcelist", ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    /** One line in the list's format, for copying a source the user added in the app into the GitHub file. */
    fun lineFor(r: SourceRow): String = listOf(r.name, r.url.replace("{query}", "test"), r.apikey).filter { it.isNotBlank() }.joinToString(" | ")
}

class SourceListWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        Prefs.init(applicationContext); SourceList.init(applicationContext)
        return try { SourceList.refresh(applicationContext, force = true); Result.success() } catch (e: Exception) { Result.retry() }
    }
}
