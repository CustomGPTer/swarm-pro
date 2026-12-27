// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Collections
import kotlin.concurrent.thread
import java.util.TreeSet
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.TorrentInfo
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.engine.TorrentLinks
import uk.jj.swarm.secure.SecureFiles

/** 1.9.4: trackers and web links kept from a .torrent file, put back on older transfers, and never given away. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Links194EngineTest {
    private val seen: MutableSet<String> = Collections.synchronizedSet(TreeSet())
    private val key = "SECRETKEY0123456789"

    private fun torrent(name: String, trackers: List<String>, web: String?, private: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        fun s(x: String) = "${x.toByteArray().size}:$x"
        val sha = MessageDigest.getInstance("SHA-1").digest(name.toByteArray())
        out.write("d8:announce${s(trackers[0])}13:announce-listl${trackers.joinToString("") { "l${s(it)}e" }}e4:infod6:lengthi1000e4:name${s(name)}12:piece lengthi16384e6:pieces20:".toByteArray())
        out.write(sha)
        if (private) out.write("7:privatei1e".toByteArray())
        out.write("e".toByteArray())
        if (web != null) out.write("8:url-list${s(web)}".toByteArray())
        out.write("e".toByteArray())
        return out.toByteArray()
    }

    private fun await(what: String, condition: () -> Boolean) {
        repeat(300) { if (condition()) return; Thread.sleep(100) }
        fail("$what. Seen: $seen. Blocked: ${Engine.blocked.value}. ${Engine.registry().map { r -> r.name + " " + Engine.find(r.hash)?.status()?.let { "${it.state()} ${it.flags()} ${it.isFinished}" } }}")
    }

    @Test fun linksAreKeptPutBackAndNeverGivenAway() {
        NativeLib.load()
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        prepareExistingInstall(ctx)
        prepareLocalNetwork(ctx)
        val srv = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!srv.isClosed) try {
                val c = srv.accept()
                thread(isDaemon = true) {
                    c.use {
                        val line = it.getInputStream().bufferedReader().readLine() ?: return@use
                        seen += line.split(' ').getOrElse(1) { "" }.substringBefore('?')
                        val b = "d8:intervali1800e5:peers0:e"
                        it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${b.length}\r\nConnection: close\r\n\r\n$b".toByteArray())
                        it.getOutputStream().flush()
                    }
                }
            } catch (e: Exception) { }
        }
        val at = "http://127.0.0.1:${srv.localPort}"
        Prefs.setS("trackers", "$at/announce/public")
        Prefs.setB("addTrackers", true)
        Prefs.setI("vpnMode", 1)
        Prefs.setB("wifiOnly", false)
        val resume = File(ctx.filesDir, "resume").apply { mkdirs() }
        val db = Db.get(ctx)

        // As 1.9.3 left them: a paused private torrent with no trackers, and a magnet that never got its file list.
        val old = torrent("old-private.bin", listOf("$at/announce/$key/old"), null, true)
        val ti = TorrentInfo.bdecode(old)
        val oldHash = ti.infoHash().toHex()
        SecureFiles.write(ctx, File(resume, "$oldHash.torrent"), old)
        SecureFiles.write(ctx, File(resume, "$oldHash.resume"), AddTorrentParams.writeResumeDataBuf(AddTorrentParams().apply {
            torrentInfo = ti; infoHashes = ti.infoHashes(); savePath = Store.privateRoot(ctx).absolutePath
        }))
        db.saveTorrent(TRow(oldHash, "old-private.bin", 1L, true, false, false, true, false, "File"))
        val stuck = "00112233445566778899aabbccddeeff00112233"
        val magnet = "magnet:?xt=urn:btih:$stuck&dn=stuck&tr=http%3A%2F%2F127.0.0.1%3A${srv.localPort}%2Fannounce%2Fstuck"
        SecureFiles.writeText(ctx, File(resume, "$stuck.magnet"), magnet)
        SecureFiles.write(ctx, File(resume, "$stuck.resume"), AddTorrentParams.writeResumeDataBuf(AddTorrentParams.parseMagnetUri(magnet).apply {
            savePath = File(Environment.getExternalStorageDirectory(), "Download/Swarm Pro").absolutePath
        }))
        db.saveTorrent(TRow(stuck, "stuck", 2L, false, false, false, false, false, "Link"))
        assertTrue(db.store.flush())
        try {
            Engine.start(ctx)
            await("Engine did not start") { Engine.ready.value }
            assertEquals(1, Engine.heldCount.value)
            await("Old private torrent was not restored") { Engine.find(oldHash) != null }
            assertEquals(listOf("$at/announce/$key/old"), Engine.trackers(oldHash))

            // The stuck magnet: set up again, private, still paused.
            assertEquals(Engine.Imported(0, 1, 0), Engine.importHeld())
            await("Magnet was not set up again") { Engine.find(stuck) != null }
            assertEquals(File(Engine.find(stuck)!!.savePath()).canonicalPath, Engine.baseDir().canonicalPath)
            assertTrue(db.torrents().single { it.hash == stuck }.userPaused)
            assertTrue("$at/announce/stuck" in Engine.trackers(stuck))

            // A private torrent from a file: its own tracker only, and the home web link is dropped.
            val private = checkNotNull(Engine.addTorrentBytes(torrent("private.bin", listOf("$at/announce/$key/new"), "$at/web/private.bin", true)))
            await("Private torrent was not added") { Engine.find(private) != null }
            assertEquals(listOf("$at/announce/$key/new"), Engine.trackers(private))
            assertTrue(Engine.find(private)!!.urlSeeds().isEmpty())
            await("Private tracker was not asked") { "/announce/$key/new" in seen }

            // An ordinary one: its own trackers and a public one.
            val open = checkNotNull(Engine.addTorrentBytes(torrent("open.bin", listOf("$at/announce/own", "$at/announce/second"), "http://files.invalid/open.bin", false)))
            await("Ordinary torrent was not added") { Engine.find(open) != null }
            assertEquals(listOf("$at/announce/own", "$at/announce/second", "$at/announce/public"), Engine.trackers(open))
            assertEquals(listOf("http://files.invalid/open.bin"), Engine.find(open)!!.urlSeeds())
            await("Own and public trackers were not all asked") { seen.containsAll(listOf("/announce/own", "/announce/second", "/announce/public")) }

            // Nothing given to other people, or kept in a backup, holds the key.
            for (h in listOf(private, oldHash)) {
                val s = Engine.shareLink(h)
                assertTrue(s.trimmed)
                assertFalse(s.link, s.link.contains("tr=") || s.link.contains("SECRET"))
                assertTrue(s.link.contains(h))
            }
            assertFalse(Engine.shareLink(open).trimmed)
            assertTrue(Engine.shareLink(open).link.contains("own"))
            assertFalse(Actions.exportJson(ctx).contains("SECRET"))

            // Paused stays paused, and the phone's own address was never used as a web link.
            Thread.sleep(3000)
            assertFalse(seen.toString(), seen.any { it.startsWith("/web") || it.endsWith("/old") || it.endsWith("/stuck") })
            Engine.resume(oldHash)
            await("Old private torrent's tracker was not asked") { "/announce/$key/old" in seen }
        } finally {
            srv.close()
            Engine.stopSession()
        }
    }

    @Test fun aBadTorrentFileIsRefused() {
        NativeLib.load()
        assertTrue(runCatching { TorrentLinks.params("not a torrent".toByteArray()) }.isFailure)
    }
}
