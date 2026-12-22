package app.videoslowmo.model

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns

data class VideoInfo(
    val uri: Uri,
    val name: String,
    val width: Int,
    val height: Int,
    /** Clockwise rotation (0/90/180/270) that must be applied for upright display. */
    val rotation: Int,
    val durationSec: Double,
    val frameRate: Float,
    val bitrate: Int?,
    /** File size in bytes, or 0 if unknown. Used to recognise the same video again. */
    val sizeBytes: Long = 0L,
) {
    /** Dimensions as displayed to the user (after rotation). */
    val displayWidth: Int get() = if (rotation % 180 == 0) width else height
    val displayHeight: Int get() = if (rotation % 180 == 0) height else width
}

/** Finds the first video track of the extractor's source, or -1. */
internal fun findVideoTrack(extractor: MediaExtractor): Int {
    for (i in 0 until extractor.trackCount) {
        val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
        if (mime != null && mime.startsWith("video/")) return i
    }
    return -1
}

private fun MediaFormat.intOrNull(key: String): Int? {
    if (!containsKey(key)) return null
    return try {
        getInteger(key)
    } catch (_: ClassCastException) {
        try {
            getFloat(key).toInt()
        } catch (_: Exception) {
            null
        }
    }
}

private fun MediaFormat.floatOrNull(key: String): Float? {
    if (!containsKey(key)) return null
    return try {
        getFloat(key)
    } catch (_: ClassCastException) {
        try {
            getInteger(key).toFloat()
        } catch (_: Exception) {
            null
        }
    }
}

object VideoInfoLoader {
    fun load(context: Context, uri: Uri): VideoInfo {
        val extractor = MediaExtractor()
        val retriever = MediaMetadataRetriever()
        try {
            extractor.setDataSource(context, uri, null)
            val track = findVideoTrack(extractor)
            require(track >= 0) { "This file does not contain a video track." }
            val format = extractor.getTrackFormat(track)

            retriever.setDataSource(context, uri)
            val retrieverDurationMs =
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            val retrieverRotation =
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()

            val width = format.intOrNull(MediaFormat.KEY_WIDTH) ?: error("Unknown video width")
            val height = format.intOrNull(MediaFormat.KEY_HEIGHT) ?: error("Unknown video height")
            val durationUs = format.containsKey(MediaFormat.KEY_DURATION)
                .let { if (it) runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrNull() else null }
            val durationSec = when {
                retrieverDurationMs != null && retrieverDurationMs > 0 -> retrieverDurationMs / 1000.0
                durationUs != null && durationUs > 0 -> durationUs / 1_000_000.0
                else -> error("Could not determine the video duration")
            }
            val rotation = ((format.intOrNull(MediaFormat.KEY_ROTATION) ?: retrieverRotation ?: 0) % 360 + 360) % 360
            val fps = format.floatOrNull(MediaFormat.KEY_FRAME_RATE)?.takeIf { it > 1f } ?: 30f

            return VideoInfo(
                uri = uri,
                name = displayName(context, uri),
                width = width,
                height = height,
                rotation = rotation,
                durationSec = durationSec,
                frameRate = fps,
                bitrate = format.intOrNull(MediaFormat.KEY_BIT_RATE)?.takeIf { it > 0 },
                sizeBytes = fileSize(context, uri),
            )
        } finally {
            runCatching { extractor.release() }
            runCatching { retriever.release() }
        }
    }

    private fun fileSize(context: Context, uri: Uri): Long {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
        } catch (_: Exception) {
            null
        } ?: 0L
    }

    private fun displayName(context: Context, uri: Uri): String {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (_: Exception) {
            null
        } ?: "video"
    }
}
