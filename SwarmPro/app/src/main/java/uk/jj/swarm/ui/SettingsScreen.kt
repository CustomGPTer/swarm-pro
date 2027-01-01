// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
@file:OptIn(ExperimentalMaterial3Api::class)

package uk.jj.swarm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.swarm.Db
import uk.jj.swarm.Fmt
import uk.jj.swarm.Prefs
import uk.jj.swarm.TranslationPacks
import uk.jj.swarm.Translator
import uk.jj.swarm.engine.DataCap
import uk.jj.dhtcrawler.NativeTranslator
import java.util.concurrent.atomic.AtomicBoolean
import uk.jj.swarm.Ui
import uk.jj.swarm.askAllFiles
import uk.jj.swarm.engine.Blocklist
import uk.jj.swarm.engine.Crawler
import uk.jj.swarm.hasAllFiles

@Composable
fun SwitchRow(label: String, key: String, default: Boolean, sub: String? = null, onChange: (Boolean) -> Unit = {}) {
    var v by remember { mutableStateOf(Prefs.getB(key, default)) }
    Row(Modifier.fillMaxWidth().clickable { v = !v; Prefs.setB(key, v); onChange(v) }.padding(horizontal = 22.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(label, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface)
            if (sub != null) Text(sub, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(v, { v = it; Prefs.setB(key, it); onChange(it) })
    }
}

@Composable
fun ValueRow(label: String, value: String, sub: String? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 22.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(label, fontSize = 16.sp)
            if (sub != null) Text(sub, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(value, fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
        Spacer(Modifier.width(6.dp)); Icon(Icons.Filled.ChevronRight, null)
    }
}

/** A row that opens a list of choices. Each choice has a short label and a plain-English explanation. */
@Composable
fun ChoiceRow(label: String, key: String, default: Int, options: List<Triple<Int, String, String>>, sub: String? = null, onChange: (Int) -> Unit = {}) {
    var v by remember { mutableIntStateOf(Prefs.getI(key, default)) }
    var open by remember { mutableStateOf(false) }
    ValueRow(label, options.firstOrNull { it.first == v }?.second ?: v.toString(), sub) { open = true }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            options.forEach { (value, name, help) ->
                Row(Modifier.fillMaxWidth().clickable { v = value; Prefs.setI(key, value); onChange(value); open = false }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(v == value, null)
                    Column(Modifier.padding(start = 10.dp)) { Text(name, fontSize = 15.sp); if (help.isNotBlank()) Text(help, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    })
}

@Composable
fun NumberRow(label: String, key: String, default: Int, unit: String, zeroLabel: String, help: String, max: Int = Int.MAX_VALUE) {
    var v by remember { mutableIntStateOf(Prefs.getI(key, default)) }
    var open by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    ValueRow(label, if (unit.startsWith(":")) "$v$unit" else if (v <= 0) zeroLabel else "$v $unit".trim()) { text = if (v > 0) v.toString() else ""; open = true }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, text = {
        Column { Text(help, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant); OutlinedTextField(text, { text = it.filter(Char::isDigit).take(7) }, singleLine = true, suffix = { Text(unit) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.padding(top = 10.dp)) }
    }, confirmButton = { TextButton(onClick = { v = (text.toIntOrNull() ?: 0).coerceIn(0, max); Prefs.setI(key, v); open = false }) { Text("Save") } }, dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } })
}

/** How a speed step reads on screen: 500 KB/s, 2 MB/s, No limit. */
fun speedLabel(kb: Int): String = when {
    kb <= 0 -> "No limit"
    kb < 1024 -> "$kb KB/s"
    kb % 1024 == 0 -> "${kb / 1024} MB/s"
    else -> "%.1f MB/s".format(kb / 1024f)
}

/** A speed limit on a sliding scale. Small steps at the slow end, bigger ones at the fast end, then No limit. */
@Composable
fun SpeedSlider(label: String, key: String, help: String) {
    val steps = Prefs.speedSteps
    var pos by remember { mutableFloatStateOf(Prefs.speedStepOf(Prefs.getI(key, 0)).toFloat()) }
    val kb = steps[pos.toInt().coerceIn(0, steps.size - 1)]
    Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 16.sp, modifier = Modifier.weight(1f))
            Text(speedLabel(kb), fontSize = 15.sp, color = MaterialTheme.colorScheme.primary)
        }
        Text(help, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(value = pos, onValueChange = { pos = Math.round(it).toFloat() }, valueRange = 0f..(steps.size - 1).toFloat(), steps = steps.size - 2,
            onValueChangeFinished = { Prefs.setI(key, steps[pos.toInt().coerceIn(0, steps.size - 1)]) })
        Row { Text("Slower", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f)); Text("No limit", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

/** How many DHT nodes the crawler works with, on a sliding scale. */
@Composable
fun DhtSlider() {
    val levels = uk.jj.swarm.Dht.levels
    var pos by remember { mutableFloatStateOf(Prefs.dhtLevel.toFloat()) }
    val l = levels[pos.toInt().coerceIn(0, levels.size - 1)]
    Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("DHT nodes", fontSize = 16.sp, modifier = Modifier.weight(1f))
            Text("${l.name} · up to ${"%,d".format(l.nodes)}", fontSize = 15.sp, color = MaterialTheme.colorScheme.primary)
        }
        Text("More nodes finds torrents for the DHT tab faster. It uses more data and battery, and the phone works harder. Normal is the setting Swarm Pro has always used.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(value = pos, onValueChange = { pos = Math.round(it).toFloat() }, valueRange = 0f..(levels.size - 1).toFloat(), steps = levels.size - 2,
            onValueChangeFinished = { Prefs.setI("dhtLevel", pos.toInt().coerceIn(0, levels.size - 1)) })
        Row { Text("Fewer", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f)); Text("More", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Text("About ${l.perSecond} nodes asked each second, ${l.fetchers} torrents looked up at once. Both drop while you download or watch.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun TextRow(label: String, key: String, default: String, help: String, lines: Int = 1, display: (String) -> String = { it }, onSaved: (String) -> Unit = {}) {
    var v by remember { mutableStateOf(Prefs.getS(key, default)) }
    var open by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    ValueRow(label, display(v).take(22)) { text = v; open = true }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, text = {
        Column { Text(help, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant); OutlinedTextField(text, { text = it }, singleLine = lines == 1, minLines = lines, maxLines = maxOf(lines, 8), modifier = Modifier.padding(top = 10.dp).fillMaxWidth()) }
    }, confirmButton = { TextButton(onClick = { v = text.trim(); Prefs.setS(key, v); onSaved(v); open = false }) { Text("Save") } },
        dismissButton = { Row { TextButton(onClick = { v = default; Prefs.setS(key, default); onSaved(default); open = false }) { Text("Reset") }; TextButton(onClick = { open = false }) { Text("Cancel") } } })
}

@Composable
fun SettingsScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val theme by Prefs.theme.collectAsState()
    var allFiles by remember { mutableStateOf(hasAllFiles()) }
    var rules by remember { mutableIntStateOf(Blocklist.rules) }
    var indexCount by remember { mutableLongStateOf(-1) }
    var clearIndex by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { indexCount = withContext(Dispatchers.IO) { Db.get(ctx).dhtCount() } }

    BackPage("Settings", { nav.popBackStack() }) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 30.dp)) {
            HelpLink(nav, "Help", "How to use Swarm Pro, what each thing does, and how to add sources. In plain words.")
            SectionTitle(Icons.Filled.Palette, "Theme")
            listOf(0 to "Light", 1 to "Dark", 2 to "Use system default").forEach { (v, l) ->
                Row(Modifier.fillMaxWidth().clickable { Prefs.setI("theme", v) }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(l, fontSize = 16.sp, color = if (theme == v) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    if (theme == v) Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.primary)
                }
            }

            SectionTitle(Icons.Filled.Speed, "Bandwidth")
            var wifiOnly by remember { mutableStateOf(Prefs.wifiOnly) }
            var used by remember { mutableLongStateOf(DataCap.used()) }
            SwitchRow("Wifi Networks Only", "wifiOnly", true, "Nothing is downloaded or uploaded on mobile data") { wifiOnly = it }
            if (!wifiOnly) {
                ChoiceRow("Mobile data limit", "dataCapMb", 0, listOf(
                    Triple(0, "Off", "No monthly limit on mobile data."),
                    Triple(500, "500 MB", "Stop at 500 MB a month."), Triple(1024, "1 GB", "Stop at 1 GB a month."), Triple(2048, "2 GB", "Stop at 2 GB a month."),
                    Triple(5120, "5 GB", "Stop at 5 GB a month."), Triple(10240, "10 GB", "Stop at 10 GB a month."), Triple(20480, "20 GB", "Stop at 20 GB a month.")),
                    "Used on mobile data this month: ${Fmt.size(used)}. Wi-Fi never counts. Swarm Pro waits for Wi-Fi once the limit is reached.")
                if (used > 0) ValueRow("Reset this month's count", Fmt.size(used), "Start counting again from zero, for example if your allowance renews mid-month") { DataCap.reset(); used = 0 }
            }
            SpeedSlider("Download speed", "dlLimitKb", "The fastest Swarm Pro may download, for all torrents together. Slide right to the end for no limit.")
            SpeedSlider("Upload speed", "ulLimitKb", "The fastest Swarm Pro may upload, for all torrents together. Slide right to the end for no limit.")
            // Swarm Pro: a second set of limits
            var alt by remember { mutableStateOf(Prefs.altOn) }
            SwitchRow("Second speed limits", "altOn", false, "Optional. A second, slower set of limits, used at set hours or when you tap the speed button on the Torrents tab. For example, slow in the day and full speed overnight.") { alt = it; if (!it) Prefs.setB("altNow", false) }
            if (alt) {
                SpeedSlider("Second download speed", "altDlKb", "The download limit while the second limits are in use.")
                SpeedSlider("Second upload speed", "altUlKb", "The upload limit while the second limits are in use.")
                var altSched by remember { mutableStateOf(Prefs.altSched) }
                SwitchRow("Use them at set hours", "altSched", false, "Switch to the second limits between the two times below, by themselves") { altSched = it }
                if (altSched) {
                    NumberRow("Second limits start", "altStart", 7, ":00", "0 :00", "Hour of the day the second limits start (0 to 23).", 23)
                    NumberRow("Second limits end", "altEnd", 23, ":00", "0 :00", "Hour of the day they end and the normal limits come back (0 to 23).", 23)
                }
            }
            NumberRow("Active Torrent Limit", "activeLimit", 0, "", "Off", "How many torrents download at once. The rest wait in a queue. Leave empty for no limit.", 50)
            NumberRow("Connection limit", "maxConnections", 200, "", "200", "The most peers Swarm Pro connects to in total. Lower it if your Wi-Fi struggles.", 2000)

            SectionTitle(Icons.Filled.Folder, "Others")
            Text("Downloads stay private", fontSize = 16.sp, modifier = Modifier.padding(start = 22.dp, top = 12.dp))
            Text("New downloads are encrypted in Swarm Pro. Use Copy out or Move out to save a file elsewhere. Uninstalling removes private files. BitTorrent can still send pieces to peers.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 6.dp))
            val held by uk.jj.swarm.engine.Engine.heldCount.collectAsState()
            var importOlder by remember { mutableStateOf(false) }
            var importing by remember { mutableStateOf(false) }
            var review by remember { mutableStateOf<uk.jj.swarm.SharedStorage.Report?>(null) }
            var reviewTick by remember { mutableIntStateOf(0) }
            LaunchedEffect(reviewTick) {
                review = withContext(Dispatchers.IO) { uk.jj.swarm.SharedStorage.review(ctx, clean = reviewTick > 0) }
            }
            val last = review
            val summary = if (last == null) "Checking earlier locations…" else buildString {
                if (last.occupied > 0) append("Shared folders with existing items: ${last.occupied}. ")
                if (last.removed > 0) append("Empty folders removed: ${last.removed}. ")
                if (last.unknown) append("Some locations could not be checked. ")
                if (isEmpty()) append("No items found in the checked folders. ")
                append("Tap to check again and remove empty Swarm Pro folders in Download, Movies, Music and Pictures. Files are left alone.")
            }
            ValueRow("Review shared storage", "", summary) { reviewTick++ }
            if (held > 0) ValueRow("Review older downloads", held.toString(),
                if (importing) "Copying into Swarm Pro…" else "These transfers cannot safely resume at their old locations. Copy available data into private storage to continue. Any that had no files yet are set up again.") {
                if (!importing) importOlder = true
            }
            if (importOlder) ChoiceDialog("Copy older downloads inside?", "Cancel", "Copy inside", { importOlder = false }, {
                importOlder = false
                importing = true
                scope.launch {
                    val done = withContext(Dispatchers.IO) { uk.jj.swarm.engine.Engine.importHeld() }
                    importing = false
                    Ui.say(buildString {
                        if (done.copied > 0 || done.restarted == 0) append("Copied inside: ${done.copied}. Originals remain. Check your files, then tap Resume. ")
                        if (done.restarted > 0) append("Ready to start again: ${done.restarted} that had no files yet. Tap Resume on the Torrents tab. ")
                        if (done.left > 0) append("Could not be copied: ${done.left}. Check free space and file access, or remove them and add them again.")
                    }.trim())
                }
            }) { Text("Swarm Pro needs room for another copy. Your original files stay where they are. Transfers stay paused. When you resume, missing or incomplete pieces may download again. Check any public originals before deleting them.", fontSize = 14.sp) }
            LegacyExportNotice()
            var oldPriv by remember { mutableIntStateOf(0) }
            LaunchedEffect(Unit) { oldPriv = withContext(Dispatchers.IO) { try { uk.jj.swarm.engine.Engine.oldPrivateCount() } catch (e: Throwable) { 0 } } }
            var hideUsb by remember { mutableStateOf(false) }
            if (oldPriv > 0 && held == 0) ValueRow("Hide older private downloads from USB", "$oldPriv files", "Private downloads saved before version 1.2 are in a folder a computer can see over USB. This moves them into Swarm Pro's internal storage.") { hideUsb = true }
            if (hideUsb) ChoiceDialog("Hide them from USB?", "Cancel", "Move them", { hideUsb = false }, {
                hideUsb = false
                scope.launch(Dispatchers.IO) { val n = uk.jj.swarm.engine.Engine.movePrivateInside(); oldPriv = uk.jj.swarm.engine.Engine.oldPrivateCount(); Ui.say("Moved inside: $n. Remaining: $oldPriv.") }
            }) { Text("This moves older files into encrypted internal storage. Allow enough space for a second copy of each file.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp)) }
            if (!allFiles) ValueRow("File access", "Off", "Optional for shared files, importing older downloads and Gallery exports. Private downloads work without it.") { askAllFiles(ctx); allFiles = hasAllFiles() }
            SwitchRow("Sort into folders", "autoSort", true, "Downloads go into Movies, TV, Music, Books, Pictures, Software, Games, Archives or Other inside the download folder")
            NumberRow("Incoming Port", "port", 0, "", "0", "The port other peers connect to. 0 lets Swarm Pro pick one. Use 1024 to 65535.", 65535)

            SectionTitle(Icons.Filled.OndemandVideo, "Video")
            SwitchRow("Play video while in background", "bgVideo", false)
            SwitchRow("Resume music queue after video", "resumeMusic", true)

            SectionTitle(Icons.Filled.BatteryChargingFull, "Pro Setting")
            SwitchRow("Auto-Shutdown", "autoShutdown", false, "Closes Swarm Pro when every download has finished")
            ChoiceRow("Battery Saver", "batterySaver", 0, listOf(Triple(0, "Off", "Never pause for low battery"), Triple(15, "15%", "Pause below 15% unless charging"), Triple(25, "25%", "Pause below 25% unless charging"), Triple(40, "40%", "Pause below 40% unless charging")))
            SwitchRow("Only while charging", "chargingOnly", false, "Downloads wait until the phone is plugged in")
            SwitchRow("Scheduled hours", "schedOn", false, "Only download between the two times below")
            NumberRow("Schedule starts", "schedStart", 1, ":00", "0 :00", "Hour of the day downloads may start (0 to 23).", 23)
            NumberRow("Schedule ends", "schedEnd", 7, ":00", "0 :00", "Hour of the day downloads stop (0 to 23).", 23)

            ChoiceRow("Storage guard", "minFreeMb", 1024, listOf(
                Triple(0, "Off", "Never pause for storage."),
                Triple(500, "500 MB", "Pause downloads when less than 500 MB is free."),
                Triple(1024, "1 GB", "Pause downloads when less than 1 GB is free."),
                Triple(2048, "2 GB", "Pause downloads when less than 2 GB is free."),
                Triple(5120, "5 GB", "Pause downloads when less than 5 GB is free.")), "Stops the phone filling up. Downloads carry on when space is freed.")

            SectionTitle(Icons.Filled.Download, "Downloads")
            var watch by remember { mutableStateOf(Prefs.watchOn) }
            SwitchRow("Watch folder", "watchOn", false, "Reads new .torrent files from an existing shared folder. Originals stay there. Only use a folder you trust.") { on -> watch = on }
            if (watch) TextRow("Watch folder location", "watchDir", java.io.File(java.io.File(android.os.Environment.getExternalStorageDirectory(), android.os.Environment.DIRECTORY_DOWNLOADS), "Torrents").absolutePath, "The folder to watch, for example /storage/emulated/0/Download/Torrents", display = { it.substringAfter("/storage/emulated/0/") })
            SwitchRow("Download in order", "sequentialDefault", false, "New torrents download start to finish so video can play sooner. Slightly slower overall.")
            SwitchRow("Add public trackers", "addTrackers", true, "Use public trackers to find peers for eligible downloads. Opening a public search result may send its torrent identifier to these trackers for live counts.")
            TextRow("Tracker list", "trackers", Prefs.DEFAULT_TRACKERS, "One tracker address per line. Also used to look up seeders and leechers.", lines = 5, display = { "${it.lines().count { l -> l.isNotBlank() }} trackers" })

            SectionTitle(Icons.Filled.Upload, "Seeding")
            ChoiceRow("After a download finishes", "seedMode", 1, listOf(
                Triple(0, "Stop", "Stop seeding on completion. Pieces can still upload while downloading."),
                Triple(1, "Seed to ratio", "Upload until you have given back as much as you took, then stop."),
                Triple(2, "Keep seeding", "Keep uploading until you pause it yourself.")))
            ChoiceRow("Ratio to seed to", "seedRatioX10", 10, listOf(Triple(5, "0.5", "Give back half"), Triple(10, "1.0", "Give back the same amount"), Triple(20, "2.0", "Give back twice as much"), Triple(30, "3.0", "Give back three times as much"))) { Prefs.setF("seedRatio", it / 10f) }
            ChoiceRow("Stop seeding after", "seedHours", 0, listOf(
                Triple(0, "No time limit", "Only the choice above decides when seeding stops."),
                Triple(1, "1 hour", "Stop once a torrent has seeded for an hour, even if the ratio isn't reached."),
                Triple(6, "6 hours", "Stop after 6 hours of seeding."), Triple(12, "12 hours", "Stop after 12 hours of seeding."),
                Triple(24, "1 day", "Stop after a day of seeding."), Triple(72, "3 days", "Stop after 3 days of seeding."), Triple(168, "1 week", "Stop after a week of seeding.")),
                "A time limit as well as the ratio. Whichever comes first stops it. Doesn't apply when set to Stop.")
            SwitchRow("Upload on Wi-Fi only", "seedWifiOnly", true, "Finished torrents never seed on mobile data")
            SwitchRow("Remove when finished seeding", "autoRemove", false, "Optional. Takes a torrent off the list once it has finished seeding. The downloaded files are kept.")

            SectionTitle(Icons.Filled.Security, "Privacy and safety")
            RouteSettings()
            SwitchRow("Resume downloads after restart", "resumeBoot", true,
                "After the phone restarts and you unlock it, resume unfinished downloads under the same network rules. Paused downloads and an explicit stop stay stopped.")
            ChoiceRow("Encryption", "encryption", 1, listOf(
                Triple(0, "Off", "Plain connections only."),
                Triple(1, "Prefer (recommended)", "Uses encrypted connections whenever the other peer supports them, and plain ones when it doesn't. You get every peer."),
                Triple(2, "Require (optional)", "Only connects to peers that use encryption. Your internet provider finds it harder to see what the traffic is, but there are fewer peers to download from, so some downloads may be slower. Entirely up to you.")),
                "Scrambles torrent traffic so simple network filters don't recognise it. It doesn't hide your IP address; a VPN does that.")
            ProPrivacySettings()
            SwitchRow("Safety checks", "safety", true, "Warn about likely fakes and refuse to open program files (.exe, .apk and similar)")
            TextRow("IP blocklist", "blocklistUrl", "", "Web address of a blocklist in P2P or DAT format (plain or .gz). Leave empty for none.", display = { if (it.isBlank()) "None" else "$rules ranges" }) { url ->
                scope.launch(Dispatchers.IO) {
                    if (url.isBlank()) { Blocklist.clear(ctx); rules = 0; Ui.say("Blocklist removed") }
                    else { Ui.say("Downloading blocklist…"); val n = Blocklist.download(ctx, url); rules = maxOf(0, n); Ui.say(if (n >= 0) "Blocklist loaded: $n ranges" else "Could not load that blocklist") }
                }
            }

            TranslationSection()

            SectionTitle(Icons.Filled.Hub, "DHT index")
            ChoiceRow("Crawler runs", "crawlMode", 0, listOf(
                Triple(0, "Off", "The index stops growing."),
                Triple(1, "Charging and open", "While Swarm Pro is open, and in the background while charging on Wi-Fi. Recommended."),
                Triple(2, "Only while open", "Only while you have Swarm Pro on screen. Slowest growth."),
                Triple(3, "Always", "Whenever Swarm Pro is running. Fastest growth, noticeable battery use."))) { Crawler.want("always", it == 3); Crawler.update() }
            DhtSlider()
            SwitchRow("Hide adult content", "adultFilter", true, "Torrents with adult names are left out of the index")
            NumberRow("Index size limit", "indexMax", 300000, "torrents", "300000 torrents", "When the index passes this many, the oldest entries are dropped.", 5_000_000)
            ValueRow("Clear the index", if (indexCount >= 0) "%,d".format(indexCount) else "", "Deletes everything the crawler has found") { clearIndex = true }
        }
    }
    if (clearIndex) ChoiceDialog("Clear the DHT index?", "Keep it", "Clear", { clearIndex = false }, {
        clearIndex = false
        scope.launch(Dispatchers.IO) { Db.get(ctx).dhtClear(); indexCount = 0; Ui.say("DHT index cleared") }
    }) { Text("The crawler will start again from empty.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp)) }
}


/** Settings > Translation: switch it on, download or remove each language pack, and see what it is doing. */
@Composable
fun TranslationSection() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var on by remember { mutableStateOf(Prefs.translate) }
    var installed by remember { mutableStateOf(TranslationPacks.installedLangs(ctx).toSet()) }
    var busy by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    val cancel = remember { AtomicBoolean(false) }
    var redo by remember { mutableStateOf(false) }
    var done by remember { mutableLongStateOf(-1) }
    val status by Translator.status.collectAsState()
    val tick by Translator.indexTick.collectAsState()
    LaunchedEffect(on, tick) { if (on) done = withContext(Dispatchers.IO) { Db.get(ctx).dhtTranslatedCount() } }

    SectionTitle(Icons.Filled.Translate, "Translation")
    if (!NativeTranslator.supported) {
        Text("Translation needs a 64-bit ARM phone, which this one isn't.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 6.dp))
        return
    }
    Row(Modifier.fillMaxWidth().clickable { on = !on; Prefs.setB("translate", on); if (on) Translator.kickIndex(ctx) }.padding(horizontal = 22.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Show foreign titles in English", fontSize = 16.sp)
            Text("Russian, Chinese and Japanese names get an English line underneath, in Search and the DHT tab, and English words find them in the DHT tab.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(on, { on = it; Prefs.setB("translate", it); if (it) Translator.kickIndex(ctx) })
    }
    if (!on) return
    Text("Translating happens on your phone with Mozilla's open-source Firefox translation engine, so titles are never sent anywhere. Each language pack downloads once from Mozilla and is checked before it is used.",
        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp))
    TranslationPacks.packs.forEach { p ->
        val have = p.lang in installed
        Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 12.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.label + " to English", fontSize = 16.sp)
                Text(when { have -> "Downloaded · ${Fmt.size(p.bytes)}"; busy == p.lang -> "Downloading… ${(progress * 100).toInt()}% of ${Fmt.size(p.bytes)}"; else -> "Not downloaded · ${Fmt.size(p.bytes)}" },
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (busy == p.lang) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp, end = 12.dp))
            }
            when {
                have -> OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { TranslationPacks.remove(ctx, p.lang); installed = installed - p.lang; Ui.say("${p.label} pack removed") } }) { Text("Remove") }
                busy == p.lang -> TextButton(onClick = { cancel.set(true) }) { Text("Cancel") }
                else -> Button(onClick = {
                    if (busy != null) return@Button
                    busy = p.lang; progress = 0f; cancel.set(false)
                    scope.launch(Dispatchers.IO) {
                        try {
                            TranslationPacks.download(ctx, p.lang, cancel) { d, t -> progress = if (t > 0) d.toFloat() / t else 0f }
                            installed = installed + p.lang
                            Ui.say("${p.label} pack ready. Titles are being translated.")
                            Translator.kickIndex(ctx)
                        } catch (e: java.util.concurrent.CancellationException) { Ui.say("Download cancelled")
                        } catch (e: Exception) { Ui.say(e.message?.takeIf { it.endsWith(".") } ?: "Could not download the ${p.label} pack. Check your connection and try again.") }
                        busy = null
                    }
                }, enabled = busy == null) { Text("Download") }
            }
        }
    }
    if (installed.isEmpty()) Text("Download at least one language pack to start.", fontSize = 13.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp))
    if (status.isNotBlank()) Text(status, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp))
    else if (installed.isNotEmpty() && done >= 0) Text("%,d titles in your DHT index translated so far.".format(done), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp))
    if (installed.isNotEmpty()) ValueRow("Translate everything again", "", "Clears the English titles and translates them again") { redo = true }
    if (redo) ChoiceDialog("Translate everything again?", "Cancel", "Start", { redo = false }, {
        redo = false
        scope.launch(Dispatchers.IO) { Db.get(ctx).dhtClearEnglish(); Translator.kickIndex(ctx); Ui.say("Translating again in the background") }
    }) { Text("This can take a while for a big index. It pauses during Battery Saver unless the phone is charging.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp)) }
}

/** Swarm Pro's privacy settings: lock to the VPN, leak check, SOCKS5 proxy, app lock and the vault. All optional. */
@Composable
private fun ProPrivacySettings() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun verify(action: () -> Unit) { if (Prefs.lockOn) pending = action else action() }
    pending?.let { action ->
        uk.jj.swarm.ConfirmItsYou({
            pending = null
            if (!uk.jj.swarm.AppLock.locked.value && !Prefs.recoveryRequired) action()
        }, { pending = null })
    }
    var checking by remember { mutableStateOf(false) }
    var leak by remember { mutableStateOf<uk.jj.swarm.LeakCheck.Result?>(null) }
    var leakFailed by remember { mutableStateOf(false) }
    var disclose by remember { mutableStateOf(false) }
    ValueRow("Check public IP", if (checking) "Checking…" else "", "Optional one-time HTTPS request to ipinfo.io. Automatic VPN detection stays on this device.") {
        if (!checking) disclose = true
    }
    if (disclose) ChoiceDialog("Send a request to ipinfo.io?", "Cancel", "Check now", { disclose = false }, {
        disclose = false
        scope.launch { checking = true; leakFailed = false; leak = uk.jj.swarm.LeakCheck.run(); leakFailed = leak == null; checking = false }
    }) {
        Text("This third party will receive your current outgoing IP address. Without a VPN or proxy this could identify your home or mobile connection. This only checks this web request. It cannot prove that other traffic is protected.")
    }
    leak?.let { r ->
        AlertDialog(onDismissRequest = { leak = null }, title = { Text(if (r.vpn) "Android reports a VPN" else "No VPN detected") }, text = {
            Column {
                Text(r.ip, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                if (r.place.isNotBlank()) Text(r.place, fontSize = 14.sp)
                if (r.provider.isNotBlank()) Text(r.provider, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Address reported by ipinfo.io for this request. Check your VPN provider and whether the app is included in the tunnel.", fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
            }
        }, confirmButton = { TextButton(onClick = { leak = null }) { Text("OK") } })
    }
    if (leakFailed) { LaunchedEffect(Unit) { Ui.say("Couldn't check just now. Is the phone online?"); leakFailed = false } }

    var editingProxy by remember { mutableStateOf(false) }
    ValueRow("SOCKS5 proxy", if (Prefs.proxyOn) "On" else "Off",
        "Save the server and credentials together. An invalid or unavailable proxy blocks connections. Changing the address, port or username clears the password.") {
        verify { editingProxy = true }
    }
    if (editingProxy) ProxyEditor { editingProxy = false }

    // Swarm Pro 1.2: the app lock is also the vault's key (Argon2id, sealed by the security chip).
    val act = ctx as? androidx.fragment.app.FragmentActivity
    var lock by remember { mutableStateOf(Prefs.lockOn) }
    var setPin by remember { mutableStateOf<Boolean?>(null) }   // true: turning on, false: changing
    var working by remember { mutableStateOf<String?>(null) }
    var bio by remember { mutableStateOf(uk.jj.swarm.secure.BioKey.enrolled(ctx)) }
    var erase by remember { mutableStateOf(uk.jj.swarm.secure.Keyring.guard.eraseEnabled) }
    var eraseAsk by remember { mutableStateOf(false) }
    fun changeErase(on: Boolean) {
        verify {
            try {
                uk.jj.swarm.secure.Keyring.guard.setErase(on)
                erase = on
            } catch (_: Exception) {
                uk.jj.swarm.secure.SecurePrefs.requireRecovery()
            }
        }
    }
    fun off() {
        if (uk.jj.swarm.AppLock.turnOff()) { lock = false; bio = false; Ui.say("App lock is off") }
        else Ui.say("Your vault has files in it, and its key goes with the ${uk.jj.swarm.AppLock.word}. Move them out or delete them first.")
    }
    var askOff by remember { mutableStateOf(false) }
    if (askOff) ChoiceDialog("Turn off App lock?", "Cancel", "Turn off", { askOff = false }, {
        askOff = false
        verify { off() }
    }) {
        Text("Anyone who can use your phone will be able to open Swarm Pro. New downloads will no longer seal automatically. You must empty the vault before turning off App lock.")
    }
    Row(Modifier.fillMaxWidth().clickable { if (lock) askOff = true else setPin = true }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("App lock", fontSize = 16.sp)
            Text("Asks for your PIN, password or fingerprint to open Swarm Pro. Hides private screens from screenshots and recent apps. Downloads can continue while locked.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(lock, { on -> if (on) setPin = true else askOff = true })
    }
    if (lock) {
        // Not offered while the fingerprint step is on: that step already asks for the fingerprint, with the PIN or password.
        if (uk.jj.swarm.AppLock.strongBiometric(ctx) && !uk.jj.swarm.AppLock.presenceOn) Row(Modifier.fillMaxWidth().clickable {
            verify { if (bio) { uk.jj.swarm.secure.BioKey.disable(ctx); Prefs.setB("lockBio", false); bio = false } else if (act != null) uk.jj.swarm.AppLock.enrolBiometric(act) { bio = it; if (it) Ui.say("Fingerprint unlock is on") } }
        }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Unlock with fingerprint", fontSize = 16.sp)
                Text("Your fingerprint or face unlock opens Swarm Pro and the vault as well as the ${uk.jj.swarm.AppLock.word}. If you add a new fingerprint to the phone, this turns itself off until you turn it on again.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(bio, null)
        }
        ValueRow("Change PIN or password", if (uk.jj.swarm.AppLock.isPassword) "Password" else "PIN", "You can switch between a PIN and a password; the vault keeps its files") { verify { setPin = false } }
        // 1.4: the optional fingerprint step, auto-seal, and a plain warning when the chip could not seal the lock.
        var presence by remember { mutableStateOf(uk.jj.swarm.AppLock.presenceOn) }
        var presenceAsk by remember { mutableStateOf(false) }
        val chipBound = remember(lock, presence, working) { uk.jj.swarm.secure.Keyring.chipBound }
        if (!chipBound) Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 10.dp)) {
            Text("Not sealed by the security chip", fontSize = 16.sp, color = MaterialTheme.colorScheme.error)
            Text("This phone's security chip could not be used, so the lock is protected by your ${uk.jj.swarm.AppLock.word} alone. If Swarm Pro's files were copied off the phone, guesses could be tried on a computer with no waiting." +
                (if (uk.jj.swarm.AppLock.isPassword) " Keep the password long." else " A PIN is too easy to guess like that: change it to a long password above.") + " Swarm Pro tries the chip again every time you unlock.",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (chipBound) Row(Modifier.fillMaxWidth().clickable {
            verify { if (presence) { if (uk.jj.swarm.AppLock.turnOffPresence()) { presence = false; Ui.say("Fingerprint step is off") } else Ui.say("That didn't work. Lock and unlock Swarm Pro, then try again.") } else presenceAsk = true }
        }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Fingerprint step on unlock", fontSize = 16.sp)
                Text("Optional. After you enter your ${uk.jj.swarm.AppLock.word}, the phone asks for your fingerprint, face or screen lock, and only then is the ${uk.jj.swarm.AppLock.word} tried. The phone's security chip enforces it, so nobody can try guesses without you.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(presence, null)
        }
        if (presenceAsk) ChoiceDialog("Turn on the fingerprint step?", "Cancel", "Turn on", { presenceAsk = false }, {
            presenceAsk = false
            if (act != null) uk.jj.swarm.AppLock.turnOnPresence(act) { err -> if (err == null) { presence = true; bio = false; Ui.say("Fingerprint step is on") } else Ui.say(err) }
        }) {
            Text("If this phone's screen lock is ever removed (set to None or Swipe), the phone deletes the key for this step. Swarm Pro's lock and vault could then never be opened again: the vault and your private downloads would be lost, because Swarm Pro has no backup or recovery code. Only turn this on if you will keep a screen lock on the phone.\n\nUnlocking with a fingerprint alone is turned off while this is on. You will be asked to confirm it's you twice now.",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        }
        var sealWarn by remember { mutableStateOf<Int?>(null) }
        var sealMode by remember { mutableIntStateOf(uk.jj.swarm.AutoSeal.mode) }
        var sealOpen by remember { mutableStateOf(false) }
        val sealNames = listOf("As soon as it finishes", "After seeding ends", "Off")
        ValueRow("Seal downloads into the vault", sealNames[sealMode], "A sealed file stops sharing. Until sealing succeeds, pieces can still upload. Playback or low storage may delay sealing.") { sealOpen = true }
        if (sealOpen) AlertDialog(onDismissRequest = { sealOpen = false }, title = { Text("Seal downloads into the vault") }, confirmButton = { TextButton(onClick = { sealOpen = false }) { Text("Close") } }, text = {
            Column {
                listOf("Start sealing as soon as each download finishes. Check the vault to confirm it succeeded.",
                    "Files stay unsealed while the torrent seeds, then are encrypted when seeding ends by your seeding settings.",
                    "Nothing is sealed by itself. Finished downloads stay unsealed until you seal them by hand.").forEachIndexed { i, help ->
                    Row(Modifier.fillMaxWidth().clickable { sealOpen = false; if (i == sealMode) return@clickable; if (i == 0) verify { Prefs.setI("autoSeal", 0); sealMode = 0 } else sealWarn = i }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(i == sealMode, null)
                        Column(Modifier.padding(start = 10.dp)) { Text(sealNames[i], fontSize = 15.sp); Text(help, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
        })
        sealWarn?.let { m ->
            ChoiceDialog(if (m == 1) "Seal only after seeding ends?" else "Turn auto-seal off?", "Cancel", if (m == 1) "Change" else "Turn off", { sealWarn = null }, { sealWarn = null; verify { Prefs.setI("autoSeal", m); sealMode = m } }) {
                Text(if (m == 1) "New private downloads keep their storage encryption. Vault protection with your PIN or password waits until seeding ends. Choosing Keep seeding can delay sealing indefinitely."
                    else "New private downloads keep their storage encryption. You’ll need to seal each file manually for the extra protection of the vault.",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
        }
        Row(Modifier.fillMaxWidth().clickable { if (erase) changeErase(false) else eraseAsk = true }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Erase after 10 wrong tries", fontSize = 16.sp)
                Text("Optional. The fourth wrong PIN or password starts a 30-second wait. Further wrong tries increase the delay, even after a restart. With this on, the 10th wrong try in a row starts erasing the vault, private downloads, history, feeds, sources, credentials, the DHT index and saved settings apart from network protections.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(erase, { on -> if (on) eraseAsk = true else changeErase(false) })
        }
        ValueRow("Vault", "${uk.jj.swarm.secure.Vault.count(ctx)} files", "Files sealed inside Swarm Pro, encrypted with the key your PIN or password opens") { Ui.go.value = "vault" }
    }
    uk.jj.swarm.ManualEraseRow()
    if (eraseAsk) ChoiceDialog("Erase after 10 wrong tries?", "Cancel", "Turn on", { eraseAsk = false }, { eraseAsk = false; changeErase(true) }) {
        Text("If someone gets the PIN or password wrong 10 times in a row, Swarm Pro erases the vault, private downloads, history, saved searches, feeds, sources, credentials, the DHT index and most settings. After cleanup, App lock resets. Network restrictions remain. Public files, exported copies and saved backups remain.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
    }
    setPin?.let { turningOn ->
        uk.jj.swarm.SetPinDialog({ p, isPassword ->
            setPin = null
            act?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            working = if (turningOn) "Turning the lock on…" else if (isPassword) "Changing the password…" else "Changing the PIN…"
            scope.launch {
                val ok = withContext(Dispatchers.Default) { try { if (turningOn) uk.jj.swarm.AppLock.turnOn(p, isPassword) else uk.jj.swarm.AppLock.changePin(p, isPassword); true } catch (e: Exception) { false } }
                working = null
                if (!ok) { if (!Prefs.lockOn) act?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE); Ui.say("Could not update your app lock. Please retry.") }
                else if (turningOn) {
                    lock = true; Ui.say("App lock is on")
                    if (act != null && Prefs.lockBio && uk.jj.swarm.AppLock.strongBiometric(ctx)) uk.jj.swarm.AppLock.enrolBiometric(act) { bio = it }
                } else Ui.say(if (isPassword) "Password saved" else "PIN saved")
            }
        }, { setPin = null })
    }
    working?.let { w -> AlertDialog(onDismissRequest = {}, title = { Text(w) }, text = { LinearProgressIndicator(Modifier.fillMaxWidth()) }, confirmButton = {}) }

    ValueRow("History and settings", if (uk.jj.swarm.secure.DataKey.chipBacked) "Encrypted" else "Encrypted, not chip-sealed",
        if (uk.jj.swarm.secure.DataKey.chipBacked) "Your torrent list, saved searches, feeds, search sites and settings are stored encrypted with a key sealed by this phone's security chip, so a copy taken off the phone can't be read. With the app lock on, your search history, play positions and downloaded-before list are encrypted with the key your PIN or password opens."
        else "These records use Android Keystore. Hardware protection could not be confirmed. With app lock on, your PIN or password also protects your private history.") {}

}
