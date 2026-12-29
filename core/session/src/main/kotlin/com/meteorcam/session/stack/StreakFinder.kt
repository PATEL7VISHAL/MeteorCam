package com.meteorcam.session.stack

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Looks for a long, thin brightening on a coarse grid of 8x8 cells, about 50 000 cells for a
 * 12 MP sensor. Averaging inside each cell lets a faint streak stand out even when no single
 * pixel clears the per-pixel guard. Work is capped, and a frame where much of the sky changed
 * (shake, cloud, headlights) is ignored.
 */
internal class StreakFinder(private val width: Int, private val height: Int) {
    private class Line(val x: Float, val y: Float, val ux: Float, val uy: Float, val half: Float)

    private val cell = StreakLoops.CELL
    private val cols = width / cell
    private val rows = height / cell
    private val cells = FloatArray(cols * rows)
    private val active = IntArray(max(32, cells.size / 40))
    private val mark = IntArray(cells.size)
    private val queue = IntArray(active.size)
    private val sample = FloatArray(minOf(1024, cells.size))
    private val held = IntArray(MAX_CELLS)
    private val heldLine = IntArray(MAX_CELLS)
    private val saved = FloatArray(MAX_CELLS * 6 * cell * cell)
    private val lines = ArrayList<Line>(MAX_LINES)
    private var heldCount = 0
    private var previous = HashSet<Int>()
    private var current = HashSet<Int>()
    private var minRise = 0f

    /** Finds streaks in this frame and saves their pixels before the blend. Returns how many were found. */
    fun find(planes: Array<FloatArray>, means: Array<FloatArray>, noise: Float): Int {
        lines.clear()
        heldCount = 0
        val swap = previous
        previous = current
        current = swap
        current.clear()
        val sigma = max(noise, 0.5f)
        val clip = 4f * sigma
        parallelRows(rows) { from, to ->
            StreakLoops.cellRise(planes[1], means[1], cells, width, cols, from, to, clip)
        }
        val step = max(1, cells.size / sample.size)
        for (i in sample.indices) sample[i] = cells[i * step]
        sample.sort()
        val centre = sample[sample.size / 2]
        for (i in sample.indices) sample[i] = abs(sample[i] - centre)
        sample.sort()
        val spread = max(1.4826f * sample[sample.size / 2], 0.15f * sigma)
        val count = StreakLoops.active(cells, centre + 4f * spread, active)
        if (count < MIN_CELLS) return 0
        for (i in 0 until count) mark[active[i]] = 1
        for (i in 0 until count) {
            if (lines.size == MAX_LINES) break
            if (mark[active[i]] != 1) continue
            val n = gather(active[i])
            if (n >= MIN_CELLS) consider(n)
        }
        for (i in 0 until count) mark[active[i]] = 0
        val area = cell * cell
        for (h in 0 until heldCount) {
            val at = (held[h] / cols) * cell * width + (held[h] % cols) * cell
            for (ch in 0 until 3) {
                StreakLoops.copyCell(planes[ch], at, width, saved, (h * 6 + ch) * area, cell)
                StreakLoops.copyCell(means[ch], at, width, saved, (h * 6 + ch + 3) * area, cell)
            }
        }
        minRise = max(centre, 0f) + 1.5f * sigma
        return lines.size
    }

    fun restore(planes: Array<FloatArray>, means: Array<FloatArray>, bits: LongArray) {
        for (h in 0 until heldCount) {
            val line = lines[heldLine[h]]
            StreakLoops.restore(
                planes, means, saved, h, bits, width, (held[h] % cols) * cell, (held[h] / cols) * cell,
                line.x, line.y, line.ux, line.uy, line.half, 4f, minRise,
            )
        }
    }

    /** Connected cells, bridging a one-cell gap. */
    private fun gather(start: Int): Int {
        var n = 0
        queue[n++] = start
        mark[start] = 2
        var head = 0
        while (head < n) {
            val c = queue[head++]
            val cx = c % cols
            val cy = c / cols
            for (y in max(0, cy - 2)..minOf(rows - 1, cy + 2)) {
                for (x in max(0, cx - 2)..minOf(cols - 1, cx + 2)) {
                    val o = y * cols + x
                    if (mark[o] == 1) {
                        mark[o] = 2
                        queue[n++] = o
                    }
                }
            }
        }
        return n
    }

    private fun consider(n: Int) {
        var mx = 0f
        var my = 0f
        for (i in 0 until n) {
            mx += queue[i] % cols
            my += queue[i] / cols
        }
        mx /= n
        my /= n
        var sxx = 0f
        var syy = 0f
        var sxy = 0f
        for (i in 0 until n) {
            val dx = queue[i] % cols - mx
            val dy = queue[i] / cols - my
            sxx += dx * dx
            syy += dy * dy
            sxy += dx * dy
        }
        sxx /= n
        syy /= n
        sxy /= n
        val mid = (sxx + syy) / 2f
        val diff = sqrt(max(0f, mid * mid - (sxx * syy - sxy * sxy)))
        // A uniform segment of length L has a spread of L / sqrt(12).
        val length = sqrt(12f * (mid + diff))
        val thickness = sqrt(12f * max(0f, mid - diff))
        if (length < MIN_LENGTH || thickness > 3f || length < 5f * max(thickness, 1f)) return
        if (n < 0.6f * length) return
        val angle = 0.5f * atan2(2f * sxy, sxx - syy)
        val ux = cos(angle)
        val uy = sin(angle)
        val line = Line((mx + 0.5f) * cell, (my + 0.5f) * cell, ux, uy, (length / 2f + 0.5f) * cell)
        val index = lines.size
        lines += line
        val steps = (length * 2f).toInt() + 2
        for (s in 0..steps) {
            val t = (s - steps / 2f) * 0.5f
            val gx = (mx + ux * t + 0.5f).toInt()
            val gy = (my + uy * t + 0.5f).toInt()
            for (y in gy - 1..gy + 1) for (x in gx - 1..gx + 1) {
                if (x !in 0 until cols || y !in 0 until rows) continue
                val c = y * cols + x
                if (!current.add(c)) continue
                // A streak that stays on the same spot is left to the rolling average.
                if (c in previous || heldCount == MAX_CELLS) continue
                held[heldCount] = c
                heldLine[heldCount++] = index
            }
        }
    }

    companion object {
        private const val MIN_CELLS = 6
        private const val MIN_LENGTH = 7f
        private const val MAX_LINES = 3
        private const val MAX_CELLS = 600
        fun fits(width: Int, height: Int) = width >= 128 && height >= 128
    }
}
