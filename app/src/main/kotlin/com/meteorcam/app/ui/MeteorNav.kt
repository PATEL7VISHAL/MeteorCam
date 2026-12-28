package com.meteorcam.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.meteorcam.app.ui.camera.CameraScreen
import com.meteorcam.app.ui.dark.DarkLibraryScreen
import com.meteorcam.app.ui.phase.LaterPhaseScreen
import com.meteorcam.app.ui.report.ReportScreen
import com.meteorcam.app.ui.sessions.SessionDetailScreen
import com.meteorcam.app.ui.sessions.SessionsScreen
import com.meteorcam.app.ui.settings.SettingsScreen
import com.meteorcam.camera.capture.CaptureCoordinator
import com.meteorcam.camera.capture.EnginePhase

private data class Tab(val route: String, val label: String)

private val tabs = listOf(
    Tab("camera", "Camera"),
    Tab("sessions", "Photos"),
    Tab("dark", "Dark"),
    Tab("settings", "Settings"),
)

@Composable
fun MeteorNav(coordinator: CaptureCoordinator) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val showBar = tabs.any { it.route == route }
    val capturing by remember(coordinator) {
        coordinator.capture.map { it.phase == EnginePhase.CAPTURING }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(coordinator.capture.value.phase == EnginePhase.CAPTURING)
    val view = LocalView.current
    val keepScreenOn = route == "camera" || capturing
    DisposableEffect(keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    Scaffold(
        bottomBar = {
            if (showBar) {
                NavigationBar {
                    tabs.forEach { tab ->
                        NavigationBarItem(
                            selected = route == tab.route,
                            onClick = {
                                nav.navigate(tab.route) {
                                    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            label = { Text(tab.label) },
                            icon = { TabGlyph(tab.route, route == tab.route) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = nav,
            startDestination = "camera",
            modifier = Modifier.padding(padding),
        ) {
            composable("camera") {
                CameraScreen(coordinator, onOpenReport = { nav.navigate("report") })
            }
            composable("report") { ReportScreen(coordinator) }
            composable("sessions") {
                SessionsScreen(coordinator) { id -> nav.navigate("session/$id") }
            }
            composable("session/{id}") { entry ->
                SessionDetailScreen(
                    coordinator,
                    entry.arguments?.getString("id").orEmpty(),
                    onBack = { nav.popBackStack() },
                    onDeleted = { nav.popBackStack() },
                )
            }
            composable("dark") { DarkLibraryScreen(coordinator) }
            composable("processing") {
                LaterPhaseScreen(
                    title = "Processing",
                    body = "Light frames are calibrated and added to a running mean while capture runs. " +
                        "The stack runs on the CPU. The timelapse crisp grade runs on the GPU when the phone can open it. After the session, Photos shows how many times the star lock broke.",
                )
            }
            composable("settings") {
                SettingsScreen(
                    coordinator,
                    onOpenProcessing = { nav.navigate("processing") },
                    onOpenCompatibility = { nav.navigate("compatibility") },
                )
            }
            composable("compatibility") {
                com.meteorcam.app.ui.settings.CompatibilityScreen(coordinator, onBack = { nav.popBackStack() })
            }
        }
    }
}

@Composable
private fun TabGlyph(route: String, selected: Boolean) {
    val color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(22.dp)) {
        val s = size.minDimension
        val stroke = Stroke(width = s * 0.08f, cap = StrokeCap.Round)
        when (route) {
            "camera" -> {
                drawCircle(color, radius = s * 0.22f)
                drawCircle(color, radius = s * 0.42f, style = stroke)
            }
            "sessions" -> {
                drawRoundRect(
                    color = color,
                    cornerRadius = CornerRadius(s * 0.12f, s * 0.12f),
                    style = stroke,
                )
            }
            "dark" -> {
                drawCircle(color, radius = s * 0.38f)
                drawCircle(
                    color = Color(0xFF10151C),
                    radius = s * 0.30f,
                    center = Offset(center.x + s * 0.16f, center.y - s * 0.1f),
                )
            }
            else -> {
                val left = s * 0.12f
                val right = s * 0.88f
                listOf(0.28f, 0.5f, 0.72f).forEachIndexed { index, y ->
                    val cy = s * y
                    drawLine(color, Offset(left, cy), Offset(right, cy), strokeWidth = s * 0.08f, cap = StrokeCap.Round)
                    val knob = left + (right - left) * (0.3f + index * 0.2f)
                    drawCircle(color, radius = s * 0.07f, center = Offset(knob, cy))
                }
            }
        }
    }
}
