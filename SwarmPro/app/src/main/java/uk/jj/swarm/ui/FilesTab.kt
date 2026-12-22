// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package uk.jj.swarm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import uk.jj.swarm.Actions
import uk.jj.swarm.Fmt
import uk.jj.swarm.Kind
import uk.jj.swarm.Pic
import uk.jj.swarm.Store
import uk.jj.swarm.Ui
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.TFile
import uk.jj.swarm.search.Safety
import java.io.File

/**
 * A torrent's Files tab. Swarm Pro 1.5: filter by status and type, search by name, sort, Download all and Skip all for
 * the files showing, and a Select mode to pick files by hand. Pictures show a preview and open in Swarm Pro's viewer.
 */
@Composable
fun ColumnScope.FilesTab(hash: String, files: List<TFile>, q: FileList.Query, onQuery: (FileList.Query) -> Unit, nav: NavHostController, refresh: () -> Unit) {
    val ctx = LocalContext.current
    var fileJob by remember { mutableStateOf<FileJob?>(null) }
    var pick by remember { mutableStateOf<Pair<File, Int>?>(null) }   // a private file's options
    var selecting by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf(setOf<Int>()) }
    var sortMenu by remember { mutableStateOf(false) }
    var again by remember { mutableStateOf<List<TFile>>(emptyList()) }   // sealed or deleted files about to be downloaded again
    if (files.isEmpty()) { EmptyState("The file list appears once the torrent's", "details have been found."); return }
    val shown = remember(files, q) { FileList.apply(files, q) }
    val byIndex = remember(files) { files.associateBy { it.index } }

    fun download(list: List<TFile>, what: String) {
        val n = Engine.setFilePriorities(hash, list.map { it.index }, true)
        refresh(); Ui.say(if (n == 1) "Downloading 1 file$what" else "Downloading $n files$what")
    }
    fun skip(list: List<TFile>) {
        val n = Engine.setFilePriorities(hash, list.map { it.index }, false)
        val had = list.count { it.done >= it.size && it.size > 0 }
        refresh()
        Ui.say((if (n == 1) "Skipped 1 file" else "Skipped $n files") +
            if (had > 0) ". ${if (had == 1) "One had" else "$had had"} already finished and stay${if (had == 1) "s" else ""} on your phone until you delete ${if (had == 1) "it" else "them"}." else "")
    }
    fun openFile(f: TFile) {
        if (f.gone != null) { Ui.say(if (f.gone == "sealed") "This file was sealed into the vault. Open it from the vault in the menu." else "This file was deleted. Tick it to download it again."); return }
        if (FileList.isPicture(f.path)) {
            val pics = shown.filter { FileList.isPicture(it.path) }
            val cells = pics.mapNotNull { p -> Engine.filePath(hash, p.index)?.let { Pictures.Cell(Pic(it, null, hash, p.index), p, true) } }
            Pictures.open(cells, cells.indexOfFirst { it.pic.index == f.index }.coerceAtLeast(0))
            return
        }
        Engine.filePath(hash, f.index)?.let { Actions.open(ctx, it, hash, f.index) }
    }

    if (files.any { Safety.refuseOpen(it.path) }) Banner("This torrent contains program files. Swarm Pro will not open them.", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)

    // Search, pictures grid, sort and select
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 2.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        FileSearch(q.text, { onQuery(q.copy(text = it)) }, Modifier.weight(1f))
        if (files.any { FileList.isPicture(it.path) }) IconButton(onClick = { nav.navigate("pictures/$hash") }) { Icon(Icons.Filled.GridView, "Pictures in this torrent") }
        Box {
            IconButton(onClick = { sortMenu = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "Sort files") }
            DropdownMenu(sortMenu, { sortMenu = false }) {
                Text("Sort by", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                for (s in FileSort.entries) DropdownMenuItem({ Text(s.label, fontWeight = if (q.sort == s) FontWeight.SemiBold else FontWeight.Normal) }, {
                    sortMenu = false
                    onQuery(if (q.sort == s) q.copy(desc = !q.desc) else q.copy(sort = s, desc = FileList.startsDescending(s)))
                }, trailingIcon = { if (q.sort == s) Icon(if (q.desc) Icons.Filled.ArrowDownward else Icons.Filled.ArrowUpward, if (q.desc) "Descending" else "Ascending", Modifier.size(18.dp)) })
                Text("Tap the one in use again to reverse it.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            }
        }
        IconButton(onClick = { selecting = !selecting; chosen = emptySet() }) {
            Icon(if (selecting) Icons.Filled.Close else Icons.Filled.Checklist, if (selecting) "Stop selecting" else "Select files")
        }
    }

    // Status and type filters
    val sc = FileList.statusCounts(files, q)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (s in FileStatus.entries) FilterChip(q.status == s, { onQuery(q.copy(status = if (q.status == s) FileStatus.ALL else s)) }, { Text("${s.label} ${sc[s] ?: 0}") })
    }
    val tc = FileList.typeCounts(files, q)
    if (tc.size > 1) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(q.type == null, { onQuery(q.copy(type = null)) }, { Text("All types") })
        for ((t, n) in tc) FilterChip(q.type == t, { onQuery(q.copy(type = if (q.type == t) null else t)) }, { Text("$t $n") }, leadingIcon = { Icon(typeIcon(t), null, Modifier.size(16.dp)) })
    }

    // What's showing, and the one-tap actions for it
    val filtered = q.status != FileStatus.ALL || q.type != null || q.text.isNotBlank()
    Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(if (selecting) "${chosen.size} selected" else if (filtered) "${shown.size} of ${files.size} files · ${Fmt.size(shown.sumOf { it.size })}" else "${files.size} files · ${Fmt.size(files.sumOf { it.size })}",
                fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(FileList.describe(q.sort, q.desc), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (selecting) {
            val allChosen = shown.isNotEmpty() && shown.all { it.index in chosen }
            TextButton(onClick = { chosen = if (allChosen) chosen - shown.map { it.index }.toSet() else chosen + shown.map { it.index } }, enabled = shown.isNotEmpty()) {
                Text(if (allChosen) "Clear" else if (filtered) "Select all showing" else "Select all")
            }
        } else {
            val dl = FileList.toDownload(shown); val sk = FileList.toSkip(shown)
            TextButton(onClick = { download(dl, ""); }, enabled = dl.isNotEmpty(), contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Download all") }
            TextButton(onClick = { skip(sk) }, enabled = sk.isNotEmpty(), contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Skip all") }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

    LazyColumn(Modifier.weight(1f)) {
        if (shown.isEmpty()) item(key = "none") {
            Column(Modifier.fillMaxWidth().padding(top = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("No files match these filters.", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { onQuery(q.copy(status = FileStatus.ALL, type = null, text = "")) }) { Text("Clear filters") }
            }
        }
        items(shown, key = { it.index }) { f ->
            val name = FileList.name(f)
            val folder = FileList.folder(f)
            val wanted = f.priority != 0
            val isChosen = f.index in chosen
            Row(Modifier.fillMaxWidth().combinedClickable(
                onClick = { if (selecting) chosen = if (isChosen) chosen - f.index else chosen + f.index else openFile(f) },
                onLongClick = {
                    if (selecting) { chosen = if (isChosen) chosen - f.index else chosen + f.index; return@combinedClickable }
                    if (f.gone != null) { openFile(f); return@combinedClickable }
                    Engine.filePath(hash, f.index)?.let { file -> when {
                        !file.exists() -> Ui.say("This file has not downloaded yet")
                        Store.isPrivate(ctx, file) -> if (f.done < f.size) Ui.say("This file has not finished downloading") else pick = file to f.index
                        Safety.refuseOpen(file.name) && uk.jj.swarm.Prefs.safety -> Ui.say("Swarm Pro won't open program files")
                        else -> Actions.openExternal(ctx, file)
                    } }
                },
            ).padding(start = 8.dp, end = 14.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (selecting) Checkbox(isChosen, { chosen = if (it) chosen + f.index else chosen - f.index })
                else Checkbox(wanted, { want ->
                    if (want && f.gone != null) again = listOf(f)
                    else { Engine.setFilePriority(hash, f.index, want); refresh() }
                })
                Column(Modifier.weight(1f)) {
                    Text(name, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, color = if (Safety.refuseOpen(name)) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    if (folder.isNotBlank()) Text(folder, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${Fmt.size(f.size)}  ·  ${FileList.stateText(f)}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (wanted && FileList.status(f) == FileStatus.DOWNLOADING) LinearProgressIndicator(progress = { FileList.percent(f) / 100f },
                        modifier = Modifier.padding(top = 4.dp, end = 12.dp).fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)), gapSize = 0.dp, drawStopIndicator = {})
                }
                if (!selecting && wanted && f.done < f.size) IconButton(onClick = { Engine.setFilePriority(hash, f.index, true, f.priority != 7); refresh() }) {
                    Icon(Icons.Filled.PriorityHigh, "Download this file first", tint = if (f.priority == 7) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                }
                val file = if (FileList.isPicture(name) && FileList.complete(f)) Engine.filePath(hash, f.index) else null
                if (file != null) PicThumb(Pic(file, null, hash, f.index), Modifier.size(42.dp).clip(RoundedCornerShape(8.dp)), 20)
                else Icon(when {
                    f.gone == "sealed" -> Icons.Filled.EnhancedEncryption
                    f.gone != null -> Icons.Filled.DeleteOutline
                    Safety.refuseOpen(name) -> Icons.Filled.Warning
                    else -> typeIcon(FileList.typeOf(name))
                }, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    // Select mode: what to do with the files picked by hand. Docked to the bottom of the screen.
    if (selecting) {
        val picked = chosen.mapNotNull { byIndex[it] }
        Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 2.dp) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                @Composable fun act(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) =
                    TextButton(onClick = onClick, enabled = enabled) { Icon(icon, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(label) }
                act(Icons.Filled.Download, "Download", picked.isNotEmpty()) {
                    val gone = picked.filter { it.gone != null && it.priority == 0 }
                    if (gone.isNotEmpty()) again = picked.filter { it.priority == 0 }
                    else { download(picked.filter { it.priority == 0 }, ""); selecting = false; chosen = emptySet() }
                }
                act(Icons.Filled.Block, "Skip", picked.isNotEmpty()) { skip(picked.filter { it.priority != 0 }); selecting = false; chosen = emptySet() }
                act(Icons.Filled.PriorityHigh, "First", FileList.toFirst(picked).isNotEmpty()) {
                    val first = FileList.toFirst(picked)
                    val n = Engine.setFilePriorities(hash, first.map { it.index }, true, high = true)
                    refresh(); Ui.say(if (n == 1) "1 file will download first" else "$n files will download first"); selecting = false; chosen = emptySet()
                }
            }
        }
    }

    if (again.isNotEmpty()) {
        val sealedN = again.count { it.gone == "sealed" }; val deletedN = again.count { it.gone != null && it.gone != "sealed" }
        ChoiceDialog(if (again.size == 1) "Download this file again?" else "Download ${again.size} files again?", "Cancel", "Download", { again = emptyList() }, {
            download(again, ""); again = emptyList(); selecting = false; chosen = emptySet()
        }) {
            Text(buildString {
                if (sealedN > 0) append(if (sealedN == 1) "One of them is already sealed in your vault. " else "$sealedN are already sealed in your vault. ")
                if (deletedN > 0) append(if (deletedN == 1) "One was deleted. " else "$deletedN were deleted. ")
                append("Downloading again creates another copy in the current download folder.")
            }.let { if (again.size == 1) it.replace("One of them is", "It's").replace("One was", "It was") else it },
                fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        }
    }
    pick?.let { (file, idx) -> PrivateFileMenu(file, { k -> pick = null; fileJob = FileJob(k, file, hash, idx) }, { pick = null }) }
    fileJob?.let { j -> RunFileJob(j) { fileJob = null; refresh() } }
}

private fun typeIcon(t: String): ImageVector = when (t) {
    "Video" -> Icons.Filled.Movie; "Music" -> Icons.Filled.MusicNote; "Pictures" -> Icons.Filled.Image
    "Books" -> Icons.AutoMirrored.Filled.MenuBook; "Archives" -> Icons.Filled.FolderZip; else -> Icons.Filled.Description
}

/** A small search box for the file list. */
@Composable
private fun FileSearch(value: String, onValue: (String) -> Unit, modifier: Modifier) {
    Surface(modifier.height(42.dp), shape = RoundedCornerShape(21.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Search, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Box(Modifier.weight(1f).padding(start = 8.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text("Search files", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                BasicTextField(value, onValue, singleLine = true, textStyle = TextStyle(fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary), modifier = Modifier.fillMaxWidth())
            }
            if (value.isNotEmpty()) IconButton(onClick = { onValue("") }, Modifier.size(34.dp)) { Icon(Icons.Filled.Close, "Clear search", Modifier.size(18.dp)) }
        }
    }
}

@Composable
private fun PrivateFileMenu(file: File, onPick: (OutKind) -> Unit, onClose: () -> Unit) {
    AlertDialog(onDismissRequest = onClose, title = { Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 17.sp) }, text = {
        Column {
            Text("This file is private: it opens only inside Swarm Pro.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 8.dp))
            @Composable fun opt(icon: ImageVector, label: String, sub: String, k: OutKind) =
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onPick(k) }.padding(vertical = 10.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.padding(start = 14.dp)) { Text(label, fontSize = 15.sp); Text(sub, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            opt(Icons.Filled.ContentCopy, "Copy out to Gallery", "A normal copy in your gallery. Swarm Pro keeps its own.", OutKind.COPY)
            opt(Icons.Filled.PhotoLibrary, "Move out to Gallery", "Save a public copy and remove the private original. Protected downloads stop seeding.", OutKind.MOVE)
            opt(Icons.Filled.EnhancedEncryption, "Seal into vault", "Check the vault copy, then remove the original. Sealed files cannot seed.", OutKind.SEAL)
        }
    }, confirmButton = {}, dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } })
}
