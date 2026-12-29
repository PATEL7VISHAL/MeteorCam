package com.meteorcam.session.stack

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

class SkyTurnAndVideoTest {
    @Test
    fun bilinearResampleMatchesTheReferenceLoop() {
        val w = 96
        val h = 80
        val rnd = Random(1)
        val samples = ShortArray(w * h) { (100 + rnd.nextInt(40000)).toShort() }
        val dark = ShortArray(w * h) { (1000 + rnd.nextInt(200)).toShort() }
        val mask = HotMask(w * h)
        repeat(60) { mask.set(rnd.nextInt(w * h)) }
        for (useDark in listOf(false, true)) for (angle in listOf(0.01f, -0.2f)) {
            val mean = FloatArray(w * h) { 50f }
            val count = ShortArray(w * h) { 3 }
            val expect = mean.copyOf()
            val expectCount = count.copyOf()
            val d = if (useDark) dark else null
            BilinearAccumulate.add(samples, d, if (useDark) mask.bits else null, mean, count, w, h, 0, h, -7.3f, 5.1f, angle)
            val cx = (w - 1) * 0.5f
            val cy = (h - 1) * 0.5f
            val c = cos(angle)
            val s = sin(angle)
            fun origin(v: Float, p: Int): Int {
                var o = floor(v).toInt()
                if ((o and 1) != p) o -= 1
                if (v >= o + 2) o += 2
                return o
            }
            fun value(i: Int) = (samples[i].toInt() and 0xFFFF) - if (d == null) 0f else (d[i].toInt() and 0xFFFF) * 0.0625f
            for (y in 0 until h) {
                var sx = c * (0f - cx) - s * (y - cy) + cx + -7.3f
                var sy = s * (0f - cx) + c * (y - cy) + cy + 5.1f
                for (x in 0 until w) {
                    val x0 = origin(sx, x and 1)
                    val y0 = origin(sy, y and 1)
                    val tx = ((sx - x0) * 0.5f).coerceIn(0f, 1f)
                    val ty = ((sy - y0) * 0.5f).coerceIn(0f, 1f)
                    sx += c
                    sy += s
                    if (x0 < 0 || y0 < 0 || x0 > w - 3 || y0 > h - 3) continue
                    val i = y0 * w + x0
                    val j = i + 2 * w
                    if (useDark && (mask[i] || mask[i + 2] || mask[j] || mask[j + 2])) continue
                    val top = value(i) * (1f - tx) + value(i + 2) * tx
                    val bottom = value(j) * (1f - tx) + value(j + 2) * tx
                    val k = y * w + x
                    expect[k] = 50f + (top * (1f - ty) + bottom * ty - 50f) / 4f
                    expectCount[k] = 4
                }
            }
            assertArrayEquals(expectCount, count)
            assertArrayEquals(expect, mean, 0f)
        }
    }

    @Test
    fun nearestRunsMatchAPerPixelResample() {
        val w = 400
        val h = 300
        val rnd = Random(2)
        val samples = ShortArray(w * h) { rnd.nextInt(1000).toShort() }
        for (angle in listOf(0.004f, -0.03f, 0.12f)) {
            val mean = FloatArray(w * h)
            val count = ShortArray(w * h)
            NearestAccumulate.add(samples, null, null, mean, count, w, h, 0, h, 3.3f, -2.6f, angle)
            val c = cos(angle.toDouble())
            val s = sin(angle.toDouble())
            val cx = (w - 1) / 2.0
            val cy = (h - 1) / 2.0
            var off = 0
            for (y in 0 until h) for (x in 0 until w) {
                val sx = x + 2 * ((c * (x - cx) - s * (y - cy) + cx + 3.3f - x) / 2).roundToInt()
                val sy = y + 2 * ((s * (x - cx) + c * (y - cy) + cy - 2.6f - y) / 2).roundToInt()
                val inside = sx in 0 until w && sy in 0 until h
                val k = y * w + x
                if ((count[k].toInt() == 1) != inside || (inside && mean[k] != samples[sy * w + sx].toFloat())) off++
            }
            assertEquals("angle $angle", 0, off)
        }
    }

