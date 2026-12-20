// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.Net
import uk.jj.swarm.engine.VpnGuard
import uk.jj.swarm.search.Hit
import uk.jj.swarm.search.Provider
import uk.jj.swarm.search.SourceHealth

/** Swarm Pro's own features. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun sourceHealth() = runBlocking {
        Prefs.init(ctx)
        val good = object : Provider { override val name = "Good"; override fun search(q: String) = listOf(Hit("Good", "ubuntu 26.04", null, null, null, 1, 5, 1, 0, null)) }
        val c = SourceHealth.checkOne(ctx, good)
        assertEquals(SourceHealth.Health.GOOD, c.health); assertEquals(1, c.results)
        assertEquals("name:Good", SourceHealth.keyOf(good))
        val r = SourceRow(1, "site", "Linux Tracker", "https://linuxtracker.org/torrents/?q={query}", "", true)
        assertEquals(SourceHealth.keyOfBuiltIn("Linux Tracker"), SourceHealth.keyOf(r))
    }

    @Test fun sourceCheckHasAHardTimeLimit() = runBlocking {
        Prefs.init(ctx)
        val old = SourceHealth.limitMs
        SourceHealth.limitMs = 1500
        try {
            val stuck = object : Provider { override val name = "Stuck"; override fun search(q: String): List<Hit> { Thread.sleep(20_000); return emptyList() } }
            val t0 = System.currentTimeMillis()
            val c = SourceHealth.checkOne(ctx, stuck)
            assertTrue("gave up on time: ${System.currentTimeMillis() - t0} ms", System.currentTimeMillis() - t0 < 5000)
            assertEquals(SourceHealth.Health.DEAD, c.health)
        } finally { SourceHealth.limitMs = old }
    }

    @Test fun sourceCheckCarriesOnWhenTheScreenCloses() = runBlocking {
        Prefs.init(ctx)
        SourceHealth.init(ctx)
        Prefs.setB("src_Internet Archive", false); Prefs.setB("src_Linux Tracker", false)
        // A local server that accepts connections and never replies, like a site that hangs.
        val server = java.net.ServerSocket(0)
        val held = java.util.Collections.synchronizedList(ArrayList<java.net.Socket>())
        Thread { try { while (true) held += server.accept() } catch (e: Exception) { } }.apply { isDaemon = true }.start()
        val db = Db.get(ctx)
        for (i in 1..20) db.addSource("site", "Hang $i", "http://127.0.0.1:${server.localPort}/s$i?q={query}", "")
        val old = SourceHealth.limitMs
        SourceHealth.limitMs = 1500
        try {
            Prefs.setLQuiet("healthAt", 0)
            val caller = kotlinx.coroutines.GlobalScope.launch { SourceHealth.checkAll(ctx, force = true) }
            Thread.sleep(500)
            assertTrue(SourceHealth.running.value)
            val waiting = SourceHealth.checks.value.values.count { it.health == SourceHealth.Health.WAITING }
            assertTrue("only eight at a time, the rest wait: $waiting waiting", waiting >= 12)
            caller.cancel()   // the Sources screen is closed
            val t0 = System.currentTimeMillis()
            while (SourceHealth.running.value && System.currentTimeMillis() - t0 < 30_000) Thread.sleep(100)
            assertFalse("finished", SourceHealth.running.value)
            assertTrue("20 sources in about three rounds: ${System.currentTimeMillis() - t0} ms", System.currentTimeMillis() - t0 < 15_000)
            val mine = db.sources().map { SourceHealth.keyOf(it) }
            assertTrue("none left checking or waiting", mine.all { SourceHealth.checks.value[it]?.health in setOf(SourceHealth.Health.SLOW, SourceHealth.Health.DEAD) })
            assertTrue("the day's check is recorded", Prefs.getL("healthAt", 0) > 0)
        } finally {
            SourceHealth.limitMs = old
            for (r in db.sources()) db.deleteSource(r.id)
            server.close(); held.forEach { try { it.close() } catch (e: Exception) { } }
        }
    }

    @Test fun appLockPin() {
        Prefs.init(ctx); AppLock.init(ctx)
        uk.jj.swarm.secure.Keyring.testKdf = listOf(uk.jj.swarm.secure.Argon2.Params(256, 1, 1))
        AppLock.turnOn("4821")
        assertTrue(Prefs.lockOn)
        AppLock.lock(); assertTrue(AppLock.locked.value)
        assertTrue(AppLock.tryPin("4822") is uk.jj.swarm.secure.Keyring.Result.Wrong); assertTrue(AppLock.locked.value)
        assertTrue(AppLock.tryPin("4821") is uk.jj.swarm.secure.Keyring.Result.Ok); assertFalse(AppLock.locked.value)
        assertFalse("the PIN is never kept", Prefs.all().values.any { it.toString().contains("4821") })
        AppLock.changePin("99887766"); AppLock.lock()
        assertTrue(AppLock.tryPin("4821") is uk.jj.swarm.secure.Keyring.Result.Wrong)
        assertTrue(AppLock.tryPin("99887766") is uk.jj.swarm.secure.Keyring.Result.Ok)
        assertTrue(AppLock.turnOff()); assertFalse(Prefs.lockOn); assertFalse(uk.jj.swarm.secure.Keyring.configured)
    }

    @Test fun secondSpeedLimits() {
        Prefs.init(ctx)
        val A = uk.jj.swarm.engine.AltSpeed
        Prefs.setB("altOn", false); assertFalse(A.active())
        Prefs.setB("altOn", true); Prefs.setB("altNow", false); Prefs.setB("altSched", false); assertFalse(A.active())
        Prefs.setB("altNow", true); assertTrue(A.active())
        Prefs.setB("altNow", false); Prefs.setB("altSched", true); Prefs.setI("altStart", 7); Prefs.setI("altEnd", 23)
        assertTrue("inside the hours", A.active(12)); assertFalse("outside the hours", A.active(2))
        Prefs.setI("altStart", 22); Prefs.setI("altEnd", 6); assertTrue("overnight window", A.active(23)); assertTrue(A.active(3)); assertFalse(A.active(12))
        Prefs.setB("altOn", false); Prefs.setB("altSched", false)
    }

    @Test fun historyAndStats() {
        Prefs.init(ctx)
        Engine.History.init(Db.get(ctx))
        val h = "0123456789abcdef0123456789abcdef01234567"
        assertNull(Engine.History.get(h))
        Engine.History.add(h, "Big Buck Bunny")
        assertEquals("Big Buck Bunny", Engine.History.get(h)!!.first)
        Stats.reset()
        Stats.add(1000, 500); Stats.add(2000, 0); Stats.save()
        assertEquals(3000L, Stats.allDown()); assertEquals(500L, Stats.allUp())
        assertEquals(3000L, Stats.months(12).last().down)
        assertEquals(12, Stats.months(12).size)
    }

    @Test fun vpnDropPausesAndReturnResumes() {
        Prefs.init(ctx)
        Prefs.setI("vpnMode", 1); Prefs.setB("vpnPauseOnDrop", true)
        Net.vpn = false; VpnGuard.update(ctx)
        assertFalse("starting without a VPN only warns", VpnGuard.holding.value)
        Net.vpn = true; VpnGuard.update(ctx)
        assertFalse(VpnGuard.holding.value)
        Net.vpn = false; VpnGuard.update(ctx)
        assertTrue("the VPN dropped", VpnGuard.holding.value)
        assertTrue("the hold is remembered", Prefs.getB("vpnHold", false))
        VpnGuard.update(ctx)
        assertTrue("still held while the VPN is off", VpnGuard.holding.value)
        Net.vpn = true; VpnGuard.update(ctx)
        assertFalse("carries on when the VPN is back", VpnGuard.holding.value)
        Net.vpn = false; VpnGuard.update(ctx); assertTrue(VpnGuard.holding.value)
        VpnGuard.carryOn(); VpnGuard.update(ctx); assertFalse(VpnGuard.holding.value)
        Net.vpn = true; VpnGuard.update(ctx)
        Prefs.setB("vpnPauseOnDrop", false)
        Net.vpn = false; VpnGuard.update(ctx); assertFalse(VpnGuard.holding.value)
        Prefs.setB("vpnPauseOnDrop", true)
    }

    @Test fun historySurvivesRestart() {
        // 1.2 keeps this list in the encrypted store.
        val db = Db.get(ctx)
        Engine.History.init(db)
        Engine.History.add("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "Sintel (2010) 4K")
        assertEquals("Sintel (2010) 4K", Engine.History.get("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")!!.first)
        db.store.flush()
        // a fresh store reading the same encrypted file, as after Swarm Pro is reopened
        val again = uk.jj.swarm.secure.PrivateStore(ctx, db.store.file)
        assertEquals("Sintel (2010) 4K", again.downloaded["aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"]!!.first)
        assertFalse("not kept in plain", String(db.store.file.readBytes(), Charsets.ISO_8859_1).contains("Sintel"))
    }

    @Test fun vpnBlockingRules() {
        Prefs.init(ctx)
        Prefs.setI("vpnMode", 1); Prefs.setB("vpnBind", false); VpnGuard.carryOn()
        Net.vpn = false; Net.vpnIface = null
        assertFalse("a polite notice never blocks", VpnGuard.blocking())
        Prefs.setI("vpnMode", 2); assertTrue("strict mode with no VPN", VpnGuard.blocking())
        Net.vpn = true; assertFalse(VpnGuard.blocking())
        Prefs.setI("vpnMode", 1); Prefs.setB("vpnBind", true); Net.vpnIface = null
        assertTrue("locked to a VPN that has no interface yet", VpnGuard.blocking())
        Net.vpnIface = "tun0"; assertFalse(VpnGuard.blocking())
        Prefs.setB("vpnBind", false); Net.vpn = false; Net.vpnIface = null
        // tracker look-ups follow the same rules
        Prefs.setI("vpnMode", 2)
        assertTrue(uk.jj.swarm.engine.Scrape.scrape(listOf("a".repeat(40)), listOf("udp://127.0.0.1:1/announce")).isEmpty())
        Prefs.setI("vpnMode", 1)
    }

    @Test fun castServerServesOnlyItsFileWithRanges() {
        val f = java.io.File(ctx.cacheDir, "clip.mp4").apply { writeBytes(ByteArray(1000) { (it % 256).toByte() }) }
        val url = Cast.Server.serve(f, "127.0.0.1")!!
        fun get(u: String, range: String? = null): Pair<Int, ByteArray> {
            val c = java.net.URL(u).openConnection(java.net.Proxy.NO_PROXY) as java.net.HttpURLConnection
            if (range != null) c.setRequestProperty("Range", range)
            val code = c.responseCode
            val body = try { (if (code < 400) c.inputStream else c.errorStream)?.readBytes() ?: ByteArray(0) } catch (e: Exception) { ByteArray(0) }
            c.disconnect(); return code to body
        }
        try {
            val (c1, b1) = get(url); assertEquals(200, c1); assertEquals(1000, b1.size)
            val (c2, b2) = get(url, "bytes=10-19"); assertEquals(206, c2); assertEquals(10, b2.size); assertEquals(10.toByte(), b2[0])
            val (c3, b3) = get(url, "bytes=-5"); assertEquals(206, c3); assertEquals(5, b3.size); assertEquals((995 % 256).toByte(), b3[0])
            val (c4, b4) = get(url, "bytes=900-"); assertEquals(206, c4); assertEquals(100, b4.size)
            assertEquals(416, get(url, "bytes=5000-").first)
            val other = url.substringBeforeLast('/').substringBeforeLast('/') + "/wrongtoken/clip.mp4"
            assertEquals(404, get(other).first)
        } finally { Cast.Server.stop() }
    }
}
