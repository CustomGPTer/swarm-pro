package uk.jj.swarm

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.Net
import uk.jj.swarm.engine.VpnGuard
import uk.jj.swarm.search.SourceList

/** Swarm Pro's own features: the GitHub source list and the VPN pause. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProTest {

    @Test fun listLinesAreRead() {
        val text = """
            # My sources
            Linux Tracker | https://linuxtracker.org/torrents/?q=test

            Academic | https://academictorrents.com/browse.php?search={query}
            Jackett | http://192.168.1.20:9117/api/v2.0/indexers/all/results/torznab/ | abc123
            Prowlarr | https://prowlarr.example.org/1/api
        """.trimIndent()
        val (e, p) = SourceList.parse(text)
        assertEquals(listOf("Linux Tracker", "Academic", "Jackett", "Prowlarr"), e.map { it.name })
        assertTrue(p.isEmpty())
        assertEquals("https://linuxtracker.org/torrents/?q={query}", e[0].url)
        assertEquals("site", e[0].type); assertEquals("site", e[1].type)
        assertEquals("torznab", e[2].type); assertEquals("abc123", e[2].key)
        assertEquals("torznab", e[3].type)
        assertEquals(2, e[0].line); assertEquals(4, e[1].line)
    }

    @Test fun badLinesAreReportedAndOldCopiesKept() {
        val good = SourceList.parse("Alpha | https://alpha.example/search?q=test\nBeta | https://beta.example/s/test").first
        val edited = """
            Alpha | htps://alpha.example/search?q=test
            Beta https://beta.example/s/test
            Gamma | https://gamma.example/browse
            | https://nameless.example/?q=test
            Delta | https://delta.example/?q=test
            delta | https://delta2.example/?q=test
        """.trimIndent()
        val (e, p) = SourceList.parse(edited, good)
        // Alpha's address is broken: the last good copy is kept. Beta has no | and its name can't be read, so it drops out.
        assertEquals(listOf("Alpha", "Delta"), e.map { it.name })
        assertEquals("https://alpha.example/search?q={query}", e[0].url)
        assertEquals(listOf(1, 2, 3, 4, 6), p.map { it.line })
        assertTrue(p[0].text.contains("last version that worked"))
        assertTrue(p[1].text.contains("No |"))
        assertTrue(p[2].text.contains("no search word"))
        assertTrue(p[3].text.contains("name is missing"))
        assertTrue(p[4].text.contains("listed twice"))
    }

    @Test fun rowsAndCopyLine() {
        val r = SourceRow(1, "site", "Linux Tracker", "https://linuxtracker.org/torrents/?q={query}", "", true)
        assertEquals("Linux Tracker | https://linuxtracker.org/torrents/?q=test", SourceList.lineFor(r))
        val t = SourceRow(2, "torznab", "Jackett", "http://h:9117/api", "k", true)
        assertEquals("Jackett | http://h:9117/api | k", SourceList.lineFor(t))
        // A copied line reads back as the same source
        val back = SourceList.parseLine(SourceList.lineFor(r), 1) as SourceList.Entry
        assertEquals(r.url, back.url)
    }

    @Test fun vpnDropPausesAndReturnResumes() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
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
        // Carry on without VPN lifts it until the next drop
        Net.vpn = false; VpnGuard.update(ctx); assertTrue(VpnGuard.holding.value)
        VpnGuard.carryOn(); VpnGuard.update(ctx); assertFalse(VpnGuard.holding.value)
        // Switched off: no hold
        Net.vpn = true; VpnGuard.update(ctx)
        Prefs.setB("vpnPauseOnDrop", false)
        Net.vpn = false; VpnGuard.update(ctx); assertFalse(VpnGuard.holding.value)
        Prefs.setB("vpnPauseOnDrop", true)
    }
}
