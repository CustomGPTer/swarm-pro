// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package uk.jj.swarm.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.navigation.NavHostController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.swarm.ConfirmItsYou
import uk.jj.swarm.Fmt
import uk.jj.swarm.ImageToView
import uk.jj.swarm.Kind
import uk.jj.swarm.Prefs
import uk.jj.swarm.Ui
import uk.jj.swarm.VaultActions
import uk.jj.swarm.play.PlayerActivity
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.Vault
import java.io.File

/** 1.9.9: whether a list of the vault has been on screen since the screen was last made. */
internal object VaultScreens {
    @Volatile var seen = false
    @Composable fun Track() { DisposableEffect(Unit) { seen = true; onDispose { } } }
}

/** 1.9.9: vault jobs under way (copying out, sealing, deleting), up to and including the message that says how it went. */
internal object VaultJobs {
    private val count = java.util.concurrent.atomic.AtomicInteger()
    val running: Boolean get() = count.get() > 0
    suspend inline fun during(job: () -> Unit) { begin(); try { job() } finally { end() } }
    @PublishedApi internal fun begin() { count.incrementAndGet() }
    @PublishedApi internal fun end() { count.decrementAndGet() }
}

/**
 * Swarm Pro 1.2: the vault, a list of files sealed inside Swarm Pro.
 * 1.6: press and hold a file to start selecting; tap others to add them; Select all picks every file showing (after the
 * folder and type filters). A bar docked at the bottom then deletes, moves out, sorts into a folder or shares them.
 */
