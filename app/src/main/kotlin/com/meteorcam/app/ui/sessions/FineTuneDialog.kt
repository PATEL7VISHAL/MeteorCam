package com.meteorcam.app.ui.sessions

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.meteorcam.app.ui.camera.RunPill
import com.meteorcam.camera.capture.CaptureCoordinator
import com.meteorcam.camera.finetune.FineTuneSource
import com.meteorcam.camera.finetune.SessionMedia
import com.meteorcam.camera.finetune.TimelapseTuneHint
import com.meteorcam.session.stack.FineTuneStrength
import kotlinx.coroutines.delay

@Composable
fun FineTuneDialog(
    coordinator: CaptureCoordinator,
    sessionId: String,
    media: SessionMedia,
    onDismiss: () -> Unit,
) {
    var source by remember(sessionId, media) {
        mutableStateOf(media.defaultSource() ?: FineTuneSource.PHOTO)
    }
    var strength by remember { mutableStateOf(FineTuneStrength.SOFT) }
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var loading by remember { mutableStateOf(true) }
    var exporting by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var hint by remember { mutableStateOf<TimelapseTuneHint?>(null) }
    var frame by remember { mutableStateOf(0) }
    var total by remember { mutableStateOf(0) }
    var startedAt by remember { mutableLongStateOf(0L) }
    var shownElapsed by remember { mutableLongStateOf(0L) }
    var shownLeft by remember { mutableStateOf<Long?>(null) }
    val busy = loading || exporting

    LaunchedEffect(sessionId, source, strength) {
        loading = true
        status = null
        val next = coordinator.fineTunePreview(sessionId, source, strength)
        if (next != null) preview = next
        loading = false
        if (next == null) status = "This preview could not be built."
    }

    LaunchedEffect(sessionId, source, media.timelapse) {
        hint = if (source == FineTuneSource.TIMELAPSE && media.timelapse) {
            coordinator.fineTuneTimelapseHint(sessionId)
        } else {
            null
        }
    }

    LaunchedEffect(exporting) {
        if (!exporting) return@LaunchedEffect
        startedAt = System.currentTimeMillis()
        shownElapsed = 0L
        shownLeft = hint?.estimateMs
        while (exporting) {
            delay(1000)
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            shownElapsed = elapsed
            shownLeft = remainingMs(elapsed, frame, total, hint?.estimateMs)
        }
    }

    Dialog(
        onDismissRequest = { if (!exporting) onDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = !exporting,
            dismissOnClickOutside = !exporting,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Fine-tune", style = MaterialTheme.typography.titleLarge)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    val image = preview
                    if (image != null) {
                        Image(
                            bitmap = image.asImageBitmap(),
                            contentDescription = "Fine-tune preview",
                            modifier = Modifier.fillMaxWidth().height(280.dp),
                            contentScale = ContentScale.Fit,
                        )
                    }
                    if (loading || exporting) {
                        CircularProgressIndicator(modifier = Modifier.size(36.dp))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RunPill("Photo", source == FineTuneSource.PHOTO, media.photo && !busy) {
                        source = FineTuneSource.PHOTO
                    }
                    RunPill("RAW", source == FineTuneSource.RAW, media.raw && !busy) {
                        source = FineTuneSource.RAW
                    }
                    RunPill("Timelapse", source == FineTuneSource.TIMELAPSE, media.timelapse && !busy) {
                        source = FineTuneSource.TIMELAPSE
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RunPill("Soft", strength == FineTuneStrength.SOFT, !busy) {
                        strength = FineTuneStrength.SOFT
                    }
                    RunPill("Balanced", strength == FineTuneStrength.BALANCED, !busy) {
                        strength = FineTuneStrength.BALANCED
                    }
                    RunPill("Strong", strength == FineTuneStrength.STRONG, !busy) {
                        strength = FineTuneStrength.STRONG
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when (strength) {
                            FineTuneStrength.SOFT -> "Soft"
                            FineTuneStrength.BALANCED -> "Balanced"
                            FineTuneStrength.STRONG -> "Strong"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    com.meteorcam.app.ui.InfoHint(
                        when (strength) {
                            FineTuneStrength.SOFT -> "Soft clears cloud-like sky noise and keeps compact stars sharp."
                            FineTuneStrength.BALANCED -> "Balanced lifts the sky a little, clears more grain, and can drop faint stars."
                            FineTuneStrength.STRONG -> "Strong makes the smoothest sky, drops small noise dots, and keeps the brighter stars."
                        },
                    )
                }
                if (source == FineTuneSource.TIMELAPSE) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Timelapse preview", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        com.meteorcam.app.ui.InfoHint(
                            "The preview is the first video frame. Export uses a lighter clean on every frame so a long clip finishes without cooking the phone.",
                        )
                    }
                    val readyHint = hint
                    if (!exporting && readyHint != null) {
                        Text(
                            "${readyHint.frames} frames · about ${formatTuneTime(readyHint.estimateMs)}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (exporting && source == FineTuneSource.TIMELAPSE && startedAt > 0L) {
                    Text(
                        "Elapsed ${formatTuneTime(shownElapsed)}" +
                            (shownLeft?.let { " · about ${formatTuneTime(it)} left" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                Button(
                    onClick = {
                        exporting = true
                        frame = 0
                        total = hint?.frames ?: 0
                        shownElapsed = 0L
                        shownLeft = hint?.estimateMs
                        status = "Exporting"
                    },
                    enabled = !busy && preview != null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (exporting) "Exporting" else "Export") }
            }
        }
    }

    LaunchedEffect(exporting) {
        if (!exporting) return@LaunchedEffect
        val result = coordinator.exportFineTune(sessionId, source, strength) { progress ->
            status = progress.note
            if (progress.total > 0) {
                frame = progress.frame
                total = progress.total
            }
        }
        status = result.message
        exporting = false
        if (source == FineTuneSource.TIMELAPSE) {
            hint = coordinator.fineTuneTimelapseHint(sessionId)
        }
    }
}

private fun remainingMs(elapsed: Long, frame: Int, total: Int, estimateMs: Long?): Long? {
    val fromHint = estimateMs?.let { (it - elapsed).coerceAtLeast(0L) }
    // The first seconds include decoder and encoder startup, so keep the opening estimate steady.
    if (elapsed < 3000L || frame < 4 || total <= 0) return fromHint
    val done = frame.coerceAtMost(total)
    val measured = ((total - done) * elapsed.toDouble() / done).toLong().coerceAtLeast(0L)
    return if (fromHint == null) measured else ((measured * 2L) + fromHint) / 3L
}

private fun formatTuneTime(ms: Long): String {
    val totalSec = ((ms + 500L) / 1000L).coerceAtLeast(0L)
    val minutes = totalSec / 60L
    val seconds = totalSec % 60L
    return when {
        minutes <= 0L -> "$seconds s"
        seconds == 0L -> "$minutes min"
        else -> "$minutes min $seconds s"
    }
}
