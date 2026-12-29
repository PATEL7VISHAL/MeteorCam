package com.meteorcam.session.analysis

import com.meteorcam.session.model.PhoneThroughput
import com.meteorcam.session.stack.nearestSkyTurn

/** Fallback when the phone has not been timed. A 1.5 s shutter is the comfortable full path. */
const val FALLBACK_FULL_SHUTTER_NS = 1_500_000_000L

/** Fallback light-path floor. Below this, sky-turn work is skipped as well. */
const val FALLBACK_SAFE_SHUTTER_NS = 700_000_000L

/**
 * Processing chosen once at capture start. Frames then follow this route without checking again.
 */
data class ProcessRoute(
    val light: Boolean,
    val applySkyTurn: Boolean,
    val refineStars: Boolean,
    val crispTimelapse: Boolean,
    val nearestTurn: Boolean,
    val note: String?,
)

fun minFullShutterNs(measured: PhoneThroughput?): Long {
    val measuredMin = measured?.minFullShutterNs?.takeIf { it > 0L }
    if (measuredMin != null) return measuredMin
    val full = measured?.fullFrameNs?.takeIf { it > 0L }
        ?: measured?.alignFrameNs?.takeIf { it > 0L }
        ?: measured?.stackFrameNs?.takeIf { it > 0L }
    return if (full != null) (full * 115L) / 100L else FALLBACK_FULL_SHUTTER_NS
}

fun minSafeShutterNs(measured: PhoneThroughput?): Long {
    val measuredMin = measured?.minSafeShutterNs?.takeIf { it > 0L }
    if (measuredMin != null) return measuredMin
    val safe = measured?.safeFrameNs?.takeIf { it > 0L }
    return if (safe != null) (safe * 115L) / 100L else FALLBACK_SAFE_SHUTTER_NS
}

/** The saved timing, or null when it was measured for another lens or RAW size. */
fun measuredFitsCapture(
    measured: PhoneThroughput?,
    cameraId: String?,
    rawWidth: Int,
    rawHeight: Int,
): PhoneThroughput? {
    val timed = measured ?: return null
    if (cameraId != null && timed.cameraId != cameraId) return null
    if (rawWidth > 0 && rawHeight > 0 && (timed.rawWidth != rawWidth || timed.rawHeight != rawHeight)) return null
    return timed
}

/**
 * Safe compute on, and a shutter shorter than the phone's full-path floor, selects the light
 * route. Safe compute off always keeps the full path.
 */
fun resolveProcessRoute(
    safeCompute: Boolean,
    exposureNs: Long?,
    measured: PhoneThroughput?,
    stacking: Boolean,
    timelapse: Boolean,
    cameraId: String? = null,
    rawWidth: Int = 0,
    rawHeight: Int = 0,
): ProcessRoute {
    val timed = measuredFitsCapture(measured, cameraId, rawWidth, rawHeight)
    val nearest = nearestSkyTurn(exposureNs)
    val full = ProcessRoute(
        light = false,
        applySkyTurn = stacking,
        refineStars = true,
        crispTimelapse = timelapse,
        nearestTurn = nearest,
        note = null,
    )
    if (!safeCompute || exposureNs == null || exposureNs <= 0L) return full
    val fullMin = minFullShutterNs(timed)
    if (exposureNs >= fullMin) return full
    val safeMin = minSafeShutterNs(timed)
    // A 0.5 s meteor shutter still needs the sky turn. Skip that turn only on a still shorter shutter.
    val keepTurn = exposureNs >= minOf(safeMin, 400_000_000L)
    val note = if (keepTurn) {
        "Safe compute is on. This shutter is shorter than the full processing time, so the light star lock was used."
    } else {
        "Safe compute is on. This shutter is shorter than the light processing time, so the light star lock was used and the sky turn was skipped."
    }
    return ProcessRoute(
        light = true,
        applySkyTurn = stacking && keepTurn,
        refineStars = false,
        crispTimelapse = timelapse,
        nearestTurn = nearest,
        note = note,
    )
}
