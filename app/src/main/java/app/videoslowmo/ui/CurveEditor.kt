package app.videoslowmo.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.videoslowmo.model.SpeedCurve
import app.videoslowmo.model.SpeedPoint
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

private val LOG_MIN = ln(SpeedCurve.MIN_SPEED)
private val LOG_MAX = ln(SpeedCurve.MAX_SPEED)

/** Maps a speed (x) to a 0..1 position on a log scale, and back. Shared with the point slider. */
fun speedToFraction(speed: Double): Float =
    ((ln(speed.coerceIn(SpeedCurve.MIN_SPEED, SpeedCurve.MAX_SPEED)) - LOG_MIN) / (LOG_MAX - LOG_MIN)).toFloat()

fun fractionToSpeed(fraction: Float): Double =
    exp(LOG_MIN + (LOG_MAX - LOG_MIN) * fraction.coerceIn(0f, 1f))

/** The slice of the video (in source seconds) that the speed graph is currently showing. */
data class TimeWindow(val start: Double, val span: Double) {
    val end: Double get() = start + span

    /** How many times zoomed in relative to showing the whole clip. */
    fun zoomLevel(duration: Double): Double = duration / span

    /** Keeps the window inside the clip and within the allowed zoom range. */
    fun clamped(duration: Double): TimeWindow {
        val s = span.coerceIn(min(duration, MIN_SPAN_SEC), duration)
        return TimeWindow(start.coerceIn(0.0, max(0.0, duration - s)), s)
    }

    /**
     * Zooms by [factor] (>1 zooms in) so that source time [anchorT] ends up at horizontal fraction
     * [anchorFrac] (0..1) of the graph. Passing the time under the fingers and where the fingers
     * are now gives pinch-zoom plus pan in one step.
     */
    fun zoomAround(factor: Double, anchorT: Double, anchorFrac: Double, duration: Double): TimeWindow {
        val newSpan = (span / factor).coerceIn(min(duration, MIN_SPAN_SEC), duration)
        return TimeWindow(anchorT - anchorFrac * newSpan, newSpan).clamped(duration)
    }

    companion object {
        const val MIN_SPAN_SEC = 0.5
        fun full(duration: Double) = TimeWindow(0.0, duration)
    }
}

/** Converts between graph pixels and (source time, speed) for the visible [TimeWindow]. */
private class PlotMapper(
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float,
    val start: Double,
    val span: Double,
) {
    fun x(t: Double): Float = left + (right - left) * ((t - start) / span).toFloat()
    fun y(speed: Double): Float = bottom - (bottom - top) * speedToFraction(speed)
    fun t(x: Float): Double = start + ((x - left) / (right - left)).coerceIn(0f, 1f) * span
    fun speed(y: Float): Double = fractionToSpeed((bottom - y) / (bottom - top))
    fun contains(p: Offset) = p.x in left..right && p.y in top..bottom
}

private fun nearestPoint(points: List<SpeedPoint>, m: PlotMapper, pos: Offset, radius: Float): Int {
    var best = -1
    var bestDist = radius
    points.forEachIndexed { i, p ->
        val d = hypot(m.x(p.t) - pos.x, m.y(p.speed) - pos.y)
        if (d <= bestDist) {
            bestDist = d
            best = i
        }
    }
    return best
}

/** A round tick spacing that gives roughly five labelled ticks across the visible span. */
private fun niceTickStep(span: Double): Double {
    val target = span / 5.0
    val steps = doubleArrayOf(0.05, 0.1, 0.25, 0.5, 1.0, 2.0, 5.0, 10.0, 15.0, 30.0, 60.0, 120.0, 300.0, 600.0)
    return steps.firstOrNull { it >= target } ?: 1200.0
}

/**
 * Speed-vs-time graph.
 *
 *  - Tap empty space to add a point, tap a point to select it.
 *  - Drag a point to change its time and speed; long-press an inner point to delete it.
 *  - Pinch with two fingers to zoom the time axis; drag with two fingers to pan while zoomed.
 *
 * The vertical axis is logarithmic: the 1x line sits at the visual centre of the slow-down /
 * speed-up range.
 */
