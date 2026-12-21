package app.videoslowmo.ui

import java.util.Locale

/** m:ss.s */
fun formatTime(seconds: Double): String {
    val total = seconds.coerceAtLeast(0.0)
    val minutes = (total / 60).toInt()
    val rest = total - minutes * 60
    return String.format(Locale.US, "%d:%04.1f", minutes, rest)
}

/** 0.25x, 0.5x, 1x, 2.5x */
fun formatSpeed(speed: Double): String =
    String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.') + "x"
