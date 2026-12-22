// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package uk.jj.swarm.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import sh.calvin.reorderable.ReorderableItem
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch
import uk.jj.swarm.Actions
import uk.jj.swarm.Fmt
import uk.jj.swarm.Prefs
import uk.jj.swarm.Ui
import uk.jj.swarm.askAllFiles
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.TItem
import uk.jj.swarm.engine.TState
import uk.jj.swarm.hasAllFiles

@Composable
fun TorrentsScreen(nav: NavHostController, openMenu: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val all by Engine.torrents.collectAsState()
    val blocked by Engine.blocked.collectAsState()
    val vpnWarn by Engine.vpnWarn.collectAsState()
    var releaseVpn by remember { mutableStateOf<Boolean?>(null) }
    releaseVpn?.let { forget ->
        ConfirmDirect(forget) { releaseVpn = null }
    }
    val ready by Engine.ready.collectAsState()
    var vpnHidden by rememberSaveable { mutableStateOf(false) }
    val altState by Engine.altState.collectAsState()
    val prefTick by Prefs.tick.collectAsState()
    val altOn = remember(prefTick) { Prefs.altOn }   // "Hide" for this visit only
    var sub by remember { mutableIntStateOf(0) }   // opens on All, so a torrent that finishes in seconds is still seen
    var filtering by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    var selecting by remember { mutableStateOf(false) }
    val selected = remember { mutableStateListOf<String>() }
    var addOpen by remember { mutableStateOf(false) }
    var deleteOpen by remember { mutableStateOf(false) }
    var fallbackDir by remember { mutableStateOf(false) }
    val update by uk.jj.swarm.Updater.available.collectAsState()
    LaunchedEffect(Unit) { try { uk.jj.swarm.Updater.check() } catch (e: Exception) { } }
    LaunchedEffect(ready) { if (ready) fallbackDir = Engine.usingFallbackDir() && !hasAllFiles() }

    val downloading = all.filter { !it.completed }
    val complete = all.filter { it.completed }
    val shown = (when (sub) { 1 -> downloading; 2 -> complete; else -> all }).filter { filter.isBlank() || it.name.contains(filter.trim(), true) }

    BackHandler(enabled = selecting || filtering) { if (selecting) { selecting = false; selected.clear() } else { filtering = false; filter = "" } }

    Page(
        title = if (selecting) "${selected.size} Torrent${if (selected.size == 1) "" else "s"}" else "Torrents",
        nav = if (selecting) Icons.Filled.Close else Icons.Filled.Menu,
        onNav = { if (selecting) { selecting = false; selected.clear() } else openMenu() },
        actions = {
            if (selecting) {
                TextButton(onClick = { if (selected.size == shown.size) selected.clear() else { selected.clear(); selected.addAll(shown.map { it.hash }) } }) { Text(if (selected.size == shown.size && shown.isNotEmpty()) "Cancel All" else "Select All") }
            } else {
                // Swarm Pro: one tap between the normal and the second speed limits
                if (altOn) IconButton(onClick = { Prefs.setB("altNow", !Prefs.altNow); Ui.say(if (Prefs.altNow) "Using the second speed limits" else if (Engine.altActive()) "Second limits stay on: it's inside their hours" else "Back to the normal speed limits") }) {
                    Icon(Icons.Filled.Speed, if (altState) "Second speed limits are on" else "Switch to the second speed limits", tint = if (altState) MaterialTheme.colorScheme.tertiary else LocalContentColor.current)
                }
                IconButton(onClick = { filtering = true }) { Icon(Icons.Filled.Search, "Filter torrents") }
                IconButton(onClick = { addOpen = true }) { Icon(Icons.Filled.AddLink, "Add torrent") }
                IconButton(onClick = { selecting = true }) { Icon(Icons.Filled.Checklist, "Select") }
            }
        },
        header = if (filtering && !selecting) ({ SearchHeader(filter, { filter = it }, "Filter your torrents", { filtering = false; filter = "" }, {}) }) else null,
    ) {
        SubTabs(listOf("All", "Downloading", "Complete"), sub) { sub = it }
        if ((blocked == Engine.VPN_HOLD || blocked == Engine.VPN_WAIT) && Prefs.vpnMode != 2 && !Prefs.vpnBind)
            Banner2(blocked.orEmpty(), MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer,
                "Continue without VPN", { releaseVpn = false }, "I no longer use a VPN", { releaseVpn = true })
        else if (blocked != null) Banner(blocked.orEmpty(), MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
        else if (vpnWarn && !vpnHidden) VpnNotice { vpnHidden = true }
        if (update != null) Banner("Update available: Swarm Pro ${update!!.first}", action = "Open") { try { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(update!!.second))) } catch (e: Exception) { } }
        if (fallbackDir) Banner("Saving inside the app's own folder because file access is off.", action = "Allow") { askAllFiles(ctx) }

        Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 12.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(when (sub) { 1 -> "Downloading (${downloading.size})"; 2 -> "Complete (${complete.size})"; else -> "Torrents (${all.size})" }, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, modifier = Modifier.weight(1f).padding(vertical = 10.dp))
            if (sub != 2 && downloading.isNotEmpty()) {
                val anyRunning = downloading.any { it.state != TState.PAUSED }
                TextButton(onClick = { if (anyRunning) Engine.pauseAll() else Engine.resumeAll() }) { Text(if (anyRunning) "Pause All" else "Resume All") }
            }
        }

        if (shown.isEmpty()) {
            if (!ready) Box(Modifier.fillMaxWidth().padding(top = 80.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else EmptyState("Hi there,", if (filter.isNotBlank()) "Nothing matches that filter." else "Looks like you need to download some content.", if (filter.isBlank()) "Start Downloading" else null) { Ui.tab.value = 1 }
        } else if (sub == 1 && !selecting && filter.isBlank() && shown.size > 1) {
            // Swarm Pro: the Downloading list follows the queue, and the handle on the left drags a torrent up or down it.
            QueueList(shown, nav, Modifier.weight(1f)) { t -> if (t.state == TState.PAUSED) Engine.resume(t.hash) else Engine.pause(t.hash) }
        } else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
            items(shown, key = { it.hash }) { t ->
                TorrentRow(t, selecting, t.hash in selected,
                    onClick = { if (selecting) { if (t.hash in selected) selected.remove(t.hash) else selected.add(t.hash) } else nav.navigate("detail/${t.hash}") },
                    onLong = { if (!selecting) { selecting = true; selected.clear(); selected.add(t.hash) } },
                    onToggle = { if (t.state == TState.PAUSED || (t.completed && t.state == TState.COMPLETE)) Engine.resume(t.hash) else Engine.pause(t.hash) })
            }
        }

        if (selecting) Row(Modifier.fillMaxWidth().height(58.dp)) {
            Box(Modifier.weight(1f).fillMaxHeight().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)).clickable(enabled = selected.isNotEmpty()) {
                Actions.share(ctx, selected.joinToString("\n\n") { Engine.magnetOf(it) })
            }, contentAlignment = Alignment.Center) { Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Share, null, tint = Color.White); Spacer(Modifier.width(8.dp)); Text("Share", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp) } }
            Box(Modifier.weight(1f).fillMaxHeight().background(MaterialTheme.colorScheme.primary).clickable(enabled = selected.isNotEmpty()) { deleteOpen = true }, contentAlignment = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Delete, null, tint = MaterialTheme.colorScheme.onPrimary); Spacer(Modifier.width(8.dp)); Text("Delete", color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp) }
            }
        }
    }

    if (addOpen) AddDialog(onDismiss = { addOpen = false }) { input -> addOpen = false; scope.launch { Ui.say(Actions.addAny(ctx, input, "Added by hand")) } }
    if (deleteOpen) DeleteDialog(selected.size, onNo = { deleteOpen = false }) { files ->
        deleteOpen = false
        val list = selected.toList(); selected.clear(); selecting = false
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { val res = list.map { Engine.remove(it, files) }; Ui.say(deleteSummary(list.size, files, res)) }
    }
}

