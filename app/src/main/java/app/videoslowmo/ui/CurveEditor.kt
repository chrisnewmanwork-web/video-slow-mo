package app.videoslowmo.ui

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.input.pointer.pointerInput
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
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln

private val LOG_MIN = ln(SpeedCurve.MIN_SPEED)
private val LOG_MAX = ln(SpeedCurve.MAX_SPEED)

/** Maps a speed (x) to a 0..1 position on a log scale, and back. Shared with the point slider. */
fun speedToFraction(speed: Double): Float =
    ((ln(speed.coerceIn(SpeedCurve.MIN_SPEED, SpeedCurve.MAX_SPEED)) - LOG_MIN) / (LOG_MAX - LOG_MIN)).toFloat()

fun fractionToSpeed(fraction: Float): Double =
    exp(LOG_MIN + (LOG_MAX - LOG_MIN) * fraction.coerceIn(0f, 1f))

/** Converts between graph pixels and (source time, speed). */
private class PlotMapper(
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float,
    val duration: Double,
) {
    fun x(t: Double): Float = left + (right - left) * (t / duration).toFloat()
    fun y(speed: Double): Float = bottom - (bottom - top) * speedToFraction(speed)
    fun t(x: Float): Double = ((x - left) / (right - left)).coerceIn(0f, 1f) * duration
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

/**
 * Speed-vs-time graph. Tap empty space to add a point, tap a point to select it, drag a point to
 * change its time and speed, long-press an inner point to delete it. The vertical axis is
 * logarithmic: the 1x line sits at the visual centre of the slow-down / speed-up range.
 */
@Composable
fun CurveEditor(
    curve: SpeedCurve,
    points: List<SpeedPoint>,
    selected: Int,
    positionSec: Double,
    onAdd: (time: Double, speed: Double) -> Unit,
    onSelect: (Int) -> Unit,
    onMove: (index: Int, time: Double, speed: Double) -> Unit,
    onDelete: (Int) -> Unit,
    modifier: Modifier = Modifier,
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
        duration = curve.durationSec,
    )

    val latestMapper by rememberUpdatedState(mapper)
    val latestPoints by rememberUpdatedState(points)
    val latestOnAdd by rememberUpdatedState(onAdd)
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestOnMove by rememberUpdatedState(onMove)
    val latestOnDelete by rememberUpdatedState(onDelete)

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
                        if (dragIndex >= 0) {
                            change.consume()
                            latestOnMove(
                                dragIndex,
                                latestMapper.t(change.position.x),
                                latestMapper.speed(change.position.y),
                            )
                        }
                    },
                )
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

        // Time labels
        val startLabel = measurer.measure("0:00", labelStyle)
        drawText(startLabel, topLeft = Offset(m.left, m.bottom + 6.dp.toPx()))
        val endLabel = measurer.measure(formatTime(curve.durationSec), labelStyle)
        drawText(endLabel, topLeft = Offset(m.right - endLabel.size.width, m.bottom + 6.dp.toPx()))

        // Curve
        val steps = 200
        val line = Path()
        for (i in 0..steps) {
            val t = curve.durationSec * i / steps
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
        val px = m.x(positionSec.coerceIn(0.0, curve.durationSec))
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
