// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
@file:OptIn(ExperimentalMaterial3Api::class)

package uk.jj.swarm.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.provider.DocumentsContract
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.CookieManager
import android.webkit.ServiceWorkerController
import uk.jj.swarm.engine.WebGate
import uk.jj.swarm.engine.WebProxy
import uk.jj.swarm.search.WebPolicy
import uk.jj.swarm.search.Http
import uk.jj.swarm.search.SourcesCsv
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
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
    // CSV is plaintext. Restrict it to public templates without credentials and keep other rows in encrypted backup.
    val publicRows = rows.filter { WebPolicy.exportable(it.type, it.url, it.apikey) }
    val saveCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { u ->
        if (u != null) scope.launch(Dispatchers.IO) {
            try {
                val bytes = SourcesCsv.write(publicRows).toByteArray()
                ctx.contentResolver.openOutputStream(u, "wt")?.use { it.write(bytes) } ?: error("no stream")
                Ui.say("Saved ${publicRows.size} public source(s) without API keys")
            } catch (e: Exception) { Ui.say("Could not save the CSV file") }
        }
    }
    val loadCsv = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) scope.launch(Dispatchers.IO) {
            val text = try { ctx.contentResolver.openInputStream(u)?.use { Http.readUpTo(it, 2_000_000L)?.decodeToString() } } catch (e: Exception) { null }
            if (text == null) { Ui.say("Could not read that file"); return@launch }
            val parsed = SourcesCsv.parseForImport(text)
            val db = Db.get(ctx)
            val (fresh, already) = SourcesCsv.newOnly(parsed.entries, db.sources())
            fresh.forEach { e -> db.addSource(e.type, e.name, e.url, e.apikey, e.enabled) }
            val msg = uk.jj.swarm.search.SourcesCsv.summary(fresh.size, already, parsed.skipped)
            withContext(Dispatchers.Main) { reload++; if (parsed.skipped.isNotEmpty() || (fresh.isEmpty() && already == 0)) csvReport = msg to parsed.skipped else Ui.say(msg) }
        }
    }
    val checks by SourceHealth.checks.collectAsState()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { SourceHealth.init(ctx) } }

    BackPage("Search sources", { nav.popBackStack() }, actions = { IconButton(onClick = { add = true }) { Icon(Icons.Filled.Add, "Add a source") } }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Banner("Swarm Pro comes with open catalogues only. Any source you add is your choice. Many sites list material that is not free to share, so only download what you have the right to.", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
            HelpLink(nav, "How to add a source", "Set up an HTTPS website or Torznab feed", "website")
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
                        Text(checks[SourceHealth.keyOf(r)].line((if (r.type == "torznab") "Torznab / Jackett · " else "Website · ") + WebPolicy.siteLabel(r.url)), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (!WebPolicy.secureUrl(r.url)) Text("Blocked. Remove this source and add an HTTPS address.", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                    Switch(r.enabled && WebPolicy.secureUrl(r.url), { on -> scope.launch(Dispatchers.IO) { Db.get(ctx).setSourceEnabled(r.id, on); reload++ } }, enabled = WebPolicy.secureUrl(r.url))
                    IconButton(onClick = { scope.launch(Dispatchers.IO) { Db.get(ctx).deleteSource(r.id); SourceHealth.forget(r); reload++ } }) { Icon(Icons.Filled.Delete, "Remove") }
                }
            }
            Button(onClick = { add = true }, modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp), shape = RoundedCornerShape(24.dp)) { Icon(Icons.Filled.Add, null); Spacer(Modifier.width(6.dp)); Text("Add a source") }
            SectionTitle(Icons.Filled.ImportExport, "Back up your sources")
            Text("CSV is a plain text list of public HTTPS search templates. ${publicRows.size} of ${rows.size} sources can be saved. Use the encrypted backup in About for private addresses and API keys. Import CSV files only from a trusted source.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp))
            Row(Modifier.padding(horizontal = 22.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(enabled = publicRows.isNotEmpty(), onClick = { Ui.requestExport { saveCsv.launch("swarm-pro-sources.csv") } }, shape = RoundedCornerShape(24.dp)) { Icon(Icons.Filled.FileDownload, null); Spacer(Modifier.width(6.dp)); Text("Save as CSV") }
                OutlinedButton(onClick = { loadCsv.launch(arrayOf("text/csv", "text/comma-separated-values", "application/csv", "text/plain", "*/*")) }, shape = RoundedCornerShape(24.dp)) { Icon(Icons.Filled.FileUpload, null); Spacer(Modifier.width(6.dp)); Text("Load a CSV") }
            }
        }
    }
    if (add) AddSourceDialog({ add = false }) { add = false; reload++ }
    csvReport?.let { (msg, skipped) ->
        AlertDialog(onDismissRequest = { csvReport = null }, title = { Text(msg) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (skipped.isEmpty()) Text("Nothing in that file looked like a source. Each line needs an HTTPS address.", fontSize = 14.sp)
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
            Text("Green: working. Amber: slow, or nothing readable came back. Red: no answer, so it's left out of searches until it works again. Check sources sends the word ubuntu to each enabled source and continues if you leave this screen.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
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
    fun row(): SourceRow? {
        val u = url.trim()
        if (!WebPolicy.secureUrl(u)) { status = "Use a valid HTTPS address, including on home Wi-Fi. Leave usernames and passwords out of the address."; return null }
        val finalUrl = if (type == "site") SiteReader.toTemplate(u) ?: run { status = "Search the site for the word test first, then paste the address of that results page. Swarm Pro needs to see where the search word goes."; return null } else u
        val n = name.trim().ifBlank { try { Uri.parse(u).host ?: "Source" } catch (e: Exception) { "Source" } }
        return SourceRow(0, type, n, finalUrl, if (type == "torznab") key.trim() else "", true)
    }

    AlertDialog(onDismissRequest = onClose, title = { Text("Add a source") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(type == "site", { type = "site"; status = "" }, { Text("Website") })
                FilterChip(type == "torznab", { type = "torznab"; status = "" }, { Text("Torznab / Jackett") })
            }
            Text(if (type == "torznab") "Use the HTTPS feed address from a trusted Torznab server. Enter the API key separately. Test sends a sample search to that server."
                else "Search the site for the word test. Paste the HTTPS results address without login details or tokens. Test sends a sample search to the site.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 8.dp))
            OutlinedTextField(name, { name = it }, label = { Text("Name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(url, { url = it; status = "" }, label = { Text(if (type == "torznab") "Torznab address" else "Results page address") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            if (type == "torznab") OutlinedTextField(key, { key = it }, label = { Text("API key") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            if (status.isNotBlank()) Text(status, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp))
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        }
    }, confirmButton = {
        TextButton(enabled = !busy, onClick = {
            val r = row() ?: return@TextButton
            scope.launch {
                withContext(Dispatchers.IO) { Db.get(ctx).addSource(r.type, r.name, r.url, r.apikey) }
                onSaved()
            }
        }) { Text("Save") }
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
        Text("Swarm Pro checks HTTPS feeds in the background about once an hour when your connection allows. Automatic downloads can start without asking. Enable them only for trusted feeds.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp))
        if (rows.isEmpty()) EmptyState("No feeds yet.", "Tap + to add one.")
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            rows.forEach { r ->
                Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(r.name, fontSize = 16.sp)
                        Text(WebPolicy.siteLabel(r.url), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!WebPolicy.secureUrl(r.url)) Text("Blocked. Remove this feed and add its HTTPS address.", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                        Text((if (r.filter.isBlank()) "Everything" else "Filter: ${r.filter}") + " · " + (if (r.auto) "downloads automatically" else "notifies only") + " · checked " + (if (r.lastCheck > 0) Fmt.age(r.lastCheck) else "never"), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { scope.launch(Dispatchers.IO) { Db.get(ctx).deleteFeed(r.id); reload++ } }) { Icon(Icons.Filled.Delete, "Remove") }
                }
            }
        }
    }
    if (add) {
        var name by remember { mutableStateOf("") }; var url by remember { mutableStateOf("") }; var filter by remember { mutableStateOf("") }; var auto by remember { mutableStateOf(false) }
        val valid = WebPolicy.secureUrl(url)
        AlertDialog(onDismissRequest = { add = false }, title = { Text("Add a feed") }, text = {
            Column {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                OutlinedTextField(url, { url = it }, label = { Text("Feed address") }, singleLine = true, modifier = Modifier.padding(top = 6.dp))
                OutlinedTextField(filter, { filter = it }, label = { Text("Filter (optional)") }, singleLine = true, modifier = Modifier.padding(top = 6.dp))
                Text("Words that must all appear in the title. Put - in front of a word to exclude it. Empty means everything.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) { Text("Download matches automatically", modifier = Modifier.weight(1f)); Switch(auto, { auto = it }) }
                Text("Items already in the feed when you add it are skipped. Only new ones count.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!valid) Text("Use an HTTPS feed address without a username or password.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }, confirmButton = { TextButton(enabled = valid, onClick = {
            scope.launch(Dispatchers.IO) { Db.get(ctx).addFeed(name.trim().ifBlank { "Feed" }, url.trim(), filter.trim(), auto); reload++ }; add = false
        }) { Text("Save") } },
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
        Text("Background checks send saved search words to enabled sources, including queries saved from DHT. Swarm Pro also checks your local index and can notify you of new matches.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp))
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
            Text("Create and seed makes an encrypted copy inside Swarm Pro and shares it with peers. Allow room for a second copy. The original stays where it is. Peers can see your network address.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!hasAllFiles()) Text("File access is off, so Swarm Pro may not be able to read the file. Allow it in Settings.", fontSize = 13.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
            Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pickFile.launch(arrayOf("*/*")) }) { Icon(Icons.Filled.Description, null); Spacer(Modifier.width(6.dp)); Text("Pick a file") }
                OutlinedButton(onClick = { pickDir.launch(null) }) { Icon(Icons.Filled.Folder, null); Spacer(Modifier.width(6.dp)); Text("Pick a folder") }
            }
            if (path.isNotBlank()) Text(path.replace("/storage/emulated/0/", "Phone storage/"), fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 10.dp))
            OutlinedTextField(trackers, { trackers = it }, label = { Text("Trackers, one per line") }, minLines = 3, maxLines = 6, modifier = Modifier.fillMaxWidth().padding(top = 14.dp))
            OutlinedTextField(comment, { comment = it }, label = { Text("Comment (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("Private torrent"); Text("Disables DHT discovery for this torrent. The .torrent file holds the tracker addresses, and any key in them. The magnet link leaves them out.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Switch(priv, { priv = it })
            }
            Button(enabled = path.isNotBlank() && !busy, onClick = {
                busy = true; magnet = null
                scope.launch(Dispatchers.IO) {
                    val f = File(path)
                    val m = if (!f.exists() || !f.canRead()) null else Engine.create(f, trackers.lines().map { it.trim() }.filter { it.isNotBlank() }, priv, comment.trim())
                    magnet = m; busy = false
                    Ui.say(if (m != null) "Torrent created and seeding" else "Could not create a private copy. Check access, free space and existing torrents.")
                }
            }, modifier = Modifier.fillMaxWidth().padding(top = 16.dp), shape = RoundedCornerShape(24.dp)) { Text(if (busy) "Working… big files take a while" else "Create and seed") }
            magnet?.let { m ->
                TextButton(onClick = {
                    Ui.requestExport {
                        scope.launch(Dispatchers.IO) {
                            val saved = Engine.copyCreatedTorrent(m)
                            Ui.say(if (saved != null) "Copied to Download/Swarm Pro" else "Could not export the torrent. Check file access.")
                        }
                    }
                }) { Text("Copy .torrent out to Downloads") }
                Text("Magnet link", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 18.dp))
                Text(m, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { Actions.copy(ctx, m, "Magnet link copied") }) { Text("Copy") }
                    FilledTonalButton(onClick = { Actions.share(ctx, m) }) { Text("Share") }
                    FilledTonalButton(onClick = { qr = true }) { Text("QR") }
                }
                Text("The .torrent file stays in Swarm Pro until you copy it out. It holds every tracker address, including any private key in one. The link leaves out keys, and a private torrent's link leaves out its trackers too, so others need the .torrent file.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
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
    var showNotices by remember { mutableStateOf(false) }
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
            BackupRows()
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
            ValueRow("Last crash report", if (crash.isBlank()) "None" else "View", "Review the diagnostic details saved on this phone before sharing them") { if (crash.isNotBlank()) showCrash = true }
            SectionTitle(Icons.Filled.Gavel, "Open source licences")
            ValueRow("Native torrent engine", "", "Third-party notices, licences and source links") { showNotices = true }
            Text("Swarm Pro by Jonathan Jackson – torusapps.com. Free software under GPL-3.0.\n\nSwarm Pro is built on these open-source projects:\n\n• libtorrent (Arvid Norberg and contributors), BSD 3-Clause\n• libtorrent4j (Alden Torres), MIT\n• AndroidX, Jetpack Compose and Media3 (Google), Apache 2.0\n• FFmpeg audio decoders via the Jellyfin Media3 build, LGPL 2.1+ / GPL 3\n• OkHttp (Square), Apache 2.0\n• jsoup (Jonathan Hedley), MIT\n• ZXing and ZXing Android Embedded, Apache 2.0\n• Kotlin and kotlinx.coroutines (JetBrains), Apache 2.0\n• Firefox translations / Bergamot and Marian (Mozilla and contributors), MPL 2.0, with SentencePiece and Ruy, Apache 2.0, for the optional title translation\n• zxcvbn4j (Nulab Inc. and the zxcvbn authors, Dropbox), MIT, for the PIN and password strength meter, with the UK National Cyber Security Centre's 100,000 most-used passwords from SecLists (Daniel Miessler), MIT, and the EFF Large Wordlist for Passphrases (Joseph Bonneau and the Electronic Frontier Foundation), CC BY 3.0 US",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp))
            Text("BitTorrent is a way of moving files. What you move with it is your responsibility: only download and share things you have the right to.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 16.dp))
        }
    }
    if (showNotices) NativeNoticesDialog { showNotices = false }
    if (showCrash) AlertDialog(onDismissRequest = { showCrash = false }, title = { Text("Last crash report") }, text = { Text(crash.take(6000), fontSize = 11.sp, modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = { Actions.copy(ctx, crash, "Crash report copied"); showCrash = false }) { Text("Copy") } },
        dismissButton = { TextButton(onClick = { crashFile.delete(); crash = ""; showCrash = false }) { Text("Delete") } })
}

@Composable
private fun NativeNoticesDialog(close: () -> Unit) {
    val assets = LocalContext.current.assets
    val paragraphs by produceState(listOf("Loading…"), assets) {
        value = withContext(Dispatchers.IO) {
            try {
                assets.open("native-notices.txt").bufferedReader().use { it.readText() }
                    .split("\n\n").filter { it.isNotBlank() }
            } catch (_: java.io.IOException) {
                listOf("The notices could not be opened. See the native/licenses folder in the Swarm Pro source.")
            }
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Third-party notices") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(paragraphs.size) { index ->
                    SelectionContainer { Text(paragraphs[index], style = MaterialTheme.typography.bodySmall) }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close") } }
    )
}

// ------------------------------------------------------------------------------------------- browser

/** All transfers use the same explicit Add/Cancel decision as external links. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(nav: NavHostController) {
    val home = remember { (Ui.browserUrl ?: Prefs.getS("browserHome", "https://archive.org")).also { Ui.browserUrl = null } }
    var address by remember { mutableStateOf(home) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var loading by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val route = remember(attempt) { WebGate.epoch }
    var gate by remember(attempt) { mutableStateOf<String?>("") }
    fun active() = WebGate.epoch == route && WebProxy.allowed()
    fun stop(view: WebView) {
        runCatching { view.settings.blockNetworkLoads = true }
        runCatching { view.stopLoading() }
    }
    DisposableEffect(route, attempt) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val registration = WebGate.observe {
            main.post {
                if (WebGate.epoch != route) {
                    web?.let { stop(it) }
                    loading = false
                    gate = "The connection or privacy settings changed. Check your VPN and try again."
                }
            }
        }
        onDispose { registration.close(); main.removeCallbacksAndMessages(null) }
    }
    LaunchedEffect(route, attempt) {
        gate = withContext(Dispatchers.IO) {
            runCatching {
                WebProxy.blockedReason() ?: if (WebProxy.applyAndWait() && active()) null
                else "Could not confirm the network or proxy settings. No page was loaded."
            }.getOrElse { "Could not verify the browser connection." }
        }
    }
    fun go(input: String) {
        val t = input.trim()
        if (t.isEmpty() || !active()) return
        val direct = when {
            t.startsWith("http://", true) || t.startsWith("https://", true) -> t
            t.contains("://") || t.startsWith("magnet:", true) -> return Ui.say("Enter an HTTPS address.")
            t.contains('.') && !t.contains(' ') -> "https://$t"
            else -> "https://duckduckgo.com/?q=" + Uri.encode(t)
        }
        val secure = WebPolicy.browserUrl(direct) ?: return Ui.say("Use an HTTPS address without login details.")
        web?.loadUrl(secure)
    }
    BackHandler { if (active() && web?.canGoBack() == true) web?.goBack() else nav.popBackStack() }
    BackPage("Browser", { nav.popBackStack() }, actions = {
        IconButton(onClick = { if (active()) web?.reload() }) { Icon(Icons.Filled.Refresh, "Reload") }
        IconButton(onClick = { web?.url?.takeIf { WebPolicy.secureUrl(it) }?.let { Prefs.setS("browserHome", it); Ui.say("Set as the browser's start page") } }) { Icon(Icons.Filled.Home, "Set as start page") }
    }) {
        OutlinedTextField(address, { address = it }, singleLine = true, shape = RoundedCornerShape(22.dp), placeholder = { Text("HTTPS address or DuckDuckGo search") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, autoCorrectEnabled = false), keyboardActions = KeyboardActions(onGo = { go(address) }),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp))
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        val reason = gate
        if (reason == "") { Box(Modifier.weight(1f)) {}; return@BackPage }
        if (reason != null) { Box(Modifier.weight(1f)) { EmptyState("The browser is paused", reason, "Try again") { attempt++ } }; return@BackPage }
        AndroidView(modifier = Modifier.weight(1f).fillMaxWidth(), factory = { c ->
            WebView(c).apply {
                settings.javaScriptEnabled = true; settings.domStorageEnabled = true
                settings.setSupportMultipleWindows(false)
                settings.allowFileAccess = false; settings.allowContentAccess = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                // No detached background service worker may outlive this guarded browser session.
                val workerBlocked = runCatching {
                    ServiceWorkerController.getInstance().serviceWorkerWebSettings.blockNetworkLoads = true
                }.isSuccess
                val browser = this
                fun current() = web === browser && active()
                fun ask(raw: String) {
                    if (!current()) return
                    val target = WebPolicy.browserTransfer(raw) ?: return Ui.say("Unsupported or insecure download link.")
                    val origin = browser.url?.let { WebPolicy.siteLabel(it) } ?: "Browser"
                    Ui.incoming.compareAndSet(null, Ui.Incoming(target, null, "Browser", origin))
                }
                webViewClient = object : WebViewClient() {
                    // The page crashed, or Android ended it to free memory. Left unanswered, Android closes the whole app with it.
                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        loading = false
                        gate = "This page stopped working. Swarm Pro and your downloads are fine."
                        return true
                    }
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        if (!current()) return true
                        val u = request.url.toString()
                        if (u.startsWith("magnet:", true) || request.url.path?.endsWith(".torrent", true) == true) {
                            if (request.isForMainFrame) ask(u)
                            return true
                        }
                        if (WebPolicy.secureUrl(u)) return false
                        if (request.isForMainFrame && request.hasGesture() && u.startsWith("http://", true))
                            WebPolicy.browserUrl(u)?.let { view.loadUrl(it) }
                        return true
                    }
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                        if (active() && WebPolicy.secureUrl(request.url.toString())) null
                        else WebResourceResponse("text/plain", "UTF-8", null)
                    override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                        if (!current() || url == null || !WebPolicy.secureUrl(url)) { stop(view); return }
                        loading = true; address = url
                    }
                    override fun onPageFinished(view: WebView?, url: String?) { loading = false }
                }
                setDownloadListener { url, _, _, mime, _ ->
                    if (mime == "application/x-bittorrent" || url.substringBefore('?').endsWith(".torrent", true)) ask(url)
                    else Ui.say("Swarm Pro's browser only picks up torrent links")
                }
                web = this
                val start = WebPolicy.browserUrl(address)
                when {
                    !workerBlocked || !current() -> { stop(this); gate = "The browser could not confirm a safe connection." }
                    start == null -> Ui.say("Enter a valid HTTPS address without login details.")
                    else -> loadUrl(start)
                }
            }
        }, onRelease = {
            if (web === it) web = null
            stop(it)
            // Keep deliberate browser sign-ins separate from the cookie-free search profiles.
            runCatching { it.clearCache(true); it.clearHistory(); it.clearFormData(); android.webkit.WebStorage.getInstance().deleteAllData() }
            it.destroy()
        })
    }
}

private fun openLink(ctx: android.content.Context, url: String) {
    val i = if (url.startsWith("mailto:")) android.content.Intent(android.content.Intent.ACTION_SENDTO, Uri.parse(url)) else android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url))
    try { ctx.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { Ui.say("No app on this phone can open that") }
}
