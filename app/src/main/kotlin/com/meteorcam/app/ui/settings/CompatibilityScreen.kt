package com.meteorcam.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meteorcam.camera.capture.CaptureCoordinator
import com.meteorcam.session.analysis.FitLevel
import com.meteorcam.session.analysis.formatShutter
import com.meteorcam.session.analysis.LensFit

@Composable
fun CompatibilityScreen(coordinator: CaptureCoordinator, onBack: () -> Unit) {
    val fit by coordinator.fit.collectAsStateWithLifecycle()
    val report by coordinator.capability.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        if (report == null) coordinator.inspect() else coordinator.refreshFit()
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(onClick = onBack) { Text("Settings") }
        Text("Compatibility", style = MaterialTheme.typography.headlineSmall)
        val current = fit
        if (current == null) {
            Text("Checking this phone…")
            return
        }
        FitBanner(current.overall, current.summary, current.cause)
        current.items.forEach { item ->
            FitRow(item.level, item.title, item.detail)
        }
        Text("Lenses", style = MaterialTheme.typography.titleMedium)
        if (current.lenses.isEmpty()) {
            Text(
                "Lens details appear after camera access is granted.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        current.lenses.forEach { lens ->
            LensCard(lens)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Colour key",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            com.meteorcam.app.ui.InfoHint(
                "Green means ready. Yellow means it can run with a limit. Red means Astro stays off.",
            )
        }
    }
}

@Composable
fun CompatibilityTile(level: FitLevel?, summary: String, onOpen: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onOpen)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FitDot(level)
        Column(Modifier.weight(1f)) {
            Text("Compatibility", style = MaterialTheme.typography.titleMedium)
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onOpen) { Text("Open") }
    }
}

@Composable
private fun FitBanner(level: FitLevel, summary: String, cause: String?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FitDot(level)
        Column {
            Text(summary, style = MaterialTheme.typography.titleMedium)
            cause?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun FitRow(level: FitLevel, title: String, detail: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FitDot(level, Modifier.padding(top = 5.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun LensCard(lens: LensFit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FitDot(lens.level)
            Text(
                "${if (lens.facing == "FRONT") "Front" else "Rear"} ${lens.label}x",
                style = MaterialTheme.typography.titleSmall,
            )
        }
        Text(lens.detail, style = MaterialTheme.typography.bodySmall)
        Text(
            "ISO ${lens.isoMin ?: "—"} to ${lens.isoMax ?: "—"}",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "Shutter ${lens.shutterMinNs?.let(::formatShutter) ?: "—"} to ${lens.shutterMaxNs?.let(::formatShutter) ?: "—"}",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            if (lens.rawSupported) "RAW supported" else "RAW not supported",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
fun FitDot(level: FitLevel?, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(12.dp)
            .clip(CircleShape)
            .background(fitColor(level)),
    )
}

fun fitColor(level: FitLevel?): Color = when (level) {
    FitLevel.GOOD -> Color(0xFF43A047)
    FitLevel.LIMITED -> Color(0xFFFDD835)
    FitLevel.BLOCKED -> Color(0xFFE53935)
    null -> Color(0xFF8A8F98)
}
