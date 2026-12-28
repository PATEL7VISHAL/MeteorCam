package com.meteorcam.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Small info mark. The note stays hidden until the mark is pressed. */
@Composable
fun InfoHint(text: String, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = modifier
            .size(28.dp)
            .clip(CircleShape)
            .clickable { open = true }
            .semantics { contentDescription = "More information" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(18.dp)) {
            val s = size.minDimension
            drawCircle(color, radius = s * 0.46f, style = Stroke(width = s * 0.08f))
            drawCircle(color, radius = s * 0.06f, center = Offset(center.x, center.y - s * 0.18f))
            drawLine(
                color,
                Offset(center.x, center.y - s * 0.04f),
                Offset(center.x, center.y + s * 0.22f),
                strokeWidth = s * 0.1f,
                cap = StrokeCap.Round,
            )
        }
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            text = { Text(text, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = { open = false }) { Text("OK") } },
        )
    }
}

@Composable
fun TitleWithInfo(
    title: String,
    info: String,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleMedium,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(title, style = style, modifier = Modifier.weight(1f))
        InfoHint(info)
    }
}

@Composable
fun RowScope.LabelWithInfo(label: String, info: String) {
    Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    InfoHint(info)
}
