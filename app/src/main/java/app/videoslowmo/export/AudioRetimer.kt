package app.videoslowmo.export

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import app.videoslowmo.model.SpeedCurve
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Re-times the audio track to follow a [SpeedCurve], like a tape machine ("varispeed"): the sound is
 * resampled along the curve, so slow sections play lower in pitch and fast sections higher. Every
 * sound is kept and stays in sync with the picture.
 *
 * The audio is decoded to PCM, resampled with linear interpolation (output sample n is read from
 * source time `curve.sourceTimeAt(n / rate)`) and re-encoded to AAC. The encoded packets are returned
 * so the caller can add them to the muxer next to the video track.
 */
class AudioRetimer(private val context: Context) {

    class Packet(val data: ByteArray, val ptsUs: Long, val flags: Int)

    class Result(val format: MediaFormat, val packets: List<Packet>)

    /** Returns null when the video has no (supported) audio track. */
    fun retime(uri: Uri, curve: SpeedCurve, checkCancelled: () -> Unit): Result? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var track = -1
            for (i in 0 until extractor.trackCount) {
                val m = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                if (m != null && m.startsWith("audio/")) {
                    track = i
                    break
                }
            }
            if (track < 0) return null
            extractor.selectTrack(track)
            val inFormat = extractor.getTrackFormat(track)
            val mime = inFormat.getString(MediaFormat.KEY_MIME) ?: return null

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inFormat, null, null, 0)
            decoder.start()

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            val packets = ArrayList<Packet>()
            var encoderFormat: MediaFormat? = null

            var src: PcmBuffer? = null
            var sampleRate = 0
            var channels = 0
            var pcmFloat = false
            var decoderInputDone = false
            var decoderDone = false
            var encoderInputDone = false
            var encoderDone = false
            var outFrame = 0L
            var totalOut = 0L
            var idleSpins = 0

            while (!encoderDone) {
                checkCancelled()
                var progressed = false

                // 1. Feed the decoder.
                if (!decoderInputDone) {
                    val inIndex = decoder.dequeueInputBuffer(0)
                    if (inIndex >= 0) {
                        val buffer = decoder.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            decoderInputDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        progressed = true
                    }
                }

                // 2. Collect decoded PCM.
                if (!decoderDone) {
                    val outIndex = decoder.dequeueOutputBuffer(decInfo, 0)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = decoder.outputFormat
                            sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                            if (channels !in 1..2 || sampleRate <= 0) return null
                            if (src == null) {
                                src = PcmBuffer(channels)
                                totalOut = ceil(curve.outputDurationSec * sampleRate).toLong()
                                val enc = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
                                enc.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                                enc.setInteger(MediaFormat.KEY_BIT_RATE, if (channels == 1) 96_000 else 160_000)
                                enc.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32 * 1024)
                                encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                                    it.configure(enc, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                                    it.start()
                                }
                            }
                            progressed = true
                        }
                        outIndex >= 0 -> {
                            val buffer = decoder.getOutputBuffer(outIndex)
                            if (buffer != null && decInfo.size > 0 && src != null) {
                                buffer.position(decInfo.offset)
                                buffer.limit(decInfo.offset + decInfo.size)
                                src.append(buffer, pcmFloat)
                            }
                            if (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decoderDone = true
                            decoder.releaseOutputBuffer(outIndex, false)
                            progressed = true
                        }
                    }
                }

                val enc = encoder
                val pcm = src
                if (enc != null && pcm != null) {
                    // 3. Resample into the encoder.
                    if (!encoderInputDone) {
                        val inIndex = enc.dequeueInputBuffer(0)
                        if (inIndex >= 0) {
                            if (outFrame >= totalOut) {
                                enc.queueInputBuffer(
                                    inIndex, 0, 0, outFrame * 1_000_000L / sampleRate,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                encoderInputDone = true
                                progressed = true
                            } else {
                                val buffer = enc.getInputBuffer(inIndex)!!
                                buffer.clear()
                                buffer.order(ByteOrder.LITTLE_ENDIAN)
                                val maxFrames = min(
                                    min(1024, buffer.capacity() / (2 * channels)).toLong(),
                                    totalOut - outFrame,
                                ).toInt()
                                var made = 0
                                while (made < maxFrames) {
                                    val pos = curve.sourceTimeAt((outFrame + made).toDouble() / sampleRate) * sampleRate
                                    val i0 = floor(pos).toLong()
                                    // Wait for more decoded audio unless the source has ended.
                                    if (!decoderDone && pcm.endFrame <= i0 + 1) break
                                    val frac = (pos - i0).toFloat()
                                    for (c in 0 until channels) {
                                        val a = pcm.get(i0, c)
                                        val b = pcm.get(i0 + 1, c)
                                        val v = a + (b - a) * frac
                                        buffer.putShort(v.toInt().coerceIn(-32768, 32767).toShort())
                                    }
                                    made++
                                }
                                if (made > 0) {
                                    val ptsUs = outFrame * 1_000_000L / sampleRate
                                    enc.queueInputBuffer(inIndex, 0, made * channels * 2, ptsUs, 0)
                                    outFrame += made
                                    val lastPos = curve.sourceTimeAt(outFrame.toDouble() / sampleRate) * sampleRate
                                    pcm.discardBefore(floor(lastPos).toLong() - 2)
                                    progressed = true
                                } else {
                                    // Nothing could be produced yet; hand the buffer back unused.
                                    enc.queueInputBuffer(inIndex, 0, 0, 0, 0)
                                }
                            }
                        }
                    }

                    // 4. Collect encoded packets.
                    val outIndex = enc.dequeueOutputBuffer(encInfo, 0)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            encoderFormat = enc.outputFormat
                            progressed = true
                        }
                        outIndex >= 0 -> {
                            val data = enc.getOutputBuffer(outIndex)!!
                            val isConfig = encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (encInfo.size > 0 && !isConfig) {
                                val bytes = ByteArray(encInfo.size)
                                data.position(encInfo.offset)
                                data.limit(encInfo.offset + encInfo.size)
                                data.get(bytes)
                                packets.add(Packet(bytes, encInfo.presentationTimeUs, encInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME))
                            }
                            if (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encoderDone = true
                            enc.releaseOutputBuffer(outIndex, false)
                            progressed = true
                        }
                    }
                }

                if (progressed) {
                    idleSpins = 0
                } else {
                    check(++idleSpins < 5_000) { "The audio codec stopped responding" }
                    Thread.sleep(2)
                }
            }

            val format = encoderFormat ?: return null
            return if (packets.isEmpty()) null else Result(format, packets)
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { extractor.release() }
        }
    }

    /** A sliding window of decoded 16-bit PCM, addressed by absolute frame index. */
    private class PcmBuffer(private val channels: Int) {
        private var data = ShortArray(1 shl 16)
        private var start = 0L
        private var frames = 0

        val endFrame: Long get() = start + frames

        fun append(bytes: ByteBuffer, isFloat: Boolean) {
            bytes.order(ByteOrder.LITTLE_ENDIAN)
            val count = if (isFloat) bytes.remaining() / 4 else bytes.remaining() / 2
            val newFrames = count / channels
            val needed = (frames + newFrames) * channels
            if (needed > data.size) data = data.copyOf(max(needed, data.size * 2))
            var o = frames * channels
            for (i in 0 until newFrames * channels) {
                data[o++] = if (isFloat) {
                    (bytes.getFloat() * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                } else {
                    bytes.getShort()
                }
            }
            frames += newFrames
        }

        /** Sample value, or silence outside the buffered range. */
        fun get(frame: Long, channel: Int): Float {
            val i = frame - start
            if (i < 0 || i >= frames) return 0f
            return data[i.toInt() * channels + channel].toFloat()
        }

        fun discardBefore(frame: Long) {
            val drop = (frame - start).coerceIn(0, frames.toLong()).toInt()
            if (drop <= 0) return
            System.arraycopy(data, drop * channels, data, 0, (frames - drop) * channels)
            frames -= drop
            start += drop
        }
    }
}
