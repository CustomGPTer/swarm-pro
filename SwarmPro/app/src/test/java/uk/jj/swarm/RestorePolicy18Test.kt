// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.secure.BackupEnvelope

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RestorePolicy18Test {
    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()
    @Test fun legacyCannotChangeProtectionOrStartWork() {
        Prefs.init(ctx)
        Prefs.setI("vpnMode", 2)
        assertTrue(Prefs.saveProxy(true, "original.example", "1080", "name", "dummy"))
        val json = """{"app":"Swarm Pro","version":1,"settings":{"proxyOn":false,"proxyHost":"other.example",
          "vpnMode":1,"stopped18":true,"theme":"invalid","seedRatio":2,"crawlMode":3,"lockOn":true},
          "sources":[{"type":"site","url":"https://provider.example/","name":"Old","enabled":true},
                     {"type":"site","url":"http://provider.example/","name":"Plain"}],
          "feeds":[{"name":"Feed","url":"https://feeds.example/"}],
          "torrents":["magnet:?xt=urn:btih:1234567890123456789012345678901234567890"]}"""
        assertTrue(Actions.importJson(ctx,json,true).startsWith("Imported. 0 torrents"))
        assertEquals(2, Prefs.vpnMode)
        assertEquals(0, Prefs.crawlMode)
        assertEquals(0, Prefs.getI("theme", 0))
        assertEquals(2f, Prefs.seedRatio, 0f)
        assertFalse(Prefs.lockOn)
        assertFalse(Prefs.getB("stopped18",false))
        assertTrue(Prefs.proxyOn)
        assertEquals("original.example", Prefs.proxyHost)
        assertEquals("dummy", Prefs.proxyPass)
        assertFalse(Db.get(ctx).sources().single().enabled)
        assertTrue(Db.get(ctx).feeds().isEmpty())
        assertTrue(Db.get(ctx).torrents().isEmpty())
    }
    @Test fun disabledSourcesStayDisabledOnRestore() {
        Prefs.init(ctx)
        val json = """{"app":"Swarm Pro","version":2,"sources":[
        {"type":"site","url":"https://provider.example/","name":"Disabled","enabled":false},
        {"type":"site","url":"https://optin.example/","name":"Enabled","enabled":true}]}"""
        assertTrue(Actions.importJson(ctx,json).startsWith("Imported."))
        assertTrue(Actions.importJson(ctx,json).startsWith("Imported."))
        val rows = Db.get(ctx).sources().associate { it.name to it.enabled }
        assertEquals(mapOf("Disabled" to false, "Enabled" to true), rows)
    }
    @Test fun endpointChangesClearExistingPassword() {
        Prefs.init(ctx)
        for (key in listOf("proxyUser","proxyPort","proxyHost")) {
            assertTrue(Prefs.saveProxy(true, "original.example", "1080", "name", "dummy"))
            Prefs.setS(key, "other")
            assertEquals("", Prefs.proxyPass)
        }
    }
    @Test fun portableBackupRequiresCorrectPasswordAndCompleteInput() {
        val input = "sample-private-record-🎵".toByteArray()
        val password = "a distinct test password".toCharArray()
        val encrypted = BackupEnvelope.seal(input, password)
        assertFalse(encrypted.decodeToString().contains("sample-private-record"))
        assertArrayEquals(input, BackupEnvelope.open(encrypted, password))
        assertTrue(runCatching { BackupEnvelope.open(encrypted, "incorrect password".toCharArray()) }.isFailure)
        assertTrue(runCatching { BackupEnvelope.open(encrypted.copyOf(16), password) }.isFailure)
    }
}
