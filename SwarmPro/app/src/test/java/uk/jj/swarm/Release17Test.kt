// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.Net
import uk.jj.swarm.engine.PlainHttp
import uk.jj.swarm.engine.VpnCheck
import uk.jj.swarm.engine.VpnGuard
import uk.jj.swarm.engine.WebGate
import uk.jj.swarm.search.Http
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI

/**
 * Swarm Pro 1.7 security fixes: web look-ups follow the VPN guard and the proxy, waiting for the VPN you normally
 * use, VPN apps that don't hide you, plain http:// warnings, the watch folder, the share folder and the
 * translation cache.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Release17Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Application>()

    @Before fun setUp() {
        Prefs.init(ctx)
        Prefs.setI("vpnMode", 1); Prefs.setB("vpnPauseOnDrop", true); Prefs.setB("vpnBind", false); Prefs.setB("proxyOn", false)
        Prefs.setB("vpnUser", false); Prefs.setBQuiet("vpnHold", false); Prefs.setBQuiet("vpnHoldWait", false)
        Net.connected = true; Net.vpn = false; Net.vpnRaw = false; Net.vpnIface = null
        VpnCheck.state = 0; VpnCheck.checking = false
        VpnGuard.restartForTest(); VpnGuard.carryOn(); VpnGuard.restartForTest()
        WebGate.init(ctx)
    }

    @Test fun httpAddressesOutsideTheHomeNetworkAreFlagged() {
        assertTrue(PlainHttp.risky("http://example.com/search?q={query}"))
        assertTrue(PlainHttp.risky("http://172.32.0.1/api"))
        assertTrue(PlainHttp.risky("HTTP://tracker.example.org/rss"))
        assertFalse(PlainHttp.risky("https://example.com/search"))
        assertFalse(PlainHttp.risky("http://192.168.1.20:9117/api/v2.0/indexers/all/results/torznab"))
        assertFalse(PlainHttp.risky("http://10.0.0.5:9696/1/api"))
        assertFalse(PlainHttp.risky("http://172.20.1.1:9117/"))
        assertFalse(PlainHttp.risky("http://jackett.local:9117/"))
        assertFalse(PlainHttp.risky("http://localhost:9117/"))
    }

    @Test fun strictModeStopsSearchesBeforeAnythingIsSent() {
        Prefs.setI("vpnMode", 2)
        assertNotNull(WebGate.reason())
        assertTrue(WebGate.message("Searching is")!!.startsWith("Searching is paused: strict mode is on"))
        try { Http.client.newCall(Request.Builder().url("https://example.com/").build()).execute().close(); fail("a request went out in strict mode") }
        catch (e: WebGate.Blocked) { }
        assertEquals(-1, Http.get("https://example.com/").code)
        Net.vpn = true
        assertNull(WebGate.reason())
    }

    @Test fun lockToTheVpnStopsSearchesWithNoVpn() {
        Prefs.setB("vpnBind", true)
        assertTrue(WebGate.reason()!!.startsWith("Lock traffic to the VPN"))
        Net.vpn = true; Net.vpnIface = "tun0"
        assertNull(WebGate.reason())
    }

    @Test fun aVpnYouUseIsWaitedForAtStartUntilYouSayYouDontUseOne() {
        // A VPN that hides your address is seen: it's remembered.
        VpnCheck.state = 1; Net.vpn = true; Net.vpnRaw = true
        VpnGuard.update(ctx)
        assertTrue(Prefs.vpnUser)
        // Swarm Pro starts again (the phone restarted) before the VPN is back: everything waits, searching too.
        Net.vpn = false; Net.vpnRaw = false; VpnCheck.state = 0
        VpnGuard.restartForTest(); VpnGuard.update(ctx)
        assertTrue(VpnGuard.holding.value); assertTrue(VpnGuard.waiting); assertTrue(VpnGuard.blocking())
        assertTrue(WebGate.reason()!!.contains("waiting for the VPN you normally use"))
        // Carry on without VPN: just this time.
        VpnGuard.carryOn(); VpnGuard.update(ctx)
        assertFalse(VpnGuard.holding.value); assertTrue(Prefs.vpnUser)
        VpnGuard.restartForTest(); VpnGuard.update(ctx)
        assertTrue(VpnGuard.holding.value)
        // The VPN connects: it carries on by itself.
        VpnCheck.state = 1; Net.vpn = true; Net.vpnRaw = true; VpnGuard.update(ctx)
        assertFalse(VpnGuard.holding.value)
        // I don't use a VPN any more: forgotten, so no waiting next time.
        VpnGuard.noVpnAnyMore()
        assertFalse(Prefs.vpnUser)
        Net.vpn = false; Net.vpnRaw = false; VpnCheck.state = 0
        VpnGuard.restartForTest(); VpnGuard.update(ctx)
        assertFalse(VpnGuard.holding.value); assertNull(WebGate.reason())
    }

    @Test fun aDropStillPausesAndSaysWhy() {
        VpnCheck.state = 1; Net.vpn = true; Net.vpnRaw = true; VpnGuard.update(ctx)
        Net.vpn = false; Net.vpnRaw = false; VpnGuard.update(ctx)
        assertTrue(VpnGuard.holding.value); assertFalse(VpnGuard.waiting)
        assertEquals("your VPN disconnected", WebGate.reason())
        assertTrue(Engine.VPN_WAIT.startsWith("Waiting for your VPN"))
    }

    @Test fun aVpnThatDoesntHideYouIsNeverRememberedAsYourVpn() {
        VpnCheck.state = 2
        assertTrue(VpnCheck.leaky); assertFalse(VpnCheck.trusted)
        Net.vpnRaw = true; Net.vpn = false   // what Net.refresh does with a leaky VPN
        VpnGuard.update(ctx)
        assertFalse(Prefs.vpnUser)
        VpnCheck.state = 3   // couldn't tell: given the benefit of the doubt
        assertTrue(VpnCheck.trusted)
    }

    @Test fun webRequestsUseTheSocksProxyAndLeaveNameLookUpsToIt() {
        assertEquals(listOf(Proxy.NO_PROXY), WebGate.selector.select(URI("https://example.com/")))
        Prefs.setB("proxyOn", true); Prefs.setS("proxyHost", "proxy.example.net"); Prefs.setS("proxyPort", "1080")
        val p = WebGate.selector.select(URI("https://example.com/")).single()
        assertEquals(Proxy.Type.SOCKS, p.type())
        val a = p.address() as InetSocketAddress
        assertTrue(a.isUnresolved); assertEquals("proxy.example.net", a.hostString); assertEquals(1080, a.port)
        Prefs.setS("proxyUser", "jon")
        assertTrue(WebGate.webViewCantProxy)
        Prefs.setS("proxyUser", ""); Prefs.setB("proxyOn", false)
    }

    @Test fun routerPortOpeningAndLocalDiscoveryStartOff() {
        assertFalse(Prefs.portBoost)
        assertFalse(Prefs.peekNoticeOff)
        assertTrue("vpnUser" in Actions.BACKUP_SKIP)
    }

    @Test fun theWatchFoldersOldAddedCopiesAreTidiedAwayOnce() {
        val dir = File(ctx.cacheDir, "watch-test").apply { deleteRecursively(); mkdirs() }
        Prefs.setS("watchDir", dir.absolutePath); Prefs.setBQuiet("watchTidied17", false)
        val added = File(dir, "Film.torrent.added").apply { writeText("d") }
        val invalid = File(dir, "Broken.torrent.invalid").apply { writeText("x") }
        val mine = File(dir, "notes.txt").apply { writeText("mine") }
        WatchFolder.tidy(ctx)
        assertFalse(added.exists()); assertTrue(invalid.exists()); assertTrue(mine.exists())
        File(dir, "Later.torrent.added").writeText("d")
        WatchFolder.tidy(ctx)   // only once
        assertTrue(File(dir, "Later.torrent.added").exists())
    }

    @Test fun sharedCopiesLiveInInternalStorageAndTheOldFolderIsEmptied() {
        val old = File(ctx.getExternalFilesDir(null), ".share").apply { mkdirs() }
        File(old, "Film.mkv").writeText("plain")
        val now = File(ctx.cacheDir, "share").apply { mkdirs() }
        File(now, "Song.mp3").writeText("plain")
        VaultActions.clearShared(ctx)
        assertFalse(old.exists())
        assertTrue(now.listFiles()!!.isEmpty())
        val paths = ctx.resources.getXml(R.xml.file_paths).let { x -> val out = ArrayList<String>(); while (x.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) if (x.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && x.name == "cache-path") out += x.getAttributeValue(null, "path"); out }
        assertEquals(listOf("share/"), paths)
    }

    @Test fun translatedTitlesAreStoredEncrypted() {
        val db = Db.get(ctx)
        db.writableDatabase.execSQL("INSERT OR REPLACE INTO tr_cache(src,en,t) VALUES('Старый','Old',1)")
        Prefs.setBQuiet("trCache17", false)
        db.trPut(mapOf("Война и мир" to "War and Peace", "千と千尋" to "Spirited Away"))
        assertEquals(mapOf("Война и мир" to "War and Peace"), db.trGet(listOf("Война и мир", "Никто")))
        val raw = ArrayList<String>()
        db.readableDatabase.rawQuery("SELECT src,en FROM tr_cache", null).use { c -> while (c.moveToNext()) raw += c.getString(0) + "|" + c.getString(1) }
        assertEquals(2, raw.size)
        raw.forEach { r -> assertTrue(r.startsWith("h:")); assertFalse(r.contains("War") || r.contains("Война") || r.contains("Spirited") || r.contains("Old")) }
    }

    @Test fun aVpnBeingCheckedCarriesNothingForPeopleWhoRelyOnTheVpn() {
        VpnCheck.checking = true; Net.vpnRaw = true; Net.vpn = true
        assertFalse(VpnCheck.holdingForCheck())          // a polite-notice user who has never used a VPN isn't held
        Prefs.setI("vpnMode", 2)
        assertTrue(VpnCheck.holdingForCheck()); assertTrue(VpnGuard.blocking())
        assertTrue(WebGate.reason()!!.contains("checking that your VPN hides your address"))
        Prefs.setI("vpnMode", 1); Prefs.setB("vpnUser", true)
        assertTrue(VpnCheck.holdingForCheck())
        VpnCheck.checking = false
        assertFalse(VpnCheck.holdingForCheck())
    }

    @Test fun anAdBlockerVpnDoesntLookLikeAVpnThatDropped() {
        // Never used a VPN; an ad blocker's VPN connects, is checked, and turns out not to hide the address.
        Net.vpnRaw = true; Net.vpn = true; VpnCheck.checking = true
        VpnGuard.update(ctx)                                     // still being checked: not counted
        VpnCheck.checking = false; VpnCheck.state = 2; Net.vpn = false
        VpnGuard.update(ctx)
        assertFalse(VpnGuard.holding.value); assertFalse(Prefs.vpnUser)
        assertNull(WebGate.reason())                             // polite notice: nothing held, the notice says why
    }

    @Test fun trackerLookUpsAreSkippedWithAProxyBecauseTheyCantGoThroughIt() {
        Prefs.setB("proxyOn", true); Prefs.setS("proxyHost", "proxy.example.net"); Prefs.setS("proxyPort", "1080")
        assertTrue(uk.jj.swarm.engine.Scrape.scrape(listOf("a".repeat(40)), listOf("udp://tracker.example.org:1337/announce")).isEmpty())
        Prefs.setB("proxyOn", false)
    }
}
