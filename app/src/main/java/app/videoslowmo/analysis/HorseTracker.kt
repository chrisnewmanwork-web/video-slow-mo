package app.videoslowmo.analysis

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import app.videoslowmo.model.HorseSample
import app.videoslowmo.model.VideoInfo
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class TrackResult(
    /** One entry per sampled frame in which a horse was found. */
    val samples: List<HorseSample>,
    val framesAnalysed: Int,
)

/**
 * Finds the horse in the video using an on-device object detector (MediaPipe + EfficientDet-Lite0,
 * which knows "horse" from the COCO dataset). Frames are sampled at [SAMPLE_FPS]; in each, the largest
 * horse detection is recorded. Nothing leaves the phone.
 */
class HorseTracker(private val context: Context) {

    suspend fun track(info: VideoInfo, onProgress: (Float) -> Unit): TrackResult =
        withContext(Dispatchers.Default) {
            val retriever = MediaMetadataRetriever()
            var detector: ObjectDetector? = null
            try {
                retriever.setDataSource(context, info.uri)

                val options = ObjectDetector.ObjectDetectorOptions.builder()
                    .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL_ASSET).build())
                    .setRunningMode(RunningMode.IMAGE)
                    .setScoreThreshold(0.25f)
                    .setMaxResults(10)
                    .setCategoryAllowlist(listOf("horse"))
                    .build()
                val created = ObjectDetector.createFromOptions(context, options)
                detector = created

                // The detector works at ~320 px, so there is no point decoding frames bigger than 640.
                val scale = min(1f, 640f / max(info.displayWidth, info.displayHeight))
                val w = max(16, (info.displayWidth * scale).roundToInt())
                val h = max(16, (info.displayHeight * scale).roundToInt())

                val step = 1.0 / SAMPLE_FPS
                val last = floor(info.durationSec / step).toInt()
                val samples = ArrayList<HorseSample>()
                var analysed = 0
                for (i in 0..last) {
                    ensureActive()
                    val t = i * step
                    val raw = retriever.getScaledFrameAtTime(
                        (t * 1_000_000).toLong(), MediaMetadataRetriever.OPTION_CLOSEST, w, h,
                    )
                    // MediaPipe only accepts ARGB_8888; some devices/decoders return another config.
                    val frame = if (raw != null && raw.config != Bitmap.Config.ARGB_8888) {
                        raw.copy(Bitmap.Config.ARGB_8888, false).also { raw.recycle() }
                    } else {
                        raw
                    }
                    if (frame != null) {
                        try {
                            analysed++
                            val result = created.detect(BitmapImageBuilder(frame).build())
                            val best = result.detections().maxByOrNull { it.boundingBox().width() * it.boundingBox().height() }
                            if (best != null) {
                                val box = best.boundingBox()
                                val fh = frame.height.toDouble()
                                samples.add(HorseSample(t, box.centerY() / fh, box.height() / fh))
                            }
                        } finally {
                            frame.recycle()
                        }
                    }
                    onProgress(i.toFloat() / max(1, last))
                }
                TrackResult(samples, analysed)
            } finally {
                runCatching { detector?.close() }
                runCatching { retriever.release() }
            }
        }

    companion object {
        /** Must match the file the Gradle `downloadDetectorModel` task writes into assets. */
        const val MODEL_ASSET = "efficientdet_lite0.tflite"
        const val SAMPLE_FPS = 8.0
    }
}
