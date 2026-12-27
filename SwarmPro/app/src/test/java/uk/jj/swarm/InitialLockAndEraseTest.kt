// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.BackgroundTransfers
import uk.jj.swarm.secure.*
import java.io.File

/** Native integration fixtures with pre-existing users who elected not to use App lock. */
internal fun prepareExistingInstall(ctx: Context) {
    check(ctx.getSharedPreferences("swarm", Context.MODE_PRIVATE).edit()
        .putBoolean("onboarded", true).putBoolean("lockOn", false).commit())
    Prefs.init(ctx)
    AppLock.init(ctx)
    check(Prefs.onboarded && !Prefs.lockOn && !Prefs.lockSetupRequired)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class InitialLockAndEraseTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()

    private fun fresh() {
        Prefs.init(ctx)
        AppLock.init(ctx)
        Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
        assertTrue(Prefs.lockSetupRequired)
    }

    @Test fun newInstallCannotSkipSetupByReopeningOrImportingSettings() {
        fresh()
        Prefs.importAll(mapOf("initialLockComplete" to true, "initialLockRequired" to false, "lockOn" to true))
        assertTrue(Prefs.setBChecked("onboarded", true))
        SecurePrefs.open(ctx, "swarm")
        assertTrue(Prefs.lockSetupRequired)
        assertFalse(Prefs.onboarded)
        assertFalse(BackgroundTransfers.allowed())
        assertFalse(AppLock.eraseConfirmed(Keyring.epoch, false))
        AppLock.turnOn("846519")
        assertTrue(Prefs.lockOn && Keyring.configured)
        assertFalse(Prefs.lockSetupRequired)
        assertTrue(Prefs.onboarded)
        assertTrue(AppLock.turnOff())
        SecurePrefs.open(ctx, "swarm")
        assertFalse(Prefs.lockSetupRequired)
        assertFalse(Prefs.lockOn)
        assertTrue(Prefs.onboarded)
    }

    @Test fun oldUserKeepsTheirLockButPublicDownloadPreferenceIsIgnored() {
        prepareExistingInstall(ctx)
        assertTrue(Prefs.setBChecked("privateDownloads", false))
        SecurePrefs.open(ctx, "swarm")
        assertFalse(Prefs.lockSetupRequired)
        assertTrue(Prefs.privateDownloads)
        assertTrue(Prefs.onboarded)
        assertFalse(Prefs.lockOn)
    }

    @Test fun interruptedSetupKeepsTheCreatedIdentityAndNeedsTheOriginalCredential() {
        fresh()
        assertTrue(SecurePrefs.persist {
            putBoolean("startingLock", true)
            putString("lockType", "pin")
            putInt("lockLen", 6)
        })
        Keyring.create("682903")
        Keyring.lockNow()
        SecurePrefs.open(ctx, "swarm")
        assertFalse(SecurePrefs.recoveryRequired)
        assertTrue(Prefs.lockOn)
        assertFalse(Prefs.lockSetupRequired)
        assertEquals(6, Prefs.getI("lockLen", 0))
        assertTrue(Keyring.unlock("682903") is Keyring.Result.Ok)
        assertFalse(Prefs.onboarded)
    }

    @Test fun invalidPinAndFailedKeyCreationLeaveSetupRequired() {
        fresh()
        for (bad in listOf("", "123", "1abc", "１２３４")) assertTrue(runCatching { AppLock.turnOn(bad) }.isFailure)
        Crypto.testChipBroken = true
        try { assertTrue(runCatching { AppLock.turnOn("481903") }.isFailure) }
        finally { Crypto.testChipBroken = false }
        assertFalse(Prefs.lockOn)
        assertFalse(Keyring.configured)
        assertTrue(Prefs.lockSetupRequired)
        assertFalse(Prefs.onboarded)
    }

    @Test fun confirmationIsExactAndDoesNotSurviveLockOrCredentialChange() {
        fresh()
        assertTrue(validEraseText("ERASE"))
        for (s in listOf("", "erase", "ERASE ", "ERAS", "ERASED")) assertFalse(validEraseText(s))
        AppLock.turnOn("673902")
        val previous = Keyring.epoch
        assertFalse(AppLock.eraseConfirmed(previous, false))
        AppLock.lock()
        assertFalse(AppLock.eraseConfirmed(previous, true))
        assertTrue(AppLock.tryPin("673902") is Keyring.Result.Ok)
        assertFalse(AppLock.eraseConfirmed(previous, true))
        assertFalse(SecurePrefs.inErasure)
    }

    @Test fun stagedEraseBlocksLateWritesAndKeepsNetworkRestrictions() {
        fresh()
        Prefs.saveProxy(true, "source.example", "1080", "test", "test")
        assertTrue(SecurePrefs.persist {
            putBoolean("onboarded", true)
            putBoolean("initialLockComplete", true)
            putBoolean("vpnBind", true)
            putInt("vpnMode", 2)
        })
        val late = SecurePrefs.open(ctx, "swarm").edit().putString("proxyPass", "late")
        assertTrue(SecurePrefs.reserveErasure())
        assertFalse(SecurePrefs.reserveErasure())
        SecurePrefs.beginErasure(ctx)
        assertFalse(late.commit())
        SecurePrefs.finishErasure(ctx, browserPending = true)
        assertTrue(SecurePrefs.inErasure)
        assertTrue(SecurePrefs.erasurePending(ctx))
        assertFalse(SecurePrefs.completeReview())
        assertFalse(late.commit())
        SecurePrefs.finishErasure(ctx)
        assertFalse(SecurePrefs.inErasure)
        assertFalse(late.commit())
        assertTrue(SecurePrefs.completeReview())
        assertTrue(Prefs.lockSetupRequired)
        assertFalse(Prefs.onboarded)
        assertTrue(Prefs.vpnBind)
        assertTrue(Prefs.proxyOn)
        assertEquals("", Prefs.proxyPass)
        assertEquals(2, Prefs.vpnMode)
    }

    @Test fun browserCleanupChecksOnlyAppProfilesAndLeavesUnrelatedFilesAlone() {
        fresh()
        val web = File(ctx.dataDir, "app_webview/Default/Cookies").apply { parentFile!!.mkdirs(); writeText("test") }
        val cache = File(ctx.cacheDir, "WebView/Cache/page").apply { parentFile!!.mkdirs(); writeText("test") }
        val keep = File(ctx.filesDir, "other-file").apply { writeText("keep") }
        assertTrue(PrivateEraseCleanup.clearBrowser(ctx, coldStart = false))
        assertFalse(PrivateEraseCleanup.clearBrowser(ctx, coldStart = true))
        assertFalse(web.exists())
        assertFalse(cache.exists())
        assertEquals("keep", keep.readText())
    }
}
