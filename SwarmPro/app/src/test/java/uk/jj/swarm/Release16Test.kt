// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.secure.Argon2
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.Vault
import uk.jj.swarm.ui.VaultFilter
import java.io.File

/** Swarm Pro 1.6: many vault files at once (delete, move out, folders), and the first-seal notice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Release16Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Application>()

    @Before fun setUp() {
        Prefs.init(ctx); AppLock.init(ctx)
        Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
        AppLock.turnOn("8642")
        Vault.wipe(ctx)
    }

    private fun seal(name: String, size: Int, hash: String = "", index: Int = -1): Vault.Item {
        val src = File(ctx.filesDir, "in/$name").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(size) { (it * 7).toByte() }) }
        return Vault.add(ctx, src, "A torrent", hash = hash, index = index)
    }

    @Test fun foldersAreKeptInTheEncryptedDetails() {
        val a = seal("one.mp4", 5000); val b = seal("two.jpg", 3000); val c = seal("three.mp3", 100)
        assertEquals(VaultActions.Bulk(2, 0), VaultActions.toFolder(ctx, listOf(a, b), "Films"))
        VaultActions.toFolder(ctx, listOf(c), "Audio")
        val got = Vault.list(ctx).associateBy { it.id }
        assertEquals("Films", got[a.id]!!.folder); assertEquals("Films", got[b.id]!!.folder); assertEquals("Audio", got[c.id]!!.folder)
        assertEquals(listOf("Audio", "Films"), Vault.folders(got.values.toList()))
        // The folder name is not readable in the stored record.
        assertFalse(String(File(Vault.root(ctx), "${a.id}.meta").readBytes(), Charsets.ISO_8859_1).contains("Films"))
        // Out of the folder again; the file itself is untouched and still opens.
        VaultActions.toFolder(ctx, listOf(a), "")
        val a2 = Vault.list(ctx).first { it.id == a.id }
        assertEquals("", a2.folder)
        Vault.reader(ctx, a2).use { r -> val buf = ByteArray(4); assertEquals(4, r.read(1, buf, 0, 4)); assertEquals(7.toByte(), buf[0]) }
        assertEquals(listOf("Audio", "Films"), Vault.folders(Vault.list(ctx)))
    }

    @Test fun theTorrentFileIsRecordedWhenSealed() {
        val it = seal("ep1.mkv", 2000, "a".repeat(40), 3)
        val listed = Vault.list(ctx).single()
        assertEquals("a".repeat(40), listed.hash); assertEquals(3, listed.index); assertEquals(it.id, listed.id)
        // Older records without them still read, with no torrent file known.
        val old = seal("old.mkv", 10)
        assertEquals(-1, Vault.list(ctx).first { x -> x.id == old.id }.index)
    }

    @Test fun deletingManyWipesEveryOneAndLeavesNothing() {
        val items = (1..4).map { seal("clip$it.mp4", Vault.BLOCK + it * 100) }
        var last = 0L
        val r = VaultActions.deleteMany(ctx, items.take(3)) { last = it }
        assertEquals(3, r.ok); assertEquals(0, r.failed)
        assertEquals(items.take(3).sumOf { it.size }, last)
        assertEquals(listOf(items[3].id), Vault.list(ctx).map { it.id })
        val left = Vault.root(ctx).listFiles()!!.map { it.name }
        for (it in items.take(3)) assertTrue(left.none { n -> n.startsWith(it.id) })
    }

    @Test fun selectAllFollowsTheTypeFilter() {
        val items = listOf(seal("a.mp4", 10), seal("b.mkv", 10), seal("c.jpg", 10), seal("d.flac", 10), seal("e.pdf", 10))
        assertEquals(listOf("Video", "Music", "Pictures", "Other"), VaultFilter.types(items))
        assertEquals(2, items.count { VaultFilter.typeOf(it.name) == "Video" })
    }

    @Test fun theFirstSealShowsTheNoticeOnce() {
        Prefs.setB("sealNoticeSeen", false); Ui.sealNotice.value = false
        val f = File(Store.privateRoot(ctx), "Film.mkv").apply { writeBytes(ByteArray(5000) { 1 }) }
        assertEquals(null, VaultActions.seal(ctx, f, null, -1))
        assertTrue(Ui.sealNotice.value)
        Ui.sealNotice.value = false; Prefs.setB("sealNoticeSeen", true)
        val g = File(Store.privateRoot(ctx), "Film2.mkv").apply { writeBytes(ByteArray(5000) { 1 }) }
        assertEquals(null, VaultActions.seal(ctx, g, null, -1))
        assertFalse(Ui.sealNotice.value)
    }
}