@Composable
fun VaultScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    var items by remember { mutableStateOf<List<Vault.Item>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var job by remember { mutableStateOf<VaultJob?>(null) }
    var bulk by remember { mutableStateOf<BulkJob?>(null) }
    VaultScreens.Track()
    // 1.9.9: not saved with the screen's state, which Android keeps outside Swarm Pro: a folder's name is private too.
    var folder by remember { mutableStateOf<String?>(null) }     // null: all folders
    var type by remember { mutableStateOf<String?>(null) }       // null: all types
    var selecting by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf(setOf<String>()) }
    val ready = Prefs.lockOn && Keyring.unlocked
    LaunchedEffect(reload, ready) { items = if (ready) withContext(Dispatchers.IO) { try { Vault.list(ctx) } catch (e: Exception) { emptyList() } } else emptyList(); loaded = true }

    val folders = Vault.folders(items)
    if (folder != null && folder !in folders) folder = null
    val inFolder = if (folder == null) items else items.filter { it.folder == folder }
    val types = VaultFilter.types(inFolder)
    if (type != null && type !in types) type = null
    val shown = if (type == null) inFolder else inFolder.filter { VaultFilter.typeOf(it.name) == type }
    if (chosen.any { id -> items.none { it.id == id } }) chosen = chosen.filterTo(HashSet()) { id -> items.any { it.id == id } }
    val picked = items.filter { it.id in chosen }
    fun stopSelecting() { selecting = false; chosen = emptySet() }
    BackHandler(selecting) { stopSelecting() }

    BackPage(if (selecting) "${chosen.size} selected" else "Vault", { if (selecting) stopSelecting() else nav.popBackStack() }, actions = {
        if (selecting) {
            val all = shown.isNotEmpty() && shown.all { it.id in chosen }
            TextButton(onClick = { chosen = if (all) chosen - shown.map { it.id }.toSet() else chosen + shown.map { it.id } }, enabled = shown.isNotEmpty()) {
                Text(if (all) "Clear" else if (shown.size < items.size) "Select all showing" else "Select all")
            }
        } else if (items.isNotEmpty()) IconButton(onClick = { selecting = true }) { Icon(Icons.Filled.Checklist, "Select files") }
    }) {
        if (!Prefs.lockOn) {
            EmptyState("The vault needs the app lock.", "Its PIN or password is the vault's key. Turn on App lock in Settings, then seal files from the Video tab or a torrent's Files tab.", "Open Settings") { nav.navigate("settings") }
            return@BackPage
        }
        if (!selecting) Text("Your app lock protects these encrypted files. They stay in Swarm Pro unless you share or export them. Sealed files never seed. Press and hold a file to select several.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp))
        if (loaded && items.isEmpty()) { EmptyState("Nothing sealed yet.", "Use ⋮ on a private video, or press and hold a file in a torrent's Files tab, then Seal into vault."); return@BackPage }

        // Folders, then types. Select all picks what these leave showing.
        if (folders.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(folder == null, { folder = null }, { Text("All ${items.size}") })
            for (f in folders) FilterChip(folder == f, { folder = if (folder == f) null else f }, { Text("$f ${items.count { it.folder == f }}") }, leadingIcon = { Icon(Icons.Filled.Folder, null, Modifier.size(16.dp)) })
        }
        if (types.size > 1) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(type == null, { type = null }, { Text("All types") })
            for (t in types) FilterChip(type == t, { type = if (type == t) null else t }, { Text("$t ${inFolder.count { VaultFilter.typeOf(it.name) == t }}") })
        }
        Text(if (selecting) "${chosen.size} of ${shown.size} picked · ${Fmt.size(picked.sumOf { it.size })}" else "${shown.size} ${if (shown.size == 1) "file" else "files"} · ${Fmt.size(shown.sumOf { it.size })}",
            fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 22.dp, top = 6.dp, bottom = 4.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
            items(shown, key = { it.id }) { v ->
                var menu by remember { mutableStateOf(false) }
                val isChosen = v.id in chosen
                fun toggle() { chosen = if (isChosen) chosen - v.id else chosen + v.id }
                Row(Modifier.fillMaxWidth()
                    .background(if (isChosen) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent)
                    .combinedClickable(
                        onClick = { if (selecting) toggle() else openSealed(ctx, v, shown) },
                        onLongClick = { if (job == null && bulk == null) { if (!selecting) { selecting = true; chosen = setOf(v.id) } else toggle() } },
                    ).padding(start = if (selecting) 8.dp else 22.dp, end = 6.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (selecting) Checkbox(isChosen, { toggle() })
                    // 1.5: a sealed picture shows a preview, decrypted into memory only and wiped when Swarm Pro locks
                    if (Kind.ext(v.name) in Kind.IMAGE) PicThumb(uk.jj.swarm.Pic(null, v), Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)), 24)
                    else Box(Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                        Icon(when { Kind.isVideo(v.name) -> Icons.Filled.Movie; Kind.isAudio(v.name) -> Icons.Filled.MusicNote; else -> Icons.Filled.Description }, null, tint = Color.White)
                    }
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(v.name, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp)
                        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.EnhancedEncryption, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("  " + Fmt.size(v.size) + " · Sealed" + (if (v.folder.isNotBlank() && folder == null) " · ${v.folder}" else ""), fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (!selecting) Box {
                        IconButton(onClick = { menu = true }, enabled = job == null) { Icon(Icons.Filled.MoreVert, "Options for this file") }
                        DropdownMenu(menu, { menu = false }) {
                            if (playable(v.name)) DropdownMenuItem({ Text("Open") }, { menu = false; openSealed(ctx, v, shown) }, leadingIcon = { Icon(Icons.Filled.PlayArrow, null) })
                            DropdownMenuItem({ Text("Copy out to Gallery") }, { menu = false; job = VaultJob(OutKind.COPY, v) }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) })
                            DropdownMenuItem({ Text("Move out to Gallery") }, { menu = false; job = VaultJob(OutKind.MOVE, v) }, leadingIcon = { Icon(Icons.Filled.Output, null) })
                            DropdownMenuItem({ Text("Move to folder") }, { menu = false; bulk = BulkJob(BulkKind.FOLDER, listOf(v)) }, leadingIcon = { Icon(Icons.Filled.DriveFileMove, null) })
                            DropdownMenuItem({ Text("Share") }, { menu = false; bulk = BulkJob(BulkKind.SHARE, listOf(v)) }, leadingIcon = { Icon(Icons.Filled.Share, null) })
                            DropdownMenuItem({ Text("Delete") }, { menu = false; bulk = BulkJob(BulkKind.DELETE, listOf(v)) }, leadingIcon = { Icon(Icons.Filled.Delete, null) })
                        }
                    }
                }
            }
        }

        // What to do with the files picked. Docked to the bottom of the screen.
        if (selecting) Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 2.dp) {
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                @Composable fun act(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, k: BulkKind) =
                    TextButton(onClick = { bulk = BulkJob(k, picked) }, enabled = picked.isNotEmpty() && bulk == null, contentPadding = PaddingValues(horizontal = 6.dp)) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) { Icon(icon, null, Modifier.size(20.dp)); Text(label, fontSize = 12.sp) }
                    }
                act(Icons.Filled.Delete, "Delete", BulkKind.DELETE)
                act(Icons.Filled.Output, "Move out", BulkKind.MOVE_OUT)
                act(Icons.Filled.DriveFileMove, "To folder", BulkKind.FOLDER)
                act(Icons.Filled.Share, "Share", BulkKind.SHARE)
            }
        }
    }
    job?.let { j -> RunVaultJob(j) { job = null; reload++ } }
    bulk?.let { b -> RunBulkJob(b, folders, { bulk = null }) { bulk = null; stopSelecting(); reload++ } }
}

