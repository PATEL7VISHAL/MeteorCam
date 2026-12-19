package com.meteorcam.app.ui.dark

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meteorcam.app.ui.camera.ActiveRuler
import com.meteorcam.app.ui.camera.Dial
import com.meteorcam.app.ui.camera.DialColumn
import com.meteorcam.app.ui.camera.PresetButton
import com.meteorcam.app.ui.camera.RunPill
import com.meteorcam.camera.capture.CaptureCoordinator
import com.meteorcam.camera.capture.EnginePhase
import com.meteorcam.session.analysis.formatDuration
import com.meteorcam.session.analysis.formatShutter
import com.meteorcam.session.analysis.isoFollowsScene
import com.meteorcam.session.analysis.lockIso
import com.meteorcam.session.analysis.lockShutter
import com.meteorcam.session.analysis.resolveExposureNs
import com.meteorcam.session.analysis.shutterFollowsScene
import com.meteorcam.session.model.ExposureMode
import com.meteorcam.session.report.formatNs
import java.time.Instant

private val WARMUP_CHOICES = listOf(0, 5, 10, 15, 20, 30, 50)
private val DARK_FRAME_CHOICES = listOf(10, 15, 20, 25, 30)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DarkLibraryScreen(coordinator: CaptureCoordinator) {
    val darks by coordinator.darks.collectAsStateWithLifecycle()
    val capture by coordinator.capture.collectAsStateWithLifecycle()
    val settings by coordinator.settings.collectAsStateWithLifecycle()
    val report by coordinator.capability.collectAsStateWithLifecycle()
    val meter by coordinator.viewMeter.collectAsStateWithLifecycle()
    val presets by coordinator.presets.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { coordinator.refreshFiles() }
    val camera = report?.cameras?.firstOrNull { it.cameraId == settings.cameraId && it.error == null }
    val busy = capture.phase == EnginePhase.CAPTURING

    var darkShutterNs by remember { mutableLongStateOf(0L) }
    var darkIso by remember { mutableIntStateOf(settings.iso) }
    var copied by remember { mutableStateOf(false) }
    var dial by remember { mutableStateOf(Dial.SHUTTER) }
    var darkFrames by remember { mutableIntStateOf(20) }
    var warmupFrames by remember { mutableIntStateOf(0) }
    var warmupOpen by remember { mutableStateOf(false) }

    LaunchedEffect(camera?.cameraId, meter?.exposureTimeNs, meter?.iso, copied) {
        if (copied || camera == null) return@LaunchedEffect
        val manual = settings.copy(shutterAuto = false, isoAuto = false, exposureMode = ExposureMode.MANUAL)
        val shutter = if (shutterFollowsScene(settings)) {
            meter?.exposureTimeNs ?: resolveExposureNs(manual, camera)
        } else {
            resolveExposureNs(manual, camera)
        } ?: return@LaunchedEffect
        val iso = if (isoFollowsScene(settings)) meter?.iso ?: settings.iso else settings.iso
        darkShutterNs = shutter
        darkIso = iso
        copied = true
    }

    val intervalNs = darkShutterNs.takeIf { it > 0L }?.let { exposure ->
        val minFrame = camera?.selectedRaw?.minFrameDurationNs ?: 0L
        val stall = camera?.selectedRaw?.stallDurationNs ?: 0L
        maxOf(exposure, minFrame) + stall
    }
    val totalFrames = warmupFrames + darkFrames
    val estimateMs = intervalNs?.let { (totalFrames * it) / 1_000_000L }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Dark Library", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Cover the lens. These shutter and ISO values belong to this screen. Changing them does not change the camera screen. " +
                "Warm-up frames are discarded, then the dark frames are averaged into the master.",
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(48.dp), contentAlignment = Alignment.Center) {
                PresetButton(
                    presets = presets,
                    enabled = !busy && camera != null && copied,
                    isActive = { preset ->
                        preset.shutterNs == darkShutterNs && preset.iso == darkIso
                    },
                    onPick = { preset ->
                        val locked = lockIso(lockShutter(settings, preset.shutterNs), preset.iso)
                        val cameraNow = camera
                        darkShutterNs = cameraNow?.let { resolveExposureNs(locked, it) } ?: preset.shutterNs
                        darkIso = preset.iso
                    },
                    camera = camera,
                    onSave = {},
                    onDelete = {},
                    allowSave = false,
                )
            }
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                DialColumn("Shutter", if (darkShutterNs > 0L) formatShutter(darkShutterNs) else "—", dial == Dial.SHUTTER, false) {
                    dial = Dial.SHUTTER
                }
                DialColumn("ISO", darkIso.toString(), dial == Dial.ISO, false) { dial = Dial.ISO }
            }
            Box(Modifier.width(88.dp), contentAlignment = Alignment.CenterEnd) {
                Box {
                    RunPill(
                        if (warmupFrames == 0) "Warm-up" else "Warm $warmupFrames",
                        warmupFrames > 0,
                        !busy,
                    ) { warmupOpen = true }
                    DropdownMenu(expanded = warmupOpen, onDismissRequest = { warmupOpen = false }) {
                        WARMUP_CHOICES.forEach { count ->
                            DropdownMenuItem(
                                text = { Text(if (count == 0) "Off" else "$count frames") },
                                onClick = {
                                    warmupFrames = count
                                    warmupOpen = false
                                },
                            )
                        }
                    }
                }
            }
        }
        if (copied && camera != null) {
            ActiveRuler(
                modifier = Modifier.fillMaxWidth(),
                dial = if (dial == Dial.FOCUS) Dial.SHUTTER else dial,
                capturing = busy,
                exposureMin = camera.exposureTimeMinNs,
                exposureMax = camera.exposureTimeMaxNs,
                shutterReading = darkShutterNs.takeIf { it > 0L },
                isoShown = darkIso,
                isoMin = camera.isoMin,
                isoMax = camera.isoMax,
                focusMax = 0f,
                focusDiopters = 0f,
                onShutter = { darkShutterNs = it },
                onIso = { darkIso = it },
                onFocus = {},
                onFinished = {},
            )
        }
        Text(
            if (estimateMs != null) {
                "About ${formatDuration(estimateMs)} for $warmupFrames warm-up and $darkFrames dark frames at ${formatShutter(darkShutterNs)}, ISO $darkIso."
            } else {
                "The time estimate appears once the shutter is known."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        Text("Dark frames", style = MaterialTheme.typography.bodyMedium)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            DARK_FRAME_CHOICES.forEach { frames ->
                RunPill("$frames", darkFrames == frames, !busy) { darkFrames = frames }
            }
        }
        Button(
            onClick = {
                coordinator.requestDarkCapture(
                    frameCount = darkFrames,
                    exposureNs = darkShutterNs,
                    iso = darkIso,
                    warmupFrames = warmupFrames,
                )
            },
            enabled = !busy && copied && darkShutterNs > 0L,
        ) { Text("Capture dark") }
        if (busy) {
            Text("Capturing. Stacked ${capture.stackedFrames}, queue ${capture.stackQueued}.")
            Button(onClick = { coordinator.requestStop() }) { Text("Stop") }
        }
        capture.message?.let { Text(it) }
        Text("Masters", style = MaterialTheme.typography.titleMedium)
        if (darks.isEmpty()) {
            Text("No master darks yet.")
        }
        darks.forEach { dark ->
            Text(dark.id, style = MaterialTheme.typography.titleSmall)
            Text(
                "Lens ${dark.lensLabel.ifEmpty { "1" }}x (camera ${dark.cameraId}) · ${dark.width}×${dark.height} · ISO ${dark.iso} · " +
                    "${formatNs(dark.exposureNs)} · ${dark.frameCount} frames",
            )
            Text(
                Instant.ofEpochMilli(dark.createdAtEpochMs).toString(),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
