package com.meteorcam.app.ui.sessions

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meteorcam.camera.capture.CaptureCoordinator
import com.meteorcam.camera.capture.EnginePhase
import com.meteorcam.session.report.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

internal fun reportSummary(text: String, lines: Int = 6): String =
    text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(lines).joinToString("\n")

internal fun formatAgo(elapsedMs: Long): String {
    val s = (elapsedMs / 1000L).coerceAtLeast(0L)
    return when {
        s < 60 -> "${s}s ago"
        s < 3600 -> "${s / 60}m ${s % 60}s ago"
        s < 86_400 -> "${s / 3600}h ${(s % 3600) / 60}m ago"
        else -> "${s / 86_400}d ${(s % 86_400) / 3600}h ago"
    }
}

private val LocalPhotoClock = staticCompositionLocalOf { System.currentTimeMillis() }

/** One clock for the Photos list. Recent cards refresh every 5 seconds. */
@Composable
private fun AgoText(startedAtEpochMs: Long) {
    val now = LocalPhotoClock.current
    val clock = java.time.format.DateTimeFormatter.ofPattern("d MMM, HH:mm")
        .format(Instant.ofEpochMilli(startedAtEpochMs).atZone(java.time.ZoneId.systemDefault()))
    Text(
        "Captured ${formatAgo(now - startedAtEpochMs)} · $clock",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
fun SessionsScreen(coordinator: CaptureCoordinator, onOpen: (String) -> Unit) {
    val sessions by coordinator.sessions.collectAsStateWithLifecycle()
    val capture by coordinator.capture.collectAsStateWithLifecycle()
    var generation by remember { mutableIntStateOf(0) }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var confirm by remember { mutableStateOf<List<String>?>(null) }
    var fineTuneId by remember { mutableStateOf<String?>(null) }
    var fineTuneMedia by remember { mutableStateOf<com.meteorcam.camera.finetune.SessionMedia?>(null) }
    val busy = capture.phase == EnginePhase.CAPTURING
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        coordinator.refreshFiles()
        if (coordinator.rebuildColorPreviews()) generation += 1
    }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            kotlinx.coroutines.delay(5_000L)
        }
    }
    CompositionLocalProvider(LocalPhotoClock provides now) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Photos", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            if (selecting && selected.isNotEmpty()) {
                TextButton(onClick = { confirm = selected.toList() }, enabled = !busy) {
                    Text("Delete ${selected.size}")
                }
            }
            TextButton(
                onClick = {
                    selecting = !selecting
                    if (!selecting) selected = emptySet()
                },
                enabled = sessions.isNotEmpty() && !busy,
            ) { Text(if (selecting) "Cancel" else "Select") }
        }
        if (sessions.isEmpty()) {
            Text("No sessions yet. A capture from the camera screen appears here.")
        }
        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(sessions, key = { it.manifest.id }) { session ->
                val id = session.manifest.directoryName
                val picked = id in selected
                Card(
                    onClick = {
                        if (selecting) {
                            selected = if (picked) selected - id else selected + id
                        } else {
                            onOpen(id)
                        }
                    },
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box {
                            SessionPreview(
                                path = coordinator.sessionPreviewPath(id),
                                sample = 4,
                                generation = generation,
                                expand = false,
                                modifier = Modifier.fillMaxWidth().height(210.dp),
                            )
                            if (selecting) {
                                Box(
                                    Modifier
                                        .align(Alignment.TopStart)
                                        .padding(8.dp)
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .background(if (picked) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.45f)),
                                )
                            } else {
                                val media by produceState<com.meteorcam.camera.finetune.SessionMedia?>(null, id, generation) {
                                    value = coordinator.sessionMedia(id)
                                }
                                val canTune = media?.any == true && !busy
                                Box(
                                    Modifier
                                        .align(Alignment.TopStart)
                                        .padding(8.dp)
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = if (canTune) 0.55f else 0.28f))
                                        .clickable(enabled = canTune) {
                                            fineTuneId = id
                                            fineTuneMedia = media
                                        }
                                        .semantics { contentDescription = "Fine-tune" },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (media == null) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = Color.White,
                                        )
                                    } else {
                                        TuneMark(enabled = canTune)
                                    }
                                }
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(8.dp)
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(Color.Black.copy(alpha = 0.55f))
                                        .clickable(enabled = !busy) { confirm = listOf(id) }
                                        .semantics { contentDescription = "Delete" },
                                    contentAlignment = Alignment.Center,
                                ) { TrashMark() }
                            }
                        }
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(id, style = MaterialTheme.typography.titleMedium)
                            val stack by produceState<com.meteorcam.session.model.StackRecord?>(null, id, generation) {
                                value = withContext(Dispatchers.IO) { coordinator.sessionStackRecord(id) }
                            }
                            val counts = stack?.let {
                                val missed = if (it.bufferOverflows > 0) " · ${it.bufferOverflows} dropped" else ""
                                val moving = it.motionEvents?.let { count -> " · $count moving" } ?: ""
                                "${session.manifest.capturedFrames} shot · ${it.integratedFrames} stacked · ${it.alignmentSkips} left out$missed$moving"
                            } ?: "${session.manifest.capturedFrames} frames"
                            Text(
                                "$counts · ${session.manifest.status}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            AgoText(session.manifest.startedAtEpochMs)
                            val gallery by produceState<String?>(null, id, generation) {
                                value = withContext(Dispatchers.IO) { coordinator.sessionGalleryLocation(id) }
                            }
                            Text(
                                gallery ?: if (session.rawFileCount == 0) {
                                    "Preview stays in the app until it is copied to the gallery."
                                } else {
                                    "${session.rawFileCount} DNG files · ${formatBytes(session.manifest.bytesWritten)}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
    confirm?.let { ids ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (ids.size == 1) "Delete this photo?" else "Delete ${ids.size} photos?") },
            text = { Text("The session and its gallery copy will be removed.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        coordinator.deleteSessions(ids)
                        confirm = null
                        selected = emptySet()
                        selecting = false
                    },
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
    val tuneId = fineTuneId
    val tuneMedia = fineTuneMedia
    if (tuneId != null && tuneMedia != null) {
        FineTuneDialog(
            coordinator = coordinator,
            sessionId = tuneId,
            media = tuneMedia,
            onDismiss = {
                fineTuneId = null
                fineTuneMedia = null
            },
        )
    }
    }
}

@Composable
fun SessionDetailScreen(coordinator: CaptureCoordinator, id: String, onBack: () -> Unit, onDeleted: () -> Unit) {
    val text by produceState<String?>(null, id) {
        value = withContext(Dispatchers.IO) { coordinator.benchmarkText(id) }
    }
    val galleryNote by coordinator.galleryNote.collectAsStateWithLifecycle()
    val saved by produceState<String?>(null, id) {
        value = withContext(Dispatchers.IO) { coordinator.sessionGalleryLocation(id) }
    }
    var generation by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf(false) }
    var fineTuneOpen by remember { mutableStateOf(false) }
    val media by produceState<com.meteorcam.camera.finetune.SessionMedia?>(null, id, generation) {
        value = coordinator.sessionMedia(id)
    }
    val capture by coordinator.capture.collectAsStateWithLifecycle()
    val busy = capture.phase == EnginePhase.CAPTURING
    LaunchedEffect(id) {
        if (coordinator.rebuildColorPreviews()) generation += 1
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TextButton(onClick = onBack) { Text("Photos") }
        Text(id, style = MaterialTheme.typography.headlineSmall)
        val stack by produceState<com.meteorcam.session.model.StackRecord?>(null, id) {
            value = withContext(Dispatchers.IO) { coordinator.sessionStackRecord(id) }
        }
        stack?.let { record ->
            val moving = record.motionEvents?.let { count ->
                val held = record.heldFrames ?: 0
                "$count moving · $held frames after the star lock broke"
            }
            Text(
                listOfNotNull(
                    "${record.integratedFrames} stacked",
                    "${record.alignmentSkips} left out of the stack",
                    moving,
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        SessionPreview(
            path = coordinator.sessionPreviewPath(id),
            sample = 2,
            generation = generation,
            expand = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(saved ?: "This preview is not in the gallery yet.", style = MaterialTheme.typography.bodyMedium)
        galleryNote?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
        Button(onClick = { coordinator.saveSessionToGallery(id) }) { Text("Save to gallery") }
        Button(onClick = { coordinator.exportStackedRaw(id) }, enabled = !busy && media?.raw == true) { Text("Save stacked RAW") }
        if (media != null && media?.raw != true) {
            Text(
                "This session has no stacked RAW. Save stacked RAW and Fine-tune RAW need the stacked mean.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Button(
            onClick = { fineTuneOpen = true },
            enabled = !busy && media?.any == true,
        ) { Text(if (media == null) "Checking files" else "Fine-tune") }
        TextButton(onClick = { confirm = true }, enabled = !busy) { Text("Delete") }
        if (confirm) {
            AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text("Delete this photo?") },
                text = { Text("The session and its gallery copy will be removed.") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            coordinator.deleteSessions(listOf(id))
                            confirm = false
                            onDeleted()
                        },
                    ) { Text("Delete") }
                },
                dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
            )
        }
        val report = text
        if (report != null) {
            Text("Summary", style = MaterialTheme.typography.titleMedium)
            Text(reportSummary(report), style = MaterialTheme.typography.bodyMedium)
            Text("Full report", style = MaterialTheme.typography.titleMedium)
        }
        SelectionContainer {
            Text(
                report ?: "This session has no capture report.",
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
        }
    }
    val readyMedia = media
    if (fineTuneOpen && readyMedia != null) {
        FineTuneDialog(
            coordinator = coordinator,
            sessionId = id,
            media = readyMedia,
            onDismiss = { fineTuneOpen = false },
        )
    }
}

@Composable
private fun TuneMark(enabled: Boolean) {
    val color = if (enabled) Color.White else Color.White.copy(alpha = 0.45f)
    Canvas(Modifier.size(18.dp)) {
        val s = size.minDimension
        listOf(0.28f, 0.5f, 0.72f).forEachIndexed { index, y ->
            val cy = s * y
            drawLine(color, Offset(s * 0.12f, cy), Offset(s * 0.88f, cy), strokeWidth = s * 0.08f, cap = StrokeCap.Round)
            val knob = s * (0.32f + index * 0.18f)
            drawCircle(color, radius = s * 0.08f, center = Offset(knob, cy))
        }
    }
}

@Composable
private fun TrashMark() {
    Canvas(Modifier.size(18.dp)) {
        val s = size.minDimension
        val w = s * 0.09f
        drawLine(Color.White, Offset(s * 0.38f, s * 0.18f), Offset(s * 0.62f, s * 0.18f), strokeWidth = w, cap = StrokeCap.Round)
        drawLine(Color.White, Offset(s * 0.38f, s * 0.18f), Offset(s * 0.38f, s * 0.30f), strokeWidth = w, cap = StrokeCap.Round)
        drawLine(Color.White, Offset(s * 0.62f, s * 0.18f), Offset(s * 0.62f, s * 0.30f), strokeWidth = w, cap = StrokeCap.Round)
        drawLine(Color.White, Offset(s * 0.16f, s * 0.34f), Offset(s * 0.84f, s * 0.34f), strokeWidth = w, cap = StrokeCap.Round)
        drawLine(Color.White, Offset(s * 0.24f, s * 0.42f), Offset(s * 0.32f, s * 0.86f), strokeWidth = w, cap = StrokeCap.Round)
        drawLine(Color.White, Offset(s * 0.76f, s * 0.42f), Offset(s * 0.68f, s * 0.86f), strokeWidth = w, cap = StrokeCap.Round)
        drawLine(Color.White, Offset(s * 0.32f, s * 0.86f), Offset(s * 0.68f, s * 0.86f), strokeWidth = w, cap = StrokeCap.Round)
        drawLine(Color.White, Offset(s * 0.42f, s * 0.48f), Offset(s * 0.44f, s * 0.76f), strokeWidth = w * 0.75f, cap = StrokeCap.Round)
        drawLine(Color.White, Offset(s * 0.58f, s * 0.48f), Offset(s * 0.56f, s * 0.76f), strokeWidth = w * 0.75f, cap = StrokeCap.Round)
    }
}

@Composable
private fun SessionPreview(path: String, sample: Int, generation: Int, expand: Boolean, modifier: Modifier) {
    var bitmap by remember(path, sample, generation) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(path, sample, generation) {
        bitmap = withContext(Dispatchers.IO) {
            if (!File(path).isFile) return@withContext null
            BitmapFactory.Options().run {
                inSampleSize = sample
                BitmapFactory.decodeFile(path, this)
            }
        }
    }
    val image = bitmap
    if (image == null) {
        Box(modifier.height(140.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant))
    } else {
        val frame = if (expand) {
            modifier.aspectRatio(image.width.toFloat() / image.height.toFloat())
        } else {
            modifier
        }
        Image(
            bitmap = image.asImageBitmap(),
            contentDescription = "Session preview",
            modifier = frame.clip(RoundedCornerShape(8.dp)),
            contentScale = ContentScale.Fit,
        )
    }
}
