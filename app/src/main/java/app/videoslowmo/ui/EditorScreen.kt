@file:OptIn(ExperimentalMaterial3Api::class)

package app.videoslowmo.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.videoslowmo.EditorState
import app.videoslowmo.ExportState
import app.videoslowmo.MainViewModel
import app.videoslowmo.export.InterpolationMode
import app.videoslowmo.model.SpeedCurve
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun EditorApp(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.loadVideo(uri)
    }
    val pickVideo = {
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    // Keep the screen awake while exporting (the export runs inside the app, not a service).
    val view = LocalView.current
    val exporting = state.export is ExportState.Running
    DisposableEffect(exporting) {
        view.keepScreenOn = exporting
        onDispose { view.keepScreenOn = false }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.safeDrawingPadding()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Video Slow-Mo", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    state.video?.let {
                        Text(
                            it.name,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                if (state.video != null) {
                    TextButton(onClick = { pickVideo() }, enabled = !exporting) { Text("Change video") }
                }
            }

            val video = state.video
            val curve = state.curve
            when {
                state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                video == null || curve == null -> EmptyState(onPick = { pickVideo() })
                else -> EditorContent(vm, state, curve)
            }
        }
    }

    state.error?.let { message ->
        AlertDialog(
            onDismissRequest = vm::dismissError,
            confirmButton = { TextButton(onClick = vm::dismissError) { Text("OK") } },
            title = { Text("Couldn't open video") },
            text = { Text(message) },
        )
    }
}

@Composable
private fun EmptyState(onPick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "Re-time any video",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Draw a speed curve to slow down or speed up any part of a clip. " +
                "Slow sections get extra frames generated so they stay smooth.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onPick) { Text("Choose a video") }
    }
}

