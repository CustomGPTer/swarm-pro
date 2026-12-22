// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.BackgroundTransfers
import uk.jj.swarm.engine.ProxySettings
import uk.jj.swarm.engine.VpnGuard
import uk.jj.swarm.engine.WebGate
import uk.jj.swarm.engine.WebProxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NetworkPolicy18Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext<Application>()
    @Before fun setup() { Prefs.init(context) }

    @Test fun bootRequiresConsentAnUnfinishedRowAndNoExplicitStop() {
        val db = Db.get(context)
        AppLock.init(context)
        uk.jj.swarm.secure.Keyring.testKdf = listOf(uk.jj.swarm.secure.Argon2.Params(256, 1, 1))
        Prefs.setB("onboarded", true)
        assertTrue(Prefs.lockSetupRequired)
        assertFalse(BackgroundTransfers.allowed())
        AppLock.turnOn("842693")
        Prefs.setB("resumeBoot", true)
        assertFalse(BackgroundTransfers.prepareBoot(context))
        val row = TRow("c".repeat(40), "Test", 1L, true, false, false, false, false, "Test")
        db.saveTorrent(row)
        assertFalse(BackgroundTransfers.prepareBoot(context))
        row.userPaused = false
        row.completed = true
        db.saveTorrent(row)
        assertFalse(BackgroundTransfers.prepareBoot(context))
        row.completed = false
        db.saveTorrent(row)
        Prefs.setB("resumeBoot", false)
        assertFalse(BackgroundTransfers.prepareBoot(context))
        Prefs.setB("resumeBoot", true)
        Prefs.setB("onboarded", false)
        assertFalse(BackgroundTransfers.prepareBoot(context))
        Prefs.setB("onboarded", true)
        assertTrue(BackgroundTransfers.prepareBoot(context))
        BackgroundTransfers.stop(context)
        assertTrue(Prefs.getB("stopped18", false))
        assertFalse(BackgroundTransfers.prepareBoot(context))
        assertFalse(BackgroundTransfers.allowed())
        BackgroundTransfers.open()
        assertFalse(Prefs.getB("stopped18", true))
        assertFalse(BackgroundTransfers.bootOnly)
        assertTrue(BackgroundTransfers.allowed())
        assertFalse(db.torrents().single().userPaused)
    }

    @Test fun malformedEndpointsAndUnpairedCredentialsAreRefused() {
        for (host in listOf("", " ", "a b", "https://proxy.example", "proxy.example/", "name:123", "a@b", "::::")) {
            assertFalse(ProxySettings(host, 1080, "", "").valid)
        }
        assertTrue(ProxySettings("proxy.example", 1080, "", "").valid)
        assertFalse(ProxySettings("proxy.example", 1080, "name", "").valid)
        assertFalse(ProxySettings("proxy.example", 1080, "", "dummy").valid)
        assertTrue(ProxySettings("proxy.example", 1080, "name", "dummy").valid)
        assertFalse(ProxySettings("proxy.example", 1080, "name", "dummy").toString().contains("dummy"))
    }

    @Test fun webAndTrackerPolicyFailClosedBeforeInitialization() {
        assertNotNull(WebGate.reason())
        assertFalse(WebProxy.allowed())
        assertTrue(runCatching { WebGate.network(WebGate.epoch) }.isFailure)
        Prefs.setI("vpnMode", 2)
        Prefs.setB("vpnUser", true)
        VpnGuard.update(context)
        VpnGuard.carryOn()
        VpnGuard.noVpnAnyMore()
        assertTrue(VpnGuard.holding.value)
        assertTrue(Prefs.vpnUser)
        assertTrue(VpnGuard.blocking())
        assertNotNull(WebGate.reason())
    }
}
