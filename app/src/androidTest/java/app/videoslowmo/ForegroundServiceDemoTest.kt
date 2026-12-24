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
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Records the real foreground-service behaviour for the Play Console declaration videos:
 * start work, show the progress notification, leave the app, show it still running, return.
 * Runs only when fgs=export or fgs=detect is passed; each run writes fgs_stages_<mode>.txt.
 */
@OptIn(ExperimentalTestApi::class)
class ForegroundServiceDemoTest {

    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val instr = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instr)
    private val stages = StringBuilder()
    private var mode = ""

    private fun stage(name: String) {
        stages.append(name).append(' ').append(System.currentTimeMillis()).append('\n')
        File(instr.targetContext.getExternalFilesDir(null)!!, "fgs_stages_$mode.txt").writeText(stages.toString())
    }

    private fun has(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun loadClip() {
        val out = File(instr.targetContext.cacheDir, "demo_clip.mp4")
        instr.context.assets.open("demo_clip.mp4").use { i -> out.outputStream().use { i.copyTo(it) } }
        rule.runOnUiThread { ViewModelProvider(rule.activity)[MainViewModel::class.java].loadVideo(Uri.fromFile(out)) }
        rule.waitUntilExactlyOneExists(hasText("Decide later"), 60_000)
    }

    private fun showNotificationThenLeaveAndReturn(notificationTitle: String) {
        stage("shade")
        device.openNotification()
        device.wait(Until.hasObject(By.textContains(notificationTitle)), 15_000)
        Thread.sleep(5_000)
        stage("home")
        device.pressHome()
        Thread.sleep(5_000)
        stage("shade2")
        device.openNotification()
        device.wait(Until.hasObject(By.textContains(notificationTitle)), 15_000)
        Thread.sleep(5_000)
        stage("return")
        device.findObject(By.textContains(notificationTitle))?.click()
        Thread.sleep(2_500)
    }

    @Test
    fun record() {
        mode = InstrumentationRegistry.getArguments().getString("fgs") ?: ""
        assumeTrue(mode == "export" || mode == "detect")

        Thread.sleep(2_000)
        if (has("Got it")) rule.onNodeWithText("Got it").performClick()
        loadClip()
        Thread.sleep(1_500)

        if (mode == "export") {
            rule.onNodeWithText("Decide later").performClick()
            rule.waitForIdle()
            stage("start")
            rule.onNodeWithText("Export video").performScrollTo()
            Thread.sleep(2_500)
            stage("work")
            rule.onNodeWithText("Export video").performClick()
            Thread.sleep(3_000)
            showNotificationThenLeaveAndReturn("Exporting")
            stage("wait")
            device.wait(Until.hasObject(By.textContains("Saved to Movies")), 180_000)
            Thread.sleep(3_000)
            stage("done")
        } else {
            // The emulator is heavily loaded while detecting, so drive this with UiAutomator only.
            stage("start")
            Thread.sleep(3_000)
            stage("work")
            val button = device.wait(Until.findObject(By.textContains("Find them")), 20_000)
            if (button != null) button.click() else rule.onNodeWithText("Find them automatically").performClick()
            Thread.sleep(2_500)
            stage("shade")
            device.openNotification()
            device.wait(Until.hasObject(By.textContains("Finding jumps")), 20_000)
            Thread.sleep(5_000)
            stage("home")
            device.pressHome()
            Thread.sleep(5_000)
            stage("shade2")
            device.openNotification()
            device.wait(Until.hasObject(By.textContains("Finding jumps")), 20_000)
            Thread.sleep(6_000)
        }
        stage("end")
    }
}
