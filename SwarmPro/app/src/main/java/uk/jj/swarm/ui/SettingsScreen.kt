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
            var priv by remember { mutableStateOf(Prefs.privateDownloads) }
            var moving by remember { mutableStateOf(false) }
            SwitchRow("Keep downloads private", "privateDownloads", true, "Downloads stay in Swarm Pro's own storage, which your gallery, other apps and a computer plugged in by USB can't see, and open only inside Swarm Pro. Copy out or Move out puts one in your gallery; Seal into vault encrypts it. Private downloads are deleted if Swarm Pro is uninstalled.") { priv = it }
            var oldPriv by remember { mutableIntStateOf(0) }
            LaunchedEffect(Unit) { oldPriv = withContext(Dispatchers.IO) { try { uk.jj.swarm.engine.Engine.oldPrivateCount() } catch (e: Throwable) { 0 } } }
            var hideUsb by remember { mutableStateOf(false) }
            if (oldPriv > 0) ValueRow("Hide older private downloads from USB", "$oldPriv files", "Private downloads saved before version 1.2 are in a folder a computer can see over USB. This moves them into Swarm Pro's internal storage.") { hideUsb = true }
            if (hideUsb) ChoiceDialog("Hide them from USB?", "Cancel", "Move them", { hideUsb = false }, {
                hideUsb = false
                scope.launch(Dispatchers.IO) { val n = uk.jj.swarm.engine.Engine.movePrivateInside(); oldPriv = 0; Ui.say(if (n == 0) "Nothing to move" else "Moving $n item${if (n == 1) "" else "s"} into internal storage. Big files can take a few minutes.") }
            }) { Text("Torrents keep downloading and sharing while they move. Big files take a while, and need room for a second copy while each one moves.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp)) }
            if (priv) ValueRow("Make older downloads private", "", "Moves downloads saved before this into Swarm Pro's private storage and takes them out of your gallery. Videos you added to the gallery yourself stay there.") { moving = true }
            else TextRow("Default Download Folder", "baseDir", Prefs.defaultBase, "Full path of the folder downloads are saved in.", display = { it.trimEnd('/').substringAfterLast('/') })
            if (moving) ChoiceDialog("Make older downloads private?", "Cancel", "Move them", { moving = false }, {
                moving = false
                scope.launch(Dispatchers.IO) { val n = uk.jj.swarm.engine.Engine.makeAllPrivate(); Ui.say(if (n == 0) "All your downloads are already private" else "Moving $n torrent${if (n == 1) "" else "s"} into private storage. Big files can take a minute.") }
            }) { Text("Torrents keep downloading and sharing while they move. Files left behind by torrents you removed earlier stay where they are; delete or move them from the Video tab.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp)) }
            if (!allFiles) ValueRow("File access", "Off", "Needed to save into Download and to sort files. Tap to allow.") { askAllFiles(ctx); allFiles = hasAllFiles() }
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
            SwitchRow("Watch folder", "watchOn", false, "Optional. While Swarm Pro is running, any .torrent file saved into the folder below is added by itself, then renamed to end in .added. Needs file access.") { on -> watch = on; if (on) java.io.File(Prefs.watchDir).mkdirs() }
            if (watch) TextRow("Watch folder location", "watchDir", java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "Torrents").absolutePath, "The folder to watch, for example /storage/emulated/0/Download/Torrents", display = { it.substringAfter("/storage/emulated/0/") }) { java.io.File(it).mkdirs() }
            SwitchRow("Download in order", "sequentialDefault", false, "New torrents download start to finish so video can play sooner. Slightly slower overall.")
            SwitchRow("Add public trackers", "addTrackers", true, "Adds well-known open trackers to each torrent so it finds peers faster")
            TextRow("Tracker list", "trackers", Prefs.DEFAULT_TRACKERS, "One tracker address per line. Also used to look up seeders and leechers.", lines = 5, display = { "${it.lines().count { l -> l.isNotBlank() }} trackers" })

            SectionTitle(Icons.Filled.Upload, "Seeding")
            ChoiceRow("After a download finishes", "seedMode", 1, listOf(
                Triple(0, "Stop", "Stop straight away. Nothing is uploaded after it completes."),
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
            var vpnMode by remember { mutableIntStateOf(Prefs.vpnMode) }
            ChoiceRow("VPN guard", "vpnMode", 1, listOf(
                Triple(0, "Off", "No VPN checks and no notices."),
                Triple(1, "Polite notice", "A friendly notice on the Torrents tab when no VPN is detected. Everything still works as normal."),
                Triple(2, "Strict mode", "Nothing connects at all unless a VPN is on: no downloads, no seeding, not even the DHT crawler. The safest choice, but nothing moves without a VPN.")),
                "Other people in a swarm can see your IP address. A VPN app keeps it private.") { vpnMode = it }
            if (vpnMode != 0) SwitchRow("Pause if the VPN drops", "vpnPauseOnDrop", true, "If your VPN disconnects, every download, seed and search pauses at once and you get a notification. They carry on by themselves when the VPN is back. Once Swarm Pro has seen you use a VPN, it also waits for it whenever it starts without one.")
            if (vpnMode != 0) {
                var user by remember { mutableStateOf(Prefs.vpnUser) }
                if (user) ValueRow("I don't use a VPN any more", "", "Swarm Pro remembers that you use a VPN, so it waits for it before connecting or searching. Tap if you've stopped using one. It starts remembering again if you connect a VPN.") {
                    uk.jj.swarm.engine.VpnGuard.noVpnAnyMore(); user = false; Ui.say("Done. Swarm Pro won't wait for a VPN any more.")
                }
            }
            if (vpnMode == 1) {
                var hidden by remember { mutableStateOf(Prefs.vpnNoticeHidden) }
                if (hidden) ValueRow("Show the VPN notice again", "", "You chose Don't show again on the Torrents tab. Tap to bring it back.") { Prefs.setB("vpnNoticeHidden", false); hidden = false; Ui.say("The VPN notice will show again") }
            }
            ChoiceRow("Encryption", "encryption", 1, listOf(
                Triple(0, "Off", "Plain connections only."),
                Triple(1, "Prefer (recommended)", "Uses encrypted connections whenever the other peer supports them, and plain ones when it doesn't. You get every peer."),
                Triple(2, "Require (optional)", "Only connects to peers that use encryption. Your internet provider finds it harder to see what the traffic is, but there are fewer peers to download from, so some downloads may be slower. Entirely up to you.")),
                "Scrambles torrent traffic so simple network filters don't recognise it. It doesn't hide your IP address; a VPN does that.")
            SwitchRow("Faster connections on home Wi-Fi", "portBoost", false, "Optional, off to start with. Asks your router to open a port to this phone (UPnP and NAT-PMP) and looks for other peers on the same Wi-Fi (local discovery). This can help downloads a little without a VPN, but everyone on that Wi-Fi can see which torrents are running, and the open port is on your real address. It only ever works on Wi-Fi with no VPN and no proxy, so it's best left off unless you're at home.")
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
            ChoiceRow("Crawler runs", "crawlMode", 1, listOf(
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
    SwitchRow("Lock traffic to the VPN", "vpnBind", false, "Optional. Torrent traffic only goes through your VPN's own connection, so nothing can slip out on your normal one, even for a moment. With no VPN connected, nothing connects.")
    var checking by remember { mutableStateOf(false) }
    var leak by remember { mutableStateOf<uk.jj.swarm.LeakCheck.Result?>(null) }
    var leakFailed by remember { mutableStateOf(false) }
    ValueRow("Check what others see", if (checking) "Checking…" else "", "Shows the internet address other people would see right now. Asks ipinfo.io once, only when you tap.") {
        if (!checking) scope.launch { checking = true; leakFailed = false; leak = uk.jj.swarm.LeakCheck.run(); leakFailed = leak == null; checking = false }
    }
    leak?.let { r ->
        AlertDialog(onDismissRequest = { leak = null }, title = { Text(if (r.vpn) "VPN is on" else "No VPN detected") }, text = {
            Column {
                Text(r.ip, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                if (r.place.isNotBlank()) Text(r.place, fontSize = 14.sp)
                if (r.provider.isNotBlank()) Text(r.provider, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(if (r.vpn) "This is the address other people in a swarm see. If it's your VPN's address and not your own, you're covered."
                     else "This is your real internet address, and other people in a swarm can see it. Turn your VPN on to hide it.", fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
            }
        }, confirmButton = { TextButton(onClick = { leak = null }) { Text("OK") } })
    }
    if (leakFailed) { LaunchedEffect(Unit) { Ui.say("Couldn't check just now. Is the phone online?"); leakFailed = false } }

    var proxy by remember { mutableStateOf(Prefs.proxyOn) }
    SwitchRow("SOCKS5 proxy", "proxyOn", false, "Optional. Sends torrent traffic through a SOCKS5 proxy, for VPN services that give you a proxy address rather than an app.") { proxy = it }
    if (proxy) {
        TextRow("Proxy address", "proxyHost", "", "The proxy's address, for example proxy.example.com or 10.64.0.1", display = { it.ifBlank { "Not set" } })
        TextRow("Proxy port", "proxyPort", "1080", "The proxy's port, usually 1080", display = { it })
        TextRow("Proxy username", "proxyUser", "", "Leave empty if your proxy has no username", display = { it.ifBlank { "None" } })
        TextRow("Proxy password", "proxyPass", "", "Leave empty if your proxy has no password", display = { if (it.isBlank()) "None" else "••••••" })
    }

    // Swarm Pro 1.2: the app lock is also the vault's key (Argon2id, sealed by the security chip).
    val act = ctx as? androidx.fragment.app.FragmentActivity
    var lock by remember { mutableStateOf(Prefs.lockOn) }
    var setPin by remember { mutableStateOf<Boolean?>(null) }   // true: turning on, false: changing
    var working by remember { mutableStateOf<String?>(null) }
    var bio by remember { mutableStateOf(uk.jj.swarm.secure.BioKey.enrolled(ctx)) }
    var erase by remember { mutableStateOf(uk.jj.swarm.secure.Keyring.guard.eraseEnabled) }
    var eraseAsk by remember { mutableStateOf(false) }
    fun off() {
        if (uk.jj.swarm.AppLock.turnOff()) { lock = false; bio = false; Ui.say("App lock is off") }
        else Ui.say("Your vault has files in it, and its key goes with the ${uk.jj.swarm.AppLock.word}. Move them out or delete them first.")
    }
    Row(Modifier.fillMaxWidth().clickable { if (lock) off() else setPin = true }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("App lock", fontSize = 16.sp)
            Text("Optional. Asks for your PIN, password or fingerprint to open Swarm Pro, and hides it from the recent-apps preview and screenshots. The PIN or password is also the key to the vault. Downloads carry on while it's locked.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(lock, { on -> if (on) setPin = true else off() })
    }
    if (lock) {
        // Not offered while the fingerprint step is on: that step already asks for the fingerprint, with the PIN or password.
        if (uk.jj.swarm.AppLock.strongBiometric(ctx) && !uk.jj.swarm.AppLock.presenceOn) Row(Modifier.fillMaxWidth().clickable {
            if (bio) { uk.jj.swarm.secure.BioKey.disable(ctx); Prefs.setB("lockBio", false); bio = false } else if (act != null) uk.jj.swarm.AppLock.enrolBiometric(act) { bio = it; if (it) Ui.say("Fingerprint unlock is on") }
        }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Unlock with fingerprint", fontSize = 16.sp)
                Text("Your fingerprint or face unlock opens Swarm Pro and the vault as well as the ${uk.jj.swarm.AppLock.word}. If you add a new fingerprint to the phone, this turns itself off until you turn it on again.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(bio, null)
        }
        ValueRow("Change PIN or password", if (uk.jj.swarm.AppLock.isPassword) "Password" else "PIN", "You can switch between a PIN and a password; the vault keeps its files") { setPin = false }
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
            if (presence) { if (uk.jj.swarm.AppLock.turnOffPresence()) { presence = false; Ui.say("Fingerprint step is off") } else Ui.say("That didn't work. Lock and unlock Swarm Pro, then try again.") } else presenceAsk = true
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
        ValueRow("Seal downloads into the vault", sealNames[sealMode], "Finished private downloads are encrypted into the vault by themselves, even while Swarm Pro is locked. A sealed file can't seed, so by default a torrent stops sharing as soon as it finishes.") { sealOpen = true }
        if (sealOpen) AlertDialog(onDismissRequest = { sealOpen = false }, title = { Text("Seal downloads into the vault") }, confirmButton = { TextButton(onClick = { sealOpen = false }) { Text("Close") } }, text = {
            Column {
                listOf("Each download is encrypted the moment it finishes, and its torrent stops sharing. Safest.",
                    "Files stay unsealed while the torrent seeds, then are encrypted when seeding ends by your seeding settings.",
                    "Nothing is sealed by itself. Finished downloads stay unsealed until you seal them by hand.").forEachIndexed { i, help ->
                    Row(Modifier.fillMaxWidth().clickable { sealOpen = false; if (i == sealMode) return@clickable; if (i == 0) { Prefs.setI("autoSeal", 0); sealMode = 0 } else sealWarn = i }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(i == sealMode, null)
                        Column(Modifier.padding(start = 10.dp)) { Text(sealNames[i], fontSize = 15.sp); Text(help, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
        })
        sealWarn?.let { m ->
            ChoiceDialog(if (m == 1) "Seal only after seeding ends?" else "Turn auto-seal off?", "Cancel", if (m == 1) "Change" else "Turn off", { sealWarn = null }, { Prefs.setI("autoSeal", m); sealMode = m; sealWarn = null }) {
                Text(if (m == 1) "Until a torrent has finished seeding, its files are ordinary files in Swarm Pro's storage. They are hidden from the gallery and other apps, but they are not encrypted, so your PIN or password is not what protects them. With Keep seeding chosen, they are never sealed."
                    else "Finished downloads will stay as ordinary files in Swarm Pro's storage. They are hidden from the gallery and other apps, but they are not encrypted, so your PIN or password is not what protects them. You can still seal a file by hand.",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
        }
        Row(Modifier.fillMaxWidth().clickable { if (erase) { uk.jj.swarm.secure.Keyring.guard.setErase(false); erase = false } else eraseAsk = true }.padding(horizontal = 22.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Erase after 10 wrong tries", fontSize = 16.sp)
                Text("Optional. A wrong PIN or password always makes you wait longer each time, even after a restart. With this on, the 10th wrong try in a row also erases the vault, your private downloads and your search and play history.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(erase, { on -> if (on) eraseAsk = true else { uk.jj.swarm.secure.Keyring.guard.setErase(false); erase = false } })
        }
        ValueRow("Vault", "${uk.jj.swarm.secure.Vault.count(ctx)} files", "Files sealed inside Swarm Pro, encrypted with the key your PIN or password opens") { Ui.go.value = "vault" }
    }
    if (eraseAsk) ChoiceDialog("Erase after 10 wrong tries?", "Cancel", "Turn on", { eraseAsk = false }, { eraseAsk = false; uk.jj.swarm.secure.Keyring.guard.setErase(true); erase = true }) {
        Text("If someone gets the PIN or password wrong 10 times in a row, Swarm Pro erases the vault, your private downloads (with their torrents) and your search and play history, then turns the app lock off. Files in your gallery and torrents saved in public folders are not touched. Nothing erased can be got back.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
    }
    setPin?.let { turningOn ->
        uk.jj.swarm.SetPinDialog({ p, isPassword ->
            setPin = null
            working = if (turningOn) "Turning the lock on…" else if (isPassword) "Changing the password…" else "Changing the PIN…"
            scope.launch {
                val ok = withContext(Dispatchers.Default) { try { if (turningOn) uk.jj.swarm.AppLock.turnOn(p, isPassword) else uk.jj.swarm.AppLock.changePin(p, isPassword); true } catch (e: Exception) { false } }
                working = null
                if (!ok) Ui.say("That didn't work. Close other apps and try again.")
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
        else "This phone's security chip could not be used, so the key for these records is stored beside them and a copy taken off the phone could be read. Swarm Pro tries the chip again each time it starts. With the app lock on, your search history, play positions and downloaded-before list are still encrypted with the key your PIN or password opens.") {}

}
