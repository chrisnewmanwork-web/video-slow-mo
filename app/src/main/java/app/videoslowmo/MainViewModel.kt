package app.videoslowmo

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.videoslowmo.export.ExportOptions
import app.videoslowmo.export.InterpolationMode
import app.videoslowmo.export.VideoExporter
import app.videoslowmo.analysis.HorseTracker
import app.videoslowmo.analysis.TrackResult
import app.videoslowmo.model.HorseSample
import app.videoslowmo.model.JumpAnalyzer
import app.videoslowmo.model.Sensitivity
import app.videoslowmo.model.SpeedCurve
import app.videoslowmo.model.SpeedPoint
import app.videoslowmo.model.SuggestedMoment
import app.videoslowmo.model.VideoInfo
import app.videoslowmo.model.VideoInfoLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max

sealed interface ExportState {
    data object Idle : ExportState
    data class Running(val progress: Float) : ExportState
    data class Done(val uri: Uri) : ExportState
    data class Failed(val message: String) : ExportState
}

sealed interface AnalysisState {
    data object Idle : AnalysisState
    data class Running(val progress: Float) : AnalysisState

    /** Finished: [horseFrames] of [totalFrames] sampled frames contained a horse. */
    data class Ready(val horseFrames: Int, val totalFrames: Int) : AnalysisState
    data class Failed(val message: String) : AnalysisState
}

