package com.meteorcam.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.meteorcam.app.ui.AdaptiveDensity
import com.meteorcam.app.ui.MeteorNav
import com.meteorcam.app.ui.theme.MeteorTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Night sessions run unattended, so the screen must not time out while the app is open.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color(0xFF07090D).toArgb()),
            navigationBarStyle = SystemBarStyle.dark(Color(0xFF07090D).toArgb()),
        )
        val coordinator = (application as MeteorCamApp).captureCoordinator
        setContent {
            AdaptiveDensity {
                MeteorTheme {
                    MeteorNav(coordinator)
                }
            }
        }
    }
}
