package com.meteorcam.camera.finetune

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Environment
import android.os.PowerManager
import com.meteorcam.camera.dng.jpegOrientationDegrees
import com.meteorcam.camera.gallery.GalleryStore
import com.meteorcam.camera.stack.levelScaleFor
import com.meteorcam.camera.stack.writeStackPreview
import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.GalleryLocation
import com.meteorcam.session.model.SessionLayout
import com.meteorcam.session.stack.FineTuneScratch
import com.meteorcam.session.stack.FineTuneStrength
import com.meteorcam.session.stack.binBayer
import com.meteorcam.session.stack.blackLevelOf
import com.meteorcam.session.stack.fineTuneBayer
import com.meteorcam.session.stack.fineTuneRgb
import com.meteorcam.session.stack.fineTuneVideoRgb
import com.meteorcam.session.stack.writeBayerDng
import com.meteorcam.session.storage.MeteorStore
import java.io.ByteArrayOutputStream
import java.io.File

enum class FineTuneSource { PHOTO, RAW, TIMELAPSE }

data class SessionMedia(
    val photo: Boolean,
    val raw: Boolean,
    val timelapse: Boolean,
) {
    val any: Boolean get() = photo || raw || timelapse

    fun defaultSource(): FineTuneSource? = when {
        photo -> FineTuneSource.PHOTO
        raw -> FineTuneSource.RAW
        timelapse -> FineTuneSource.TIMELAPSE
        else -> null
    }
}

data class FineTuneExport(
    val saved: List<String>,
    val message: String,
)

data class FineTuneProgress(
    val note: String,
    val frame: Int = 0,
    val total: Int = 0,
)

data class TimelapseTuneHint(
    val frames: Int,
    val estimateMs: Long,
)

/**
 * Finds a session's gallery and session files, builds a small preview, and writes a tuned copy.
 * Capture itself is left alone.
 */
