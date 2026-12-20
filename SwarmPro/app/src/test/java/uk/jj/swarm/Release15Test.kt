// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uk.jj.swarm.engine.TFile
import uk.jj.swarm.ui.FileList
import uk.jj.swarm.ui.FileSort
import uk.jj.swarm.ui.FileStatus
import uk.jj.swarm.ui.Pictures
import java.io.ByteArrayOutputStream
import java.io.File

/** Swarm Pro 1.5: the Files tab's filters, sort and one-tap actions, sealed and deleted file records, and pictures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Release15Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Application>()

    private val files = listOf(
        TFile(0, "Show/Season 1/Episode 10.mkv", 900, 900, 4),                 // done
        TFile(1, "Show/Season 1/Episode 2.mkv", 1000, 400, 4),                 // downloading
        TFile(2, "Show/Season 1/Episode 3.mkv", 1100, 0, 4),                   // not started
        TFile(3, "Show/Extras/cover.jpg", 50, 50, 4),                         // done picture
        TFile(4, "Show/Extras/back.PNG", 60, 0, 0),                           // skipped picture
        TFile(5, "Show/Extras/poster.webp", 70, 0, 0, gone = "sealed"),       // sealed into the vault
        TFile(6, "Show/readme.txt", 5, 5, 7),                                 // done, was "first"
        TFile(7, "Show/Soundtrack/01 Theme.flac", 300, 30, 7),                // downloading first
    )

    @Test fun statusOfEachFile() {
        assertEquals(listOf(FileStatus.DONE, FileStatus.DOWNLOADING, FileStatus.NOT_STARTED, FileStatus.DONE, FileStatus.SKIPPED, FileStatus.SKIPPED, FileStatus.DONE, FileStatus.DOWNLOADING),
            files.map { FileList.status(it) })
        assertEquals(FileStatus.DONE, FileList.status(TFile(9, "empty.txt", 0, 0, 4)))   // an empty file is never "downloading"
        assertEquals(40, FileList.percent(files[1]))
    }

    @Test fun filtersCombineAcrossEveryFile() {
        fun idx(q: FileList.Query) = FileList.apply(files, q).map { it.index }
        assertEquals((0..7).toList(), idx(FileList.Query()))
        assertEquals(listOf(0, 3, 6), idx(FileList.Query(status = FileStatus.DONE)))
        assertEquals(listOf(4, 5), idx(FileList.Query(status = FileStatus.SKIPPED)))
        assertEquals(listOf(2), idx(FileList.Query(status = FileStatus.NOT_STARTED)))
        assertEquals(listOf(1, 7), idx(FileList.Query(status = FileStatus.DOWNLOADING)))
        assertEquals(listOf(3, 4, 5), idx(FileList.Query(type = "Pictures")))
        assertEquals(listOf(4, 5), idx(FileList.Query(type = "Pictures", status = FileStatus.SKIPPED)))
        assertEquals(listOf(7), idx(FileList.Query(type = "Music")))
        assertEquals(listOf(6), idx(FileList.Query(type = "Other")))
        // search: every word, any order, any case, name or folder
        assertEquals(listOf(0, 1, 2), idx(FileList.Query(text = "episode SEASON  ")))
        assertEquals(listOf(3, 4, 5), idx(FileList.Query(text = "extras")))
        assertEquals(listOf(7), idx(FileList.Query(text = "theme 01")))
        assertEquals(emptyList<Int>(), idx(FileList.Query(text = "nothing like this")))
    }

    @Test fun sortsAndReverses() {
        fun names(s: FileSort, desc: Boolean = FileList.startsDescending(s)) = FileList.apply(files, FileList.Query(sort = s, desc = desc)).map { FileList.name(it) }
        // names the way people read them: Episode 2 before Episode 10
        assertEquals(listOf("01 Theme.flac", "back.PNG", "cover.jpg", "Episode 2.mkv", "Episode 3.mkv", "Episode 10.mkv", "poster.webp", "readme.txt"), names(FileSort.NAME))
        assertEquals(names(FileSort.NAME).reversed(), names(FileSort.NAME, true))
        assertEquals("Episode 3.mkv", names(FileSort.SIZE).first())                  // biggest first to start with
        assertEquals("readme.txt", names(FileSort.SIZE, false).first())
        assertTrue(FileList.startsDescending(FileSort.PROGRESS))
        val byProgress = FileList.apply(files, FileList.Query(sort = FileSort.PROGRESS, desc = true))
        assertEquals(1.0, byProgress.first().let { it.done.toDouble() / it.size }, 0.0)
        assertEquals(0L, byProgress.last().done)
        assertEquals(listOf("Video", "Video", "Video", "Music", "Pictures", "Pictures", "Pictures", "Other"),
            FileList.apply(files, FileList.Query(sort = FileSort.TYPE)).map { FileList.typeOf(it.path) })
        assertEquals((0..7).toList(), FileList.apply(files, FileList.Query(sort = FileSort.ORDER)).map { it.index })
        assertEquals((7 downTo 0).toList(), FileList.apply(files, FileList.Query(sort = FileSort.ORDER, desc = true)).map { it.index })
        assertEquals("Biggest first", FileList.describe(FileSort.SIZE, true))
        assertEquals("Name, A to Z", FileList.describe(FileSort.NAME, false))
        assertEquals("Torrent order", FileList.describe(FileSort.ORDER, false))
        assertTrue(FileList.natural("Episode 2", "Episode 10") < 0)
        assertTrue(FileList.natural("episode 02", "Episode 2") == 0)
        assertTrue(FileList.natural("a", "ab") < 0)
    }

    @Test fun oneTapActionsWorkOnWhatIsShowingAndLeaveSealedFilesAlone() {
        val pics = FileList.apply(files, FileList.Query(type = "Pictures"))
        assertEquals(listOf(4), FileList.toDownload(pics).map { it.index })            // the sealed poster is left out
        assertEquals(listOf(3), FileList.toSkip(pics).map { it.index })
        assertEquals(listOf(4), FileList.toDownload(files).map { it.index })                 // every skipped file but the sealed one
        assertEquals(listOf(0, 1, 2, 3, 6, 7), FileList.toSkip(files).map { it.index })
        // Download first: not for finished files, files already first, or sealed ones
        assertEquals(listOf(1, 2, 4), FileList.toFirst(files).map { it.index })
        assertEquals("sealed in vault", FileList.stateText(files[5]))
        assertEquals("skipped", FileList.stateText(files[4]))
        assertEquals("10% · first", FileList.stateText(files[7]))
        assertEquals("done", FileList.stateText(files[6]))
    }

    @Test fun chipCountsFollowTheOtherFilters() {
        val q = FileList.Query(type = "Pictures")
        val sc = FileList.statusCounts(files, q)
        assertEquals(3, sc[FileStatus.ALL]); assertEquals(1, sc[FileStatus.DONE]); assertEquals(2, sc[FileStatus.SKIPPED]); assertEquals(0, sc[FileStatus.DOWNLOADING])
        val tc = FileList.typeCounts(files, FileList.Query(status = FileStatus.DONE))
        assertEquals(listOf("Video" to 1, "Music" to 0, "Pictures" to 1, "Other" to 1), tc)   // only the types this torrent has
        assertEquals(listOf("Video" to 3, "Music" to 1, "Pictures" to 3, "Other" to 1), FileList.typeCounts(files, FileList.Query()))
    }

    @Test fun sealedAndDeletedFilesAreRemembered() {
        Prefs.init(ctx)
        val db = Db.get(ctx)
        val h = "aa".repeat(20)
        db.markGone(h, 3, "sealed"); db.markGone(h, 5, "deleted")
        db.setMoved(h, 7, "/orig/x.mkv", "/now/x.mkv")
        assertEquals(mapOf(3 to "sealed", 5 to "deleted"), db.goneFiles(h))
        assertEquals(listOf(Triple(h, 7, "/now/x.mkv")), db.movedFiles().filter { it.first == h })   // never mistaken for a moved file
        db.forgetGone(h, listOf(3, 7))
        assertEquals(mapOf(5 to "deleted"), db.goneFiles(h))
        assertEquals(1, db.movedFiles().count { it.first == h })                                    // a moved file's record is kept
        db.forgetOrigins(h)
        assertTrue(db.goneFiles(h).isEmpty())
    }

    private fun picture(w: Int, h: Int, format: Bitmap.CompressFormat): ByteArray {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(b).drawColor(Color.rgb(200, 120, 40))
        return ByteArrayOutputStream().also { b.compress(format, 90, it) }.toByteArray()
    }

    @Test fun picturesDecodeInMemoryAtAFittingSize() {
        val png = picture(3000, 1500, Bitmap.CompressFormat.PNG)
        val big = Pictures.decodeAny(null, png, 1024)
        assertNotNull(big); assertTrue("too big: ${big!!.width}", big.width <= 1024 && big.height <= 1024); assertTrue(big.width >= 512)
        val f = File(ctx.cacheDir, "photo.jpg").apply { writeBytes(picture(400, 300, Bitmap.CompressFormat.JPEG)) }
        val small = Pictures.decodeAny(f, null, 2560)
        assertNotNull(small); assertEquals(400, small!!.width)
        assertNull(Pictures.decodeAny(null, "not a picture".toByteArray(), 512))
        assertTrue(Pictures.isPicture("x.HEIC") && Pictures.isPicture("a.jpeg") && !Pictures.isPicture("film.mkv"))
        // previews are named by file and change when the file does
        val k1 = Pic(f, null).key; f.writeBytes(picture(410, 300, Bitmap.CompressFormat.JPEG)); f.setLastModified(f.lastModified() + 5000)
        assertFalse(k1 == Pic(f, null).key)
    }

    @Test fun previewsAreWipedWhenSwarmProLocks() {
        val before = Pictures.generation.value
        Prefs.init(ctx); AppLock.init(ctx); Prefs.setB("lockOn", true)
        try { AppLock.lock() } finally { Prefs.setB("lockOn", false); AppLock.locked.value = false }
        assertTrue(Pictures.generation.value > before)
    }
}
