package com.meteorcam.camera.stack

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES31
import com.meteorcam.session.stack.AstroGradeWorkspace
import com.meteorcam.session.stack.AstroSmoothing
import com.meteorcam.session.stack.compressStarWings
import com.meteorcam.session.stack.CRISP_SATURATION
import com.meteorcam.session.stack.CRISP_SKY_EDGE
import com.meteorcam.session.stack.CRISP_SKY_TINT_B
import com.meteorcam.session.stack.CRISP_SKY_TINT_G
import com.meteorcam.session.stack.CRISP_SKY_TINT_R
import com.meteorcam.session.stack.CRISP_TONE_STEPS
import com.meteorcam.session.stack.GradeGrid
import com.meteorcam.session.stack.crispToneNegative
import com.meteorcam.session.stack.crispTonePositive
import com.meteorcam.session.stack.gradeNoiseSigma
import com.meteorcam.session.stack.gradeStarBalance
import com.meteorcam.session.stack.measureGradeGrid
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Timelapse crisp grade on the GPU. Grid measure, noise, and star balance stay on the CPU,
 * matching [astroGrade]. Flatten, blur, and tone run as the same pixel math on GLES compute.
 */
internal class GpuCrispGrade(
    private val width: Int,
    private val height: Int,
) {
    private val size = width * height
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var ready = false
    private var failed = false
    val available: Boolean get() = ready && !failed

    private var pFlatten = 0
    private var pBlurH = 0
    private var pBlurV = 0
    private var pTone = 0
    private val buffers = IntArray(13)
    private var floatUpload: ByteBuffer? = null

    fun grade(
        red: FloatArray,
        green: FloatArray,
        blue: FloatArray,
        luma: FloatArray,
        smoothing: AstroSmoothing,
        pixels: IntArray,
        reuse: AstroGradeWorkspace? = null,
    ): IntArray? {
        if (failed || width < 2 || height < 2 || pixels.size < size) return null
        return try {
            if (!ensure()) return null
            compressStarWings(red, green, blue, width, height, reuse = reuse, liftSkirt = false)
            val grid = measureGradeGrid(red, green, blue, width, height)
            val wbR = (grid.median[1] / max(grid.median[0], 1f)).coerceIn(0.55f, 2.2f)
            val wbB = (grid.median[1] / max(grid.median[2], 1f)).coerceIn(0.55f, 2.2f)
            upload(BUF_RED, red)
            upload(BUF_GREEN, green)
            upload(BUF_BLUE, blue)
            uploadGrid(grid)
            flatten(grid, wbR, wbB)
            download(BUF_LUMA, luma)
            // Flattened colour is only needed on the CPU for noise and star balance.
            // Writing it back into the caller planes avoids a second full-size RGB copy.
            download(BUF_RED, red)
            download(BUF_GREEN, green)
            download(BUF_BLUE, blue)
            val sigma = gradeNoiseSigma(luma, width, height)
            val stars = gradeStarBalance(red, green, blue, luma, width, height, sigma, wbR, wbB)
            smoothing.blend(sigma, stars.first, stars.second)
            val sigmaUsed = max(smoothing.sigma, 0.25f)
            blur()
            tone(sigmaUsed, smoothing.wbR, smoothing.wbB)
            downloadPixels(pixels)
            pixels
        } catch (error: Throwable) {
            android.util.Log.e("MeteorCam", "GPU crisp grade failed, using the CPU grade", error)
            failed = true
            release()
            null
        }
    }

    /** Opens the EGL context on the grading thread before the first live frame. */
    fun warm(): Boolean {
        if (failed) return false
        return try {
            ensure()
        } catch (_: Throwable) {
            failed = true
            release()
            false
        }
    }

    fun release() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        surface = EGL14.EGL_NO_SURFACE
        ready = false
    }

    private fun ensure(): Boolean {
        if (ready) {
            return EGL14.eglMakeCurrent(display, surface, surface, context)
        }
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return fail("egl display")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return fail("egl init")
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        // GLES 3.1 compute needs an ES3 context. Ask for an ES3 config first, then fall back.
        if (!chooseConfig(display, EGL_OPENGL_ES3_BIT_KHR, configs, num) &&
            !chooseConfig(display, EGL14.EGL_OPENGL_ES2_BIT, configs, num)
        ) {
            return fail("egl config")
        }
        val config = configs[0] ?: return fail("egl config missing")
        surface = EGL14.eglCreatePbufferSurface(
            display,
            config,
            intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE),
            0,
        )
        context = EGL14.eglCreateContext(
            display,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
            0,
        )
        if (surface == EGL14.EGL_NO_SURFACE || context == EGL14.EGL_NO_CONTEXT) return fail("egl context")
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return fail("egl current")
        pFlatten = program(FLATTEN)
        pBlurH = program(BLUR_H)
        pBlurV = program(BLUR_V)
        pTone = program(TONE)
        GLES31.glGenBuffers(buffers.size, buffers, 0)
        alloc(BUF_RED, size * 4)
        alloc(BUF_GREEN, size * 4)
        alloc(BUF_BLUE, size * 4)
        alloc(BUF_LUMA, size * 4)
        alloc(BUF_RAW, size * 4)
        alloc(BUF_SCRATCH, size * 4)
        alloc(BUF_PIX, size * 4)
        alloc(BUF_GRID_R, 1)
        alloc(BUF_GRID_G, 1)
        alloc(BUF_GRID_B, 1)
        alloc(BUF_FLAT, 1)
        uploadFloats(BUF_TONE_POS, crispTonePositive())
        uploadFloats(BUF_TONE_NEG, crispToneNegative())
        ready = true
        android.util.Log.i("MeteorCam", "GPU crisp grade ready ${GLES31.glGetString(GLES31.GL_RENDERER)}")
        return true
    }

    private fun chooseConfig(
        display: EGLDisplay,
        renderable: Int,
        configs: Array<EGLConfig?>,
        num: IntArray,
    ): Boolean {
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, renderable,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_NONE,
        )
        return EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) && num[0] >= 1 && configs[0] != null
    }

    private fun fail(where: String): Boolean {
        android.util.Log.e("MeteorCam", "GPU crisp grade unavailable at $where")
        failed = true
        release()
        return false
    }

    private fun flatten(grid: GradeGrid, wbR: Float, wbB: Float) {
        GLES31.glUseProgram(pFlatten)
        bind(BUF_RED, 0)
        bind(BUF_GREEN, 1)
        bind(BUF_BLUE, 2)
        bind(BUF_LUMA, 3)
        bind(BUF_GRID_R, 4)
        bind(BUF_GRID_G, 5)
        bind(BUF_GRID_B, 6)
        bind(BUF_FLAT, 7)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pFlatten, "uW"), width)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pFlatten, "uH"), height)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pFlatten, "uCell"), grid.cell)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pFlatten, "uCols"), grid.columns)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pFlatten, "uRows"), grid.rows)
        GLES31.glUniform1f(GLES31.glGetUniformLocation(pFlatten, "uWbR"), wbR)
        GLES31.glUniform1f(GLES31.glGetUniformLocation(pFlatten, "uWbB"), wbB)
        dispatch2d(pFlatten)
    }

    private fun blur() {
        GLES31.glBindBuffer(GLES31.GL_COPY_READ_BUFFER, buffers[BUF_LUMA])
        GLES31.glBindBuffer(GLES31.GL_COPY_WRITE_BUFFER, buffers[BUF_RAW])
        GLES31.glCopyBufferSubData(GLES31.GL_COPY_READ_BUFFER, GLES31.GL_COPY_WRITE_BUFFER, 0, 0, size * 4)
        GLES31.glUseProgram(pBlurH)
        bind(BUF_LUMA, 0)
        bind(BUF_SCRATCH, 1)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pBlurH, "uW"), width)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pBlurH, "uH"), height)
        dispatch2d(pBlurH)
        GLES31.glUseProgram(pBlurV)
        bind(BUF_SCRATCH, 0)
        bind(BUF_LUMA, 1)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pBlurV, "uW"), width)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pBlurV, "uH"), height)
        dispatch2d(pBlurV)
    }

    private fun tone(sigma: Float, gainR: Float, gainB: Float) {
        GLES31.glUseProgram(pTone)
        bind(BUF_RED, 0)
        bind(BUF_GREEN, 1)
        bind(BUF_BLUE, 2)
        bind(BUF_LUMA, 3)
        bind(BUF_RAW, 4)
        bind(BUF_PIX, 5)
        bind(BUF_TONE_POS, 6)
        bind(BUF_TONE_NEG, 7)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pTone, "uN"), size)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pTone, "uPosCount"), crispTonePositive().size)
        GLES31.glUniform1i(GLES31.glGetUniformLocation(pTone, "uNegCount"), crispToneNegative().size)
        GLES31.glUniform1f(GLES31.glGetUniformLocation(pTone, "uSigma"), sigma)
        GLES31.glUniform1f(GLES31.glGetUniformLocation(pTone, "uGainR"), gainR)
        GLES31.glUniform1f(GLES31.glGetUniformLocation(pTone, "uGainB"), gainB)
        GLES31.glUniform1f(GLES31.glGetUniformLocation(pTone, "uSteps"), CRISP_TONE_STEPS)
        GLES31.glUniform1f(GLES31.glGetUniformLocation(pTone, "uSkyEdge"), CRISP_SKY_EDGE)
        GLES31.glUniform1f(GLES31.glGetUniformLocation(pTone, "uSat"), CRISP_SATURATION)
        GLES31.glUniform1f(GLES31.glGetUniformLocation(pTone, "uTintR"), CRISP_SKY_TINT_R)
        GLES31.glUniform1f(GLES31.glGetUniformLocation(pTone, "uTintG"), CRISP_SKY_TINT_G)
        GLES31.glUniform1f(GLES31.glGetUniformLocation(pTone, "uTintB"), CRISP_SKY_TINT_B)
        val groups = (size + 63) / 64
        GLES31.glDispatchCompute(groups, 1, 1)
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
        GLES31.glFinish()
    }

    private fun dispatch2d(program: Int) {
        GLES31.glDispatchCompute((width + 15) / 16, (height + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
    }

    private fun uploadGrid(grid: GradeGrid) {
        uploadFloats(BUF_GRID_R, grid.values[0])
        uploadFloats(BUF_GRID_G, grid.values[1])
        uploadFloats(BUF_GRID_B, grid.values[2])
        uploadFloats(BUF_FLAT, grid.flat)
    }

    private fun upload(index: Int, values: FloatArray) = uploadFloats(index, values)

    private fun uploadFloats(index: Int, values: FloatArray) {
        val bytes = values.size * 4
        val buf = floatUpload?.takeIf { it.capacity() >= bytes }
            ?: ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).also { floatUpload = it }
        buf.position(0)
        buf.asFloatBuffer().put(values)
        buf.position(0)
        buf.limit(bytes)
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[index])
        GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, bytes, buf, GLES31.GL_DYNAMIC_COPY)
        buf.limit(buf.capacity())
    }

    private fun download(index: Int, dest: FloatArray) {
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[index])
        val mapped = GLES31.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, dest.size * 4, GLES31.GL_MAP_READ_BIT) as? ByteBuffer
            ?: error("GPU luma or colour read failed")
        mapped.order(ByteOrder.nativeOrder()).asFloatBuffer().get(dest)
        GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
    }

    private fun downloadPixels(dest: IntArray) {
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[BUF_PIX])
        val mapped = GLES31.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, size * 4, GLES31.GL_MAP_READ_BIT) as? ByteBuffer
            ?: error("GPU pixel read failed")
        mapped.order(ByteOrder.nativeOrder()).asIntBuffer().get(dest, 0, size)
        GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
    }

    private fun alloc(index: Int, bytes: Int) {
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[index])
        GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, bytes, null, GLES31.GL_DYNAMIC_COPY)
    }

    private fun bind(index: Int, binding: Int) {
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, binding, buffers[index])
    }

    private fun program(source: String): Int {
        val shader = GLES31.glCreateShader(GLES31.GL_COMPUTE_SHADER)
        GLES31.glShaderSource(shader, source)
        GLES31.glCompileShader(shader)
        val ok = IntArray(1)
        GLES31.glGetShaderiv(shader, GLES31.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES31.glGetShaderInfoLog(shader)
            throw IllegalStateException("GPU shader compile failed: $log")
        }
        val program = GLES31.glCreateProgram()
        GLES31.glAttachShader(program, shader)
        GLES31.glLinkProgram(program)
        GLES31.glGetProgramiv(program, GLES31.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES31.glGetProgramInfoLog(program)
            throw IllegalStateException("GPU program link failed: $log")
        }
        GLES31.glDeleteShader(shader)
        return program
    }

    private companion object {
        const val BUF_RED = 0
        const val BUF_GREEN = 1
        const val BUF_BLUE = 2
        const val BUF_LUMA = 3
        const val BUF_RAW = 4
        const val BUF_SCRATCH = 5
        const val BUF_PIX = 6
        const val BUF_GRID_R = 7
        const val BUF_GRID_G = 8
        const val BUF_GRID_B = 9
        const val BUF_FLAT = 10
        const val BUF_TONE_POS = 11
        const val BUF_TONE_NEG = 12
        const val EGL_OPENGL_ES3_BIT_KHR = 0x40

        const val FLATTEN = """#version 310 es
layout(local_size_x = 16, local_size_y = 16) in;
layout(std430, binding = 0) buffer Red { float red[]; };
layout(std430, binding = 1) buffer Green { float green[]; };
layout(std430, binding = 2) buffer Blue { float blue[]; };
layout(std430, binding = 3) writeonly buffer Luma { float luma[]; };
layout(std430, binding = 4) readonly buffer GridR { float gridR[]; };
layout(std430, binding = 5) readonly buffer GridG { float gridG[]; };
layout(std430, binding = 6) readonly buffer GridB { float gridB[]; };
layout(std430, binding = 7) readonly buffer Flat { float flatv[]; };
uniform int uW;
uniform int uH;
uniform int uCell;
uniform int uCols;
uniform int uRows;
uniform float uWbR;
uniform float uWbB;
float sampleGrid(int channel, int rowLow, int rowHigh, float rowW, int colLow, int colHigh, float colW) {
    float top;
    float bottom;
    if (channel == 0) {
        top = gridR[rowLow * uCols + colLow] + (gridR[rowLow * uCols + colHigh] - gridR[rowLow * uCols + colLow]) * colW;
        bottom = gridR[rowHigh * uCols + colLow] + (gridR[rowHigh * uCols + colHigh] - gridR[rowHigh * uCols + colLow]) * colW;
    } else if (channel == 1) {
        top = gridG[rowLow * uCols + colLow] + (gridG[rowLow * uCols + colHigh] - gridG[rowLow * uCols + colLow]) * colW;
        bottom = gridG[rowHigh * uCols + colLow] + (gridG[rowHigh * uCols + colHigh] - gridG[rowHigh * uCols + colLow]) * colW;
    } else if (channel == 2) {
        top = gridB[rowLow * uCols + colLow] + (gridB[rowLow * uCols + colHigh] - gridB[rowLow * uCols + colLow]) * colW;
        bottom = gridB[rowHigh * uCols + colLow] + (gridB[rowHigh * uCols + colHigh] - gridB[rowHigh * uCols + colLow]) * colW;
    } else {
        top = flatv[rowLow * uCols + colLow] + (flatv[rowLow * uCols + colHigh] - flatv[rowLow * uCols + colLow]) * colW;
        bottom = flatv[rowHigh * uCols + colLow] + (flatv[rowHigh * uCols + colHigh] - flatv[rowHigh * uCols + colLow]) * colW;
    }
    return top + (bottom - top) * rowW;
}
void main() {
    int x = int(gl_GlobalInvocationID.x);
    int y = int(gl_GlobalInvocationID.y);
    if (x >= uW || y >= uH) return;
    float position = (float(y) + 0.5) / float(uCell) - 0.5;
    int rowLow = position < 0.0 ? 0 : min(int(position), uRows - 1);
    int rowHigh = min(rowLow + 1, uRows - 1);
    float rowW = rowHigh == rowLow ? 0.0 : clamp(position - float(rowLow), 0.0, 1.0);
    float px = (float(x) + 0.5) / float(uCell) - 0.5;
    int colLow = px < 0.0 ? 0 : min(int(px), uCols - 1);
    int colHigh = min(colLow + 1, uCols - 1);
    float colW = colHigh == colLow ? 0.0 : clamp(px - float(colLow), 0.0, 1.0);
    int i = y * uW + x;
    float gain = sampleGrid(3, rowLow, rowHigh, rowW, colLow, colHigh, colW);
    float r = (red[i] - sampleGrid(0, rowLow, rowHigh, rowW, colLow, colHigh, colW)) * gain;
    float g = (green[i] - sampleGrid(1, rowLow, rowHigh, rowW, colLow, colHigh, colW)) * gain;
    float b = (blue[i] - sampleGrid(2, rowLow, rowHigh, rowW, colLow, colHigh, colW)) * gain;
    red[i] = r;
    green[i] = g;
    blue[i] = b;
    luma[i] = 0.25 * r * uWbR + 0.5 * g + 0.25 * b * uWbB;
}
"""

        const val BLUR_H = """#version 310 es
layout(local_size_x = 16, local_size_y = 16) in;
layout(std430, binding = 0) readonly buffer Src { float src[]; };
layout(std430, binding = 1) writeonly buffer Dst { float dst[]; };
uniform int uW;
uniform int uH;
void main() {
    int x = int(gl_GlobalInvocationID.x);
    int y = int(gl_GlobalInvocationID.y);
    if (x >= uW || y >= uH) return;
    int row = y * uW;
    float left = src[row + (x > 0 ? x - 1 : x)];
    float right = src[row + (x + 1 < uW ? x + 1 : x)];
    dst[row + x] = (left + src[row + x] + right) / 3.0;
}
"""

        const val BLUR_V = """#version 310 es
layout(local_size_x = 16, local_size_y = 16) in;
layout(std430, binding = 0) readonly buffer Src { float src[]; };
layout(std430, binding = 1) writeonly buffer Dst { float dst[]; };
uniform int uW;
uniform int uH;
void main() {
    int x = int(gl_GlobalInvocationID.x);
    int y = int(gl_GlobalInvocationID.y);
    if (x >= uW || y >= uH) return;
    int up = (y > 0 ? y - 1 : y) * uW;
    int down = (y + 1 < uH ? y + 1 : y) * uW;
    int row = y * uW;
    dst[row + x] = (src[up + x] + src[row + x] + src[down + x]) / 3.0;
}
"""

        const val TONE = """#version 310 es
layout(local_size_x = 64) in;
layout(std430, binding = 0) readonly buffer Red { float red[]; };
layout(std430, binding = 1) readonly buffer Green { float green[]; };
layout(std430, binding = 2) readonly buffer Blue { float blue[]; };
layout(std430, binding = 3) readonly buffer Luma { float luma[]; };
layout(std430, binding = 4) readonly buffer Raw { float raw[]; };
layout(std430, binding = 5) writeonly buffer Pix { uint pix[]; };
layout(std430, binding = 6) readonly buffer TonePos { float tonePos[]; };
layout(std430, binding = 7) readonly buffer ToneNeg { float toneNeg[]; };
uniform int uN;
uniform int uPosCount;
uniform int uNegCount;
uniform float uSigma;
uniform float uGainR;
uniform float uGainB;
uniform float uSteps;
uniform float uSkyEdge;
uniform float uSat;
uniform float uTintR;
uniform float uTintG;
uniform float uTintB;
uint ch(float v) {
    return uint(clamp(v, 0.0, 1.0) * 255.0 + 0.5);
}
void main() {
    int i = int(gl_GlobalInvocationID.x);
    if (i >= uN) return;
    float inverse = 1.0 / uSigma;
    float soft = luma[i] * inverse;
    float peak = raw[i] * inverse;
    float held = luma[i] * inverse;
    float star = peak > 10.0 ? peak : min(peak, max(held, 0.0) * 2.4);
    float skyMix = clamp(1.0 - (star - 0.8) / uSkyEdge, 0.0, 1.0);
    float sharp = raw[i] * inverse;
    float signal = sharp + (soft - sharp) * skyMix;
    float tone;
    if (signal < 0.0) {
        int idx = min(int((-signal) * uSteps), uNegCount - 1);
        tone = toneNeg[idx];
    } else {
        int idx = min(int(signal * uSteps), uPosCount - 1);
        tone = tonePos[idx];
    }
    float r = red[i] * uGainR;
    float g = green[i];
    float b = blue[i] * uGainB;
    float smoothLuma = 0.25 * r + 0.5 * g + 0.25 * b;
    float damp = (1.0 - 0.72 * skyMix) / max(abs(smoothLuma) + 2.0 * uSigma, 1e-3);
    float skyWeight = skyMix * clamp(1.0 - signal / 6.0, 0.0, 1.0);
    float rv = tone * (1.0 + uSat * clamp((r - smoothLuma) * damp, -0.9, 3.0)) * (1.0 + (uTintR - 1.0) * skyWeight);
    float gv = tone * (1.0 + uSat * clamp((g - smoothLuma) * damp, -0.9, 3.0)) * (1.0 + (uTintG - 1.0) * skyWeight);
    float bv = tone * (1.0 + uSat * clamp((b - smoothLuma) * damp, -0.9, 3.0)) * (1.0 + (uTintB - 1.0) * skyWeight);
    pix[i] = 0xFF000000u | (ch(rv) << 16) | (ch(gv) << 8) | ch(bv);
}
"""
    }
}
