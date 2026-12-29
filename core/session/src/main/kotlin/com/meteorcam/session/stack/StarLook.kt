package com.meteorcam.session.stack

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Below this many sigma the still keeps the plain curve, so the sky level does not move. */
private const val STILL_KNEE = 5f
private const val STILL_BEND = 6f
/** Brightness given to a middle-ranked star, and how far above that star white is reached. */
private const val STILL_MID_TONE = 0.81f
private const val STILL_MID_MIN = 20f
private const val STILL_MID_MAX = 100f
private const val STILL_HEADROOM = 4f

private const val GLOW_FLOOR = 15f
private const val GLOW_PIXELS_PER_STAR = 60_000
private const val GLOW_STRENGTH = 0.27f
private const val GLOW_CORE = 2.2f
private const val GLOW_REACH_PX = 11f

private const val VIDEO_PEDESTAL = 0.085f
private const val VIDEO_TOE = 0.55f

internal fun ease(t: Float): Float {
    val c = t.coerceIn(0f, 1f)
    return c * c * (3f - 2f * c)
}

/**
 * Timelapse curve. The sky sits darker and its grain is flatter, including the upper tail of
 * the noise. Contrast comes back gradually, so clear stars and meteors stand out at least as
 * well as on the plain curve.
 */
internal fun videoTone(plain: FloatArray, steps: Float, pedestal: Float): FloatArray = FloatArray(plain.size) { index ->
    val x = index / steps
    val back = ease((x - 2f) / 9f)
    VIDEO_PEDESTAL + (pedestal - VIDEO_PEDESTAL) * back + (plain[index] - pedestal) * (VIDEO_TOE + (1f - VIDEO_TOE) * back)
}

internal fun videoToneBelow(size: Int, steps: Float): FloatArray =
    FloatArray(size) { index -> VIDEO_PEDESTAL * exp(-index / steps * 0.25f * VIDEO_TOE) }

/** Compact stars of one still, brightest first. Levels are in sigma above the sky. */
internal class StillStars(
    val at: IntArray,
    /** 3x3 mean, which ranks stars more steadily than one pixel. */
    val level: FloatArray,
    val peak: FloatArray,
    val sky: Float,
    val inverseSigma: Float,
) {
    val count get() = at.size
}

/** Finds the clear stars of a still in one scan. Returns none when the frame is mostly bright. */
internal fun findStillStars(raw: FloatArray, soft: FloatArray, width: Int, height: Int, sky: Float, sigma: Float): StillStars {
    val inverse = 1f / sigma
    val none = StillStars(IntArray(0), FloatArray(0), FloatArray(0), sky, inverse)
    if (width < 16 || height < 16) return none
    val size = width * height
    var floor = sky + 6f * sigma
    val limit = max(256, size / 400)
    var found = LongArray(min(512, limit))
    var n = 0
    for (y in 2 until height - 2) {
        val row = y * width
        for (x in 2 until width - 2) {
            val i = row + x
            val v = soft[i]
            if (v < floor) continue
            if (v <= soft[i - 1] || v <= soft[i - width] || v <= soft[i - width - 1] || v <= soft[i - width + 1]) continue
            if (v < soft[i + 1] || v < soft[i + width] || v < soft[i + width - 1] || v < soft[i + width + 1]) continue
            if (n == limit) {
                // A crowded field keeps its brighter half.
                java.util.Arrays.sort(found, 0, n)
                val drop = n / 2
                System.arraycopy(found, drop, found, 0, n - drop)
                n -= drop
                floor = sky + Float.fromBits((found[0] shr 32).toInt())
                if (floor > sky + 400f * sigma) return none
            }
            if (n == found.size) found = found.copyOf(min(limit, n * 2))
            // Positive float bits sort like the floats, so one sort ranks every star.
            found[n++] = ((v - sky).toRawBits().toLong() shl 32) or i.toLong()
        }
    }
    java.util.Arrays.sort(found, 0, n)
    val at = IntArray(n)
    val level = FloatArray(n)
    val peak = FloatArray(n)
    for (k in 0 until n) {
        var i = (found[n - 1 - k] and 0xFFFFFFFFL).toInt()
        level[k] = (soft[i] - sky) * inverse
        val centre = i
        for (dy in -1..1) for (dx in -1..1) {
            val j = centre + dy * width + dx
            if (raw[j] > raw[i]) i = j
        }
        at[k] = i
        peak[k] = (raw[i] - sky) * inverse
    }
    return StillStars(at, level, peak, sky, inverse)
}

