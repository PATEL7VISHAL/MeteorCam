package com.meteorcam.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meteorcam.camera.capture.CaptureCoordinator
import com.meteorcam.session.model.GalleryLocation
import com.meteorcam.session.model.StorageBudget
import com.meteorcam.session.report.formatBytes

@Composable
fun SettingsScreen(
    coordinator: CaptureCoordinator,
    onOpenProcessing: () -> Unit,
    onOpenCompatibility: () -> Unit,
) {
    val settings by coordinator.settings.collectAsStateWithLifecycle()
    val disk by coordinator.diskBytes.collectAsStateWithLifecycle()
    val galleryNote by coordinator.galleryNote.collectAsStateWithLifecycle()
    val fit by coordinator.fit.collectAsStateWithLifecycle()
    var folder by remember(settings.galleryRelativePath) { mutableStateOf(settings.galleryRelativePath) }
    LaunchedEffect(Unit) {
        coordinator.refreshFiles()
        coordinator.refreshFit()
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall)
        CompatibilityTile(
            level = fit?.overall,
            summary = fit?.summary ?: "Checking this phone…",
            onOpen = onOpenCompatibility,
        )
        com.meteorcam.app.ui.TitleWithInfo(
            title = "Gallery folder",
            info = "Session previews are copied here so they show in the phone gallery. RAW files go in the raw folder inside it. The folders are created if they are missing. Default is DCIM/MeteorCam.",
        )
        OutlinedTextField(
            value = folder,
            onValueChange = { folder = it },
            label = { Text("Folder") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        Button(onClick = {
            val path = GalleryLocation.sanitize(folder)
            folder = path
            coordinator.updateSettings { it.copy(galleryRelativePath = path) }
            coordinator.ensureGalleryFolder()
        }) { Text("Use this folder") }
        galleryNote?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
        com.meteorcam.app.ui.TitleWithInfo(
            title = "Storage budget",
            info = "The budget limits a run only while Keep every RAW is on. A normal session stores one stack, plus the gallery JPEG. Turn Keep stacked RAW off to keep only the preview after capture.",
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                StorageBudget.PREFERRED_BYTES to "500 MB",
                StorageBudget.DEFAULT_BUDGET_BYTES to "1 GB",
            ).forEach { (bytes, label) ->
                FilterChip(
                    selected = settings.storageBudgetBytes == bytes,
                    onClick = { coordinator.updateSettings { it.copy(storageBudgetBytes = bytes) } },
                    label = { Text(label) },
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(2_000_000_000L to "2 GB", 4_000_000_000L to "4 GB").forEach { (bytes, label) ->
                FilterChip(
                    selected = settings.storageBudgetBytes == bytes,
                    onClick = { coordinator.updateSettings { it.copy(storageBudgetBytes = bytes) } },
                    label = { Text(label) },
                )
            }
        }
        Text("Current budget: ${formatBytes(settings.storageBudgetBytes)}")
        Text("Usable disk: ${disk?.let(::formatBytes) ?: "not read"}")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            com.meteorcam.app.ui.TitleWithInfo(
                title = "Safe compute",
                info = "On by default. A shutter shorter than this phone can fully process uses a lighter path. Off keeps every computation, even if frames miss the queue.",
                modifier = Modifier.weight(1f),
            )
            androidx.compose.material3.Switch(
                checked = settings.safeCompute,
                onCheckedChange = { checked -> coordinator.updateSettings { it.copy(safeCompute = checked) } },
            )
        }
        com.meteorcam.app.ui.TitleWithInfo(
            title = "Processing buffer",
            info = "The camera keeps capturing while this many frames wait for the stacker. A full buffer drops the new frame from the stack.",
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(1, 2, 3, 6, 8).forEach { frames ->
                FilterChip(
                    selected = settings.processBufferFrames == frames,
                    onClick = { coordinator.updateSettings { it.copy(processBufferFrames = frames) } },
                    label = { Text("$frames") },
                )
            }
        }
        com.meteorcam.app.ui.TitleWithInfo(
            title = "App files",
            info = "The stack stays in memory until the session ends. A process kill loses it unless Keep every RAW was on. The finished session keeps the stacked JPEG, the timelapse, and a count of times the star lock broke.",
        )
        Text(coordinator.rootPath, style = MaterialTheme.typography.bodySmall)
        Button(onClick = onOpenProcessing) { Text("Processing notes") }
        Text(
            "MeteorCam ${com.meteorcam.app.BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
