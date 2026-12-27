// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import org.junit.Assert.assertEquals
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 1.9.4: a message has to stay on screen long enough to read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class Message194Test {
    companion object { @BeforeClass @JvmStatic fun native() { NativeLib.load(); MainActivity.openingOff = true } }

    private val rule = createAndroidComposeRule<MainActivity>()
    @get:Rule val chain: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() = prepareExistingInstall(RuntimeEnvironment.getApplication())
    }).around(rule)

    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().size

    @Test fun messagesStayUntilTheyAreReadOrReplaced() {
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        Ui.say("First message")
        rule.mainClock.advanceTimeBy(2500)
        assertEquals(1, shown("First message"))
        val long = Actions.KEY_NOTE
        Ui.say(long)
        rule.mainClock.advanceTimeBy(7000)
        assertEquals(0, shown("First message"))
        assertEquals(1, shown(long))
        rule.mainClock.advanceTimeBy(6000)
        assertEquals(0, shown(long))
    }
}
