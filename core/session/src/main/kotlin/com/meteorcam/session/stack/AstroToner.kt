package com.meteorcam.session.stack

import java.util.stream.IntStream
import kotlin.math.asinh
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

fun blackLevelOf(pattern: String?): Float {
    if (pattern.isNullOrBlank()) return 0f
    val numbers = Regex("\\d+(?:\\.\\d+)?").findAll(pattern).map { it.value.toFloat() }.toList()
    if (numbers.isEmpty()) return 0f
    return numbers.sum() / numbers.size
}

/**
 * Carries sky color and noise estimates from frame to frame so a timelapse does not flicker.
 * Pass the same instance for every frame of one run; use a fresh one for a still image.
 */
class AstroSmoothing(private val keep: Float = 0.8f) {
    var sigma = 0f
        internal set
    var wbR = 1f
        internal set
    var wbB = 1f
        internal set
    private var primed = false

    fun blend(newSigma: Float, newWbR: Float, newWbB: Float) {
        if (!primed) {
            sigma = newSigma
            wbR = newWbR
            wbB = newWbB
            primed = true
        } else {
            // Noise falls as the temporal average fills up, so a drop is followed quickly and only a rise is smoothed.
            val hold = if (newSigma < sigma) keep * 0.5f else keep
            sigma = sigma * hold + newSigma * (1f - hold)
            wbR = wbR * keep + newWbR * (1f - keep)
            wbB = wbB * keep + newWbB * (1f - keep)
        }
    }
}

/**
 * Rolling average over the last few frames of a timelapse, applied before grading.
 * Noise falls by about the square root of [window] while stars barely move across a few short exposures.
 * A pixel that jumps well above that average is shown as it is, so a one-frame meteor stays bright.
 * That first jump stays out of the average, so it leaves no trail. A pixel that is still bright
 * on the next frame is a lasting change, and the average follows it.
 * With a known [width], fainter streaks found by their shape are kept the same way.
 * Used by one thread only, one instance per run.
 */
class TemporalMean(private val window: Int, private val width: Int = 0) {
    private var streaks: StreakFinder? = null
    private val streakList = ArrayList<Int>()
    /** Number of frames in which a streak shape was found. */
    @Volatile var streakFrames: Int = 0
        private set

    /** Frees the averaged planes after the last frame. The streak record stays. */
    fun release() {
        mean = null
        streaks = null
        jumped = LongArray(0)
    }

    /** Report line naming the first streak frames, or null when none were seen. */
    fun streakNote(): String? {
        val total = streakFrames
        if (total == 0) return null
        val first = synchronized(streakList) { streakList.joinToString(", ") }
        val where = if (total > 10) "first at $first" else "at $first"
        return "Possible streaks in $total video frames ($where). Meteors, satellites, and aircraft can all leave one."
    }

    private var mean: Array<FloatArray>? = null
    private var seen = 0
    private var noise = 0f
    /** One bit per pixel that jumped on the previous frame. */
    private var jumped = LongArray(0)

    /** Replaces the planes with the rolling average that includes them. */
    fun blend(red: FloatArray, green: FloatArray, blue: FloatArray) {
        if (window <= 1) return
        val state = mean
        if (state == null || state[0].size != red.size) {
            mean = arrayOf(red.copyOf(), green.copyOf(), blue.copyOf())
            jumped = LongArray((red.size + 63) / 64)
            streaks = if (width > 0 && StreakFinder.fits(width, red.size / width)) StreakFinder(width, red.size / width) else null
            seen = 1
            noise = 0f
            return
        }
        seen += 1
        val weight = 1f / min(seen, window)
        val mr = state[0]
        val mg = state[1]
        val mb = state[2]
        val measured = riseNoise(red, green, blue, mr, mg, mb)
        noise = if (noise <= 0f) measured else noise * 0.7f + measured * 0.3f
        // Well clear of ordinary noise at any ISO, so the sky keeps its full smoothing.
        val floor = max(12f, noise * 10f)
        val bits = jumped
        val finder = streaks
        val planes = if (finder != null) arrayOf(red, green, blue) else null
        val found = if (finder != null && planes != null) finder.find(planes, state, noise) else 0
        // Split on whole words so two threads never write the same bits.
        parallelRows(bits.size) { w0, w1 ->
            FrameLoops.temporalBlend(red, green, blue, mr, mg, mb, bits, w0 * 64, min(mg.size, w1 * 64), weight, floor)
        }
        if (found > 0 && finder != null && planes != null) {
            finder.restore(planes, state, bits)
            streakFrames += 1
            synchronized(streakList) { if (streakList.size < 10) streakList += seen }
        }
    }

    /** Typical frame-to-average difference, from a sparse sample. */
    private fun riseNoise(
        red: FloatArray, green: FloatArray, blue: FloatArray,
        mr: FloatArray, mg: FloatArray, mb: FloatArray,
    ): Float {
        val step = max(1, red.size / 1024) or 1
        val sample = FloatArray(red.size / step + 1)
        var n = 0
        var i = 0
        while (i < red.size) {
            val d = 0.25f * (red[i] - mr[i]) + 0.5f * (green[i] - mg[i]) + 0.25f * (blue[i] - mb[i])
            sample[n++] = kotlin.math.abs(d)
            i += step
        }
        if (n == 0) return 0f
        java.util.Arrays.sort(sample, 0, n)
        return 1.4826f * sample[n / 2]
    }
}

private const val CURVE = 0.4f
private const val PEDESTAL = 0.11f
private const val SATURATION = 0.28f
private val WIDE_PASSES = 2
private val WIDE_FACTOR = 4
private val CHROMA_FACTOR = 2
private val CHROMA_PASSES = 4
private val SKY_CHROMA_KEEP = 0.12f
private val SKY_EDGE = 3.2f
private const val STAR_SUPPORT = 2.4f
private const val STRONG_STAR = 10f
private const val SKY_CEILING = 2f
private const val GLOW_LIMIT = 0.15f
private const val GLOW_REACH = 16
private const val WIDE_CONTRAST = 0.6f
private const val WHITE_SIGMAS = 60f
private const val TONE_STEPS = 16f
private const val SPECKLE_KEEP = 0.5f
private const val SPECKLE_FROM = 1.0f
private const val SPECKLE_SPAN = 2.0f
private const val MOTTLE_KEEP = 0.10f
private const val MOTTLE_REACH = 4f

// Tone curve sampled at 1/16 sigma steps so the pixel loop does no transcendental math.
private val TONE_POSITIVE = FloatArray((WHITE_SIGMAS * TONE_STEPS).toInt() + 1) { index ->
    PEDESTAL + (1f - PEDESTAL) * asinh(index / TONE_STEPS * CURVE) / asinh(WHITE_SIGMAS * CURVE)
}
private val TONE_NEGATIVE = FloatArray(16 * TONE_STEPS.toInt()) { index -> PEDESTAL * exp(-index / TONE_STEPS * 0.25f) }
private val VIDEO_TONE_POSITIVE = videoTone(TONE_POSITIVE, TONE_STEPS, PEDESTAL)
private val VIDEO_TONE_NEGATIVE = videoToneBelow(TONE_NEGATIVE.size, TONE_STEPS)
private val SKY_TINT_R = 0.82f
private val SKY_TINT_G = 0.96f
private val SKY_TINT_B = 1.28f

/**
 * Scratch planes for [astroGrade]. A timelapse reuses one instance so each frame does not
 * allocate another set of full-size buffers while the stack is already holding the session.
 */
class AstroGradeWorkspace(val width: Int, val height: Int) {
    val size = width * height
    val luma = FloatArray(size)
    val scratch = FloatArray(size)
    val wide = FloatArray(size)
    val raw = FloatArray(size)
    val pixels = IntArray(size)
    // blurScaled averages 2x2 blocks for chroma. A smaller factor still fits in this plane.
    val blurSmall = FloatArray(((width + 1) / 2) * ((height + 1) / 2))
    val blurScratch = FloatArray(blurSmall.size)
}

/**
 * Turns linear red, green and blue planes (black level already removed) into display pixels.
 *
 * The sky gradient and lens vignetting are measured on a coarse grid and removed, so the whole
 * frame sits on one level. That level is then lifted to a dark blue pedestal instead of being
 * clipped to black, noise below it is compressed softly, colour is blurred more than brightness,
 * and a light, limited saturation keeps some star colour without baking a strong cast into the JPEG.
 * A still spreads its highlights up to its brightest stars and gives only those a faint glow.
 * The stacked RAW stays linear, so a later edit can still raise saturation. The planes are overwritten.
 */
