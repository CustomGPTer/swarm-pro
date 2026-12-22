// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.engine

import android.content.Context
import android.net.Network
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import uk.jj.swarm.Prefs
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/** Read all proxy fields from the same committed settings snapshot. Never log credentials. */
internal data class ProxySettings(val host: String, val port: Int, val user: String, val password: String) {
    val valid: Boolean get() = port in 1..65535 && host.isNotBlank() && host.length <= 253 &&
        (host.matches(Regex("[A-Za-z0-9.-]+")) && host.split('.').all { it.isNotEmpty() && it.length <= 63 && !it.startsWith('-') && !it.endsWith('-') } ||
            (host.contains(':') && host.matches(Regex("[0-9a-fA-F:]+")) && runCatching { InetAddress.getByName(host) is java.net.Inet6Address }.getOrDefault(false))) &&
        (user.isNotEmpty() == password.isNotEmpty()) && user.toByteArray().size <= 255 && password.toByteArray().size <= 255
    override fun toString() = "SOCKS5 configuration"
    companion object {
        fun read(): ProxySettings? {
            if (!Prefs.proxyOn) return null
            val all = Prefs.all()
            return ProxySettings((all["proxyHost"] as? String).orEmpty().trim().removeSurrounding("[", "]"),
                ((all["proxyPort"] as? String) ?: "1080").trim().toIntOrNull() ?: 0,
                (all["proxyUser"] as? String).orEmpty().trim(), (all["proxyPass"] as? String).orEmpty())
        }
    }
}

/** Shared web policy, including redirects, queued work and calls whose response is being streamed. */
object WebGate {
    private val generation = MutableStateFlow(0L)
    val changes: StateFlow<Long> get() = generation
    val epoch: Long get() = generation.value
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val calls = ConcurrentHashMap<Call, Long>()
    private val pool = ConnectionPool()
    private val current = ThreadLocal<Long>()
    @Volatile private var app: Context? = null

    fun init(ctx: Context) {
        app = ctx.applicationContext
        Net.init(ctx.applicationContext)
        // Restrict a SOCKS challenge to the current guarded call and exact configured endpoint.
        java.net.Authenticator.setDefault(object : java.net.Authenticator() {
            override fun getPasswordAuthentication(): java.net.PasswordAuthentication? {
                if (current.get() != epoch || requestingProtocol?.startsWith("SOCKS", true) != true) return null
                val p = ProxySettings.read() ?: return null
                if (!p.valid || p.user.isBlank() || requestingPort != p.port || reason() != null) return null
                if (!p.host.equals(requestingHost, true) && p.host != requestingSite?.hostAddress) return null
                return java.net.PasswordAuthentication(p.user, p.password.toCharArray())
            }
        })
    }

    fun observe(callback: () -> Unit): Closeable {
        listeners += callback
        return Closeable { listeners.remove(callback) }
    }

    fun onRecovery() = Net.invalidate()

    internal fun invalidate() {
        synchronized(generation) { generation.value++ }
        calls.keys.forEach { runCatching { it.cancel() } }
        runCatching { pool.evictAll() }
        listeners.forEach { runCatching { it() } }
    }

    class Blocked(why: String) : IOException(why)

    fun reason(): String? = try {
        when {
            Prefs.recoveryRequired -> "privacy settings need recovery"
            Prefs.lockSetupRequired -> "set up App lock first"
            BackgroundTransfers.stopped() -> "Swarm Pro was stopped"
            Prefs.vpnMode == 2 && !Net.vpn -> "Strict mode is on and no VPN is connected"
            Prefs.vpnBind && (!Net.vpn || Net.vpnIface == null) -> "Lock traffic to the VPN is on and no VPN is connected"
            VpnGuard.holding.value -> if (VpnGuard.waiting) "Swarm Pro is waiting for the VPN you normally use" else "your VPN disconnected"
            VpnGuard.blocking() -> "the protected connection is unavailable"
            ProxySettings.read()?.valid == false -> "the SOCKS5 proxy settings are incomplete or invalid"
            app == null || Net.unavailable || !Net.connected || Net.selected == null -> "there is no usable network"
            else -> null
        }
    } catch (_: Exception) { "the connection settings could not be verified" }

    fun message(what: String): String? = reason()?.let { "$what paused: ${it.replaceFirstChar { c -> c.lowercase() }}." }

    val webViewCantProxy get() = Prefs.proxyOn && Prefs.proxyUser.isNotBlank()

