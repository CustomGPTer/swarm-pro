// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.engine.PendingDelete
import uk.jj.swarm.secure.PrivateDisk
import uk.jj.swarm.secure.SecureFiles
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PendingDeleteTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Application>()
    private val journal get() = File(ctx.filesDir, "pending-delete.txt")
    private val root get() = Store.privateRoot(ctx)
    private fun fresh() = PendingDelete(ctx, journal)

    @Before fun setup() {
        PrivateDisk.init(ctx)
        Prefs.init(ctx)
        AppLock.init(ctx)
    }

    @Test fun unchangedFilesRetryAndAreCheckedOnDisk() {
        val plain = File(root, "original\nvideo.mp4").apply { writeText("legacy") }
        val marker = File(root, ".abc.parts")
        PrivateDisk.encrypt("sample".byteInputStream(), marker)
        assertTrue(fresh().remember(listOf(plain, marker)))
        assertTrue(SecureFiles.isEncrypted(journal))
        assertFalse(String(journal.readBytes(), Charsets.ISO_8859_1).contains("video.mp4"))
        assertTrue(fresh().finish(emptySet()))
        assertFalse(marker.exists())
        assertFalse(plain.exists())
        assertFalse(journal.exists())
        assertTrue(root.listFiles()!!.none { it.name.startsWith(".swarm-wipe-") })
    }

    @Test fun replacedOrModifiedOriginalIsNeverRetried() {
        val changed = File(root, "changed").apply { writeText("old") }
        val replaced = File(root, "replaced").apply { writeText("old") }
        assertTrue(fresh().remember(listOf(changed, replaced)))
        val originalTime = replaced.lastModified()
        Files.move(replaced.toPath(), File(root, "moved").toPath())
        replaced.writeText("new")
        replaced.setLastModified(originalTime)
        changed.writeText("different contents")
        assertFalse(fresh().finish(emptySet()))
        assertEquals("new", replaced.readText())
        assertEquals("different contents", changed.readText())
        assertEquals("old", File(root, "moved").readText())
    }

    @Test fun legacyAndAutoUpgradedPathListsAreNeverExecuted() {
        val survivor = File(root, "survivor").apply { writeText("keep") }
        journal.writeText(survivor.absolutePath + "\n")
        assertFalse(fresh().finish(emptySet()))
        assertEquals("keep", survivor.readText())
        journal.writeText(survivor.absolutePath + "\n")
        assertEquals(1, SecureFiles.upgrade(ctx, listOf(journal)))
        assertFalse(fresh().finish(emptySet()))
        assertEquals("keep", survivor.readText())
    }

    @Test fun activeOrUnresolvedOwnershipPreventsRetry() {
        val keep = File(root, "already-owned").apply { writeText("keep") }
        val delayed = File(root, "unknown").apply { writeText("wait") }
        assertTrue(fresh().remember(listOf(keep, delayed)))
        assertFalse(fresh().finish(setOf(keep.absolutePath), uncertain = true))
        assertEquals("wait", delayed.readText())
        assertTrue(fresh().finish(emptySet()))
        assertFalse(delayed.exists())
        assertEquals("keep", keep.readText())
    }

    @Test fun redirectedParentAndPathsOutsideDownloadsAreRejected() {
        val safe = File(ctx.filesDir, "secure/another-file").apply { writeText("private") }
        assertFalse(fresh().remember(listOf(safe)))
        val folder = File(root, "album").apply { mkdirs() }
        val file = File(folder, "movie").apply { writeText("sample") }
        assertTrue(fresh().remember(listOf(file)))
        val moved = File(root, "moved-album")
        Files.move(folder.toPath(), moved.toPath())
        Files.createSymbolicLink(folder.toPath(), moved.toPath())
        assertFalse(fresh().finish(emptySet()))
        assertEquals("sample", File(moved, "movie").readText())
        assertEquals("private", safe.readText())
        assertFalse(fresh().remember(listOf(File(root, "../secure/another-file"))))
    }

    @Test fun tamperedReceiptDoesNotDeleteTheFile() {
        val file = File(root, "movie").apply { writeText("keep") }
        assertTrue(fresh().remember(listOf(file)))
        val payload = SecureFiles.read(ctx, journal)
        payload[payload.lastIndex] = (payload.last().toInt() xor 1).toByte()
        SecureFiles.write(ctx, journal, payload)
        assertFalse(fresh().finish(emptySet()))
        assertEquals("keep", file.readText())
    }
}
