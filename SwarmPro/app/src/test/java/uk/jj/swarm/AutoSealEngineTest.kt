// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.secure.Argon2
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.Vault
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/**
 * Swarm Pro 1.4, with the real engine (needs -Pengine): a private download that finishes while Swarm Pro is locked
 * is sealed into the vault by itself, its plain files and its torrent go, and it is there to open after the next unlock.
 * Then, with auto-seal set to Off, a finished download is left as it is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AutoSealEngineTest {
    companion object {
        @BeforeClass @JvmStatic fun native() = NativeLib.load()
    }

    private fun waitFor(what: String, seconds: Int, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(200) }
        throw AssertionError("Timed out waiting for: $what")
    }
    private fun plainFiles(root: File) = root.walkTopDown().filter { it.isFile && !it.name.startsWith(".") && !it.name.endsWith(".parts") }.toList()

    @Test fun aPrivateDownloadThatFinishesWhileLockedIsSealedAndItsTorrentGoes() {
        val ctx = RuntimeEnvironment.getApplication()
        val tmp = Files.createTempDirectory("swarmseal").toFile()
        Prefs.init(ctx)
        prepareLocalNetwork(ctx)
        Prefs.setS("baseDir", File(tmp, "Download/Swarm").absolutePath); Prefs.setB("privateDownloads", true); Prefs.setB("wifiOnly", false); Prefs.setI("vpnMode", 0); Prefs.setI("minFreeMb", 0); Prefs.setB("addTrackers", false)
        Prefs.setI("seedMode", 2)          // Keep seeding: sealing on finish must not wait for seeding to end
        AppLock.init(ctx); Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
        AppLock.turnOn("2580"); AppLock.lock()
        assertFalse(Keyring.unlocked); assertTrue(AutoSeal.active(ctx))

        fun seed(name: String, seedNo: Int): Triple<SessionManager, String, Map<String, ByteArray>> {
            val folder = File(tmp, "seed/$name").apply { mkdirs() }
            val a = Random(seedNo).nextBytes(2 * 1024 * 1024 + 4321); val b = "notes $seedNo".toByteArray()
            File(folder, "$name.mkv").writeBytes(a); File(folder, "readme.txt").writeBytes(b)
            val ti = TorrentInfo.bdecode(TorrentBuilder().path(folder).creator("test").generate().entry().bencode())
            val seeder = SessionManager(false)
            val sp = SettingsPack().listenInterfaces("127.0.0.1:0"); sp.setEnableDht(false); sp.setEnableLsd(false); sp.setBoolean(org.libtorrent4j.swig.settings_pack.bool_types.enable_ip_notifier.swigValue(), false)
            seeder.start(SessionParams(sp)); seeder.resume(); seeder.download(ti, folder.parentFile)
            waitFor("seeder ready", 30) { seeder.find(ti.infoHash())?.status()?.isSeeding == true }
            val port = SessionHandle(seeder.swig()).listenPort
            val hash = ti.infoHash().toHex()
            return Triple(seeder, "magnet:?xt=urn:btih:$hash&dn=$name&x.pe=127.0.0.1:$port", mapOf("$name.mkv" to a, "readme.txt" to b))
        }

        val (seeder1, magnet1, want1) = seed("Home.Film.2021.1080p", 11)
        var seeder2: SessionManager? = null
        try {
            Engine.start(ctx)
            waitFor("engine ready", 30) { Engine.ready.value }
            val hash1 = Engine.addMagnet(magnet1, "test")!!
            waitFor("both files sealed and the torrent gone", 120) { Vault.waiting(ctx) == 2 && !Engine.has(hash1) }
            // The registry entry goes away before the worker finishes native removal.
            // Require both durable cleanup receipts to be clear before inspecting disk.
            waitFor("both cleanup journals committed", 15) {
                !File(ctx.filesDir, "pending-delete.txt").exists() &&
                    File(ctx.filesDir, "secure/auto-cleanup").listFiles().orEmpty().none { it.extension == "pending" }
            }
            for (root in Store.privateRoots(ctx)) assertEquals("plain copies left behind: ${plainFiles(root)}", 0, plainFiles(root).size)
            assertFalse(Keyring.unlocked)                                   // all of that happened behind the lock

            assertTrue(AppLock.tryPin("2580") is Keyring.Result.Ok)
            assertEquals(0, Vault.waiting(ctx))
            val items = Vault.list(ctx)
            assertEquals(want1.keys, items.map { it.name }.toSet())
            for (item in items) {
                val want = want1.getValue(item.name)
                Vault.reader(ctx, item).use { r -> val out = ByteArray(want.size); var p = 0; while (p < out.size) { val n = r.read(p.toLong(), out, p, out.size - p); if (n <= 0) break; p += n }; assertArrayEquals(want, out) }
                assertEquals("Home.Film.2021.1080p", item.torrent)
            }

            // With auto-seal off, a finished download stays where it is, unsealed, on the list.
            Prefs.setI("autoSeal", AutoSeal.OFF); assertFalse(AutoSeal.active(ctx))
            val (s2, magnet2, want2) = seed("Second.Film.2022.720p", 12); seeder2 = s2
            val hash2 = Engine.addMagnet(magnet2, "test")!!
            waitFor("second download complete", 120) { Engine.torrents.value.firstOrNull { it.hash == hash2 }?.completed == true }
            Thread.sleep(15_000)
            assertTrue(Engine.has(hash2)); assertEquals(2, Vault.count(ctx))
            assertEquals(want2.keys, Store.privateRoots(ctx).flatMap { plainFiles(it) }.map { it.name }.toSet())
        } finally {
            try { Engine.stopSession() } catch (t: Throwable) { t.printStackTrace() }
            try { seeder1.stop() } catch (t: Throwable) { }
            try { seeder2?.stop() } catch (t: Throwable) { }
        }
    }
}