/**
 * Still curve. Up to the knee it matches [plain]. Above it the rise follows this frame's stars:
 * a middle-ranked star lands below white and only the brightest few reach it. The curve never
 * rises above [plain].
 */
internal fun stillTone(plain: FloatArray, steps: Float, stars: StillStars, size: Int): FloatArray {
    val rank = (size / 30_000).coerceIn(8, 400)
    val mid = if (stars.count < 8) {
        STILL_MID_MIN
    } else {
        val peaks = stars.peak.copyOf()
        java.util.Arrays.sort(peaks)
        val at = (peaks.size - 1 - min(rank, peaks.size - 1)).coerceAtLeast(0)
        val near = FloatArray(9) { peaks[(at - 4 + it).coerceIn(0, peaks.size - 1)] }
        near.sort()
        near[4].coerceIn(STILL_MID_MIN, STILL_MID_MAX)
    }
    val white = mid * STILL_HEADROOM
    val knee = plain[(STILL_KNEE * steps).toInt()]
    val span = ln1p((white - STILL_KNEE) / STILL_BEND)
    val bend = (ln((STILL_MID_TONE - knee) / (1f - knee)) / ln(ln1p((mid - STILL_KNEE) / STILL_BEND) / span)).coerceIn(0.8f, 1.6f)
    return FloatArray((white * steps).toInt() + 1) { index ->
        val x = index / steps
        val before = plain[min(index, plain.size - 1)]
        if (x <= STILL_KNEE) before
        else min(before, knee + (1f - knee) * min(1f, ln1p((x - STILL_KNEE) / STILL_BEND) / span).pow(bend))
    }
}

private val RING_X = floatArrayOf(1f, -1f, 0f, 0f, 0.7071f, -0.7071f, 0.7071f, -0.7071f)
private val RING_Y = floatArrayOf(0f, 0f, 1f, -1f, 0.7071f, 0.7071f, -0.7071f, -0.7071f)

/**
 * Adds a faint, close glow around the brightest compact stars of a finished still.
 * Its strength follows the star's own light and its tint follows the star's colour.
 * Extended light, streaks and single hot pixels get none.
 */
