// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.secure.Crypto
import uk.jj.swarm.secure.PrivateDisk
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.random.Random

/** Exercise the Kotlin storage callbacks invoked by the native bridge. Robolectric
 * substitutes a persistent map for the device Keystore, not the page storage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrivateDisk19Test {
    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()
    private val root get() = Store.privateRoot(ctx)
    private val pages get() = File(ctx.filesDir, "secure/pieces19")
    private val page = 16 * 1024
    private fun path(f: File) = f.absolutePath.toByteArray(Charsets.UTF_8)
    private fun open(f: File, flags: Int = 2) = PrivateDisk.openNative(path(f), flags)
    private fun write(f: File, pos: Long, data: ByteArray) =
        assertEquals(data.size, PrivateDisk.ioNative(path(f), pos, data, 1))
    private fun read(f: File, pos: Long, size: Int): ByteArray {
        val result = ByteArray(size)
        val n = PrivateDisk.ioNative(path(f), pos, result, 0)
        assertTrue(n in 0..size)
        return result.copyOf(n)
    }
    private fun index(f: File): File = File(pages, Files.getAttribute(f.toPath(), "unix:ino").toString())

    // Switching storage owners clears the unwrapped in-memory key cache. Reopen
    // the same files using only the persistent test Keystore and disk records.
    private fun coldReopen() {
        val other = object : ContextWrapper(ctx) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = File(baseContext.filesDir, "other-app")
        }
        PrivateDisk.init(other)
        PrivateDisk.start(ctx)
    }
    @Before fun setUp() {
        Crypto.testChipBroken = false
        PrivateDisk.start(ctx)
    }
    @After fun clean() {
        Crypto.testChipBroken = false
        PrivateDisk.init(ctx)
        assertTrue(PrivateDisk.purgeAll())
    }

    @Test fun firstPrivateWriteAndSkippedPiecesNeverPutPayloadInTheVisibleFile() {
        for (name in listOf("clip-音楽.mp4", "." + "b".repeat(40) + ".parts")) {
            val f = File(root, name)
            assertEquals(-2L, open(f, 0))
            assertEquals(-2L, open(f, 1))
            assertFalse(f.exists())
            val payload = ("unique private payload ".repeat(400)).toByteArray()
            assertEquals(0L, open(f))
            write(f, 0, payload)
            assertTrue(PrivateDisk.managed(f))
            assertArrayEquals(ByteArray(payload.size), f.readBytes())
            val data = File(index(f), "pages")
            assertTrue(data.length() > payload.size)
            assertFalse(data.readBytes().toString(Charsets.ISO_8859_1).contains("unique private payload"))
            assertArrayEquals(payload, read(f, 0, payload.size + 20))
            assertEquals(0, read(f, payload.size.toLong(), 100).size)
        }
    }

    @Test fun shuffledOverlappingAndSparseWritesPreserveEveryByteAcrossColdReopen() {
        val f = File(root, "partial.bin")
        open(f)
        val rng = Random(193)
        val expected = ByteArray(9 * page + 73)
        fun patch(pos: Int, size: Int) {
            val bytes = rng.nextBytes(size)
            bytes.copyInto(expected, pos)
            write(f, pos.toLong(), bytes)
        }
        patch(9 * page, 73)
        assertArrayEquals(ByteArray(7 * page), read(f, 12, 7 * page))
        patch(page - 17, page + 41)
        patch(3 * page, page)
        repeat(60) {
            val pos = rng.nextInt(expected.size)
            patch(pos, minOf(rng.nextInt(1, page + 500), expected.size - pos))
        }
        coldReopen()
        assertEquals(expected.size.toLong(), open(f, 0))
        assertArrayEquals(expected, PrivateDisk.input(f).use { it.readBytes() })
        PrivateDisk.reader(f).use { r ->
            val data = ByteArray(100) { -1 }
            r.seek((page - 1).toLong())
            assertEquals(96, r.read(data, 2, 96))
            assertArrayEquals(expected.copyOfRange(page - 1, page + 95), data.copyOfRange(2, 98))
            assertEquals(-1, data.first().toInt())
            assertEquals(-1, data.last().toInt())
            r.seek(r.length())
            assertEquals(-1, r.read(data, 0, data.size))
        }
        PrivateDisk.media(f).use { media ->
            val buf = ByteArray(200)
            assertEquals(73, media.readAt((9 * page).toLong(), buf, 1, 100))
            assertArrayEquals(expected.takeLast(73).toByteArray(), buf.copyOfRange(1, 74))
        }
    }

    @Test fun deletionRevokesOpenReadersAndLeavesOtherDownloadsIntact() {
        val a = File(root, "first.bin")
        val b = File(root, "sibling.bin")
        val bytes = Random(39).nextBytes(page + 37)
        for (f in listOf(a, b)) PrivateDisk.encrypt(bytes.inputStream(), f)
        val firstIndex = index(a)
        assertNotEquals(firstIndex, index(b))
        PrivateDisk.reader(a).use { r ->
            assertEquals(true, PrivateDisk.destroy(a))
            assertFalse(a.exists())
            assertFalse(firstIndex.exists())
            assertTrue(runCatching { r.read(ByteArray(8), 0, 8) }.isFailure)
        }
        assertNull(PrivateDisk.destroy(a))
        coldReopen()
        assertArrayEquals(bytes, read(b, 0, bytes.size))
    }

    @Test fun damagedPageFailsClosedInsteadOfReturningPartialContent() {
        val f = File(root, "damaged")
        PrivateDisk.encrypt(Random(7).nextBytes(page).inputStream(), f)
        RandomAccessFile(File(index(f), "pages"), "rw").use { raf ->
            raf.seek(100)
            val old = raf.read()
            raf.seek(100)
            raf.write(old xor 1)
        }
        coldReopen()
        assertTrue(runCatching { read(f, 0, page) }.isFailure)
        assertTrue(runCatching { write(f, 17, byteArrayOf(1)) }.isFailure)
        assertEquals(true, PrivateDisk.destroy(f))
    }

    @Test fun legacyPrivateFilesMigrateBeforeFirstWriteAndSurviveRename() {
        val f = File(root, "legacy.zip")
        val original = Random(92).nextBytes(page + 4096)
        f.writeBytes(original)
        assertEquals(-1L, open(f, 0))
        assertFalse(PrivateDisk.managed(f))
        assertEquals(original.size.toLong(), open(f, 1))
        assertTrue(PrivateDisk.managed(f))
        assertArrayEquals(ByteArray(original.size), f.readBytes())
        val patch = byteArrayOf(101, 102, 103, 104)
        write(f, (page - 2).toLong(), patch)
        patch.copyInto(original, page - 2)
        val moved = File(root, "renamed.zip")
        assertTrue(f.renameTo(moved))
        coldReopen()
        assertArrayEquals(original, read(moved, 0, original.size))
        assertFalse(root.listFiles().orEmpty().any { it.name.endsWith(".sw19migrate") })
    }

    @Test fun orphanedKeysAndInterruptedCopiesAreCleanedWithoutLosingLiveContent() {
        val live = File(root, "live")
        val lost = File(root, "interrupted")
        val payload = Random(9).nextBytes(100)
        for (f in listOf(live, lost)) PrivateDisk.encrypt(payload.inputStream(), f)
        val orphan = index(lost)
        assertTrue(lost.delete())
        coldReopen()
        assertFalse(orphan.exists())
        assertArrayEquals(payload, read(live, 0, payload.size))
        val partial = File(root, "copy")
        val source = object : InputStream() {
            override fun read(): Int = throw IOException("test read error")
        }
        assertTrue(runCatching { PrivateDisk.encrypt(source, partial) }.isFailure)
        assertFalse(partial.exists())
        assertEquals(1, pages.listFiles().orEmpty().size)
        assertEquals(true, PrivateDisk.destroy(live))
        assertTrue(PrivateDisk.purgeAll())
        assertFalse(pages.exists())
        assertTrue(PrivateDisk.purgeAll())
    }

    @Test fun unavailableKeystoreNeverFallsBackToPlaintextAndAllowsRetry() {
        val f = File(root, "ready")
        val payload = Random(10).nextBytes(72)
        PrivateDisk.encrypt(payload.inputStream(), f)
        coldReopen()
        Crypto.testChipBroken = true
        try {
            assertTrue(runCatching { open(f, 0) }.isFailure)
            assertTrue(runCatching { read(f, 0, payload.size) }.isFailure)
            assertEquals(false, PrivateDisk.destroy(f))
            assertTrue(f.isFile)
            assertFalse(PrivateDisk.purgeAll())
            assertArrayEquals(ByteArray(payload.size), f.readBytes())
        } finally { Crypto.testChipBroken = false }
        assertArrayEquals(payload, read(f, 0, payload.size))
        assertEquals(true, PrivateDisk.destroy(f))
        assertFalse(f.exists())
    }

    @Test fun failedNewAllocationCanRetryAfterRecovery() {
        val f = File(root, "new")
        Crypto.testChipBroken = true
        try { assertTrue(runCatching { open(f) }.isFailure) }
        finally { Crypto.testChipBroken = false }
        coldReopen()
        assertEquals(0L, open(f))
        write(f, 0, byteArrayOf(88))
        assertArrayEquals(byteArrayOf(88), read(f, 0, 1))
    }

    @Test fun retiringAPartsFileRemovesItsKeyAndDoesNotTouchRegularFiles() {
        val part = File(root, "." + "a".repeat(40) + ".parts")
        val sibling = File(root, "video.mp4")
        val payload = Random(4).nextBytes(page + 12)
        for (f in listOf(part, sibling)) {
            open(f)
            write(f, 0L, payload)
        }
        val slot = index(part)
        assertEquals(0L, open(part, 3))
        assertFalse(part.exists())
        assertFalse(slot.exists())
        assertEquals(0L, open(part, 3))
        assertTrue(runCatching { open(sibling, 3) }.isFailure)
        assertArrayEquals(payload, read(sibling, 0, payload.size))
    }

    @Test fun importsEncryptBeforeCommitAndRefuseSilentExternalMoves() {
        val source = File(ctx.filesDir, "public-import")
        val payload = Random(31).nextBytes(80001)
        source.writeBytes(payload)
        val target = File(root, ".abc.parts")
        val moved = File(root, "renamed")
        assertEquals(2, PrivateDisk.moveNative(path(source), path(target), 1))
        assertArrayEquals(payload, source.readBytes())
        assertArrayEquals(ByteArray(payload.size), target.readBytes())
        assertEquals(0, PrivateDisk.moveNative(path(target), path(moved), 1))
        assertFalse(target.exists())
        assertTrue(runCatching { PrivateDisk.moveNative(path(moved), path(File(ctx.filesDir,"outside")),0) }.isFailure)
        coldReopen()
        assertArrayEquals(payload, PrivateDisk.input(moved).use { it.readBytes() })
        assertEquals(0, PrivateDisk.moveNative(path(source), path(target), 0))
        assertFalse(source.exists())
        assertArrayEquals(payload, PrivateDisk.input(target).use { it.readBytes() })
    }

    @Test fun failedImportKeepsOriginalAndDoesNotTruncateDestination() {
        val source = File(ctx.filesDir, "original").apply { writeText("keep source") }
        val target = File(root, "collision").apply { writeText("keep target") }
        assertTrue(runCatching { PrivateDisk.moveNative(path(source), path(target), 0) }.isFailure)
        assertEquals("keep target", target.readText())
        val other = File(root, "other")
        Crypto.testChipBroken = true
        try {
            assertTrue(runCatching { PrivateDisk.moveNative(path(source), path(other), 0) }.isFailure)
            assertFalse(other.exists())
            assertEquals("keep source", source.readText())
        } finally { Crypto.testChipBroken = false }
    }

    @Test fun nonPrivateWritesAndNativeDeletesFailClosed() {
        val publicDir = Files.createTempDirectory("public-folder").toFile()
        try {
            val outside = File(publicDir, "shared")
            assertTrue(runCatching { open(outside) }.isFailure)
            assertFalse(outside.exists())
            outside.writeText("shared")
            assertTrue(runCatching { open(outside, 1) }.isFailure)
            assertEquals(-1L, open(outside, 0))
            val parts = File(publicDir, ".test.parts").apply { writeText("original") }
            assertTrue(runCatching { open(parts, 3) }.isFailure)
            assertTrue(runCatching { PrivateDisk.moveNative(path(outside),path(parts),0) }.isFailure)
            assertEquals("original", parts.readText())
            assertNull(PrivateDisk.destroy(outside))
            assertEquals("shared", outside.readText())
            assertTrue(runCatching { open(File(ctx.filesDir, "DownloadsOther/file"), 2) }.isFailure)
            val old = Store.oldPrivateRoot(ctx)
            if (old != null) {
                val legacy = File(old, "old")
                assertEquals(-1L, open(legacy, 0))
                assertTrue(runCatching { open(legacy) }.isFailure)
            }
        } finally { publicDir.deleteRecursively() }
    }
}