/**
 * 1.6: shown once, the first time a download is sealed into the vault (by hand or by itself), so it's clear where it
 * went and how to get it out again.
 */
@Composable
fun SealNoticeHost() {
    val show by Ui.sealNotice.collectAsState()
    if (!show || !Keyring.unlocked) return
    fun seen() { Prefs.setB("sealNoticeSeen", true); Ui.sealNotice.value = false }
    AlertDialog(onDismissRequest = { seen() }, icon = { Icon(Icons.Filled.EnhancedEncryption, null) }, title = { Text("Your download is in the vault") }, text = {
        Text("Your download is encrypted in Swarm Pro's vault and protected by your app lock. " +
            "It stays out of your gallery unless you export it.\n\n" +
            "Find it in the menu under Vault. Play it there, or use Move out to put it in your gallery. Press and hold a file in the vault to pick several at once.",
            fontSize = 14.sp)
    }, confirmButton = { TextButton(onClick = { seen(); Ui.go.value = "vault" }) { Text("Open the vault") } }, dismissButton = { TextButton(onClick = { seen() }) { Text("OK") } })
}

/** 1.6: the vault's type filter. */
object VaultFilter {
    private val ORDER = listOf("Video", "Music", "Pictures", "Other")
    fun typeOf(name: String) = when { Kind.isVideo(name) -> "Video"; Kind.isAudio(name) -> "Music"; Kind.ext(name) in Kind.IMAGE -> "Pictures"; else -> "Other" }
    fun types(items: List<Vault.Item>): List<String> { val have = items.map { typeOf(it.name) }.toSet(); return ORDER.filter { it in have } }
}

enum class BulkKind { DELETE, MOVE_OUT, FOLDER, SHARE }
data class BulkJob(val kind: BulkKind, val items: List<Vault.Item>)

private fun files(n: Int) = if (n == 1) "1 file" else "$n files"

/**
 * 1.6: deletes, moves out, sorts or shares several sealed files. Each asks once first, with how many and how big;
 * then a progress box shows while it works, and a message says what happened.
 */
