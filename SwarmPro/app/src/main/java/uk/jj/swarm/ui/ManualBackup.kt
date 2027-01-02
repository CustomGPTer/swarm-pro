// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.*
import org.json.JSONObject
import uk.jj.swarm.Actions
import uk.jj.swarm.AppLock
import uk.jj.swarm.ConfirmItsYou
import uk.jj.swarm.Prefs
import uk.jj.swarm.Ui
import uk.jj.swarm.search.Http
import uk.jj.swarm.secure.BackupEnvelope
import uk.jj.swarm.secure.Keyring

private enum class Operation { SAVE, RESTORE, LEGACY }
private data class Selection(val op: Operation, val uri: Uri)
private var request by mutableStateOf<Operation?>(null)

@Composable
internal fun BackupRows() {
    ValueRow("Save encrypted backup", "", "Protects sources, API keys, torrent links, feeds, watchlist and selected settings with a separate password. Private torrents are saved without their trackers.") { request = Operation.SAVE }
    ValueRow("Restore encrypted backup", "", "Review the contents of a Swarm Pro backup before importing.") { request = Operation.RESTORE }
    ValueRow("Import older JSON", "", "Only for trusted, unencrypted backups from older versions. No downloads will be added.") { request = Operation.LEGACY }
}

/** 1.9.9: a backup has been chosen and its box is open, or about to be. */
internal var backupOpen = false
    private set

/** Keep the picker registrations across an app lock, without retaining authentication or passwords. */
@Composable
fun ManualBackupHost(enabled: Boolean) {
    var selected by remember { mutableStateOf<Selection?>(null) }
    SideEffect { backupOpen = selected != null || request != null }
    fun pick(op: Operation, uri: Uri?) {
        if (uri != null && uri.scheme == "content" && !Prefs.recoveryRequired) selected = Selection(op, uri)
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { pick(Operation.SAVE, it) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { pick(Operation.RESTORE, it) }
    val old = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { pick(Operation.LEGACY, it) }
    LaunchedEffect(request, enabled) {
        val op = request
        request = null
        if (Prefs.recoveryRequired) selected = null
        if (!enabled || op == null) return@LaunchedEffect
        try {
            when (op) {
                Operation.SAVE -> save.launch("swarm-pro.swpbackup")
                Operation.RESTORE -> open.launch(arrayOf("*/*"))
                Operation.LEGACY -> old.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
        } catch (_: Exception) { Ui.say("No document picker is available.") }
    }
    if (enabled && !Prefs.recoveryRequired) selected?.let { choice ->
        key(choice) { BackupDialog(choice) { selected = null } }
    }
}

@Composable
private fun BackupDialog(choice: Selection, close: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val session = remember { Keyring.epoch }
    val saving = choice.op == Operation.SAVE
    val legacy = choice.op == Operation.LEGACY
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var confirmed by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf("") }
    // This container belongs to this unlocked composition. Neither a password nor a
    // clear backup is ever stored in saved state, a file, a preference or the clipboard.
    val holder = remember { arrayOfNulls<ByteArray>(1) }
    DisposableEffect(Unit) { onDispose { holder[0]?.fill(0); holder[0] = null } }
    fun ensureSession() {
        check(!Prefs.recoveryRequired && !AppLock.locked.value && Keyring.epoch == session)
        check(!Prefs.lockOn || Keyring.unlocked)
    }
    if (!confirmed) {
        ConfirmItsYou({ confirmed = true }, close)
        return
    }
    fun runBackup() {
        if (busy) return
        val password = first.toCharArray()
        first = ""; second = ""; busy = true; error = ""
        scope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    ensureSession()
                    val resolver = ctx.contentResolver
                    if (saving) {
                        val clear = Actions.exportJson(ctx).toByteArray()
                        val encrypted = try { BackupEnvelope.seal(clear, password) } finally { clear.fill(0) }
                        ensureActive()
                        ensureSession()
                        checkNotNull(resolver.openOutputStream(choice.uri, "wt")).use { out ->
                            out.write(encrypted)
                            out.flush()
                        }
                        "Encrypted backup saved."
                    } else if (holder[0] != null) {
                        val text = checkNotNull(holder[0]).decodeToString(throwOnInvalidSequence = true)
                        ensureActive()
                        ensureSession()
                        Actions.importJson(ctx, text, legacy)
                    } else {
                        val data = checkNotNull(resolver.openInputStream(choice.uri)?.use {
                            Http.readUpTo(it, BackupEnvelope.LIMIT.toLong())
                        })
                        val clear = if (legacy) data else BackupEnvelope.open(data, password)
                        try {
                            val obj = JSONObject(clear.decodeToString(throwOnInvalidSequence = true))
                            require(obj.optString("app") in listOf("Swarm", "Swarm Pro"))
                            require(obj.optInt("version", 1) == if (legacy) 1 else 2)
                            fun count(name: String) = obj.optJSONArray(name)?.length() ?: 0
                            val summary = if (legacy) {
                                "${count("sources")} sources and ${count("watch")} saved searches. Imported sources start disabled. Feeds and torrent links are skipped."
                            } else {
                                "${count("torrents")} torrents, ${count("sources")} sources, ${count("feeds")} feeds and ${count("watch")} saved searches. Downloads and enabled services may connect using your current network policy."
                            }
                            ensureActive()
                            ensureSession()
                            withContext(Dispatchers.Main.immediate) {
                                ensureSession()
                                holder[0] = clear
                                preview = summary
                            }
                        } finally { if (holder[0] !== clear) clear.fill(0) }
                        null
                    }
                }
                if (outcome != null) { Ui.say(outcome); close() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                error = when {
                    saving -> "Could not save. Check storage, the selected location and the 16 MB backup limit."
                    legacy -> "Choose a valid older Swarm or Swarm Pro JSON backup under 16 MB."
                    else -> "Check the password and select an encrypted Swarm Pro backup under 16 MB."
                }
            } finally { password.fill(' '); busy = false }
        }
    }

    val ready = legacy || preview.isNotEmpty() || (first.length >= 12 && first.isNotBlank() && (!saving || first == second))
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (!busy) close() },
        title = { Text(when {
            saving -> "Save encrypted backup"
            preview.isNotEmpty() -> "Review backup"
            legacy -> "Import older JSON?"
            else -> "Open encrypted backup"
        }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    busy -> { Text("Working…"); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    preview.isNotEmpty() -> {
                        Text(preview)
                        Text("Selected settings will be applied. Your vault, app lock and network protections stay unchanged. Only restore a file you trust.")
                    }
                    legacy -> Text("Older JSON files can contain readable API keys and private links. Only choose a file you created. Review the contents before importing, then remove the old file from its storage location.")
                    else -> {
                        if (saving) Text("Use a unique password of 12 to 128 characters. You will need it on any phone you restore to. There is no password recovery. Files, the vault and proxy credentials are excluded.")
                        val keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
                        OutlinedTextField(first, { if (it.length <= 128) first = it }, singleLine = true,
                            label = { Text("Backup password") }, visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = keyboard, modifier = Modifier.fillMaxWidth())
                        if (saving) OutlinedTextField(second, { if (it.length <= 128) second = it }, singleLine = true,
                            label = { Text("Repeat password") }, visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = keyboard, isError = second.isNotEmpty() && second != first, modifier = Modifier.fillMaxWidth())
                    }
                }
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(enabled = !busy && ready, onClick = { runBackup() }) {
            Text(if (saving) "Encrypt and save" else if (preview.isNotEmpty()) "Import" else "Review")
        } },
        dismissButton = { if (!busy) TextButton(onClick = close) { Text("Cancel") } }
    )
}