internal fun addStarGlow(pixels: IntArray, raw: FloatArray, soft: FloatArray, width: Int, height: Int, stars: StillStars) {
    if (stars.count == 0) return
    val scale = (max(width, height) / 2000f).coerceIn(0.6f, 2f)
    val most = (width * height / GLOW_PIXELS_PER_STAR).coerceIn(3, 160)
    val floor = max(GLOW_FLOOR, if (stars.count > most) stars.level[most] else 0f)
    val top = max(stars.level[min(2, stars.count - 1)], floor * 2f)
    val probe = (5f * scale).roundToInt()
    val ring = FloatArray(8)
    val done = IntArray(most)
    var used = 0
    var k = 0
    while (k < stars.count && used < most && stars.level[k] >= floor) {
        val i = stars.at[k]
        val level = stars.level[k]
        k++
        val cx = i % width
        val cy = i / width
        if (cx < probe || cy < probe || cx >= width - probe || cy >= height - probe) continue
        // A hot pixel holds nothing beside it. Real stars can be tight, so the bar stays low.
        if (level < 0.13f * stars.peak[k - 1]) continue
        for (d in 0 until 8) {
            val j = (cy + (RING_Y[d] * probe).roundToInt()) * width + cx + (RING_X[d] * probe).roundToInt()
            ring[d] = (soft[j] - stars.sky) * stars.inverseSigma
        }
        ring.sort()
        // Light still present on most sides is extended; light on two sides is a streak.
        if (ring[4] > 0.12f * level || ring[6] > 0.3f * level) continue
        var close = false
        for (u in 0 until used) {
            val dx = done[u] % width - cx
            val dy = done[u] / width - cy
            if (dx * dx + dy * dy < probe * probe) { close = true; break }
        }
        if (close) continue
        done[used++] = i

        val weight = ease((level - floor) / (0.6f * floor))
        val share = (ln(level / floor) / ln(top / floor)).coerceIn(0f, 1f)
        val amount = GLOW_STRENGTH * weight * (0.55f + 0.45f * share)
        if (amount < 0.02f) continue
        // The glow starts outside the star's visible core, which is wider on brighter stars.
        var body = 1f
        while (body < 6f * scale) {
            val d = body.toInt()
            val around = 0.25f * (raw[(cy - d).coerceAtLeast(0) * width + cx] + raw[(cy + d).coerceAtMost(height - 1) * width + cx] +
                raw[cy * width + (cx - d).coerceAtLeast(0)] + raw[cy * width + (cx + d).coerceAtMost(width - 1)])
            if ((around - stars.sky) * stars.inverseSigma < 15f) break
            body += 1f
        }
        val core = max(GLOW_CORE * scale * (0.85f + 0.3f * share), 0.8f * body)
        val reach = GLOW_REACH_PX * scale * (0.8f + 0.2f * share) + max(0f, body - 2f * scale)

        // Sub-pixel centre and the star's own tint.
        var sx = 0f
        var sy = 0f
        var sum = 0f
        var tr = 0f
        var tg = 0f
        var tb = 0f
        for (dy in -1..1) for (dx in -1..1) {
            val j = i + dy * width + dx
            val v = max(0f, raw[j] - stars.sky)
            sx += dx * v
            sy += dy * v
            sum += v
            tr += (pixels[j] shr 16) and 0xFF
            tg += (pixels[j] shr 8) and 0xFF
            tb += pixels[j] and 0xFF
        }
        if (sum <= 0f) continue
        sx /= sum
        sy /= sum
        val mean = max(1f, (tr + tg + tb) / 3f)
        tr /= mean
        tg /= mean
        tb /= mean

        val r = reach.toInt() + 1
        val inverseCore = 1f / (core * core)
        val inverseReach = 1f / (reach * reach)
        for (y in max(0, cy - r)..min(height - 1, cy + r)) {
            val oy = y - cy - sy
            for (x in max(0, cx - r)..min(width - 1, cx + r)) {
                val ox = x - cx - sx
                val d2 = ox * ox + oy * oy
                val edge = 1f - d2 * inverseReach
                if (edge <= 0f) continue
                val glow = amount * edge * edge / (1f + d2 * inverseCore).pow(1.25f)
                val j = y * width + x
                val p = pixels[j]
                pixels[j] = (0xFF shl 24) or
                    (screen((p shr 16) and 0xFF, glow * tr) shl 16) or
                    (screen((p shr 8) and 0xFF, glow * tg) shl 8) or
                    screen(p and 0xFF, glow * tb)
            }
        }
    }
}

private fun screen(value: Int, glow: Float): Int = (value + (255 - value) * min(glow, 1f) + 0.5f).toInt().coerceIn(0, 255)

/** Colour on the warm-to-cool axis, where real star colours lie. */
private const val STAR_WARM = 0.50f
/** Green and magenta stay faint. */
private const val STAR_TINT = 0.10f
private const val STAR_COLOUR_LIMIT = 0.105f
private const val COLOUR_FROM = 6f
private const val COLOUR_SPAN = 6f

/**
 * Writes the colour offsets of one star into [out] at [at] as fractions of its brightness.
 * [r], [g] and [b] are balanced sums over the whole star. Strong colour is eased toward a
 * limit, so no star turns vivid.
 */
internal fun starColour(r: Float, g: Float, b: Float, out: FloatArray, at: Int = 0) {
    val l = 0.25f * r + 0.5f * g + 0.25f * b
    val inverse = 1f / max(l, 1e-3f)
    val warm = (0.5f * (r - b) * inverse).coerceIn(-1.5f, 1.5f) * STAR_WARM
    val tint = ((l - g) * inverse).coerceIn(-1f, 1f) * STAR_TINT
    val size = sqrt(warm * warm + tint * tint) / STAR_COLOUR_LIMIT
    val hold = 1f / sqrt(sqrt(1f + size * size * size * size))
    out[at] = (warm + tint) * hold
    out[at + 1] = -tint * hold
    out[at + 2] = (tint - warm) * hold
}

