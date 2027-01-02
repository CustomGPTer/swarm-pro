// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Intent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uk.jj.swarm.play.PlayerActivity
import uk.jj.swarm.play.SeqReader
import uk.jj.swarm.secure.*
import uk.jj.swarm.ui.VaultScreens
import java.io.File
import java.io.IOException
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 1.9.9: no copy of a key outlives its job, and nothing from the vault stays loaded behind the lock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Memory199Test {
    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun everyCopyOfAKeyIsWiped() {
        val mine = ByteArray(32) { (it + 1).toByte() }
        val k = WipeableKey(mine)
        val a = k.encoded; val b = k.encoded
        assertArrayEquals(mine, a); assertArrayEquals(mine, b); assertNotSame(a, b)
        k.close()
        assertTrue(a.all { it == 0.toByte() }); assertTrue(b.all { it == 0.toByte() })
        assertArrayEquals("the caller's own key is the caller's to wipe", ByteArray(32) { (it + 1).toByte() }, mine)
        // A wiped key must never be used: that would encrypt with a blank one.
        assertThrows(IllegalStateException::class.java) { k.encoded }
        assertThrows(Exception::class.java) { Cipher.getInstance("AES/GCM/NoPadding").init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, ByteArray(12))) }
        k.close()
        assertThrows(java.io.NotSerializableException::class.java) { java.io.ObjectOutputStream(java.io.ByteArrayOutputStream()).writeObject(WipeableKey(mine)) }
    }

    @Test fun whatWasSealedBeforeStillOpensAndTheOtherWayRound() {
        val key = Crypto.random(32); val text = "the same as ever".toByteArray(); val iv = Crypto.random(12)
        val old = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)); updateAAD("x".toByteArray()); iv + doFinal(text) }
        assertArrayEquals(text, Crypto.gcmDecrypt(old, key, "x"))
        val new = Crypto.gcmEncrypt(text, key, "x")
        assertArrayEquals(text, Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, new.copyOfRange(0, 12))); updateAAD("x".toByteArray()); doFinal(new.copyOfRange(12, new.size)) })
        assertFalse("each job has its own nonce", new.copyOfRange(0, 12).contentEquals(Crypto.gcmEncrypt(text, key, "x").copyOfRange(0, 12)))
        for (bad in listOf<() -> Unit>({ Crypto.gcmDecrypt(new, key, "y") }, { Crypto.gcmDecrypt(new, Crypto.random(32), "x") }, { Crypto.gcmDecrypt(new.clone().also { it[20] = (it[20] + 1).toByte() }, key, "x") }))
            assertThrows(javax.crypto.AEADBadTagException::class.java) { bad() }
        // Many at once: one job's wiped key never touches another's.
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        val all = (0 until 400).map { n -> pool.submit<Boolean> { val k2 = if (n % 2 == 0) key else Crypto.random(32); val d = Crypto.random(1000 + n); Crypto.gcmDecrypt(Crypto.gcmEncrypt(d, k2, "$n"), k2, "$n").contentEquals(d) } }
        assertTrue(all.all { it.get() }); pool.shutdown()
        assertTrue("the caller's key is untouched", key.any { it != 0.toByte() })
    }

    @Test fun aClosedReaderForgetsWhatItWasReading() {
        val r = SeqReader(10) { throw IOException("not reached") }
        val f = SeqReader::class.java.getDeclaredField("source").apply { isAccessible = true }
        assertNotNull(f.get(r)); r.close(); assertNull(f.get(r)); r.close()
        assertThrows(IOException::class.java) { r.read(0, ByteArray(4), 4) }
    }

    @Test fun aVaultVideosNameIsNotGivenToAndroid() {
        val item = Vault.Item("0a1b2c3d-0000-4000-8000-000000000000", "Very private name.mp4", 5, 0, "Private torrent")
        PlayerActivity.startVault(ctx, item)
        val i = shadowOf(ctx).nextStartedActivity
        assertEquals("vault:" + item.id, i.getStringExtra("path"))
        assertFalse(i.toUri(Intent.URI_INTENT_SCHEME).contains("private", true))
        assertEquals(setOf("path"), i.extras!!.keySet())
    }
}

