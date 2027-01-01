// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.play.CoverCache
import uk.jj.swarm.secure.*
import java.io.File
import java.nio.file.Files

/**
 * 1.9.7: no cover pictures are left behind by the all-formats player, and Erase all private data also empties the DHT
 * index and replaces the key that protected the history and settings. An interrupted erase loses nothing it should keep
 * and finishes on the next start.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Erase197Test {
    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()
    private val mark = "Zqindexmark"
    private val secure get() = File(ctx.filesDir, "secure")
    private val keyFile get() = File(secure, "data.key")
    private fun chipKeys() = secure.list().orEmpty().filter { it.startsWith("test-swarmpro-data-") }.sorted()

    @Before fun start() { Keyring.testKdf = listOf(Argon2.Params(256, 1, 1)) }
    @After fun end() { Crypto.testChipBroken = false; DataKey.reset() }

    /** Forgets everything held in memory about the key, as a new process would. */
    private fun restart() = DataKey.reset()

    private fun holds(f: File, s: String): Boolean {
        val b = f.readBytes(); val n = s.toByteArray()
        return (0..b.size - n.size).any { i -> n.indices.all { b[i + it] == n[it] } }
    }
    private fun fill(db: Db, n: Int) { for (i in 0 until n) assertTrue(db.dhtInsert("%040x".format(i + 1), "$mark film $i 1080p", 1000L + i, 1, "$mark/file$i.mkv\t${1000 + i}")) }

    // ---- cover pictures

    @Test fun savedCoversAreDeletedAndNoMoreCanBeSaved() {
        assertTrue("a phone that never used that player needs nothing", CoverCache.sweep(ctx))
        val home = File(ctx.dataDir, "app_vlc")
        assertFalse(home.exists())
        // Where the player puts them: by title, or by artist and album.
        val art = listOf("arturl/0f343b0931126a20f133d67c2b018a3b/art.jpg", "artistalbum/Some Artist/Some Album/art.png").map { File(home, ".cache/art/$it") }
        art.forEach { it.parentFile!!.mkdirs(); it.writeText("picture") }
        val outside = Files.createTempFile("outside", ".jpg").toFile().apply { writeText("keep") }
        Files.createSymbolicLink(File(home, ".cache/art/link").toPath(), outside.toPath())
        val fonts = File(home, ".cache/fontconfig/list").apply { parentFile!!.mkdirs(); writeText("fonts") }
        assertTrue(CoverCache.sweep(ctx))
        assertTrue(art.none { it.exists() })
        assertEquals("a link must not be followed", "keep", outside.readText())
        assertEquals("the font list is not private and is slow to make again", "fonts", fonts.readText())
        val block = File(home, ".cache/art")
        assertTrue(block.isFile && block.length() == 0L)
        assertFalse("the player must not be able to make its folder again", File(block, "arturl").mkdirs())
        assertTrue(CoverCache.close(ctx) && CoverCache.close(ctx))
        outside.delete()
    }

    // ---- DHT index

    @Test fun eraseEmptiesTheIndexAndItWorksAgainAfterwards() {
        Prefs.init(ctx)
        val db = Db.get(ctx)
        fill(db, 3000)
        db.dhtMarkTried("f".repeat(40))
        db.dhtSetEnglish(listOf(1L to "$mark english"))
        db.addHistory("kept by this step")
        val file = ctx.getDatabasePath("swarm.db")
        db.tidy(); val before = file.length()
        assertTrue(holds(file, mark))
        assertTrue(db.dhtErase())
        assertEquals(0L, db.dhtCount()); assertEquals(0, db.dhtTries("f".repeat(40)))
        assertTrue(db.dhtSearch(mark, 0, 10).isEmpty() && db.dhtRecent(10).isEmpty() && db.dhtKinds().isEmpty())
        for (f in file.parentFile!!.listFiles()!!.filter { it.name.startsWith("swarm.db") }) assertFalse("${f.name} still holds a title", holds(f, mark))
        assertTrue("$before to ${file.length()}", file.length() < before / 4)
        assertEquals(listOf("kept by this step"), db.history())
        // Starts again from empty, and deleted rows are overwritten again as usual.
        fill(db, 3)
        assertEquals(3, db.dhtSearch(mark, 0, 10).size)
        db.writableDatabase.beginTransactionNonExclusive()
        try { assertEquals(1, db.writableDatabase.rawQuery("PRAGMA secure_delete", null).use { it.moveToFirst(); it.getInt(0) }) } finally { db.writableDatabase.endTransaction() }
        assertTrue("an empty index is fine too", db.dhtErase() && db.dhtErase())
    }

    @Test fun aLateFetchCannotPutATitleBackDuringAnErase() {
        Prefs.init(ctx)
        val db = Db.get(ctx)
        fill(db, 1)
        SecurePrefs.beginErasure(ctx)
        assertTrue(db.dhtErase())
        assertFalse(db.dhtInsert("a".repeat(40), mark, 1, 1, "$mark.mkv\t1"))
        db.dhtMarkTried("b".repeat(40))
        assertEquals(0L, db.dhtCount()); assertEquals(0, db.dhtTries("b".repeat(40)))
    }

    // ---- the key

    @Test fun aKeyFromAnEarlierVersionStaysAsItIsUntilAnErase() {
        Prefs.init(ctx)
        val was = keyFile.readBytes()
        assertEquals("SWPDK001", String(was, 0, 8))
        val note = File(ctx.filesDir, "note"); SecureFiles.writeText(ctx, note, "hello")
        restart()
        assertEquals("hello", SecureFiles.readText(ctx, note))
        assertArrayEquals(was, keyFile.readBytes())
        assertEquals(listOf("test-swarmpro-data-v1.key"), chipKeys())
    }

    @Test fun theOldKeyCannotOpenAnythingWrittenAfterwardsOrBeUsedAgain() {
        Prefs.init(ctx)
        val note = File(ctx.filesDir, "note"); SecureFiles.writeText(ctx, note, "hello")
        val oldKey = DataKey.get(ctx).clone(); val oldCopy = note.readBytes(); val oldKeyFile = keyFile.readBytes()
        repeat(3) { round ->
            val names = chipKeys()
            DataKey.replace(ctx) { SecureFiles.renew(ctx, note); check(SecurePrefs.renew()) }
            assertEquals("round $round", 1, chipKeys().size)
            assertNotEquals(names, chipKeys())
            restart()
            assertEquals("hello", SecureFiles.readText(ctx, note))
        }
        assertFalse(oldKey.contentEquals(DataKey.get(ctx)))
        assertFalse(DataKey.current(ctx, oldCopy.copyOfRange(4, oldCopy.size), "swarmpro-file-v1:note"))
        // Someone who kept the old key file finds that the chip no longer has what opens it.
        keyFile.writeBytes(oldKeyFile); restart()
        assertTrue(runCatching { DataKey.get(ctx) }.isFailure)
    }

    @Test fun anInterruptedReplacementKeepsEveryFileReadableAndCarriesOn() {
        Prefs.init(ctx)
        val files = (1..4).map { File(ctx.filesDir, "note$it").also { f -> SecureFiles.writeText(ctx, f, "text $it") } }
        for (stop in 0..4) {
            val done = runCatching { DataKey.replace(ctx) { files.take(stop).forEach { SecureFiles.renew(ctx, it) }; error("power cut") } }
            assertTrue(done.isFailure)
            restart()
            files.forEachIndexed { i, f -> assertEquals("text ${i + 1}", SecureFiles.readText(ctx, f)) }
            SecurePrefs.open(ctx, "swarm"); assertFalse(SecurePrefs.recoveryRequired)
            // The next start tries again from the beginning.
            DataKey.replace(ctx) { files.forEach { SecureFiles.renew(ctx, it) }; check(SecurePrefs.renew()) }
            assertEquals(1, chipKeys().size)
            restart()
            files.forEachIndexed { i, f -> assertEquals("text ${i + 1}", SecureFiles.readText(ctx, f)) }
        }
        // A chip that can't make a new key leaves the old one in place.
        val before = keyFile.readBytes()
        Crypto.testChipBroken = true
        assertTrue(runCatching { DataKey.replace(ctx) { } }.isFailure)
        Crypto.testChipBroken = false
        assertArrayEquals(before, keyFile.readBytes())
        restart(); assertEquals("text 1", SecureFiles.readText(ctx, files[0]))
    }

    @Test fun recordsOfPublicTransfersAreKeptUnderTheNewKey() {
        Prefs.init(ctx)
        val store = Db.get(ctx).store; assertTrue(store.flush())
        val dir = File(ctx.filesDir, "resume").apply { mkdirs() }
        val kept = File(dir, "c".repeat(40) + ".resume"); SecureFiles.writeText(ctx, kept, "where it got to")
        val plain = File(dir, "d".repeat(40) + ".magnet").apply { writeText("magnet:?xt=1") }          // from 1.1.3 or earlier
        val damaged = File(dir, "e".repeat(40) + ".torrent"); SecureFiles.writeText(ctx, damaged, "x".repeat(50))
        damaged.writeBytes(damaged.readBytes().also { it[20] = (it[20] + 1).toByte() }); val bad = damaged.readBytes()
        PrivateEraseCleanup.replaceKey(ctx, store)
        restart()
        assertEquals("where it got to", SecureFiles.readText(ctx, kept))
        assertEquals("magnet:?xt=1", plain.readText())
        assertArrayEquals("a damaged file must not stop an erase", bad, damaged.readBytes())
        assertEquals(1, chipKeys().size)
    }

    // ---- the whole erase

    private fun used(): File {
        NativeLib.load()
        Prefs.init(ctx); PrivateDisk.init(ctx); AppLock.init(ctx)
        AppLock.turnOn("548291")
        val db = Db.get(ctx)
        db.addHistory("$mark search"); db.addWatch("$mark watch"); db.addSource("site", mark, "https://test.example", "demo")
        assertTrue(Prefs.setBChecked("vpnBind", true)); Prefs.setI("vpnMode", 2)
        fill(db, 20)
        assertTrue(db.store.flush())
        return File(ctx.dataDir, "app_vlc/.cache/art/arturl/00/art.jpg").apply { parentFile!!.mkdirs(); writeText("$mark cover") }
    }
    private fun assertErased(cover: File, oldKeys: List<String>) {
        assertFalse(SecurePrefs.recoveryRequired); assertFalse(SecurePrefs.erasurePending(ctx)); assertTrue(SecurePrefs.postEraseReview.value)
        assertFalse(cover.exists())
        assertEquals(0L, Db.get(ctx).dhtCount())
        assertEquals(1, chipKeys().size); assertTrue(chipKeys().none { it in oldKeys })
        for (f in ctx.dataDir.walkTopDown().filter { it.isFile }) { assertFalse("${f.name} still holds something", holds(f, mark)); assertFalse(f.path.contains(mark)) }
        // Everything kept opens with the new key after a restart.
        restart()
        SecurePrefs.open(ctx, "swarm"); assertFalse(SecurePrefs.recoveryRequired)
        assertTrue(Prefs.vpnBind); assertEquals(2, Prefs.vpnMode)
        assertTrue(DataKey.current(ctx, File(secure, "private.dat").readBytes(), "swarmpro-private-v1"))
        assertTrue(SecurePrefs.completeReview()); assertTrue(Prefs.lockSetupRequired)
    }

    @Test fun eraseLeavesNoCoversNoIndexAndNoOldKey() {
        val cover = used(); val keys = chipKeys()
        SecurePrefs.beginErasure(ctx)
        AppLock.eraseAll(coldStart = true)
        assertErased(cover, keys)
    }

    @Test fun tenWrongTriesEraseTheSameThings() {
        val cover = used(); val keys = chipKeys()
        Keyring.guard.setErase(true); AppLock.lock()
        var last: Keyring.Result? = null
        for (n in 1..10) {
            // Skip the waits: make the last try look long ago.
            File(secure, "guard").let { f -> f.writeText(f.readText().replace(Regex("start=\\d+"), "start=-99999999999")) }
            last = AppLock.tryPin("111111")
            if (n < 10) { assertFalse("try $n", SecurePrefs.postEraseReview.value); assertEquals(20L, Db.get(ctx).dhtCount()) }
        }
        assertTrue("$last", last is Keyring.Result.Erased)
        assertErased(cover, keys)
    }

    @Test fun anEraseCutShortWhileChangingTheKeyFinishesOnTheNextStart() {
        val cover = used(); val keys = chipKeys()
        SecurePrefs.beginErasure(ctx)
        assertTrue(runCatching { DataKey.replace(ctx) { check(SecurePrefs.renew()); error("power cut") } }.isFailure)
        assertEquals("both keys are kept", 2, chipKeys().size)
        restart()
        SecurePrefs.open(ctx, "swarm"); assertFalse(SecurePrefs.recoveryRequired); assertTrue(SecurePrefs.erasurePending(ctx))
        assertEquals(listOf("$mark watch"), PrivateStore(ctx).watches.map { it.query })
        AppLock.eraseAll(coldStart = true)
        assertErased(cover, keys)
    }
}