@Composable
private fun EditorContent(vm: MainViewModel, state: EditorState, curve: SpeedCurve) {
    val video = state.video ?: return
    val context = LocalContext.current

    // ---- Preview player ---------------------------------------------------------------------
    val exo = remember(video.uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(video.uri))
            prepare()
        }
    }
    DisposableEffect(exo) { onDispose { exo.release() } }

    var isPlaying by remember(exo) { mutableStateOf(false) }
    var positionSec by remember(exo) { mutableDoubleStateOf(0.0) }
    // Visible time range of the speed graph (pinch / buttons zoom it).
    var window by remember(video.uri) { mutableStateOf(TimeWindow.full(video.durationSec)) }
    DisposableEffect(exo) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlayingNow: Boolean) {
                isPlaying = isPlayingNow
            }
        }
        exo.addListener(listener)
        onDispose { exo.removeListener(listener) }
    }

    // Drive the preview speed from the curve: re-evaluate it as the playhead moves.
    val latestCurve by rememberUpdatedState(curve)
    LaunchedEffect(exo) {
        while (true) {
            positionSec = exo.currentPosition / 1000.0
            // While playing zoomed in, scroll the graph so the playhead stays visible.
            val w = window
            if (exo.isPlaying && w.span < video.durationSec && (positionSec < w.start || positionSec > w.end)) {
                window = TimeWindow(positionSec - w.span * 0.1, w.span).clamped(video.durationSec)
            }
            val target = latestCurve.speedAt(positionSec).toFloat()
            if (abs(exo.playbackParameters.speed - target) > 0.01f) {
                exo.setPlaybackParameters(PlaybackParameters(target))
            }
            delay(33)
        }
    }

    val exporting = state.export is ExportState.Running

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // ---- Video preview + transport -------------------------------------------------------
        Card {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(240.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black),
            ) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            useController = false
                            player = exo
                        }
                    },
                    update = { it.player = exo },
                    modifier = Modifier.fillMaxSize(),
                )
                Text(
                    formatSpeed(curve.speedAt(positionSec)),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Color(0x99000000))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = {
                        if (isPlaying) {
                            exo.pause()
                        } else {
                            if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0)
                            exo.play()
                        }
                    },
                ) { Text(if (isPlaying) "Pause" else "Play") }
                Spacer(Modifier.padding(4.dp))
                Slider(
                    value = (positionSec / video.durationSec).toFloat().coerceIn(0f, 1f),
                    onValueChange = { f ->
                        positionSec = f * video.durationSec
                        exo.seekTo((positionSec * 1000).toLong())
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                "${formatTime(positionSec)} / ${formatTime(video.durationSec)}   ·   Preview shows timing only; " +
                    "frame interpolation and no audio are applied on export.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // ---- Speed curve ---------------------------------------------------------------------
        Card {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Speed curve", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Zoom ${String.format(Locale.US, "%.1f", window.zoomLevel(video.durationSec))}x  ·  " +
                            "${formatTime(window.start)} – ${formatTime(window.end)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val zoomAround = { factor: Double ->
                    // Zoom around the playhead when it is visible, otherwise the centre of the view.
                    val anchor = if (positionSec in window.start..window.end) positionSec else window.start + window.span / 2
                    window = window.zoomAround(factor, anchor, (anchor - window.start) / window.span, video.durationSec)
                }
                TextButton(onClick = { zoomAround(1 / 1.8) }) { Text("−") }
                TextButton(onClick = { zoomAround(1.8) }) { Text("+") }
                TextButton(
                    onClick = { window = TimeWindow.full(video.durationSec) },
                    enabled = window.span < video.durationSec,
                ) { Text("Fit") }
            }
            Spacer(Modifier.height(8.dp))
            CurveEditor(
                curve = curve,
                points = state.points,
                selected = state.selected,
                positionSec = positionSec,
                window = window,
                onWindowChange = { window = it },
                onAdd = vm::addPoint,
                onSelect = vm::selectPoint,
                onMove = vm::movePoint,
                onDelete = vm::deletePoint,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp),
            )
            Spacer(Modifier.height(8.dp))

            val point = state.points.getOrNull(state.selected)
            if (point != null) {
                Text(
                    "Point ${state.selected + 1}  ·  ${formatTime(point.t)}  ·  ${formatSpeed(point.speed)}",
                    style = MaterialTheme.typography.labelLarge,
                )
                Slider(
                    value = speedToFraction(point.speed),
                    onValueChange = { vm.setSelectedSpeed(fractionToSpeed(it)) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { vm.setSelectedSpeed(1.0) }) { Text("Set to 1x") }
                    TextButton(
                        onClick = { vm.deletePoint(state.selected) },
                        enabled = state.selected in 1 until state.points.lastIndex,
                    ) { Text("Delete point") }
                }
            } else {
                Text(
                    "Tap the graph to add a point. Drag a point to change its time and speed; " +
                        "long-press an inner point to delete it. Pinch with two fingers to zoom the " +
                        "timeline, and drag with two fingers to pan. The line below 1x slows the video down.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MainViewModel.Preset.entries.forEach { preset ->
                    AssistChip(onClick = { vm.applyPreset(preset) }, label = { Text(preset.label) })
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Smooth curve", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(checked = state.smooth, onCheckedChange = vm::setSmooth)
            }
        }

        // ---- Export options ------------------------------------------------------------------
        Card {
            Text("Export", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))

            Text("Extra frames for slow sections", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(6.dp))
            Segmented(
                options = listOf(
                    "Off" to InterpolationMode.NONE,
                    "Blend" to InterpolationMode.BLEND,
                    "Smart" to InterpolationMode.SMART,
                ),
                selected = state.interpolation,
                onSelect = vm::setInterpolation,
                enabled = !exporting,
            )
            Text(
                when (state.interpolation) {
                    InterpolationMode.NONE -> "Repeats the nearest real frame. Fastest; slow-motion looks steppy."
                    InterpolationMode.BLEND -> "Cross-fades between frames. Fast and smooth, with some ghosting on quick motion."
                    InterpolationMode.SMART -> "Estimates motion on the GPU and synthesises in-between frames. " +
                        "Best quality; slower to export."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )

            Spacer(Modifier.height(12.dp))
            Text("Output frame rate", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(6.dp))
            Segmented(
                options = listOf(
                    "Source (${video.frameRate.roundToInt().coerceIn(12, 60)})" to 0,
                    "30" to 30,
                    "60" to 60,
                ),
                selected = state.outputFps,
                onSelect = vm::setOutputFps,
                enabled = !exporting,
            )

            Spacer(Modifier.height(12.dp))
            Text(
                "Result: ${formatTime(curve.outputDurationSec)} long (from ${formatTime(video.durationSec)}), " +
                    "${video.displayWidth}x${video.displayHeight}",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(12.dp))

            ExportSection(vm, state.export, context)
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ExportSection(vm: MainViewModel, export: ExportState, context: Context) {
    when (export) {
        ExportState.Idle -> Button(onClick = vm::startExport, modifier = Modifier.fillMaxWidth()) {
            Text("Export video")
        }
        is ExportState.Running -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LinearProgressIndicator(progress = { export.progress }, modifier = Modifier.fillMaxWidth())
            Text(
                "Exporting… ${(export.progress * 100).roundToInt()}%  (keep the app open)",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = vm::cancelExport, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        }
        is ExportState.Done -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Saved to Movies/SlowMo", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { openVideo(context, export.uri) }) { Text("Open") }
                OutlinedButton(onClick = { shareVideo(context, export.uri) }) { Text("Share") }
                TextButton(onClick = vm::dismissExport) { Text("Done") }
            }
        }
        is ExportState.Failed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Export failed: ${export.message}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            Button(onClick = vm::startExport, modifier = Modifier.fillMaxWidth()) { Text("Try again") }
        }
    }
}

@Composable
private fun <T> Segmented(
    options: List<Pair<String, T>>,
    selected: T,
    onSelect: (T) -> Unit,
    enabled: Boolean = true,
) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, (label, value) ->
            SegmentedButton(
                selected = value == selected,
                onClick = { onSelect(value) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
                enabled = enabled,
            ) { Text(label) }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) { content() }
    }
}

private fun openVideo(context: Context, uri: Uri) {
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, "video/mp4")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No video player installed; the file is still in the gallery.
    }
}

private fun shareVideo(context: Context, uri: Uri) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "video/mp4"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(Intent.createChooser(send, "Share video"))
    } catch (_: ActivityNotFoundException) {
    }
}
