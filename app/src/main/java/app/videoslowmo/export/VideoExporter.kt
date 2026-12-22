package app.videoslowmo.export

import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.view.Surface
import app.videoslowmo.model.SpeedCurve
import app.videoslowmo.model.VideoInfo
import app.videoslowmo.model.findVideoTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FileDescriptor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

enum class InterpolationMode {
    /** Repeat the nearest source frame. */
    NONE,

    /** Cross-fade between neighbouring source frames. */
    BLEND,
}

data class ExportOptions(
    val interpolation: InterpolationMode = InterpolationMode.BLEND,
    /** For BLEND: line the cross-fade up along the dominant motions so it doesn't double moving content. */
    val reduceGhosting: Boolean = true,
    /** Output frame rate; 0 keeps the source frame rate (capped at 60). */
    val outputFps: Int = 0,
)

/**
 * Re-times a video according to a [SpeedCurve] and writes an H.264 MP4 into Movies/SlowMo.
 *
 * Pipeline: MediaExtractor -> MediaCodec decoder -> SurfaceTexture -> [FrameInterpolator] (GL)
 * -> MediaCodec encoder (input surface) -> MediaMuxer. Each output frame k is shown at output time
 * k / fps; the curve maps that to a source time, and the two source frames around that time are
 * interpolated. When speeding up (more than ~1 source frame per output frame) the nearest source
 * frame is used instead of blending so fast sections stay sharp. The audio is re-timed along the same
 * curve by [AudioRetimer] (pitch follows speed) and muxed in alongside the video.
 */
class VideoExporter(private val context: Context) {

