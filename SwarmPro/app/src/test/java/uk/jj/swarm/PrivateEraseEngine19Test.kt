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
import uk.jj.swarm.secure.*
import java.io.File
import java.nio.file.Files

/** Requires the desktop engine library. All input is synthetic and stays local. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrivateEraseEngine19Test {
    @Test fun retryFinishesEveryPrivateStoreBeforePublishingSuccess() {
        NativeLib.load()
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        Prefs.init(ctx)
        PrivateDisk.init(ctx)
        AppLock.init(ctx)
        Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
        AppLock.turnOn("548291")
        assertTrue(Prefs.saveProxy(true, "test.example", "1080", "demo", "demo"))
        assertTrue(Prefs.setBChecked("vpnBind", true))
        val db = Db.get(ctx)
        db.addHistory("sample")
        db.addFeed("feed", "https://feed.example", "", false)
        db.addWatch("example")
        db.addSource("site", "source", "https://test.example", "demo")
        db.markDownloaded("a".repeat(40), "example")
        assertTrue(db.store.flush())
        val plain = File(Store.privateRoot(ctx), "old.txt").apply { writeText("test") }
        val partial = File(Store.privateRoot(ctx), "new.bin")
        PrivateDisk.encrypt("partial".byteInputStream(), partial)
        Vault.add(ctx, plain)
        val web = File(ctx.dataDir, "app_webview/Default/Cookies").apply { parentFile!!.mkdirs(); writeText("test") }
        val health = File(ctx.filesDir, "source-health.json").apply { writeText("test") }
        val unrelated = Files.createTempFile("swarm-public", ".txt").toFile().apply { writeText("keep") }
        try {
            SecurePrefs.beginErasure(ctx)
            AppLock.eraseAll(coldStart = true)
            assertFalse(SecurePrefs.recoveryRequired)
            assertFalse(SecurePrefs.erasurePending(ctx))
            assertTrue(SecurePrefs.postEraseReview.value)
            assertTrue(SecurePrefs.networkBlocked)
            assertFalse(Prefs.lockOn || Keyring.configured || Keyring.unlocked || SealBox.ready(ctx))
            assertTrue(Vault.root(ctx).listFiles().orEmpty().isEmpty())
            assertFalse(File(ctx.filesDir, "secure/pieces19").exists())
            for (f in listOf(plain, partial, web, health)) assertFalse(f.exists())
            assertEquals("keep", unrelated.readText())
            assertTrue(db.history().isEmpty() && db.feeds().isEmpty() && db.watches().isEmpty() && db.sources().isEmpty())
            assertNull(db.downloadedBefore("a".repeat(40)))
            assertTrue(Prefs.proxyOn && Prefs.vpnBind)
            assertEquals("", Prefs.proxyPass)
            assertTrue(SecurePrefs.completeReview())
            assertTrue(Prefs.lockSetupRequired)
            assertFalse(Prefs.onboarded)
        } finally { unrelated.delete() }
    }
}
