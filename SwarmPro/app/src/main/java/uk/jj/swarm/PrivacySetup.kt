// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.ui.ValueRow

/** Cancelling the dialog returns to the setup screen. Consent and networking come later. */
@Composable
internal fun MainActivity.FirstLockSetup() {
    var choose by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    BackHandler(enabled = saving) {}
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState())
            .padding(28.dp), verticalArrangement = Arrangement.Center) {
            Icon(Icons.Filled.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(44.dp))
            Spacer(Modifier.height(20.dp))
            Text("Protect Swarm Pro", style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(12.dp))
            Text("Set up App lock before you continue. Your PIN or password opens Swarm Pro and unlocks the vault. Keep it somewhere safe. There is no recovery code.")
            Spacer(Modifier.height(12.dp))
            Text("Swarm Pro encrypts new private downloads as they arrive. BitTorrent can still send pieces to peers while the app is locked. By default, Swarm Pro tries to seal finished private files in the vault. Sealing needs extra space.",
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(24.dp))
            if (saving) {
                Text("Setting up App lock…")
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
            } else {
                if (failed) Text("App lock could not be saved. Check your available storage, unlock the phone and try again.",
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(bottom = 12.dp))
                Button(onClick = { choose = true }, modifier = Modifier.fillMaxWidth()) { Text("Set a PIN or password") }
            }
        }
    }
    if (choose) SetPinDialog({ secret, password ->
        if (!saving) {
            choose = false
            saving = true
            lifecycleScope.launch {
                failed = withContext(Dispatchers.Default) {
                    runCatching { AppLock.turnOn(secret, password) }.isFailure
                }
                saving = false
            }
        }
    }, { choose = false })
}

private enum class EraseStep { REVIEW, TYPE, AUTHENTICATE }

internal fun validEraseText(text: String) = text == "ERASE"

/** Review, a deliberate typed confirmation and then fresh authentication if configured.
 * No step is restored by activity recreation or a new unlock session. */
@Composable
internal fun ManualEraseRow() {
    var step by remember { mutableStateOf<EraseStep?>(null) }
    var session by remember { mutableLongStateOf(-1L) }
    var hadLock by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    fun cancel() { step = null; text = ""; session = -1L }
    fun finish() {
        if (!validEraseText(text) || !AppLock.eraseConfirmed(session, hadLock)) {
            Ui.say("Your session changed. Start the erase again.")
        }
        cancel()
    }
    ValueRow("Erase all private data", "", "Remove private downloads, vault files, history, credentials and the DHT index. Public files and exported copies remain.") {
        session = Keyring.epoch
        hadLock = Prefs.lockOn
        text = ""
        step = EraseStep.REVIEW
    }
    val properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    when (step) {
        EraseStep.REVIEW -> AlertDialog(
            properties = properties, onDismissRequest = { cancel() },
            title = { Text("Erase all private data?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("This stops transfers and removes your vault, private downloads, private torrent records, search and playback history, saved searches, sources, feeds, credentials, the DHT index and most settings. It resets App lock.")
                    Spacer(Modifier.height(12.dp))
                    Text("Network restrictions stay in place. Public files, public torrent records, exports, saved backups and copies held by other apps or peers can remain.")
                    Spacer(Modifier.height(12.dp))
                    Text("Follow any restart prompt and wait for the completion message. Swarm Pro cannot verify physical erasure of flash storage.")
                }
            },
            confirmButton = { TextButton(onClick = { step = EraseStep.TYPE }) { Text("Continue") } },
            dismissButton = { TextButton(onClick = { cancel() }) { Text("Cancel") } }
        )
        EraseStep.TYPE -> AlertDialog(
            properties = properties, onDismissRequest = { cancel() },
            title = { Text("Confirm private data erase") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("This cannot be undone. Type ERASE in capital letters to confirm." +
                        if (hadLock) " You’ll also need to confirm your identity." else "")
                    OutlinedTextField(text, { text = it }, label = { Text("Type ERASE") },
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters,
                            autoCorrectEnabled = false), singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                }
            },
            confirmButton = {
                TextButton(enabled = validEraseText(text), onClick = {
                    if (validEraseText(text)) {
                        if (hadLock) step = EraseStep.AUTHENTICATE else finish()
                    }
                }) { Text("Erase private data", color = if (validEraseText(text)) MaterialTheme.colorScheme.error else LocalContentColor.current) }
            },
            dismissButton = { TextButton(onClick = { cancel() }) { Text("Cancel") } }
        )
        EraseStep.AUTHENTICATE -> ConfirmItsYou({ finish() }, { cancel() })
        null -> Unit
    }
}
