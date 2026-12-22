// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uk.jj.swarm.secure.Argon2
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.Vault
import java.io.File
import java.nio.file.Files

/**
 * Swarm Pro 1.6, with the real app: press and hold in the vault to pick files, Select all showing, sort them into a
 * new folder, filter by type, delete several at once, and the one-time notice after the first seal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VaultSelectUiTest {
    companion object { @BeforeClass @JvmStatic fun native() { NativeLib.load(); MainActivity.openingOff = true } }

    private val tmp: File = Files.createTempDirectory("swarmvault").toFile()
    private val setup = object : ExternalResource() {
        override fun before() {
            NativeLib.load() // Robolectric may continue with the next method after a class-level assumption.
            val ctx = ApplicationProvider.getApplicationContext<Application>()
            uk.jj.swarm.ui.Pictures.work = kotlinx.coroutines.Dispatchers.Main
            Prefs.init(ctx); AppLock.init(ctx)
            Prefs.setS("baseDir", File(tmp, "Download/Swarm").absolutePath); Prefs.setB("wifiOnly", false)
            Prefs.setI("vpnMode", 0); Prefs.setI("minFreeMb", 0); Prefs.setB("onboarded", true)
            Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
            AppLock.turnOn("8642")
            Vault.wipe(ctx)
            for ((n, size) in listOf("Holiday film.mp4" to 9000, "Second film.mkv" to 7000, "Song.mp3" to 3000, "Notes.pdf" to 500)) {
                val f = File(tmp, "in/$n").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(size) { it.toByte() }) }
                Vault.add(ctx, f, "")
            }
            Vault.list(ctx).first { it.name == "Notes.pdf" }.let { Vault.setFolder(ctx, it, "Films") }   // a folder to pick
            Prefs.setB("sealNoticeSeen", false); Ui.sealNotice.value = false
        }
    }
    private val rule = createAndroidComposeRule<MainActivity>()
    @get:Rule val chain: RuleChain = RuleChain.outerRule(setup).around(rule)
    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()

    private fun see(text: String, seconds: Int = 15) = rule.waitUntil(seconds * 1000L) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    private fun gone(text: String) = rule.waitUntil(10000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isEmpty() }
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

    @Test fun pickManyThenSortAndDelete() {
        Ui.go.value = "vault"; see("Holiday film.mp4"); see("4 files"); shot("v16-vault")

        // Press and hold starts picking with that file
        rule.onNodeWithText("Holiday film.mp4").performTouchInput { longClick() }
        see("1 selected"); see("To folder"); shot("v16-picking")
        rule.onNodeWithText("Second film.mkv").performClick(); see("2 selected")

        // Into a new folder
        rule.onNodeWithText("To folder").performClick(); see("Move 2 files to a folder"); see("New folder…")
        rule.onNodeWithText("Films").performClick(); shot("v16-folder")
        rule.onNodeWithText("Move").performClick()
        gone("2 selected"); rule.waitForIdle()
        assertEquals(3, Vault.list(ctx).count { it.folder == "Films" })

        // Folder chip, then a type filter, then Select all showing picks just what's showing
        see("Films 3"); rule.onNodeWithText("Films 3").performClick(); see("3 files"); gone("Song.mp3")
        rule.onNodeWithText("Films 3").performClick(); see("Song.mp3")
        rule.onNodeWithText("Video 2").performClick(); gone("Song.mp3")
        rule.onNodeWithText("Holiday film.mp4").performTouchInput { longClick() }; see("1 selected")
        rule.onNodeWithText("Select all showing").performClick(); see("2 selected")
        rule.onAllNodesWithText("Delete").onFirst().performClick(); see("Delete 2 files?"); shot("v16-delete")
        rule.onNodeWithText("DELETE").performClick()   // the dialog's button
        gone("2 selected"); rule.waitForIdle()
        assertEquals(setOf("Song.mp3", "Notes.pdf"), Vault.list(ctx).map { it.name }.toSet())
        assertTrue(Vault.root(ctx).listFiles()!!.size == 4)   // two records each, nothing else left
    }

    @Test fun theFirstSealNoticeOpensTheVault() {
        Ui.sealNotice.value = true
        see("Your download is in the vault"); shot("v16-notice")
        rule.onNodeWithText("Open the vault").performClick()
        see("Holiday film.mp4")
        assertTrue(Prefs.getB("sealNoticeSeen", false))
    }
}
