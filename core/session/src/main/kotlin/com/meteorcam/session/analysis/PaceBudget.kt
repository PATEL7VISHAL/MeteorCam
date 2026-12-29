package com.meteorcam.session.analysis

import kotlin.math.hypot
import kotlin.math.max

/** Bumped whenever the benchmark measures differently. Older saved results are measured again. */
const val PHONE_THROUGHPUT_SCHEMA = 8

/** Headroom over the measured frame period for heat, the camera, and a busier sky. */
const val PACE_MARGIN = 1.15

/**
 * Typical field rotation in radians per second. The sky turns at most 7.3e-5. Recorded runs
 * sat near 3e-5, so this leans toward the faster side.
 */
private const val FIELD_TURN_PER_SECOND = 5e-5

/** Stage times of one path, measured while every stage ran at the same time. */
data class PathStages(
    val detectNs: Long,
    /** Match and accumulate on the stack thread, without a mean rotate. */
    val addNs: Long,
    val gradeNs: Long,
    val encodeNs: Long,
)

/** Seconds between two mean rotates. The mean turns each time a corner has moved one pixel. */
fun meanRotateIntervalNs(width: Int, height: Int): Long {
    val radius = hypot(width / 2.0, height / 2.0).coerceAtLeast(1.0)
    return (1e9 / (radius * FIELD_TURN_PER_SECOND)).toLong().coerceAtLeast(1_000_000_000L)
}

/** Stack period with the occasional mean rotate spread over the frames between rotates. */
fun stackPeriodNs(stages: PathStages, rotateNs: Long, rotateEveryNs: Long): Long {
    val share = if (rotateNs > 0L && rotateEveryNs > 0L) (rotateNs.toDouble() / rotateEveryNs).coerceAtMost(0.8) else 0.0
    val add = (stages.addNs / (1.0 - share)).toLong()
    return max(stages.detectNs, add)
}

fun videoPeriodNs(stages: PathStages): Long = max(stages.gradeNs, stages.encodeNs)

/**
 * Time between frames the overlapping pipeline can hold. Star find, stack, grade, and encode
 * each have their own thread, so the slowest one sets the pace.
 */
fun framePeriodNs(stages: PathStages, rotateNs: Long = 0L, rotateEveryNs: Long = 0L): Long =
    max(stackPeriodNs(stages, rotateNs, rotateEveryNs), videoPeriodNs(stages))

/**
 * Shortest shutter for a path. Besides the steady pace, one mean rotate must fit in the stack
 * queue: frames that arrive during the rotate wait there, and capture waits a little longer.
 */
fun shutterFloorNs(
    stages: PathStages,
    rotateNs: Long,
    rotateEveryNs: Long,
    queueFrames: Int = 3,
): Long {
    val steady = (framePeriodNs(stages, rotateNs, rotateEveryNs) * PACE_MARGIN).toLong()
    val burst = if (rotateNs > 0L) {
        ((rotateNs + stages.addNs - 200_000_000L).coerceAtLeast(0L)) / queueFrames.coerceAtLeast(1)
    } else {
        0L
    }
    return max(steady, burst).coerceAtLeast(1L)
}

/** Period for shutters of 1 s and longer, where every frame is resampled into the first orientation. */
fun longShutterPeriodNs(stages: PathStages, resampleNs: Long): Long {
    if (resampleNs <= 0L) return 0L
    return framePeriodNs(stages.copy(addNs = max(stages.addNs, resampleNs)))
}