/** One colour per star. [owner] holds the star number plus one for each pixel near a star. */
internal class StarColours(val owner: FloatArray, val offsets: FloatArray, val share: FloatArray, val gainR: Float, val gainB: Float)

/**
 * Measures each star's colour over its whole core. A single peak pixel is biased toward the
 * noisiest channel and carries colour fringes; the sum over the core does not. The balance is
 * the median over many stars, so one bright coloured star cannot tint the rest.
 */
internal fun measureStarColours(
    red: FloatArray, green: FloatArray, blue: FloatArray, width: Int, height: Int,
    stars: StillStars, owner: FloatArray, gainR: Float, gainB: Float,
): StarColours {
    java.util.Arrays.fill(owner, 0, width * height, 0f)
    var n = 0
    while (n < stars.count && stars.level[n] >= COLOUR_FROM) n++
    val scale = (max(width, height) / 2000f).coerceIn(1f, 2f)
    val core = (2f * scale).roundToInt()
    val flux = FloatArray(n * 3)
    val planes = arrayOf(red, green, blue)
    val ring = FloatArray(8)
    val far = core * 5
    for (k in 0 until n) {
        val cx = stars.at[k] % width
        val cy = stars.at[k] / width
        for (c in 0 until 3) {
            val p = planes[c]
            for (d in 0 until 8) {
                ring[d] = p[(cy + (RING_Y[d] * far).roundToInt()).coerceIn(0, height - 1) * width +
                    (cx + (RING_X[d] * far).roundToInt()).coerceIn(0, width - 1)]
            }
            ring.sort()
            val base = 0.5f * (ring[3] + ring[4])
            var sum = 0f
            for (y in max(0, cy - core)..min(height - 1, cy + core)) {
                for (x in max(0, cx - core)..min(width - 1, cx + core)) sum += p[y * width + x] - base
            }
            flux[k * 3 + c] = sum
        }
    }
    var balanceR = gainR
    var balanceB = gainB
    val sample = min(n, 300)
    if (sample >= 12) {
        val rr = FloatArray(sample)
        val bb = FloatArray(sample)
        var m = 0
        for (k in 0 until sample) {
            val g = flux[k * 3 + 1]
            if (g <= 0f) continue
            rr[m] = flux[k * 3] / g
            bb[m] = flux[k * 3 + 2] / g
            m++
        }
        if (m >= 12) {
            java.util.Arrays.sort(rr, 0, m)
            java.util.Arrays.sort(bb, 0, m)
            val trust = (m / 60f).coerceAtMost(1f)
            if (rr[m / 2] > 0.05f) balanceR += ((1f / rr[m / 2]).coerceIn(0.4f, 3.5f) - gainR) * trust
            if (bb[m / 2] > 0.05f) balanceB += ((1f / bb[m / 2]).coerceIn(0.4f, 3.5f) - gainB) * trust
        }
    }
    val offsets = FloatArray(n * 3)
    val share = FloatArray(n)
    for (k in 0 until n) {
        val r = max(0f, flux[k * 3]) * balanceR
        val g = max(0f, flux[k * 3 + 1])
        val b = max(0f, flux[k * 3 + 2]) * balanceB
        starColour(r, g, b, offsets, k * 3)
        // Fainter stars carry noisier colour, so they keep less of it.
        val strength = 0.4f + 0.6f * ease((stars.level[k] - 15f) / 45f)
        for (c in 0 until 3) offsets[k * 3 + c] *= strength
        share[k] = ease((stars.level[k] - COLOUR_FROM) / COLOUR_SPAN)
        val reach = ((3f + 0.8f * ln(stars.level[k] / COLOUR_FROM)) * scale).roundToInt().coerceAtMost((7 * scale).toInt())
        val cx = stars.at[k] % width
        val cy = stars.at[k] / width
        for (y in max(0, cy - reach)..min(height - 1, cy + reach)) {
            for (x in max(0, cx - reach)..min(width - 1, cx + reach)) {
                if ((x - cx) * (x - cx) + (y - cy) * (y - cy) > reach * reach) continue
                val j = y * width + x
                // Brighter stars come first and keep the pixels they claimed.
                if (owner[j] == 0f) owner[j] = (k + 1).toFloat()
            }
        }
    }
    return StarColours(owner, offsets, share, balanceR, balanceB)
}