@Composable
private fun RunBulkJob(b: BulkJob, folders: List<String>, onCancel: () -> Unit, onFinished: () -> Unit) {
    val ctx = LocalContext.current
    var go by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf("") }
    var done by remember { mutableLongStateOf(0L) }
    val total = b.items.sumOf { it.size }
    val n = b.items.size
    if (!go) {
        when (b.kind) {
            BulkKind.DELETE -> {
                val withTorrent = remember(b) { b.items.count { VaultActions.torrentOf(it) != null } }
                ChoiceDialog("Delete ${files(n)}?", "Cancel", "Delete", onCancel, { go = true }) {
                    Text(Fmt.size(total), fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
                    Text("The selected vault files will be removed and active shares revoked. Any copies already exported or saved by another app remain." +
                        (if (withTorrent > 0) " Completed source torrents are removed from your list. Other downloads can continue." else ""),
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                }
            }
            BulkKind.MOVE_OUT -> ChoiceDialog("Move ${files(n)} out of the vault?", "Cancel", "Move out", onCancel, { go = true }) {
                Text(Fmt.size(total), fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
                Text("They go into your gallery (Movies, Music, Pictures or Download) as normal files that other apps can see, and leave the vault.",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            }
            BulkKind.SHARE -> ChoiceDialog("Share ${files(n)}?", "Cancel", "Share", onCancel, { go = true }) {
                Text(Fmt.size(total), fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
                Text("The app you pick can read these files until Swarm Pro locks or closes, for up to 30 minutes. It may save its own copies. Stay in Swarm Pro until the transfer starts.",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            }
            BulkKind.FOLDER -> FolderPicker(n, folders, b.items.map { it.folder }.distinct().singleOrNull() ?: "", onCancel) { target = it; go = true }
        }
        return
    }
    var verified by remember(b) { mutableStateOf(false) }
    if (!verified && (b.kind == BulkKind.MOVE_OUT || b.kind == BulkKind.SHARE)) {
        ConfirmItsYou({ verified = true }, onCancel)
        return
    }
    LaunchedEffect(Unit) { VaultJobs.during {
        if (!Keyring.unlocked || uk.jj.swarm.AppLock.locked.value) { onCancel(); return@LaunchedEffect }
        val msg = withContext(Dispatchers.IO) {
            when (b.kind) {
                BulkKind.DELETE -> VaultActions.deleteMany(ctx, b.items) { done = it }.let { r ->
                    buildString {
                        append(if (r.failed == 0) "Deleted ${files(r.ok)} from the vault" else "Deleted ${files(r.ok)}. Cleanup could not be verified for ${files(r.failed)}. Check the vault.")
                        if (r.torrentsRemoved > 0) append(if (r.torrentsRemoved == 1) ". 1 torrent came off your list" else ". ${r.torrentsRemoved} torrents came off your list")
                        if (r.torrentsKept > 0) append(if (r.torrentsKept == 1) ". 1 torrent is still downloading other files, so it stays" else ". ${r.torrentsKept} torrents are still downloading other files, so they stay")
                    }
                }
                BulkKind.MOVE_OUT -> VaultActions.moveOutMany(ctx, b.items) { done = it }.let { (r, last) ->
                    when {
                        r.copiedOnly > 0 -> "Moved ${files(r.ok)}. ${files(r.copiedOnly)} copied to Gallery without verified vault cleanup. Check both locations."
                        r.ok == 0 -> VaultActions.outFailed()
                        r.failed > 0 -> "Moved ${files(r.ok)} out. ${files(r.failed)} couldn't be moved: ${VaultActions.outFailed()}"
                        else -> "Moved ${files(r.ok)} out of the vault" + (last?.let { " into ${VaultActions.where(it)}" + if (n > 1) " and the other gallery folders" else "" } ?: "") }
                }
                BulkKind.FOLDER -> VaultActions.toFolder(ctx, b.items, target).let { r ->
                    if (r.failed > 0) "Moved ${files(r.ok)}. ${files(r.failed)} couldn't be moved. Try again."
                    else if (target.isBlank()) "Took ${files(r.ok)} out of their folder" else "Moved ${files(r.ok)} to $target"
                }
                BulkKind.SHARE -> VaultActions.shareMany(ctx, b.items) { done = it }
            }
        }
        msg?.let { Ui.say(it) }
        onFinished()
    } }
    if (b.kind != BulkKind.FOLDER) Working(when (b.kind) { BulkKind.DELETE -> "Deleting…"; BulkKind.MOVE_OUT -> "Moving out…"; else -> "Getting them ready…" }, done, total)
}

/** 1.6: pick a vault folder, make a new one, or take files out of their folder. */
@Composable
private fun FolderPicker(n: Int, folders: List<String>, current: String, onCancel: () -> Unit, onPick: (String) -> Unit) {
    var choice by remember { mutableStateOf(current) }
    var fresh by remember { mutableStateOf("") }
    var naming by remember { mutableStateOf(false) }
    val name = fresh.trim().ifEmpty { choice }
    val bad = fresh.isNotBlank() && (fresh.trim().length > 40 || fresh.any { it == '/' || it == '\\' || it.isISOControl() })
    AlertDialog(onDismissRequest = onCancel, title = { Text("Move ${files(n)} to a folder") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Folders only sort the vault: files stay sealed wherever they are.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 6.dp))
            @Composable fun opt(label: String, value: String, icon: androidx.compose.ui.graphics.vector.ImageVector) =
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { choice = value; fresh = "" }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(fresh.isBlank() && choice == value, { choice = value; fresh = "" })
                    Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(label, fontSize = 15.sp, modifier = Modifier.padding(start = 10.dp))
                }
            opt("No folder", "", Icons.Filled.FolderOff)
            for (f in folders) opt(f, f, Icons.Filled.Folder)
            // The name box only shows once asked for, so the keyboard doesn't cover the list when the box opens.
            if (!naming) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { naming = true }.padding(vertical = 10.dp, horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CreateNewFolder, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Text("New folder…", fontSize = 15.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 10.dp))
            } else {
                val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                OutlinedTextField(fresh, { fresh = it.take(41) }, label = { Text("New folder name") }, singleLine = true, isError = bad,
                    supportingText = { if (bad) Text("Up to 40 letters, with no / or \\") }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).focusRequester(focus))
                LaunchedEffect(Unit) { focus.requestFocus() }
            }
        }
    }, confirmButton = { TextButton(onClick = { onPick(name) }, enabled = !bad) { Text("Move") } }, dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } })
}

