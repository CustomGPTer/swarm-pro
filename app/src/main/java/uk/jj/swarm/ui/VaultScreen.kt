@file:OptIn(ExperimentalMaterial3Api::class)

package uk.jj.swarm.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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

/** Swarm Pro 1.2: the vault, a list of files sealed inside Swarm Pro. */
@Composable
fun VaultScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    var items by remember { mutableStateOf<List<Vault.Item>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var job by remember { mutableStateOf<VaultJob?>(null) }
    val ready = Prefs.lockOn && Keyring.unlocked
    LaunchedEffect(reload, ready) { items = if (ready) withContext(Dispatchers.IO) { try { Vault.list(ctx) } catch (e: Exception) { emptyList() } } else emptyList(); loaded = true }

    BackPage("Vault", { nav.popBackStack() }) {
        if (!Prefs.lockOn) {
            EmptyState("The vault needs the app lock.", "Its PIN is the vault's key. Turn on App lock in Settings, then seal files from the Video tab or a torrent's Files tab.", "Open Settings") { nav.navigate("settings") }
            return@BackPage
        }
        Text("Files here are encrypted with a key only your PIN or fingerprint opens, tied to this phone's security chip. They open only inside Swarm Pro, and don't seed. Use Copy out or Move out to put one in your gallery.",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp))
        if (loaded && items.isEmpty()) { EmptyState("Nothing sealed yet.", "Use ⋮ on a private video, or press and hold a file in a torrent's Files tab, then Seal into vault."); return@BackPage }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp)) {
            items(items, key = { it.id }) { v ->
                var menu by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().clickable { openSealed(ctx, v) }.padding(start = 22.dp, end = 6.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                        Icon(when { Kind.isVideo(v.name) -> Icons.Filled.Movie; Kind.isAudio(v.name) -> Icons.Filled.MusicNote; Kind.ext(v.name) in Kind.IMAGE -> Icons.Filled.Image; else -> Icons.Filled.Description }, null, tint = Color.White)
                    }
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Text(v.name, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp)
                        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.EnhancedEncryption, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("  " + Fmt.size(v.size) + " · Sealed", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Box {
                        IconButton(onClick = { menu = true }, enabled = job == null) { Icon(Icons.Filled.MoreVert, "Options for this file") }
                        DropdownMenu(menu, { menu = false }) {
                            if (playable(v.name)) DropdownMenuItem({ Text("Open") }, { menu = false; openSealed(ctx, v) }, leadingIcon = { Icon(Icons.Filled.PlayArrow, null) })
                            DropdownMenuItem({ Text("Copy out to Gallery") }, { menu = false; job = VaultJob(OutKind.COPY, v) }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) })
                            DropdownMenuItem({ Text("Move out to Gallery") }, { menu = false; job = VaultJob(OutKind.MOVE, v) }, leadingIcon = { Icon(Icons.Filled.Output, null) })
                            DropdownMenuItem({ Text("Delete") }, { menu = false; job = VaultJob(OutKind.DELETE, v) }, leadingIcon = { Icon(Icons.Filled.Delete, null) })
                        }
                    }
                }
            }
        }
    }
    job?.let { j -> RunVaultJob(j) { job = null; reload++ } }
}

private fun playable(name: String) = Kind.isVideo(name) || Kind.isAudio(name) || Kind.ext(name) in Kind.IMAGE

