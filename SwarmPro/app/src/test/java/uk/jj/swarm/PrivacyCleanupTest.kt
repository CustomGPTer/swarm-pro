// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.secure.Argon2
import uk.jj.swarm.secure.Crypto
import uk.jj.swarm.secure.DataKey
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.PrivateStore
import uk.jj.swarm.secure.PrivateDisk
import uk.jj.swarm.secure.SecureFiles
import uk.jj.swarm.secure.Vault
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrivacyCleanupTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Application>()
    @Before fun setup() {
        Crypto.testChipBroken = false
        PrivateDisk.init(ctx)
        Prefs.init(ctx)
        AppLock.init(ctx)
        Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
        AppLock.turnOn("8642")
    }

    @Test fun legacyOverwriteCoversPartialFinalBlocksAndEmptyFiles() {
        for (n in listOf(0, 1, 262143, 262144, 262145, 655368)) {
            val file = File(ctx.cacheDir, "clip-$n")
            file.writeBytes(ByteArray(n) { (it + 7).toByte() })
            assertTrue(LegacyErase.overwrite(file))
            assertArrayEquals(ByteArray(n), file.readBytes())
        }
    }

    @Test fun privatePathsNeverReachTheMediaScannerEvenOnceRemoved() {
        val f = File(Store.privateRoot(ctx), "private.mp4")
        f.writeText("sample")
        val db = Db.get(ctx)
        db.savePosition(f.absolutePath, 110L, 500L)
        assertTrue(Store.publicPaths(ctx, listOf(f.absolutePath)).isEmpty())
        assertTrue(Store.wipe(ctx, listOf(f)).isEmpty())
        assertFalse(f.exists())
        assertTrue(Store.publicPaths(ctx, listOf(f.absolutePath, ctx.cacheDir.absolutePath)).isEmpty())
        db.savePosition(f.absolutePath, 200L, 500L)
        assertEquals(0L, db.position(f.absolutePath))
    }

    @Test fun deletingTheTorrentForgetsExactMatchesAndPreservesUnrelatedQueries() {
        val db = Db.get(ctx)
        val hash = "e".repeat(40)
        db.saveTorrent(TRow(hash, "My video", 5, false, false, false, true, true, "test"))
        db.addHistory("My video")
        db.addHistory("similar videos")
        db.markDownloaded(hash, "My video")
        db.setMoved(hash, 3, "/old/video", "/new/video")
        assertTrue(db.deleteTorrent(hash))
        assertNull(db.downloadedBefore(hash))
        assertTrue(db.movedFiles().none { it.first == hash })
        assertEquals(listOf("similar videos"), db.history())
        assertTrue(db.store.flush())
        val loaded = PrivateStore(ctx)
        loaded.unlockSection()
        assertTrue(loaded.flush())
        assertFalse(hash in loaded.downloaded)
        assertFalse(hash in loaded.torrents)
    }

    @Test fun lockedDeletionSurvivesRestartWithoutCopyingThePathIntoDownloadStorage() {
        val master = File(ctx.filesDir, "secure/test-history-cleanup.dat")
        val history = PrivateStore(ctx, master)
        val path = "/secret/film-one.mp4"
        history.change {
            downloaded["remove"] = "Film One" to 1L
            downloaded["keep"] = "Film Two" to 2L
            positions[path] = longArrayOf(20L, 100L)
            positions["/other/film-one.mp4"] = longArrayOf(30L, 100L)
            this.history["Film One"] = 7L
        }
        assertTrue(history.flush())
        history.lockSection()
        Keyring.lockNow()
        assertFalse(history.sectionOpen)
        assertTrue(history.forgetRecords(listOf(path), "remove", "Film One"))
        val marker = JSONObject(String(Crypto.gcmDecrypt(master.readBytes(), DataKey.get(ctx), "swarmpro-private-v1")))
        assertTrue(marker.getJSONArray("forget").length() > 0)
        assertFalse(marker.toString().contains("film-one"))
        val restored = PrivateStore(ctx, master)
        assertTrue(Keyring.unlock("8642") is Keyring.Result.Ok)
        restored.unlockSection()
        assertTrue(restored.flush())
        assertEquals(setOf("keep"), restored.downloaded.keys)
        assertEquals(setOf("/other/film-one.mp4"), restored.positions.keys)
        assertTrue(restored.history.isEmpty())
        val clean = JSONObject(String(Crypto.gcmDecrypt(master.readBytes(), DataKey.get(ctx), "swarmpro-private-v1")))
        assertFalse(clean.has("forget"))
    }

    @Test fun interruptedExportRemovesOnlyItsOwnFragment() {
        val dir = File(ctx.filesDir, "export").apply { mkdirs() }
        val unrelated = File(dir, ".other.swarm-part").apply { writeText("keep") }
        val source = File(dir, "same.txt").apply { writeText("existing") }
        val result = runCatching {
            SafeExport.write(ctx, dir, source.name, 100) { out ->
                out.write(ByteArray(17) { 1 })
                throw java.io.IOException("write interrupted")
            }
        }
        assertTrue(result.isFailure)
        assertTrue(SafeExport.recover(ctx))
        assertEquals(setOf(unrelated, source), dir.listFiles()!!.toSet())
        val next = SafeExport.write(ctx, dir, source.name, 3) { it.write(byteArrayOf(1, 2, 3)) }
        assertArrayEquals(byteArrayOf(1, 2, 3), next.readBytes())
        assertEquals("existing", source.readText())
        assertEquals("keep", unrelated.readText())
        assertTrue(runCatching { SafeExport.write(ctx, dir, "../bad", 0) {} }.isFailure)
    }

    @Test fun coldStartHonoursOnlyAuthenticatedReceiptsAndMatchingFileIdentities() {
        val id = UUID.randomUUID().toString()
        val base = ctx.cacheDir.canonicalFile
        val stage = File(base, ".swarm-export-$id.swarm-part").apply { writeText("interrupted") }
        val unrelated = File(base, ".swarm-export-${UUID.randomUUID()}.swarm-part").apply { writeText("keep") }
        val receipt = File(ctx.filesDir, "secure/export-receipts/$id.receipt")
        val key = Files.readAttributes(stage.toPath(), BasicFileAttributes::class.java).fileKey()?.toString().orEmpty()
        val record = JSONObject().put("dir", base.absolutePath).put("key", key)
        SecureFiles.writeText(ctx, receipt, record.toString())
        assertTrue(SafeExport.recover(ctx))
        assertFalse(stage.exists())
        assertFalse(receipt.exists())
        assertEquals("keep", unrelated.readText())
        stage.writeText("replacement")
        SecureFiles.writeText(ctx, receipt, record.put("key", "different file").toString())
        assertFalse(SafeExport.recover(ctx))
        assertEquals("replacement", stage.readText())
    }

    @Test fun vaultRemovalAlsoForgetsPlayPositionAndDownloadRecord() {
        val db = Db.get(ctx)
        val hash = "f".repeat(40)
        val f = File(ctx.cacheDir, "sealed.png").apply { writeBytes(ByteArray(85)) }
        val item = Vault.add(ctx, f, "archive", hash = hash, index = 3)
        db.markDownloaded(hash, "archive")
        val id = "vault:" + item.id
        db.savePosition(id, 10L, 100L)
        assertEquals(1, VaultActions.deleteMany(ctx, listOf(item)).ok)
        assertEquals(0L, db.position(id))
        assertNull(db.downloadedBefore(hash))
        assertFalse(Vault.available(ctx, item.id))
    }

    @Test fun encryptedMoveOutVerifiesBeforeRemovingTheSource() {
        val source = File(Store.privateRoot(ctx), "clip.mkv")
        val bytes = ByteArray(16384 * 3 + 3) { (it * 7).toByte() }
        PrivateDisk.encrypt(bytes.inputStream(), source)
        assertTrue(PrivateDisk.managed(source))
        val dest = File(ctx.cacheDir, "export/clip.mkv")
        assertTrue(Store.moveLoose(ctx, source, dest))
        assertFalse(source.exists())
        assertArrayEquals(bytes, dest.readBytes())
        assertTrue(Store.moveLoose(ctx, dest, source))
        assertFalse(dest.exists())
        assertTrue(PrivateDisk.managed(source))
        assertArrayEquals(bytes, PrivateDisk.input(source).use { it.readBytes() })
        assertTrue(Store.wipe(ctx, listOf(source)).isEmpty())
    }

    @Test fun eraseFailureIsReportedAndTheSameFileCanBeRetried() {
        val source = File(Store.privateRoot(ctx), "private.txt")
        PrivateDisk.encrypt("sample".byteInputStream(), source)
        Crypto.testChipBroken = true
        try {
            assertEquals(listOf(source), Store.wipe(ctx, listOf(source)))
            assertTrue(source.exists())
        } finally { Crypto.testChipBroken = false }
        assertTrue(Store.wipe(ctx, listOf(source)).isEmpty())
        assertFalse(source.exists())
    }

    @Test fun aFileLinkDoesNotOwnTheOriginalContents() {
        val root = Store.privateRoot(ctx)
        val source = File(root, "keep.mp4")
        val bytes = ByteArray(2048) { (it + 3).toByte() }
        PrivateDisk.encrypt(bytes.inputStream(), source)
        val link = File(root, "remove-link.mp4")
        Files.createSymbolicLink(link.toPath(), source.toPath())
        assertTrue(Store.wipe(ctx, listOf(link)).isEmpty())
        assertFalse(link.exists())
        assertTrue(source.exists())
        assertArrayEquals(bytes, PrivateDisk.input(source).use { it.readBytes() })
        assertTrue(Store.wipe(ctx, listOf(source)).isEmpty())
    }
}
