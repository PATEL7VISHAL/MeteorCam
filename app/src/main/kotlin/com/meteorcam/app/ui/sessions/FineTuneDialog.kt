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
import com.meteorcam.session.stack.FineTuneStrength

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
    val busy = loading || exporting

    LaunchedEffect(sessionId, source, strength) {
        loading = true
        status = null
        preview = coordinator.fineTunePreview(sessionId, source, strength)
        loading = false
        if (preview == null) status = "This preview could not be built."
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
                    if (image != null && !loading) {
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
                Text(
                    when (strength) {
                        FineTuneStrength.SOFT -> "Soft clears cloud-like sky noise and keeps compact stars sharp."
                        FineTuneStrength.BALANCED -> "Balanced lifts the sky a little, clears more grain, and can drop faint stars."
                        FineTuneStrength.STRONG -> "Strong makes the smoothest sky, drops small noise dots, and keeps the brighter stars."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (source == FineTuneSource.TIMELAPSE) {
                    Text(
                        "The preview is the first video frame. Export uses a lighter clean on every frame so a long clip finishes without cooking the phone.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                Button(
                    onClick = {
                        exporting = true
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
        val result = coordinator.exportFineTune(sessionId, source, strength) { note ->
            status = note
        }
        status = result.message
        exporting = false
    }
}
