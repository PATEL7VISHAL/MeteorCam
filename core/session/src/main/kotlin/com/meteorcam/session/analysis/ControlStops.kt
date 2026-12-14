package com.meteorcam.session.analysis

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Fine shutter, ISO, and focus marks for the wide ruler.
 * Major marks are the round photographic values. The steps between them stay small
 * enough that plus and minus do not skip a supported setting.
 */
private const val SIXTH_STOP = 1.122462048309373 // 2^(1/6)

private val SHUTTER_MAJOR_NS = longArrayOf(
    1_000_000L,
    2_000_000L,
    4_000_000L,
    8_000_000L,
    10_000_000L,
    20_000_000L,
    40_000_000L,
    50_000_000L,
    100_000_000L,
    125_000_000L,
    200_000_000L,
    250_000_000L,
    500_000_000L,
    1_000_000_000L,
    2_000_000_000L,
    4_000_000_000L,
    5_000_000_000L,
    8_000_000_000L,
    10_000_000_000L,
)

private val ISO_MAJOR = intArrayOf(100, 200, 400, 800, 1_600, 3_200, 6_400)

private val ISO_NAMED = intArrayOf(
    50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800,
    1_000, 1_250, 1_600, 2_000, 2_500, 3_200, 4_000, 5_000, 6_400, 8_000,
)

private val FOCUS_MAJOR = floatArrayOf(0f, 0.1f, 0.2f, 0.5f, 1f, 2f, 5f, 10f)

class ShutterScale(
    val nanos: LongArray,
    val major: BooleanArray,
    val labels: Array<String>,
)

class IsoScale(
    val values: IntArray,
    val major: BooleanArray,
    val labels: Array<String>,
)

class FocusScale(
    val diopters: FloatArray,
    val major: BooleanArray,
    val labels: Array<String>,
)

fun shutterScale(minNs: Long, maxNs: Long): ShutterScale {
    if (maxNs <= minNs) return singleShutter(minNs.coerceAtLeast(0L))
    val found = sortedSetOf<Long>()
    found += minNs
    var cursor = minNs.toDouble()
    var guard = 0
    while (cursor < maxNs && guard < 400) {
        cursor *= SIXTH_STOP
        val raw = cursor.toLong().coerceAtMost(maxNs)
        val snapped = snapShutter(raw, minNs, maxNs)
        found += snapped
        guard += 1
        if (raw >= maxNs) break
    }
    found += maxNs
    for (anchor in SHUTTER_MAJOR_NS) {
        if (anchor in minNs..maxNs) found += anchor
    }
    val nanos = found.toLongArray()
    val major = BooleanArray(nanos.size) { majorShutter(nanos[it]) }
    val labels = Array(nanos.size) { if (major[it]) formatShutter(nanos[it]) else "" }
    return ShutterScale(nanos, major, labels)
}

fun isoScale(min: Int, max: Int): IsoScale {
    if (max <= min) return singleIso(min.coerceAtLeast(0))
    val found = sortedSetOf<Int>()
    found += min
    var cursor = min.toDouble()
    var guard = 0
    while (cursor < max && guard < 240) {
        cursor *= SIXTH_STOP
        val raw = cursor.roundToInt().coerceAtMost(max)
        found += snapIso(raw, min, max)
        guard += 1
        if (raw >= max) break
    }
    found += max
    for (named in ISO_NAMED) {
        if (named in min..max) found += named
    }
    val values = found.toIntArray()
    val major = BooleanArray(values.size) { values[it] in ISO_MAJOR_SET }
    val labels = Array(values.size) { if (major[it]) values[it].toString() else "" }
    return IsoScale(values, major, labels)
}

fun focusScale(maxDiopters: Float): FocusScale {
    if (maxDiopters <= 0.05f) {
        return FocusScale(floatArrayOf(0f), booleanArrayOf(true), arrayOf("∞"))
    }
    val step = 0.05f
    val values = ArrayList<Float>(48)
    var cursor = 0f
    while (cursor < maxDiopters - 0.024f) {
        values += cursor
        cursor += step
    }
    values += maxDiopters
    val diopters = values.toFloatArray()
    val major = BooleanArray(diopters.size) { majorFocus(diopters[it], maxDiopters) }
    val labels = Array(diopters.size) { if (major[it]) formatFocus(diopters[it]) else "" }
    return FocusScale(diopters, major, labels)
}

fun nearestStopIndex(stops: LongArray, value: Long): Int = nearestIndex(stops.size) { abs(stops[it] - value).toDouble() }

fun nearestStopIndex(stops: IntArray, value: Int): Int = nearestIndex(stops.size) { abs(stops[it] - value).toDouble() }

fun nearestStopIndex(stops: FloatArray, value: Float): Int = nearestIndex(stops.size) { abs(stops[it] - value).toDouble() }

/**
 * Fraction of a multi-frame astro run that is finished.
 * A single JPEG and an open-ended run have no remaining amount to draw.
 */
fun captureProgress(
    astro: Boolean,
    frameCount: Int?,
    durationMs: Long?,
    captured: Int,
    elapsedMs: Long,
): Float? {
    if (!astro) return null
    if (frameCount != null && frameCount > 1) {
        return (captured.toFloat() / frameCount.toFloat()).coerceIn(0f, 1f)
    }
    if (durationMs != null && durationMs > 0L) {
        return (elapsedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    }
    return null
}

private val ISO_MAJOR_SET = ISO_MAJOR.toSet()

private fun singleShutter(ns: Long): ShutterScale {
    val major = majorShutter(ns)
    return ShutterScale(longArrayOf(ns), booleanArrayOf(major), arrayOf(if (major) formatShutter(ns) else ""))
}

private fun singleIso(iso: Int): IsoScale {
    val major = iso in ISO_MAJOR_SET
    return IsoScale(intArrayOf(iso), booleanArrayOf(major), arrayOf(if (major) iso.toString() else ""))
}

private fun snapShutter(ns: Long, lo: Long, hi: Long): Long {
    var best = ns
    var bestDistance = Long.MAX_VALUE
    for (anchor in SHUTTER_MAJOR_NS) {
        if (anchor < lo || anchor > hi) continue
        val distance = abs(anchor - ns)
        val tolerance = max(anchor / 30L, 2_000L)
        if (distance <= tolerance && distance < bestDistance) {
            best = anchor
            bestDistance = distance
        }
    }
    return best.coerceIn(lo, hi)
}

private fun snapIso(value: Int, min: Int, max: Int): Int {
    var best = value
    var bestDistance = Int.MAX_VALUE
    for (named in ISO_NAMED) {
        if (named < min || named > max) continue
        val distance = abs(named - value)
        if (distance <= max(named / 30, 1) && distance < bestDistance) {
            best = named
            bestDistance = distance
        }
    }
    return best.coerceIn(min, max)
}

private fun majorShutter(ns: Long): Boolean = SHUTTER_MAJOR_NS.any { abs(it - ns) <= 1_000L }

private fun majorFocus(value: Float, maxDiopters: Float): Boolean {
    return FOCUS_MAJOR.any { target -> target <= maxDiopters + 0.001f && abs(value - target) < 0.026f }
}

private inline fun nearestIndex(size: Int, distance: (Int) -> Double): Int {
    if (size <= 1) return 0
    var best = 0
    var bestDistance = distance(0)
    for (index in 1 until size) {
        val gap = distance(index)
        if (gap < bestDistance) {
            best = index
            bestDistance = gap
        }
    }
    return best
}
