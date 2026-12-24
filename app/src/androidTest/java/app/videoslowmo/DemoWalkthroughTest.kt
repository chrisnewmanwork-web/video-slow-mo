package app.videoslowmo

import android.net.Uri
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * A paced walkthrough of the app, recorded by the "Demo video" workflow (adb screenrecord).
 * Each stage's wall-clock time is written to demo_stages.txt so captions can be added afterwards.
 * Only runs when the instrumentation argument demo=true is passed, so normal test runs skip it.
 */
@OptIn(ExperimentalTestApi::class)
class DemoWalkthroughTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val instr = InstrumentationRegistry.getInstrumentation()
    private val stages = StringBuilder()

    private fun stage(name: String) {
        stages.append(name).append(' ').append(System.currentTimeMillis()).append('\n')
        val dir = instr.targetContext.getExternalFilesDir(null)!!
        File(dir, "demo_stages.txt").writeText(stages.toString())
    }

    private fun has(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun click(text: String, scroll: Boolean = true) {
        val node = rule.onNodeWithText(text)
        if (scroll) node.performScrollTo().performClick() else node.performClick()
    }

    @Test
    fun walkthrough() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("demo") == "true")

        // Give the recorder a moment, then show the first screen.
        Thread.sleep(2_000)
        if (has("Got it")) {
            stage("tips")
            Thread.sleep(4_500)
            click("Got it", scroll = false)
        }
        stage("start")
        Thread.sleep(3_500)

        // Load the clip (the system photo picker can't be scripted).
        val out = File(instr.targetContext.cacheDir, "demo_clip.mp4")
        instr.context.assets.open("demo_clip.mp4").use { i -> out.outputStream().use { i.copyTo(it) } }
        rule.runOnUiThread {
            ViewModelProvider(rule.activity)[MainViewModel::class.java].loadVideo(Uri.fromFile(out))
        }
        rule.waitUntilExactlyOneExists(hasText("Decide later"), 60_000)
        stage("prompt")
        Thread.sleep(4_500)
        click("I'll mark them by hand", scroll = false)

        rule.waitUntilExactlyOneExists(hasText("Start marking"), 20_000)
        stage("settings")
        Thread.sleep(4_500)
        stage("tap")
        click("Start marking")
        rule.waitUntilExactlyOneExists(hasText("Slow down here"), 20_000)
        Thread.sleep(1_500)
        click("Play")
        Thread.sleep(1_800)
        click("Slow down here")
        Thread.sleep(2_000)
        if (has("Pause")) click("Pause") // may read "Play" while buffering on the slow CI emulator
        Thread.sleep(1_000)

        stage("curve")
        rule.onNodeWithText("Speed curve").performScrollTo()
        Thread.sleep(5_000)

        stage("options")
        rule.onNodeWithText("Export video").performScrollTo()
        Thread.sleep(4_000)

        click("Export video")
        stage("export")
        // The slow CI emulator may not finish inside the recording limit; carry on either way.
        val finished = try {
            rule.waitUntilExactlyOneExists(hasText("Saved to Movies/SlowMo"), 115_000)
            true
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            false
        }
        if (finished) {
            stage("done")
            Thread.sleep(4_000)
        }

        stage("save")
        rule.onNodeWithText("Settings for this video").performScrollTo()
        Thread.sleep(4_000)
        stage("end")
    }
}
