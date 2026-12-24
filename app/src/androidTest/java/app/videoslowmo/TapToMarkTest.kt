package app.videoslowmo

import android.net.Uri
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.printToString
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Drives the real app on an emulator with a real clip (a 12 s excerpt of the user's 1080p60 test
 * video): load it, switch to Tap to mark, play, tap "Slow down here" mid-playback and check that
 * the preview keeps playing and the speed curve gained a slow section.
 */
@OptIn(ExperimentalTestApi::class)
class TapToMarkTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private lateinit var vm: MainViewModel
    private lateinit var clip: Uri
    private val device get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @Before
    fun loadClip() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val out = File(instr.targetContext.cacheDir, "test_clip.mp4")
        instr.context.assets.open("test_clip.mp4").use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        clip = Uri.fromFile(out)
        rule.runOnUiThread {
            vm = ViewModelProvider(rule.activity)[MainViewModel::class.java]
            vm.loadVideo(clip)
        }
        rule.waitUntilExactlyOneExists(hasText("Play"), 30_000)
        // First-run tips show on a fresh install; dismiss them so the next prompt can appear.
        if (rule.onAllNodes(hasText("Got it")).fetchSemanticsNodes().isNotEmpty()) click("Got it", scroll = false)
        // The app asks how to find the jumps as soon as a video opens.
        waitFor("Decide later")
        click("Decide later", scroll = false)
        rule.waitForIdle()
    }

    /** Waits for a node; on timeout the failure message includes the whole UI tree, since screenshots aren't visible in the log. */
    private fun waitFor(text: String, timeoutMs: Long = 10_000) {
        try {
            rule.waitUntilExactlyOneExists(hasText(text), timeoutMs)
        } catch (e: Throwable) {
            throw AssertionError("'$text' not found. UI tree:\n" + rule.onAllNodes(isRoot()).fetchSemanticsNodes().size.toString() + " roots; " + rule.onAllNodes(isRoot())[0].printToString(60), e)
        }
    }

    /** Clicks a button that may be further down the scrolling page. */
    private fun click(text: String, scroll: Boolean = true) {
        val node = rule.onNodeWithText(text)
        if (scroll) node.performScrollTo().performClick() else node.performClick()
    }

    private fun shot(name: String) {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "shots")
        dir.mkdirs()
        device.takeScreenshot(File(dir, "$name.png"))
    }

    /** The "0:03 / 0:12 · Preview shows timing only…" line, as seconds elapsed. */
    private fun playheadSeconds(): Double {
        val node = rule.onNode(hasText(" / ", substring = true) and hasText("Preview shows timing", substring = true))
            .fetchSemanticsNode()
        val text = node.config.getOrNull(SemanticsProperties.Text)!!.joinToString("") { it.text }
        val (m, s) = text.substringBefore(" / ").trim().split(":").map { it.toDouble() }
        return m * 60 + s
    }

    @Test
    fun tappingSlowDownWhilePlayingKeepsPlaying() {
        shot("1_loaded")
        click("Tap to mark")
        waitFor("Slow down here")

        val pointsBefore = vm.state.value.points.size
        click("Play")
        waitFor("Pause")
        Thread.sleep(2_500)
        val before = playheadSeconds()
        shot("2_playing")

        click("Slow down here")
        shot("3_just_tapped")

        // Playback must still be running a moment later, and the clock must keep advancing.
        Thread.sleep(3_000)
        rule.waitForIdle()
        shot("4_after_tap")
        // The button reads "Play" while the player is buffering (slow software decoding on CI), so allow it to recover.
        waitFor("Pause", 20_000)
        val after = playheadSeconds()
        assertTrue("playhead did not advance after the tap ($before -> $after)", after > before)

        // The curve gained a slow section.
        val s = vm.state.value
        assertTrue("no points were added", s.points.size > pointsBefore)
        assertTrue("slowest speed should be the slow-down speed", s.points.minOf { it.speed } <= s.suggestedSpeed + 1e-6)
    }

    @Test
    fun repeatedTapsKeepPlayingAndCanBeUndone() {
        click("Tap to mark")
        waitFor("Slow down here")
        click("Play")
        waitFor("Pause")

        val start = vm.state.value.points.size
        repeat(2) {
            Thread.sleep(2_500)
            click("Slow down here")
        }
        Thread.sleep(2_000)
        rule.waitForIdle()
        waitFor("Pause", 20_000)
        assertTrue(vm.state.value.points.size > start)

        click("Undo")
        click("Undo")
        rule.waitForIdle()
        assertEquals(start, vm.state.value.points.size)
        shot("5_undone")
    }

    @Test
    fun choosingToMarkByHandSwitchesToTapMode() {
        // The prompt was dismissed in setup; reopen it by loading the clip again.
        rule.runOnUiThread { vm.loadVideo(clip) }
        waitFor("I'll mark them by hand")
        click("I'll mark them by hand", scroll = false)
        // The slow-down settings come into view first, with a button to carry on to the video.
        waitFor("Start marking")
        assertTrue(vm.state.value.tapMode)
        click("Start marking")
        waitFor("Slow down here")
    }
}