private fun openSealed(ctx: android.content.Context, v: Vault.Item) = when {
    Kind.isVideo(v.name) || Kind.isAudio(v.name) -> PlayerActivity.startVault(ctx, v)
    Kind.ext(v.name) in Kind.IMAGE -> Ui.viewImage.value = ImageToView(null, v)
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
            scope.launch { val ok = withContext(Dispatchers.IO) { Vault.remove(ctx, j.item) }; Ui.say(if (ok) "Deleted from the vault" else "Couldn't delete it. Try again."); onFinished() }
        }) { Text(j.item.name + "\n\nIt is deleted from this phone. There's no copy anywhere else.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp)) }
        return
    }
    if (!confirmed) { ConfirmItsYou({ confirmed = true }, onFinished); return }
    LaunchedEffect(Unit) {
        run {
            val f = withContext(Dispatchers.IO) {
                if (j.kind == OutKind.MOVE) VaultActions.vaultMoveOut(ctx, j.item) { done = it } else VaultActions.vaultCopyOut(ctx, j.item) { done = it }
            }
            Ui.say(when {
                f == null -> "That didn't work. Check there's enough free space and try again."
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
                Text("The vault uses your app lock PIN as its key, so it needs App lock on.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
            return
        }
        if (!confirmed) {
            ChoiceDialog("Seal into the vault?", "Cancel", "Seal", onFinished, { confirmed = true }) {
                Text(j.file.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 8.dp))
                Text("It's encrypted into the vault, checked, and then the plain copy is deleted." +
                    (if (j.hash != null) " The torrent stops sharing this file, because it can't seed from the vault." else "") +
                    " You can play it in Swarm Pro, or Copy out or Move out later.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            }
            return
        }
    } else if (!confirmed) { ConfirmItsYou({ confirmed = true }, onFinished); return }
    LaunchedEffect(Unit) {
        run {
            val msg = withContext(Dispatchers.IO) {
                when (j.kind) {
                    OutKind.SEAL -> VaultActions.seal(ctx, j.file, j.hash, j.index) { done = it } ?: "Sealed into the vault"
                    OutKind.COPY -> VaultActions.copyOut(ctx, j.file)?.let { "Copied to ${VaultActions.where(it)}. Swarm Pro keeps its private copy." } ?: "That didn't work. Check there's enough free space and try again."
                    else -> VaultActions.moveOut(ctx, j.file, j.hash, j.index)?.let { "Moved out to ${VaultActions.where(it)}" + if (j.hash != null) ". It carries on seeding from there." else "" } ?: "That didn't work. Try again once it has finished downloading."
                }
            }
            Ui.say(msg); onFinished()
        }
    }
    Working(when (j.kind) { OutKind.SEAL -> "Sealing…"; OutKind.MOVE -> "Moving out…"; else -> "Copying out…" }, done, size)
}

/** A picture shown inside Swarm Pro: a private download, or one sealed in the vault (decrypted in memory only). */
@Composable
fun ImageViewerHost() {
    val ctx = LocalContext.current
    val v by Ui.viewImage.collectAsState()
    val target = v ?: return
    var bmp by remember(target) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var failed by remember(target) { mutableStateOf(false) }
    val locked by uk.jj.swarm.AppLock.locked.collectAsState()
    LaunchedEffect(locked) { if (locked) Ui.viewImage.value = null }
    LaunchedEffect(target) {
        bmp = withContext(Dispatchers.IO) {
            try {
                val bytes = target.file?.readBytes() ?: target.item?.let { item ->
                    require(item.size < 200L * 1024 * 1024)
                    Vault.reader(ctx, item).use { r -> val out = ByteArray(item.size.toInt()); var p = 0; while (p < out.size) { val n = r.read(p.toLong(), out, p, out.size - p); if (n <= 0) break; p += n }; out }
                } ?: return@withContext null
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                var s = 1; while (o.outWidth / s > 2400 || o.outHeight / s > 2400) s *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s }).also { bytes.fill(0) }
            } catch (e: Throwable) { null }
        }
        failed = bmp == null
    }
    Dialog(onDismissRequest = { Ui.viewImage.value = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black).clickable { Ui.viewImage.value = null }, contentAlignment = Alignment.Center) {
            val b = bmp
            when {
                b != null -> Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                failed -> Text("Swarm Pro can't show this picture. Use Copy out to open it in another app.", color = Color.White, modifier = Modifier.padding(32.dp))
                else -> CircularProgressIndicator()
            }
        }
    }
}
