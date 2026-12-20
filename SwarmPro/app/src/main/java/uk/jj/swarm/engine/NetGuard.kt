// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import uk.jj.swarm.Prefs
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Swarm Pro 1.7: the web side of the VPN guard. Searching, saved searches, RSS feeds, the hidden page loader and the
 * built-in browser follow the same VPN rules as the torrent engine, and go through the SOCKS5 proxy when one is set.
 */
object WebGate {
    @Volatile private var app: Context? = null

    fun init(ctx: Context) {
        app = ctx.applicationContext
        try { Net.init(ctx.applicationContext) } catch (e: Throwable) { }
        // The SOCKS5 proxy's user name and password, given only to the proxy itself.
        try {
            java.net.Authenticator.setDefault(object : java.net.Authenticator() {
                override fun getPasswordAuthentication(): java.net.PasswordAuthentication? {
                    if (!Prefs.proxyOn || Prefs.proxyUser.isBlank()) return null
                    if (requestingProtocol?.startsWith("SOCKS", true) != true) return null
                    val host = requestingHost ?: requestingSite?.hostName
                    if (host != null && !host.equals(Prefs.proxyHost.trim(), true) && requestingSite?.hostAddress != Prefs.proxyHost.trim()) return null
                    return java.net.PasswordAuthentication(Prefs.proxyUser.trim(), Prefs.proxyPass.toCharArray())
                }
            })
        } catch (e: Throwable) { }
    }

    /** Thrown inside a web request that the VPN settings don't allow right now. */
    class Blocked(why: String) : IOException(why)

    /**
     * Why web requests can't go out right now, in plain words that follow "paused: " or "because", or null when they
     * can. The same rules as the torrent engine: Strict mode, Lock traffic to the VPN, a dropped VPN, or waiting for the
     * VPN you normally use.
     */
    fun reason(): String? = try {
        app?.let { VpnGuard.update(it) }
        when {
            Prefs.vpnMode == 2 && !Net.vpn -> "Strict mode is on and no VPN is connected"
            Prefs.vpnBind && Net.vpnIface == null -> "Lock traffic to the VPN is on and no VPN is connected"
            VpnCheck.holdingForCheck() -> "Swarm Pro is checking that your VPN hides your address"
            VpnGuard.holding.value && VpnCheck.leaky && Net.vpnRaw -> "your VPN app isn't hiding your IP address"
            VpnGuard.holding.value -> if (VpnGuard.waiting) "Swarm Pro is waiting for the VPN you normally use" else "your VPN disconnected"
            else -> null
        }
    } catch (e: Throwable) { null }

    /** "Searching is paused: …" and the like, for messages. */
    fun message(what: String): String? = reason()?.let { "$what paused: ${it.replaceFirstChar { c -> c.lowercase() }}. " + if (VpnCheck.checking) "Try again in a few seconds." else "Connect your VPN and try again." }

    /** True when the built-in browser and hidden page loader can't follow the proxy (a proxy with a password). */
    val webViewCantProxy: Boolean get() = Prefs.proxyOn && Prefs.proxyHost.isNotBlank() && Prefs.proxyUser.isNotBlank()

    private fun proxyOk() = Prefs.proxyOn && Prefs.proxyHost.isNotBlank() && Prefs.proxyPort in 1..65535

    /** Sends web requests through the SOCKS5 proxy when it is on. Host names are looked up by the proxy, not the phone. */
    val selector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> =
            if (proxyOk()) listOf(Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(Prefs.proxyHost.trim(), Prefs.proxyPort))) else listOf(Proxy.NO_PROXY)
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) { }
    }

    @Volatile private var lastProxy = ""
    /** For OkHttp: refuses a request the VPN settings don't allow, and drops pooled connections when the proxy changes. */
    fun interceptor(pool: () -> okhttp3.ConnectionPool) = okhttp3.Interceptor { chain ->
        reason()?.let { throw Blocked(it) }
        val sig = if (proxyOk()) "${Prefs.proxyHost}:${Prefs.proxyPort}:${Prefs.proxyUser}" else ""
        if (sig != lastProxy) { lastProxy = sig; try { pool().evictAll() } catch (e: Exception) { } }
        chain.proceed(chain.request())
    }
}

/**
 * Swarm Pro 1.7: points the built-in browser and the hidden page loader at the SOCKS5 proxy when one is set.
 * Android's browser engine can't give a proxy a user name and password, so with one of those set both stay off.
 */