fun astroGrade(
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
    width: Int,
    height: Int,
    smoothing: AstroSmoothing = AstroSmoothing(),
    crisp: Boolean = false,
    workspace: AstroGradeWorkspace? = null,
): IntArray {
    val size = width * height
    val reuse = workspace?.takeIf { it.width == width && it.height == height && it.size == size }
    val pixels = reuse?.pixels ?: IntArray(size)
    if (width < 2 || height < 2 || red.size < size || green.size < size || blue.size < size) return pixels
    // The linear stack is already a tight point. The night curve lifts the faint wings, so those
    // wings are pulled back toward the sky before the grade. Cores and empty sky stay as they are.
    compressStarWings(red, green, blue, width, height, reuse, liftSkirt = !crisp)
    val planes = arrayOf(red, green, blue)
    val grid = BackgroundGrid.measure(planes, width, height, still = !crisp)
    val wbR = (grid.median[1] / max(grid.median[0], 1f)).coerceIn(0.55f, 2.2f)
    val wbB = (grid.median[1] / max(grid.median[2], 1f)).coerceIn(0.55f, 2.2f)
    val wbG = 1f

    val luma = reuse?.luma ?: FloatArray(size)
    // Residual per channel: background removed, vignetting flattened, white balanced.
    parallelRows(height) { y0, y1 ->
        grid.flatten(red, green, blue, luma, y0, y1, wbR, wbB)
    }
    val sigma = noiseSigma(luma, width, height)
    val starBalance = starBalance(red, green, blue, luma, width, height, sigma, wbR, wbB)
    smoothing.blend(sigma, starBalance.first, starBalance.second)
    val sigmaUsed = max(smoothing.sigma, 0.25f)
    val gainR = smoothing.wbR
    val gainB = smoothing.wbB

    val scratch = reuse?.scratch ?: FloatArray(size)
    // Sky grain is smoothed harder than stars: the wide copy is mixed in only where the signal is near the noise.
    // Stars are clipped out of the sky copy so their light cannot spread into a square halo around them.
    val wideCeiling = 4f * sigmaUsed
    val raw = reuse?.raw ?: FloatArray(size)
    System.arraycopy(luma, 0, raw, 0, size)
    boxBlur(luma, scratch, width, height)
    var stars: StillStars? = null
    var colours: StarColours? = null
    val wide = if (crisp) {
        raw
    } else {
        val sky = reuse?.wide ?: FloatArray(size)
        // Stars are held just above the sky, so their light does not spread into a glow.
        val ceiling = min(wideCeiling, sampledSky(luma, width, height) + SKY_CEILING * sigmaUsed)
        for (i in 0 until size) sky[i] = min(luma[i], ceiling)
        // The still can take a wider sky blur. Colour is blurred more than brightness.
        // Noisier stacks, from fewer frames, take the wider sky blur. Stars stay out of that copy.
        val skyFactor = skyBlurFactor(sigmaUsed)
        val skyPasses = if (sigmaUsed >= 1.6f) 3 else WIDE_PASSES
        blurScaled(sky, width, height, skyFactor, skyPasses, scratch, reuse, glowLimit = GLOW_LIMIT * sigmaUsed, glowSource = raw, glowFloor = 25f * sigmaUsed, support = luma, sigma = sigmaUsed)
        // Star colour is measured before the colour blur touches it.
        val found = findStillStars(raw, luma, width, height, sampledSky(sky, width, height), sigmaUsed)
        stars = found
        colours = measureStarColours(red, green, blue, width, height, found, scratch, gainR, gainB)
        // Colour noise lives in red-green and blue-green. Blur those in empty sky and keep star colour.
        blurSkyColourDifferences(red, green, blue, luma, raw, sky, width, height, sigmaUsed, SKY_EDGE, reuse)
        calmSkyChroma3x3(red, green, blue, luma, raw, sky, width, height, sigmaUsed, SKY_EDGE)
        sky
    }

    val inverseSigma = 1f / sigmaUsed
    val skyEdge = if (crisp) CRISP_SKY_EDGE else SKY_EDGE
    val starBoost = if (crisp) 0.3f else 0.05f
    if (crisp) {
        // The video already mixed the sky into luma. A shorter tone loop keeps the same curve and star cores
        // without the still-image colour blur, which this frame no longer has time for.
        val positiveTone = VIDEO_TONE_POSITIVE
        val negativeTone = VIDEO_TONE_NEGATIVE
        parallelRows(height) { y0, y1 ->
            val start = y0 * width
            val end = y1 * width
            for (i in start until end) {
                val soft = luma[i] * inverseSigma
                // After flatten the sky sits near 0. A star stays bright after the 3x3 blur; a colour spike does not.
                val skyMix = skyMixFromStar(raw[i], luma[i], 0f, inverseSigma, skyEdge)
                val sharp = raw[i] * inverseSigma
                val signal = sharp + (soft - sharp) * skyMix
                val tone = if (signal < 0f) {
                    negativeTone[min((-signal * TONE_STEPS).toInt(), negativeTone.size - 1)]
                } else {
                    positiveTone[min((signal * TONE_STEPS).toInt(), positiveTone.size - 1)]
                }
                val r = red[i] * gainR
                val g = green[i]
                val b = blue[i] * gainB
                val smoothLuma = 0.25f * r + 0.5f * g + 0.25f * b
                val damp = (1f - 0.72f * skyMix) / max(kotlin.math.abs(smoothLuma) + 2f * sigmaUsed, 1e-3f)
                val skyWeight = skyMix * (1f - signal / 6f).coerceIn(0f, 1f)
                val rv = tone * (1f + SATURATION * ((r - smoothLuma) * damp).coerceIn(-0.9f, 3f)) * (1f + (SKY_TINT_R - 1f) * skyWeight)
                val gv = tone * (1f + SATURATION * ((g - smoothLuma) * damp).coerceIn(-0.9f, 3f)) * (1f + (SKY_TINT_G - 1f) * skyWeight)
                val bv = tone * (1f + SATURATION * ((b - smoothLuma) * damp).coerceIn(-0.9f, 3f)) * (1f + (SKY_TINT_B - 1f) * skyWeight)
                pixels[i] = (0xFF shl 24) or (channelByte(rv) shl 16) or (channelByte(gv) shl 8) or channelByte(bv)
            }
        }
        return pixels
    }
    // The wide copy still carries slow mottling from the stack. Its contrast around the sky level is reduced.
    val wideMid = sampledSky(wide, width, height) * inverseSigma
    val found = stars!!
    val tints = colours!!
    val positiveTone = stillTone(TONE_POSITIVE, TONE_STEPS, found, size)
    val negativeTone = TONE_NEGATIVE
    val mottle = mottleSpread(wide, width, height, wideMid * sigmaUsed) * inverseSigma * MOTTLE_REACH
    val mottle2 = max(mottle * mottle, 1e-4f)
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            for (x in 0 until width) {
                val i = y * width + x
                val soft = luma[i] * inverseSigma
                // Keep stars from the local peak, and treat smooth cloud as sky so colour speckles do not stay on it.
                // A colour spike is a one-pixel peak, so the 3x3 blur is required before it counts as a star.
                val skyMix = skyMixFromStar(raw[i], luma[i], wide[i], inverseSigma, skyEdge)
                // Stars use the unblurred luma so their cores stay crisp; only the sky takes the 3x3 blur.
                val sharp = raw[i] * inverseSigma + (soft - raw[i] * inverseSigma) * skyMix
                // Small swings the size of the mottling are mostly removed. Larger, real structure keeps more.
                val swing = wide[i] * inverseSigma - wideMid
                val wideSignal = wideMid + swing * (MOTTLE_KEEP + (WIDE_CONTRAST - MOTTLE_KEEP) * (swing * swing / (swing * swing + mottle2)))
                val excess = starBoost * (1f - skyMix) * max(sharp - wideSignal, 0f)
                // The faintest points are eased toward the sky. The 3x3 copy decides, so the
                // wings of a clear star keep their light and its size holds.
                val held = (luma[i] - wide[i]) * inverseSigma
                val calm = SPECKLE_KEEP + (1f - SPECKLE_KEEP) * ease((held - SPECKLE_FROM) / SPECKLE_SPAN)
                val lifted = sharp + (wideSignal - sharp) * skyMix + excess
                val signal = if (lifted > wideSignal) wideSignal + (lifted - wideSignal) * calm else lifted
                val tone = if (signal < 0f) {
                    negativeTone[min((-signal * TONE_STEPS).toInt(), negativeTone.size - 1)]
                } else {
                    positiveTone[min((signal * TONE_STEPS).toInt(), positiveTone.size - 1)]
                }
                val r = red[i] * tints.gainR
                val g = green[i] * wbG
                val b = blue[i] * tints.gainB
                val smoothLuma = 0.25f * r + 0.5f * g + 0.25f * b
                // Colour offset relative to local brightness, damped where only noise is present.
                val damp = SKY_CHROMA_KEEP.let { 1f + (it - 1f) * skyMix } / max(kotlin.math.abs(smoothLuma) + 2f * sigmaUsed, 1e-3f)
                val skyWeight = skyMix * (1f - signal / 6f).coerceIn(0f, 1f)
                val tintR = 1f + (SKY_TINT_R - 1f) * skyWeight
                val tintG = 1f + (SKY_TINT_G - 1f) * skyWeight
                val tintB = 1f + (SKY_TINT_B - 1f) * skyWeight
                var cr = SATURATION * ((r - smoothLuma) * damp).coerceIn(-0.9f, 3f)
                var cg = SATURATION * ((g - smoothLuma) * damp).coerceIn(-0.9f, 3f)
                var cb = SATURATION * ((b - smoothLuma) * damp).coerceIn(-0.9f, 3f)
                var level = tone
                // Clear stars take one even colour measured over the whole star.
                val owner = tints.owner[i].toInt() - 1
                if (owner >= 0 && skyMix < 1f) {
                    val share = tints.share[owner] * (1f - skyMix)
                    val at = owner * 3
                    cr += (tints.offsets[at] - cr) * share
                    cg += (tints.offsets[at + 1] - cg) * share
                    cb += (tints.offsets[at + 2] - cb) * share
                    // Leave some room under white, or the brightest channel clips and the colour is lost.
                    val over = tone * (1f + max(cr, max(cg, cb))) - 1f
                    if (over > 0f) level = tone - 0.8f * over * share
                }
                val rv = level * (1f + cr) * tintR
                val gv = level * (1f + cg) * tintG
                val bv = level * (1f + cb) * tintB
                pixels[i] = (0xFF shl 24) or
                    (channelByte(rv) shl 16) or
                    (channelByte(gv) shl 8) or
                    channelByte(bv)
            }
        }
    }
    // The curve lifts the faint skirt. Pull that skirt back before the glow is added, so the
    // core stays tight and the glow still sits outside it.
    steepenStarEdges(pixels, width, height)
    addStarGlow(pixels, raw, luma, width, height, found)
    return pixels
}

