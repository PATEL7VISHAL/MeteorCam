package com.meteorcam.app.ui.dark

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meteorcam.camera.capture.CaptureCoordinator
import com.meteorcam.camera.capture.EnginePhase
import com.meteorcam.session.report.formatNs
import java.time.Instant

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DarkLibraryScreen(coordinator: CaptureCoordinator) {
    val darks by coordinator.darks.collectAsStateWithLifecycle()
    val capture by coordinator.capture.collectAsStateWithLifecycle()
    val settings by coordinator.settings.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { coordinator.refreshFiles() }
    val busy = capture.phase == EnginePhase.CAPTURING
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Dark Library", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Cover the lens. Use the same camera, shutter, and ISO as the sky session. " +
                "Each dark is averaged and then released. A matching master is subtracted from every later light frame before alignment. " +
                "The camera screen asks for this dark before an astro stack when none matches.",
        )
        Text(
            "Current controls: ISO ${settings.iso}, exposure ${settings.exposurePreset}. " +
                "Automatic shutter or ISO uses the values of your last light capture, because a covered lens would change the meter.",
            style = MaterialTheme.typography.bodySmall,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf(10, 15, 20, 25, 30).forEach { frames ->
                Button(onClick = { coordinator.requestDarkCapture(frames) }, enabled = !busy) {
                    Text("$frames frames")
                }
            }
        }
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
