package com.meteorcam.session.capture

/**
 * Pairs sensor starts, RAW buffers, and capture results without waiting for
 * one frame before the next is allowed to start.
 *
 * A frame leaves in timestamp order. A missing buffer is dropped as soon as a
 * later buffer arrives, and a camera failure is dropped as soon as it is reported.
 * Frames that had only been requested when the run stops are discarded quietly.
 */
class RawArrivalBoard(
    private val maxOpen: Int = 12,
) {
    data class Event(
        val timestampNs: Long,
        val frameNumber: Long,
        val startedAtNs: Long,
        val imageAtNs: Long,
        val resultAtNs: Long,
        val startedWallMs: Long,
        val failure: String?,
        val report: Boolean,
    )

    data class ImagePlacement(
        val reject: Boolean,
        val timestampNs: Long,
        val events: List<Event>,
    )

    private class Slot(
        var timestampNs: Long,
        var frameNumber: Long,
        var startedAtNs: Long = 0,
        var imageAtNs: Long = 0,
        var resultAtNs: Long = 0,
        var startedWallMs: Long = 0,
        var hasImage: Boolean = false,
        var hasResult: Boolean = false,
        var failure: String? = null,
        var report: Boolean = true,
    )

    private val slots = ArrayList<Slot>()
    private val finished = ArrayDeque<Long>()
    private val finishedSet = HashSet<Long>()
    private var syntheticTimestamp = -1L

    fun onStarted(timestampNs: Long, frameNumber: Long, monoNs: Long, wallMs: Long): List<Event> {
        val existing = findTimestamp(timestampNs) ?: findFrame(frameNumber)
        if (existing == null) {
            slots += Slot(
                timestampNs = timestampNs,
                frameNumber = frameNumber,
                startedAtNs = monoNs,
                startedWallMs = wallMs,
            )
        } else {
            if (existing.timestampNs <= 0) existing.timestampNs = timestampNs
            if (frameNumber >= 0) existing.frameNumber = frameNumber
            if (existing.startedAtNs == 0L) existing.startedAtNs = monoNs
            if (existing.startedWallMs == 0L) existing.startedWallMs = wallMs
        }
        trim()
        return flush()
    }

    fun onImage(timestampNs: Long, monoNs: Long): ImagePlacement {
        if (timestampNs in finishedSet) return ImagePlacement(reject = true, timestampNs = timestampNs, events = emptyList())
        val exact = findTimestamp(timestampNs)
        val waiting = slots.filter { it.failure == null && !it.hasImage && it.frameNumber >= 0 && it.startedAtNs > 0 }
        val slot = exact ?: waiting.singleOrNull()
        if (slot == null) {
            slots += Slot(timestampNs = timestampNs, frameNumber = -1, imageAtNs = monoNs, hasImage = true)
            trim()
            return ImagePlacement(reject = false, timestampNs = timestampNs, events = flush())
        }
        if (slot.hasImage || slot.failure != null) {
            return ImagePlacement(reject = true, timestampNs = slot.timestampNs, events = flush())
        }
        slot.hasImage = true
        slot.imageAtNs = monoNs
        trim()
        return ImagePlacement(reject = false, timestampNs = slot.timestampNs, events = flush())
    }

    fun onResult(timestampNs: Long, frameNumber: Long, monoNs: Long): List<Event> {
        if (timestampNs in finishedSet && findFrame(frameNumber) == null) return emptyList()
        val slot = findFrame(frameNumber) ?: findTimestamp(timestampNs)
        if (slot == null) {
            slots += Slot(
                timestampNs = timestampNs,
                frameNumber = frameNumber,
                resultAtNs = monoNs,
                hasResult = true,
            )
        } else if (slot.failure == null) {
            if (slot.timestampNs <= 0) slot.timestampNs = timestampNs
            if (frameNumber >= 0) slot.frameNumber = frameNumber
            slot.hasResult = true
            slot.resultAtNs = monoNs
        }
        trim()
        return flush()
    }

    fun onFailed(frameNumber: Long, reason: String): List<Event> {
        val slot = findFrame(frameNumber)
        if (slot == null) {
            slots += Slot(
                timestampNs = syntheticTimestamp--,
                frameNumber = frameNumber,
                failure = reason,
                report = true,
            )
        } else if (slot.failure == null) {
            slot.failure = reason
            slot.report = true
        }
        return flush()
    }

    fun expire(monoNs: Long, maxHoldNs: Long): List<Event> {
        for (slot in slots) {
            if (slot.failure != null || (slot.hasImage && slot.hasResult)) continue
            val began = when {
                slot.startedAtNs > 0 -> slot.startedAtNs
                slot.imageAtNs > 0 -> slot.imageAtNs
                else -> slot.resultAtNs
            }
            if (began > 0 && monoNs - began >= maxHoldNs) {
                slot.failure = if (!slot.hasImage) {
                    "The RAW buffer did not arrive in time."
                } else {
                    "The capture result did not arrive in time."
                }
            }
        }
        return flush()
    }

    fun abandon(): List<Event> {
        for (slot in slots) {
            if (slot.hasImage && slot.hasResult) continue
            if (slot.failure != null) continue
            if (slot.hasImage || slot.hasResult) {
                slot.failure = "Capture stopped before this frame finished."
                slot.report = true
            } else {
                slot.failure = "Capture stopped before this frame was delivered."
                slot.report = false
            }
        }
        return flush()
    }

    fun holds(timestampNs: Long): Boolean = slots.any { it.timestampNs == timestampNs }

    fun timestampFor(frameNumber: Long): Long? = findFrame(frameNumber)?.timestampNs

    private fun flush(): List<Event> {
        val out = mutableListOf<Event>()
        while (slots.isNotEmpty()) {
            val ordered = slots.sortedBy { it.timestampNs }
            val slot = ordered.first()
            val laterImage = ordered.drop(1).any { it.hasImage }
            when {
                slot.failure != null -> out += emit(slot)
                slot.hasImage && slot.hasResult -> out += emit(slot)
                !slot.hasImage && laterImage -> {
                    slot.failure = "The RAW buffer did not arrive before the next frame."
                    out += emit(slot)
                }
                else -> break
            }
        }
        return out
    }

    private fun trim() {
        if (slots.size <= maxOpen) return
        val victim = slots
            .filter { it.failure == null && !(it.hasImage && it.hasResult) }
            .minByOrNull { it.timestampNs }
            ?: return
        victim.failure = "The capture pipeline dropped this frame to keep up."
        victim.report = true
    }

    private fun emit(slot: Slot): Event {
        slots.remove(slot)
        remember(slot.timestampNs)
        return Event(
            timestampNs = slot.timestampNs,
            frameNumber = slot.frameNumber,
            startedAtNs = slot.startedAtNs,
            imageAtNs = slot.imageAtNs,
            resultAtNs = slot.resultAtNs,
            startedWallMs = slot.startedWallMs,
            failure = slot.failure,
            report = slot.report,
        )
    }

    private fun remember(timestampNs: Long) {
        if (timestampNs <= 0 || timestampNs in finishedSet) return
        finishedSet += timestampNs
        finished.addLast(timestampNs)
        while (finished.size > 64) finishedSet.remove(finished.removeFirst())
    }

    private fun findTimestamp(timestampNs: Long): Slot? =
        if (timestampNs == 0L) null else slots.firstOrNull { it.timestampNs == timestampNs }

    private fun findFrame(frameNumber: Long): Slot? =
        if (frameNumber < 0) null else slots.firstOrNull { it.frameNumber == frameNumber }
}