/**
 * Red and blue gains that make the stars neutral. Sky glow is rarely neutral, so a balance taken from the sky alone
 * leaves stars tinted. Falls back toward the sky balance when too few star pixels are found.
 */
private fun starBalance(
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
    luma: FloatArray,
    width: Int,
    height: Int,
    sigma: Float,
    skyR: Float,
    skyB: Float,
): Pair<Float, Float> {
    val limit = 5f * max(sigma, 0.25f)
    var sumR = 0.0
    var sumG = 0.0
    var sumB = 0.0
    var count = 0
    var y = 1
    while (y < height - 1) {
        var x = 1
        while (x < width - 1) {
            val i = y * width + x
            val value = luma[i]
            // Clouds can be bright and smooth. Only a local peak is treated as a star for colour balance.
            if (value > limit &&
                value >= luma[i - 1] && value >= luma[i + 1] &&
                value >= luma[i - width] && value >= luma[i + width]
            ) {
                sumR += red[i]
                sumG += green[i]
                sumB += blue[i]
                count += 1
            }
            x += 2
        }
        y += 2
    }
    if (count < 12 || sumR <= 0.0 || sumB <= 0.0 || sumG <= 0.0) return Pair(skyR, skyB)
    val starR = (sumG / sumR).toFloat().coerceIn(0.55f, 3f)
    val starB = (sumG / sumB).toFloat().coerceIn(0.55f, 3f)
    val confidence = (count / 80f).coerceAtMost(1f)
    return Pair(skyR + (starR - skyR) * confidence, skyB + (starB - skyB) * confidence)
}

/**
 * 1 on empty sky or a smooth cloud, 0 on a star core. Uses existing planes only.
 * [support] is the 3x3 blur: a star still stands up there, a colour spike does not.
 * A very bright peak is kept even if it is narrow, so a tight star core stays sharp.
 */
private fun skyMixFromStar(
    raw: Float,
    support: Float,
    surround: Float,
    inverseSigma: Float,
    skyEdge: Float,
): Float {
    val peak = (raw - surround) * inverseSigma
    val held = (support - surround) * inverseSigma
    val star = if (peak > STRONG_STAR) peak else min(peak, held * STAR_SUPPORT)
    return (1f - (star - 0.8f) / skyEdge).coerceIn(0f, 1f)
}

private fun channelByte(value: Float): Int = (value.coerceIn(0f, 1f) * 255f + 0.5f).toInt()

/**
 * Pulls the faint skirt of a star back toward the sky. A pixel stays if it is the core, if it is
 * only sky noise, if it is its own faint star, or if no nearby peak is bright enough to be a star.
 */
fun compressStarWings(
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
    width: Int,
    height: Int,
    reuse: AstroGradeWorkspace? = null,
    liftSkirt: Boolean = true,
) {
    val size = width * height
    if (width < 8 || height < 8 || red.size < size || green.size < size || blue.size < size) return
    val luma = reuse?.luma ?: FloatArray(size)
    val across = reuse?.scratch ?: FloatArray(size)
    val localMax = reuse?.wide ?: FloatArray(size)
    parallelRows(height) { y0, y1 ->
        FrameLoops.luma(red, green, blue, luma, y0 * width, y1 * width)
    }
    val sky = sampledSky(luma, width, height)
    val sigma = sampledSigma(luma, width, height, sky)
    val starFloor = sky + 7f * sigma
    val wingFloor = sky + sigma
    // The still can spend a wider pull. The live 0.5 s grade keeps the shorter radius.
    val radius = if (liftSkirt) 6 else 4
    val keep = if (liftSkirt) 0.22f else 0.40f
    // On a night frame only a few pixels are bright enough to count as a star, so their reach is
    // marked directly. A frame full of bright pixels keeps the two-pass scan.
    if (!liftSkirt && luma.size == size) {
        val bright = brightPixels(luma, width, height, starFloor, size / 500)
        if (bright != null) {
            WingLoops.compressSparse(red, green, blue, luma, localMax, bright, width, height, radius, sky, starFloor, wingFloor, keep)
            return
        }
    }
    if (liftSkirt && luma.size == size && FrameLoops.countAtLeast(luma, starFloor, size / 500) <= size / 500) {
        FrameLoops.sparseMax(luma, localMax, width, height, radius, starFloor)
    } else {
        parallelRows(height) { y0, y1 ->
            WingLoops.maxAcross(luma, across, width, radius, y0, y1)
        }
        parallelRows(height) { y0, y1 ->
            WingLoops.maxDown(across, localMax, width, height, radius, y0, y1)
        }
    }
    if (!liftSkirt) {
        parallelRows(height) { y0, y1 ->
            WingLoops.compressLive(red, green, blue, luma, localMax, width, height, y0, y1, sky, starFloor, wingFloor, keep)
        }
        return
    }
    // Grain measured between neighbours, so lens falloff across the frame does not inflate it.
    val grain = grainSigma(luma, width, height)
    val neighbourRise = max(3f * grain, 0.5f)
    val stillFloor = min(wingFloor, sky - 4f * sigma)
    parallelRows(height) { y0, y1 ->
        val nearby = FloatArray(8)
        for (y in y0 until y1) {
            if (y == 0 || y == height - 1) continue
            val row = y * width
            for (x in 1 until width - 1) {
                val i = row + x
                val peak = localMax[i]
                if (peak < starFloor) continue
                val value = luma[i]
                if (value <= stillFloor) continue
                // A nearby faint star is its own peak, so its core stays. It has to stand clear of
                // the grain: sparing every noise bump left a square of speckles around bright stars.
                if (value >= luma[i - 1] && value >= luma[i + 1] && value >= luma[i - width] && value >= luma[i + width]) {
                    val around = 0.25f * (luma[i - 1] + luma[i + 1] + luma[i - width] + luma[i + width])
                    if (value - around >= neighbourRise) continue
                    // A broader neighbour falls off more slowly, so look two pixels out as well.
                    if (x >= 2 && y >= 2 && x < width - 2 && y < height - 2) {
                        val a = luma[i - 2]
                        val b = luma[i + 2]
                        val c = luma[i - 2 * width]
                        val d = luma[i + 2 * width]
                        val second = max(min(a, b), min(c, d))
                        if (value - min(second, min(max(a, b), max(c, d))) >= 1.5f * neighbourRise) continue
                    }
                }
                // Pull toward the local sky. The global sky can sit darker than this patch, and
                // using it left a small dark ring around the star.
                val kept = if (value < 0.40f * peak) {
                    val localSky = localSkyAround(luma, width, height, x, y, sky, nearby, skipStars = false)
                    if (value <= localSky + grain) continue
                    // Compact wing, and the live 0.5 s path: pull only the faint skirt.
                    // A sharp star already falls off here, so its size stays as it is.
                    val compressed = localSky + (value - localSky) * keep
                    if (compressed < localSky) localSky else compressed
                } else {
                    // Still only: a bloomed star stays bright farther out. Leave the core and the
                    // first wing, and pull that wider skirt. A compact star never enters this path.
                    if (!wideStarSkirt(luma, width, height, x, y, peak, radius)) continue
                    if (distanceToPeak(luma, width, height, x, y, peak, radius) <= 1.5f) continue
                    val localSky = localSkyAround(luma, width, height, x, y, sky, nearby, skipStars = false)
                    if (value <= localSky) continue
                    val compressed = localSky + (value - localSky) * 0.40f
                    if (compressed < localSky) localSky else compressed
                }
                val scale = if (value > 1e-3f) kept / value else 1f
                red[i] *= scale
                green[i] *= scale
                blue[i] *= scale
            }
        }
    }
    // The still preview can spend this pass. The live 0.5 s grade returns above so the queue keeps up.
    // A dark noise pixel beside the skirt is left alone by the compress, and it reads as a small
    // dark spot around the star. Lift those skirt pixels back to the local sky.
    parallelRows(height) { y0, y1 ->
        FrameLoops.luma(red, green, blue, luma, y0 * width, y1 * width)
    }
    val liftRadius = 7
    parallelRows(height) { y0, y1 ->
        WingLoops.maxAcross(luma, across, width, liftRadius, y0, y1)
    }
    parallelRows(height) { y0, y1 ->
        WingLoops.maxDown(across, localMax, width, height, liftRadius, y0, y1)
    }
    parallelRows(height) { y0, y1 ->
        val nearby = FloatArray(8)
        for (y in y0 until y1) {
            if (y == 0 || y == height - 1) continue
            val row = y * width
            for (x in 1 until width - 1) {
                val i = row + x
                if (localMax[i] < starFloor) continue
                val value = luma[i]
                if (value >= 0.40f * localMax[i]) continue
                // Measured on the local sky alone. In a vignetted corner that sky is below the
                // frame median, and lifting toward the median painted a bright square.
                val localSky = localSkyAround(luma, width, height, x, y, sky, nearby, skipStars = false)
                if (value >= localSky) continue
                // Ordinary sky noise sits a little below the median. Lifting every such pixel
                // painted a bright disk around the star. Only a clear dark pit is filled.
                val pit = max(max(sigma, 1f), 3f * grain)
                if (value > localSky - pit) continue
                val fill = min(localSky, sky + pit)
                if (value >= fill) continue
                val scale = if (value > 1e-3f) fill / value else 1f
                red[i] *= scale
                green[i] *= scale
                blue[i] *= scale
            }
        }
    }
}

