package app.videoslowmo

import android.net.Uri
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Layout check for different screen shapes: opens the editor with a short clip, walks down the page
 * and into the dialogs and Tap to mark, checks that every key control can be scrolled into view and
 * is displayed, and saves a screenshot of each step (name prefix comes from the `profile` argument).
 */
@OptIn(ExperimentalTestApi::class)
class LayoutTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val instr = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instr)
    private val profile = InstrumentationRegistry.getArguments().getString("profile") ?: "default"

    private fun shot(name: String) {
        val dir = File(instr.targetContext.getExternalFilesDir(null), "layout")
        dir.mkdirs()
        device.takeScreenshot(File(dir, "${profile}_$name.png"))
    }

    private fun has(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    /** For dialogs and the fixed header, which don't scroll. */
    private fun shown(text: String) {
        rule.onNodeWithText(text).assertIsDisplayed()
    }

    private fun visible(text: String) {
        rule.onNodeWithText(text).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun layoutWorksOnThisScreen() {
        val out = File(instr.targetContext.cacheDir, "demo_clip.mp4")
        instr.context.assets.open("demo_clip.mp4").use { i -> out.outputStream().use { i.copyTo(it) } }
        rule.runOnUiThread { ViewModelProvider(rule.activity)[MainViewModel::class.java].loadVideo(Uri.fromFile(out)) }

        rule.waitUntilExactlyOneExists(hasText("Got it").or(hasText("Decide later")), 60_000)
        if (has("Got it")) {
            shot("1_tips")
            rule.onNodeWithText("Got it").assertIsDisplayed()
            rule.onNodeWithText("Got it").performClick()
        }
        rule.waitUntilExactlyOneExists(hasText("Decide later"), 30_000)
        shot("2_method_prompt")
        shown("Find them automatically")
        shown("I'll mark them by hand")
        shown("Decide later")
        rule.onNodeWithText("Decide later").performClick()
        rule.waitForIdle()

        shot("3_top")
        shown("Tips")
        shown("Change video")
        visible("Slow down the jumps")
        shot("4_slow_down_card")
        visible("Find jumps")
        visible("Export video")
        shot("5_export")
        visible("Settings for this video")
        shot("6_bottom")

        visible("Tap to mark")
        rule.onNodeWithText("Tap to mark").performClick()
        rule.waitUntilExactlyOneExists(hasText("Slow down here"), 15_000)
        shot("7_tap_mode")
        visible("Slow down here")
        visible("Start marking")
        rule.onNodeWithText("Start marking").performScrollTo()
        shot("8_tap_controls")
    }
}
