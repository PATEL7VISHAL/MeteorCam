package com.meteorcam.app.ui.report

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meteorcam.camera.capture.CaptureCoordinator

@Composable
fun ReportScreen(coordinator: CaptureCoordinator) {
    val capability by coordinator.capabilityText.collectAsStateWithLifecycle()
    val benchmark by coordinator.benchmarkText.collectAsStateWithLifecycle()
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Reports", style = MaterialTheme.typography.headlineSmall)
        Button(onClick = { coordinator.inspect() }) { Text("Inspect this device again") }
        Text("Capability", style = MaterialTheme.typography.titleMedium)
        val capabilityText = capability ?: "No capability report yet. Grant camera permission and inspect this device."
        Text("Summary", style = MaterialTheme.typography.titleSmall)
        Text(com.meteorcam.app.ui.sessions.reportSummary(capabilityText), style = MaterialTheme.typography.bodyMedium)
        Text("Full report", style = MaterialTheme.typography.titleSmall)
        ReportBody(capabilityText)
        Button(onClick = {
            share(context, capability ?: return@Button)
        }) { Text("Share capability report") }
        Text("Latest capture", style = MaterialTheme.typography.titleMedium)
        val captureText = benchmark ?: "No capture report yet. A repeated capture writes this from measured frames. " +
            "Sustained 30- and 60-minute results stay unmeasured until a run of that length finishes."
        Text("Summary", style = MaterialTheme.typography.titleSmall)
        Text(com.meteorcam.app.ui.sessions.reportSummary(captureText), style = MaterialTheme.typography.bodyMedium)
        Text("Full report", style = MaterialTheme.typography.titleSmall)
        ReportBody(captureText)
    }
}

@Composable
private fun ReportBody(text: String) {
    SelectionContainer {
        Text(text, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    }
}

private fun share(context: android.content.Context, text: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, "Share report"))
}