/** Sorted indices of pixels at or above [floor], or null when there are more than [limit]. */
private fun brightPixels(luma: FloatArray, width: Int, height: Int, floor: Float, limit: Int): IntArray? {
    val parts = java.util.TreeMap<Int, IntArray>()
    val over = java.util.concurrent.atomic.AtomicBoolean(false)
    parallelRows(height) { y0, y1 ->
        val found = WingLoops.bright(luma, width, y0, y1, floor, limit)
        if (found == null) over.set(true) else synchronized(parts) { parts[y0] = found }
    }
    if (over.get()) return null
    val total = parts.values.sumOf { it.size }
    if (total > limit) return null
    val all = IntArray(total)
    var at = 0
    for (part in parts.values) {
        System.arraycopy(part, 0, all, at, part.size)
        at += part.size
    }
    return all
}

private val LOCAL_SKY_DX = intArrayOf(-12, 12, 0, 0, -12, 12, -12, 12)
private val LOCAL_SKY_DY = intArrayOf(0, 0, -12, 12, -12, -12, 12, 12)

/**
 * Nearby sky. A dark noise pixel is ignored, and a neighbour that is itself a star is left out.
 * A bright star still lifts the pixels a few steps out, so the sky is measured 12 pixels away.
 * In a cluster those neighbours are other stars. Skipping them left only the darker gaps, and
 * pulling toward that low sky punched a dark patch. The still keeps every neighbour, so the
 * median stays on the light between the stars.
 * [samples] holds 8 values and belongs to the calling thread.
 */
private fun localSkyAround(
    luma: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
    sky: Float,
    samples: FloatArray,
    skipStars: Boolean = true,
): Float {
    var found = 0
    val starCut = sky + max(4f, sky * 0.20f)
    for (k in 0 until 8) {
        val sx = x + LOCAL_SKY_DX[k]
        val sy = y + LOCAL_SKY_DY[k]
        if (sx < 0 || sx >= width || sy < 0 || sy >= height) continue
        val value = luma[sy * width + sx]
        if (skipStars && value > starCut) continue
        var at = found
        while (at > 0 && samples[at - 1] > value) {
            samples[at] = samples[at - 1]
            at -= 1
        }
        samples[at] = value
        found += 1
    }
    if (found == 0) return sky
    return samples[found / 2]
}

/** Pixel-to-pixel grain of the sky, from the median difference of samples a few pixels apart. */
private fun grainSigma(luma: FloatArray, width: Int, height: Int): Float {
    val stepX = max(1, width / 96)
    val stepY = max(1, height / 64)
    val sample = FloatArray(((width + stepX - 1) / stepX) * ((height + stepY - 1) / stepY))
    var count = 0
    var y = 0
    while (y < height) {
        var x = 0
        while (x + 3 < width) {
            sample[count++] = kotlin.math.abs(luma[y * width + x] - luma[y * width + x + 3])
            x += stepX
        }
        y += stepY
    }
    if (count < 8) return 0.25f
    java.util.Arrays.sort(sample, 0, count)
    return max(0.1f, 1.0484f * sample[count / 2])
}

/** Peak pixel near ([x], [y]). Ties keep the nearer peak so a neighbour star does not steal it. */
private fun peakNear(
    luma: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
    peak: Float,
    radius: Int,
): Pair<Int, Int> {
    var bestX = x
    var bestY = y
    var bestDist = Float.MAX_VALUE
    val y0 = max(0, y - radius)
    val y1 = min(height - 1, y + radius)
    val x0 = max(0, x - radius)
    val x1 = min(width - 1, x + radius)
    for (yy in y0..y1) {
        val row = yy * width
        for (xx in x0..x1) {
            if (luma[row + xx] < peak - 0.01f) continue
            val dist = hypot((xx - x).toFloat(), (yy - y).toFloat())
            if (dist < bestDist) {
                bestDist = dist
                bestX = xx
                bestY = yy
            }
        }
    }
    return Pair(bestX, bestY)
}

private fun distanceToPeak(
    luma: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
    peak: Float,
    radius: Int,
): Float {
    val (px, py) = peakNear(luma, width, height, x, y, peak, radius)
    return hypot((x - px).toFloat(), (y - py).toFloat())
}

/**
 * True when the star is still bright a few pixels out. A compact star has already fallen by then,
 * so its size is left alone.
 */
private fun wideStarSkirt(
    luma: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
    peak: Float,
    radius: Int,
): Boolean {
    val (px, py) = peakNear(luma, width, height, x, y, peak, radius)
    val samples = FloatArray(32)
    var found = 0
    val cut = 0.40f * peak
    for (yy in max(0, py - 4)..min(height - 1, py + 4)) {
        val row = yy * width
        for (xx in max(0, px - 4)..min(width - 1, px + 4)) {
            val dist = hypot((xx - px).toFloat(), (yy - py).toFloat())
            if (dist < 2.5f || dist > 3.5f) continue
            if (found < samples.size) samples[found++] = luma[row + xx]
        }
    }
    if (found < 4) return false
    java.util.Arrays.sort(samples, 0, found)
    val ring = samples[found / 2]
    // A cloud is a smooth plateau, so its ring sits next to the peak. A bloomed star
    // still has a bright ring, and the peak stands above that ring.
    return ring >= cut && peak >= ring + 8f
}

/** Wider sky blur when the stack is still noisy. A long quiet stack keeps the tighter blur. */
internal fun skyBlurFactor(sigma: Float): Int = when {
    sigma >= 3.2f -> 8
    sigma >= 1.6f -> 6
    else -> WIDE_FACTOR
}

/**
 * Mild unsharp on star pixels of a finished still. Sky stays as it is, so the grain does not rise.
 */
fun sharpenStarPixels(pixels: IntArray, width: Int, height: Int, amount: Float = 0.32f) {
    if (width < 3 || height < 3 || pixels.size < width * height) return
    val luma = FloatArray(width * height)
    for (i in luma.indices) {
        val pixel = pixels[i]
        val r = pixel shr 16 and 0xFF
        val g = pixel shr 8 and 0xFF
        val b = pixel and 0xFF
        luma[i] = 0.2126f * r + 0.7152f * g + 0.0722f * b
    }
    val sky = sampledSky(luma, width, height)
    val sigma = sampledSigma(luma, width, height, sky)
    val starFloor = sky + 6f * sigma
    val copy = pixels.copyOf()
    parallelRows(height) { y0, y1 ->
        val nearby = FloatArray(8)
        for (y in y0 until y1) {
            if (y == 0 || y == height - 1) continue
            val row = y * width
            for (x in 1 until width - 1) {
                val i = row + x
                val core = luma[i]
                if (core < starFloor) continue
                var sum = 0f
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        sum += luma[(y + dy) * width + (x + dx)]
                    }
                }
                val blur = sum / 9f
                if (core < blur + 1.2f) continue
                val sharp = (core + amount * (core - blur)).coerceAtMost(255f)
                val scale = if (core > 1e-3f) sharp / core else 1f
                val pixel = copy[i]
                val r = ((pixel shr 16 and 0xFF) * scale).toInt().coerceIn(0, 255)
                val g = ((pixel shr 8 and 0xFF) * scale).toInt().coerceIn(0, 255)
                val b = ((pixel and 0xFF) * scale).toInt().coerceIn(0, 255)
                pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }
}

/**
 * Holds later timelapse frames on the first encoded sky level, so the clip does not creep brighter.
 */
