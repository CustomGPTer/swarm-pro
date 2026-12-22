// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.geometry.Offset
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentInfo
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uk.jj.swarm.engine.Engine
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/**
 * Swarm Pro 1.5, with the real app and the real engine: a torrent with films, two photos and a text file downloads from
 * a local seeder, then its Files tab is filtered, sorted and changed with Download all, Skip all and Select, its
 * pictures open as a grid and in the viewer, and the side menu's Pictures screen lists them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FilesPicturesUiTest {
    companion object { @BeforeClass @JvmStatic fun native() { NativeLib.load(); MainActivity.openingOff = true } }

    private val tmp: File = Files.createTempDirectory("swarmfiles").toFile()
    private val setup = object : ExternalResource() {
        override fun before() {
            val ctx = ApplicationProvider.getApplicationContext<Application>()
            // The desktop graphics library used by these tests can only draw on the main thread.
            uk.jj.swarm.ui.Pictures.work = kotlinx.coroutines.Dispatchers.Main
            prepareExistingInstall(ctx)
        prepareLocalNetwork(ctx)
            Prefs.setS("baseDir", File(tmp, "Download/Swarm").absolutePath); Prefs.setB("privateDownloads", true); Prefs.setB("wifiOnly", false)
            Prefs.setI("vpnMode", 0); Prefs.setI("minFreeMb", 0); Prefs.setB("addTrackers", false); Prefs.setB("onboarded", true); Prefs.setI("seedMode", 2)
        }
    }
    private val rule = createAndroidComposeRule<MainActivity>()
    @get:Rule val chain: RuleChain = RuleChain.outerRule(setup).around(rule)

    private fun see(text: String, seconds: Int = 15) {
        try { rule.waitUntil(seconds * 1000L) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() } }
        catch (e: Throwable) { println("NOT FOUND: $text\n" + rule.onAllNodes(androidx.compose.ui.test.isRoot()).fetchSemanticsNodes().joinToString("\n") { n -> dump(n, 0) }); shot("fail-" + text.take(20).replace(Regex("[^A-Za-z0-9]"), "_")); throw e }
    }
    private fun dump(n: androidx.compose.ui.semantics.SemanticsNode, d: Int): String {
        val t = n.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.Text) { null }?.joinToString() ?: ""
        val c = n.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription) { null }?.joinToString() ?: ""
        return "  ".repeat(d) + "[$t|$c]" + n.children.joinToString("") { "\n" + dump(it, d + 1) }
    }
    private fun gone(text: String) = rule.waitUntil(10000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isEmpty() }
    private fun waitFor(what: String, seconds: Int, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(200); rule.waitForIdle() }
        throw AssertionError("Timed out waiting for: $what")
    }
    private fun top(text: String) = rule.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top
    private fun shot(name: String) {
        val dir = System.getProperty("swarm.shots") ?: return
        try {
            rule.waitForIdle()
            rule.runOnUiThread {
                val dlg = org.robolectric.shadows.ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
                val v = dlg?.window?.decorView ?: rule.activity.window.decorView
                val bmp = Bitmap.createBitmap(maxOf(1, v.width), maxOf(1, v.height), Bitmap.Config.ARGB_8888)
                v.draw(Canvas(bmp))
                File(dir).mkdirs(); File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        } catch (t: Throwable) { println("shot $name failed: $t") }
    }
    private fun photo(w: Int, h: Int, c: Int, f: Bitmap.CompressFormat): ByteArray {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(b).apply { drawColor(c); drawCircle(w / 2f, h / 2f, h / 3f, Paint().apply { color = android.graphics.Color.WHITE }) }
        return ByteArrayOutputStream().also { b.compress(f, 90, it) }.toByteArray()
    }

    @Test fun filesTabAndPictures() {
        org.robolectric.shadows.ShadowLog.stream = System.out
        // Pictures are drawn on the main thread: the desktop graphics library must first be used there.
        var beach = ByteArray(0); var sunset = ByteArray(0)
        rule.runOnUiThread {
            beach = photo(800, 600, android.graphics.Color.rgb(30, 120, 200), Bitmap.CompressFormat.JPEG)
            sunset = photo(600, 400, android.graphics.Color.rgb(230, 110, 40), Bitmap.CompressFormat.PNG)
        }
        val folder = File(tmp, "seed/Holiday Pack").apply { mkdirs() }
        File(folder, "Day 2.mkv").writeBytes(Random(2).nextBytes(300_000))
        File(folder, "Day 10.mkv").writeBytes(Random(10).nextBytes(500_000))
        File(folder, "Photos").mkdirs()
        File(folder, "Photos/beach.jpg").writeBytes(beach)
        File(folder, "Photos/sunset.png").writeBytes(sunset)
        File(folder, "notes.txt").writeBytes("Packing list".toByteArray())
        val ti = TorrentInfo.bdecode(TorrentBuilder().path(folder).creator("test").generate().entry().bencode())
        val seeder = SessionManager(false)
        try {
            val sp = SettingsPack().listenInterfaces("127.0.0.1:0"); sp.setEnableDht(false); sp.setEnableLsd(false); sp.setBoolean(org.libtorrent4j.swig.settings_pack.bool_types.enable_ip_notifier.swigValue(), false)
            seeder.start(SessionParams(sp)); seeder.resume(); seeder.download(ti, folder.parentFile)
            waitFor("seeder ready", 30) { seeder.find(ti.infoHash())?.status()?.isSeeding == true }
            val port = SessionHandle(seeder.swig()).listenPort
            waitFor("engine ready", 30) { Engine.ready.value }
            val hash = Engine.addMagnet("magnet:?xt=urn:btih:${ti.infoHash().toHex()}&dn=Holiday+Pack&x.pe=127.0.0.1:$port", "test")!!
            waitFor("download complete", 120) { Engine.torrents.value.firstOrNull { it.hash == hash }?.completed == true }
            fun file(name: String) = Engine.files(hash).first { it.path.endsWith(name) }

            // the Files tab: status and type chips with counts
            Ui.openHash.value = hash; see("Info-hash")
            rule.onNodeWithText("Files").performClick()
            see("Done 5"); see("Downloading 0"); see("Skipped 0"); see("Pictures 2"); see("Video 2"); see("5 files"); see("Torrent order")
            shot("15-01-files")

            // only the pictures, then Skip all and Download all change just those two
            rule.onNodeWithText("Pictures 2").performClick(); see("2 of 5 files")
            rule.onNodeWithText("Skip all").performClick()
            see("Skipped 2"); shot("15-02-pictures-skipped")   // (snackbars pass in no time under the test clock, so the message itself is not checked here)
            waitFor("pictures skipped", 10) { file("beach.jpg").priority == 0 && file("sunset.png").priority == 0 }
            assertTrue(file("Day 2.mkv").priority != 0 && file("notes.txt").priority != 0)
            rule.onNodeWithText("Download all").performClick()
            waitFor("pictures wanted again", 10) { file("beach.jpg").priority != 0 && file("sunset.png").priority != 0 }
            rule.onNodeWithText("All types").performClick(); see("5 files")

            // sort by name: Day 2 before Day 10; size starts biggest first
            rule.onNodeWithContentDescription("Sort files").performClick(); see("Tap the one in use again"); rule.onNodeWithText("Name").performClick()
            see("Name, A to Z"); assertTrue(top("Day 2.mkv") < top("Day 10.mkv"))
            rule.onNodeWithContentDescription("Sort files").performClick(); rule.onNodeWithText("Size").performClick()
            see("Biggest first"); assertTrue(top("Day 10.mkv") < top("Day 2.mkv")); shot("15-03-sorted")

            // search by name
            rule.onNode(hasSetTextAction()).performTextInput("beach"); see("1 of 5 files")
            rule.onNodeWithContentDescription("Clear search").performClick(); see("5 files")

            // Select: pick one by hand and skip it
            rule.onNodeWithContentDescription("Select files").performClick(); see("0 selected")
            rule.onNodeWithText("notes.txt").performClick(); see("1 selected"); shot("15-04-select")
            rule.onNodeWithText("Skip").performClick()
            waitFor("notes skipped", 10) { file("notes.txt").priority == 0 }
            gone("selected")

            // a file sealed into the vault shows as such, and Download all leaves it out
            val sunset = file("sunset.png").index
            Engine.deleteFile(hash, sunset, "sealed")
            see("sealed in vault")
            rule.onNodeWithText("Skipped 2").performClick(); see("2 of 5 files")
            rule.onNodeWithText("Download all").performClick()
            waitFor("notes wanted again", 10) { file("notes.txt").priority != 0 }
            Thread.sleep(1500)
            assertEquals(0, file("sunset.png").priority); assertEquals("sealed", file("sunset.png").gone)
            rule.onNodeWithText("Skipped 1").performClick()   // back to every status

            // the torrent's pictures as a grid, then the viewer
            rule.onNodeWithContentDescription("Pictures in this torrent").performClick(); see("Pictures in this torrent")
            rule.waitUntil(10000) { rule.onAllNodesWithContentDescription("beach.jpg").fetchSemanticsNodes().isNotEmpty() }
            Thread.sleep(1500); shot("15-05-grid")
            rule.onAllNodesWithContentDescription("beach.jpg").onFirst().performClick()
            see("1 of 2"); see("Private")
            Thread.sleep(2000); shot("15-06-viewer")
            assertTrue(rule.onAllNodesWithText("can't show this picture", substring = true).fetchSemanticsNodes().isEmpty())
            // swipe to the next picture (the sealed one says so) and back
            val viewer = rule.onNodeWithTag("picture-viewer")
            viewer.performTouchInput { swipeLeft() }; see("2 of 2"); see("sealed into the vault")
            viewer.performTouchInput { swipeRight() }; see("1 of 2"); Thread.sleep(1500); rule.waitForIdle()
            // two fingers zoom in; then one finger moves the picture instead of changing it
            viewer.performTouchInput { pinch(center - Offset(40f, 0f), center - Offset(320f, 0f), center + Offset(40f, 0f), center + Offset(320f, 0f)) }
            rule.waitForIdle(); shot("15-06b-zoomed")
            viewer.performTouchInput { swipeLeft() }; Thread.sleep(800); rule.waitForIdle()
            shot("15-06c-zoomed-moved")
            assertTrue("a zoomed picture must not swipe away", rule.onAllNodesWithText("1 of 2", substring = true).fetchSemanticsNodes().isNotEmpty())
            // double-tap fits it back, and swiping works again
            viewer.performTouchInput { doubleClick() }; Thread.sleep(800); rule.waitForIdle()
            viewer.performTouchInput { swipeLeft() }; see("2 of 2")
            viewer.performTouchInput { swipeRight() }; see("1 of 2")
            // double-tap zooms in too
            viewer.performTouchInput { doubleClick() }; Thread.sleep(800); rule.waitForIdle()
            viewer.performTouchInput { swipeLeft() }; Thread.sleep(800); rule.waitForIdle()
            assertTrue(rule.onAllNodesWithText("1 of 2", substring = true).fetchSemanticsNodes().isNotEmpty())
            rule.onNodeWithContentDescription("Close picture").performClick(); gone("1 of 2")
            Ui.go.value = "back"; rule.waitForIdle()

            // the side menu's Pictures screen
            Ui.go.value = "pictures"; see("In Swarm Pro (1)"); see("In Gallery (0)")
            Thread.sleep(1500); shot("15-07-pictures")
        } finally {
            try { Engine.stopSession() } catch (t: Throwable) { t.printStackTrace() }
            try { seeder.stop() } catch (t: Throwable) { }
        }
    }
}