object WebProxy {
    @Volatile private var applied: String? = null

    /** Applies the proxy setting and waits (up to 3 s) for it to take. Call off the main thread. */
    fun applyAndWait() {
        val want = if (Prefs.proxyOn && Prefs.proxyHost.isNotBlank() && Prefs.proxyPort in 1..65535 && Prefs.proxyUser.isBlank()) "socks5://${Prefs.proxyHost.trim()}:${Prefs.proxyPort}" else ""
        if (want == applied) return
        if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.PROXY_OVERRIDE)) { applied = want; return }
        val done = CountDownLatch(1)
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        main.post {
            try {
                val pc = androidx.webkit.ProxyController.getInstance()
                if (want.isEmpty()) pc.clearProxyOverride({ it.run() }, { done.countDown() })
                else pc.setProxyOverride(androidx.webkit.ProxyConfig.Builder().addProxyRule(want).build(), { it.run() }, { done.countDown() })
            } catch (e: Throwable) { done.countDown() }
        }
        done.await(3, TimeUnit.SECONDS)
        applied = want
    }

    /** True when the browser engine can follow the proxy setting (or no proxy is set). */
    fun usable(): Boolean = !Prefs.proxyOn || Prefs.proxyHost.isBlank() ||
        (Prefs.proxyUser.isBlank() && try { androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.PROXY_OVERRIDE) } catch (e: Throwable) { false })

    /** Why the browser can't be used right now, or null. */
    fun blockedReason(): String? = when {
        !usable() -> "The built-in browser can't use your SOCKS5 proxy (it needs a user name and password, or this phone's browser engine can't use a proxy), so it stays off while the proxy is on."
        else -> WebGate.message("The browser is")
    }
}

/**
 * Swarm Pro 1.7: spots a "VPN" that doesn't hide your IP address. Ad blockers, firewalls and traffic monitors use
 * Android's VPN slot too, but your traffic still leaves from your own address. Swarm Pro notes the internet provider
 * it sees without a VPN (one look-up at ipinfo.io when the network changes) and, when a VPN connects, looks once more
 * through the VPN. If the address or provider is the same, the VPN is treated as no VPN and a notice says why.
 */
object VpnCheck {
    /** 0 not checked yet, 1 hides your address, 2 doesn't hide it, 3 couldn't tell. */
    @Volatile var state = 0; internal set
    val leaky: Boolean get() = state == 2
    /** True once a VPN is known not to be a leaky one (or couldn't be checked), so it may be remembered as the one you use. */
    val trusted: Boolean get() = state == 1 || state == 3
    /** Shown as a notice on the Torrents tab while true. */
    val notice = MutableStateFlow(false)
    /** True while a VPN that just connected is being checked (a few seconds). */
    @Volatile var checking = false; internal set
    /**
     * 1.7.1: while a new VPN is being checked, nothing connects for anyone who relies on the VPN (Strict mode, Lock
     * traffic to the VPN, or a VPN user), so a VPN app that turns out not to hide you never carries any traffic.
     */
    fun holdingForCheck(): Boolean = checking && (Prefs.vpnMode == 2 || Prefs.vpnBind || Prefs.vpnUser)
    @Volatile private var lastKey: String? = null
    @Volatile private var ctx: Context? = null
    private const val ID = 7702

