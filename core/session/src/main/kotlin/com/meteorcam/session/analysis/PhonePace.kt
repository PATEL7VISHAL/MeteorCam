package com.meteorcam.session.analysis

import com.meteorcam.session.model.PhoneThroughput
import java.util.Locale
import kotlin.math.max

data class PaceAdvice(
    /** True when the current shutter, ISO, or pace is outside a comfortable range. Capture is still allowed. */
    val caution: Boolean,
    /** One or two sentences for the shutter row. Null when nothing needs to be said there. */
    val headline: String?,
    /** Longer lines for the options panel, including the measured rates. */
    val detail: List<String>,
)

/**
 * Compares the current shutter with a phone benchmark and with the sensor's advertised limits.
 * A missing benchmark does not block capture.
 */
fun paceAdvice(
    measured: PhoneThroughput?,
    exposureNs: Long?,
    shutterAuto: Boolean,
    iso: Int?,
    isoAuto: Boolean,
    analogIsoMax: Int?,
    stacking: Boolean,
    timelapse: Boolean,
    intervalSeconds: Int,
    bufferFrames: Int,
    sensorMinFrameNs: Long?,
    safeCompute: Boolean = true,
    cameraId: String? = null,
    rawWidth: Int = 0,
    rawHeight: Int = 0,
): PaceAdvice {
    val cautions = mutableListOf<String>()
    val detail = mutableListOf<String>()
    val timed = measuredFitsCapture(measured, cameraId, rawWidth, rawHeight)
    if (timed == null) {
        detail += if (measured != null) {
            "The saved phone timing is for another lens or RAW size. Capture does not wait for a new test."
        } else {
            "This phone has not been timed. Capture does not wait for that test."
        }
    } else {
        detail += rateLine(timed)
        timed.notes.forEach { detail += it }
        val last = timed.lastCaptureIntervalNs
        if (last != null && last > 0L) {
            detail += "The last capture spaced frames about every ${formatPace(last)}."
        }
    }
    val minFrame = sensorMinFrameNs?.takeIf { it > 0L }
    if (!shutterAuto && exposureNs != null && minFrame != null && exposureNs < minFrame) {
        cautions += "This shutter is shorter than the sensor's minimum frame time of ${formatShutter(minFrame)}, so frames cannot repeat that quickly. Note only: capture still runs."
    }
    if (iso != null && analogIsoMax != null && iso > analogIsoMax) {
        val where = if (isoAuto) "The meter is at ISO $iso" else "ISO $iso is"
        cautions += "$where above this sensor's analog limit of $analogIsoMax. Note only: capture still runs, and the extra gain is digital and a little noisier."
    }
    val processNs = processNanos(timed, stacking, timelapse, exposureNs)
    if (processNs != null && processNs > 0L && (stacking || timelapse)) {
        val intervalNs = if (timelapse) intervalSeconds.coerceAtLeast(0) * 1_000_000_000L else 0L
        val gapNs = when {
            exposureNs != null -> max(exposureNs, minFrame ?: exposureNs) + intervalNs
            minFrame != null -> minFrame + intervalNs
            else -> null
        }
        if (gapNs != null && processNs > gapNs) {
            val needed = (processNs - intervalNs).coerceAtLeast(minFrame ?: 1L)
            val what = when {
                stacking && timelapse -> "Stacking and the timelapse together take"
                timelapse -> "The timelapse takes"
                else -> "Stacking takes"
            }
            val pace = if (shutterAuto && exposureNs == null) {
                "the fastest shutter this sensor allows repeats about every ${formatPace(gapNs)}"
            } else if (shutterAuto) {
                "the meter is repeating about every ${formatPace(gapNs)}"
            } else {
                "this shutter repeats about every ${formatPace(gapNs)}"
            }
            val route = resolveProcessRoute(
                safeCompute,
                exposureNs,
                timed,
                stacking,
                timelapse,
                cameraId,
                rawWidth,
                rawHeight,
            )
            if (safeCompute && route.light) {
                cautions += "$what about ${formatPace(processNs)} per frame, and $pace. " +
                    "Safe compute will use the lighter path for this shutter. " +
                    "Turn Safe compute off to keep the full path."
            } else {
                cautions += "$what about ${formatPace(processNs)} per frame, and $pace. " +
                    "The buffer holds $bufferFrames frames, then later frames are left out. " +
                    "A shutter of at least ${formatShutter(needed)} gives processing time to keep up."
            }
        }
    }
    if (cautions.isEmpty() && timed != null) {
        detail += "These rates are a guide for the shutter. They do not start or stop a capture."
    }
    return PaceAdvice(
        caution = cautions.isNotEmpty(),
        headline = cautions.firstOrNull(),
        detail = cautions + detail,
    )
}

