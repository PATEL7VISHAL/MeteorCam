package com.meteorcam.camera.finetune

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import com.meteorcam.camera.stack.GradedFrame
import com.meteorcam.camera.stack.TimelapseEncoder
import com.meteorcam.session.stack.FineTuneScratch
import com.meteorcam.session.stack.FineTuneStrength
import com.meteorcam.session.stack.fineTuneVideoRgb
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Tunes each timelapse frame with the lighter video clean and writes a new H.264 file. */
internal object FineTuneVideo {
    fun tune(
        source: File,
        dest: File,
        strength: FineTuneStrength,
        onProgress: (FineTuneProgress) -> Unit,
        pace: () -> Unit = {},
    ): Boolean {
        if (!source.isFile) return false
        return tuneDecoded(source, dest, strength, onProgress, pace) ||
            tuneRetriever(source, dest, strength, onProgress, pace)
    }

    private fun tuneDecoded(
        source: File,
        dest: File,
        strength: FineTuneStrength,
        onProgress: (FineTuneProgress) -> Unit,
        pace: () -> Unit,
    ): Boolean {
        val decoder = FineTuneDecoder.open(source) ?: return false
        val decodeWorker = Executors.newSingleThreadExecutor()
        val encodeWorker = Executors.newSingleThreadExecutor()
        return try {
            val width = decoder.width
            val height = decoder.height
            val count = decoder.frameCount.coerceAtLeast(1)
            val encoder = TimelapseEncoder(dest, decoder.fps, parallelYuv = false)
            val scratch = FineTuneScratch(width, height)
            val buffers = Array(3) { IntArray(width * height) }
            if (!decoder.next(buffers[0])) return false
            var encodeJob: Future<*>? = null
            var written = 0
            var index = 0
            var more = true
            while (more) {
                onProgress(FineTuneProgress("Tuning frame ${index + 1} of $count", index + 1, count))
                pace()
                val decodeJob: Future<Boolean> = decodeWorker.submit<Boolean> {
                    decoder.next(buffers[(index + 1) % 3])
                }
                fineTuneVideoRgb(buffers[index % 3], width, height, strength, scratch)
                encodeJob?.get()
                val pixels = buffers[index % 3]
                encodeJob = encodeWorker.submit {
                    encoder.add(GradedFrame(pixels, width, height, 0))
                }
                more = decodeJob.get()
                written += 1
                index += 1
            }
            encodeJob?.get()
            written > 0 && encoder.finish()
        } catch (_: Exception) {
            dest.delete()
            false
        } finally {
            decodeWorker.shutdownNow()
            encodeWorker.shutdownNow()
            decoder.close()
        }
    }

    private fun tuneRetriever(
        source: File,
        dest: File,
        strength: FineTuneStrength,
        onProgress: (FineTuneProgress) -> Unit,
        pace: () -> Unit,
    ): Boolean {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(source.absolutePath)
            val count = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
                ?: return false
            if (count <= 0) return false
            val fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
                ?.toInt()?.coerceIn(1, 60)
                ?: 24
            val encoder = TimelapseEncoder(dest, fps)
            var pixels: IntArray? = null
            var scratch: FineTuneScratch? = null
            var written = 0
            for (index in 0 until count) {
                onProgress(FineTuneProgress("Tuning frame ${index + 1} of $count", index + 1, count))
                pace()
                val frame = retriever.getFrameAtIndex(index) ?: continue
                val even = evenBitmap(frame)
                val width = even.width
                val height = even.height
                val buffer = pixels?.takeIf { it.size == width * height } ?: IntArray(width * height).also { pixels = it }
                val work = scratch?.takeIf { it.width == width && it.height == height }
                    ?: FineTuneScratch(width, height).also { scratch = it }
                even.getPixels(buffer, 0, width, 0, 0, width, height)
                fineTuneVideoRgb(buffer, width, height, strength, work)
                encoder.add(GradedFrame(buffer, width, height, 0))
                if (even !== frame) even.recycle()
                frame.recycle()
                written += 1
            }
            written > 0 && encoder.finish()
        } catch (_: Exception) {
            false
        } finally {
            retriever.release()
        }
    }

    private fun evenBitmap(bitmap: Bitmap): Bitmap {
        val width = bitmap.width - bitmap.width % 2
        val height = bitmap.height - bitmap.height % 2
        if (width == bitmap.width && height == bitmap.height) return bitmap
        return Bitmap.createBitmap(bitmap, 0, 0, width.coerceAtLeast(2), height.coerceAtLeast(2))
    }
}
