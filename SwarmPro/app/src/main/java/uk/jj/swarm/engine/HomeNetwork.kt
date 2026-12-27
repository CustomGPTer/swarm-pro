// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.engine

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.libtorrent4j.swig.address
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.ip_filter
import java.net.Inet4Address
import java.net.InetAddress

/**
 * 1.9.4: a torrent can name any address as a web link, so one could make the phone send a request to the router.
 * Links that plainly name a home address are dropped here. The engine's filter refuses the rest when it
 * connects: a name that turns out to lead home, however it is written.
 */
internal object HomeNetwork {
    private val V4 = listOf("0.0.0.0" to "0.255.255.255", "10.0.0.0" to "10.255.255.255", "100.64.0.0" to "100.127.255.255",
        "127.0.0.0" to "127.255.255.255", "169.254.0.0" to "169.254.255.255", "172.16.0.0" to "172.31.255.255",
        "192.0.0.0" to "192.0.0.255", "192.168.0.0" to "192.168.255.255", "224.0.0.0" to "255.255.255.255")
    private val V6 = listOf("::" to "::1", "::ffff:0:0" to "::ffff:ffff:ffff", "fc00::" to "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
        "fe80::" to "feff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", "ff00::" to "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff")
    private val NAMES = listOf(".local", ".localhost", ".localdomain", ".lan", ".home", ".internal", ".intranet", ".private", ".home.arpa")

    /** A filter holding the home ranges. A blocklist, when there is one, is added to it. */
    fun filter(): ip_filter {
        val f = ip_filter()
        for ((from, to) in V4 + V6) f.add_rule(parse(from), parse(to), 1)
        return f
    }

    private var current: ip_filter? = null
    private var proxied = false

    /** Puts [f] into use. */
    @Synchronized fun use(f: ip_filter) {
        // Through a SOCKS5 proxy the engine never learns where a name leads, and shows it as 0.0.0.0. Without one,
        // that address is this phone.
        f.add_rule(parse("0.0.0.0"), parse("0.0.0.0"), if (proxied) 0 else 1)
        current = f
        Engine.sm.swig().set_ip_filter(f)
    }

    @Synchronized fun route(proxy: Boolean) {
        if (proxy == proxied) return
        proxied = proxy
        current?.let(::use)
    }

    private fun parse(ip: String): address {
        val ec = error_code()
        val a = address.from_string(ip, ec)
        check(ec.value() == 0) { "Bad range" }
        return a
    }

    /** True for an http or https link that doesn't plainly name this phone or something on the home network. */
    fun outside(url: String): Boolean {
        val u = url.toHttpUrlOrNull() ?: return false
        val host = u.host.lowercase().trimEnd('.')
        if (host.contains(':')) return !home(runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false)
        if (host.all { it.isDigit() || it == '.' }) {
            // Only the ordinary four-part form. 3232235777 and 192.168.257 are other ways to write a home address.
            val part = host.split('.')
            if (part.size != 4 || part.any { it.isEmpty() || it.length > 3 || (it.length > 1 && it[0] == '0') || it.toInt() > 255 }) return false
            return !home(InetAddress.getByAddress(ByteArray(4) { part[it].toInt().toByte() }))
        }
        if (host.startsWith("0x") || !host.contains('.')) return false
        return NAMES.none { host.endsWith(it) }
    }

    private fun home(a: InetAddress): Boolean {
        val b = a.address
        val first = b[0].toInt() and 255
        val second = b[1].toInt() and 255
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return true
        return if (a is Inet4Address) first == 0 || first >= 224 || (first == 100 && second in 64..127) || (first == 192 && second == 0 && b[2].toInt() == 0)
        else first and 0xfe == 0xfc
    }
}