fun lockSkyLevel(pixels: IntArray, targetSky: Float): Float {
    if (pixels.isEmpty()) return targetSky
    val sky = sampledPixelSky(pixels)
    if (targetSky <= 1f) return sky
    if (sky <= 1f) return targetSky
    val scale = (targetSky / sky).coerceIn(0.88f, 1.12f)
    if (kotlin.math.abs(scale - 1f) < 0.004f) return targetSky
    YuvWriter.scale(pixels, scale)
    return targetSky
}

private fun sampledPixelSky(pixels: IntArray): Float {
    val step = max(1, pixels.size / 4096)
    val sample = FloatArray((pixels.size + step - 1) / step)
    var n = 0
    var i = 0
    while (i < pixels.size && n < sample.size) {
        val pixel = pixels[i]
        val r = pixel shr 16 and 0xFF
        val g = pixel shr 8 and 0xFF
        val b = pixel and 0xFF
        sample[n++] = 0.2126f * r + 0.7152f * g + 0.0722f * b
        i += step
    }
    java.util.Arrays.sort(sample, 0, n)
    return sample[n / 2]
}

private fun sampledSky(luma: FloatArray, width: Int, height: Int): Float {
    val stepX = max(1, width / 96)
    val stepY = max(1, height / 64)
    val sample = FloatArray(((width + stepX - 1) / stepX) * ((height + stepY - 1) / stepY))
    var count = 0
    var y = 0
    while (y < height) {
        var x = 0
        while (x < width) {
            sample[count++] = luma[y * width + x]
            x += stepX
        }
        y += stepY
    }
    if (count < 8) return 0f
    java.util.Arrays.sort(sample, 0, count)
    return sample[count / 2]
}

private fun sampledSigma(luma: FloatArray, width: Int, height: Int, sky: Float): Float {
    val stepX = max(1, width / 96)
    val stepY = max(1, height / 64)
    var sum = 0.0
    var squares = 0.0
    var count = 0
    var y = 0
    while (y < height) {
        var x = 0
        while (x < width) {
            val value = luma[y * width + x]
            if (value <= sky + 8f) {
                sum += value
                squares += value * value
                count += 1
            }
            x += stepX
        }
        y += stepY
    }
    if (count < 8) return 0.25f
    val mean = sum / count
    return kotlin.math.sqrt((squares / count - mean * mean).coerceAtLeast(0.0)).toFloat().coerceAtLeast(0.25f)
}

/** Spread of the sky noise, taken from the dimmer 90% of a sample so stars do not inflate it. */
private fun noiseSigma(luma: FloatArray, width: Int, height: Int): Float {
    val stepX = max(1, width / 96)
    val stepY = max(1, height / 64)
    val sample = FloatArray(((width + stepX - 1) / stepX) * ((height + stepY - 1) / stepY))
    var count = 0
    var y = 0
    while (y < height) {
        var x = 0
        while (x < width) {
            sample[count++] = luma[y * width + x]
            x += stepX
        }
        y += stepY
    }
    if (count < 16) return 1f
    java.util.Arrays.sort(sample, 0, count)
    val limit = (count * 0.9f).toInt().coerceIn(2, count)
    var sum = 0.0
    for (i in 0 until limit) sum += sample[i]
    val mean = sum / limit
    var squares = 0.0
    for (i in 0 until limit) {
        val d = sample[i] - mean
        squares += d * d
    }
    return kotlin.math.sqrt(squares / limit).toFloat().coerceAtLeast(0.25f)
}

/** Typical swing of the blurred sky about [mid], from the median absolute deviation of a sample. */
private fun mottleSpread(wide: FloatArray, width: Int, height: Int, mid: Float): Float {
    val stepX = max(1, width / 96)
    val stepY = max(1, height / 64)
    val sample = FloatArray(((width + stepX - 1) / stepX) * ((height + stepY - 1) / stepY))
    var count = 0
    var y = 0
    while (y < height) {
        var x = 0
        while (x < width) {
            sample[count++] = kotlin.math.abs(wide[y * width + x] - mid)
            x += stepX
        }
        y += stepY
    }
    if (count < 16) return 0f
    java.util.Arrays.sort(sample, 0, count)
    return 1.4826f * sample[count / 2]
}

