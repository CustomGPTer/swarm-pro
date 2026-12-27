// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.secure.PrivateDisk
import uk.jj.swarm.secure.SecureFiles

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UpgradeStorage193Test {
    @Test fun publicResumeIsHeldAcrossResumeAllAndOnlyAnExplicitImportCanRestartInside() {
        NativeLib.load()
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        prepareExistingInstall(ctx)
        Prefs.setB("privateDownloads", false)
        Prefs.setB("addTrackers", false)
        Prefs.setI("vpnMode", 2)
        val public = Environment.getExternalStorageDirectory()
        val source = File(public,"Previous/old.txt").apply { parentFile!!.mkdirs(); writeText("saved public data") }
        val content = source.readBytes()
        val bytes = TorrentBuilder().path(source).creator("local").generate().entry().bencode()
        val ti = TorrentInfo.bdecode(bytes)
        val hash = ti.infoHash().toHex()
        val params = AddTorrentParams().apply {
            torrentInfo = ti
            infoHashes = ti.infoHashes()
            savePath = source.parentFile!!.absolutePath
        }
        val rf = File(ctx.filesDir, "resume/$hash.resume")
        SecureFiles.write(ctx, rf, AddTorrentParams.writeResumeDataBuf(params))
        val db = Db.get(ctx)
        db.saveTorrent(TRow(hash,source.name,1L,false,false,false,true,false,"File"))
        assertTrue(db.store.flush())
        fun awaitState(condition: () -> Boolean) {
            repeat(200) { if (condition()) return; Thread.sleep(100) }
            fail("Engine did not reach the expected state")
        }
        try {
            Engine.start(ctx)
            awaitState { Engine.ready.value }
            assertEquals(1, Engine.heldCount.value)
            Engine.resumeAll()
            Engine.resume(hash)
            assertNull(Engine.find(hash))
            assertTrue(db.torrents().single().userPaused)
            assertFalse(File(Prefs.defaultBase).exists())
            assertArrayEquals(content,source.readBytes())
            assertEquals(Engine.Imported(1, 0, 0), Engine.importHeld())
            awaitState { Engine.find(hash) != null }
            val dest = File(Engine.find(hash)!!.savePath(), source.name)
            assertTrue(dest.canonicalFile.toPath().startsWith(Store.privateRoot(ctx).canonicalFile.toPath()))
            assertTrue(PrivateDisk.managed(dest))
            assertArrayEquals(content,PrivateDisk.input(dest).use { it.readBytes() })
            assertTrue(db.torrents().single().userPaused)
            assertEquals(0,Engine.heldCount.value)
            assertArrayEquals(content,source.readBytes())
            assertEquals(listOf(source),source.parentFile!!.listFiles()!!.toList())

            val create = File(public,"Seed/only.bin").apply { parentFile!!.mkdirs(); writeText("my seed") }
            val link = checkNotNull(Engine.create(create,emptyList(),false,""))
            val createdHash = checkNotNull(Magnet.hash(link))
            awaitState { Engine.find(createdHash) != null }
            assertTrue(Engine.isPrivate(createdHash))
            assertTrue(SecureFiles.isEncrypted(File(ctx.filesDir,"resume/$createdHash.torrent")))
            assertFalse(File(create.parentFile, create.name + ".torrent").exists())
            assertFalse(File(Prefs.defaultBase).exists())
            val out = checkNotNull(Engine.copyCreatedTorrent(link))
            assertEquals(createdHash,TorrentInfo.bdecode(out.readBytes()).infoHash().toHex())
            assertEquals("my seed",create.readText())
        } finally { Engine.stopSession() }
    }
}
