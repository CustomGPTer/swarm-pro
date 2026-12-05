package uk.jj.swarm

import android.app.Application
import androidx.test.core.app.ApplicationProvider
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

    @Test fun appLockPin() {
        Prefs.init(ctx)
        AppLock.turnOn("4821")
        assertTrue(Prefs.lockOn)
        assertTrue(AppLock.check("4821")); assertFalse(AppLock.check("4822")); assertFalse(AppLock.check(""))
        assertFalse("only a salted hash is kept", Prefs.all().values.any { it == "4821" })
        AppLock.setPin("99887766"); assertTrue(AppLock.check("99887766")); assertFalse(AppLock.check("4821"))
        AppLock.turnOff(); assertFalse(Prefs.lockOn); assertFalse(AppLock.check("99887766"))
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
        val dir = java.io.File(ctx.filesDir, "hist-test").apply { deleteRecursively(); mkdirs() }
        Engine.History.init(dir)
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
}
