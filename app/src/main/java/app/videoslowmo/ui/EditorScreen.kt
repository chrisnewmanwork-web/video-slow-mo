@file:OptIn(ExperimentalMaterial3Api::class)

package app.videoslowmo.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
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
import app.videoslowmo.AnalysisState
import app.videoslowmo.EditorState
import app.videoslowmo.model.Sensitivity
import app.videoslowmo.ExportState
import app.videoslowmo.MainViewModel
import app.videoslowmo.export.InterpolationMode
import app.videoslowmo.model.SpeedCurve
import app.videoslowmo.model.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun EditorApp(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val appContext = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            vm.loadVideo(uri)
            // Lets the progress notification show during long exports; the app works without it.
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
    val pickVideo = {
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    // Keep the screen awake while exporting in the foreground (a foreground service covers screen-off).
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
                    Text("Showjumping Slow-Mo", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    state.video?.let {
                        Text(
                            it.name,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                TextButton(onClick = vm::openTips) { Text("Tips") }
                if (state.video != null) {
                    TextButton(onClick = { pickVideo() }, enabled = !exporting) { Text("Change video") }
                }
            }

            if (state.showTips) TipsDialog(onDismiss = vm::dismissTips)
            if (state.askMethod && !state.showTips && state.video != null) {
                AlertDialog(
                    onDismissRequest = vm::dismissMethodPrompt,
                    title = { Text("How do you want to find the jumps?") },
                    text = {
                        Text(
                            "Let the app look for the horse jumping and suggest slow-downs (it can take a while on " +
                                "long clips), or watch the video and tap a button at each jump yourself.",
                        )
                    },
                    confirmButton = {
                        Column(horizontalAlignment = Alignment.End, modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = { vm.chooseMethod(auto = true) }) { Text("Find them automatically") }
                            TextButton(onClick = { vm.chooseMethod(auto = false) }) { Text("I'll mark them by hand") }
                            TextButton(onClick = vm::dismissMethodPrompt) { Text("Decide later") }
                        }
                    },
                )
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
        Spacer(Modifier.height(24.dp))
        AboutLine()
    }
}

@Composable
private fun AboutLine() {
    val context = LocalContext.current
    val version = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (e: Exception) {
            ""
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            "Showjumping Slow-Mo" + if (version.isNotEmpty()) "  ·  v$version" else "",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row {
            TextButton(onClick = { openLink(context, PRIVACY_URL) }) { Text("Privacy policy") }
            TextButton(onClick = { openLink(context, SUPPORT_URL) }) { Text("Support & feedback") }
        }
    }
}

private fun openLink(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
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
        var stalledMs = 0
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
            // Watchdog: if the player is meant to be playing but has stalled (can happen when the
            // preview speed changes abruptly), nudge it back to life.
            if (exo.playWhenReady && exo.playbackState != Player.STATE_ENDED && !exo.isPlaying) {
                stalledMs += 33
                if (stalledMs > 1200) {
                    stalledMs = 0
                    exo.seekTo(exo.currentPosition)
                    exo.play()
                }
            } else {
                stalledMs = 0
            }
            delay(33)
        }
    }

    // Set when a suggested jump is being previewed: playback pauses when it reaches this time.
    var previewEnd by remember(exo) { mutableStateOf<Double?>(null) }
    LaunchedEffect(exo) {
        while (true) {
            val end = previewEnd
            if (end != null && exo.currentPosition / 1000.0 >= end) {
                exo.pause()
                previewEnd = null
            }
            delay(50)
        }
    }

    val exporting = state.export is ExportState.Running
    val scroll = rememberScrollState()
    val tapMode = state.tapMode
    var lastMark by remember(video.uri) { mutableStateOf<Double?>(null) }
    val haptics = LocalHapticFeedback.current
    // Switching to tap mode brings the "Slow down the jumps" card into view so the speed and length can be
    // chosen first; its Start marking button then scrolls back up to the video.
    var suggestTop by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(tapMode) { if (tapMode) scroll.animateScrollTo((suggestTop - 24).coerceAtLeast(0)) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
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
                if (tapMode) {
                    Button(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            val wasPlaying = exo.playWhenReady
                            val at = exo.currentPosition / 1000.0
                            previewEnd = null
                            vm.markMoment(at)
                            lastMark = at
                            // Marking edits the curve (and so the preview speed) mid-playback; make sure
                            // playback carries on from exactly where it was.
                            if (wasPlaying) {
                                exo.seekTo((at * 1000).toLong())
                                exo.play()
                            }
                        },
                        enabled = !exporting,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(10.dp),
                    ) { Text("Slow down here") }
                    lastMark?.let {
                        Text(
                            "Marked ${formatTime(it)}",
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(10.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color(0x99000000))
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White,
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = {
                        previewEnd = null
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
                        previewEnd = null
                        positionSec = f * video.durationSec
                        exo.seekTo((positionSec * 1000).toLong())
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                "${formatTime(positionSec)} / ${formatTime(video.durationSec)}   ·   Preview shows timing only; " +
                    "extra frames are generated on export, and the audio pitch follows the speed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // ---- Offer to reload settings saved for this video (stays at the top so it is seen) -----------
        val saved = state.savedProject
        if (state.offerSaved && saved != null) {
            Card {
                Text("Saved settings found", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "You saved settings for this video on ${formatSavedDate(saved.savedAt)}: the speed curve, " +
                        "export options and jump suggestions. Load them?",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = vm::loadSavedProject, enabled = !exporting) { Text("Load saved settings") }
                    OutlinedButton(onClick = vm::dismissSavedOffer) { Text("Not now") }
                }
            }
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
                highlights = state.moments
                    .filterIndexed { i, _ -> i !in state.disabledMoments }
                    .map { it.start to it.end },
            )
            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(onClick = vm::undo, enabled = state.canUndo) { Text("Undo") }
                OutlinedButton(onClick = vm::redo, enabled = state.canRedo) { Text("Redo") }
                Spacer(Modifier.weight(1f))
            }
            Spacer(Modifier.height(4.dp))
            OutlinedButton(
                onClick = { vm.slowDownAt(positionSec) },
                modifier = Modifier.fillMaxWidth(),
                enabled = !exporting,
            ) { Text("Slow down here (${formatSpeed(state.suggestedSpeed)}) at ${formatTime(positionSec)}") }
            Text(
                "Missed a jump? Scrub the video to it and tap this to add a slow-down around the current moment.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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

        // ---- Auto-suggest slow-down moments -------------------------------------------------------
        Box(Modifier.onGloballyPositioned { suggestTop = it.positionInParent().y.toInt() }) {
        Card {
            SuggestionsSection(
                vm = vm,
                state = state,
                tapMode = tapMode,
                onTapMode = vm::setTapMode,
                onStartMarking = { scope.launch { scroll.animateScrollTo(0) } },
                onSeek = { sec ->
                    positionSec = sec
                    exo.seekTo((sec * 1000).toLong())
                    // Bring the moment into view on the graph if it is outside the zoomed window.
                    if (sec < window.start || sec > window.end) {
                        window = TimeWindow(sec - window.span * 0.2, window.span).clamped(video.durationSec)
                    }
                },
                onPlay = { start, end ->
                    previewEnd = end
                    exo.seekTo((start * 1000).toLong())
                    exo.play()
                    positionSec = start
                    if (start < window.start || start > window.end) {
                        window = TimeWindow(start - window.span * 0.2, window.span).clamped(video.durationSec)
                    }
                },
            )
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
                ),
                selected = state.interpolation,
                onSelect = vm::setInterpolation,
                enabled = !exporting,
            )
            Text(
                when (state.interpolation) {
                    InterpolationMode.NONE -> "Repeats the nearest real frame. Fastest; slow-motion looks steppy."
                    InterpolationMode.BLEND -> "Cross-fades between neighbouring frames for smooth slow motion."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
            if (state.interpolation == InterpolationMode.BLEND) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Reduce ghosting", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Lines the cross-fade up with the camera pan so the background and fence don't " +
                                "double up. Slightly slower to export. Recommended for video shot outdoors, " +
                                "where it works best.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.reduceGhosting,
                        onCheckedChange = vm::setReduceGhosting,
                        enabled = !exporting,
                    )
                }
            }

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

        // ---- Settings for this video (bottom of the screen, after export) ------------------------------
        Card {
            Text("Settings for this video", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(
                if (saved != null) {
                    "Last saved ${formatSavedDate(saved.savedAt)}. Saving again replaces it."
                } else {
                    "Save your speed curve, export options and jump suggestions so you can reload them " +
                        "next time you open this video."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = vm::saveProject) { Text(if (saved != null) "Save again" else "Save settings") }
                if (saved != null) {
                    OutlinedButton(onClick = vm::loadSavedProject, enabled = !exporting) { Text("Load saved") }
                    TextButton(onClick = vm::deleteSavedProject) { Text("Forget") }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { AboutLine() }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun SuggestionsSection(
    vm: MainViewModel,
    state: EditorState,
    tapMode: Boolean,
    onTapMode: (Boolean) -> Unit,
    onStartMarking: () -> Unit,
    onSeek: (Double) -> Unit,
    onPlay: (Double, Double) -> Unit,
) {
    Text("Slow down the jumps", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(8.dp))
    Segmented(
        options = listOf("Auto detect" to false, "Tap to mark" to true),
        selected = tapMode,
        onSelect = onTapMode,
        enabled = state.analysis !is AnalysisState.Running,
    )
    Spacer(Modifier.height(10.dp))

    if (tapMode) {
        Text(
            "Play the video and tap \"Slow down here\" on the video each time the horse jumps. Each tap adds a " +
                "slow-down starting just before the tap, at the slow-down speed below. Made a mistake? Use Undo " +
                "under the speed graph.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        Text("Slow-down speed", style = MaterialTheme.typography.labelLarge)
        Segmented(
            options = listOf("0.5x" to 0.5, "0.25x" to 0.25, "0.15x" to 0.15),
            selected = state.suggestedSpeed,
            onSelect = vm::setSuggestedSpeed,
        )
        Text(
            "Recommended: 0.5x gives a much more professional-looking result.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        Text("Length of each slow-down", style = MaterialTheme.typography.labelLarge)
        Segmented(
            options = listOf("Short" to 1.0, "Standard" to 1.5, "Long" to 2.5),
            selected = state.markLength,
            onSelect = vm::setMarkLength,
        )
        Spacer(Modifier.height(12.dp))
        Button(onClick = onStartMarking, modifier = Modifier.fillMaxWidth()) { Text("Start marking") }
        return
    }

    Text(
        "Finds the horse in the video and suggests slow motion for the moments it is jumping. " +
            "Works best when the camera follows the horse. Runs on your phone and can take a while on long clips.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(10.dp))

    when (val analysis = state.analysis) {
        AnalysisState.Idle -> Button(onClick = vm::analyseJumps, modifier = Modifier.fillMaxWidth()) {
            Text("Find jumps")
        }
        is AnalysisState.Running -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LinearProgressIndicator(progress = { analysis.progress }, modifier = Modifier.fillMaxWidth())
            Text("Looking for the horse… ${(analysis.progress * 100).roundToInt()}%", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = vm::cancelAnalysis, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        }
        is AnalysisState.Failed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Couldn't analyse the video: ${analysis.message}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Button(onClick = vm::analyseJumps, modifier = Modifier.fillMaxWidth()) { Text("Try again") }
        }
        is AnalysisState.Ready -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val pct = if (analysis.totalFrames == 0) 0 else 100 * analysis.horseFrames / analysis.totalFrames
            Text(
                "Horse found in $pct% of the frames.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text("Sensitivity", style = MaterialTheme.typography.labelLarge)
            Segmented(
                options = Sensitivity.entries.map { it.label to it },
                selected = state.sensitivity,
                onSelect = vm::setSensitivity,
            )

            Text("Slow-down speed", style = MaterialTheme.typography.labelLarge)
            Segmented(
                options = listOf("0.5x" to 0.5, "0.25x" to 0.25, "0.15x" to 0.15),
                selected = state.suggestedSpeed,
                onSelect = vm::setSuggestedSpeed,
            )
            Text(
                "Recommended: 0.5x gives a much more professional-looking result.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (state.moments.isEmpty()) {
                Text(
                    if (analysis.horseFrames < 5) {
                        "No horse was found, so there is nothing to suggest. Try a clip where the horse is " +
                            "clearly visible."
                    } else {
                        "No jumps found. Try a higher sensitivity, or set the slow-down by hand on the graph."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else {
                state.moments.forEachIndexed { i, moment ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        state.video?.let { video ->
                            MomentThumb(video, (moment.start + moment.end) / 2) { onPlay(moment.start, moment.end) }
                            Spacer(Modifier.padding(5.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Jump ${i + 1}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${formatTime(moment.start)} – ${formatTime(moment.end)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = { onSeek(moment.start) }) { Text("Go to") }
                        }
                        Switch(checked = i !in state.disabledMoments, onCheckedChange = { vm.toggleMoment(i) })
                    }
                }
                Text(
                    "Tap a picture to play that jump and check it, then switch off any that aren't jumps. " +
                        "Shaded areas on the graph show the suggested moments. Applying replaces the current speed " +
                        "curve; you can still adjust it afterwards.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = vm::applySuggestions,
                    enabled = state.moments.size > state.disabledMoments.size,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Apply to speed curve") }
            }
            OutlinedButton(onClick = vm::analyseJumps, modifier = Modifier.fillMaxWidth()) { Text("Analyse again") }
        }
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
                "Exporting… ${(export.progress * 100).roundToInt()}%  (keeps running if the screen locks)",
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


@Composable
private fun TipsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Quick tips") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("1. Pick a video, then choose whether the app finds the jumps automatically or you mark them by hand with \"Tap to mark\".")
                Text("2. Pinch the speed curve to zoom in. Tap the graph to add a point and drag a point to change its time and speed.")
                Text("3. 0.5x is the slow-down speed that gives the most professional look.")
                Text("4. Export with Blend and Reduce ghosting on, especially for video shot outdoors.")
                Text("Your choices are remembered for next time. Reopen these tips any time with \"Tips\".")
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Got it") } },
        dismissButton = {
            TextButton(
                onClick = {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_URL))
                    try {
                        context.startActivity(intent)
                    } catch (_: ActivityNotFoundException) {
                        // No browser installed.
                    }
                },
            ) { Text("Privacy policy") }
        },
    )
}


/** A still from the middle of a suggested jump. Tap to play the jump in the preview. */
@Composable
private fun MomentThumb(video: VideoInfo, timeSec: Double, onClick: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, video.uri, timeSec) {
        value = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, video.uri)
                val w = 320
                val h = (w * video.displayHeight.toFloat() / video.displayWidth).roundToInt().coerceAtLeast(16)
                retriever.getScaledFrameAtTime((timeSec * 1_000_000).toLong(), MediaMetadataRetriever.OPTION_CLOSEST, w, h)
            } catch (_: Exception) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
    }
    val aspect = (video.displayWidth.toFloat() / video.displayHeight).coerceIn(0.5f, 2f)
    Box(
        modifier = Modifier
            .size(width = (64 * aspect).dp, height = 64.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.Black)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        bitmap?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = "Play this jump",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Text(
            "▶",
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(Color(0x99000000))
                .padding(horizontal = 8.dp, vertical = 2.dp),
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

private fun formatSavedDate(millis: Long): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
        .format(java.util.Date(millis))

private const val SUPPORT_URL = "https://github.com/chrisnewmanwork-web/video-slow-mo/issues"
private const val PRIVACY_URL = "https://github.com/chrisnewmanwork-web/video-slow-mo/blob/main/PRIVACY.md"
