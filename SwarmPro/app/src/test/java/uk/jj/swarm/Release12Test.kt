// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import uk.jj.swarm.secure.Argon2
import uk.jj.swarm.secure.Crypto
import uk.jj.swarm.secure.Guard
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.PrivateStore
import uk.jj.swarm.secure.SecureFiles
import uk.jj.swarm.secure.SecurePrefs
import uk.jj.swarm.secure.Vault
import java.io.File
import java.security.MessageDigest

/** Swarm Pro 1.2: the vault, the Argon2id app lock, encrypted history and settings, and private files kept inside. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Release12Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Application>()
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun contains(hay: ByteArray, needle: String): Boolean { val n = needle.toByteArray(); outer@ for (i in 0..hay.size - n.size) { for (j in n.indices) if (hay[i + j] != n[j]) continue@outer; return true }; return false }

    @Before fun setUp() {
        Prefs.init(ctx); AppLock.init(ctx)
        Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
    }

    @Test fun argon2idMatchesTheRfc9106TestVector() {
        val tag = Argon2.hash(ByteArray(32) { 1 }, ByteArray(16) { 2 }, Argon2.Params(32, 3, 4), 32, ByteArray(8) { 3 }, ByteArray(12) { 4 })
        assertEquals("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659", hex(tag))
    }

    @Test fun theRealArgon2SettingsRun() {
        Keyring.testKdf = null
        val t0 = System.currentTimeMillis()
        Keyring.create("2580")
        assertTrue(File(ctx.filesDir, "secure/identity").readBytes().size > 100)
        Keyring.lockNow()
        assertTrue(Keyring.unlock("2580") is Keyring.Result.Ok)
        println("Argon2id 64 MB x3, create + unlock: ${System.currentTimeMillis() - t0} ms")
        Keyring.destroy()
    }

    @Test fun wrongPinsWaitLongerAndSurviveARestart() {
        assertEquals(0L, Guard.waitFor(3)); assertEquals(30_000L, Guard.waitFor(4)); assertEquals(3 * 60 * 60_000L, Guard.waitFor(10))
        var clock = 1_000L; var boot = 1L
        val f = File(ctx.filesDir, "g-test")
        val g = Guard(f, { clock }, { boot })
        repeat(4) { g.failed() }
        assertEquals(30_000L, g.remaining())
        clock += 10_000; assertEquals(20_000L, g.remaining())
        boot = 2; clock = 5   // phone restarted: the wait starts again in full
        assertEquals(30_000L, Guard(f, { clock }, { boot }).remaining())
        g.succeeded(); assertEquals(0L, g.remaining())
    }

    @Test fun pinUnlocksTheVaultKeyAndIsNeverStored() {
        Keyring.create("314159")
        val id = File(ctx.filesDir, "secure/identity").readBytes()
        assertFalse(contains(id, "314159"))
        Keyring.lockNow(); assertFalse(Keyring.unlocked)
        try { Keyring.key(); fail("locked") } catch (e: IllegalStateException) { }
        assertTrue(Keyring.unlock("314158") is Keyring.Result.Wrong)
        assertTrue(Keyring.unlock("314159") is Keyring.Result.Ok)
        val k1 = Keyring.key()
        Keyring.changePin("2718"); Keyring.lockNow()
        assertTrue(Keyring.unlock("314159") is Keyring.Result.Wrong)
        assertTrue(Keyring.unlock("2718") is Keyring.Result.Ok)
        assertArrayEquals("changing the PIN keeps the same vault key", k1, Keyring.key())
        assertTrue(Keyring.verify("2718") is Keyring.Result.Ok); assertTrue(Keyring.verify("0000") is Keyring.Result.Wrong)
        Keyring.guard.succeeded()
        Keyring.destroy(); assertFalse(Keyring.configured)
    }

    @Test fun aPasswordWorksLikeAPinAndCanSwitch() {
        AppLock.turnOn("Correct horse 9!", true)
        assertTrue(AppLock.isPassword); assertEquals("password", AppLock.word); assertEquals(0, Prefs.getI("lockLen", -1))
        AppLock.lock()
        assertTrue(AppLock.tryPin("correct horse 9!") is Keyring.Result.Wrong)
        assertTrue(AppLock.tryPin("Correct horse 9!") is Keyring.Result.Ok)
        assertFalse(Prefs.all().values.any { it.toString().contains("horse") })
        assertTrue(AppLock.describe(Keyring.Result.Wrong(0)).contains("password"))
        // Switch to a PIN: same vault key, so a sealed file still opens.
        val item = Vault.add(ctx, File(ctx.filesDir, "p.mp4").apply { writeBytes(ByteArray(5000) { 3 }) })
        AppLock.changePin("135790", false)
        assertFalse(AppLock.isPassword); assertEquals(6, Prefs.getI("lockLen", 0))
        AppLock.lock(); assertTrue(AppLock.tryPin("Correct horse 9!") is Keyring.Result.Wrong); assertTrue(AppLock.tryPin("135790") is Keyring.Result.Ok)
        Vault.reader(ctx, item).use { r -> val b = ByteArray(4); assertEquals(4, r.read(10, b, 0, 4)); assertEquals(3.toByte(), b[0]) }
        assertTrue("lockType" in Actions.BACKUP_SKIP)
        Vault.wipe(ctx); assertTrue(AppLock.turnOff()); assertFalse(AppLock.isPassword)
    }

    @Test fun tenWrongPinsEraseWhenTurnedOn() {
        Keyring.create("1111"); Keyring.lockNow()
        Keyring.guard.setErase(true)
        var clock = 0L
        // Skip the waits: a fresh guard on the same file with a clock that has moved on.
        var erased = false
        repeat(10) {
            val g = Keyring.guard
            while (g.remaining() > 0) { Thread.sleep(1); if (g.remaining() > 1000) { File(ctx.filesDir, "secure/guard").let { f -> f.writeText(f.readText().replace(Regex("start=\\d+"), "start=-99999999999")) } } }
            val r = Keyring.unlock("2222") { erased = true }
            if (r is Keyring.Result.Erased) return@repeat
        }
        assertTrue(erased)
        Keyring.guard.setErase(false); Keyring.guard.succeeded(); Keyring.destroy()
        assertEquals(0L, clock)
    }

    @Test fun anOldSha256PinIsCheckedOnceThenReplaced() {
        // How 1.1.3 kept the PIN.
        val salt = "00112233445566778899aabbccddeeff"
        val h = MessageDigest.getInstance("SHA-256").digest(("$salt:4821").toByteArray()).joinToString("") { "%02x".format(it) }
        Keyring.destroy()
        Prefs.setS("lockSalt", salt); Prefs.setS("lockHash", h); Prefs.setB("lockOn", true); Prefs.setI("lockLen", 4)
        assertFalse(Keyring.configured)
        assertTrue(AppLock.tryPin("1234") is Keyring.Result.Wrong)
        Keyring.guard.succeeded()
        assertTrue(AppLock.tryPin("4821") is Keyring.Result.Ok)
        assertTrue(Keyring.configured); assertTrue(Keyring.unlocked)
        assertEquals("", Prefs.getS("lockHash", "")); assertEquals("", Prefs.getS("lockSalt", ""))
        AppLock.lock(); assertTrue(AppLock.tryPin("4821") is Keyring.Result.Ok)
        assertTrue(AppLock.turnOff())
    }

    @Test fun vaultSealsReadsAnywhereAndExports() {
        Keyring.create("8642"); Prefs.setB("lockOn", true)
        val dir = File(ctx.filesDir, "src").apply { mkdirs() }
        for (size in listOf(0, 1, 5000, Vault.BLOCK, Vault.BLOCK + 17, 3 * Vault.BLOCK - 1)) {
            val data = ByteArray(size) { (it * 31 + size).toByte() }
            val src = File(dir, "clip-$size.mp4").apply { writeBytes(data) }
            val item = Vault.add(ctx, src, "Some torrent")
            assertEquals(size.toLong(), item.size)
            val body = File(Vault.root(ctx), "${item.id}.data").readBytes()
            if (size >= 64) assertFalse("sealed body is not plain", contains(body, String(data.copyOfRange(0, 32), Charsets.ISO_8859_1)))
            assertNotNull(Vault.list(ctx).firstOrNull { it.id == item.id && it.name == src.name && it.torrent == "Some torrent" })
            // Random reads from anywhere.
            Vault.reader(ctx, item).use { r ->
                for (pos in listOf(0L, 1L, size / 2L, (size - 1).toLong().coerceAtLeast(0), Vault.BLOCK.toLong() - 3, Vault.BLOCK.toLong() + 5).filter { it in 0 until size }) {
                    val b = ByteArray(10); val n = r.read(pos, b, 0, 10)
                    assertTrue(n > 0); for (i in 0 until n) assertEquals(data[(pos + i).toInt()], b[i])
                }
                assertEquals(-1, r.read(size.toLong(), ByteArray(4), 0, 4))
            }
            val out = Vault.export(ctx, item, File(ctx.filesDir, "out"))
            assertArrayEquals(data, out.readBytes())
            assertTrue(Vault.remove(ctx, item)); assertNull(Vault.list(ctx).firstOrNull { it.id == item.id })
        }
        assertTrue(Vault.list(ctx).isEmpty())
        AppLock.turnOff()
    }

    @Test fun aTamperedSealedFileIsRefused() {
        Keyring.create("8642")
        val src = File(ctx.filesDir, "a.mkv").apply { writeBytes(ByteArray(300_000) { it.toByte() }) }
        val item = Vault.add(ctx, src)
        val f = File(Vault.root(ctx), "${item.id}.data")
        val b = f.readBytes(); b[200] = (b[200].toInt() xor 1).toByte(); f.writeBytes(b)
        try { Vault.reader(ctx, item).use { it.read(0, ByteArray(10), 0, 10) }; fail("tampering must be noticed") } catch (e: Exception) { }
        Vault.wipe(ctx); Keyring.destroy()
    }

    @Test fun lockingStopsSealedReadsAtOnce() {
        Keyring.create("8642")
        val item = Vault.add(ctx, File(ctx.filesDir, "b.mp4").apply { writeBytes(ByteArray(3 * Vault.BLOCK)) })
        val r = Vault.reader(ctx, item)
        assertTrue(r.read(0, ByteArray(10), 0, 10) > 0)
        Keyring.lockNow()
        try { r.read(Vault.BLOCK.toLong() * 2, ByteArray(10), 0, 10); fail("must stop once locked") } catch (e: java.io.IOException) { }
        r.close()
        try { Vault.list(ctx); fail("the vault can't be listed while locked") } catch (e: IllegalStateException) { }
        Vault.wipe(ctx); Keyring.destroy()
    }

    @Test fun theVaultCantBeLeftWithoutItsKey() {
        AppLock.turnOn("8642")
        Vault.add(ctx, File(ctx.filesDir, "c.mp4").apply { writeBytes(ByteArray(10)) })
        assertFalse("turning the lock off is refused while the vault holds files", AppLock.turnOff())
        assertTrue(Prefs.lockOn)
        Vault.wipe(ctx); assertTrue(AppLock.turnOff())
    }

    @Test fun sealingDeletesThePlainCopy() {
        AppLock.turnOn("8642")
        val f = File(Store.privateRoot(ctx), "Loose film.mkv").apply { writeBytes(ByteArray(70_000) { 7 }) }
        assertTrue(Store.isPrivate(ctx, f))
        assertNull(VaultActions.seal(ctx, f, null, -1))
        assertFalse(f.exists())
        val item = Vault.list(ctx).single()
        assertEquals("Loose film.mkv", item.name)
        Vault.wipe(ctx); AppLock.turnOff()
        assertTrue(VaultActions.seal(ctx, File(Store.privateRoot(ctx), "x.mkv"), null, -1)!!.contains("App lock"))
    }

    @Test fun privateFilesLiveInsideAndDontLeaveTheApp() {
        val root = Store.privateRoot(ctx)
        assertTrue("1.2 keeps private downloads in internal storage", root.absolutePath.startsWith(ctx.filesDir.absolutePath))
        val f = File(root, "Private.mp4").apply { writeBytes(ByteArray(10)) }
        assertTrue(Actions.refusePrivate(ctx, f))
        val old = File(Store.oldPrivateRoot(ctx), "Old.mp4").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(10)) }
        assertTrue("1.1.3's private folder still counts as private", Store.isPrivate(ctx, old))
        assertTrue(Store.privateRoots(ctx).any { it.absolutePath == old.parentFile!!.absolutePath })
        assertTrue(Actions.refusePrivate(ctx, File(ctx.cacheDir, "local-preview.mp4")))
        val pub = File(android.os.Environment.getExternalStorageDirectory(), "public.mp4").apply { writeBytes(ByteArray(10)) }
        assertFalse(Actions.refusePrivate(ctx, pub))
    }

    @Test fun historyIsKeptEncryptedAndOldTablesAreCopiedIn() {
        // A fresh database for this test, as on the first start after updating.
        Db::class.java.getDeclaredField("inst").apply { isAccessible = true }.set(null, null)
        val db = Db.get(ctx)
        // What 1.1.3 left in the database.
        val w = db.writableDatabase
        w.execSQL("INSERT INTO torrents(hash,name,added) VALUES('aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa','Secret Film 2026',5)")
        w.execSQL("INSERT INTO history(q,t) VALUES('secret search words',9)")
        w.execSQL("INSERT INTO positions(path,pos,dur) VALUES('/x/Secret Film.mkv',1234,99999)")
        w.execSQL("INSERT INTO watch(id,query) VALUES(4,'secret watch')")
        w.execSQL("INSERT INTO sources(id,type,name,url) VALUES(7,'site','Site','https://example.org/?q={query}')")
        File(ctx.filesDir, "downloaded.txt").writeText("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\t42\tOld Download\n")
        assertEquals("Secret Film 2026", db.torrents().single().name)
        assertEquals(listOf("secret search words"), db.history())
        assertEquals(1234L, db.position("/x/Secret Film.mkv"))
        assertEquals("secret watch", db.watches().single().query)
        assertEquals("Site", db.sources().single().name)
        assertEquals("Old Download", db.downloadedBefore("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")?.first)
        for (t in listOf("torrents", "history", "positions", "watch", "sources")) w.rawQuery("SELECT COUNT(*) FROM $t", null).use { it.moveToFirst(); assertEquals("$t emptied", 0, it.getInt(0)) }
        assertFalse(File(ctx.filesDir, "downloaded.txt").exists())
        // New ids carry on after the old ones.
        db.addWatch("next"); assertTrue(db.watches().first { it.query == "next" }.id > 7)
        db.addHistory("another search"); db.savePosition("/y.mkv", 10, 20); db.markDownloaded("cccccccccccccccccccccccccccccccccccccccc", "New One")
        db.store.flush()
        val raw = File(ctx.filesDir, "secure/private.dat").readBytes()
        for (s in listOf("Secret Film", "secret search", "another search", "New One", "secret watch")) assertFalse("$s is not in the file in plain", contains(raw, s))
        // A fresh store reads it all back.
        val again = PrivateStore(ctx, db.store.file)
        assertEquals(setOf("secret search words", "another search"), again.history.keys)
        assertEquals("Secret Film 2026", again.torrents.values.single().name)
        db.store.eraseHistory(); assertTrue(db.history().isEmpty()); assertEquals("torrent list stays", 1, db.torrents().size)
    }

    @Test fun settingsAreEncryptedAndCopiedFromThePlainFile() {
        val old = ctx.getSharedPreferences("plaintest", Context.MODE_PRIVATE)
        old.edit().putString("proxyPass", "hunter2-secret").putInt("port", 6881).putBoolean("lockOn", false).putFloat("seedRatio", 1.5f).putLong("x", 7L).commit()
        val p = SecurePrefs.open(ctx, "plaintest")
        assertEquals("hunter2-secret", p.getString("proxyPass", "")); assertEquals(6881, p.getInt("port", 0)); assertEquals(1.5f, p.getFloat("seedRatio", 0f), 0f); assertEquals(7L, p.getLong("x", 0))
        assertTrue("the plain copy is cleared", ctx.getSharedPreferences("plaintest", Context.MODE_PRIVATE).all.isEmpty())
        p.edit().putString("watchDir", "/storage/secret-folder").commit()
        val raw = File(ctx.filesDir, "secure/plaintest.settings").readBytes()
        assertFalse(contains(raw, "hunter2")); assertFalse(contains(raw, "secret-folder"))
        val again = SecurePrefs.open(ctx, "plaintest")
        assertEquals("/storage/secret-folder", again.getString("watchDir", "")); assertEquals(6881, again.getInt("port", 0))
        try { again.getInt("proxyPass", 0); fail("wrong type") } catch (e: ClassCastException) { }
    }

    @Test fun torrentFilesAreEncryptedButOldPlainOnesStillRead() {
        val f = File(ctx.filesDir, "resume/test.magnet")
        f.parentFile!!.mkdirs(); f.writeText("magnet:?xt=urn:btih:abc&dn=Plain+Old")
        assertEquals("magnet:?xt=urn:btih:abc&dn=Plain+Old", SecureFiles.readText(ctx, f))
        assertEquals(1, SecureFiles.upgrade(ctx, listOf(f)))
        assertTrue(SecureFiles.isEncrypted(f)); assertFalse(contains(f.readBytes(), "Plain+Old"))
        assertEquals("magnet:?xt=urn:btih:abc&dn=Plain+Old", SecureFiles.readText(ctx, f))
        val copy = File(ctx.filesDir, "resume/other.magnet"); f.copyTo(copy)
        try { SecureFiles.read(ctx, copy); fail("a record can't be swapped onto another file name") } catch (e: Exception) { }
    }

    @Test fun backupsNeverHoldLockSettings() {
        for (k in listOf("lockOn", "lockHash", "lockSalt", "lockLen", "lockBio", "bioAsked12", "proxyPass")) assertTrue(k, k in Actions.BACKUP_SKIP)
        assertTrue(Crypto.testRun)
    }
}
