// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.Inet4Address
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Exercises local sockets only, with generated files and a simulated TV at loopback. */
class CastPrivacy18Test {
    private fun ip(s:String) = InetAddress.getByName(s) as Inet4Address
    private val local = ip("127.0.0.1")
    private fun <T> transfer(body: (File) -> T): T {
        val clip = File.createTempFile("private-clip-", ".mp4")
        try {
            clip.outputStream().use { out -> repeat(256) { out.write(ByteArray(65536) { 65 }) } }
            return body(clip)
        } finally { Cast.Server.stop(); clip.delete() }
    }

    @Test fun enforceWifiSubnet() {
        val phone = ip("192.168.55.20")
        assertTrue(Cast.sameSubnet(phone, ip("192.168.55.21"), 24))
        assertFalse(Cast.sameSubnet(phone, phone, 24))
        assertFalse(Cast.sameSubnet(phone, ip("192.168.56.21"), 24))
        assertFalse(Cast.sameSubnet(phone, ip("192.168.55.255"), 24))
        assertFalse(Cast.sameSubnet(phone, ip("192.168.55.0"), 24))
        assertFalse(Cast.sameSubnet(phone, local, 24))
        assertFalse(Cast.sameSubnet(phone, ip("192.168.55.21"), 0))
    }

    @Test fun requiresReceiverAndPermittedRoute() = transfer { clip ->
        assertNull(Cast.Server.serve(clip, local, null) { true })
        assertNull(Cast.Server.serve(clip, local, local) { false })
        assertFalse(Cast.Server.running)
    }

    private fun request(url: URL): Socket {
        val s = Socket(local, url.port)
        s.soTimeout = 3000
        s.getOutputStream().write("GET ${url.path} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray())
        return s
    }

    @Test fun stopClosesAcceptedSocket() = transfer { clip ->
        val u = URL(Cast.Server.serve(clip, local, local) { true }!!)
        assertFalse(u.toString().contains(clip.name))
        request(u).use { s ->
            val input = s.getInputStream()
            assertTrue(input.read() >= 0)
            Cast.Server.stop()
            assertFalse(Cast.Server.running)
            var count = 1L
            val buf = ByteArray(65536)
            try { while (true) { val n = input.read(buf); if (n < 0) break; count += n } } catch (_: java.net.SocketException) { }
            assertTrue("An active transfer completed after stop", count < clip.length())
        }
    }

    @Test fun losingPermissionStopsAtTheNextBuffer() = transfer { clip ->
        val allowed = AtomicBoolean(true)
        val checks = AtomicInteger()
        val u = URL(Cast.Server.serve(clip, local, local) {
            if (checks.incrementAndGet() > 7) allowed.set(false)
            allowed.get()
        }!!)
        request(u).use { s ->
            val data = s.getInputStream().readBytes()
            assertTrue(data.isNotEmpty())
            assertTrue(data.size < clip.length())
            assertFalse(allowed.get())
        }
    }
}