class FineTuneEngine(
    private val context: Context,
    private val store: MeteorStore,
) {
    fun resolveMedia(sessionId: String, galleryPath: String): SessionMedia {
        val gallery = GalleryLocation.sanitize(galleryPath)
        val dir = store.sessionsDir.resolve(sessionId)
        val photo = galleryFile(gallery, "$sessionId.jpg").isFile ||
            dir.resolve(SessionLayout.MASTER_DIR).resolve("preview.jpg").toFile().isFile
        val raw = dir.resolve(SessionLayout.MASTER_DIR).resolve("stack.f32").toFile().isFile
        val timelapse = galleryFile(gallery, "$sessionId.mp4").isFile ||
            dir.resolve("timelapse.mp4").toFile().isFile
        return SessionMedia(photo, raw, timelapse)
    }

    fun preview(
        sessionId: String,
        galleryPath: String,
        source: FineTuneSource,
        strength: FineTuneStrength,
        camera: CameraCapability?,
        deviceRotation: Int,
    ): Bitmap? {
        val bitmap = loadPreviewSource(sessionId, galleryPath, source, camera, deviceRotation) ?: return null
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        if (source == FineTuneSource.TIMELAPSE) {
            fineTuneVideoRgb(pixels, bitmap.width, bitmap.height, strength, FineTuneScratch(bitmap.width, bitmap.height))
        } else {
            fineTuneRgb(pixels, bitmap.width, bitmap.height, strength)
        }
        val tuned = Bitmap.createBitmap(pixels, bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        if (tuned !== bitmap) bitmap.recycle()
        return tuned
    }

    fun export(
        sessionId: String,
        galleryPath: String,
        source: FineTuneSource,
        strength: FineTuneStrength,
        camera: CameraCapability?,
        deviceRotation: Int,
        onProgress: (FineTuneProgress) -> Unit = {},
    ): FineTuneExport {
        val gallery = GalleryLocation.sanitize(galleryPath)
        val tag = strength.name.lowercase()
        return when (source) {
            FineTuneSource.PHOTO -> exportPhoto(sessionId, gallery, tag, strength, onProgress)
            FineTuneSource.RAW -> exportRaw(sessionId, gallery, tag, strength, camera, deviceRotation, onProgress)
            FineTuneSource.TIMELAPSE -> exportTimelapse(sessionId, gallery, tag, strength, onProgress)
        }
    }

    fun exportStackedRaw(
        sessionId: String,
        galleryPath: String,
        camera: CameraCapability?,
        deviceRotation: Int,
    ): FineTuneExport {
        val gallery = GalleryLocation.sanitize(galleryPath)
        val stack = readStack(sessionId) ?: return FineTuneExport(emptyList(), "This session has no stacked RAW to save.")
        val dng = writeDng(sessionId, stack.samples, stack.width, stack.height, camera, deviceRotation, "MeteorCam stacked RAW $sessionId")
            ?: return FineTuneExport(emptyList(), "The stacked RAW could not be written.")
        val savedRaw = GalleryStore(context).publishRaw(gallery, "$sessionId.dng", dng)
        dng.delete()
        return if (savedRaw == null) {
            FineTuneExport(emptyList(), "The gallery could not save the stacked RAW.")
        } else {
            FineTuneExport(listOf(savedRaw), "Saved stacked RAW to $savedRaw")
        }
    }

    private fun exportPhoto(
        sessionId: String,
        gallery: String,
        tag: String,
        strength: FineTuneStrength,
        onProgress: (FineTuneProgress) -> Unit,
    ): FineTuneExport {
        onProgress(FineTuneProgress("Tuning the photo"))
        val source = photoFile(sessionId, gallery) ?: return FineTuneExport(emptyList(), "This session has no photo to tune.")
        val bitmap = BitmapFactory.decodeFile(source.absolutePath)
            ?: return FineTuneExport(emptyList(), "The photo could not be opened.")
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        fineTuneRgb(pixels, bitmap.width, bitmap.height, strength)
        val tuned = Bitmap.createBitmap(pixels, bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        bitmap.recycle()
        val jpeg = jpegBytes(tuned)
        tuned.recycle()
        val saved = GalleryStore(context).publishJpeg(gallery, "${sessionId}_$tag.jpg", jpeg)
        return if (saved == null) {
            FineTuneExport(emptyList(), "The gallery could not save the tuned photo.")
        } else {
            FineTuneExport(listOf(saved), "Saved $saved")
        }
    }

    private fun exportRaw(
        sessionId: String,
        gallery: String,
        tag: String,
        strength: FineTuneStrength,
        camera: CameraCapability?,
        deviceRotation: Int,
        onProgress: (FineTuneProgress) -> Unit,
    ): FineTuneExport {
        onProgress(FineTuneProgress("Tuning the stacked RAW"))
        val stack = readStack(sessionId) ?: return FineTuneExport(emptyList(), "This session has no stacked RAW to tune.")
        fineTuneBayer(stack.samples, stack.width, stack.height, strength)
        val dng = writeDng(sessionId, stack.samples, stack.width, stack.height, camera, deviceRotation, "MeteorCam tuned RAW $sessionId $tag")
            ?: return FineTuneExport(emptyList(), "The tuned RAW could not be written.")
        val savedRaw = GalleryStore(context).publishRaw(gallery, "${sessionId}_$tag.dng", dng)
        dng.delete()
        onProgress(FineTuneProgress("Writing the preview"))
        val preview = gradeToJpeg(sessionId, stack.samples, stack.width, stack.height, camera, deviceRotation)
        val savedJpeg = preview?.let { GalleryStore(context).publishJpeg(gallery, "${sessionId}_${tag}_raw.jpg", it) }
        val saved = listOfNotNull(savedRaw, savedJpeg)
        return if (savedRaw == null) {
            FineTuneExport(saved, "The gallery could not save the tuned RAW.")
        } else {
            FineTuneExport(saved, "Saved $savedRaw" + (savedJpeg?.let { " and preview $it" } ?: ""))
        }
    }

    private fun exportTimelapse(
        sessionId: String,
        gallery: String,
        tag: String,
        strength: FineTuneStrength,
        onProgress: (FineTuneProgress) -> Unit,
    ): FineTuneExport {
        val source = timelapseFile(sessionId, gallery)
            ?: return FineTuneExport(emptyList(), "This session has no timelapse to tune.")
        val tmp = File(context.cacheDir, "${sessionId}_$tag.mp4")
        val started = System.nanoTime()
        var frames = 0
        val ok = FineTuneVideo.tune(
            source,
            tmp,
            strength,
            onProgress = { progress ->
                frames = progress.total.coerceAtLeast(frames)
                onProgress(progress)
            },
            pace = { paceForHeat() },
        )
        if (!ok) {
            tmp.delete()
            return FineTuneExport(emptyList(), "The tuned timelapse could not be written.")
        }
        if (frames > 0) {
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            rememberMsPerFrame((elapsedMs / frames).coerceAtLeast(80L))
        }
        val saved = GalleryStore(context).publishVideo(gallery, "${sessionId}_$tag.mp4", tmp)
        tmp.delete()
        return if (saved == null) {
            FineTuneExport(emptyList(), "The gallery could not save the tuned timelapse.")
        } else {
            FineTuneExport(listOf(saved), "Saved $saved")
        }
    }

    fun timelapseHint(sessionId: String, galleryPath: String): TimelapseTuneHint? {
        val file = timelapseFile(sessionId, GalleryLocation.sanitize(galleryPath)) ?: return null
        val frames = frameCountOf(file) ?: return null
        if (frames <= 0) return null
        return TimelapseTuneHint(frames, frames * msPerFrame())
    }

    private fun loadPreviewSource(
        sessionId: String,
        galleryPath: String,
        source: FineTuneSource,
        camera: CameraCapability?,
        deviceRotation: Int,
    ): Bitmap? {
        val gallery = GalleryLocation.sanitize(galleryPath)
        return when (source) {
            FineTuneSource.PHOTO -> photoFile(sessionId, gallery)?.let { decodeSampled(it, 720) }
            FineTuneSource.TIMELAPSE -> timelapseFile(sessionId, gallery)?.let { firstVideoFrame(it, 720) }
            FineTuneSource.RAW -> rawPreview(sessionId, gallery, camera, deviceRotation)
        }
    }

    private fun rawPreview(sessionId: String, gallery: String, camera: CameraCapability?, deviceRotation: Int): Bitmap? {
        val stack = readStack(sessionId) ?: return photoFile(sessionId, gallery)?.let { decodeSampled(it, 720) }
        val factor = previewBin(stack.width, stack.height)
        val (binned, width, height) = if (factor > 1) {
            binBayer(stack.samples, stack.width, stack.height, factor)
        } else {
            Triple(stack.samples, stack.width, stack.height)
        }
        val tmp = java.nio.file.Files.createTempFile(context.cacheDir.toPath(), "raw-preview", ".jpg")
        return try {
            writeStackPreview(
                store,
                tmp,
                binned,
                width,
                height,
                camera?.colorFilterArrangement,
                jpegOrientationDegrees(
                    sensorOrientation = camera?.sensorOrientationDegrees ?: 0,
                    deviceRotation = deviceRotation,
                    facingBack = camera?.lensFacing != "FRONT",
                ),
                levelScale = levelScaleFor(camera?.whiteLevel),
                blackLevel = blackLevelOf(camera?.blackLevelPattern),
                darkSubtracted = store.readStackRecord(store.sessionsDir.resolve(sessionId))?.darkSubtracted ?: true,
                colorMatrix = camera?.daylightColorMatrix?.ifEmpty { camera.colorMatrix }.orEmpty(),
                forwardMatrix = camera?.forwardMatrix.orEmpty(),
            )
            decodeSampled(tmp.toFile(), 720)
        } catch (_: Exception) {
            null
        } finally {
            java.nio.file.Files.deleteIfExists(tmp)
        }
    }

    private fun gradeToJpeg(
        sessionId: String,
        samples: FloatArray,
        width: Int,
        height: Int,
        camera: CameraCapability?,
        deviceRotation: Int,
    ): ByteArray? {
        val tmp = java.nio.file.Files.createTempFile(context.cacheDir.toPath(), "stack-preview", ".jpg")
        return try {
            writeStackPreview(
                store,
                tmp,
                samples,
                width,
                height,
                camera?.colorFilterArrangement,
                jpegOrientationDegrees(
                    sensorOrientation = camera?.sensorOrientationDegrees ?: 0,
                    deviceRotation = deviceRotation,
                    facingBack = camera?.lensFacing != "FRONT",
                ),
                levelScale = levelScaleFor(camera?.whiteLevel),
                blackLevel = blackLevelOf(camera?.blackLevelPattern),
                darkSubtracted = store.readStackRecord(store.sessionsDir.resolve(sessionId))?.darkSubtracted ?: true,
                colorMatrix = camera?.daylightColorMatrix?.ifEmpty { camera.colorMatrix }.orEmpty(),
                forwardMatrix = camera?.forwardMatrix.orEmpty(),
            )
            java.nio.file.Files.readAllBytes(tmp)
        } catch (_: Exception) {
            null
        } finally {
            java.nio.file.Files.deleteIfExists(tmp)
        }
    }

    private data class StackPlane(val samples: FloatArray, val width: Int, val height: Int)

    private fun readStack(sessionId: String): StackPlane? {
        val dir = store.sessionsDir.resolve(sessionId)
        val record = store.readStackRecord(dir) ?: return null
        if (record.width < 4 || record.height < 4) return null
        val samples = store.readFloatFile(
            dir.resolve(SessionLayout.MASTER_DIR).resolve("stack.f32"),
            record.width * record.height,
        ) ?: return null
        return StackPlane(samples, record.width, record.height)
    }

    private fun writeDng(
        sessionId: String,
        samples: FloatArray,
        width: Int,
        height: Int,
        camera: CameraCapability?,
        deviceRotation: Int,
        description: String,
    ): File? {
        val tmp = File(context.cacheDir, "$sessionId-stack.dng")
        val darkSubtracted = store.readStackRecord(store.sessionsDir.resolve(sessionId))?.darkSubtracted == true
        val daylight = camera?.daylightColorMatrix.orEmpty()
        val matrix = daylight.ifEmpty { camera?.colorMatrix.orEmpty() }
        val illuminant = if (daylight.isNotEmpty()) 21 else (camera?.referenceIlluminant1 ?: 21)
        var min = Float.POSITIVE_INFINITY
        var max = Float.NEGATIVE_INFINITY
        for (value in samples) {
            if (!value.isFinite()) continue
            if (value < min) min = value
            if (value > max) max = value
        }
        // Dark subtraction can leave a small negative noise floor. Keep those samples
        // above black so the DNG does not clip them to zero.
        val pedestal = if (darkSubtracted && min < 0f) kotlin.math.ceil(-min).coerceAtLeast(1f) else 0f
        val stored = if (pedestal > 0f) FloatArray(samples.size) { index -> samples[index] + pedestal } else samples
        val black = if (darkSubtracted) pedestal else blackLevelOf(camera?.blackLevelPattern)
        val cameraWhite = camera?.whiteLevel ?: 65535
        val neededWhite = if (max.isFinite()) kotlin.math.ceil(max + pedestal).toInt() else cameraWhite
        val white = maxOf(cameraWhite, neededWhite).coerceIn(1, 65535)
        val orientation = com.meteorcam.camera.dng.exifOrientation(
            jpegOrientationDegrees(
                sensorOrientation = camera?.sensorOrientationDegrees ?: 0,
                deviceRotation = deviceRotation,
                facingBack = camera?.lensFacing != "FRONT",
            ),
        )
        return try {
            tmp.outputStream().use { output ->
                writeBayerDng(
                    output = output,
                    samples = stored,
                    width = width,
                    height = height,
                    cfa = camera?.colorFilterArrangement,
                    blackLevel = black,
                    whiteLevel = white,
                    cameraModel = "MeteorCam",
                    description = description,
                    orientation = orientation,
                    colorMatrix = matrix,
                    calibrationIlluminant = illuminant,
                )
            }
            if (tmp.isFile && tmp.length() > 0L) tmp else null
        } catch (_: Exception) {
            tmp.delete()
            null
        }
    }

    private fun frameCountOf(file: File): Int? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
                ?: run {
                    val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                        ?: return null
                    val fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
                        ?: 24f
                    ((durationMs * fps) / 1000f).toInt().takeIf { it > 0 }
                }
        } catch (_: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    private fun msPerFrame(): Long {
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_MS_PER_FRAME, DEFAULT_MS_PER_FRAME)
        return stored.coerceIn(80L, 2_000L)
    }

    private fun rememberMsPerFrame(value: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_MS_PER_FRAME, value.coerceIn(80L, 2_000L))
            .apply()
    }

    private fun paceForHeat() {
        val status = context.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: return
        val waitMs = when {
            status >= PowerManager.THERMAL_STATUS_SEVERE -> 800L
            status >= PowerManager.THERMAL_STATUS_MODERATE -> 250L
            status >= PowerManager.THERMAL_STATUS_LIGHT -> 80L
            else -> 0L
        }
        if (waitMs > 0L) Thread.sleep(waitMs)
    }

    private fun photoFile(sessionId: String, gallery: String): File? {
        val published = galleryFile(gallery, "$sessionId.jpg")
        if (published.isFile) return published
        val preview = store.sessionsDir.resolve(sessionId).resolve(SessionLayout.MASTER_DIR).resolve("preview.jpg").toFile()
        return preview.takeIf { it.isFile }
    }

    private fun timelapseFile(sessionId: String, gallery: String): File? {
        val published = galleryFile(gallery, "$sessionId.mp4")
        if (published.isFile) return published
        val local = store.sessionsDir.resolve(sessionId).resolve("timelapse.mp4").toFile()
        return local.takeIf { it.isFile }
    }

    private fun galleryFile(relative: String, name: String): File =
        File(Environment.getExternalStorageDirectory(), "$relative/$name")

    private fun previewBin(width: Int, height: Int): Int {
        val longEdge = maxOf(width, height)
        return when {
            longEdge > 2400 -> 8
            longEdge > 1200 -> 4
            else -> 2
        }
    }

    private fun decodeSampled(file: File, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        val longEdge = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        while (longEdge / sample > maxEdge) sample *= 2
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun firstVideoFrame(file: File, maxEdge: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            scaleTo(frame, maxEdge)
        } catch (_: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    private fun scaleTo(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longEdge = maxOf(bitmap.width, bitmap.height)
        if (longEdge <= maxEdge) return bitmap
        val scale = maxEdge.toFloat() / longEdge
        val scaled = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(2),
            (bitmap.height * scale).toInt().coerceAtLeast(2),
            true,
        )
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    private fun jpegBytes(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream().use { stream ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)
            stream.toByteArray()
        }

    companion object {
        private const val PREFS = "meteorcam_fine_tune"
        private const val KEY_MS_PER_FRAME = "ms_per_frame"
        private const val DEFAULT_MS_PER_FRAME = 320L
    }
}