    private val plain: OkHttpClient by lazy { OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).proxy(Proxy.NO_PROXY).build() }

    fun attach(c: Context) { ctx = c.applicationContext }

    /** Called by [Net] on every network change. [vpnRaw] is true when any VPN-type app is on. */
    fun seen(cm: ConnectivityManager, vpnRaw: Boolean, n: Network?, connected: Boolean) {
        val key = if (n == null || !connected) "none" else "$vpnRaw/$n"
        if (key == lastKey) return
        lastKey = key
        if (!vpnRaw) { state = 0; notice.value = false; cancel() }
        if (n == null || !connected) return
        if (Prefs.vpnMode == 0 && !Prefs.vpnBind) return
        if (vpnRaw) { state = 0; checking = true }
        thread(name = "swarm-vpn-check", isDaemon = true) {
            try { if (vpnRaw) checkVpn(cm, n) else baseline(cm, n) } catch (e: Throwable) { if (vpnRaw) state = 3 }
            finally { if (vpnRaw) { checking = false; Net.refresh() } }
        }
    }

    private class Seen(val ip: String, val org: String)

    private fun lookUp(n: Network): Seen? {
        val c = plain.newBuilder().socketFactory(n.socketFactory).dns(object : okhttp3.Dns { override fun lookup(hostname: String) = n.getAllByName(hostname).toList() }).build()
        val body = c.newCall(Request.Builder().url("https://ipinfo.io/json").build()).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return null
        val o = JSONObject(body)
        val ip = o.optString("ip"); if (ip.isBlank()) return null
        return Seen(ip, o.optString("org").trim().substringBefore(' ').uppercase())   // "AS2856 British Telecom…" to "AS2856"
    }

    private fun kind(cm: ConnectivityManager, n: Network): String? {
        val caps = cm.getNetworkCapabilities(n) ?: return null
        return when { caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"; caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"; caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"; else -> null }
    }

    /** Without a VPN: notes what the internet sees from this kind of network. */
    private fun baseline(cm: ConnectivityManager, n: Network) {
        val k = kind(cm, n) ?: return
        val s = lookUp(n) ?: return
        Prefs.setQuiet("ipSeen_$k", "${s.ip}|${s.org}|${System.currentTimeMillis()}")
    }

    /** With a VPN: looks through it, and compares with what was seen without it on the network underneath. */
    private fun checkVpn(cm: ConnectivityManager, vpnNet: Network) {
        val under = try {
            @Suppress("DEPRECATION") cm.allNetworks.filter { it != vpnNet }.mapNotNull { m -> cm.getNetworkCapabilities(m)?.let { m to it } }
                .filter { (_, c) -> !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
                .sortedByDescending { (_, c) -> if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) 2 else if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) 1 else 0 }
                .firstOrNull()?.first
        } catch (e: Exception) { null }
        val k = under?.let { kind(cm, it) }
        val before = k?.let { Prefs.getS("ipSeen_$it", "") }?.split('|')?.takeIf { it.size == 3 && (it[2].toLongOrNull() ?: 0) > System.currentTimeMillis() - 30L * 86400000 }
        // Nothing to compare with: no look-up is needed, and the VPN gets the benefit of the doubt straight away.
        if (before == null) { state = 3; return }
        val now = lookUp(vpnNet)
        state = when {
            now == null || before == null -> 3
            now.ip == before[0] || (now.org.isNotBlank() && now.org == before[1]) -> 2
            else -> 1
        }
        if (state == 2) {
            notice.value = true
            ctx?.let { Notify.alert(it, ID, "Your VPN app isn't hiding your IP address",
                "It may be an ad blocker, firewall or traffic monitor rather than a VPN. Other people in a swarm would still see your own address, so Swarm Pro is treating it as no VPN.", Notify.CH_VPN) }
        }
    }

    private fun cancel() { try { ctx?.getSystemService(android.app.NotificationManager::class.java)?.cancel(ID) } catch (e: Exception) { } }
}

/** Swarm Pro 1.7: plain (http) web addresses that leave the home network can be read by the Wi-Fi provider or ISP. */
object PlainHttp {
    /** True for http:// addresses that aren't on this home network (192.168.x, 10.x, 172.16–31.x, .local, localhost). */
    fun risky(url: String): Boolean {
        val u = url.trim()
        if (!u.startsWith("http://", true)) return false
        val host = try { android.net.Uri.parse(u).host?.lowercase() } catch (e: Exception) { null } ?: return true
        return !isLocal(host)
    }

    fun isLocal(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa")) return true
        val p = host.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4 || host.count { it == '.' } != 3) return false
        return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) || (p[0] == 169 && p[1] == 254)
    }

    /** The https:// form of [url] if the site answers on it, otherwise null. Call off the main thread. */
    fun httpsWorks(url: String): String? {
        val s = "https://" + url.trim().substring(7)
        return try {
            uk.jj.swarm.search.Http.quick.newCall(Request.Builder().url(s).header("User-Agent", uk.jj.swarm.search.Http.UA).build()).execute().use { if (it.code in 200..499) s else null }
        } catch (e: Exception) { null }
    }

    const val WARNING = "This address starts with http://, so it isn't encrypted. Your Wi-Fi provider or internet provider can see what you search for through it (or your VPN company, with a VPN on). Use https:// if the site has it."
}