/** What to tell the user once a delete has finished: what went, or which files could not be deleted. */
fun deleteSummary(count: Int, withFiles: Boolean, res: List<Engine.Removed>): String {
    val t = if (count == 1) "the torrent" else "$count torrents"
    if (!withFiles) return "Deleted $t. ${if (count == 1) "Its" else "Their"} downloaded files are still on this phone."
    val left = res.flatMap { it.left }
    if (left.isEmpty()) {
        val n = res.sumOf { it.files }
        return if (n == 0) "Deleted $t. Nothing had been downloaded yet." else "Deleted $t and $n file${if (n == 1) "" else "s"}, with nothing left behind"
    }
    val names = left.first().name + if (left.size > 1) " and ${left.size - 1} more" else ""
    return "${left.size} file${if (left.size == 1) "" else "s"} couldn't be deleted ($names). " +
        if (!hasAllFiles()) "Turn on All files access for Swarm Pro in your phone's settings, then delete ${if (left.size == 1) "it" else "them"} in your Files app." else "Delete ${if (left.size == 1) "it" else "them"} in your phone's Files app."
}

@Composable
fun DeleteDialog(count: Int, onNo: () -> Unit, onYes: (Boolean) -> Unit) {
    var files by remember { mutableStateOf(false) }
    ChoiceDialog("Are you sure to delete $count torrent${if (count == 1) "" else "s"}?", "Think again", "Yes", onNo, { onYes(files) }) {
        Row(Modifier.fillMaxWidth().padding(top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("And downloaded files", fontSize = 16.sp, modifier = Modifier.weight(1f))
            Switch(files, { files = it })
        }
        Text(if (files) "The torrent and everything it downloaded will be deleted from this phone, your gallery included, with nothing left behind." else "Only the torrent is removed. Downloaded files stay on this phone.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
    }
}

@Composable
fun AddDialog(onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    val clip = remember { Actions.clipboardMagnet(ctx) }
    val pick = rememberLauncherForActivityResult(remember { ActivityResultContracts.OpenDocument() }) { uri -> if (uri != null) { onDismiss(); scope.launch { Ui.say(Actions.addUri(ctx, uri)) } } }
    val scan = rememberLauncherForActivityResult(remember { ScanContract() }) { r -> r.contents?.let { onAdd(it) } }
    ChoiceDialog("Add Torrent", "Cancel", "Add", onDismiss, { if (text.isNotBlank()) onAdd(text) }) {
        Text("Paste a magnet link, an info-hash, or the address of a .torrent file", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
        OutlinedTextField(text, { text = it }, placeholder = { Text("magnet:?xt=… or https://…") }, singleLine = true, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth())
        if (clip != null && text.isBlank()) AssistChip(onClick = { text = clip }, label = { Text("Paste from clipboard") }, leadingIcon = { Icon(Icons.Filled.ContentPaste, null, Modifier.size(18.dp)) }, modifier = Modifier.padding(top = 6.dp))
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { pick.launch(arrayOf("application/x-bittorrent", "application/octet-stream", "*/*")) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) { Icon(Icons.Filled.FolderOpen, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("File", maxLines = 1) }
            OutlinedButton(onClick = { scan.launch(ScanOptions().setOrientationLocked(true).setBeepEnabled(false).setPrompt("Point at a magnet QR code")) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp)) { Icon(Icons.Filled.QrCodeScanner, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Scan QR", maxLines = 1) }
        }
    }
}

@Composable
fun TorrentTile(completed: Boolean, size: Int = 62) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = if (completed) 0.85f else 0.6f)), contentAlignment = Alignment.Center) {
        Icon(if (completed) Icons.Filled.DownloadDone else Icons.Filled.Hive, null, tint = Color.White, modifier = Modifier.size((size * 0.5f).dp))
    }
}

fun stateLine(t: TItem): String = when (t.state) {
    TState.META -> "Finding details…" + if (t.peers > 0) " (${t.peers} peers)" else ""
    TState.CHECKING -> "Checking files…"
    TState.DOWNLOADING -> (if (t.eta >= 0) Fmt.eta(t.eta) else "∞") + "  (${Fmt.speed(t.dl.toLong())})"
    TState.SEEDING -> "Seeding  ↑ ${Fmt.speed(t.ul.toLong())}  ratio ${"%.2f".format(t.ratio)}"
    TState.COMPLETE -> "Complete"
    TState.PAUSED -> "Paused"
    TState.QUEUED -> "Queued"
    TState.ERROR -> "Error: ${t.error ?: "unknown"}"
}

@Composable
private fun TorrentRow(t: TItem, selecting: Boolean, selected: Boolean, onClick: () -> Unit, onLong: () -> Unit, onToggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLong).padding(horizontal = 22.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        TorrentTile(t.completed)
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
            Text(t.name, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp)
            Text(if (t.hasMeta) (if (t.completed) Fmt.size(t.total) else "${Fmt.size(t.done)} / ${Fmt.size(t.total)}") else "Size not known yet", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp))
            Row(Modifier.padding(top = 2.dp)) {
                Text(stateLine(t), fontSize = 13.sp, color = if (t.state == TState.ERROR) MaterialTheme.colorScheme.error else if (t.state == TState.PAUSED) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (!t.completed) Text("${(t.progress * 100).toInt()}%", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!t.completed) LinearProgressIndicator(progress = { t.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(3.dp).clip(RoundedCornerShape(2.dp)), trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f), gapSize = 0.dp, drawStopIndicator = {})
        }
        if (selecting) Box(Modifier.size(30.dp).clip(CircleShape).background(if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) { if (selected) Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.surface, modifier = Modifier.size(20.dp)) }
        else Box(Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer).clickable(onClick = onToggle), contentAlignment = Alignment.Center) {
            val paused = t.state == TState.PAUSED || t.state == TState.COMPLETE
            Icon(if (paused) (if (t.completed) Icons.Filled.Upload else Icons.Filled.ArrowDownward) else Icons.Filled.Pause, if (paused) "Resume" else "Pause", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
        }
    }
}