    @Test
    fun aLongShortShutterTurnKeepsEdgeStarsSharp() {
        val w = 1280
        val h = 960
        val radius = hypot(w / 2f, h / 2f)
        val points = listOf(100f to 90f, 1150f to 120f, 130f to 850f, 1120f to 820f, 640f to 470f, 400f to 300f, 900f to 640f)
        val stack = RunningStack(w, h, nearestTurn = true)
        val cx = (w - 1) / 2f
        val cy = (h - 1) / 2f
        for (k in 0..60) {
            val a = 16f / radius * k / 60
            val frame = ShortArray(w * h) { 20 }
            val stars = points.map { (x, y) ->
                val nx = cos(a) * (x - cx) - sin(a) * (y - cy) + cx
                val ny = sin(a) * (x - cx) + cos(a) * (y - cy) + cy
                for (yy in ny.toInt() - 4..ny.toInt() + 4) for (xx in nx.toInt() - 4..nx.toInt() + 4) {
                    val d2 = (xx - nx) * (xx - nx) + (yy - ny) * (yy - ny)
                    frame[yy * w + xx] = (20 + 800 * exp(-d2 / 4.5f)).toInt().toShort()
                }
                Star(nx, ny, 500)
            }
            stack.add(frame, null, true, stars)
        }
        for ((x, y) in points) {
            val peak = stack.mean[y.toInt() * w + x.toInt()] - 20
            assertTrue("star at $x,$y kept $peak", peak > 600f)
        }
        stack.releaseWorkingBuffers()
    }

    @Test
    fun turnSmoothingRejectsJitterAndFollowsARealMove() {
        val rnd = Random(4)
        val smoother = SkyTurnSmoother()
        var rawErr = 0.0
        var smoothErr = 0.0
        for (t in 0 until 200) {
            val truth = 0.08f * t
            val glitch = if (t > 20 && t % 7 == 0) -1.5f else 0f
            val m = truth + (rnd.nextGaussian() * 0.4).toFloat() + glitch
            val out = smoother.add(t, m)
            if (t > 40) {
                rawErr += abs(m - truth)
                smoothErr += abs(out - truth)
            }
        }
        assertTrue("smoothed $smoothErr raw $rawErr", smoothErr < rawErr * 0.6)
        // A small bump is followed within a few frames, a large one within two.
        var out = 0f
        for (t in 200 until 206) out = smoother.add(t, 0.08f * t + 2.5f)
        assertEquals(0.08f * 205 + 2.5f, out, 0.5f)
        smoother.add(206, 40f)
        assertEquals(40f, smoother.add(207, 40f), 0.01f)
    }

    @Test
    fun yuvWriterMatchesPerPixelSampling() {
        val sw = 37
        val sh = 22
        val rnd = Random(3)
        val src = IntArray(sw * sh) { rnd.nextInt() or (0xFF shl 24) }
        for (turn in listOf(0, 90, 180, 270)) for (shrink in listOf(0, 4)) for (interleaved in listOf(false, true)) {
            val side = turn == 90 || turn == 270
            val uw = if (side) sh else sw
            val uh = if (side) sw else sh
            val w = (uw - uw % 2) - shrink
            val h = (uh - uh % 2) - shrink
            fun px(x: Int, y: Int): Int {
                val ux = (x.toLong() * uw / w).toInt()
                val uy = (y.toLong() * uh / h).toInt()
                val i = when (turn) {
                    90 -> (sh - 1 - ux) * sw + uy
                    180 -> (sh - 1 - uy) * sw + (sw - 1 - ux)
                    270 -> ux * sw + (sw - 1 - uy)
                    else -> uy * sw + ux
                }
                return src.getOrElse(i) { 0 }
            }
            fun r(p: Int) = p shr 16 and 255
            fun g(p: Int) = p shr 8 and 255
            fun b(p: Int) = p and 255
            fun cb(p: Int) = ((-26 * r(p) - 86 * g(p) + 112 * b(p) + 128) shr 8) + 128
            fun cr(p: Int) = ((112 * r(p) - 102 * g(p) - 10 * b(p) + 128) shr 8) + 128
            val stride = w + 6
            val cp = if (interleaved) 2 else 1
            val ey = ByteArray(stride * h)
            val eu = ByteArray(stride * h / 2)
            val ev = ByteArray(stride * h / 2)
            for (y in 0 until h) for (x in 0 until w) {
                val p = px(x, y)
                ey[y * stride + x] = (((47 * r(p) + 157 * g(p) + 16 * b(p) + 128) shr 8) + 16).toByte()
                if (y % 2 == 0 && x % 2 == 0) {
                    val q = listOf(p, px(x + 1, y), px(x, y + 1), px(x + 1, y + 1))
                    val i = y / 2 * stride + x / 2 * cp
                    eu[i] = ((q.sumOf(::cb) + 2) / 4).toByte()
                    val v = ((q.sumOf(::cr) + 2) / 4).toByte()
                    if (interleaved) eu[i + 1] = v else ev[i] = v
                }
            }
            val oy = ByteArray(ey.size)
            val ou = ByteArray(eu.size)
            val ov = ByteArray(ev.size)
            YuvWriter.write(src, sw, sh, turn, w, h, 0, 5, oy, stride, 1, ou, stride, cp, if (interleaved) null else ov, stride, cp)
            YuvWriter.write(src, sw, sh, turn, w, h, 5, h, oy, stride, 1, ou, stride, cp, if (interleaved) null else ov, stride, cp)
            assertArrayEquals(ey, oy)
            assertArrayEquals(eu, ou)
            assertArrayEquals(ev, ov)
        }
    }