private fun processNanos(measured: PhoneThroughput?, stacking: Boolean, timelapse: Boolean, exposureNs: Long?): Long? {
    if (measured == null) return null
    if (stacking && timelapse && measured.longFrameNs > 0L && exposureNs != null &&
        !com.meteorcam.session.stack.nearestSkyTurn(exposureNs)
    ) {
        return max(measured.fullFrameNs, measured.longFrameNs)
    }
    if (stacking && timelapse && measured.fullFrameNs > 0L) return measured.fullFrameNs
    if (stacking && !timelapse && measured.alignFrameNs > 0L) return measured.alignFrameNs
    val stack = if (!stacking) {
        0L
    } else if (measured.alignFrameNs > 0L) {
        measured.alignFrameNs
    } else {
        measured.stackFrameNs
    }
    val video = if (timelapse) measured.timelapseFrameNs else 0L
    // Schemas 2 to 6 added the stack and the grade. The live stages overlap.
    val total = if (measured.schemaVersion in 2 until PHONE_THROUGHPUT_SCHEMA && stacking && timelapse) stack + video else maxOf(stack, video)
    return total.takeIf { it > 0L }
}

private fun rateLine(measured: PhoneThroughput): String {
    val stack = when {
        measured.fullFrameNs > 0L -> measured.fullFrameNs
        measured.alignFrameNs > 0L -> measured.alignFrameNs
        else -> measured.stackFrameNs
    }
    val parts = mutableListOf<String>()
    if (measured.fullFrameNs > 0L) parts += "Full frame ${perSecond(measured.fullFrameNs)}"
    else if (stack > 0L) parts += "Stack ${perSecond(stack)}"
    if (measured.minFullShutterNs > 0L) parts += "Full path from ${formatShutter(measured.minFullShutterNs)}"
    if (measured.minSafeShutterNs > 0L) parts += "Light path from ${formatShutter(measured.minSafeShutterNs)}"
    if (measured.timelapseFrameNs > 0L) {
        val encoded = if (measured.encodeIncluded) "with encode" else "grade only"
        parts += "Timelapse ${perSecond(measured.timelapseFrameNs)} ($encoded)"
    }
    if (measured.minFrameDurationNs > 0L) {
        parts += "Sensor repeats every ${formatPace(measured.minFrameDurationNs)}"
    }
    return parts.joinToString(" · ").ifEmpty { "The benchmark did not produce a rate." }
}

private fun perSecond(nanos: Long): String {
    val rate = 1_000_000_000.0 / nanos
    return if (rate >= 10.0) {
        String.format(Locale.US, "%.0f frames/s", rate)
    } else {
        String.format(Locale.US, "%.1f frames/s", rate)
    }
}

private fun formatPace(nanos: Long): String {
    if (nanos < 1_000_000_000L) {
        val ms = nanos / 1_000_000.0
        return if (ms >= 10.0) "${ms.toInt()} ms" else String.format(Locale.US, "%.1f ms", ms)
    }
    return formatShutter(nanos)
}
