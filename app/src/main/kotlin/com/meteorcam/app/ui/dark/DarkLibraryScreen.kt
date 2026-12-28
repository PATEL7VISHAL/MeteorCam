package com.meteorcam.app.ui.dark

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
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
    val galleryNote by coordinator.galleryNote.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { coordinator.refreshFiles() }
    val busy = capture.phase == EnginePhase.CAPTURING

    var darkCameraId by remember { mutableStateOf(settings.cameraId) }
    var darkShutterNs by remember { mutableLongStateOf(0L) }
    var darkIso by remember { mutableIntStateOf(settings.iso) }
    var copied by remember { mutableStateOf(false) }
    var dial by remember { mutableStateOf(Dial.SHUTTER) }
    var darkFrames by remember { mutableIntStateOf(20) }
    var warmupFrames by remember { mutableIntStateOf(0) }
    var warmupOpen by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<String?>(null) }
    var pendingExport by remember { mutableStateOf<String?>(null) }
    val camera = report?.cameras?.firstOrNull { it.cameraId == darkCameraId && it.error == null }
        ?: report?.cameras?.firstOrNull { it.cameraId == settings.cameraId && it.error == null }

    LaunchedEffect(settings.cameraId, meter?.exposureTimeNs, meter?.iso, copied) {
        if (copied) return@LaunchedEffect
        val source = report?.cameras?.firstOrNull { it.cameraId == settings.cameraId && it.error == null } ?: return@LaunchedEffect
        val manual = settings.copy(shutterAuto = false, isoAuto = false, exposureMode = ExposureMode.MANUAL)
        val shutter = if (shutterFollowsScene(settings)) {
            meter?.exposureTimeNs ?: resolveExposureNs(manual, source)
        } else {
            resolveExposureNs(manual, source)
        } ?: return@LaunchedEffect
        val iso = if (isoFollowsScene(settings)) meter?.iso ?: settings.iso else settings.iso
        darkCameraId = source.cameraId
        darkShutterNs = shutter.let { value ->
            val min = source.exposureTimeMinNs
            val max = source.exposureTimeMaxNs
            if (min != null && max != null && max >= min) value.coerceIn(min, max) else value
        }
        darkIso = iso.let { value ->
            val min = source.isoMin
            val max = source.isoMax
            if (min != null && max != null && max >= min) value.coerceIn(min, max) else value
        }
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
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Dark Library", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            com.meteorcam.app.ui.InfoHint(
                "Cover the lens. Lens, shutter, and ISO belong to this screen. Changing them does not change the camera screen. " +
                    "Warm-up frames are discarded, then the dark frames are averaged into the master.",
            )
        }
        DarkLensRow(
            cameras = report?.cameras.orEmpty(),
            selectedId = camera?.cameraId,
            enabled = !busy && copied,
            onPick = { lens ->
                darkCameraId = lens.cameraId
                val min = lens.exposureTimeMinNs
                val max = lens.exposureTimeMaxNs
                if (min != null && darkShutterNs < min) darkShutterNs = min
                if (max != null && darkShutterNs > max) darkShutterNs = max
                val isoMin = lens.isoMin
                val isoMax = lens.isoMax
                if (isoMin != null && darkIso < isoMin) darkIso = isoMin
                if (isoMax != null && darkIso > isoMax) darkIso = isoMax
            },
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
            Box(Modifier.width(104.dp), contentAlignment = Alignment.CenterEnd) {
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
                    cameraId = camera?.cameraId,
                )
            },
            enabled = !busy && copied && darkShutterNs > 0L,
        ) { Text("Capture dark") }
        if (busy) {
            Text("Capturing. Stacked ${capture.stackedFrames}, queue ${capture.stackQueued}.")
            Button(onClick = { coordinator.requestStop() }) { Text("Stop") }
        }
        capture.message?.let { Text(it) }
        galleryNote?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
        com.meteorcam.app.ui.TitleWithInfo(
            title = "Masters",
            info = "The dot is dark quality after capture: red is a bad dark, then orange, yellow, and green for a very good covered dark. The note shows the frame count. Older masters stay gray.",
        )
        if (darks.isEmpty()) {
            Text("No master darks yet.")
        }
        darks.forEach { dark ->
            DarkMasterTile(
                dark = dark,
                enabled = !busy,
                onExport = { pendingExport = dark.id },
                onDelete = { pendingDelete = dark.id },
            )
        }
    }
    pendingExport?.let { id ->
        AlertDialog(
            onDismissRequest = { pendingExport = null },
            title = { Text("Save this master dark?") },
            text = { Text("The master dark RAW will be saved to the gallery raw folder.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        coordinator.exportDark(id)
                        pendingExport = null
                    },
                ) { Text("Save RAW") }
            },
            dismissButton = { TextButton(onClick = { pendingExport = null }) { Text("Cancel") } },
        )
    }
    pendingDelete?.let { id ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete this dark?") },
            text = { Text("The master dark and its Dark capture session will be removed.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        coordinator.deleteDark(id)
                        pendingDelete = null
                    },
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun DarkLensRow(
    cameras: List<com.meteorcam.session.model.CameraCapability>,
    selectedId: String?,
    enabled: Boolean,
    onPick: (com.meteorcam.session.model.CameraCapability) -> Unit,
) {
    val usable = cameras.filter { it.error == null }
    val selected = usable.firstOrNull { it.cameraId == selectedId }
    val faces = usable.filter { it.physicalId == null && it.cropFactor == 1 }
        .distinctBy { it.lensFacing }
    val lenses = usable.filter { it.lensFacing == selected?.lensFacing }.sortedBy { it.lensZoom }
    if (faces.size <= 1 && lenses.size <= 1) return
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (faces.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                faces.forEach { face ->
                    val on = selected?.lensFacing == face.lensFacing
                    Text(
                        text = if (face.lensFacing == "FRONT") "Front" else "Rear",
                        color = if (on) scheme.onPrimary else scheme.onSurface,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (on) scheme.primary else scheme.surfaceVariant)
                            .clickable(enabled = enabled && !on) {
                                val next = usable.firstOrNull {
                                    it.lensFacing == face.lensFacing && it.physicalId == null && it.cropFactor == 1
                                } ?: face
                                onPick(next)
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
        if (lenses.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                lenses.forEach { lens ->
                    val on = lens.cameraId == selectedId
                    val label = lens.lensLabel.ifEmpty { "1" }
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(if (on) scheme.primary else scheme.surfaceVariant)
                            .clickable(enabled = enabled && !on) { onPick(lens) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (on) "${label}x" else label,
                            color = if (on) scheme.onPrimary else scheme.onSurface,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DarkMasterTile(
    dark: com.meteorcam.session.model.DarkRecord,
    enabled: Boolean,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        DarkQualityDot(dark.qualityScore)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(dark.id, style = MaterialTheme.typography.titleSmall)
            Text(
                "Lens ${dark.lensLabel.ifEmpty { "1" }}x · ISO ${dark.iso} · ${formatNs(dark.exposureNs)} · ${dark.frameCount} frames",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                dark.qualityScore?.let { score ->
                    "Quality $score/100 · ${dark.qualityNote.ifEmpty { darkQualityLabel(score) }}"
                } ?: "Quality not rated",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(enabled = enabled, onClick = onExport),
            contentAlignment = Alignment.Center,
        ) {
            Text("⤓", style = MaterialTheme.typography.titleMedium)
        }
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surface)
                .clickable(enabled = enabled, onClick = onDelete),
            contentAlignment = Alignment.Center,
        ) {
            Text("✕", style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun DarkQualityDot(score: Int?) {
    Box(
        Modifier
            .size(12.dp)
            .clip(CircleShape)
            .background(darkQualityColor(score)),
    )
}

private fun darkQualityLabel(score: Int): String = when {
    score >= 85 -> "Very good"
    score >= 70 -> "Good"
    score >= 50 -> "Fair"
    score >= 30 -> "Weak"
    else -> "Bad"
}

private fun darkQualityColor(score: Int?): Color {
    if (score == null) return Color(0xFF8A8F98)
    val t = (score.coerceIn(0, 100) / 100f)
    val red = Color(0xFFE53935)
    val orange = Color(0xFFFB8C00)
    val yellow = Color(0xFFFDD835)
    val green = Color(0xFF43A047)
    return when {
        t < 0.33f -> lerp(red, orange, t / 0.33f)
        t < 0.66f -> lerp(orange, yellow, (t - 0.33f) / 0.33f)
        else -> lerp(yellow, green, (t - 0.66f) / 0.34f)
    }
}