/** Coarse low-percentile map of each channel. Stars barely move it, gradients and vignetting show up in it. */
private class BackgroundGrid(
    val cell: Int,
    val columns: Int,
    val rows: Int,
    val values: Array<FloatArray>,
    val flat: FloatArray,
    val median: FloatArray,
    val width: Int,
    val height: Int,
    /** The still grid continues its slope out to the frame edge. */
    val extend: Boolean = false,
    /** Distance of the typical sky above the low-percentile background, per channel. */
    val lift: FloatArray = FloatArray(3),
) {
    fun interpolator() = Interpolator()

    private fun weight(position: Float, low: Int, high: Int): Float = when {
        high == low -> 0f
        extend -> (position - low).coerceIn(-0.5f, 1.5f)
        else -> (position - low).coerceIn(0f, 1f)
    }

    private fun lowCell(position: Float, cells: Int): Int = when {
        position < 0f -> 0
        extend && cells > 1 -> position.toInt().coerceIn(0, cells - 2)
        else -> position.toInt().coerceIn(0, cells - 1)
    }

    inner class Interpolator {
        val columnLow = IntArray(width)
        val columnHigh = IntArray(width)
        val columnWeight = FloatArray(width)

        init {
            for (x in 0 until width) {
                val position = (x + 0.5f) / cell - 0.5f
                val low = lowCell(position, columns)
                val high = min(low + 1, columns - 1)
                columnLow[x] = low
                columnHigh[x] = high
                columnWeight[x] = weight(position, low, high)
            }
        }

        private var cachedRow = -1
        private var rowLow = 0
        private var rowHigh = 0
        private var rowWeight = 0f

        fun prepareRow(y: Int) {
            if (y == cachedRow) return
            val position = (y + 0.5f) / cell - 0.5f
            rowLow = lowCell(position, rows)
            rowHigh = min(rowLow + 1, rows - 1)
            rowWeight = weight(position, rowLow, rowHigh)
            cachedRow = y
        }

        fun channel(c: Int, x0: Int, x1: Int, wx: Float): Float {
            val v = values[c]
            val a = rowLow * columns
            val b = rowHigh * columns
            val top = v[a + x0] + (v[a + x1] - v[a + x0]) * wx
            val bottom = v[b + x0] + (v[b + x1] - v[b + x0]) * wx
            return top + (bottom - top) * rowWeight
        }

        fun gain(x0: Int, x1: Int, wx: Float): Float {
            val a = rowLow * columns
            val b = rowHigh * columns
            val top = flat[a + x0] + (flat[a + x1] - flat[a + x0]) * wx
            val bottom = flat[b + x0] + (flat[b + x1] - flat[b + x0]) * wx
            return top + (bottom - top) * rowWeight
        }

        /** Writes the background of the three channels into [out] and returns the vignetting gain. */
        fun at(x: Int, y: Int, out: FloatArray): Float {
            prepareRow(y)
            val x0 = columnLow[x]
            val x1 = columnHigh[x]
            val wx = columnWeight[x]
            val a = rowLow * columns
            val b = rowHigh * columns
            for (c in 0 until 3) {
                val v = values[c]
                val top = v[a + x0] + (v[a + x1] - v[a + x0]) * wx
                val bottom = v[b + x0] + (v[b + x1] - v[b + x0]) * wx
                out[c] = top + (bottom - top) * rowWeight
            }
            val f = flat
            val top = f[a + x0] + (f[a + x1] - f[a + x0]) * wx
            val bottom = f[b + x0] + (f[b + x1] - f[b + x0]) * wx
            return top + (bottom - top) * rowWeight
        }
    }

    /** Subtracts the bilinear background and writes luma. Same result as [Interpolator.at], without a call per pixel. */
    fun flatten(
        red: FloatArray,
        green: FloatArray,
        blue: FloatArray,
        luma: FloatArray,
        y0: Int,
        y1: Int,
        wbR: Float,
        wbB: Float,
    ) {
        val interpolator = interpolator()
        val liftR = lift[0]
        val liftG = lift[1]
        val liftB = lift[2]
        for (y in y0 until y1) {
            interpolator.prepareRow(y)
            var x = 0
            while (x < width) {
                val x1 = interpolator.columnHigh[x]
                val x0 = interpolator.columnLow[x]
                var end = x + 1
                while (end < width && interpolator.columnLow[end] == x0 && interpolator.columnHigh[end] == x1) end += 1
                val bgR0 = interpolator.channel(0, x0, x1, 0f)
                val bgR1 = interpolator.channel(0, x0, x1, 1f)
                val bgG0 = interpolator.channel(1, x0, x1, 0f)
                val bgG1 = interpolator.channel(1, x0, x1, 1f)
                val bgB0 = interpolator.channel(2, x0, x1, 0f)
                val bgB1 = interpolator.channel(2, x0, x1, 1f)
                val flat0 = interpolator.gain(x0, x1, 0f)
                val flat1 = interpolator.gain(x0, x1, 1f)
                for (px in x until end) {
                    val w = interpolator.columnWeight[px]
                    val bgR = bgR0 + (bgR1 - bgR0) * w
                    val bgG = bgG0 + (bgG1 - bgG0) * w
                    val bgB = bgB0 + (bgB1 - bgB0) * w
                    val flat = flat0 + (flat1 - flat0) * w
                    val i = y * width + px
                    // The gain turns about the sky level, so darker corners do not come out brighter.
                    val r = (red[i] - bgR - liftR) * flat + liftR
                    val g = (green[i] - bgG - liftG) * flat + liftG
                    val b = (blue[i] - bgB - liftB) * flat + liftB
                    red[i] = r
                    green[i] = g
                    blue[i] = b
                    luma[i] = 0.25f * r * wbR + 0.5f * g + 0.25f * b * wbB
                }
                x = end
            }
        }
    }

    companion object {
        fun measure(planes: Array<FloatArray>, width: Int, height: Int, still: Boolean = false): BackgroundGrid {
            val cell = max(8, min(width, height) / 24)
            val columns = (width + cell - 1) / cell
            val rows = (height + cell - 1) / cell
            val values = Array(3) { FloatArray(columns * rows) }
            // The still samples each cell more densely, which keeps noise out of the background.
            val taps = if (still) 16 else 8
            val stepX = max(1, cell / taps)
            val stepY = max(1, cell / taps)
            val gather = FloatArray(taps * taps + taps)
            val lift = FloatArray(3)
            val lifts = FloatArray(if (still) columns * rows else 0)
            for (channel in 0 until 3) {
                val plane = planes[channel]
                for (row in 0 until rows) {
                    for (column in 0 until columns) {
                        var count = 0
                        var y = row * cell
                        val yEnd = min(height, y + cell)
                        while (y < yEnd && count < gather.size) {
                            var x = column * cell
                            val xEnd = min(width, x + cell)
                            while (x < xEnd && count < gather.size) {
                                gather[count++] = plane[y * width + x]
                                x += stepX
                            }
                            y += stepY
                        }
                        java.util.Arrays.sort(gather, 0, count)
                        // Stars sit in the bright tail. The background is the median of the dimmer samples.
                        val kept = (count * 0.70f).toInt().coerceIn(1, count)
                        values[channel][row * columns + column] = gather[kept / 2]
                        if (still) lifts[row * columns + column] = gather[count / 2] - gather[kept / 2]
                    }
                }
                if (still) {
                    lifts.sort()
                    lift[channel] = lifts[lifts.size / 2]
                    // A compact cluster lifts its own cells. Holding that bump keeps the light
                    // between those stars from being subtracted into a dark patch.
                    holdGridBumps(values[channel], columns, rows)
                    smoothGridKeepingSlope(values[channel], columns, rows)
                } else {
                    smoothGrid(values[channel], columns, rows)
                }
            }
            val median = FloatArray(3)
            for (channel in 0 until 3) {
                val sorted = values[channel].copyOf().also { it.sort() }
                median[channel] = sorted[sorted.size / 2]
            }
            val lumaMedian = 0.25f * median[0] + 0.5f * median[1] + 0.25f * median[2]
            val flat = FloatArray(columns * rows) { index ->
                val local = 0.25f * values[0][index] + 0.5f * values[1][index] + 0.25f * values[2][index]
                if (local > 1f && lumaMedian > 1f) {
                    // Partial flatten: lens falloff is reduced, a real sky gradient is left visible.
                    val raw = (lumaMedian / local).coerceIn(0.65f, 3.2f)
                    1f + (raw - 1f) * 0.55f
                } else {
                    1f
                }
            }
            return BackgroundGrid(cell, columns, rows, values, flat, median, width, height, still, lift)
        }

        /**
         * A cell that sits well above the cells around it is a star cluster, not the sky.
         * The sky beside the cluster is the background used there.
         */
        private fun holdGridBumps(grid: FloatArray, columns: Int, rows: Int) {
            if (columns < 5 || rows < 5) return
            val source = grid.copyOf()
            val sample = FloatArray(49)
            for (row in 0 until rows) {
                for (column in 0 until columns) {
                    var n = 0
                    for (dy in -3..3) {
                        for (dx in -3..3) {
                            if (dx == 0 && dy == 0) continue
                            val yy = row + dy
                            val xx = column + dx
                            if (yy !in 0 until rows || xx !in 0 until columns) continue
                            sample[n++] = source[yy * columns + xx]
                        }
                    }
                    if (n < 8) continue
                    java.util.Arrays.sort(sample, 0, n)
                    val around = sample[n / 2]
                    val cap = around + max(0.35f, 0.03f * kotlin.math.abs(around))
                    val i = row * columns + column
                    if (grid[i] > cap) grid[i] = cap
                }
            }
        }

        /**
         * The same 3x3 average, with cells past the border continued along the local slope.
         * Averaging only the inner neighbours raised the border background and left a dark rim.
         */
        private fun smoothGridKeepingSlope(grid: FloatArray, columns: Int, rows: Int) {
            if (columns < 3 || rows < 3) return smoothGrid(grid, columns, rows)
            val source = grid.copyOf()
            fun along(i: Int, n: Int, at: (Int) -> Float): Float = when {
                i < 0 -> 2f * at(0) - at(1)
                i >= n -> 2f * at(n - 1) - at(n - 2)
                else -> at(i)
            }
            fun cellAt(row: Int, column: Int): Float =
                along(row, rows) { r -> along(column, columns) { c -> source[r * columns + c] } }
            for (row in 0 until rows) {
                for (column in 0 until columns) {
                    var sum = 0f
                    for (dy in -1..1) for (dx in -1..1) sum += cellAt(row + dy, column + dx)
                    grid[row * columns + column] = sum / 9f
                }
            }
        }

        private fun smoothGrid(grid: FloatArray, columns: Int, rows: Int) {
            val source = grid.copyOf()
            for (row in 0 until rows) {
                for (column in 0 until columns) {
                    var sum = 0f
                    var weight = 0
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            val yy = row + dy
                            val xx = column + dx
                            if (yy in 0 until rows && xx in 0 until columns) {
                                sum += source[yy * columns + xx]
                                weight += 1
                            }
                        }
                    }
                    grid[row * columns + column] = sum / weight
                }
            }
        }
    }
}

/**
 * Blurs red-green and blue-green on a half-size copy, then writes the smooth colour back only in empty sky.
 * Brightness stays on the original luma, so star cores keep their colour and sharpness.
 * Uses the two half-size scratch planes already held by the grade workspace.
 */
private fun blurSkyColourDifferences(
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
    luma: FloatArray,
    raw: FloatArray,
    wide: FloatArray,
    width: Int,
    height: Int,
    sigma: Float,
    skyEdge: Float,
    workspace: AstroGradeWorkspace?,
) {
    val factor = CHROMA_FACTOR
    val sw = (width + factor - 1) / factor
    val sh = (height + factor - 1) / factor
    if (sw < 3 || sh < 3) return
    val needed = sw * sh
    val rgSmall = workspace?.blurSmall?.takeIf { it.size >= needed } ?: FloatArray(needed)
    val bgSmall = workspace?.blurScratch?.takeIf { it.size >= needed } ?: FloatArray(needed)
    parallelRows(sh) { y0, y1 ->
        for (sy in y0 until y1) {
            val yStart = sy * factor
            val yEnd = min(height, yStart + factor)
            for (sx in 0 until sw) {
                val xStart = sx * factor
                val xEnd = min(width, xStart + factor)
                var rg = 0f
                var bg = 0f
                var n = 0
                for (y in yStart until yEnd) {
                    val row = y * width
                    for (x in xStart until xEnd) {
                        val i = row + x
                        rg += red[i] - green[i]
                        bg += blue[i] - green[i]
                        n += 1
                    }
                }
                val index = sy * sw + sx
                rgSmall[index] = rg / n
                bgSmall[index] = bg / n
            }
        }
    }
    val smallScratch = FloatArray(needed)
    repeat(CHROMA_PASSES) { boxBlur(rgSmall, smallScratch, sw, sh) }
    repeat(CHROMA_PASSES) { boxBlur(bgSmall, smallScratch, sw, sh) }
    val inverse = 1f / factor
    val inverseSigma = 1f / max(sigma, 0.25f)
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val fy = ((y + 0.5f) * inverse - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0i = fy.toInt()
            val y1i = min(sh - 1, y0i + 1)
            val ty = fy - y0i
            val row = y * width
            for (x in 0 until width) {
                val i = row + x
                val peak = (raw[i] - wide[i]) * inverseSigma
                val held = (luma[i] - wide[i]) * inverseSigma
                // A one-pixel colour spike is bright raw, but weak after the 3x3 blur. Treat it as sky.
                val isolatedSpike = peak > 2.5f && held < peak * 0.45f
                val skyMix = if (isolatedSpike) 1f else skyMixFromStar(raw[i], luma[i], wide[i], inverseSigma, skyEdge)
                if (skyMix <= 0f) continue
                val fx = ((x + 0.5f) * inverse - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0i = fx.toInt()
                val x1i = min(sw - 1, x0i + 1)
                val tx = fx - x0i
                val rg = bilerp(rgSmall, sw, x0i, x1i, y0i, y1i, tx, ty)
                val bg = bilerp(bgSmall, sw, x0i, x1i, y0i, y1i, tx, ty)
                val yLuma = 0.25f * red[i] + 0.5f * green[i] + 0.25f * blue[i]
                val gBlur = yLuma - 0.25f * rg - 0.25f * bg
                val rBlur = gBlur + rg
                val bBlur = gBlur + bg
                red[i] += (rBlur - red[i]) * skyMix
                green[i] += (gBlur - green[i]) * skyMix
                blue[i] += (bBlur - blue[i]) * skyMix
            }
        }
    }
    // Colour blur keeps the original brightness, so a one-pixel spike can stay bright.
    // Replace those isolated spikes with the neighbour colour. Star cores keep their support.
    calmIsolatedColourSpikes(red, green, blue, luma, raw, wide, width, height, inverseSigma)
}

