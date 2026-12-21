package app.videoslowmo

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.videoslowmo.export.ExportOptions
import app.videoslowmo.export.InterpolationMode
import app.videoslowmo.export.VideoExporter
import app.videoslowmo.model.SpeedCurve
import app.videoslowmo.model.SpeedPoint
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

data class EditorState(
    val video: VideoInfo? = null,
    val points: List<SpeedPoint> = emptyList(),
    val smooth: Boolean = true,
    val selected: Int = -1,
    val interpolation: InterpolationMode = InterpolationMode.BLEND,
    val outputFps: Int = 0,
    val loading: Boolean = false,
    val error: String? = null,
    val export: ExportState = ExportState.Idle,
) {
    /** The speed curve for the current points. Built lazily; a new state builds a new curve. */
    val curve: SpeedCurve? by lazy {
        val v = video
        if (v == null || points.isEmpty()) null else SpeedCurve(points, v.durationSec, smooth)
    }
}

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state.asStateFlow()

    private val exporter = VideoExporter(app)
    private var exportJob: Job? = null

    fun loadVideo(uri: Uri) {
        _state.update { it.copy(loading = true, error = null, export = ExportState.Idle) }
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
            else -> t.coerceIn(s.points[index - 1].t + gap, s.points[index + 1].t - gap)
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

    fun setSmooth(value: Boolean) = _state.update { it.copy(smooth = value) }
    fun setInterpolation(mode: InterpolationMode) = _state.update { it.copy(interpolation = mode) }
    fun setOutputFps(fps: Int) = _state.update { it.copy(outputFps = fps) }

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

    // ---- Export --------------------------------------------------------------------------

    fun startExport() {
        val s = _state.value
        val video = s.video ?: return
        val curve = s.curve ?: return
        if (s.export is ExportState.Running) return
        _state.update { it.copy(export = ExportState.Running(0f)) }
        exportJob = viewModelScope.launch {
            try {
                val uri = exporter.export(video, curve, ExportOptions(s.interpolation, s.outputFps)) { p ->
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

    private fun minGap(duration: Double) = max(0.05, duration * 0.005)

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
