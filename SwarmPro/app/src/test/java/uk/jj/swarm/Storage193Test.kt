// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.int_string_map
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.TransferStorage
import uk.jj.swarm.secure.PrivateDisk

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Storage193Test {
    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()
    private val public get() = Environment.getExternalStorageDirectory()
    @Before fun setup() {
        prepareExistingInstall(ctx)
        PrivateDisk.init(ctx)
    }

    @Test fun reviewAndPrivateStorageDoNotCreateAnythingInSharedFolders() {
        val dest = SharedStorage.destinations()
        assertEquals(4, dest.size)
        val custom = File(public, "former destination")
        Prefs.setS("baseDir", custom.path)
        Prefs.setB("privateDownloads", false)
        Prefs.importAll(mapOf("privateDownloads" to false, "baseDir" to custom.path))
        repeat(3) {
            Store.privateRoot(ctx)
            Store.roots(ctx)
            SharedStorage.review(ctx, true)
            assertTrue(Prefs.privateDownloads)
            assertFalse(custom.exists())
            assertFalse(dest.any { it.exists() })
            assertFalse(Store.legacyFiles(ctx)!!.exists())
        }
    }

    @Test fun cleanupPreservesHiddenFilesCustomRootsNonemptyFoldersAndLinks() {
        val default = File(Prefs.defaultBase).apply { mkdirs() }
        val occupied = Store.galleryDir("x.jpg").apply { mkdirs() }
        val hidden = File(occupied, ".swarm-write-test").apply { writeText("mine") }
        val other = File(public, "custom").apply { mkdirs() }
        Prefs.setS("baseDir", other.path)
        val link = Store.galleryDir("x.mp4")
        link.parentFile!!.mkdirs()
        Files.createSymbolicLink(link.toPath(), other.toPath())
        SharedStorage.review(ctx, false)
        assertTrue(default.exists())
        val result = SharedStorage.review(ctx, true)
        assertEquals(1, result.removed)
        assertFalse(default.exists())
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertTrue(other.exists())
        assertEquals("mine", hidden.readText())
        assertTrue(runCatching { SafeExport.write(ctx, link, "clip.mp4", 1) { it.write(1) } }.isFailure)
        assertTrue(other.listFiles()!!.isEmpty())
    }

    @Test fun watcherNeverCreatesRenamesOrDeletesAnythingAndRemembersImports() {
        val folder = File(public, "Watch")
        Prefs.setS("watchDir", folder.path)
        Prefs.setB("watchOn", true)
        var count = 0
        fun scan() = SharedStorage.scan { count++; true }
        scan()
        assertFalse(folder.exists())
        folder.mkdirs()
        val one = File(folder, "one.torrent").apply { writeText("synthetic") }
        val old = File(folder, "old.torrent.added").apply { writeText("keep") }
        val link = File(folder,"link.torrent")
        Files.createSymbolicLink(link.toPath(), old.toPath())
        scan(); scan()
        assertEquals(1, count)
        assertEquals("synthetic", one.readText())
        assertEquals("keep", old.readText())
        one.writeText("synthetic replacement")
        scan()
        assertEquals(2, count)
        assertEquals(setOf(one, old, link), folder.listFiles()!!.toSet())
    }

    @Test fun privateExportIsExplicitAndExistingCopiesAreNotReplaced() {
        val original = File(Store.privateRoot(ctx),"abc.txt")
        val dest = Store.galleryDir(original.name)
        PrivateDisk.encrypt("sample".byteInputStream(), original)
        assertFalse(dest.exists())
        val first = checkNotNull(VaultActions.copyOut(ctx, original))
        val second = checkNotNull(VaultActions.copyOut(ctx, original))
        assertNotEquals(first, second)
        assertEquals("sample", first.readText())
        assertEquals("sample", second.readText())
        assertTrue(PrivateDisk.managed(original))
        assertEquals(2, dest.listFiles()!!.size)
    }

    @Test fun oldSavePathsAndBothKindsOfRenameAreCheckedBeforeSubmission() {
        NativeLib.load()
        val root = Store.privateRoot(ctx)
        val old = File(public, "old")
        val params = AddTorrentParams.parseMagnetUri("magnet:?xt=urn:btih:0123456789012345678901234567890123456789")
        params.savePath = old.path
        assertFalse(TransferStorage.permits(ctx, params))
        params.savePath = root.path
        assertTrue(TransferStorage.permits(ctx, params))
        assertFalse(TransferStorage.permits(ctx, params, mapOf(0 to old.path)))
        for (path in listOf(old.path, "../escape", "a/../../escape")) {
            params.swig().set_renamed_files(int_string_map().apply { put(0, path) })
            assertFalse(TransferStorage.permits(ctx, params))
        }
        params.swig().set_renamed_files(int_string_map().apply { put(0, "inside/file") })
        assertTrue(TransferStorage.permits(ctx, params))
        assertFalse(old.exists())
    }

    @Test fun importUsesAnEncryptedSnapshotAndNeverChangesTheSource() {
        NativeLib.load()
        val folder = File(public,"examples").apply { mkdirs() }
        val from = File(folder,"test.bin").apply { writeBytes(ByteArray(160001) { it.toByte() }) }
        val before = from.readBytes()
        val ti = TorrentInfo.bdecode(TorrentBuilder().path(from).creator("test").generate().entry().bencode())
        val dir = TransferStorage.snapshot(ctx, ti, folder, emptyMap(), emptySet(), from) { true }
        val copy = File(dir,from.name)
        assertTrue(PrivateDisk.managed(copy))
        assertArrayEquals(before, PrivateDisk.input(copy).use { it.readBytes() })
        assertFalse(copy.readBytes().contentEquals(before))
        assertArrayEquals(before, from.readBytes())
        assertEquals(listOf(from), folder.listFiles()!!.toList())
        TransferStorage.discard(ctx, dir)
        assertFalse(dir.exists())
        assertTrue(runCatching { TransferStorage.snapshot(ctx, ti, folder, emptyMap(), emptySet(), from) { false } }.isFailure)
        assertArrayEquals(before, from.readBytes())
        assertTrue(Store.privateRoot(ctx).listFiles()!!.none { it.isDirectory })
    }
}