/**
 * Small 3×3 chroma average in empty sky. Brightness stays put, and a star or its halo is left alone.
 * Row buffers keep the original neighbour colour after earlier rows have already been rewritten.
 */
private fun calmSkyChroma3x3(
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
    luma: FloatArray,
    raw: FloatArray,
    wide: FloatArray,
    width: Int,
    height: Int,
    sigma: Float,
    skyEdge: Float,
) {
    if (width < 3 || height < 3) return
    val inverseSigma = 1f / max(sigma, 0.25f)
    val rgPrev = FloatArray(width)
    val rgCurr = FloatArray(width)
    val rgNext = FloatArray(width)
    val bgPrev = FloatArray(width)
    val bgCurr = FloatArray(width)
    val bgNext = FloatArray(width)
    val skyPrev = FloatArray(width)
    val skyCurr = FloatArray(width)
    val skyNext = FloatArray(width)
    fun fill(y: Int, rg: FloatArray, bg: FloatArray, sky: FloatArray) {
        val row = y * width
        for (x in 0 until width) {
            val i = row + x
            rg[x] = red[i] - green[i]
            bg[x] = blue[i] - green[i]
            sky[x] = skyMixFromStar(raw[i], luma[i], wide[i], inverseSigma, skyEdge)
        }
    }
    fill(0, rgCurr, bgCurr, skyCurr)
    fill(min(1, height - 1), rgNext, bgNext, skyNext)
    System.arraycopy(rgCurr, 0, rgPrev, 0, width)
    System.arraycopy(bgCurr, 0, bgPrev, 0, width)
    System.arraycopy(skyCurr, 0, skyPrev, 0, width)
    for (y in 0 until height) {
        if (y + 1 < height) fill(y + 1, rgNext, bgNext, skyNext)
        else {
            System.arraycopy(rgCurr, 0, rgNext, 0, width)
            System.arraycopy(bgCurr, 0, bgNext, 0, width)
            System.arraycopy(skyCurr, 0, skyNext, 0, width)
        }
        val row = y * width
        for (x in 0 until width) {
            val mix = skyCurr[x]
            if (mix < 0.62f) continue
            var rg = 0f
            var bg = 0f
            var n = 0
            for (dy in -1..1) {
                val skyRow = if (dy < 0) skyPrev else if (dy > 0) skyNext else skyCurr
                val rgRow = if (dy < 0) rgPrev else if (dy > 0) rgNext else rgCurr
                val bgRow = if (dy < 0) bgPrev else if (dy > 0) bgNext else bgCurr
                for (dx in -1..1) {
                    val xx = (x + dx).coerceIn(0, width - 1)
                    if (skyRow[xx] < 0.45f) continue
                    rg += rgRow[xx]
                    bg += bgRow[xx]
                    n += 1
                }
            }
            if (n < 4) continue
            rg /= n.toFloat()
            bg /= n.toFloat()
            val i = row + x
            val yLuma = 0.25f * red[i] + 0.5f * green[i] + 0.25f * blue[i]
            val gCalm = yLuma - 0.25f * rg - 0.25f * bg
            val rCalm = gCalm + rg
            val bCalm = gCalm + bg
            red[i] += (rCalm - red[i]) * mix
            green[i] += (gCalm - green[i]) * mix
            blue[i] += (bCalm - blue[i]) * mix
        }
        System.arraycopy(rgCurr, 0, rgPrev, 0, width)
        System.arraycopy(bgCurr, 0, bgPrev, 0, width)
        System.arraycopy(skyCurr, 0, skyPrev, 0, width)
        System.arraycopy(rgNext, 0, rgCurr, 0, width)
        System.arraycopy(bgNext, 0, bgCurr, 0, width)
        System.arraycopy(skyNext, 0, skyCurr, 0, width)
    }
}

private fun calmIsolatedColourSpikes(
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
    luma: FloatArray,
    raw: FloatArray,
    wide: FloatArray,
    width: Int,
    height: Int,
    inverseSigma: Float,
) {
    if (width < 3 || height < 3) return
    var capacity = 1024
    var indexes = IntArray(capacity)
    var reds = FloatArray(capacity)
    var greens = FloatArray(capacity)
    var blues = FloatArray(capacity)
    var count = 0
    for (y in 1 until height - 1) {
        for (x in 1 until width - 1) {
            val i = y * width + x
            val peak = (raw[i] - wide[i]) * inverseSigma
            val held = (luma[i] - wide[i]) * inverseSigma
            if (peak <= 2.5f || held >= peak * 0.45f) continue
            var r = 0f
            var g = 0f
            var b = 0f
            var n = 0
            for (dy in -1..1) {
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val j = (y + dy) * width + (x + dx)
                    r += red[j]
                    g += green[j]
                    b += blue[j]
                    n += 1
                }
            }
            if (count == capacity) {
                capacity *= 2
                indexes = indexes.copyOf(capacity)
                reds = reds.copyOf(capacity)
                greens = greens.copyOf(capacity)
                blues = blues.copyOf(capacity)
            }
            indexes[count] = i
            reds[count] = r / n
            greens[count] = g / n
            blues[count] = b / n
            count += 1
        }
    }
    for (n in 0 until count) {
        val i = indexes[n]
        red[i] = reds[n]
        green[i] = greens[n]
        blue[i] = blues[n]
    }
}

private fun bilerp(
    plane: FloatArray,
    width: Int,
    x0: Int,
    x1: Int,
    y0: Int,
    y1: Int,
    tx: Float,
    ty: Float,
): Float {
    val top = plane[y0 * width + x0] * (1f - tx) + plane[y0 * width + x1] * tx
    val bottom = plane[y1 * width + x0] * (1f - tx) + plane[y1 * width + x1] * tx
    return top * (1f - ty) + bottom * ty
}

/**
 * Wide blur at low cost: average [factor] x [factor] blocks, blur the small image, then interpolate back.
 * Overwrites [plane]. The result is as smooth as many full-size passes for a fraction of the work.
 */
private fun blurScaled(
    plane: FloatArray,
    width: Int,
    height: Int,
    factor: Int,
    passes: Int,
    fullScratch: FloatArray,
    workspace: AstroGradeWorkspace?,
    glowLimit: Float = 0f,
    glowSource: FloatArray? = null,
    glowFloor: Float = 0f,
    support: FloatArray? = null,
    sigma: Float = 1f,
) {
    // A factor of 1 is a full-size box blur. Copying the plane into another 12 MB buffer does not change the result.
    if (factor <= 1) {
        val scratch = if (fullScratch.size >= plane.size) fullScratch else FloatArray(plane.size)
        repeat(passes) { boxBlur(plane, scratch, width, height) }
        return
    }
    val sw = (width + factor - 1) / factor
    val sh = (height + factor - 1) / factor
    if (sw < 3 || sh < 3) {
        val scratch = if (fullScratch.size >= plane.size) fullScratch else FloatArray(plane.size)
        repeat(passes) { boxBlur(plane, scratch, width, height) }
        return
    }
    val needed = sw * sh
    val small = workspace?.blurSmall?.takeIf { it.size >= needed } ?: FloatArray(needed)
    parallelRows(sh) { y0, y1 ->
        for (sy in y0 until y1) {
            val yStart = sy * factor
            val yEnd = min(height, yStart + factor)
            for (sx in 0 until sw) {
                val xStart = sx * factor
                val xEnd = min(width, xStart + factor)
                var sum = 0f
                for (y in yStart until yEnd) {
                    val row = y * width
                    for (x in xStart until xEnd) sum += plane[row + x]
                }
                small[sy * sw + sx] = sum / ((yEnd - yStart) * (xEnd - xStart))
            }
        }
    }
    val scratch = workspace?.blurScratch?.takeIf { it.size >= needed } ?: FloatArray(needed)
    if (glowSource != null) {
        var stars = IntArray(256)
        var n = 0
        var last = -1
        for (i in 0 until width * height) {
            if (glowSource[i] < glowFloor) continue
            val block = (i / width / factor) * sw + (i % width) / factor
            if (block == last) continue
            last = block
            if (n == stars.size) stars = stars.copyOf(n * 2)
            stars[n++] = block
        }
        java.util.Arrays.sort(stars, 0, n)
        var m = 0
        for (k in 0 until n) if (m == 0 || stars[k] != stars[m - 1]) stars[m++] = stars[k]
        // A frame covered in bright blocks is cloud or daylight, and keeps its plain blur.
        if (m <= needed / 100) {
            val reach = max(2, GLOW_REACH / factor)
            holdCompactGlow(small, scratch, sw, sh, reach, glowLimit, stars.copyOf(m))
            if (support != null) calmGlowGrain(support, glowSource, width, height, factor, sw, reach, stars.copyOf(m), sigma, glowFloor)
        }
    }
    repeat(passes) { boxBlur(small, scratch, sw, sh) }
    val inverse = 1f / factor
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val fy = ((y + 0.5f) * inverse - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0i = fy.toInt()
            val y1i = min(sh - 1, y0i + 1)
            val ty = fy - y0i
            val row = y * width
            for (x in 0 until width) {
                val fx = ((x + 0.5f) * inverse - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0i = fx.toInt()
                val x1i = min(sw - 1, x0i + 1)
                val tx = fx - x0i
                val top = small[y0i * sw + x0i] * (1f - tx) + small[y0i * sw + x1i] * tx
                val bottom = small[y1i * sw + x0i] * (1f - tx) + small[y1i * sw + x1i] * tx
                plane[row + x] = top * (1f - ty) + bottom * ty
            }
        }
    }
}