@Composable
fun CurveEditor(
    curve: SpeedCurve,
    points: List<SpeedPoint>,
    selected: Int,
    positionSec: Double,
    window: TimeWindow,
    onWindowChange: (TimeWindow) -> Unit,
    onAdd: (time: Double, speed: Double) -> Unit,
    onSelect: (Int) -> Unit,
    onMove: (index: Int, time: Double, speed: Double) -> Unit,
    onDelete: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** Time ranges (start to end, source seconds) to shade, e.g. suggested slow-motion moments. */
    highlights: List<Pair<Double, Double>> = emptyList(),
) {
    val density = LocalDensity.current
    val colors = MaterialTheme.colorScheme
    val measurer = rememberTextMeasurer()
    val hitRadius = with(density) { 28.dp.toPx() }
    val padLeft = with(density) { 40.dp.toPx() }
    val padRight = with(density) { 14.dp.toPx() }
    val padTop = with(density) { 12.dp.toPx() }
    val padBottom = with(density) { 24.dp.toPx() }

    var plotSize by remember { mutableStateOf(IntSize.Zero) }
    val mapper = PlotMapper(
        left = padLeft,
        right = (plotSize.width - padRight).coerceAtLeast(padLeft + 1f),
        top = padTop,
        bottom = (plotSize.height - padBottom).coerceAtLeast(padTop + 1f),
        start = window.start,
        span = window.span,
    )

    val latestMapper by rememberUpdatedState(mapper)
    val latestWindow by rememberUpdatedState(window)
    val latestPoints by rememberUpdatedState(points)
    val latestOnAdd by rememberUpdatedState(onAdd)
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestOnMove by rememberUpdatedState(onMove)
    val latestOnDelete by rememberUpdatedState(onDelete)
    val latestOnWindow by rememberUpdatedState(onWindowChange)
    val duration = curve.durationSec
    // Set while two fingers are down so a one-finger point drag never fights a pinch.
    val multiTouch = remember { BooleanArray(1) }

    val labelStyle = TextStyle(color = colors.onSurfaceVariant, fontSize = 10.sp)
    val gridColor = colors.outlineVariant
    val baselineColor = colors.outline
    val lineColor = colors.primary
    val playheadColor = colors.secondary
    val surfaceColor = colors.surface

    Canvas(
        modifier = modifier
            .onSizeChanged { plotSize = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { pos ->
                        val hit = nearestPoint(latestPoints, latestMapper, pos, hitRadius)
                        if (hit >= 0) {
                            latestOnSelect(hit)
                        } else if (latestMapper.contains(pos)) {
                            latestOnAdd(latestMapper.t(pos.x), latestMapper.speed(pos.y))
                        }
                    },
                    onLongPress = { pos ->
                        val hit = nearestPoint(latestPoints, latestMapper, pos, hitRadius)
                        if (hit > 0 && hit < latestPoints.lastIndex) latestOnDelete(hit)
                    },
                )
            }
            .pointerInput(Unit) {
                var dragIndex = -1
                detectDragGestures(
                    onDragStart = { pos ->
                        dragIndex = nearestPoint(latestPoints, latestMapper, pos, hitRadius)
                        if (dragIndex >= 0) latestOnSelect(dragIndex)
                    },
                    onDragEnd = { dragIndex = -1 },
                    onDragCancel = { dragIndex = -1 },
                    onDrag = { change, _ ->
                        if (dragIndex >= 0 && !multiTouch[0]) {
                            change.consume()
                            latestOnMove(
                                dragIndex,
                                latestMapper.t(change.position.x),
                                latestMapper.speed(change.position.y),
                            )
                        }
                    },
                )
            }
            // Declared last so it sees touches first: two-finger pinch-zoom + pan on the time axis.
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val down = event.changes.filter { it.pressed }
                        if (down.size >= 2) {
                            multiTouch[0] = true
                            val a = down[0]
                            val b = down[1]
                            val prevDist = abs(a.previousPosition.x - b.previousPosition.x)
                            val dist = abs(a.position.x - b.position.x)
                            val prevCentre = (a.previousPosition.x + b.previousPosition.x) / 2f
                            val centre = (a.position.x + b.position.x) / 2f
                            val m = latestMapper
                            val factor = if (prevDist > 8f && dist > 8f) (dist / prevDist).toDouble() else 1.0
                            val anchorT = m.t(prevCentre)
                            val anchorFrac = ((centre - m.left) / (m.right - m.left)).toDouble().coerceIn(0.0, 1.0)
                            latestOnWindow(latestWindow.zoomAround(factor, anchorT, anchorFrac, duration))
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                    multiTouch[0] = false
                }
            },
    ) {
        val m = mapper
        if (plotSize.width == 0) return@Canvas

        // Plot background
        drawRect(
            color = surfaceColor,
            topLeft = Offset(m.left, m.top),
            size = Size(m.right - m.left, m.bottom - m.top),
        )

        // Speed grid + labels
        for (v in doubleArrayOf(0.1, 0.25, 0.5, 1.0, 2.0, 4.0, 8.0)) {
            val y = m.y(v)
            val isBase = v == 1.0
            drawLine(
                color = if (isBase) baselineColor else gridColor,
                start = Offset(m.left, y),
                end = Offset(m.right, y),
                strokeWidth = if (isBase) 2.dp.toPx() else 1.dp.toPx(),
            )
            val layout = measurer.measure(formatSpeed(v), labelStyle)
            drawText(layout, topLeft = Offset(m.left - layout.size.width - 6.dp.toPx(), y - layout.size.height / 2f))
        }

        // Time grid + labels for the visible window
        val tickStep = niceTickStep(m.span)
        var tick = ceil(m.start / tickStep) * tickStep
        while (tick <= m.start + m.span + 1e-9) {
            val x = m.x(tick)
            drawLine(
                color = gridColor,
                start = Offset(x, m.top),
                end = Offset(x, m.bottom),
                strokeWidth = 1.dp.toPx(),
            )
            val layout = measurer.measure(formatTime(tick), labelStyle)
            val lx = (x - layout.size.width / 2f).coerceIn(m.left, max(m.left, m.right - layout.size.width))
            drawText(layout, topLeft = Offset(lx, m.bottom + 6.dp.toPx()))
            tick += tickStep
        }

        clipRect(left = m.left, top = m.top, right = m.right, bottom = m.bottom) {
            // Suggested moments
            for ((from, to) in highlights) {
                val x0 = m.x(from)
                val x1 = m.x(to)
                drawRect(
                    color = playheadColor.copy(alpha = 0.18f),
                    topLeft = Offset(x0, m.top),
                    size = Size(x1 - x0, m.bottom - m.top),
                )
            }

            // Curve over the visible window
            val steps = 240
            val line = Path()
            for (i in 0..steps) {
                val t = m.start + m.span * i / steps
                val x = m.x(t)
                val y = m.y(curve.speedAt(t))
                if (i == 0) line.moveTo(x, y) else line.lineTo(x, y)
            }
            val fill = Path().apply {
                addPath(line)
                lineTo(m.right, m.bottom)
                lineTo(m.left, m.bottom)
                close()
            }
            drawPath(fill, color = lineColor.copy(alpha = 0.12f))
            drawPath(
                line,
                color = lineColor,
                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )

            // Playhead
            val px = m.x(positionSec.coerceIn(0.0, duration))
            drawLine(
                color = playheadColor,
                start = Offset(px, m.top),
                end = Offset(px, m.bottom),
                strokeWidth = 2.dp.toPx(),
            )

            // Control points
            points.forEachIndexed { i, p ->
                val c = Offset(m.x(p.t), m.y(p.speed))
                val isSelected = i == selected
                drawCircle(Color.White, radius = (if (isSelected) 11.dp else 8.dp).toPx(), center = c)
                drawCircle(
                    if (isSelected) lineColor else surfaceColor,
                    radius = (if (isSelected) 8.dp else 5.dp).toPx(),
                    center = c,
                )
            }
        }
    }
}