private fun playable(name: String) = Kind.isVideo(name) || Kind.isAudio(name) || Kind.ext(name) in Kind.IMAGE

private fun openSealed(ctx: android.content.Context, v: Vault.Item, all: List<Vault.Item>) = when {
    Kind.isVideo(v.name) || Kind.isAudio(v.name) -> PlayerActivity.startVault(ctx, v)
    // 1.5: opens the viewer on every sealed picture, so you can swipe between them
    Kind.ext(v.name) in Kind.IMAGE -> { val pics = all.filter { Kind.ext(it.name) in Kind.IMAGE }; Ui.viewImage.value = ImageToView(pics.map { uk.jj.swarm.Pic(null, it) }, pics.indexOf(v).coerceAtLeast(0)) }
    else -> Ui.say("Swarm Pro can't show this kind of file. Use Copy out to open it in another app.")
}

enum class OutKind { COPY, MOVE, SEAL, DELETE }
data class VaultJob(val kind: OutKind, val item: Vault.Item)
/** A private file to copy out, move out or seal. [hash] and [index] are set when it belongs to a torrent. */
data class FileJob(val kind: OutKind, val file: File, val hash: String?, val index: Int)

@Composable
private fun Working(title: String, done: Long, total: Long) {
    AlertDialog(onDismissRequest = {}, title = { Text(title) }, text = {
        Column {
            LinearProgressIndicator(progress = { if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            Text("${Fmt.size(done)} of ${Fmt.size(total)}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        }
    }, confirmButton = {})
}

/** Copy out, move out or delete a sealed file, confirming it's you first for the first two. */
@Composable
fun RunVaultJob(j: VaultJob, onFinished: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirmed by remember { mutableStateOf(false) }
    var done by remember { mutableLongStateOf(0L) }
    if (j.kind == OutKind.DELETE) {
        ChoiceDialog("Delete this sealed file?", "Cancel", "Delete", onFinished, {
            scope.launch { VaultJobs.during {
                val result = withContext(Dispatchers.IO) { VaultActions.deleteMany(ctx, listOf(j.item)) }
                Ui.say(if (result.failed == 0) "Deleted from the vault" else "Cleanup could not be verified. Check the vault.")
                onFinished()
            } }
        }) { Text(j.item.name + "\n\nRemove this vault item and revoke active shares. Exported copies remain. Its completed source torrent may be removed from your list.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp)) }
        return
    }
    if (!confirmed) { ConfirmItsYou({ confirmed = true }, onFinished); return }
    LaunchedEffect(Unit) {
        VaultJobs.during {
            val result = withContext(Dispatchers.IO) {
                if (j.kind == OutKind.MOVE) VaultActions.moveVerified(ctx, j.item) { done = it }
                else VaultActions.Move(VaultActions.vaultCopyOut(ctx, j.item) { done = it }, false)
            }
            val f = result.exported
            Ui.say(when {
                f == null -> VaultActions.outFailed()
                j.kind == OutKind.MOVE && !result.removed -> "Copied to ${VaultActions.where(f)}. Vault cleanup could not be verified. Check both locations."
                j.kind == OutKind.MOVE -> "Moved out of the vault into ${VaultActions.where(f)}"
                else -> "Copied to ${VaultActions.where(f)}. The sealed copy stays in the vault."
            })
            onFinished()
        }
    }
    Working(if (j.kind == OutKind.MOVE) "Moving out…" else "Copying out…", done, j.item.size)
}

/** Copy out, move out or seal a private download. */
@Composable
fun RunFileJob(j: FileJob, onFinished: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirmed by remember { mutableStateOf(false) }
    var done by remember { mutableLongStateOf(0L) }
    val size = remember { j.file.length() }
    if (j.kind == OutKind.SEAL) {
        if (!VaultActions.canSeal()) {
            ChoiceDialog("Turn on App lock first?", "Not now", "Open Settings", onFinished, { onFinished(); Ui.go.value = "settings" }) {
                Text("Turn on App lock to protect the vault with your PIN or password.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
            return
        }
        if (!confirmed) {
            ChoiceDialog("Seal into the vault?", "Cancel", "Seal", onFinished, { confirmed = true }) {
                Text(j.file.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
                Text("Swarm Pro encrypts a vault copy, checks it and attempts to remove the original." +
                    (if (j.hash != null) " The torrent stops sharing this file, because it can't seed from the vault." else "") +
                    " You can play it in Swarm Pro, or Copy out or Move out later.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            }
            return
        }
    } else if (!confirmed) { ConfirmItsYou({ confirmed = true }, onFinished); return }
    LaunchedEffect(Unit) {
        VaultJobs.during {
            val msg = withContext(Dispatchers.IO) {
                when (j.kind) {
                    OutKind.SEAL -> VaultActions.seal(ctx, j.file, j.hash, j.index) { done = it } ?: "Sealed into the vault"
                    OutKind.COPY -> VaultActions.copyOut(ctx, j.file)?.let { "Copied to ${VaultActions.where(it)}. Swarm Pro keeps its private copy." } ?: VaultActions.outFailed()
                    else -> VaultActions.moveOut(ctx, j.file, j.hash, j.index)?.let { "Moved out to ${VaultActions.where(it)}. Other apps can access the exported file." } ?: VaultActions.outFailed()
                }
            }
            Ui.say(msg); onFinished()
        }
    }
    Working(when (j.kind) { OutKind.SEAL -> "Sealing…"; OutKind.MOVE -> "Moving out…"; else -> "Copying out…" }, done, size)
}
