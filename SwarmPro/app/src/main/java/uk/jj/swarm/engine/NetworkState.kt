// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import uk.jj.swarm.Prefs

/** No remote probes. Android's VPN transport describes the active network, not what a peer sees. */
object Net {
    @Volatile var connected = false
    @Volatile var metered = true
    @Volatile var vpn = false
    @Volatile var vpnRaw = false
    @Volatile var vpnIface: String? = null
    @Volatile internal var selected: Network? = null
        private set
    @Volatile internal var unavailable = true
        private set
    @Volatile private var trustedWifi: Network? = null
    @Volatile private var wifi = false
    @Volatile private var manager: ConnectivityManager? = null
    private var ctx: Context? = null
    private var watching = false
    private var registered = false
    private var boundByApp: Network? = null
    private var policy: Policy? = null
    @Volatile internal var interruptEngine: (() -> Unit)? = null
    private val monitor = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Session-only approval, revoked on a change of network or transport. */
    val wifiTrusted get() = !unavailable && connected && wifi && !metered && !vpnRaw && selected != null && trustedWifi == selected

    @Synchronized fun trustCurrentWifi(): Boolean {
        refresh()
        if (unavailable || !connected || !wifi || metered || vpnRaw || Prefs.proxyOn || VpnGuard.blocking()) return false
        trustedWifi = selected ?: return false
        Prefs.tick.value++
        return true
    }

    @Synchronized fun init(context: Context) {
        if (manager != null && registered) return
        ctx = context.applicationContext
        if (!watching) {
            watching = true
            monitor.launch { Prefs.tick.collect { refresh() } }
        }
        refresh()
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = lost(network)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = refresh()
    }

    private data class Policy(
        val active: Network?, val online: Boolean, val vpn: Boolean, val iface: String?,
        val metered: Boolean, val wifi: Boolean, val mode: Int, val requireVpn: Boolean,
        val proxy: ProxySettings?, val boost: Boolean, val recovery: Boolean, val wifiOnly: Boolean
    )

    private fun interrupt() {
        unavailable = true
        WebGate.invalidate()
        interruptEngine?.invoke()
    }

    @Synchronized private fun lost(network: Network) {
        if (selected == network) {
            interrupt()
            trustedWifi = null
            selected = null
            connected = false
            vpn = false
            vpnRaw = false
            vpnIface = null
            policy = null
            runCatching { ctx?.let { VpnGuard.update(it) } }
        }
        refresh()
    }

    /** Validate the current Android route before a connection and after each change. A failed
     * bind never switches the process back to ordinary internet access automatically. */
    @Synchronized fun refresh() {
        val context = ctx ?: return
        try {
            if (Prefs.recoveryRequired) {
                if (!unavailable || policy != null) interrupt()
                policy = null
                trustedWifi = null
                return
            }
            val cm = manager ?: (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).also { manager = it }
            if (!registered) {
                cm.registerDefaultNetworkCallback(callback)
                registered = true
            }
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            val hasVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            val name = if (hasVpn && active != null) cm.getLinkProperties(active)?.interfaceName?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,64}")) } else null
            val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val next = Policy(active, online, hasVpn, name, !online || cm.isActiveNetworkMetered,
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
                Prefs.vpnMode, Prefs.vpnBind, ProxySettings.read(), Prefs.portBoost, Prefs.recoveryRequired, Prefs.wifiOnly)
            val changed = next != policy
            if (changed) interrupt()
            if (active != selected || !next.wifi || next.metered || hasVpn || next.proxy != null) trustedWifi = null
            selected = active
            connected = online
            vpnRaw = hasVpn
            vpnIface = name
            vpn = hasVpn && online
            metered = next.metered
            wifi = next.wifi
            VpnGuard.update(context)
            // Keep the old, disconnected binding while paused. A protected process must
            // never fall back to a physical interface between losing one VPN and gaining another.
            if (hasVpn && active != null) {
                if (cm.boundNetworkForProcess != active) {
                    if (!changed) interrupt()
                    check(cm.bindProcessToNetwork(active) && cm.boundNetworkForProcess == active)
                }
                boundByApp = active
            } else if (online && !VpnGuard.blocking() && boundByApp != null) {
                check(cm.bindProcessToNetwork(null) && cm.boundNetworkForProcess == null)
                boundByApp = null
            }
            policy = next
            unavailable = !online || active == null || (hasVpn && name == null)
        } catch (_: Exception) {
            if (!unavailable || policy != null) interrupt()
            unavailable = true
            policy = null
            trustedWifi = null
            connected = false
            vpn = false
            vpnIface = null
        }
    }

    internal fun invalidate() {
        unavailable = true
        WebGate.invalidate()
        interruptEngine?.invoke()
    }
}

/** Remember VPN use before letting traffic start. A one-time choice lasts only in memory.
 * Old "disable pause" preferences no longer remove protection once a VPN has been seen. */
object VpnGuard {
    val holding = MutableStateFlow(false)
    @Volatile var waiting = false; private set
    private var last: Boolean? = null
    private var loaded = false
    @Volatile private var skip = false
    @Volatile private var storeFailed = false
    private const val ID = 7701

    @Synchronized fun update(ctx: Context) {
        if (!loaded) {
            holding.value = Prefs.getB("vpnHold", false)
            waiting = Prefs.getB("vpnHoldWait", false)
            loaded = true
        }
        val prev = last
        val v = Net.vpn
        last = v
        if (v) {
            skip = false
            if (!Prefs.vpnUser || storeFailed) {
                storeFailed = !Prefs.setBChecked("vpnUser", true)
                if (storeFailed) return
            }
            if (holding.value) {
                set(false, false)
                runCatching { Notify.alert(ctx, ID, "VPN connected", "Android reports an active VPN. Check that it protects Swarm Pro.", Notify.CH_VPN) }
            }
        } else if (!skip && !holding.value && (prev == true || Prefs.vpnUser)) {
            set(true, prev != true)
            runCatching {
                Notify.alert(ctx, ID, if (waiting) "Waiting for your VPN" else "VPN disconnected",
                    "Transfers and searches are paused until your VPN returns.", Notify.CH_VPN)
            }
        }
    }

    fun blocking(): Boolean = try {
        Prefs.recoveryRequired || storeFailed || (Prefs.vpnMode == 2 && !Net.vpn) ||
            (Prefs.vpnBind && (!Net.vpn || Net.vpnIface == null)) ||
            (Net.vpn && Net.vpnIface == null) || holding.value || (!Net.vpn && Prefs.vpnUser && !skip)
    } catch (_: Exception) { true }

    fun carryOn() = release(false)
    fun noVpnAnyMore() = release(true)
    private fun release(forget: Boolean) {
        synchronized(this) {
            if (Prefs.recoveryRequired || Prefs.vpnMode == 2 || Prefs.vpnBind || Net.vpn || Net.vpnRaw) return
            if (forget && !Prefs.setBChecked("vpnUser", false)) { storeFailed = true; return }
            skip = true
            last = false
            set(false, false)
        }
        Net.refresh()
    }

    @Synchronized internal fun restartForTest() {
        last = null; loaded = false; skip = false; storeFailed = false
        holding.value = false; waiting = false
    }

    private fun set(on: Boolean, wait: Boolean) {
        holding.value = on
        waiting = on && wait
        if (!Prefs.setBChecked("vpnHold", on)) { storeFailed = true; holding.value = true; return }
        Prefs.setBQuiet("vpnHoldWait", waiting)
    }
}
