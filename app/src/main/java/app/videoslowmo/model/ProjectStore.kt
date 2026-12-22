package app.videoslowmo.model

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Everything the user set up for one particular video. */
data class SavedProject(
    val savedAt: Long,
    val points: List<SpeedPoint>,
    val smooth: Boolean,
    val interpolation: String,
    val reduceGhosting: Boolean,
    val outputFps: Int,
    val suggestedSpeed: Double,
    val sensitivity: String,
    val moments: List<SuggestedMoment>,
    val disabledMoments: Set<Int>,
    /** Horse positions from the jump analysis, so it does not have to run again. Empty if never run. */
    val horseSamples: List<HorseSample>,
    /** Frames the analysis looked at, or -1 if the analysis was never run. */
    val framesAnalysed: Int,
) {
    fun toJson(): String = JSONObject().apply {
        put("savedAt", savedAt)
        put("points", JSONArray().also { a -> points.forEach { a.put(JSONArray(listOf(it.t, it.speed))) } })
        put("smooth", smooth)
        put("interpolation", interpolation)
        put("reduceGhosting", reduceGhosting)
        put("outputFps", outputFps)
        put("suggestedSpeed", suggestedSpeed)
        put("sensitivity", sensitivity)
        put("moments", JSONArray().also { a -> moments.forEach { a.put(JSONArray(listOf(it.start, it.end, it.strength))) } })
        put("disabledMoments", JSONArray(disabledMoments.toList()))
        put("horseSamples", JSONArray().also { a -> horseSamples.forEach { a.put(JSONArray(listOf(it.t, it.centerY, it.height))) } })
        put("framesAnalysed", framesAnalysed)
    }.toString()

    companion object {
        /** Returns null if the text is not a valid saved project. */
        fun fromJson(text: String): SavedProject? = try {
            val o = JSONObject(text)
            fun triples(name: String): List<DoubleArray> {
                val a = o.getJSONArray(name)
                return List(a.length()) { i ->
                    val row = a.getJSONArray(i)
                    DoubleArray(row.length()) { j -> row.getDouble(j) }
                }
            }
            val disabled = o.getJSONArray("disabledMoments")
            SavedProject(
                savedAt = o.getLong("savedAt"),
                points = triples("points").map { SpeedPoint(it[0], it[1]) },
                smooth = o.getBoolean("smooth"),
                interpolation = o.getString("interpolation"),
                reduceGhosting = o.getBoolean("reduceGhosting"),
                outputFps = o.getInt("outputFps"),
                suggestedSpeed = o.getDouble("suggestedSpeed"),
                sensitivity = o.getString("sensitivity"),
                moments = triples("moments").map { SuggestedMoment(it[0], it[1], it[2]) },
                disabledMoments = (0 until disabled.length()).map { disabled.getInt(it) }.toSet(),
                horseSamples = triples("horseSamples").map { HorseSample(it[0], it[1], it[2]) },
                framesAnalysed = o.getInt("framesAnalysed"),
            )
        } catch (_: Exception) {
            null
        }
    }
}

/** Keeps one [SavedProject] per video in the app's private storage (most recent 50). */
class ProjectStore(context: Context) {
    private val prefs = context.getSharedPreferences("projects", Context.MODE_PRIVATE)

    fun load(key: String): SavedProject? = prefs.getString(PREFIX + key, null)?.let(SavedProject::fromJson)

    fun save(key: String, project: SavedProject) {
        val edit = prefs.edit().putString(PREFIX + key, project.toJson())
        // Forget the oldest projects beyond the limit.
        val others = prefs.all.keys.filter { it.startsWith(PREFIX) && it != PREFIX + key }
        if (others.size >= MAX_PROJECTS) {
            others
                .map { it to (prefs.getString(it, null)?.let(SavedProject::fromJson)?.savedAt ?: 0L) }
                .sortedBy { it.second }
                .take(others.size - MAX_PROJECTS + 1)
                .forEach { edit.remove(it.first) }
        }
        edit.apply()
    }

    fun delete(key: String) {
        prefs.edit().remove(PREFIX + key).apply()
    }

    companion object {
        private const val PREFIX = "project_"
        private const val MAX_PROJECTS = 50

        /**
         * Identifies a video by its name, size, length and dimensions. The picker can hand out a
         * different link for the same file each time, so the link itself can't be used.
         */
        fun keyFor(video: VideoInfo): String {
            val text = "${video.name}|${video.sizeBytes}|${(video.durationSec * 1000).toLong()}|${video.width}x${video.height}"
            return MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
    }
}
