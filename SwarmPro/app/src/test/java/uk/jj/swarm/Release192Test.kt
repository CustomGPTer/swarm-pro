// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import uk.jj.swarm.secure.Argon2
import uk.jj.swarm.secure.Keyring

/** Version 1.9.2: each of these failed on 1.9.1. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Release192Test {
    @get:Rule val ui = createEmptyComposeRule()
    private val ctx get() = ApplicationProvider.getApplicationContext<Application>()
    private var shown: ActivityScenario<*>? = null

    @After fun tidy() { shown?.close(); if (Keyring.configured) { AppLock.locked.value = false; Keyring.destroy() } }

    /** Every key is on screen, or can be scrolled to, is big enough to hit, and unlocks. */
    private fun keypad(keyIsAtLeast: Int = 48) {
        prepareExistingInstall(ctx)
        Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
        AppLock.turnOn("2580"); AppLock.lock()
        // Only the debug configuration provides the Compose test activity manifest.
        // Register this host in Robolectric alone. The release manifest stays unchanged.
        shadowOf(ctx.packageManager).addActivityIfNotPresent(android.content.ComponentName(ctx, ComponentActivity::class.java))
        val s = ActivityScenario.launch(ComponentActivity::class.java); shown = s
        s.onActivity { it.setContentView(ComposeView(it).apply { setContent { LockScreen() } }) }
        ui.waitForIdle()
        for (k in listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "Delete")) {
            val key = ui.onNodeWithContentDescription(k)
            try { key.performScrollTo() } catch (_: AssertionError) { }
            key.assertIsDisplayed().assertHeightIsAtLeast(keyIsAtLeast.dp)
            val shownPart = key.fetchSemanticsNode().boundsInRoot
            assertTrue("$k is cut off: ${shownPart.height} of ${key.fetchSemanticsNode().size.height}", key.fetchSemanticsNode().size.height - shownPart.height < 2)
        }
        for (k in "2580") { val key = ui.onNodeWithContentDescription("$k"); try { key.performScrollTo() } catch (_: AssertionError) { }; key.performClick() }
        ui.waitUntil(10_000) { shadowOf(Looper.getMainLooper()).idle(); !AppLock.locked.value }
    }
    @Test @Config(qualifiers = "w360dp-h480dp") fun everyPinKeyCanBeReachedOnAShortScreen() = keypad()
    @Test @Config(qualifiers = "w720dp-h340dp-land") fun everyPinKeyCanBeReachedSideways() = keypad()
    @Test @Config(qualifiers = "w400dp-h380dp") fun everyPinKeyCanBeReachedInSplitScreen() = keypad()
    @Test @Config(qualifiers = "w360dp-h780dp") fun theTallLayoutKeepsItsBigKeys() = keypad(72)
}
