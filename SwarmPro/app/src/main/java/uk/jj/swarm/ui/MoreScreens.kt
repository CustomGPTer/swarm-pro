// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
@file:OptIn(ExperimentalMaterial3Api::class)

package uk.jj.swarm.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.navigation.NavHostController
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.libtorrent4j.LibTorrent
import uk.jj.swarm.Actions
import uk.jj.swarm.BuildConfig
import uk.jj.swarm.Db
import uk.jj.swarm.Fmt
import uk.jj.swarm.Prefs
import uk.jj.swarm.RssRow
import uk.jj.swarm.SourceRow
import uk.jj.swarm.Ui
import uk.jj.swarm.WatchRow
import uk.jj.swarm.WatchWorker
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.hasAllFiles
import uk.jj.swarm.search.Search
import uk.jj.swarm.search.SiteProvider
import uk.jj.swarm.search.SiteReader
import uk.jj.swarm.search.TorznabProvider
import java.io.File
import uk.jj.swarm.search.SourceHealth
import uk.jj.swarm.search.SourceHealth.Health as H

// ------------------------------------------------------------------------------------------- sources

@Composable
fun SourcesScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<SourceRow>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    var add by remember { mutableStateOf(false) }
    LaunchedEffect(reload) { rows = withContext(Dispatchers.IO) { Db.get(ctx).sources() } }
    var csvReport by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    // Sources backup as a CSV file (1.5.x): save on one phone, load on a new install. The same file works in Swarm and Swarm Pro.
    val saveCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { u ->
        if (u != null) scope.launch(Dispatchers.IO) {
            val n = Db.get(ctx).sources().size
            try { ctx.contentResolver.openOutputStream(u, "wt")?.use { it.write(uk.jj.swarm.search.SourcesCsv.write(Db.get(ctx).sources()).toByteArray()) } ?: error("no stream"); Ui.say(if (n == 1) "Saved 1 source to the CSV file" else "Saved $n sources to the CSV file") }
            catch (e: Exception) { Ui.say("Could not save the CSV file") }
        }
    }
    val loadCsv = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) scope.launch(Dispatchers.IO) {
            val text = try { ctx.contentResolver.openInputStream(u)?.use { it.readBytes().take(2_000_000).toByteArray().decodeToString() } } catch (e: Exception) { null }
            if (text == null) { Ui.say("Could not read that file"); return@launch }
            val parsed = uk.jj.swarm.search.SourcesCsv.parse(text)
            val db = Db.get(ctx)
            val (fresh, already) = uk.jj.swarm.search.SourcesCsv.newOnly(parsed.entries, db.sources())
            fresh.forEach { e -> db.addSource(e.type, e.name, e.url, e.apikey); if (!e.enabled) db.sources().lastOrNull { it.url == e.url }?.let { db.setSourceEnabled(it.id, false) } }
            val msg = uk.jj.swarm.search.SourcesCsv.summary(fresh.size, already, parsed.skipped)
            withContext(Dispatchers.Main) { reload++; if (parsed.skipped.isNotEmpty() || (fresh.isEmpty() && already == 0)) csvReport = msg to parsed.skipped else Ui.say(msg) }
        }
    }
    val checks by SourceHealth.checks.collectAsState()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { SourceHealth.init(ctx) } }

    BackPage("Search sources", { nav.popBackStack() }, actions = { IconButton(onClick = { add = true }) { Icon(Icons.Filled.Add, "Add a source") } }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Banner("Swarm Pro comes with open catalogues only. Any source you add is your choice. Many sites list material that is not free to share, so only download what you have the right to.", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
            HelpLink(nav, "How to add a source", "Step by step: a website, or a Torznab / Jackett address", "website")
            HealthCard()
            SectionTitle(null, "Built in")
            Search.BUILT_IN.forEach { (name, desc) -> Row(verticalAlignment = Alignment.CenterVertically) { HealthDot(checks[SourceHealth.keyOfBuiltIn(name)], Modifier.padding(start = 22.dp)); Box(Modifier.weight(1f)) { SwitchRow(name, "src_$name", true, checks[SourceHealth.keyOfBuiltIn(name)].line(desc)) } } }
            SectionTitle(null, "Your sources")
            if (rows.isEmpty()) Text("None yet. Tap + to add a Jackett or Torznab address, or an ordinary website address.", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 6.dp))
            rows.forEach { r ->
                Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    HealthDot(checks[SourceHealth.keyOf(r)], Modifier.padding(end = 12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(r.name, fontSize = 16.sp)
                        Text(checks[SourceHealth.keyOf(r)].line((if (r.type == "torznab") "Torznab / Jackett · " else "Website · ") + r.url), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        // 1.7: an http:// source outside the home network: what you search for through it can be read on the way.
                        if (uk.jj.swarm.engine.PlainHttp.risky(r.url)) Text("Not encrypted (http://): your Wi-Fi or internet provider can see what you search for through it. Remove it and add the https:// address if the site has one.", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                    Switch(r.enabled, { on -> scope.launch(Dispatchers.IO) { Db.get(ctx).setSourceEnabled(r.id, on); reload++ } })
                    IconButton(onClick = { scope.launch(Dispatchers.IO) { Db.get(ctx).deleteSource(r.id); SourceHealth.forget(r); reload++ } }) { Icon(Icons.Filled.Delete, "Remove") }
                }
            }
            Button(onClick = { add = true }, modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp), shape = RoundedCornerShape(24.dp)) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(6.dp)); Text("Add a source") }
            SectionTitle(Icons.Filled.ImportExport, "Back up your sources")
            Text("Save your sources to a CSV file, then load it on a new install or another phone so you don't have to type them in again. The file works in Swarm and Swarm Pro, and opens in any spreadsheet. It includes any Jackett API keys, so keep it somewhere private.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp))
            Row(Modifier.padding(horizontal = 22.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(enabled = rows.isNotEmpty(), onClick = { saveCsv.launch("swarm-pro-sources.csv") }, shape = RoundedCornerShape(24.dp)) { Icon(Icons.Filled.FileDownload, null); Spacer(Modifier.width(6.dp)); Text("Save as CSV") }
                OutlinedButton(onClick = { loadCsv.launch(arrayOf("text/csv", "text/comma-separated-values", "application/csv", "text/plain", "*/*")) }, shape = RoundedCornerShape(24.dp)) { Icon(Icons.Filled.FileUpload, null); Spacer(Modifier.width(6.dp)); Text("Load a CSV") }
            }
        }
    }
    if (add) AddSourceDialog({ add = false }) { add = false; reload++ }
    csvReport?.let { (msg, skipped) ->
        AlertDialog(onDismissRequest = { csvReport = null }, title = { Text(msg) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (skipped.isEmpty()) Text("Nothing in that file looked like a source. Each line needs an address starting with http:// or https://.", fontSize = 14.sp)
                else { Text("These lines were left out:", fontSize = 14.sp); skipped.take(30).forEach { Text("• $it", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp)) }; if (skipped.size > 30) Text("…and ${skipped.size - 30} more", fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
            }
        }, confirmButton = { TextButton(onClick = { csvReport = null }) { Text("OK") } })
    }
}