/** The same with the real app on screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VaultBehindLock199Test {
    companion object { @BeforeClass @JvmStatic fun native() { NativeLib.load(); MainActivity.openingOff = true } }
    private val tmp: File = Files.createTempDirectory("swarmlock").toFile()
    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()
    private val setup = object : ExternalResource() {
        override fun before() {
            NativeLib.load()
            uk.jj.swarm.ui.Pictures.work = Dispatchers.Main
            Prefs.init(ctx); AppLock.init(ctx)
            Prefs.setS("baseDir", File(tmp, "Download/Swarm").absolutePath); Prefs.setB("wifiOnly", false)
            Prefs.setI("minFreeMb", 0); Prefs.setB("onboarded", true); Prefs.setB("sealNoticeSeen", true); VaultScreens.seen = false
            Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
            AppLock.turnOn("8642"); Vault.wipe(ctx)
            File(tmp, "in/Holiday film.mp4").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(9000) { it.toByte() }) }.let { Vault.add(ctx, it, "") }
        }
    }
    private val rule = createAndroidComposeRule<MainActivity>()
    @get:Rule val chain: RuleChain = RuleChain.outerRule(setup).around(rule)
    private fun see(text: String) = rule.waitUntil(15_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    private fun shows(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    private fun hide() { rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED) }
    private fun back() { rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED) }
    private fun lock() = rule.activityRule.scenario.onActivity { AppLock.lock() }

    private fun idle(until: () -> Boolean) { val end = System.currentTimeMillis() + 40_000; while (!until() && System.currentTimeMillis() < end) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(50) } }

    @Test fun namesAreBlankedBehindTheLockAndComeBackWithTheVault() {
        Ui.go.value = "vault"; see("Holiday film.mp4")
        val held = Vault.list(ctx).single(); assertEquals("Holiday film.mp4", held.name)
        val blanked = MemoryCare.blanked
        hide(); lock(); assertFalse(Keyring.unlocked)
        idle { held.name.isEmpty() }
        assertEquals("", held.name); assertEquals("", held.torrent); assertEquals("", held.folder); assertEquals("", held.hash)
        assertEquals("what isn't private is left", 9000L, held.size)
        idle { MemoryCare.blanked > blanked }; assertTrue("free memory blanked once the vault had been used", MemoryCare.blanked > blanked)
        back(); see("Swarm Pro is locked"); assertFalse(shows("Holiday film"))
        // Opens again in the usual way, at the home screen, with the vault as it was.
        assertTrue(AppLock.tryPin("8642") is Keyring.Result.Ok)
        see("Torrents"); Ui.go.value = "vault"; see("Holiday film.mp4")
        val fresh = Vault.list(ctx).single(); val passes = MemoryCare.passes
        Thread.sleep(4_000); idle { true }
        assertEquals("nothing runs while it is open", passes, MemoryCare.passes)
        assertEquals("Holiday film.mp4", fresh.name); assertTrue(shows("Holiday film.mp4"))
    }

    private fun screen(): MainActivity { var a: MainActivity? = null; rule.activityRule.scenario.onActivity { a = it }; return a!! }

    @Test fun theScreenIsMadeAgainOnceTheVaultHasBeenShown() {
        Ui.go.value = "vault"; see("Holiday film.mp4"); assertTrue(VaultScreens.seen)
        val first = screen()
        rule.activityRule.scenario.onActivity { it.letGoOfVault() }; idle { true }; assertSame("never while it is on screen", first, screen())
        hide(); rule.activityRule.scenario.onActivity { it.letGoOfVault() }; idle { true }; assertSame("never while unlocked", first, screen())
        lock(); idle { screen() !== first }
        assertNotSame("made again by the lock itself", first, screen()); assertTrue(first.isDestroyed); assertFalse(VaultScreens.seen)
        back(); see("Swarm Pro is locked"); assertFalse(shows("Holiday film")); assertTrue(AppLock.locked.value)
        assertTrue(AppLock.tryPin("8642") is Keyring.Result.Ok)
        see("Torrents"); Ui.go.value = "vault"; see("Holiday film.mp4")
    }

    @Test fun otherScreensAreLeftAlone() {
        see("Torrents"); assertFalse(VaultScreens.seen); val first = screen(); val before = MemoryCare.passes
        hide(); lock(); idle { MemoryCare.passes >= before + 2 }; assertSame(first, screen())
        back(); see("Swarm Pro is locked")
    }

    /** A screen made again is given the same link. It must have been emptied the first time, or it would be offered twice. */
    @Test fun aLinkOpenedBeforeIsNotOfferedAgain() {
        val link = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("magnet:?xt=urn:btih:d1b948732aa2768941a4075dce284a19382f038f"))
        val shared = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "magnet:?xt=urn:btih:d1b948732aa2768941a4075dce284a19382f038f")
        val note = Intent(Intent.ACTION_MAIN).putExtra("openHash", "d1b948732aa2768941a4075dce284a19382f038f")
        rule.activityRule.scenario.onActivity { a ->
            val handle = MainActivity::class.java.getDeclaredMethod("handle", Intent::class.java).apply { isAccessible = true }
            for (i in listOf(link, shared)) { handle.invoke(a, i); assertNotNull(Ui.incoming.value); Ui.incoming.value = null; handle.invoke(a, i); assertNull(Ui.incoming.value) }
            handle.invoke(a, note); assertNotNull(Ui.openHash.value); Ui.openHash.value = null; handle.invoke(a, note); assertNull(Ui.openHash.value)
        }
    }

    @Test fun namesReadAfterOpeningAgainAreNeverBlanked() {
        val old = Vault.list(ctx).single(); val then = Keyring.epoch + 1
        hide(); lock(); back(); assertTrue(AppLock.tryPin("8642") is Keyring.Result.Ok)
        val fresh = Vault.list(ctx).single()
        Vault.forgetNames(then)          // a clean-up that started before the unlock and finishes after it
        assertEquals("", old.name); assertEquals("Holiday film.mp4", fresh.name)
    }

    @Test fun aJobThatIsStillFinishingKeepsItsNames() {
        val held = Vault.list(ctx).single(); val finish = CompletableDeferred<Unit>(); var saw = ""
        val job = CoroutineScope(Dispatchers.Default).launch { uk.jj.swarm.ui.VaultJobs.during { finish.await(); saw = held.name } }
        rule.waitUntil(5_000) { uk.jj.swarm.ui.VaultJobs.running }
        val before = MemoryCare.passes; hide(); lock(); idle { MemoryCare.passes >= before + 2 }
        assertEquals("left until the job is done", "Holiday film.mp4", held.name)
        finish.complete(Unit); rule.waitUntil(5_000) { job.isCompleted }
        assertEquals("Holiday film.mp4", saw); assertFalse(uk.jj.swarm.ui.VaultJobs.running)
        idle { held.name.isEmpty() }; assertEquals("and blanked soon after", "", held.name)
    }
}
