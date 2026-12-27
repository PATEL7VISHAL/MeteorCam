package com.meteorcam.camera.finetune

import android.media.Image
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.Closeable
import java.io.File

/**
 * Sequential H.264 decode into a reused ARGB buffer.
 * Retriever seeks and allocates a bitmap per frame, which is slower on a long clip.
 */
internal class FineTuneDecoder private constructor(
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
    val width: Int,
    val height: Int,
    val frameCount: Int,
    val fps: Int,
) : Closeable {
    private val info = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputDone = false
    private var yBytes = ByteArray(0)
    private var uBytes = ByteArray(0)
    private var vBytes = ByteArray(0)

    fun next(pixels: IntArray): Boolean {
        if (outputDone || pixels.size < width * height) return false
        var spins = 0
        while (spins < 400) {
            spins += 1
            feed()
            val index = codec.dequeueOutputBuffer(info, 10_000)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> continue
                index >= 0 -> {
                    val image = codec.getOutputImage(index)
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val ok = image != null && info.size > 0 && copyImage(image, pixels)
                    image?.close()
                    codec.releaseOutputBuffer(index, false)
                    if (eos) outputDone = true
                    if (ok) return true
                    if (eos) return false
                }
            }
        }
        return false
    }

    override fun close() {
        try {
            codec.stop()
        } catch (_: Exception) {
        }
        try {
            codec.release()
        } catch (_: Exception) {
        }
        try {
            extractor.release()
        } catch (_: Exception) {
        }
    }

    private fun feed() {
        if (inputDone) return
        val index = codec.dequeueInputBuffer(0)
        if (index < 0) return
        val buffer = codec.getInputBuffer(index) ?: return
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputDone = true
            return
        }
        codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
        extractor.advance()
    }

    private fun copyImage(image: Image, pixels: IntArray): Boolean {
        val crop = image.cropRect
        val srcW = crop.width()
        val srcH = crop.height()
        if (srcW < width || srcH < height) return false
        val planes = image.planes
        if (planes.size < 3) return false
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yStride = yPlane.rowStride
        val uStride = uPlane.rowStride
        val vStride = vPlane.rowStride
        val uPixel = uPlane.pixelStride.coerceAtLeast(1)
        val vPixel = vPlane.pixelStride.coerceAtLeast(1)
        yBytes = fill(yPlane.buffer, yBytes)
        uBytes = fill(uPlane.buffer, uBytes)
        vBytes = fill(vPlane.buffer, vBytes)
        val left = crop.left
        val top = crop.top
        return try {
            // Convert on this thread. The fine-tune already uses the shared row pool.
            for (y in 0 until height) {
                val srcY = top + y
                val yRow = srcY * yStride
                val uvRowU = (srcY / 2) * uStride
                val uvRowV = (srcY / 2) * vStride
                val outRow = y * width
                for (x in 0 until width) {
                    val srcX = left + x
                    val yy = yBytes[yRow + srcX].toInt() and 0xFF
                    val uu = uBytes[uvRowU + (srcX / 2) * uPixel].toInt() and 0xFF
                    val vv = vBytes[uvRowV + (srcX / 2) * vPixel].toInt() and 0xFF
                    pixels[outRow + x] = yuvToRgb(yy, uu, vv)
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun fill(buffer: java.nio.ByteBuffer, reuse: ByteArray): ByteArray {
        val dup = buffer.duplicate()
        val size = dup.remaining().coerceAtLeast(0)
        val out = if (reuse.size == size) reuse else ByteArray(size)
        dup.get(out)
        return out
    }

    companion object {
        fun open(file: File): FineTuneDecoder? {
            val extractor = MediaExtractor()
            return try {
                extractor.setDataSource(file.absolutePath)
                val track = (0 until extractor.trackCount).firstOrNull { index ->
                    extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                } ?: run {
                    extractor.release()
                    return null
                }
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: run {
                    extractor.release()
                    return null
                }
                val codedW = format.getInteger(MediaFormat.KEY_WIDTH)
                val codedH = format.getInteger(MediaFormat.KEY_HEIGHT)
                val width = (codedW - codedW % 2).coerceAtLeast(2)
                val height = (codedH - codedH % 2).coerceAtLeast(2)
                val fps = frameRateOf(format)
                val count = frameCountOf(format, extractor, fps)
                val codec = MediaCodec.createDecoderByType(mime)
                codec.configure(format, null, null, 0)
                codec.start()
                FineTuneDecoder(extractor, codec, width, height, count, fps)
            } catch (_: Exception) {
                try {
                    extractor.release()
                } catch (_: Exception) {
                }
                null
            }
        }

        private fun frameRateOf(format: MediaFormat): Int {
            val fps = when {
                format.containsKey(MediaFormat.KEY_FRAME_RATE) -> try {
                    format.getInteger(MediaFormat.KEY_FRAME_RATE)
                } catch (_: Exception) {
                    format.getFloat(MediaFormat.KEY_FRAME_RATE).toInt()
                }
                else -> 24
            }
            return fps.coerceIn(1, 60)
        }

        private fun frameCountOf(format: MediaFormat, extractor: MediaExtractor, fps: Int): Int {
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            if (durationUs > 0L && fps > 0) {
                val estimated = ((durationUs * fps) / 1_000_000L).toInt()
                if (estimated > 0) return estimated
            }
            var samples = 0
            while (extractor.sampleTime >= 0L) {
                samples += 1
                if (!extractor.advance()) break
            }
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            return samples
        }

        /** BT.601 limited range, matching the timelapse encoder. */
        private fun yuvToRgb(y: Int, u: Int, v: Int): Int {
            val c = y - 16
            val d = u - 128
            val e = v - 128
            val r = ((298 * c + 409 * e + 128) shr 8).coerceIn(0, 255)
            val g = ((298 * c - 100 * d - 208 * e + 128) shr 8).coerceIn(0, 255)
            val b = ((298 * c + 516 * d + 128) shr 8).coerceIn(0, 255)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
