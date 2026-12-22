// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import uk.jj.swarm.check.Analyzer
import uk.jj.swarm.check.ScenarioId
import uk.jj.swarm.check.StrengthMeter
import uk.jj.swarm.secure.Argon2
import uk.jj.swarm.secure.Crypto
import uk.jj.swarm.secure.DataKey
import uk.jj.swarm.secure.Guard
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.PrivateStore
import uk.jj.swarm.secure.SealBox
import uk.jj.swarm.secure.Vault
import java.io.File

/**
 * Swarm Pro 1.4: the wrong-PIN record can't be deleted away, the fingerprint step, a chip that can't seal is reported
 * and retried, downloads sealed while locked, history kept under the PIN, and the strength meter.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Release14Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Application>()
    private fun head(): String = String(File(ctx.filesDir, "secure/identity").readBytes().copyOfRange(0, 8))
    private fun guardFile() = File(ctx.filesDir, "secure/guard")
    private fun contains(hay: ByteArray, needle: String): Boolean { val n = needle.toByteArray(); outer@ for (i in 0..hay.size - n.size) { for (j in n.indices) if (hay[i + j] != n[j]) continue@outer; return true }; return false }
    private val longest = Guard.waitFor(Guard.ERASE_AFTER)

    @Before fun setUp() {
        Crypto.testChipBroken = false
        Prefs.init(ctx); AppLock.init(ctx)
        Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
    }
    @After fun tearDown() { Crypto.testChipBroken = false; try { Keyring.destroy() } catch (e: Throwable) { } }

    @Test fun aNewLockExpectsItsWrongPinRecordAndDeletingItGivesTheLongestWait() {
        Keyring.create("2580")
        assertEquals("SWPIDS02", head()); assertTrue(Keyring.chipBound); assertTrue(guardFile().isFile)
        Keyring.lockNow()
        assertTrue(Keyring.unlock("1111") is Keyring.Result.Wrong); assertEquals(1, Keyring.guard.failures)
        assertTrue(guardFile().delete())
        assertEquals(longest, Keyring.guard.remaining()); assertEquals(Guard.ERASE_AFTER - 1, Keyring.guard.failures)
        assertTrue(Keyring.unlock("2580") is Keyring.Result.Wait); assertFalse(Keyring.unlocked)
    }

    @Test fun aLockFromAnEarlierVersionStillOpensWithNoRecordAndIsThenBroughtUpToDate() {
        // Build what 1.2 and 1.3 stored: the password-only record inside the earlier seal, and no wrong-PIN record yet.
        Keyring.create("2580")
        Keyring.lockNow()
        val id = File(ctx.filesDir, "secure/identity")
        val testSeal = Crypto.seal(ctx, "swarmpro-lock-v1")
        val oldRecord = testSeal.openBound(id.readBytes().drop(8).toByteArray(), "swarmpro-identity-v2")
        id.writeBytes("SWPIDS01".toByteArray() + testSeal.seal(oldRecord))
        guardFile().delete()
        assertEquals(0L, Keyring.guard.remaining())
        assertTrue(Keyring.unlock("2580") is Keyring.Result.Ok)
        assertEquals("SWPIDS02", head()); assertTrue(guardFile().isFile)
        Keyring.lockNow(); assertTrue(Keyring.unlock("2580") is Keyring.Result.Ok)
        // The current form can't be relabelled as the earlier one to get the old behaviour back.
        Keyring.lockNow(); val b = id.readBytes(); id.writeBytes("SWPIDS01".toByteArray() + b.copyOfRange(8, b.size)); guardFile().delete()
        assertFalse(Keyring.unlock("2580") is Keyring.Result.Ok); assertFalse(Keyring.unlocked)
    }

    @Test fun unavailableKeystoreNeverCreatesAnUnsealedIdentityOrGeneralDataKey() {
        Crypto.testChipBroken = true
        assertFalse(Keyring.chipWorks())
        assertTrue(runCatching { Keyring.create("correct horse") }.isFailure)
        assertFalse(Keyring.configured)
        val keyFile = File(ctx.filesDir, "secure/data.key")
        val original = keyFile.readBytes()
        val old = DataKey.get(ctx).clone()
        try {
            // A 1.4 device whose Keystore could not be used kept its original data key
            // in a version-zero record. An unavailable Keystore must preserve it for retry.
            val legacy = "SWPDK000".toByteArray() + old
            keyFile.writeBytes(legacy)
            DataKey.reset()
            assertTrue(runCatching { DataKey.get(ctx) }.isFailure)
            assertArrayEquals(legacy, keyFile.readBytes())
            Crypto.testChipBroken = false
            assertArrayEquals(old, DataKey.get(ctx))
            assertTrue(DataKey.chipBacked)
            assertEquals("SWPDK001", String(keyFile.readBytes().copyOfRange(0, 8)))
        } finally {
            Crypto.testChipBroken = false
            keyFile.writeBytes(original)
            DataKey.reset()
            old.fill(0)
        }
    }

    @Test fun theFingerprintStepNeedsItsKeyBeforeAnyPinIsTried() {
        Keyring.create("2580")
        val vaultKey = Keyring.key()
        val layer = Crypto.random(32); val wrapped = Crypto.random(60)
        Keyring.enablePresence(wrapped, layer)
        assertEquals("SWPIDP01", head()); assertTrue(Keyring.presenceRequired); assertTrue(AppLock.presenceOn); assertArrayEquals(wrapped, Keyring.presenceWrapped())
        Keyring.changePin("8642"); assertEquals("SWPIDP01", head()); assertArrayEquals(wrapped, Keyring.presenceWrapped())
        assertTrue(Keyring.verify("8642") is Keyring.Result.Ok)          // confirming it's you while unlocked needs no second prompt
        Keyring.lockNow()
        assertTrue(Keyring.unlock("8642") is Keyring.Result.NeedPresence); assertEquals(0, Keyring.guard.failures); assertFalse(Keyring.unlocked)
        assertTrue(AppLock.tryPin("8642") is Keyring.Result.NeedPresence)
        assertFalse(Keyring.unlockWith(vaultKey.clone()))                  // fingerprint-only unlock is off with the step on
        assertTrue(Keyring.unlock("1111", layer.clone()) is Keyring.Result.Wrong); assertEquals(1, Keyring.guard.failures)
        assertTrue(Keyring.unlock("8642", layer.clone()) is Keyring.Result.Ok); assertTrue(Keyring.unlocked); assertEquals(0, Keyring.guard.failures)
        assertArrayEquals(vaultKey, Keyring.key())
        Keyring.disablePresence(); assertEquals("SWPIDS02", head()); assertFalse(Keyring.presenceRequired)
        Keyring.lockNow(); assertTrue(Keyring.unlock("8642") is Keyring.Result.Ok)
    }

    @Test fun aDownloadSealedWhileLockedAppearsInTheVaultAtTheNextUnlock() {
        AppLock.turnOn("2580")
        assertTrue(SealBox.ready(ctx))                                       // made at the first unlock
        val f = File(ctx.filesDir, "Downloads/film.mkv").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(3 * 1024 * 1024 + 123) { (it * 31).toByte() }) }
        val want = f.readBytes()
        AppLock.lock(); assertFalse(Keyring.unlocked)
        val id = Vault.addBoxed(ctx, f, "A film")
        assertEquals(1, Vault.count(ctx)); assertEquals(1, Vault.waiting(ctx))
        val body = File(Vault.root(ctx), "$id.data").readBytes(); val box = File(Vault.root(ctx), "$id.box").readBytes()
        assertFalse(contains(box, "film.mkv")); assertFalse(contains(box, "A film")); assertFalse(body.copyOfRange(4, 64).contentEquals(want.copyOfRange(0, 60)))
        try { Vault.list(ctx); fail("the vault can't be listed while locked") } catch (e: IllegalStateException) { }
        try { SealBox.open(ctx, Crypto.random(32), box, id); fail("only the vault key opens it") } catch (e: Exception) { }
        assertTrue(AppLock.tryPin("2580") is Keyring.Result.Ok)
        assertEquals(0, Vault.waiting(ctx))
        val item = Vault.list(ctx).single()
        assertEquals("film.mkv", item.name); assertEquals("A film", item.torrent); assertEquals(want.size.toLong(), item.size); assertTrue(item.autoSealed)
        Vault.reader(ctx, item).use { r -> val out = ByteArray(want.size); var p = 0; while (p < out.size) { val n = r.read(p.toLong(), out, p, out.size - p); if (n <= 0) break; p += n }; assertArrayEquals(want, out) }
        val copy = Vault.export(ctx, item, File(ctx.filesDir, "out")); assertArrayEquals(want, copy.readBytes())
        // A file sealed by hand still works alongside, and the lock can't be turned off while the vault holds files.
        val g = File(ctx.filesDir, "Downloads/song.mp3").apply { writeBytes(ByteArray(5000) { 7 }) }
        Vault.add(ctx, g, ""); assertEquals(2, Vault.list(ctx).size); assertFalse(Vault.list(ctx).first { it.name == "song.mp3" }.autoSealed)
        assertFalse(AppLock.turnOff())
        Vault.list(ctx).forEach { assertTrue(Vault.remove(ctx, it)) }
        assertTrue(AppLock.turnOff()); assertFalse(SealBox.ready(ctx))
    }

    @Test fun historyPositionsAndTheDownloadedListGoUnderThePinAndComeBack() {
        val file = File(ctx.filesDir, "secure/t14-private.dat"); val lockedFile = File(ctx.filesDir, "secure/t14-private-locked.dat")
        fun main(): String = String(Crypto.gcmDecrypt(file.readBytes(), DataKey.get(ctx), "swarmpro-private-v1"))
        val s = PrivateStore(ctx, file)
        s.change { history["ubuntu iso"] = 5L; positions["/x/film.mkv"] = longArrayOf(7, 90); downloaded["aa11"] = "Film One" to 9L; torrents["h1"] = PrivateStore.Torrent("h1", "Linux", 1, false, false, false, true, true, "") }
        assertTrue(s.flush()); assertTrue(main().contains("ubuntu iso")); assertFalse(lockedFile.exists())
        // The lock is turned on: the three lists move to the file only the PIN opens; the torrent list stays where the downloader can read it.
        Keyring.create("2580"); s.unlockSection(); assertTrue(s.flush())
        assertTrue(lockedFile.isFile)
        val m = main(); assertFalse(m.contains("ubuntu iso")); assertFalse(m.contains("film.mkv")); assertFalse(m.contains("Film One")); assertTrue(m.contains("Linux"))
        assertFalse(contains(lockedFile.readBytes(), "ubuntu iso"))
        // Locking forgets them; something that finishes behind the lock is noted and kept.
        s.lockSection(); Keyring.lockNow()
        assertFalse(s.sectionOpen); assertTrue(s.read { history.isEmpty() && positions.isEmpty() && downloaded.isEmpty() })
        s.change { downloaded["bb22"] = "Film Two" to 11L }; assertTrue(s.flush()); assertTrue(main().contains("Film Two"))
        // A restart while locked reads only what was noted while locked.
        val again = PrivateStore(ctx, file)
        assertFalse(again.sectionOpen); assertEquals(setOf("bb22"), again.read { downloaded.keys.toSet() }); assertEquals(1, again.read { torrents.size })
        // Unlocking brings everything back together and takes the note out of the main file.
        assertTrue(Keyring.unlock("2580") is Keyring.Result.Ok); again.unlockSection(); assertTrue(again.flush())
        assertTrue(again.sectionOpen); assertEquals(setOf("aa11", "bb22"), again.read { downloaded.keys.toSet() }); assertEquals(5L, again.read { history["ubuntu iso"] })
        assertEquals(7L, again.read { positions["/x/film.mkv"]!![0] }); assertFalse(main().contains("Film Two"))
        // Turning the lock off puts them back in the main file and removes the PIN-protected one.
        again.leaveLockedMode(); Keyring.destroy(); again.finishLeaving()
        assertFalse(lockedFile.exists()); assertTrue(main().contains("ubuntu iso")); assertTrue(main().contains("Film Two"))
    }

    @Test fun autoSealIsOnByDefaultWithTheLockAndFollowsItsSetting() {
        assertEquals(AutoSeal.ON_FINISH, AutoSeal.mode); assertFalse(AutoSeal.active(ctx))          // no app lock yet
        AppLock.turnOn("2580"); assertTrue(AutoSeal.active(ctx))
        AppLock.lock(); assertTrue(AutoSeal.active(ctx))                                            // carries on while locked
        assertTrue(AutoSeal.due(completed = true, seedDone = false, mode = AutoSeal.ON_FINISH))
        assertFalse(AutoSeal.due(completed = false, seedDone = false, mode = AutoSeal.ON_FINISH))
        assertFalse(AutoSeal.due(completed = true, seedDone = false, mode = AutoSeal.AFTER_SEEDING))
        assertTrue(AutoSeal.due(completed = true, seedDone = true, mode = AutoSeal.AFTER_SEEDING))
        assertFalse(AutoSeal.due(completed = true, seedDone = true, mode = AutoSeal.OFF))
        Prefs.setI("autoSeal", AutoSeal.OFF); assertFalse(AutoSeal.active(ctx))
        Prefs.setI("autoSeal", AutoSeal.AFTER_SEEDING); assertTrue(AutoSeal.active(ctx))
        Prefs.setI("autoSeal", AutoSeal.ON_FINISH)
        assertTrue(AppLock.tryPin("2580") is Keyring.Result.Ok); assertTrue(AppLock.turnOff()); assertFalse(AutoSeal.active(ctx))
    }

    @Test fun theStrengthMeterRatesLikePasswordChecker() {
        val a = Analyzer(setOf("correct", "horse", "battery", "staple"), mapOf("password" to 1, "123456" to 2))
        val weak = a.analyse("password")!!; assertEquals(0, weak.score); assertNotNull(weak.leakedRank)
        val strong = a.analyse("v9#Lq2!xT7@pZr4&Wm8k")!!; assertEquals(4, strong.score)
        fun time(x: uk.jj.swarm.check.Analysis, id: ScenarioId) = x.outcomes.first { it.scenario.id == id }.fastest
        assertTrue(time(strong, ScenarioId.FILE) > time(weak, ScenarioId.FILE)); assertTrue(time(strong, ScenarioId.THIEF) > time(weak, ScenarioId.THIEF))
        assertTrue(a.analyse("2580")!!.isPin); assertNull(a.analyse(""))
        // The app's own lists load from its files and give a reading.
        val r = StrengthMeter.read(ctx, "123456")!!; assertEquals(0, r.score); assertTrue(r.onPhone.isNotBlank()); assertTrue(r.copiedFile.isNotBlank())
        assertTrue(StrengthMeter.read(ctx, "v9#Lq2!xT7@pZr4&Wm8k")!!.score >= 3); assertNull(StrengthMeter.read(ctx, ""))
    }
}
