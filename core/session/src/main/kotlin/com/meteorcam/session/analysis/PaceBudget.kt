package com.meteorcam.session.analysis

import kotlin.math.max

/** Bumped whenever the benchmark measures differently. Older saved results are measured again. */
const val PHONE_THROUGHPUT_SCHEMA = 9

/** Headroom over the measured frame period for heat, the camera, and a busier sky. */
const val PACE_MARGIN = 1.15

/** Stage times of one path, measured while every stage ran at the same time. */
data class PathStages(
    val detectNs: Long,
    /** Match and accumulate on the stack thread, including the short-shutter sky turn. */
    val addNs: Long,
    val gradeNs: Long,
    val encodeNs: Long,
)

fun stackPeriodNs(stages: PathStages): Long = max(stages.detectNs, stages.addNs)

fun videoPeriodNs(stages: PathStages): Long = max(stages.gradeNs, stages.encodeNs)

/**
 * Time between frames the overlapping pipeline can hold. Star find, stack, grade, and encode
 * each have their own thread, so the slowest one sets the pace.
 */
fun framePeriodNs(stages: PathStages): Long = max(stackPeriodNs(stages), videoPeriodNs(stages))

/** Shortest shutter for a path. */
fun shutterFloorNs(stages: PathStages): Long = (framePeriodNs(stages) * PACE_MARGIN).toLong().coerceAtLeast(1L)

/** Period for shutters of 1 s and longer, where every frame is resampled into the first orientation. */
fun longShutterPeriodNs(stages: PathStages, resampleNs: Long): Long {
    if (resampleNs <= 0L) return 0L
    return framePeriodNs(stages.copy(addNs = max(stages.addNs, resampleNs)))
}