    /** Runs the export and returns the Uri of the saved video. Cancellable. */
    suspend fun export(
        info: VideoInfo,
        curve: SpeedCurve,
        options: ExportOptions,
        onProgress: (Float) -> Unit,
    ): Uri = withContext(Dispatchers.Default) {
        val resolver = context.contentResolver
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "SlowMo_$stamp.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SlowMo")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val outUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create the output file")
        var success = false
        try {
            val pfd = resolver.openFileDescriptor(outUri, "rw") ?: error("Could not open the output file")
            pfd.use {
                runPipeline(info, curve, options, it.fileDescriptor, { ensureActive() }, onProgress)
            }
            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(outUri, done, null, null)
            success = true
            outUri
        } finally {
            if (!success) runCatching { resolver.delete(outUri, null, null) }
        }
    }

    private fun runPipeline(
        info: VideoInfo,
        curve: SpeedCurve,
        options: ExportOptions,
        outputFd: FileDescriptor,
        checkCancelled: () -> Unit,
        onProgress: (Float) -> Unit,
    ) {
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var egl: EglCore? = null
        var interpolator: FrameInterpolator? = null
        var surfaceTexture: SurfaceTexture? = null
        var decoderSurface: Surface? = null
        var encoderSurface: Surface? = null
        var callbackThread: HandlerThread? = null

        try {
            // Audio is optional: if it can't be processed the video is still exported.
            val audio = try {
                AudioRetimer(context).retime(info.uri, curve, checkCancelled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }

            extractor = MediaExtractor().also { it.setDataSource(context, info.uri, null) }
            val track = findVideoTrack(extractor)
            require(track >= 0) { "No video track found" }
            extractor.selectTrack(track)
            val inputFormat = extractor.getTrackFormat(track)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: error("Unknown video format")

            // Encoders need even dimensions. Rotation is applied through the MP4 orientation hint.
            val width = info.width and 1.inv()
            val height = info.height and 1.inv()
            val outFps = if (options.outputFps > 0) options.outputFps else info.frameRate.roundToInt().coerceIn(12, 60)

            // ---- Encoder -------------------------------------------------------------------
            val pixelsPerSecond = width.toLong() * height * outFps
            val bitrate = max(info.bitrate ?: 0, (pixelsPerSecond * 0.12).toInt())
                .coerceIn(2_000_000, 80_000_000)
            val encoderFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, outFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderSurface = encoder.createInputSurface()
            encoder.start()

            // ---- GL ------------------------------------------------------------------------
            egl = EglCore(encoderSurface)
            egl.makeCurrent()
            interpolator = FrameInterpolator(width, height)

            val sync = FrameSync()
            callbackThread = HandlerThread("slowmo-frames").also { it.start() }
            surfaceTexture = SurfaceTexture(interpolator.extTexId)
            surfaceTexture.setOnFrameAvailableListener({ sync.signal() }, Handler(callbackThread.looper))
            decoderSurface = Surface(surfaceTexture)

            // ---- Decoder -------------------------------------------------------------------
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, decoderSurface, null, 0)
            decoder.start()

            muxer = MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(info.rotation)

            val pump = DecoderPump(extractor, decoder, surfaceTexture, sync)
            val drain = EncoderDrain(encoder, muxer, audio)

            // ---- Main loop -----------------------------------------------------------------
            check(pump.nextFrame()) { "The video contains no decodable frames" }
            interpolator.capture(pump.matrix, first = true)
            val firstPts = pump.lastPtsUs
            var prevPts = firstPts
            var nextPts = firstPts
            var sourceEnded = false

            val totalFrames = max(1, ceil(curve.outputDurationSec * outFps).toInt())
            for (k in 0 until totalFrames) {
                checkCancelled()

                val sourceSec = curve.sourceTimeAt(k.toDouble() / outFps)
                val sourceNextSec = curve.sourceTimeAt((k + 1.0) / outFps)
                val targetUs = firstPts + (sourceSec * 1_000_000.0).toLong()

                while (!sourceEnded && nextPts < targetUs) {
                    if (pump.nextFrame()) {
                        interpolator.capture(pump.matrix, first = false)
                        prevPts = nextPts
                        nextPts = pump.lastPtsUs
                    } else {
                        sourceEnded = true
                    }
                }

                val spanUs = (nextPts - prevPts).toDouble()
                var alpha = if (spanUs <= 0.0) 1.0 else ((targetUs - prevPts) / spanUs).coerceIn(0.0, 1.0)

                // Sped-up sections advance by about a source frame (or more) per output frame:
                // blending would only add ghosting, so show the nearest real frame.
                val sourceStepUs = (sourceNextSec - sourceSec) * 1_000_000.0
                val speedingUp = spanUs > 0.0 && sourceStepUs >= 0.9 * spanUs
                if (options.interpolation == InterpolationMode.NONE || speedingUp) {
                    alpha = if (alpha < 0.5) 0.0 else 1.0
                }

                interpolator.render(
                    alpha.toFloat(),
                    reduceGhosting = options.interpolation == InterpolationMode.BLEND && options.reduceGhosting,
                )
                egl.setPresentationTime(k.toLong() * 1_000_000_000L / outFps)
                egl.swapBuffers()
                drain.drain(endOfStream = false)

                if (k % 4 == 0 || k == totalFrames - 1) onProgress((k + 1f) / totalFrames)
            }

            encoder.signalEndOfInputStream()
            drain.drain(endOfStream = true)
            muxerStarted = drain.muxerStarted
            check(muxerStarted) { "The encoder produced no output" }
            muxer.stop()
            muxerStarted = false
            onProgress(1f)
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxer != null) {
                if (muxerStarted) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
            runCatching { interpolator?.release() }
            runCatching { decoderSurface?.release() }
            runCatching { surfaceTexture?.release() }
            runCatching { encoderSurface?.release() }
            runCatching { egl?.release() }
            runCatching { callbackThread?.quitSafely() }
            runCatching { extractor?.release() }
        }
    }

    /** Wakes the render thread when the SurfaceTexture has a new decoded frame. */
    private class FrameSync {
        private val lock = ReentrantLock()
        private val condition = lock.newCondition()
        private var available = false

        fun signal() = lock.withLock {
            available = true
            condition.signalAll()
        }

        fun await() = lock.withLock {
            var remainingNanos = TimeUnit.SECONDS.toNanos(5)
            while (!available) {
                check(remainingNanos > 0) { "Timed out waiting for a decoded frame" }
                remainingNanos = condition.awaitNanos(remainingNanos)
            }
            available = false
        }
    }

    /** Pulls decoded frames, one at a time, in presentation order. */
    private class DecoderPump(
        private val extractor: MediaExtractor,
        private val decoder: MediaCodec,
        private val surfaceTexture: SurfaceTexture,
        private val sync: FrameSync,
    ) {
        private val bufferInfo = MediaCodec.BufferInfo()
        private var inputDone = false
        private var outputDone = false

        val matrix = FloatArray(16)
        var lastPtsUs = 0L
            private set

        /** Decodes the next frame into the SurfaceTexture. Returns false at end of stream. */
        fun nextFrame(): Boolean {
            var idleSpins = 0
            while (true) {
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(0)
                    if (inIndex >= 0) {
                        val buffer = decoder.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                if (outputDone) return false

                val outIndex = decoder.dequeueOutputBuffer(bufferInfo, 10_000)
                if (outIndex >= 0) {
                    idleSpins = 0
                    val endOfStream = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val hasFrame = bufferInfo.size != 0
                    decoder.releaseOutputBuffer(outIndex, hasFrame)
                    if (endOfStream) outputDone = true
                    if (hasFrame) {
                        sync.await()
                        surfaceTexture.updateTexImage()
                        surfaceTexture.getTransformMatrix(matrix)
                        lastPtsUs = bufferInfo.presentationTimeUs
                        return true
                    }
                    if (endOfStream) return false
                } else {
                    check(++idleSpins < 3_000) { "The decoder stopped producing frames" }
                }
            }
        }
    }

    /** Moves encoded packets from the encoder into the muxer. */
    private class EncoderDrain(
        private val encoder: MediaCodec,
        private val muxer: MediaMuxer,
        private val audio: AudioRetimer.Result?,
    ) {
        private val bufferInfo = MediaCodec.BufferInfo()
        private var trackIndex = -1
        var muxerStarted = false
            private set

        fun drain(endOfStream: Boolean) {
            var waits = 0
            while (true) {
                val index = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000 else 0)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) return
                        check(++waits < 3_000) { "The encoder did not finish" }
                    }
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(!muxerStarted) { "Encoder format changed twice" }
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        val audioTrack = audio?.let { muxer.addTrack(it.format) } ?: -1
                        muxer.start()
                        muxerStarted = true
                        if (audio != null) {
                            val info = MediaCodec.BufferInfo()
                            for (p in audio.packets) {
                                info.set(0, p.data.size, p.ptsUs, p.flags)
                                muxer.writeSampleData(audioTrack, java.nio.ByteBuffer.wrap(p.data), info)
                            }
                        }
                    }
                    index >= 0 -> {
                        waits = 0
                        val data = encoder.getOutputBuffer(index)!!
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bufferInfo.size = 0
                        if (bufferInfo.size != 0) {
                            check(muxerStarted) { "Muxer not started" }
                            data.position(bufferInfo.offset)
                            data.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, data, bufferInfo)
                        }
                        encoder.releaseOutputBuffer(index, false)
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }
    }
}
