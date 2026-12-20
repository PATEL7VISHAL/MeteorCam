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

    fun add(frame: GradedFrame) {
        if (failed) return
        try {
            val (width, height) = frame.uprightSize()
            val encoder = codec ?: start(width, height) ?: return
            var index = -1
            // The codec can be briefly busy. Drain and retry before giving up on the whole video.
            for (attempt in 0 until 100) {
                drain(encoder, end = false)
                index = encoder.dequeueInputBuffer(20_000)
                if (index >= 0) break
            }
            if (index < 0) {
                failed = true
                return
            }
            val image = encoder.getInputImage(index)
            if (image == null) {
                failed = true
                return
            }
            writeYuv(frame, image, width, height)
            val timeUs = frames * 1_000_000L / frameRate
            val tight = width * height * 3 / 2
            val capacity = image.planes[0].buffer.capacity()
            val size = if (capacity in 1 until tight) capacity else tight
            encoder.queueInputBuffer(index, 0, size, timeUs, 0)
            frames += 1
            drain(encoder, end = false)
        } catch (_: Exception) {
            failed = true
        }
    }

    fun finish(): Boolean {
        val encoder = codec
        if (encoder == null || failed || frames == 0) {
            release()
            return false
        }
        return try {
            val index = encoder.dequeueInputBuffer(10_000)
            if (index >= 0) {
                encoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drain(encoder, end = true)
            release()
            file.isFile && file.length() > 0L
        } catch (_: Exception) {
            release()
            false
        }
    }

    private fun start(width: Int, height: Int): MediaCodec? {
        if (width < 2 || height < 2) {
            failed = true
            return null
        }
        return try {
            val format = MediaFormat.createVideoFormat(MIME, width, height)
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            format.setInteger(MediaFormat.KEY_BIT_RATE, width * height * 8)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            val encoder = MediaCodec.createEncoderByType(MIME)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            codec = encoder
            encoder
        } catch (_: Exception) {
            failed = true
            release()
            null
        }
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
    }

    private fun writeYuv(frame: GradedFrame, image: android.media.Image, width: Int, height: Int) {
        val planes = image.planes
        if (planes.size < 2 || width < 2 || height < 2) return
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
        com.meteorcam.session.stack.parallelRows(height) { fromRow, toRow ->
        for (y in fromRow until toRow) {
            val yRow = y * yStride
            val chromaRow = (y / 2) * uStride
            for (x in 0 until width) {
                val pixel = uprightPixel(src, srcWidth, srcHeight, turn, x, y)
                val r = pixel shr 16 and 0xFF
                val g = pixel shr 8 and 0xFF
                val b = pixel and 0xFF
                val yIndex = yRow + x * yPlane.pixelStride
                if (yIndex in yBytes.indices) {
                    yBytes[yIndex] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
                }
                if (y % 2 == 0 && x % 2 == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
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
        putAll(yPlane.buffer, yBytes)
        putAll(uPlane.buffer, uBytes)
        if (vBytes != null && vPlane != null) putAll(vPlane.buffer, vBytes)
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
