package app.videoslowmo

import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import app.videoslowmo.analysis.HorseTracker
import app.videoslowmo.export.ExportOptions
import app.videoslowmo.export.InterpolationMode
import app.videoslowmo.export.VideoExporter
import app.videoslowmo.model.JumpAnalyzer
import app.videoslowmo.model.Sensitivity
import app.videoslowmo.model.SpeedCurve
import app.videoslowmo.model.SuggestedMoment
import app.videoslowmo.model.VideoInfoLoader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Runs the real export and horse-detection pipelines on the emulator with excerpts of the user's
 * 1080p60 test video (the horse is clearly visible in it).
 */
class PipelineTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val context = instr.targetContext

    private fun clip(asset: String): Uri {
        val out = File(context.cacheDir, asset)
        instr.context.assets.open(asset).use { i -> out.outputStream().use { i.copyTo(it) } }
        return Uri.fromFile(out)
    }

    @Test
    fun exportWithSlowSectionProducesVideoAndAudioOfTheRightLength() {
        val info = VideoInfoLoader.load(context, clip("short_clip.mp4"))
        val points = JumpAnalyzer.buildCurve(
            listOf(SuggestedMoment(1.0, 2.0, 1.0)), info.durationSec, 0.5,
        )
        val curve = SpeedCurve(points, info.durationSec, smooth = true)
        var lastProgress = 0f

        val uri = runBlocking {
            VideoExporter(context).export(
                info, curve, ExportOptions(InterpolationMode.BLEND, reduceGhosting = true, outputFps = 0),
            ) { lastProgress = it }
        }

        try {
            val r = MediaMetadataRetriever()
            r.setDataSource(context, uri)
            val durSec = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toDouble() / 1000.0
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt()
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt()
            r.release()

            assertEquals("output length", curve.outputDurationSec, durSec, 0.4)
            assertTrue("slow section should make the output longer than the source", durSec > info.durationSec + 0.3)
            assertEquals(info.displayWidth, w)
            assertEquals(info.displayHeight, h)
            assertTrue("progress should reach ~100%", lastProgress > 0.95f)

            // Both a video and an audio track must be present.
            val ex = MediaExtractor()
            ex.setDataSource(context, uri, null)
            val mimes = (0 until ex.trackCount).map { ex.getTrackFormat(it).getString("mime") ?: "" }
            ex.release()
            assertTrue("video track missing: $mimes", mimes.any { it.startsWith("video/") })
            assertTrue("audio track missing: $mimes", mimes.any { it.startsWith("audio/") })
        } finally {
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
    }

    @Test
    fun exportWithNoInterpolationAlsoWorks() {
        val info = VideoInfoLoader.load(context, clip("short_clip.mp4"))
        val curve = SpeedCurve(
            JumpAnalyzer.buildCurve(listOf(SuggestedMoment(1.0, 2.0, 1.0)), info.durationSec, 0.5),
            info.durationSec, smooth = true,
        )
        val uri = runBlocking {
            VideoExporter(context).export(info, curve, ExportOptions(InterpolationMode.NONE)) { }
        }
        try {
            val r = MediaMetadataRetriever()
            r.setDataSource(context, uri)
            val durSec = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toDouble() / 1000.0
            r.release()
            assertEquals(curve.outputDurationSec, durSec, 0.4)
        } finally {
            runCatching { context.contentResolver.delete(uri, null, null) }
        }
    }

    @Test
    fun horseDetectionFindsTheHorseAndAnalyserRunsOnTheTrack() {
        val info = VideoInfoLoader.load(context, clip("test_clip.mp4"))
        var lastProgress = 0f
        val result = runBlocking { HorseTracker(context).track(info) { lastProgress = it } }

        val pct = 100.0 * result.samples.size / result.framesAnalysed.coerceAtLeast(1)
        assertTrue("analysed no frames", result.framesAnalysed > 0)
        assertTrue(
            "horse found in only ${result.samples.size}/${result.framesAnalysed} frames ($pct%)",
            pct >= 10.0,
        )
        assertTrue("progress should reach ~100%", lastProgress > 0.95f)
        for (s in result.samples) {
            assertTrue("sample time out of range: ${s.t}", s.t in 0.0..info.durationSec + 0.2)
            assertTrue("sample position out of range: ${s.centerY}", s.centerY in 0.0..1.0)
        }

        // The jump analyser must cope with a real track at every sensitivity, returning ordered, in-range moments.
        for (sens in Sensitivity.entries) {
            val moments = JumpAnalyzer.findJumps(result.samples, info.durationSec, 1.0 / HorseTracker.SAMPLE_FPS, sens)
            var prevEnd = -1.0
            for (m in moments) {
                assertTrue("moment out of range: $m", m.start >= 0.0 && m.end <= info.durationSec + 0.01 && m.end > m.start)
                assertTrue("moments overlap: $moments", m.start >= prevEnd - 1e-6)
                prevEnd = m.end
            }
        }
    }
}