fun qrBitmap(text: String, size: Int = 640): Bitmap? = try { BarcodeEncoder().encodeBitmap(text, BarcodeFormat.QR_CODE, size, size) } catch (e: Exception) { null }

@Composable
fun QrDialog(text: String, onClose: () -> Unit) {
    val bmp = remember(text) { qrBitmap(text) }
    AlertDialog(onDismissRequest = onClose, confirmButton = { TextButton(onClick = onClose) { Text("Close") } }, title = { Text("Scan to add this torrent") }, text = {
        if (bmp != null) Image(bmp.asImageBitmap(), "QR code", Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp)).background(Color.White).padding(8.dp)) else Text("This link is too long for a QR code.")
    })
}

@Composable
private fun VpnNotice(onHide: () -> Unit) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
        Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.VpnKey, null, tint = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("No VPN detected", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onTertiaryContainer)
            }
            Text("Without a VPN, peers, trackers and websites may see your public IP address. Turn on Strict mode to require a VPN.",
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.padding(top = 4.dp, end = 8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {

                TextButton(onClick = onHide) { Text("Hide", fontSize = 13.sp) }
            }
        }
    }
}

/** Swarm Pro: the Downloading list in queue order, with a drag handle on each row. */
@Composable
private fun QueueList(items: List<TItem>, nav: NavHostController, modifier: Modifier, onToggle: (TItem) -> Unit) {
    val byHash = items.associateBy { it.hash }
    var order by remember { mutableStateOf(items.map { it.hash }) }
    // queue order read off the main thread, and again when torrents arrive or finish (not while dragging)
    LaunchedEffect(items.map { it.hash }.toSet()) { val hs = items.map { it.hash }; order = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Engine.queueOrder(hs) } }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val reorder = sh.calvin.reorderable.rememberReorderableLazyListState(listState) { from, to ->
        // move by key, so a torrent that has just finished or been removed can't throw the positions out
        val list = order.filter { it in byHash }.toMutableList()
        val a = list.indexOf(from.key as String); val b = list.indexOf(to.key as String)
        if (a >= 0 && b >= 0) { list.add(b, list.removeAt(a)); order = list }
    }
    LazyColumn(modifier, state = listState, contentPadding = PaddingValues(bottom = 16.dp)) {
        items(order.filter { it in byHash }, key = { it }) { hash ->
            val t = byHash[hash] ?: return@items
            ReorderableItem(reorder, key = hash) { dragging ->
                Row(Modifier.background(if (dragging) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = {}, modifier = Modifier.draggableHandle(onDragStopped = { Engine.queueApply(order) })) {
                        Icon(Icons.Filled.DragHandle, "Drag to move in the queue", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Box(Modifier.weight(1f)) {
                        TorrentRow(t, false, false, onClick = { nav.navigate("detail/${t.hash}") }, onLong = {}, onToggle = { onToggle(t) })
                    }
                }
            }
        }
    }
}

@Composable
internal fun ConfirmDirect(forget: Boolean, dismiss: () -> Unit) {
    var authenticate by remember { mutableStateOf(false) }
    fun apply() {
        val guard = uk.jj.swarm.engine.VpnGuard
        val net = uk.jj.swarm.engine.Net
        net.refresh()
        if (!Prefs.recoveryRequired && !uk.jj.swarm.AppLock.locked.value && !net.vpnRaw &&
            Prefs.vpnMode == 1 && !Prefs.vpnBind && !net.unavailable && guard.holding.value) {
            if (forget) guard.noVpnAnyMore() else guard.carryOn()
            Ui.say(if (guard.blocking()) "VPN protection is still required" else "Continuing without a VPN")
        } else Ui.say("The network or your protection settings changed. Check the current status.")
        dismiss()
    }
    if (authenticate) uk.jj.swarm.ConfirmItsYou({ apply() }, dismiss)
    else AlertDialog(onDismissRequest = dismiss,
        title = { Text("Expose your IP address?", color = MaterialTheme.colorScheme.error) },
        text = { Text("Downloads, uploads, searches and web requests may resume immediately. Peers, trackers and websites may see your public IP address. " +
            if (forget) "Swarm Pro will stop waiting on future launches until you next use a VPN."
            else "This exception ends when the VPN reconnects or the app process restarts.") },
        confirmButton = { TextButton(onClick = { if (Prefs.lockOn) authenticate = true else apply() }) { Text("Continue without VPN") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Stay paused") } })
}