/**
 * Holds the blocks around each bright star near the sky outside that area, so the star's faint
 * light does not blur into a wide glow. [stars] lists blocks that hold a star. The reference is
 * the median of eight blocks [reach] away, which follows clouds and other broad light.
 */
private fun holdCompactGlow(small: FloatArray, scratch: FloatArray, sw: Int, sh: Int, reach: Int, limit: Float, stars: IntArray) {
    if (sw <= 2 * reach || sh <= 2 * reach || stars.isEmpty()) return
    System.arraycopy(small, 0, scratch, 0, sw * sh)
    val diagonal = (reach * 0.7f + 0.5f).toInt()
    val dx = intArrayOf(-reach, reach, 0, 0, -diagonal, diagonal, -diagonal, diagonal)
    val dy = intArrayOf(0, 0, -reach, reach, -diagonal, -diagonal, diagonal, diagonal)
    val ring = FloatArray(8)
    for (at in stars) {
        val cx = at % sw
        val cy = at / sw
        for (k in 0 until 8) ring[k] = scratch[(cy + dy[k]).coerceIn(0, sh - 1) * sw + (cx + dx[k]).coerceIn(0, sw - 1)]
        ring.sort()
        val cap = 0.5f * (ring[3] + ring[4]) + limit
        for (y in max(0, cy - reach)..min(sh - 1, cy + reach)) {
            for (x in max(0, cx - reach)..min(sw - 1, cx + reach)) {
                val ox = x - cx
                val oy = y - cy
                if (ox * ox + oy * oy >= reach * reach) continue
                val i = y * sw + x
                if (small[i] > cap) small[i] = cap
            }
        }
    }
}

/**
 * Takes a bright star's glow out of the 3x3 copy around it. Left in, that glow lifted ordinary
 * grain into speckles once the glow itself was removed from the sky. The core keeps its support.
 */
private fun calmGlowGrain(
    support: FloatArray, source: FloatArray, width: Int, height: Int, factor: Int, sw: Int, reach: Int,
    stars: IntArray, sigma: Float, floor: Float,
) {
    val radius = reach * factor
    val sh = (height + factor - 1) / factor
    val done = BooleanArray(sw * sh)
    val clear = 2f * sigma
    val ring = FloatArray(8)
    val glow = FloatArray(radius)
    val count = IntArray(radius)
    val diagonal = (radius * 0.7f).toInt()
    val dx = intArrayOf(-radius, radius, 0, 0, -diagonal, diagonal, -diagonal, diagonal)
    val dy = intArrayOf(0, 0, -radius, radius, -diagonal, -diagonal, diagonal, diagonal)
    for (at in stars) {
        val bx = at % sw
        val by = at / sw
        if (done[at]) continue
        // One window per star.
        for (y in max(0, by - 2)..min(sh - 1, by + 2)) for (x in max(0, bx - 2)..min(sw - 1, bx + 2)) done[y * sw + x] = true
        var cx = bx * factor
        var cy = by * factor
        for (y in max(0, by * factor - 2 * factor) until min(height, (by + 3) * factor)) {
            for (x in max(0, bx * factor - 2 * factor) until min(width, (bx + 3) * factor)) {
                if (source[y * width + x] > source[cy * width + cx]) { cx = x; cy = y }
            }
        }
        for (k in 0 until 8) ring[k] = support[(cy + dy[k]).coerceIn(0, height - 1) * width + (cx + dx[k]).coerceIn(0, width - 1)]
        ring.sort()
        val base = 0.5f * (ring[3] + ring[4])
        // Glow shared by a whole ring around the star. A separate star covers only part of a ring.
        java.util.Arrays.fill(glow, 0f)
        java.util.Arrays.fill(count, 0)
        for (y in max(0, cy - radius)..min(height - 1, cy + radius)) {
            for (x in max(0, cx - radius)..min(width - 1, cx + radius)) {
                val r = kotlin.math.sqrt(((x - cx) * (x - cx) + (y - cy) * (y - cy)).toFloat()).toInt()
                if (r >= radius) continue
                glow[r] += min(support[y * width + x] - base, clear)
                count[r]++
            }
        }
        for (r in 0 until radius) glow[r] = if (count[r] > 0) max(0f, glow[r] / count[r]) else 0f
        for (y in max(0, cy - radius)..min(height - 1, cy + radius)) {
            for (x in max(0, cx - radius)..min(width - 1, cx + radius)) {
                val d2 = (x - cx) * (x - cx) + (y - cy) * (y - cy)
                if (d2 >= radius * radius || d2 <= 16) continue
                val i = y * width + x
                if (source[i] < floor) support[i] -= glow[kotlin.math.sqrt(d2.toFloat()).toInt()]
            }
        }
    }
}

/** Radius-1 box blur in place with clamped edges. */
private fun boxBlur(plane: FloatArray, scratch: FloatArray, width: Int, height: Int) {
    val third = 1f / 3f
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * width
            for (x in 0 until width) {
                val left = plane[row + if (x > 0) x - 1 else x]
                val right = plane[row + if (x + 1 < width) x + 1 else x]
                scratch[row + x] = (left + plane[row + x] + right) * third
            }
        }
    }
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val up = (if (y > 0) y - 1 else y) * width
            val down = (if (y + 1 < height) y + 1 else y) * width
            val row = y * width
            for (x in 0 until width) {
                plane[row + x] = (scratch[up + x] + scratch[row + x] + scratch[down + x]) * third
            }
        }
    }
}

/** Runs [body] over row ranges on the common pool. Small images run inline. */
fun parallelRows(height: Int, body: (Int, Int) -> Unit) {
    parallelRows(height, 4, body)
}

/** [workers] is capped by the phone. The video grade stays on the default four so capture still has room. */
fun parallelRows(height: Int, workers: Int, body: (Int, Int) -> Unit) {
    if (height < 64) {
        body(0, height)
        return
    }
    val chunks = max(2, min(workers, Runtime.getRuntime().availableProcessors()))
    val per = (height + chunks - 1) / chunks
    IntStream.range(0, chunks).parallel().forEach { chunk ->
        val start = chunk * per
        val end = min(height, start + per)
        if (start < end) body(start, end)
    }
}

/** Coarse background map used by both the CPU grade and the GPU grade. */
class GradeGrid(
    val cell: Int,
    val columns: Int,
    val rows: Int,
    val values: Array<FloatArray>,
    val flat: FloatArray,
    val median: FloatArray,
)

fun measureGradeGrid(red: FloatArray, green: FloatArray, blue: FloatArray, width: Int, height: Int): GradeGrid {
    val grid = BackgroundGrid.measure(arrayOf(red, green, blue), width, height)
    return GradeGrid(grid.cell, grid.columns, grid.rows, grid.values, grid.flat, grid.median)
}

fun gradeNoiseSigma(luma: FloatArray, width: Int, height: Int): Float = noiseSigma(luma, width, height)

fun gradeStarBalance(
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
    luma: FloatArray,
    width: Int,
    height: Int,
    sigma: Float,
    skyR: Float,
    skyB: Float,
): Pair<Float, Float> = starBalance(red, green, blue, luma, width, height, sigma, skyR, skyB)

fun crispTonePositive(): FloatArray = VIDEO_TONE_POSITIVE

fun crispToneNegative(): FloatArray = VIDEO_TONE_NEGATIVE

const val CRISP_TONE_STEPS = TONE_STEPS
const val CRISP_SKY_EDGE = 3.2f
const val CRISP_SATURATION = SATURATION
val CRISP_SKY_TINT_R = SKY_TINT_R
val CRISP_SKY_TINT_G = SKY_TINT_G
val CRISP_SKY_TINT_B = SKY_TINT_B