    internal fun network(expected: Long): Network {
        val route = Net.selected ?: throw Blocked("No active connection")
        reason()?.let { throw Blocked(it) }
        if (expected != epoch || route != Net.selected) throw Blocked("The connection changed")
        return route
    }

    private fun route() = network(current.get() ?: throw Blocked("No active call"))

    val selector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            val p = ProxySettings.read() ?: return listOf(Proxy.NO_PROXY)
            if (!p.valid) throw Blocked("Invalid SOCKS5 proxy configuration")
            return listOf(Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(p.host, p.port)))
        }
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) { }
    }

    // OkHttp uses this factory for direct sockets. SOCKS connections use Java's SOCKS socket
    // on the process-bound network, with unresolved destination names and no direct fallback.
    private val sockets = object : SocketFactory() {
        override fun createSocket(): Socket = route().socketFactory.createSocket()
        override fun createSocket(host: String, port: Int): Socket = throw Blocked("Pre-resolved addresses required")
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = throw Blocked("Pre-resolved addresses required")
        override fun createSocket(host: InetAddress, port: Int): Socket = route().socketFactory.createSocket(host, port)
        override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = route().socketFactory.createSocket(host, port, localHost, localPort)
    }

    fun bind(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder.connectionPool(pool)
        .proxySelector(selector).socketFactory(sockets)
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val n = route()
                val addresses = n.getAllByName(hostname).toList()
                if (n != route()) throw Blocked("Network changed during name lookup")
                return addresses
            }
        })
        .eventListener(object : EventListener() {
            override fun callStart(call: Call) { calls[call] = epoch }
            override fun callEnd(call: Call) { calls.remove(call) }
            override fun callFailed(call: Call, ioe: IOException) { calls.remove(call) }
        })
        .addInterceptor { chain ->
            Net.refresh()
            reason()?.let { throw Blocked(it) }
            val e = calls[chain.call()] ?: throw Blocked("Call expired")
            network(e)
            current.set(e)
            try { chain.proceed(chain.request()) } finally { current.remove() }
        }
        .addNetworkInterceptor { chain ->
            route()
            if (chain.connection()?.route()?.proxy?.type() != (if (Prefs.proxyOn) Proxy.Type.SOCKS else Proxy.Type.DIRECT))
                throw Blocked("The proxy configuration changed")
            chain.proceed(chain.request())
        }
}

/** Serialize changes to WebView's process-wide proxy and wait for a positive acknowledgement.
 * No timeout, stale callback, exception or unsupported feature is treated as a successful change. */
object WebProxy {
    @Volatile private var applied: String? = ""
    @Volatile private var appliedEpoch = -1L

    private fun requested(): String? {
        val p = ProxySettings.read() ?: return ""
        if (!p.valid || p.user.isNotEmpty()) return null
        val host = if (p.host.contains(':')) "[${p.host}]" else p.host
        return "socks5://$host:${p.port}"
    }

    private fun supported() = runCatching { androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.PROXY_OVERRIDE) }.getOrDefault(false)
    fun usable(): Boolean = runCatching { requested()?.let { it.isEmpty() || supported() } == true }.getOrDefault(false)
    fun allowed(): Boolean = runCatching {
        appliedEpoch == WebGate.epoch && applied != null && requested() == applied && WebGate.reason() == null
    }.getOrDefault(false)

    fun blockedReason(): String? = WebGate.message("The browser is") ?: if (!usable())
        "The browser cannot safely use this SOCKS5 proxy. Check the proxy or use an Android VPN." else null

    @Synchronized fun applyAndWait(): Boolean {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return false
        val e = WebGate.epoch
        val want = requested() ?: return false
        if (WebGate.reason() != null) return false
        if (want == applied) {
            appliedEpoch = e
            return allowed()
        }
        applied = null
        if (!supported()) return false
        val done = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        if (!main.post {
            try {
                if (e != WebGate.epoch || requested() != want) { done.countDown(); return@post }
                val pc = androidx.webkit.ProxyController.getInstance()
                val acknowledge = Runnable { ok.set(true); done.countDown() }
                if (want.isEmpty()) pc.clearProxyOverride({ it.run() }, acknowledge)
                else pc.setProxyOverride(androidx.webkit.ProxyConfig.Builder().addProxyRule(want).build(), { it.run() }, acknowledge)
            } catch (_: Throwable) { done.countDown() }
        }) return false
        if (!done.await(3, TimeUnit.SECONDS) || !ok.get() || e != WebGate.epoch || requested() != want) return false
        applied = want
        appliedEpoch = e
        return allowed()
    }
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
