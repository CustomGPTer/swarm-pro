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
import uk.jj.swarm.secure.*
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrivacyStorage18Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Application>()
    @Before fun init() {
        Prefs.init(ctx)
        AppLock.init(ctx)
        Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
    }

    @Test fun backgroundTimeoutIncludesSleepAndHonoursTheBoundary() {
        assertFalse(AppLock.expired(7_499L, 2_500L))
        assertTrue(AppLock.expired(7_500L, 2_500L))
        assertTrue(AppLock.expired(12_000_000L, 2_500L))
        assertFalse(AppLock.expired(12_000_000L, -1L))
    }

    @Test fun unreadableIdentityCountsNoAttemptsAndCannotErase() {
        AppLock.turnOn("5826")
        Keyring.guard.setErase(true)
        AppLock.lock()
        val id = File(ctx.filesDir, "secure/identity")
        val good = id.readBytes()
        id.writeBytes(good.copyOf(17))
        var erased = false
        repeat(12) {
            assertTrue(Keyring.unlock("5826") { erased = true } is Keyring.Result.Unavailable)
            assertTrue(Keyring.verify("5826") { erased = true } is Keyring.Result.Unavailable)
        }
        assertEquals(0, Keyring.guard.failures)
        assertFalse(erased)
        id.writeBytes(good)
        assertTrue(AppLock.tryPin("5826") is Keyring.Result.Ok)
    }

    @Test fun newIdentityCannotReplaceAnExistingVault() {
        AppLock.turnOn("5846")
        val before = File(ctx.filesDir, "secure/identity").readBytes()
        assertTrue(runCatching { Keyring.create("2995") }.isFailure)
        assertArrayEquals(before, File(ctx.filesDir, "secure/identity").readBytes())
    }

    @Test fun corruptedSettingsArePreservedAndWorkRemainsBlocked() {
        val f = File(ctx.filesDir, "secure/swarm.settings")
        val damaged = byteArrayOf(7, 99, 1)
        f.writeBytes(damaged)
        val p = SecurePrefs.open(ctx, "swarm")
        assertTrue(SecurePrefs.recoveryRequired)
        assertTrue(SecurePrefs.networkBlocked)
        assertFalse(p.edit().putInt("vpnMode", 1).commit())
        assertFalse(Prefs.setBChecked("vpnBind", false))
        assertFalse(SecurePrefs.persist { putInt("vpnMode", 1) })
        assertSame(p, SecurePrefs.open(ctx, "swarm"))
        assertTrue(SecurePrefs.networkBlocked)
        assertArrayEquals(damaged, f.readBytes())
    }

    @Test fun postEraseNetworkReviewSurvivesRestartAndCredentialsAreCleared() {
        assertTrue(SecurePrefs.persist {
            putString("proxyPass", "test-only")
            putBoolean("vpnBind", true)
            putInt("vpnMode", 2)
        })
        SecurePrefs.beginErasure(ctx)
        assertTrue(SecurePrefs.networkBlocked)
        assertFalse(SecurePrefs.completeReview())
        SecurePrefs.finishErasure(ctx)
        val saved = SecurePrefs.open(ctx, "swarm")
        assertTrue(SecurePrefs.networkBlocked)
        assertFalse(saved.contains("proxyPass"))
        assertEquals(2, saved.getInt("vpnMode", 0))
        assertTrue(saved.getBoolean("vpnBind", false))
        assertTrue(Prefs.vpnBind)
        assertEquals(2, Prefs.vpnMode)
        assertTrue(SecurePrefs.completeReview())
        assertFalse(SecurePrefs.networkBlocked)
    }

    @Test fun sameNameSharesHaveDifferentUrisAndNeverCreateCacheCopies() {
        AppLock.turnOn("8950")
        val original = File(ctx.filesDir, "test.txt").apply { writeText("test data") }
        val item = Vault.add(ctx, original)
        val first = ExpiringShareProvider.mint(ctx, item)
        val second = ExpiringShareProvider.mint(ctx, item)
        assertNotEquals(first, second)
        assertTrue(Prefs.lockOn)
        assertNotNull(ExpiringShareProvider().getType(first))
        assertNotNull(ExpiringShareProvider().getType(second))
        assertFalse(first.toString().contains("test.txt"))
        assertTrue(File(ctx.cacheDir, "share").listFiles().isNullOrEmpty())
        assertFalse(Vault.Item::class.java.declaredFields.any { it.type == ByteArray::class.java })
        AppLock.lock()
        assertNull(ExpiringShareProvider().getType(first))
        assertTrue(AppLock.tryPin("8950") is Keyring.Result.Ok)
        assertNull(ExpiringShareProvider().getType(second))
    }
}