/** Swarm Pro: green, amber or red dot for a source's last health check. */
@Composable
private fun HealthDot(c: SourceHealth.Check?, modifier: Modifier = Modifier) {
    val col = when (c?.health) { H.GOOD -> androidx.compose.ui.graphics.Color(0xFF2E9E5B); H.SLOW -> androidx.compose.ui.graphics.Color(0xFFF59E0B); H.DEAD -> androidx.compose.ui.graphics.Color(0xFFD32F2F); else -> MaterialTheme.colorScheme.outline }
    Box(modifier.size(10.dp), contentAlignment = Alignment.Center) {
        if (c?.health == H.CHECKING) CircularProgressIndicator(Modifier.size(10.dp), strokeWidth = 2.dp)
        else Box(Modifier.size(10.dp).clip(CircleShape).background(col))
    }
}

private fun SourceHealth.Check?.line(otherwise: String): String = when (this?.health) {
    H.GOOD -> "Working · $note"
    H.SLOW -> "Slow or unreadable · $note"
    H.DEAD -> "Not working · $note. Left out of searches until it works again"
    H.CHECKING -> "Checking…"
    H.WAITING -> "Waiting to be checked"
    else -> otherwise
}

/** Swarm Pro: when the sources were last checked, and the Check sources button. */
@Composable
private fun HealthCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val running by SourceHealth.running.collectAsState()
    val checks by SourceHealth.checks.collectAsState()
    val at = remember(running) { Prefs.getL("healthAt", 0) }
    val dead = checks.values.count { it.health == H.DEAD }
    val progress by SourceHealth.progress.collectAsState()
    Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(when { running -> "Checking sources: ${progress.first} of ${progress.second} done"; at == 0L -> "Not checked yet"; else -> "Checked ${Fmt.age(at)}" + if (dead > 0) " · $dead not working" else "" }, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text("Green: working. Amber: slow, or nothing readable came back. Red: no answer, so it's left out of searches until it works again. Swarm Pro checks once a day by itself, eight sources at a time, and carries on if you leave this screen.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
            if (running) LinearProgressIndicator({ if (progress.second == 0) 0f else progress.first.toFloat() / progress.second }, Modifier.fillMaxWidth().padding(top = 8.dp))
            Button(enabled = !running, onClick = { scope.launch { Ui.say(SourceHealth.checkAll(ctx.applicationContext, force = true)) } }, shape = RoundedCornerShape(24.dp), modifier = Modifier.padding(top = 8.dp)) { Icon(Icons.Filled.Refresh, null); Spacer(Modifier.width(6.dp)); Text("Check sources") }
        }
    }
}

