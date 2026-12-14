package com.meteorcam.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import kotlin.math.min
import kotlin.math.pow

/** Reference size in dp: the Pixel 6a, which the layout was designed on. */
private const val REFERENCE_WIDTH_DP = 411f
private const val REFERENCE_HEIGHT_DP = 914f

/**
 * Fraction of the reference layout that fits this screen. A phone with fewer dp than the reference
 * gets proportionally smaller controls so the preview keeps its room. Larger screens are not enlarged much.
 */
internal fun adaptiveUiScale(widthDp: Int, heightDp: Int): Float {
    if (widthDp <= 0 || heightDp <= 0) return 1f
    val short = min(widthDp, heightDp)
    val long = maxOf(widthDp, heightDp)
    val fit = min(short / REFERENCE_WIDTH_DP, long / REFERENCE_HEIGHT_DP)
    // The Pixel 6a (fit about 0.97 to 1.0) stays at exactly 1; smaller screens shrink smoothly from there.
    if (fit >= 0.97f) return min(fit, 1.1f).let { if (it < 1f) 1f else it }
    return (fit / 0.97f).pow(2f).coerceIn(0.78f, 1f)
}

/** Scales every dp and sp below by [adaptiveUiScale]. System font scale is kept. */
@Composable
internal fun AdaptiveDensity(content: @Composable () -> Unit) {
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val scale = adaptiveUiScale(configuration.screenWidthDp, configuration.screenHeightDp)
    CompositionLocalProvider(LocalDensity provides Density(density.density * scale, density.fontScale)) {
        content()
    }
}