data class EditorState(
    val video: VideoInfo? = null,
    val analysis: AnalysisState = AnalysisState.Idle,
    val sensitivity: Sensitivity = Sensitivity.MEDIUM,
    /** Speed used for the suggested moments. */
    val suggestedSpeed: Double = 0.5,
    val moments: List<SuggestedMoment> = emptyList(),
    /** Indices into [moments] that the user has switched off. */
    val disabledMoments: Set<Int> = emptySet(),
    val points: List<SpeedPoint> = emptyList(),
    val smooth: Boolean = true,
    val selected: Int = -1,
    val interpolation: InterpolationMode = InterpolationMode.BLEND,
    val reduceGhosting: Boolean = true,
    val outputFps: Int = 0,
    val loading: Boolean = false,
    val error: String? = null,
    val export: ExportState = ExportState.Idle,
    val showTips: Boolean = false,
) {
    /** The speed curve for the current points. Built lazily; a new state builds a new curve. */
    val curve: SpeedCurve? by lazy {
        val v = video
        if (v == null || points.isEmpty()) null else SpeedCurve(points, v.durationSec, smooth)
    }
}

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(loadSettings(EditorState(showTips = !prefs.getBoolean(KEY_TIPS_SEEN, false))))
    val state: StateFlow<EditorState> = _state.asStateFlow()

    private val exporter = VideoExporter(app)
    private val tracker = HorseTracker(app)
    private var exportJob: Job? = null
    private var analysisJob: Job? = null

    /** Horse track from the last analysis, kept so changing sensitivity doesn't re-run detection. */
    private var horseSamples: List<HorseSample> = emptyList()

    fun loadVideo(uri: Uri) {
        analysisJob?.cancel()
        horseSamples = emptyList()
        _state.update {
            it.copy(
                loading = true, error = null, export = ExportState.Idle,
                analysis = AnalysisState.Idle, moments = emptyList(), disabledMoments = emptySet(),
            )
        }
        viewModelScope.launch {
            try {
                val info = withContext(Dispatchers.IO) { VideoInfoLoader.load(getApplication(), uri) }
                _state.update {
                    it.copy(
                        video = info,
                        points = flat(info.durationSec, 1.0),
                        selected = -1,
                        loading = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message ?: "Could not open that video") }
            }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    // ---- Curve editing -------------------------------------------------------------------

    fun addPoint(t: Double, speed: Double) {
        val s = _state.value
        val video = s.video ?: return
        val gap = minGap(video.durationSec)
        val time = t.coerceIn(gap, video.durationSec - gap)
        if (s.points.any { abs(it.t - time) < gap }) return
        val updated = (s.points + SpeedPoint(time, snap(speed))).sortedBy { it.t }
        val index = updated.indexOfFirst { it.t == time }
        _state.update { it.copy(points = updated, selected = index) }
    }

    fun selectPoint(index: Int) = _state.update { it.copy(selected = index) }

    fun movePoint(index: Int, t: Double, speed: Double) {
        val s = _state.value
        val video = s.video ?: return
        if (index !in s.points.indices) return
        val gap = minGap(video.durationSec)
        val last = s.points.lastIndex
        val time = when (index) {
            0 -> 0.0
            last -> video.durationSec
            else -> {
                val lo = s.points[index - 1].t + gap
                val hi = s.points[index + 1].t - gap
                if (lo >= hi) (s.points[index - 1].t + s.points[index + 1].t) / 2 else t.coerceIn(lo, hi)
            }
        }
        val updated = s.points.toMutableList().also { it[index] = SpeedPoint(time, snap(speed)) }
        _state.update { it.copy(points = updated, selected = index) }
    }

    fun setSelectedSpeed(speed: Double) {
        val s = _state.value
        if (s.selected !in s.points.indices) return
        val p = s.points[s.selected]
        movePoint(s.selected, p.t, speed)
    }

    fun deletePoint(index: Int) {
        val s = _state.value
        if (index <= 0 || index >= s.points.lastIndex) return // endpoints stay
        _state.update { it.copy(points = s.points.filterIndexed { i, _ -> i != index }, selected = -1) }
    }

    fun setSmooth(value: Boolean) {
        _state.update { it.copy(smooth = value) }
        prefs.edit().putBoolean(KEY_SMOOTH, value).apply()
    }

    fun setInterpolation(mode: InterpolationMode) {
        _state.update { it.copy(interpolation = mode) }
        prefs.edit().putString(KEY_INTERPOLATION, mode.name).apply()
    }

    fun setReduceGhosting(value: Boolean) {
        _state.update { it.copy(reduceGhosting = value) }
        prefs.edit().putBoolean(KEY_REDUCE_GHOSTING, value).apply()
    }

    fun setOutputFps(fps: Int) {
        _state.update { it.copy(outputFps = fps) }
        prefs.edit().putInt(KEY_FPS, fps).apply()
    }

    fun openTips() = _state.update { it.copy(showTips = true) }

    fun dismissTips() {
        _state.update { it.copy(showTips = false) }
        prefs.edit().putBoolean(KEY_TIPS_SEEN, true).apply()
    }

    /** Restores the options the user chose last time. */
    private fun loadSettings(base: EditorState): EditorState = base.copy(
        smooth = prefs.getBoolean(KEY_SMOOTH, base.smooth),
        interpolation = runCatching { InterpolationMode.valueOf(prefs.getString(KEY_INTERPOLATION, null) ?: "") }
            .getOrDefault(base.interpolation),
        reduceGhosting = prefs.getBoolean(KEY_REDUCE_GHOSTING, base.reduceGhosting),
        outputFps = prefs.getInt(KEY_FPS, base.outputFps),
        sensitivity = runCatching { Sensitivity.valueOf(prefs.getString(KEY_SENSITIVITY, null) ?: "") }
            .getOrDefault(base.sensitivity),
        suggestedSpeed = prefs.getFloat(KEY_SUGGESTED_SPEED, base.suggestedSpeed.toFloat()).toDouble(),
    )

    private companion object {
        const val KEY_TIPS_SEEN = "tips_seen"
        const val KEY_SMOOTH = "smooth"
        const val KEY_INTERPOLATION = "interpolation"
        const val KEY_REDUCE_GHOSTING = "reduce_ghosting"
        const val KEY_FPS = "output_fps"
        const val KEY_SENSITIVITY = "sensitivity"
        const val KEY_SUGGESTED_SPEED = "suggested_speed"
    }

    fun applyPreset(preset: Preset) {
        val d = _state.value.video?.durationSec ?: return
        val points = when (preset) {
            Preset.NORMAL -> flat(d, 1.0)
            Preset.SLOW_MO -> flat(d, 0.25)
            Preset.TIMELAPSE -> flat(d, 4.0)
            Preset.RAMP_DOWN -> listOf(
                SpeedPoint(0.0, 1.0), SpeedPoint(d * 0.3, 1.0), SpeedPoint(d * 0.45, 0.2),
                SpeedPoint(d * 0.65, 0.2), SpeedPoint(d * 0.8, 1.0), SpeedPoint(d, 1.0),
            )
            Preset.FAST_TO_SLOW -> listOf(SpeedPoint(0.0, 4.0), SpeedPoint(d, 0.25))
            Preset.SLOW_TO_FAST -> listOf(SpeedPoint(0.0, 0.25), SpeedPoint(d, 4.0))
        }
        _state.update { it.copy(points = points, selected = -1) }
    }

    // ---- Jump suggestions ----------------------------------------------------------------

    /** Runs horse detection over the clip (slow: decodes and analyses ~8 frames per second of video). */
    fun analyseJumps() {
        val video = _state.value.video ?: return
        if (_state.value.analysis is AnalysisState.Running) return
        _state.update { it.copy(analysis = AnalysisState.Running(0f), moments = emptyList(), disabledMoments = emptySet()) }
        analysisJob = viewModelScope.launch {
            try {
                val result: TrackResult = tracker.track(video) { p ->
                    _state.update { cur ->
                        if (cur.analysis is AnalysisState.Running) cur.copy(analysis = AnalysisState.Running(p)) else cur
                    }
                }
                horseSamples = result.samples
                _state.update {
                    it.copy(
                        analysis = AnalysisState.Ready(result.samples.size, result.framesAnalysed),
                        moments = detectMoments(video, it.sensitivity),
                        disabledMoments = emptySet(),
                    )
                }
            } catch (e: CancellationException) {
                _state.update { it.copy(analysis = AnalysisState.Idle) }
                throw e
            } catch (e: Throwable) {
                _state.update { it.copy(analysis = AnalysisState.Failed(e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    fun cancelAnalysis() {
        analysisJob?.cancel()
    }

    fun setSensitivity(value: Sensitivity) {
        prefs.edit().putString(KEY_SENSITIVITY, value.name).apply()
        val video = _state.value.video
        if (video == null) {
            _state.update { it.copy(sensitivity = value) }
            return
        }
        _state.update {
            it.copy(
                sensitivity = value,
                moments = if (it.analysis is AnalysisState.Ready) detectMoments(video, value) else it.moments,
                disabledMoments = emptySet(),
            )
        }
    }

    fun setSuggestedSpeed(speed: Double) {
        _state.update { it.copy(suggestedSpeed = speed) }
        prefs.edit().putFloat(KEY_SUGGESTED_SPEED, speed.toFloat()).apply()
    }

    fun toggleMoment(index: Int) = _state.update {
        it.copy(disabledMoments = if (index in it.disabledMoments) it.disabledMoments - index else it.disabledMoments + index)
    }

    /** Replaces the speed curve with one that slows exactly the enabled suggested moments. */
    fun applySuggestions() {
        val s = _state.value
        val video = s.video ?: return
        val enabled = s.moments.filterIndexed { i, _ -> i !in s.disabledMoments }
        if (enabled.isEmpty()) return
        val points = JumpAnalyzer.buildCurve(enabled, video.durationSec, s.suggestedSpeed)
        _state.update { it.copy(points = points, selected = -1) }
    }

    private fun detectMoments(video: VideoInfo, sensitivity: Sensitivity): List<SuggestedMoment> =
        JumpAnalyzer.findJumps(horseSamples, video.durationSec, 1.0 / HorseTracker.SAMPLE_FPS, sensitivity)

    // ---- Export --------------------------------------------------------------------------

    fun startExport() {
        val s = _state.value
        val video = s.video ?: return
        val curve = s.curve ?: return
        if (s.export is ExportState.Running) return
        _state.update { it.copy(export = ExportState.Running(0f)) }
        exportJob = viewModelScope.launch {
            try {
                val uri = exporter.export(video, curve, ExportOptions(s.interpolation, s.reduceGhosting, s.outputFps)) { p ->
                    _state.update { cur ->
                        if (cur.export is ExportState.Running) cur.copy(export = ExportState.Running(p)) else cur
                    }
                }
                _state.update { it.copy(export = ExportState.Done(uri)) }
            } catch (e: CancellationException) {
                _state.update { it.copy(export = ExportState.Idle) }
                throw e
            } catch (e: Throwable) {
                _state.update { it.copy(export = ExportState.Failed(e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    fun cancelExport() {
        exportJob?.cancel()
    }

    fun dismissExport() = _state.update { it.copy(export = ExportState.Idle) }

    // ---- helpers -------------------------------------------------------------------------

    private fun flat(duration: Double, speed: Double) =
        listOf(SpeedPoint(0.0, speed), SpeedPoint(duration, speed))

    // Kept small and fixed so points can be placed precisely on long clips (the graph can be zoomed).
    @Suppress("UNUSED_PARAMETER")
    private fun minGap(duration: Double) = 0.05

    /** Clamp to the supported range and stick to exactly 1x when close, so "normal" is easy to hit. */
    private fun snap(speed: Double): Double {
        val v = speed.coerceIn(SpeedCurve.MIN_SPEED, SpeedCurve.MAX_SPEED)
        return if (abs(ln(v)) < 0.04) 1.0 else v
    }

    enum class Preset(val label: String) {
        NORMAL("Normal"),
        SLOW_MO("Slow-mo 0.25x"),
        TIMELAPSE("Time-lapse 4x"),
        RAMP_DOWN("Speed ramp"),
        FAST_TO_SLOW("Fast to slow"),
        SLOW_TO_FAST("Slow to fast"),
    }
}