@Composable
private fun AddSourceDialog(onClose: () -> Unit, onSaved: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var type by remember { mutableStateOf("site") }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    // 1.7: an http:// address outside the home network gets a warning first, with the https:// form offered if it works.
    var plainWarned by remember { mutableStateOf<String?>(null) }
    var httpsAlt by remember { mutableStateOf<String?>(null) }

    fun row(): SourceRow? {
        val u = url.trim()
        if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) { status = "The address must start with http:// or https://"; return null }
        val finalUrl = if (type == "site") SiteReader.toTemplate(u) ?: run { status = "Search the site for the word test first, then paste the address of that results page. Swarm Pro needs to see where the search word goes."; return null } else u
        val n = name.trim().ifBlank { try { Uri.parse(u).host ?: "Source" } catch (e: Exception) { "Source" } }
        return SourceRow(0, type, n, finalUrl, key.trim(), true)
    }

    AlertDialog(onDismissRequest = onClose, title = { Text("Add a source") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(type == "site", { type = "site"; status = "" }, { Text("Website") })
                FilterChip(type == "torznab", { type = "torznab"; status = "" }, { Text("Torznab / Jackett") })
            }
            Text(if (type == "torznab") "Paste the Torznab feed address and API key from Jackett or Prowlarr, or a site's own Torznab address."
                else "Search the site in your browser for the word test, then paste the address of the results page here.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 8.dp))
            OutlinedTextField(name, { name = it }, label = { Text("Name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(url, { url = it; status = "" }, label = { Text(if (type == "torznab") "Torznab address" else "Results page address") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            if (type == "torznab") OutlinedTextField(key, { key = it }, label = { Text("API key") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            if (status.isNotBlank()) Text(status, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp))
            if (plainWarned == url.trim() && uk.jj.swarm.engine.PlainHttp.risky(url)) {
                Text(uk.jj.swarm.engine.PlainHttp.WARNING + (if (httpsAlt != null) " This site works with https://." else " This site didn't answer on https://, so it may only have http://."),
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                if (httpsAlt != null) TextButton(onClick = { url = httpsAlt!!; httpsAlt = null; plainWarned = null }) { Text("Use https:// instead") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        }
    }, confirmButton = {
        val warned = plainWarned == url.trim() && uk.jj.swarm.engine.PlainHttp.risky(url)
        TextButton(enabled = !busy, onClick = {
            val r = row() ?: return@TextButton
            if (uk.jj.swarm.engine.PlainHttp.risky(url) && plainWarned != url.trim()) {
                val u = url.trim(); busy = true
                scope.launch { httpsAlt = withContext(Dispatchers.IO) { uk.jj.swarm.engine.PlainHttp.httpsWorks(u) }; plainWarned = u; busy = false }
                return@TextButton
            }
            scope.launch(Dispatchers.IO) { Db.get(ctx).addSource(r.type, r.name, r.url, r.apikey); try { SourceHealth.checkRow(ctx.applicationContext, r) } catch (e: Exception) { }; withContext(Dispatchers.Main) { onSaved() } }
        }) { Text(if (warned) "Keep http:// and save" else "Save") }
    }, dismissButton = {
        Row {
            TextButton(enabled = !busy, onClick = {
                val r = row() ?: return@TextButton
                busy = true; status = "Testing with the word \"ubuntu\"…"
                scope.launch(Dispatchers.IO) {
                    val found = try { (if (r.type == "torznab") TorznabProvider(r) else SiteProvider(r, ctx)).search("ubuntu") } catch (e: Exception) { null }
                    val n = found?.size ?: -1
                    val pageOnly = found != null && found.isNotEmpty() && found.all { it.pageOnly }
                    status = when { pageOnly -> "Working: $n results came back. This site keeps its download links on each result's own page, so Swarm Pro opens that page when you tap Download."; n > 0 -> "Working: $n results came back."; n == 0 -> "It answered but gave no results Swarm Pro could read. Check the address" + (if (r.type == "torznab") " and key." else ", or try the site's results page for another word."); else -> "Could not reach it." }
                    busy = false
                }
            }) { Text("Test") }
            TextButton(onClick = onClose) { Text("Cancel") }
        }
    })
}

// ------------------------------------------------------------------------------------------- rss + watchlist

@Composable
fun RssScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<RssRow>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    var add by remember { mutableStateOf(false) }
    LaunchedEffect(reload) { rows = withContext(Dispatchers.IO) { Db.get(ctx).feeds() } }
    BackPage("RSS feeds", { nav.popBackStack() }, actions = {
        IconButton(onClick = { WorkManager.getInstance(ctx).enqueue(OneTimeWorkRequestBuilder<WatchWorker>().build()); Ui.say("Checking feeds and watchlist now") }) { Icon(Icons.Filled.Refresh, "Check now") }
        IconButton(onClick = { add = true }) { Icon(Icons.Filled.Add, "Add a feed") }
    }) {
        Text("A feed is a list a site publishes of its newest torrents. Swarm Pro checks each feed about once an hour. New items that match your filter are downloaded automatically, or just notified, as you choose.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp))
        if (rows.isEmpty()) EmptyState("No feeds yet.", "Tap + to add one.")
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            rows.forEach { r ->
                Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(r.name, fontSize = 16.sp)
                        Text(r.url, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (uk.jj.swarm.engine.PlainHttp.risky(r.url)) Text("Not encrypted (http://): your Wi-Fi or internet provider can see this feed. Use its https:// address if it has one.", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        Text((if (r.filter.isBlank()) "Everything" else "Filter: ${r.filter}") + " · " + (if (r.auto) "downloads automatically" else "notifies only") + " · checked " + (if (r.lastCheck > 0) Fmt.age(r.lastCheck) else "never"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { scope.launch(Dispatchers.IO) { Db.get(ctx).deleteFeed(r.id); reload++ } }) { Icon(Icons.Filled.Delete, "Remove") }
                }
            }
        }
    }
    if (add) {
        var name by remember { mutableStateOf("") }; var url by remember { mutableStateOf("") }; var filter by remember { mutableStateOf("") }; var auto by remember { mutableStateOf(false) }
        var plainWarned by remember { mutableStateOf<String?>(null) }; var httpsAlt by remember { mutableStateOf<String?>(null) }; var busy by remember { mutableStateOf(false) }
        val warned = plainWarned == url.trim() && uk.jj.swarm.engine.PlainHttp.risky(url)
        AlertDialog(onDismissRequest = { add = false }, title = { Text("Add a feed") }, text = {
            Column {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                OutlinedTextField(url, { url = it }, label = { Text("Feed address") }, singleLine = true, modifier = Modifier.padding(top = 6.dp))
                OutlinedTextField(filter, { filter = it }, label = { Text("Filter (optional)") }, singleLine = true, modifier = Modifier.padding(top = 6.dp))
                Text("Words that must all appear in the title. Put - in front of a word to exclude it. Empty means everything.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) { Text("Download matches automatically", modifier = Modifier.weight(1f)); Switch(auto, { auto = it }) }
                Text("Items already in the feed when you add it are skipped. Only new ones count.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (warned) {
                    Text(uk.jj.swarm.engine.PlainHttp.WARNING + (if (httpsAlt != null) " This feed works with https://." else " This feed didn't answer on https://, so it may only have http://."),
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                    if (httpsAlt != null) TextButton(onClick = { url = httpsAlt!!; httpsAlt = null; plainWarned = null }) { Text("Use https:// instead") }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            }
        }, confirmButton = { TextButton(enabled = !busy, onClick = {
            if (!url.trim().startsWith("http")) { Ui.say("The feed address must start with http:// or https://"); return@TextButton }
            if (uk.jj.swarm.engine.PlainHttp.risky(url) && plainWarned != url.trim()) {
                val u = url.trim(); busy = true
                scope.launch { httpsAlt = withContext(Dispatchers.IO) { uk.jj.swarm.engine.PlainHttp.httpsWorks(u) }; plainWarned = u; busy = false }
                return@TextButton
            }
            scope.launch(Dispatchers.IO) { Db.get(ctx).addFeed(name.trim().ifBlank { "Feed" }, url.trim(), filter.trim(), auto); reload++ }; add = false
        }) { Text(if (warned) "Keep http:// and save" else "Save") } },
            dismissButton = { TextButton(onClick = { add = false }) { Text("Cancel") } })
    }
}

@Composable
fun WatchScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<WatchRow>>(emptyList()) }
    var reload by remember { mutableIntStateOf(0) }
    var add by remember { mutableStateOf(false) }
    LaunchedEffect(reload) { rows = withContext(Dispatchers.IO) { Db.get(ctx).watches() } }
    BackPage("Watchlist", { nav.popBackStack() }, actions = { IconButton(onClick = { add = true }) { Icon(Icons.Filled.Add, "Add") } }) {
        Text("Saved searches. About once an hour Swarm Pro runs each one across your sources and your DHT index, with the filters it was saved with, and sends a notification when something new appears.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp))
        if (rows.isEmpty()) EmptyState("Nothing on your watchlist.", "Tap the bell on any search, in Search or the DHT tab, to add it.")
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            rows.forEach { r ->
                Row(Modifier.fillMaxWidth().clickable { SearchState.loadFilter(); SearchState.useFilter(r.filter); SearchState.run(ctx, r.query); Ui.tab.value = 1; nav.popBackStack() }.padding(start = 22.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.NotificationsActive, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(r.query.ifBlank { "Anything new" }, fontSize = 16.sp)
                        if (!r.filter.isEmpty) Text(r.filter.summary(), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        Text("Checked " + if (r.lastCheck > 0) Fmt.age(r.lastCheck) else "never", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { scope.launch(Dispatchers.IO) { Db.get(ctx).deleteWatch(r.id); reload++ } }) { Icon(Icons.Filled.Delete, "Remove") }
                }
            }
        }
    }
    if (add) {
        var q by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { add = false }, title = { Text("Watch a search") }, text = { OutlinedTextField(q, { q = it }, label = { Text("Search words") }, singleLine = true) },
            confirmButton = { TextButton(onClick = { if (q.isNotBlank()) scope.launch(Dispatchers.IO) { Db.get(ctx).addWatch(q.trim()); reload++ }; add = false }) { Text("Save") } }, dismissButton = { TextButton(onClick = { add = false }) { Text("Cancel") } })
    }
}

// ------------------------------------------------------------------------------------------- create

/** Turns a Storage Access Framework pick into an ordinary path on the phone's main storage. */
private fun pathOf(uri: Uri, tree: Boolean): String? = try {
    val id = if (tree) DocumentsContract.getTreeDocumentId(uri) else DocumentsContract.getDocumentId(uri)
    when {
        id.startsWith("primary:") -> "/storage/emulated/0/" + id.removePrefix("primary:")
        id.startsWith("raw:") -> id.removePrefix("raw:")
        id.contains(':') -> "/storage/" + id.substringBefore(':') + "/" + id.substringAfter(':')
        else -> null
    }
} catch (e: Exception) { null }

@Composable
fun CreateScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var path by remember { mutableStateOf("") }
    var trackers by remember { mutableStateOf(Prefs.trackers) }
    var comment by remember { mutableStateOf("") }
    var priv by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var magnet by remember { mutableStateOf<String?>(null) }
    var qr by remember { mutableStateOf(false) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) path = pathOf(u, false) ?: run { Ui.say("Pick a file from the phone's own storage"); "" } }
    val pickDir = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u -> if (u != null) path = pathOf(u, true) ?: run { Ui.say("Pick a folder from the phone's own storage"); "" } }

    BackPage("Create a torrent", { nav.popBackStack() }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 14.dp)) {
            Text("Makes a torrent from a file or folder of your own, starts seeding it from where it is, and gives you a magnet link to share.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!hasAllFiles()) Text("File access is off, so Swarm Pro may not be able to read the file. Allow it in Settings.", fontSize = 13.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
            Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pickFile.launch(arrayOf("*/*")) }) { Icon(Icons.Filled.Description, null); Spacer(Modifier.width(6.dp)); Text("Pick a file") }
                OutlinedButton(onClick = { pickDir.launch(null) }) { Icon(Icons.Filled.Folder, null); Spacer(Modifier.width(6.dp)); Text("Pick a folder") }
            }
            if (path.isNotBlank()) Text(path.replace("/storage/emulated/0/", "Phone storage/"), fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 10.dp))
            OutlinedTextField(trackers, { trackers = it }, label = { Text("Trackers, one per line") }, minLines = 3, maxLines = 6, modifier = Modifier.fillMaxWidth().padding(top = 14.dp))
            OutlinedTextField(comment, { comment = it }, label = { Text("Comment (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("Private torrent"); Text("Peers are found only through the trackers above, not DHT", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Switch(priv, { priv = it })
            }
            Button(enabled = path.isNotBlank() && !busy, onClick = {
                busy = true; magnet = null
                scope.launch(Dispatchers.IO) {
                    val f = File(path)
                    val m = if (!f.exists() || !f.canRead()) null else Engine.create(f, trackers.lines().map { it.trim() }.filter { it.isNotBlank() }, priv, comment.trim())
                    magnet = m; busy = false
                    Ui.say(if (m != null) "Torrent created and seeding" else "Could not read that file or folder")
                }
            }, modifier = Modifier.fillMaxWidth().padding(top = 16.dp), shape = RoundedCornerShape(24.dp)) { Text(if (busy) "Working… big files take a while" else "Create and seed") }
            magnet?.let { m ->
                Text("Magnet link", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 18.dp))
                Text(m, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { Actions.copy(ctx, m, "Magnet link copied") }) { Text("Copy") }
                    FilledTonalButton(onClick = { Actions.share(ctx, m) }) { Text("Share") }
                    FilledTonalButton(onClick = { qr = true }) { Text("QR") }
                }
                Text("The .torrent file was saved next to the original.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
    if (qr && magnet != null) QrDialog(magnet!!) { qr = false }
}

// ------------------------------------------------------------------------------------------- about + backup

@Composable
fun AboutScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val crashFile = remember { File(ctx.filesDir, "crash.txt") }
    var crash by remember { mutableStateOf(if (crashFile.exists()) crashFile.readText() else "") }
    var showCrash by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u ->
        if (u != null) scope.launch(Dispatchers.IO) { try { ctx.contentResolver.openOutputStream(u)?.use { it.write(Actions.exportJson(ctx).toByteArray()) }; Ui.say("Backup file saved") } catch (e: Exception) { Ui.say("Could not save the backup file") } }
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) scope.launch(Dispatchers.IO) { val t = try { ctx.contentResolver.openInputStream(u)?.use { it.readBytes().decodeToString() } } catch (e: Exception) { null }; Ui.say(if (t == null) "Could not read that file" else Actions.importJson(ctx, t)) }
    }
    val engine = remember { try { LibTorrent.version() } catch (e: Throwable) { "?" } }
    val update by uk.jj.swarm.Updater.available.collectAsState()
    var checking by remember { mutableStateOf(false) }

    BackPage("About and backup", { nav.popBackStack() }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Row(Modifier.padding(22.dp), verticalAlignment = Alignment.CenterVertically) {
                Honeycomb(Modifier.size(84.dp, 64.dp)); Spacer(Modifier.width(12.dp))
                Column { Text("Swarm Pro", fontSize = 24.sp, fontWeight = FontWeight.Bold); Text("Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · libtorrent $engine", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant); Text(uk.jj.swarm.TorusLinks.DEVELOPER, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            SectionTitle(Icons.Filled.Backup, "Backup")
            var backupNote by remember { mutableStateOf(false) }
            ValueRow("Save a backup file", "", "Your torrent list, sources, feeds, watchlist and settings in one file") { backupNote = true }
            if (backupNote) AlertDialog(onDismissRequest = { backupNote = false }, title = { Text("Save a backup file") },
                text = { Text("This file isn't encrypted. It lists your torrents, saved searches and feeds, and your search sources with their API keys. Keep it somewhere private, and delete it once you've restored it. Your app lock, vault and proxy password are never put in it.") },
                confirmButton = { TextButton(onClick = { backupNote = false; export.launch("swarm-backup.json") }) { Text("Save") } },
                dismissButton = { TextButton(onClick = { backupNote = false }) { Text("Cancel") } })
            ValueRow("Restore from a backup file", "", "Adds everything in the file to this phone") { restore.launch(arrayOf("application/json", "*/*")) }
            SectionTitle(Icons.Filled.SystemUpdate, "Updates")
            ValueRow("Check for updates", when { checking -> "Checking…"; update != null -> "Update available"; else -> "" }, if (update != null) "Swarm Pro ${update!!.first}. Tap to open its page on torusapps.com" else "Looks at the Swarm Pro page on torusapps.com") {
                if (update != null) openLink(ctx, uk.jj.swarm.TorusLinks.PAGE)
                else if (!checking) scope.launch { checking = true; uk.jj.swarm.Updater.check(true); checking = false; if (uk.jj.swarm.Updater.available.value == null) Ui.say("You have the latest version, or torusapps.com could not be reached.") }
            }
            SectionTitle(Icons.Filled.Public, "TorusApps.com")
            ValueRow("Website", "", "torusapps.com/swarm-pro") { openLink(ctx, uk.jj.swarm.TorusLinks.PAGE) }
            ValueRow("More apps", "", "Other apps by the same developer") { openLink(ctx, uk.jj.swarm.TorusLinks.HOME) }
            ValueRow("Privacy policy", "", "torusapps.com/privacy") { openLink(ctx, uk.jj.swarm.TorusLinks.PRIVACY) }
            ValueRow("Email", "", uk.jj.swarm.TorusLinks.EMAIL) { openLink(ctx, "mailto:" + uk.jj.swarm.TorusLinks.EMAIL) }
            ValueRow("Open source (GPL-3.0)", "", "View source and licence") { openLink(ctx, "https://github.com/CustomGPTer/swarm-pro") }
            SectionTitle(Icons.Filled.BugReport, "Problems")
            ValueRow("Last crash report", if (crash.isBlank()) "None" else "View", "If Swarm Pro ever closes by itself, the reason is kept here") { if (crash.isNotBlank()) showCrash = true }
            SectionTitle(Icons.Filled.Gavel, "Open source licences")
            Text("Swarm Pro by Jonathan Jackson – torusapps.com. Free software under GPL-3.0.\n\nSwarm Pro is built on these open-source projects:\n\n• libtorrent (Arvid Norberg and contributors), BSD 3-Clause\n• libtorrent4j (Alden Torres), MIT\n• AndroidX, Jetpack Compose and Media3 (Google), Apache 2.0\n• FFmpeg audio decoders via the Jellyfin Media3 build, LGPL 2.1+ / GPL 3\n• OkHttp (Square), Apache 2.0\n• jsoup (Jonathan Hedley), MIT\n• ZXing and ZXing Android Embedded, Apache 2.0\n• Kotlin and kotlinx.coroutines (JetBrains), Apache 2.0\n• Firefox translations / Bergamot and Marian (Mozilla and contributors), MPL 2.0, with SentencePiece and Ruy, Apache 2.0, for the optional title translation\n• zxcvbn4j (Nulab Inc. and the zxcvbn authors, Dropbox), MIT, for the PIN and password strength meter, with the UK National Cyber Security Centre's 100,000 most-used passwords from SecLists (Daniel Miessler), MIT, and the EFF Large Wordlist for Passphrases (Joseph Bonneau and the Electronic Frontier Foundation), CC BY 3.0 US",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp))
            Text("BitTorrent is a way of moving files. What you move with it is your responsibility: only download and share things you have the right to.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 16.dp))
        }
    }
    if (showCrash) AlertDialog(onDismissRequest = { showCrash = false }, title = { Text("Last crash report") }, text = { Text(crash.take(6000), fontSize = 11.sp, modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { Actions.copy(ctx, crash, "Crash report copied"); showCrash = false }) { Text("Copy") } },
        dismissButton = { TextButton(onClick = { crashFile.delete(); crash = ""; showCrash = false }) { Text("Delete") } })
}

// ------------------------------------------------------------------------------------------- browser

/** A plain in-app browser. Tapping a magnet link or a .torrent link sends it straight to Torrents. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf((Ui.browserUrl ?: Prefs.getS("browserHome", "https://archive.org")).also { Ui.browserUrl = null }) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var loading by remember { mutableStateOf(false) }
    fun go(input: String) {
        val t = input.trim(); if (t.isEmpty()) return
        val u = if (t.startsWith("http://", true) || t.startsWith("https://", true)) t else if (t.contains('.') && !t.contains(' ')) "https://$t" else "https://duckduckgo.com/?q=" + Uri.encode(t)
        web?.loadUrl(u)
    }
    BackHandler { if (web?.canGoBack() == true) web?.goBack() else nav.popBackStack() }
    BackPage("Browser", { nav.popBackStack() }, actions = {
        IconButton(onClick = { web?.reload() }) { Icon(Icons.Filled.Refresh, "Reload") }
        IconButton(onClick = { web?.url?.let { Prefs.setS("browserHome", it); Ui.say("Set as the browser's start page") } }) { Icon(Icons.Filled.Home, "Set as start page") }
    }) {
        OutlinedTextField(address, { address = it }, singleLine = true, shape = RoundedCornerShape(22.dp), placeholder = { Text("Web address or search words") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go(address) }),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp))
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        // 1.7: the browser follows the VPN guard, and the SOCKS5 proxy when one is set.
        var gate by remember { mutableStateOf<String?>("") }
        LaunchedEffect(Unit) {
            gate = withContext(Dispatchers.IO) { uk.jj.swarm.engine.WebProxy.blockedReason() ?: run { uk.jj.swarm.engine.WebProxy.applyAndWait(); null } }
            // 1.7.1: checked again every second, so a VPN that drops while a page is open closes the browser at once.
            while (gate == null) { kotlinx.coroutines.delay(1000); withContext(Dispatchers.IO) { uk.jj.swarm.engine.WebProxy.blockedReason() }?.let { gate = it } }
        }
        if (gate == "") { Box(Modifier.weight(1f)) {}; return@BackPage }
        if (gate != null) { Box(Modifier.weight(1f)) { EmptyState("The browser is off for now", gate!!) }; return@BackPage }
        AndroidView(modifier = Modifier.weight(1f).fillMaxWidth(), factory = { c ->
            WebView(c).apply {
                settings.javaScriptEnabled = true; settings.domStorageEnabled = true
                settings.setSupportMultipleWindows(false)
                // Swarm Pro 1.3 security: pages can't read files on the phone.
                settings.allowFileAccess = false; settings.allowContentAccess = false
                var touched = 0L
                setOnTouchListener { _, e -> if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN || e.actionMasked == android.view.MotionEvent.ACTION_UP) touched = android.os.SystemClock.uptimeMillis(); false }
                // A torrent link you tapped is added straight away. One a page opens by itself is asked about first.
                fun take(u: String, tapped: Boolean) {
                    if (tapped || android.os.SystemClock.uptimeMillis() - touched < 5000) scope.launch { Ui.say(Actions.addAny(ctx, u, "Browser")) }
                    else Ui.incoming.value = Ui.Incoming(u, null, "Browser")
                }
                webViewClient = object : WebViewClient() {
                    private fun capture(u: String, tapped: Boolean): Boolean {
                        if (u.startsWith("magnet:", true) || u.substringBefore('?').endsWith(".torrent", true)) { take(u, tapped); return true }
                        return !(u.startsWith("http://", true) || u.startsWith("https://", true))
                    }
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = capture(request.url.toString(), request.hasGesture())
                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) { loading = true; if (url != null) address = url }
                    override fun onPageFinished(view: WebView?, url: String?) { loading = false }
                }
                setDownloadListener { url, _, _, mime, _ -> if (mime == "application/x-bittorrent" || url.substringBefore('?').endsWith(".torrent", true)) take(url, false) else Ui.say("Swarm Pro's browser only picks up torrent links") }
                loadUrl(address)
                web = this
            }
        }, onRelease = {
            // Swarm Pro 1.2.2: the pages you visited aren't kept on the phone once the browser closes. Site sign-ins (cookies) stay.
            try { it.clearCache(true); it.clearHistory(); it.clearFormData(); android.webkit.WebStorage.getInstance().deleteAllData() } catch (e: Exception) { }
            it.destroy()
        })
    }
}

private fun openLink(ctx: android.content.Context, url: String) {
    val i = if (url.startsWith("mailto:")) android.content.Intent(android.content.Intent.ACTION_SENDTO, Uri.parse(url)) else android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url))
    try { ctx.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { Ui.say("No app on this phone can open that") }
}
