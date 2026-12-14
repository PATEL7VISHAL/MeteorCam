package com.meteorcam.session.analysis

import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

fun formatShutter(ns: Long): String {
    if (ns <= 0L) return "—"
    val seconds = ns / 1_000_000_000.0
    return if (seconds >= 0.4) {
        if (seconds >= 10.0) "${seconds.roundToInt()} s" else String.format(Locale.US, "%.2f s", seconds)
    } else {
        val denominator = (1.0 / seconds).roundToInt().coerceAtLeast(1)
        "1/$denominator"
    }
}

fun formatFocus(diopters: Float): String {
    if (diopters < 0.05f) return "∞"
    val meters = 1.0 / diopters
    return if (meters >= 10.0) "${meters.roundToInt()} m" else String.format(Locale.US, "%.2f m", meters)
}

fun shutterUnit(ns: Long, minNs: Long, maxNs: Long): Float = logUnit(ns.toDouble(), minNs.toDouble(), maxNs.toDouble())

fun shutterNs(unit: Float, minNs: Long, maxNs: Long): Long {
    if (unit <= 0f) return minNs
    if (unit >= 1f) return maxNs
    return logValue(unit, minNs.toDouble(), maxNs.toDouble()).toLong().coerceIn(minNs, maxNs)
}

fun isoUnit(iso: Int, min: Int, max: Int): Float = logUnit(iso.toDouble(), min.toDouble(), max.toDouble())

fun isoFromUnit(unit: Float, min: Int, max: Int): Int {
    if (unit <= 0f) return min
    if (unit >= 1f) return max
    return logValue(unit, min.toDouble(), max.toDouble()).roundToInt().coerceIn(min, max)
}

fun focusUnit(diopters: Float, maxDiopters: Float): Float {
    if (maxDiopters <= 0f) return 0f
    return (diopters / maxDiopters).coerceIn(0f, 1f)
}

fun focusFromUnit(unit: Float, maxDiopters: Float): Float {
    if (maxDiopters <= 0f) return 0f
    return (unit.coerceIn(0f, 1f) * maxDiopters)
}

private fun logUnit(value: Double, min: Double, max: Double): Float {
    if (max <= min || min <= 0.0) return 0f
    val clamped = value.coerceIn(min, max)
    return ((ln(clamped) - ln(min)) / (ln(max) - ln(min))).toFloat()
}

private fun logValue(unit: Float, min: Double, max: Double): Double {
    if (max <= min || min <= 0.0) return min
    return exp(ln(min) + unit.coerceIn(0f, 1f) * (ln(max) - ln(min)))
}
