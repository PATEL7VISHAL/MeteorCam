package com.meteorcam.camera.stack

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File

/**
 * Writes upright frames into an H.264 file. A failure leaves the file unfinished
 * and does not stop the capture that produced the frames.
 */
internal class TimelapseEncoder(
    private val file: File,
    private val playbackFps: Int = 10,
    private val parallelYuv: Boolean = true,
) {
    private val frameRate = playbackFps.coerceIn(1, 60)
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var muxerStarted = false
    private var frames = 0
    private var failed = false
    private var yBytes: ByteArray? = null
    private var uBytes: ByteArray? = null
    private var vBytes: ByteArray? = null
    private var encodeWidth = 0
    private var encodeHeight = 0

    private fun note(text: String) {
        android.util.Log.e("MeteorCam", text)
    }

    @Synchronized
    fun add(frame: GradedFrame) {
        if (failed) return
        try {
            val (width, height) = frame.uprightSize()
            val encoder = codec ?: start(width, height) ?: return
            val outWidth = encodeWidth
            val outHeight = encodeHeight
            var index = -1
            // The codec can be briefly busy. Drain and retry before giving up on the whole video.
            for (attempt in 0 until 100) {
                drain(encoder, end = false)
                index = encoder.dequeueInputBuffer(20_000)
                if (index >= 0) break
            }
            if (index < 0) {
                failed = true
                note("Timelapse encoder had no input buffer for ${outWidth}x$outHeight")
                return
            }
            val image = encoder.getInputImage(index)
            if (image == null) {
                failed = true
                note("Timelapse encoder did not give an input image for ${outWidth}x$outHeight")
                return
            }
            val timeUs = frames * 1_000_000L / frameRate
            if (!writeYuv(frame, image, outWidth, outHeight)) {
                failed = true
                note("Timelapse encoder could not write YUV for ${outWidth}x$outHeight")
                encoder.queueInputBuffer(index, 0, 0, timeUs, 0)
                return
            }
            val tight = outWidth * outHeight * 3 / 2
            val capacity = image.planes[0].buffer.capacity()
            val size = if (capacity in 1 until tight) capacity else tight
            encoder.queueInputBuffer(index, 0, size, timeUs, 0)
            frames += 1
            drain(encoder, end = false)
        } catch (error: Exception) {
            failed = true
            note("Timelapse frame could not be encoded: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    @Synchronized
    fun finish(): Boolean {
        val encoder = codec
        if (encoder == null || frames == 0) {
            release()
            return false
        }
        return try {
            var index = -1
            for (attempt in 0 until 50) {
                drain(encoder, end = false)
                index = encoder.dequeueInputBuffer(20_000)
                if (index >= 0) break
            }
            if (index >= 0) {
                encoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            } else {
                note("Timelapse encoder had no buffer for the end of stream")
            }
            drain(encoder, end = true)
            release()
            val ready = !failed && file.isFile && file.length() > 0L
            if (!ready) {
                note("Timelapse file was not finished. failed=$failed frames=$frames size=${file.length()}")
            }
            ready
        } catch (error: Exception) {
            note("Timelapse encoder could not finish: ${error.javaClass.simpleName}: ${error.message}")
            release()
            false
        }
    }

    private fun start(width: Int, height: Int): MediaCodec? {
        if (width < 2 || height < 2) {
            failed = true
            return null
        }
        // Keep the current size whenever this phone can encode it. Retry once, then fall back only if needed.
        startAt(width, height)?.let { return it }
        startAt(width, height)?.let { return it }
        val smaller = smallerSupportedSize(width, height) ?: run {
            failed = true
            return null
        }
        note("Timelapse encoder is using ${smaller.first}x${smaller.second} because ${width}x$height did not start")
        return startAt(smaller.first, smaller.second).also { encoder ->
            if (encoder == null) failed = true
        }
    }

    private fun startAt(width: Int, height: Int): MediaCodec? {
        return try {
            release()
            if (file.exists()) file.delete()
            val format = MediaFormat.createVideoFormat(MIME, width, height)
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            format.setInteger(MediaFormat.KEY_BIT_RATE, (width * height * 2).coerceAtLeast(2_000_000))
            format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            val encoder = MediaCodec.createEncoderByType(MIME)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            codec = encoder
            encodeWidth = width
            encodeHeight = height
            encoder
        } catch (error: Exception) {
            note("Timelapse encoder could not start for ${width}x$height: ${error.javaClass.simpleName}: ${error.message}")
            release()
            null
        }
    }

    /** Picks a smaller even size this encoder reports as supported. Used only after the full size fails. */
    private fun smallerSupportedSize(width: Int, height: Int): Pair<Int, Int>? {
        val probe = try {
            MediaCodec.createEncoderByType(MIME)
        } catch (_: Exception) {
            return null
        }
        return try {
            val caps = probe.codecInfo.getCapabilitiesForType(MIME).videoCapabilities ?: return null
            var scale = 0.95
            while (scale >= 0.25) {
                val nextWidth = alignDown((width * scale).toInt(), caps.widthAlignment.coerceAtLeast(2))
                val nextHeight = alignDown((height * scale).toInt(), caps.heightAlignment.coerceAtLeast(2))
                if (nextWidth >= 128 && nextHeight >= 128 && caps.isSizeSupported(nextWidth, nextHeight)) {
                    return nextWidth to nextHeight
                }
                scale -= 0.05
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            probe.release()
        }
    }

    private fun alignDown(value: Int, alignment: Int): Int {
        val step = alignment.coerceAtLeast(2)
        return (value - value % step).coerceAtLeast(0)
    }

    private fun drain(encoder: MediaCodec, end: Boolean) {
        val info = MediaCodec.BufferInfo()
        var spins = 0
        while (spins < 80) {
            spins += 1
            val index = encoder.dequeueOutputBuffer(info, if (end) 10_000 else 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end || spins > 40) return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (muxerStarted) return
                    track = muxer?.addTrack(encoder.outputFormat) ?: -1
                    muxer?.start()
                    muxerStarted = true
                }
                index >= 0 -> {
                    val buffer = encoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0 && muxerStarted && track >= 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        muxer?.writeSampleData(track, buffer, info)
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private fun release() {
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
        try {
            if (muxerStarted) muxer?.stop()
        } catch (_: Exception) {
        }
        try {
            muxer?.release()
        } catch (_: Exception) {
        }
        muxer = null
        yBytes = null
        uBytes = null
        vBytes = null
        encodeWidth = 0
        encodeHeight = 0
        muxerStarted = false
        track = -1
    }

    private fun writeYuv(frame: GradedFrame, image: android.media.Image, width: Int, height: Int): Boolean {
        val planes = image.planes
        if (planes.size < 2 || width < 2 || height < 2) return false
        val turn = ((frame.rotationDegrees % 360) + 360) % 360
        val src = frame.pixels
        val srcWidth = frame.width
        val srcHeight = frame.height
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = if (planes.size >= 3) planes[2] else null
        val yStride = yPlane.rowStride
        val ySize = minOf(yPlane.buffer.capacity(), yStride * height).coerceAtLeast(0)
        val yBytes = this.yBytes?.takeIf { it.size == ySize } ?: ByteArray(ySize).also { this.yBytes = it }
        val interleaved = uPlane.pixelStride >= 2
        val chromaHeight = height / 2
        val uStride = uPlane.rowStride
        val uSize = minOf(uPlane.buffer.capacity(), uStride * chromaHeight).coerceAtLeast(0)
        val uBytes = this.uBytes?.takeIf { it.size == uSize } ?: ByteArray(uSize).also { this.uBytes = it }
        val vBytes = if (!interleaved && vPlane != null) {
            val vSize = minOf(vPlane.buffer.capacity(), vPlane.rowStride * chromaHeight).coerceAtLeast(0)
            this.vBytes?.takeIf { it.size == vSize } ?: ByteArray(vSize).also { this.vBytes = it }
        } else {
            null
        }
        // Rows write distinct bytes (chroma only from even rows), so they can run on separate threads.
        // Fine-tune keeps this pass on one thread so it does not share the cleaner's row pool.
        val writeRows = { fromRow: Int, toRow: Int ->
            for (y in fromRow until toRow) {
                val yRow = y * yStride
                val chromaRow = (y / 2) * uStride
                for (x in 0 until width) {
                    val pixel = sampleUpright(src, srcWidth, srcHeight, turn, x, y, width, height)
                    val r = pixel shr 16 and 0xFF
                    val g = pixel shr 8 and 0xFF
                    val b = pixel and 0xFF
                    val yIndex = yRow + x * yPlane.pixelStride
                    if (yIndex in yBytes.indices) {
                        yBytes[yIndex] = (((47 * r + 157 * g + 16 * b + 128) shr 8) + 16).toByte()
                    }
                    if (y % 2 == 0 && x % 2 == 0) {
                        val p01 = sampleUpright(src, srcWidth, srcHeight, turn, x + 1, y, width, height)
                        val p10 = sampleUpright(src, srcWidth, srcHeight, turn, x, y + 1, width, height)
                        val p11 = sampleUpright(src, srcWidth, srcHeight, turn, x + 1, y + 1, width, height)
                        val u = (chromaU(r, g, b) + chromaU(p01) + chromaU(p10) + chromaU(p11) + 2) / 4
                        val v = (chromaV(r, g, b) + chromaV(p01) + chromaV(p10) + chromaV(p11) + 2) / 4
                        val chromaX = x / 2
                        if (interleaved) {
                            val index = chromaRow + chromaX * uPlane.pixelStride
                            if (index in uBytes.indices) uBytes[index] = u.toByte()
                            if (index + 1 in uBytes.indices) uBytes[index + 1] = v.toByte()
                        } else if (vPlane != null && vBytes != null) {
                            val uIndex = chromaRow + chromaX * uPlane.pixelStride
                            val vIndex = (y / 2) * vPlane.rowStride + chromaX * vPlane.pixelStride
                            if (uIndex in uBytes.indices) uBytes[uIndex] = u.toByte()
                            if (vIndex in vBytes.indices) vBytes[vIndex] = v.toByte()
                        }
                    }
                }
            }
        }
        if (parallelYuv) {
            com.meteorcam.session.stack.parallelRows(height, writeRows)
        } else {
            writeRows(0, height)
        }
        putAll(yPlane.buffer, yBytes)
        putAll(uPlane.buffer, uBytes)
        if (vBytes != null && vPlane != null) putAll(vPlane.buffer, vBytes)
        return true
    }

    private fun chromaU(pixel: Int): Int {
        val r = pixel shr 16 and 0xFF
        val g = pixel shr 8 and 0xFF
        val b = pixel and 0xFF
        return chromaU(r, g, b)
    }

    private fun chromaV(pixel: Int): Int {
        val r = pixel shr 16 and 0xFF
        val g = pixel shr 8 and 0xFF
        val b = pixel and 0xFF
        return chromaV(r, g, b)
    }

    private fun chromaU(r: Int, g: Int, b: Int): Int = ((-26 * r - 86 * g + 112 * b + 128) shr 8) + 128

    private fun chromaV(r: Int, g: Int, b: Int): Int = ((112 * r - 102 * g - 10 * b + 128) shr 8) + 128

    private fun sampleUpright(
        src: IntArray,
        srcWidth: Int,
        srcHeight: Int,
        turn: Int,
        x: Int,
        y: Int,
        outWidth: Int,
        outHeight: Int,
    ): Int {
        val uprightWidth = if (turn == 90 || turn == 270) srcHeight else srcWidth
        val uprightHeight = if (turn == 90 || turn == 270) srcWidth else srcHeight
        val srcX = if (outWidth == uprightWidth) x else (x.toLong() * uprightWidth / outWidth).toInt()
        val srcY = if (outHeight == uprightHeight) y else (y.toLong() * uprightHeight / outHeight).toInt()
        return uprightPixel(src, srcWidth, srcHeight, turn, srcX, srcY)
    }

    private fun uprightPixel(src: IntArray, srcWidth: Int, srcHeight: Int, turn: Int, x: Int, y: Int): Int {
        val index = when (turn) {
            90 -> (srcHeight - 1 - x) * srcWidth + y
            180 -> (srcHeight - 1 - y) * srcWidth + (srcWidth - 1 - x)
            270 -> x * srcWidth + (srcWidth - 1 - y)
            else -> y * srcWidth + x
        }
        return if (index in src.indices) src[index] else 0
    }

    private fun putAll(buffer: java.nio.ByteBuffer, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val count = minOf(bytes.size, buffer.capacity())
        buffer.position(0)
        buffer.put(bytes, 0, count)
    }

    private companion object {
        const val MIME = "video/avc"
    }
}
