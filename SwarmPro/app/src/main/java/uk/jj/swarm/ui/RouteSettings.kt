// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import uk.jj.swarm.*
import uk.jj.swarm.engine.Net
import uk.jj.swarm.engine.ProxySettings
import uk.jj.swarm.engine.VpnGuard
import uk.jj.swarm.engine.WebGate

@Composable
internal fun RouteSettings() {
    val tick by Prefs.tick.collectAsState()
    val epoch by WebGate.changes.collectAsState()
    val held by VpnGuard.holding.collectAsState()
    val strict = remember(tick) { Prefs.vpnMode == 2 || Prefs.vpnBind }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    pending?.let { act -> ConfirmItsYou({ pending = null; act() }, { pending = null }) }
    var confirmStrict by remember { mutableStateOf(false) }
    var forget by remember { mutableStateOf(false) }
    var trust by remember { mutableStateOf(false) }
    fun setStrict(enabled: Boolean) {
        if (uk.jj.swarm.secure.SecurePrefs.persist { putInt("vpnMode", if (enabled) 2 else 1); remove("vpnBind") }) {
            Net.refresh()
            Prefs.tick.value++
        } else uk.jj.swarm.secure.SecurePrefs.requireRecovery()
    }
    ValueRow("VPN guard", if (strict) "Strict" else "Automatic",
        "Automatic warns if you don’t use a VPN. Once Android detects a VPN, supported connections use it and pause if it drops. Strict requires a VPN from the start. Android cannot verify that your provider hides your IP or tunnels every destination.") {
        if (strict) confirmStrict = true else setStrict(true)
    }
    if (confirmStrict) ChoiceDialog("Switch to automatic?", "Cancel", "Switch", { confirmStrict = false }, {
        confirmStrict = false
        pending = { setStrict(false) }
    }) { Text("People who have never used a VPN can connect directly, exposing their IP address. Swarm Pro will still wait for a VPN it remembers.") }
    if (held && !strict) ValueRow("I no longer use a VPN", "", "Review the risks before allowing ordinary internet access.") { forget = true }
    if (forget) ConfirmDirect(true) { forget = false }
    val enabled = remember(tick, epoch) { Prefs.portBoost && Net.wifiTrusted }
    ValueRow("Local discovery and port mapping", if (enabled) "On" else "Off",
        "Only available on approved unmetered Wi-Fi without a VPN or proxy. Approval expires when the network changes or Swarm Pro restarts.") {
        if (Prefs.portBoost && Net.wifiTrusted) { Prefs.setB("portBoost", false); Net.refresh() }
        else trust = true
    }
    if (trust) {
        val target = remember { Net.selected }
        ChoiceDialog("Trust this Wi-Fi connection?", "Cancel", "Allow", { trust = false }, {
            trust = false
            pending = {
                Net.refresh()
                if (target != null && target == Net.selected && Net.trustCurrentWifi() && target == Net.selected) {
                    Prefs.setB("portBoost", true)
                    Net.refresh()
                } else Ui.say("Connect to trusted unmetered Wi-Fi without a VPN, proxy or network hold.")
            }
        }) { Text("Local peers may see which torrents you use. UPnP and NAT-PMP may open a port on your router. Only approve your own private Wi-Fi.") }
    }
}

@Composable
internal fun ProxyEditor(close: () -> Unit) {
    var enabled by remember { mutableStateOf(Prefs.proxyOn) }
    var host by remember { mutableStateOf(Prefs.proxyHost) }
    var port by remember { mutableStateOf(Prefs.getS("proxyPort", "1080")) }
    var user by remember { mutableStateOf(Prefs.proxyUser) }
    var pass by remember { mutableStateOf(Prefs.proxyPass) }
    var invalid by remember { mutableStateOf(false) }
    val request = ProxySettings(host.trim().removeSurrounding("[", "]"), port.trim().toIntOrNull() ?: 0, user.trim(), pass)
    AlertDialog(onDismissRequest = close, title = { Text("SOCKS5 proxy") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(enabled, { enabled = it })
                Text("Use proxy", modifier = Modifier.padding(start = 8.dp))
            }
            if (Prefs.proxyOn && !enabled) Text("Saving will allow connections without the proxy.", color = MaterialTheme.colorScheme.error)
            OutlinedTextField(host, { if (host != it) pass = ""; host = it }, label = { Text("Address") }, singleLine = true)
            OutlinedTextField(port, { if (port != it) pass = ""; port = it }, label = { Text("Port") }, singleLine = true)
            OutlinedTextField(user, { if (user != it) pass = ""; user = it }, label = { Text("Username") }, singleLine = true)
            OutlinedTextField(pass, { pass = it }, label = { Text("Password") }, singleLine = true)
            if (invalid) Text("Enter a host, a port from 1 to 65535 and either both credentials or neither.", color = MaterialTheme.colorScheme.error)
        } },
        confirmButton = { TextButton(onClick = {
            if (enabled && !request.valid) invalid = true
            else if (!AppLock.locked.value && !Prefs.recoveryRequired) {
                if (Prefs.saveProxy(enabled, request.host, port, user, pass)) {
                    Net.refresh()
                    close()
                } else uk.jj.swarm.secure.SecurePrefs.requireRecovery()
            }
        }) { Text("Save") } }, dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