    @Test
    fun sparseWingCompressionMatchesTheFullScan() {
        val w = 300
        val h = 200
        val rnd = Random(6)
        val luma = FloatArray(w * h) { 10f + rnd.nextFloat() * 6f }
        for ((x, y) in listOf(50 to 50, 53 to 52, 1 to 1, 298 to 150, 150 to 199, 200 to 90)) {
            luma[y * w + x] = 200f + x
            if (x > 2) luma[y * w + x - 2] = 40f
        }
        val a = luma.copyOf()
        val b = luma.copyOf()
        val across = FloatArray(w * h)
        val peak = FloatArray(w * h)
        WingLoops.maxAcross(luma, across, w, 4, 0, h)
        WingLoops.maxDown(across, peak, w, h, 4, 0, h)
        WingLoops.compressLive(a, a.copyOf(), a.copyOf(), luma, peak, w, h, 0, h, 12f, 30f, 13f, 0.4f)
        val bright = WingLoops.bright(luma, w, 0, h, 30f, 100)!!
        WingLoops.compressSparse(b, b.copyOf(), b.copyOf(), luma, FloatArray(w * h), bright, w, h, 4, 12f, 30f, 13f, 0.4f)
        assertTrue(!a.contentEquals(luma))
        assertArrayEquals(a, b, 0f)
    }

    private val fw = 640
    private val fh = 480

    private fun sky(rnd: Random, level: Float = 20f) = FloatArray(fw * fh) { level + (rnd.nextGaussian() * 2).toFloat() }

    private fun feed(t: TemporalMean, f: FloatArray): FloatArray {
        val g = f.copyOf()
        t.blend(f.copyOf(), g, f.copyOf())
        return g
    }

    @Test
    fun aFaintStreakIsKeptAndLeavesNoTrail() {
        val rnd = Random(8)
        val t = TemporalMean(6, fw)
        repeat(10) { feed(t, sky(rnd)) }
        assertEquals(0, t.streakFrames)
        val line = (0 until 120).flatMap { k -> (0..2).map { (150 + k / 2 + it) * fw + 200 + k } }
        val f = sky(rnd)
        // Four sigma per pixel, well under the ten sigma per-pixel guard.
        for (i in line) f[i] += 8f
        val out = feed(t, f)
        assertEquals(1, t.streakFrames)
        assertTrue(t.streakNote()!!.contains("11"))
        val kept = line.map { out[it] - 20f }.average()
        assertTrue("kept $kept", kept > 6.0)
        val after = feed(t, sky(rnd))
        val trail = line.map { after[it] - 20f }.average()
        assertTrue("trail $trail", trail < 0.6)
    }

    @Test
    fun blobsStarsAndGlobalChangesAreNotStreaks() {
        val rnd = Random(9)
        val t = TemporalMean(6, fw)
        repeat(6) { feed(t, sky(rnd)) }
        val blob = sky(rnd)
        for (y in 200 until 260) for (x in 300 until 360) blob[y * fw + x] += 10f
        feed(t, blob)
        val stars = sky(rnd)
        repeat(40) {
            val x = 20 + rnd.nextInt(600)
            val y = 20 + rnd.nextInt(440)
            for (k in 0..2) for (j in 0..2) stars[(y + k) * fw + x + j] += 200f
        }
        feed(t, stars)
        feed(t, sky(rnd, 30f))
        assertEquals(0, t.streakFrames)
    }
}
