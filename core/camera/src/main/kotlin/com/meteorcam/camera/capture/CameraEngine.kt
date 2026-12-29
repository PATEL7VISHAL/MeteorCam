package com.meteorcam.camera.capture

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import com.meteorcam.camera.dng.DngWriter
import com.meteorcam.camera.dng.jpegOrientationDegrees
import com.meteorcam.camera.gallery.GalleryStore
import com.meteorcam.camera.inspect.afModeFromName
import com.meteorcam.camera.inspect.awbModeFromName
import com.meteorcam.camera.stack.StackWorker
import com.meteorcam.camera.stack.TimelapseEncoder
import com.meteorcam.camera.stack.levelScaleFor
import com.meteorcam.camera.stack.binnedFramePixels
import com.meteorcam.camera.stack.copyRawSamples
import com.meteorcam.camera.stack.writeStackPreview
import com.meteorcam.session.analysis.analyzeFrames
import com.meteorcam.session.analysis.buildPlan
import com.meteorcam.session.analysis.exposureSummary
import com.meteorcam.session.analysis.isoSummary
import com.meteorcam.session.analysis.jpegFileName
import com.meteorcam.session.analysis.rawFileName
import com.meteorcam.session.analysis.resolveExposureNs
import com.meteorcam.session.analysis.successfulFramesPerMinute
import com.meteorcam.session.analysis.sustainedCaptureNotes
import com.meteorcam.session.analysis.writeThroughputBytesPerSecond
import com.meteorcam.session.analysis.evaluateStorage
import com.meteorcam.session.analysis.measurementFromFrames
import com.meteorcam.session.analysis.ViewMeter
import com.meteorcam.session.model.BenchmarkReport
import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.CapturePlan
import com.meteorcam.session.model.DarkRecord
import com.meteorcam.session.model.ExposureMode
import com.meteorcam.session.model.RawRetention
import com.meteorcam.session.model.FrameLog
import com.meteorcam.session.model.FrameRecord
import com.meteorcam.session.model.StackRecord
import com.meteorcam.session.model.SessionLayout
import com.meteorcam.session.model.SessionManifest
import com.meteorcam.session.model.SessionStatus
import com.meteorcam.session.model.StopReasons
import com.meteorcam.session.model.StorageSummary
import com.meteorcam.session.model.UserSettings
import com.meteorcam.session.report.BenchmarkReportText
import com.meteorcam.session.analysis.resolveProcessRoute
import com.meteorcam.session.stack.captureReservedBytes
import com.meteorcam.session.stack.safeBufferFrames
import com.meteorcam.session.stack.blackLevelOf
import com.meteorcam.session.stack.darkLooksCovered
import com.meteorcam.session.stack.packDark
import com.meteorcam.session.stack.measureDarkQuality
import com.meteorcam.session.stack.nearestSkyTurn
import com.meteorcam.session.stack.unalignedKeepFrames
import com.meteorcam.session.stack.cropFloats
import com.meteorcam.session.stack.cropRectFor
import com.meteorcam.session.stack.resolveDark
import com.meteorcam.session.model.openCameraId
import com.meteorcam.session.storage.MeteorStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max

enum class EnginePhase { IDLE, PREVIEW, CAPTURING }

data class LiveCapture(
    val phase: EnginePhase = EnginePhase.IDLE,
    val message: String? = null,
    val elapsedMs: Long = 0,
    val captured: Int = 0,
    val failed: Int = 0,
    val lastIntervalMs: Long? = null,
    val lastExposureNs: Long? = null,
    val lastIso: Int? = null,
    val bytesWritten: Long = 0,
    val lastFileBytes: Long? = null,
    val usableDiskBytes: Long? = null,
    val thermal: String? = null,
    val batteryPercent: Int? = null,
    val sensorTemperature: String? = null,
    val sessionId: String? = null,
    val stackedFrames: Int = 0,
    val stackSkipped: Int = 0,
    val stackQueued: Int = 0,
)

sealed interface CaptureRunResult {
    data class Finished(
        val manifest: SessionManifest,
        val benchmark: BenchmarkReport,
        val benchmarkText: String,
    ) : CaptureRunResult

    class Ready internal constructor(internal val work: SaveWork) : CaptureRunResult

    data class NotStarted(val reason: String) : CaptureRunResult
}

internal class SaveWork(
    val dir: Path,
    val plan: CapturePlan,
    val zone: ZoneId,
    val startedMs: Long,
    val worker: StackWorker?,
    val encoder: TimelapseEncoder?,
    val frames: List<FrameRecord>,
    val manifest: SessionManifest,
    val bytesWritten: Long,
    val stopReason: String,
    val thermalStart: String?,
    val batteryStart: Int?,
    val rawWidth: Int,
    val rawHeight: Int,
    val darkSubtracted: Boolean,
    val camera: CameraCapability,
)

class CameraEngine(
    private val context: Context,
    private val cameraManager: CameraManager,
    private val store: MeteorStore,
    private val onProgress: (LiveCapture) -> Unit,
) {
    private val thread = HandlerThread("meteorcam-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val previewGeneration = AtomicInteger(0)
    private val activeSlot = AtomicReference<FrameSlot?>(null)

    @Volatile var previewSurface: Surface? = null
        private set

    @Volatile private var stopRequested = false
    @Volatile private var deviceLost = false

    private var device: CameraDevice? = null
    private var openId: String? = null
    private var session: CameraCaptureSession? = null
    private var sessionGeneration = -1
    private var characteristics: CameraCharacteristics? = null
    private var lensKey: String? = null
    private var lensPhysicalId: String? = null
    private var lensCharacteristics: CameraCharacteristics? = null
    private var lensZoom = 1f
    private var activeCrop: com.meteorcam.session.stack.CropRect? = null
    private var rawReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var rawSurface: Surface? = null
    private var jpegSurface: Surface? = null
    private var boundPreview: Surface? = null
    private var offscreenTexture: android.graphics.SurfaceTexture? = null
    private var offscreenSurface: Surface? = null
    private var configureCont: CancellableContinuation<CameraCaptureSession>? = null
    private var closeSignal: CompletableDeferred<Unit>? = null
    private val jpegByTimestamp = java.util.concurrent.ConcurrentHashMap<Long, Image>()
    private var unexpectedImages = 0
    private var activeWorker: StackWorker? = null
    @Volatile private var jpegIsFrame = false
    private var publishedExposureNs = Long.MIN_VALUE
    private var publishedIso = Int.MIN_VALUE
    private var viewfinderRepeating = false
    @Volatile private var rawPump: RepeatingRawPump? = null

    /** Latest auto-exposure result from the viewfinder. Called on the camera thread. */
    @Volatile var onViewMeter: ((ViewMeter) -> Unit)? = null
    private val sounds = SessionSounds(context)

    fun setPreviewSurface(surface: Surface?) {
        previewSurface = surface
        previewGeneration.incrementAndGet()
    }

    fun requestStop() {
        stopRequested = true
    }

    fun playProblem(detail: String) {
        sounds.problem(detail)
    }

    fun refreshPreviewControls(camera: CameraCapability, settings: UserSettings) {
        val active = session ?: return
        val surface = boundPreview ?: return
        val opened = device ?: return
        if (lensKey != camera.cameraId || openId != openCameraId(camera.cameraId) || deviceLost) return
        try {
            val request = buildPreviewRequest(opened, camera, settings, surface)
            active.setRepeatingRequest(request, previewMeterCallback, handler)
        } catch (error: Exception) {
            Log.w(TAG, "Preview controls were not applied", error)
        }
    }

    suspend fun startPreview(camera: CameraCapability, settings: UserSettings): String? {
        val preview = camera.selectedPreview
            ?: return "No preview size is advertised for camera ${camera.cameraId}."
        return try {
            val opened = ensureCamera(openCameraId(camera.cameraId))
            selectLens(camera)
            closeSession()
            closeReaders()
            val surface = currentPreviewSurface(preview.width, preview.height)
                ?: return "The viewfinder surface is not available."
            val created = createSession(opened, listOf(surface))
            session = created
            sessionGeneration = previewGeneration.get()
            boundPreview = surface
            publishedExposureNs = Long.MIN_VALUE
            publishedIso = Int.MIN_VALUE
            val request = buildPreviewRequest(opened, camera, settings, surface)
            created.setRepeatingRequest(request, previewMeterCallback, handler)
            onProgress(LiveCapture(phase = EnginePhase.PREVIEW, message = "Viewfinder running."))
            null
        } catch (error: Exception) {
            closeQuietly()
            "Viewfinder failed: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    suspend fun runCapture(
        camera: CameraCapability,
        settings: UserSettings,
        zone: ZoneId,
        darkFrameCount: Int? = null,
        darkWarmupFrames: Int = 0,
    ): CaptureRunResult {
        val built = buildPlan(settings, camera)
        val builtPlan = built.plan ?: return CaptureRunResult.NotStarted(built.reason ?: "Capture was not started.")
        val warmup = darkWarmupFrames.coerceIn(0, 50)
        val warmed = if (darkFrameCount == null) {
            // The first RAW after the sensor leaves the viewfinder can still be unsettled.
            // Leave that frame out of the stack and the video. A meteor on a later frame is kept.
            val lightWarmup = if (builtPlan.stackingEnabled || builtPlan.timelapseEnabled) 1 else 0
            builtPlan.copy(
                warmupFrames = lightWarmup,
                frameCount = builtPlan.frameCount?.plus(lightWarmup),
            )
        } else {
            builtPlan.copy(
                frameCount = darkFrameCount + warmup,
                durationMs = null,
                integrateAsDark = true,
                keepAllRaw = false,
                keepStackedRaw = true,
                saveJpeg = false,
                timelapseEnabled = false,
                stackingEnabled = true,
                warmupFrames = warmup,
            )
        }
        // Freeze the processing route here. Later frames follow these flags and do not re-check.
        val route = resolveProcessRoute(
            safeCompute = warmed.safeCompute,
            exposureNs = warmed.exposureTimeNs,
            measured = store.readPhoneThroughput(),
            stacking = warmed.stackingEnabled && !warmed.integrateAsDark,
            timelapse = warmed.timelapseEnabled,
            cameraId = camera.cameraId,
            rawWidth = camera.selectedRaw?.width ?: 0,
            rawHeight = camera.selectedRaw?.height ?: 0,
        )
        val plan = warmed.copy(
            lightProcess = route.light,
            applySkyTurn = route.applySkyTurn,
            refineStars = route.refineStars,
            crispTimelapse = route.crispTimelapse,
        )
        stopRequested = false
        deviceLost = false
        unexpectedImages = 0
        var sessionDir: Path? = null
        var startedMs = 0L
        var darkSubtracted = false
        var encoder: TimelapseEncoder? = null
        var keepDevice = false
        System.gc()
        try {
            val opened = ensureCamera(openCameraId(plan.cameraId))
            selectLens(camera)
            val chars = characteristics ?: return CaptureRunResult.NotStarted("Camera characteristics were not available.")
            val raw = camera.selectedRaw ?: return CaptureRunResult.NotStarted("No RAW size is selected.")
            closeSession()
            closeReaders()
            startedMs = System.currentTimeMillis()
            sessionDir = store.allocateSession(
                Instant.ofEpochMilli(startedMs),
                zone,
                if (plan.integrateAsDark) "DarkMaster" else "Session",
            )
            val dir = sessionDir
            val outputs = openCaptureSession(opened, camera, plan, raw)
            val peekStill = !plan.stackingEnabled && !plan.timelapseEnabled && !plan.integrateAsDark
            // A single peek frame stays on one-shot capture so the camera JPEG can arrive with the RAW.
            val streamRaw = !jpegIsFrame &&
                !peekStill &&
                rawSurface != null &&
                plan.exposureMode == ExposureMode.MANUAL &&
                plan.exposureTimeNs != null &&
                camera.manualSensorSupported
            if (!streamRaw) keepViewfinder(opened, camera, settings)
            val jpegReady = jpegSurface != null
            val useStack = plan.integrateAsDark || plan.stackingEnabled ||
                (!plan.timelapseEnabled && !(plan.saveJpeg && jpegReady))
            activeCrop = cropRectFor(raw.width, raw.height, camera.cropFactor)
            val outWidth = activeCrop?.width ?: raw.width
            val outHeight = activeCrop?.height ?: raw.height
            val darkMatch = if (plan.integrateAsDark || (!plan.stackingEnabled && !plan.timelapseEnabled)) {
                null
            } else {
                resolveDark(
                    store.listDarks(),
                    plan.cameraId,
                    camera.cropFactor,
                    camera.cropBaseKey,
                    raw.width,
                    raw.height,
                    plan.exposureTimeNs ?: 0L,
                    plan.iso ?: 0,
                )
            }
            val darkRecord = darkMatch?.record
            var loadedDark = darkMatch?.let { match ->
                val matchCrop = match.crop
                val full = if (matchCrop != null) raw.width * raw.height else outWidth * outHeight
                val data = store.readFloatFile(
                    store.darksDir.resolve(match.record.id).resolve("master.f32"),
                    full,
                )
                if (data != null && matchCrop != null) cropFloats(data, raw.width, matchCrop) else data
            }
            val blackLevel = blackLevelOf(camera.blackLevelPattern)
            val darkCovered = loadedDark != null && darkLooksCovered(loadedDark, blackLevel, outWidth, outHeight)
            val darkFileMissing = darkMatch != null && loadedDark == null
            // Keep the master dark in 16-bit fixed point while capturing. The library file stays float.
            val darkSamples = if (darkCovered) loadedDark?.let { packDark(it) } else null
            loadedDark = null
            val calibrationNote = when {
                plan.integrateAsDark ->
                    if (plan.warmupFrames > 0) {
                        "This session builds a master dark. The first ${plan.warmupFrames} frames warm the sensor and are left out. Later frames are averaged and the source images are not saved."
                    } else {
                        "This session builds a master dark. Frames are averaged and the source images are not saved."
                    }
                !plan.stackingEnabled && plan.timelapseEnabled ->
                    if (darkRecord != null && darkSamples != null) {
                        "Timelapse only. Master dark ${darkRecord.id} is removed from each video frame. Frames are not stacked."
                    } else {
                        "Timelapse only. Each frame is saved into the video and is not stacked. No matching master dark was applied."
                    }
                !plan.stackingEnabled ->
                    "Astro stacking is off. One JPEG is saved and a dark is not used."
                darkRecord == null ->
                    "No master dark matches this lens, size, ISO, and exposure. The stack is not dark-subtracted."
                darkFileMissing ->
                    "Master dark ${darkRecord.id} matched, but the file could not be read. The stack is not dark-subtracted."
                !darkCovered ->
                    "Master dark ${darkRecord.id} matches, but it is brighter than a covered lens, so it was not subtracted. Cover the lens fully and capture the dark again."
                else ->
                    "Master dark ${darkRecord.id} is subtracted before alignment (${darkRecord.frameCount} dark frames, ISO ${darkRecord.iso})." +
                        if (darkMatch.crop != null) " It was cropped from the full-frame dark." else ""
            }
            encoder = if (plan.timelapseEnabled) {
                TimelapseEncoder(
                    dir.resolve("timelapse.mp4").toFile(),
                    com.meteorcam.session.analysis.timelapsePlaybackFpsFor(
                        plan.timelapsePlaybackFps,
                        plan.frameCount,
                    ),
                )
            } else {
                null
            }
            var posterSaved = false
            val frameOrientation = jpegOrientationDegrees(
                sensorOrientation = camera.sensorOrientationDegrees ?: 0,
                deviceRotation = deviceRotation(context),
                facingBack = camera.lensFacing != "FRONT",
            )
            val videoEncoder = encoder
            val gradeSmoothing = com.meteorcam.session.stack.AstroSmoothing()
            // Short exposures are noisy, so a few consecutive frames are averaged for each video frame.
            val exposureSeconds = (plan.exposureTimeNs ?: 0L) / 1e9
            val gradeTemporal = com.meteorcam.session.stack.TemporalMean(
                when {
                    exposureSeconds <= 1.0 -> 6
                    exposureSeconds <= 2.0 -> 4
                    exposureSeconds <= 4.0 -> 3
                    else -> 2
                },
                width = outWidth / 2,
            )
            val gradeWorkspace = if (videoEncoder == null) {
                null
            } else {
                com.meteorcam.camera.stack.TimelapseWorkspace(outWidth / 2, outHeight / 2).also { it.temporal = gradeTemporal }
            }
            val makeTimelapseFrame: ((ShortArray) -> com.meteorcam.camera.stack.GradedFrame?)? = if (videoEncoder == null) {
                null
            } else {
                { samples ->
                    binnedFramePixels(
                        samples,
                        outWidth,
                        outHeight,
                        camera.colorFilterArrangement,
                        frameOrientation,
                        blackLevel = blackLevel,
                        dark = darkSamples,
                        levelScale = levelScaleFor(camera.whiteLevel),
                        smoothing = gradeSmoothing,
                        temporal = gradeTemporal,
                        crisp = plan.crispTimelapse,
                        workspace = gradeWorkspace,
                    )
                }
            }
            val encodeTimelapseFrame: ((com.meteorcam.camera.stack.GradedFrame) -> Unit)? = if (videoEncoder == null) {
                null
            } else {
                { frame ->
                    if (!posterSaved && !useStack) {
                        val preview = dir.resolve(SessionLayout.MASTER_DIR).resolve("preview.jpg")
                        val bitmap = frame.toBitmap()
                        try {
                            store.writeAtomically(preview) { output ->
                                bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, output)
                            }
                        } finally {
                            bitmap.recycle()
                        }
                        posterSaved = true
                    }
                    videoEncoder.add(frame)
                }
            }
            val pixels = outWidth.toLong() * outHeight.toLong()
            val reservedBytes = captureReservedBytes(
                width = outWidth,
                height = outHeight,
                stacking = useStack,
                dark = darkSamples != null,
                timelapse = makeTimelapseFrame != null,
            )
            val queueFrames = safeBufferFrames(
                plan.processBufferFrames,
                pixels * 2L,
                reservedBytes,
                Runtime.getRuntime().maxMemory(),
            )
            val worker = if (useStack || makeTimelapseFrame != null) {
                StackWorker(
                    width = outWidth,
                    height = outHeight,
                    capacity = queueFrames,
                    dark = darkSamples,
                    align = plan.stackingEnabled && !plan.integrateAsDark,
                    maxUnalignedFrames = unalignedKeepFrames(plan.exposureTimeNs),
                    applyRotation = plan.applySkyTurn,
                    nearestTurn = nearestSkyTurn(plan.exposureTimeNs),
                    refineStars = plan.refineStars,
                    integrating = useStack,
                    makeFrame = makeTimelapseFrame,
                    encodeFrame = encodeTimelapseFrame,
                    workspace = gradeWorkspace,
                ).also { it.start() }
            } else {
                null
            }
            activeWorker = worker
            darkSubtracted = plan.stackingEnabled && darkSamples != null
            var manifest = SessionManifest(
                id = dir.fileName.toString(),
                directoryName = dir.fileName.toString(),
                startedAtEpochMs = startedMs,
                status = SessionStatus.RUNNING,
                plan = plan,
                rawRetention = if (plan.keepAllRaw) RawRetention.PRESERVE_ALL else RawRetention.TEMPORARY,
                sessionOutputs = outputs.description,
                notes = listOf(
                    when {
                        plan.keepAllRaw && useStack ->
                            "Keep every RAW is on. Each DNG is written, then the frame is also added to the running stack."
                        plan.keepAllRaw ->
                            "Keep every RAW is on. Each DNG is written to the session and copied to the gallery raw folder."
                        !useStack && !plan.timelapseEnabled ->
                            "Astro stacking is off. The camera JPEG is saved and the frame is not stacked."
                        !useStack ->
                            "Frames are encoded for the timelapse and are not added to a stack."
                        else ->
                            "Keep every RAW is off. Each frame is copied, offered to the video, then queued for the stack, and released. " +
                                "The stack queue holds $queueFrames frames. A full stack queue drops that frame from the stack and capture continues." +
                                    if (queueFrames < plan.processBufferFrames) {
                                        " The queue was shortened from ${plan.processBufferFrames} so this frame size stays inside memory."
                                    } else {
                                        ""
                                    }
                    },
                    calibrationNote,
                    "The viewfinder meters with auto exposure. Saved frames use the exposure and ISO selected when capture started.",
                ) + listOfNotNull(route.note) + (
                    if (!plan.integrateAsDark && plan.warmupFrames > 0) {
                        listOf("The first RAW is a settle frame. It is left out of the stack and the video. The next frame primes the video and is also encoded.")
                    } else {
                        emptyList()
                    }
                ) + outputs.notes,
            )
            store.writeManifest(dir, manifest)
            store.writeFrames(dir, FrameLog())
            val thermalStart = thermalLabel(context)
            val batteryStart = batteryPercent(context)
            val frames = mutableListOf<FrameRecord>()
            var bytesWritten = 0L
            var stopReason = StopReasons.USER
            publish(plan, manifest.id, frames, bytesWritten, startedMs, "Capture started.")
            val streamRun = if (streamRaw) {
                collectRepeating(
                    device = opened,
                    chars = chars,
                    camera = camera,
                    plan = plan,
                    settings = settings,
                    sessionDir = dir,
                    startedMs = startedMs,
                    worker = worker,
                    frames = frames,
                    manifest = manifest,
                    bytesWritten = bytesWritten,
                )
            } else {
                null
            }
            if (streamRun != null && streamRun.started) {
                stopReason = streamRun.stopReason
                bytesWritten = streamRun.bytesWritten
                manifest = streamRun.manifest
            } else {
            if (streamRun != null) manifest = streamRun.manifest
            if (streamRaw) keepViewfinder(opened, camera, settings)
            while (!stopRequested && !deviceLost) {
                val frameCount = plan.frameCount
                if (frameCount != null && frames.size >= frameCount) {
                    stopReason = StopReasons.FRAME_COUNT
                    break
                }
                val elapsed = System.currentTimeMillis() - startedMs
                val durationMs = plan.durationMs
                if (durationMs != null && elapsed >= durationMs) {
                    stopReason = StopReasons.DURATION
                    break
                }
                val nextSize = if (plan.keepAllRaw) {
                    frames.lastOrNull { it.success && it.fileSizeBytes > 0 }?.fileSizeBytes
                } else {
                    0L
                }
                val decision = evaluateStorage(
                    bytesWritten = bytesWritten,
                    nextFrameBytes = nextSize,
                    budgetBytes = plan.storageBudgetBytes,
                    usableDiskBytes = store.usableBytes(),
                )
                if (!decision.proceed) {
                    stopReason = decision.reason ?: StopReasons.STORAGE_BUDGET
                    manifest = manifest.copy(notes = manifest.notes + decision.notes)
                    break
                }
                if (previewGeneration.get() != sessionGeneration) {
                    closeSession()
                    val again = openCaptureSession(opened, camera, plan, raw)
                    session = again.session
                    keepViewfinder(opened, camera, settings)
                    manifest = manifest.copy(
                        sessionOutputs = again.description,
                        notes = manifest.notes + "Preview surface changed. The capture session was recreated." + again.notes,
                    )
                }
                val record = captureFrame(
                    device = opened,
                    chars = chars,
                    camera = camera,
                    plan = plan,
                    sessionDir = dir,
                    sequence = frames.size + 1,
                    worker = worker,
                )
                frames += record
                bytesWritten += record.fileSizeBytes
                manifest = manifest.copy(
                    bytesWritten = bytesWritten,
                    capturedFrames = frames.count { it.success },
                    failedFrames = frames.count { !it.success },
                )
                if (frames.size <= 4 || frames.size % 10 == 0) {
                    store.writeFrames(dir, FrameLog(frames = frames))
                    store.writeManifest(dir, manifest)
                }
                publish(plan, manifest.id, frames, bytesWritten, startedMs, record.failureReason)
                val outOfMemory = record.notes.any { it.contains("out of memory") }
                if (settings.problemSoundEnabled && (!record.success || outOfMemory)) {
                    sounds.problem(record.failureReason ?: "A frame was left out because the phone ran out of memory.")
                }
                if (deviceLost) {
                    stopReason = StopReasons.CAMERA_ERROR
                    break
                }
                val gapMs = if (plan.timelapseEnabled) {
                    com.meteorcam.session.analysis.timelapseGapMs(plan.timelapseFps, plan.exposureTimeNs)
                } else {
                    0L
                }
                var remaining = gapMs
                while (remaining > 0 && !stopRequested && !deviceLost) {
                    val step = minOf(remaining, 200L)
                    kotlinx.coroutines.delay(step)
                    remaining -= step
                }
            }
            }
            if (deviceLost) stopReason = StopReasons.CAMERA_ERROR
            store.writeFrames(dir, FrameLog(frames = frames))
            store.writeManifest(dir, manifest)
            if (settings.problemSoundEnabled && (stopReason == StopReasons.CAMERA_ERROR || frames.none { it.success })) {
                sounds.problem("The capture stopped. ${frames.count { it.success }} frames were saved.")
            } else if (settings.captureSoundEnabled && frames.any { it.success }) {
                sounds.shutter()
            }
            closeSession()
            closeReaders()
            keepDevice = true
            val handedWorker = activeWorker
            activeWorker = null
            return CaptureRunResult.Ready(
                SaveWork(
                    dir = dir,
                    plan = plan,
                    zone = zone,
                    startedMs = startedMs,
                    worker = handedWorker,
                    encoder = encoder,
                    frames = frames.toList(),
                    manifest = manifest,
                    bytesWritten = bytesWritten,
                    stopReason = stopReason,
                    thermalStart = thermalStart,
                    batteryStart = batteryStart,
                    rawWidth = outWidth,
                    rawHeight = outHeight,
                    darkSubtracted = darkSubtracted,
                    camera = camera,
                ),
            )
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            if (error is OutOfMemoryError) System.gc()
            Log.e(TAG, "Capture failed", error)
            sessionDir?.let { dir ->
                val worker = activeWorker
                val stackNotes = if (worker == null) {
                    listOf("No stack was saved.")
                } else {
                    runCatching {
                        writeStack(
                            dir,
                            plan,
                            zone,
                            if (startedMs > 0) startedMs else System.currentTimeMillis(),
                            worker,
                            emptyList(),
                            darkSubtracted,
                            camera,
                        )
                    }.getOrElse { listOf("The stack could not be saved: ${it.message}") }
                }
                runCatching { encoder?.finish() }
                val existing = store.readManifest(dir)
                if (existing != null && existing.status == SessionStatus.RUNNING) {
                    store.writeManifest(
                        dir,
                        existing.copy(
                            status = SessionStatus.FAILED,
                            stopReason = StopReasons.CAMERA_ERROR,
                            endedAtEpochMs = System.currentTimeMillis(),
                            notes = existing.notes + stackNotes + (error.message ?: error.javaClass.simpleName),
                        ),
                    )
                }
            }
            closeQuietly()
            onProgress(LiveCapture(phase = EnginePhase.IDLE, message = error.message))
            return CaptureRunResult.NotStarted(error.message ?: "Capture failed.")
        } finally {
            if (!keepDevice) {
                activeWorker?.finish()
                activeWorker = null
                closeQuietly()
            }
        }
    }

    internal suspend fun completeSave(work: SaveWork): CaptureRunResult.Finished {
        val encoder = work.encoder
        val worker = work.worker
        val dir = work.dir
        val plan = work.plan
        val videoFile = dir.resolve("timelapse.mp4").toFile()
        // Drain grading and encoding first. Closing the encoder earlier can cut the video off while frames are still being written.
        worker?.finish()
        // Then close the encoder before the preview. The codec buffers are no longer needed.
        val videoReady = encoder?.finish() == true
        val stackNotes = when {
            worker == null && !plan.timelapseEnabled -> publishStillJpeg(dir, work.frames, plan)
            worker == null -> listOf("No stack was built for this timelapse.")
            else -> writeStack(dir, plan, work.zone, work.startedMs, worker, work.frames, work.darkSubtracted, work.camera)
        }
        val timelapseNotes = when {
            encoder == null -> emptyList()
            videoReady -> {
                val saved = runCatching {
                    GalleryStore(context).publishVideo(plan.galleryRelativePath, "${dir.fileName}.mp4", videoFile)
                }.getOrNull()
                listOf(
                    if (saved != null) "Timelapse saved to $saved." else "Timelapse video is in the session folder.",
                )
            }
            else -> listOf("The timelapse video could not be encoded. The stacked preview was still saved when stacking was on.")
        }
        val manifest = work.manifest.copy(notes = work.manifest.notes + stackNotes + timelapseNotes)
        System.gc()
        return finish(
            manifest = manifest,
            frames = work.frames,
            plan = plan,
            startedMs = work.startedMs,
            stopReason = work.stopReason,
            thermalStart = work.thermalStart,
            batteryStart = work.batteryStart,
            rawWidth = work.rawWidth,
            rawHeight = work.rawHeight,
        )
    }

    private fun publish(
        plan: CapturePlan,
        sessionId: String,
        frames: List<FrameRecord>,
        bytesWritten: Long,
        startedMs: Long,
        message: String?,
    ) {
        val successes = frames.filter { it.success }
        val interval = successes.zipWithNext().lastOrNull()?.let { (a, b) ->
            val startTimestamp = a.sensorTimestampNs
            val endTimestamp = b.sensorTimestampNs
            if (startTimestamp != null && endTimestamp != null) {
                (endTimestamp - startTimestamp) / 1_000_000L
            } else {
                b.wallStartEpochMs - a.wallStartEpochMs
            }
        }
        val last = successes.lastOrNull()
        onProgress(
            LiveCapture(
                phase = EnginePhase.CAPTURING,
                message = message,
                elapsedMs = System.currentTimeMillis() - startedMs,
                captured = successes.size,
                failed = frames.count { !it.success },
                lastIntervalMs = interval,
                lastExposureNs = last?.actualExposureNs ?: plan.exposureTimeNs,
                lastIso = last?.actualIso ?: plan.iso,
                bytesWritten = bytesWritten,
                lastFileBytes = successes.lastOrNull()?.fileSizeBytes,
                usableDiskBytes = store.usableBytes().takeIf { it >= 0 },
                thermal = thermalLabel(context),
                batteryPercent = batteryPercent(context),
                sensorTemperature = last?.sensorTemperature
                    ?: "not advertised in available capture result keys",
                sessionId = sessionId,
                stackedFrames = activeWorker?.integrated ?: 0,
                stackSkipped = (activeWorker?.alignmentSkips ?: 0) + frames.count { it.success && !it.queuedForStack },
                stackQueued = activeWorker?.depth() ?: 0,
            ),
        )
    }

    private fun finish(
        manifest: SessionManifest,
        frames: List<FrameRecord>,
        plan: CapturePlan,
        startedMs: Long,
        stopReason: String,
        thermalStart: String?,
        batteryStart: Int?,
        rawWidth: Int = 0,
        rawHeight: Int = 0,
    ): CaptureRunResult.Finished {
        val end = System.currentTimeMillis()
        val status = when (stopReason) {
            StopReasons.USER -> SessionStatus.STOPPED
            StopReasons.CAMERA_ERROR -> SessionStatus.FAILED
            else -> SessionStatus.COMPLETED
        }
        val temperature = frames.lastOrNull { it.sensorTemperature != null }?.sensorTemperature
            ?: "not advertised in available capture result keys"
        val extraNotes = manifest.notes + sustainedCaptureNotes(end - startedMs) +
            if (unexpectedImages > 0) {
                listOf("$unexpectedImages image buffers arrived outside an active frame and were closed.")
            } else {
                emptyList()
            }
        val updated = manifest.copy(
            status = status,
            stopReason = stopReason,
            endedAtEpochMs = end,
            capturedFrames = frames.count { it.success },
            failedFrames = frames.count { !it.success },
            bytesWritten = frames.filter { it.success }.sumOf { it.fileSizeBytes },
            notes = extraNotes,
        )
        val benchmark = BenchmarkReport(
            sessionId = updated.id,
            cameraId = plan.cameraId,
            generatedAtEpochMs = end,
            plan = plan,
            stopReason = stopReason,
            wallDurationMs = end - startedMs,
            capturedFrames = updated.capturedFrames,
            failedFrames = updated.failedFrames,
            droppedFrames = updated.failedFrames,
            successfulFramesPerMinute = successfulFramesPerMinute(updated.capturedFrames, end - startedMs),
            timing = analyzeFrames(frames),
            exposure = exposureSummary(frames, plan.exposureTimeNs),
            iso = isoSummary(frames, plan.iso),
            storage = StorageSummary(
                bytesWritten = updated.bytesWritten,
                fileSizeBytes = com.meteorcam.session.analysis.longStats(frames.filter { it.success }.map { it.fileSizeBytes }),
                writeThroughputBytesPerSecond = writeThroughputBytesPerSecond(frames),
                usableDiskBytesAtEnd = store.usableBytes().takeIf { it >= 0 },
                budgetBytes = plan.storageBudgetBytes,
            ),
            thermalStart = thermalStart,
            thermalEnd = thermalLabel(context),
            batteryStartPercent = batteryStart,
            batteryEndPercent = batteryPercent(context),
            sensorTemperature = temperature,
            notes = extraNotes,
        )
        val text = BenchmarkReportText.render(benchmark)
        val dir = store.sessionsDir.resolve(updated.directoryName)
        val intervalNs = benchmark.timing.sensorIntervalNs.median
        val writeNs = if (plan.keepAllRaw) benchmark.timing.writeNs.median else null
        val measured = measurementFromFrames(frames, intervalNs, writeNs)
        if (measured != null) {
            store.writeFrameMeasurement(measured.copy(sizeMeasured = true))
        } else if (intervalNs != null && frames.any { it.success }) {
            val previous = store.readFrameMeasurement()
            if (previous != null && previous.sizeMeasured) {
                store.writeFrameMeasurement(previous.copy(sensorIntervalNs = intervalNs))
            } else {
                val bytes = com.meteorcam.session.analysis.assumedRawBytes(rawWidth, rawHeight)
                if (bytes > 0) {
                    store.writeFrameMeasurement(
                        com.meteorcam.session.model.FrameMeasurement(
                            fileBytes = bytes,
                            sensorIntervalNs = intervalNs,
                            sizeMeasured = false,
                        ),
                    )
                }
            }
        }
        store.writeManifest(dir, updated)
        store.writeBenchmark(dir, benchmark, text)
        return CaptureRunResult.Finished(updated, benchmark, text)
    }

    private fun publishStillJpeg(dir: Path, frames: List<FrameRecord>, plan: CapturePlan): List<String> {
        val relative = frames.firstOrNull { !it.jpegRelativePath.isNullOrEmpty() }?.jpegRelativePath
            ?: return listOf("Astro is off. The camera did not deliver a JPEG.")
        val source = dir.resolve(relative)
        if (!java.nio.file.Files.isRegularFile(source)) {
            return listOf("Astro is off. The JPEG file was missing.")
        }
        val bytes = java.nio.file.Files.readAllBytes(source)
        val preview = dir.resolve(SessionLayout.MASTER_DIR).resolve("preview.jpg")
        store.writeAtomically(preview) { output -> output.write(bytes) }
        val saved = runCatching {
            GalleryStore(context).publishJpeg(plan.galleryRelativePath, "${dir.fileName}.jpg", bytes)
        }.getOrNull()
        if (saved != null) store.writeGalleryLocation(dir, saved)
        return listOf(
            "Astro is off. One camera JPEG was saved.",
            if (saved != null) "Gallery copy saved to $saved." else "The gallery copy could not be saved.",
        )
    }

    private fun writeStack(
        dir: Path,
        plan: CapturePlan,
        zone: ZoneId,
        startedMs: Long,
        worker: StackWorker,
        frames: List<FrameRecord>,
        darkSubtracted: Boolean,
        camera: CameraCapability,
    ): List<String> {
        val finishStarted = System.nanoTime()
        val temporal = worker.temporal
        val stack = worker.finish()
        val streakNote = temporal?.streakNote()
        Log.i(TAG, "stack finish ${(System.nanoTime() - finishStarted) / 1_000_000} ms")
        val overflows = frames.count { it.success && !it.queuedForStack }
        if (!worker.integrating) {
            val notes = mutableListOf("Frames were encoded for the timelapse and were not stacked.")
            if (worker.gradeFailures > 0) {
                notes += "${worker.gradeFailures} frames could not be graded for the timelapse."
            }
            if (worker.timelapseDropped > 0) {
                notes += "${worker.timelapseDropped} frames were left out of the timelapse because processing fell behind."
            }
            streakNote?.let { notes += it }
            return notes
        }
        val notes = mutableListOf(
            "Stack integrated ${stack.integrated} frames. " +
                "${worker.alignmentSkips} frames were left out of the stack after star alignment could not agree on one shift. They stay in the timelapse. " +
                "$overflows frames missed a full queue and were not added.",
        )
        if (worker.workerErrors > 0) {
            notes += "${worker.workerErrors} frames failed inside the stacker and were not added."
        }
        if (worker.gradeFailures > 0) {
            notes += "${worker.gradeFailures} frames could not be graded for the timelapse."
        }
        if (worker.timelapseDropped > 0) {
            notes += "${worker.timelapseDropped} frames were left out of the timelapse because processing fell behind."
        }
        streakNote?.let { notes += it }
        notes += "Star lock broke ${stack.motionEvents} times. Those frames stayed in the timelapse."
        if (stack.integrated == 0) {
            notes += "No stack file was written."
            return notes
        }
        return try {
            if (plan.integrateAsDark) {
                val darkDir = store.allocateDark(Instant.ofEpochMilli(startedMs), zone)
                store.writeFloatFile(darkDir.resolve("master.f32"), stack.mean)
                val record = DarkRecord(
                    id = darkDir.fileName.toString(),
                    cameraId = plan.cameraId,
                    exposureNs = plan.exposureTimeNs ?: 0L,
                    iso = plan.iso ?: 0,
                    width = stack.width,
                    height = stack.height,
                    frameCount = stack.integrated,
                    createdAtEpochMs = startedMs,
                    lensLabel = camera.lensLabel,
                    sessionId = dir.fileName.toString(),
                )
                val quality = measureDarkQuality(
                    stack.mean,
                    blackLevelOf(camera.blackLevelPattern),
                    stack.width,
                    stack.height,
                )
                val rated = record.copy(
                    qualityScore = quality.score,
                    qualityNote = quality.noteWithFrames(stack.integrated),
                )
                store.writeDarkRecord(darkDir, rated)
                notes += "Master dark ${rated.id} saved from ${stack.integrated} frames at ${rated.width}x${rated.height}."
                notes += "Dark quality ${quality.score}/100, ${quality.label.lowercase()}."
                if (!darkLooksCovered(stack.mean, blackLevelOf(camera.blackLevelPattern), stack.width, stack.height)) {
                    notes += "This master dark is brighter than a covered lens. Cover the lens fully and capture it again."
                }
            } else {
                val record = StackRecord(
                    width = stack.width,
                    height = stack.height,
                    integratedFrames = stack.integrated,
                    darkSubtracted = darkSubtracted,
                    alignmentSkips = worker.alignmentSkips,
                    bufferOverflows = overflows,
                    previewRevision = 8,
                    motionEvents = stack.motionEvents,
                    heldFrames = stack.heldFrames,
                )
                store.writeStackRecord(dir, record)
                val turnDeg = stack.skyTurnRadians * 180f / Math.PI.toFloat()
                notes += "Sky turn stacked back by ${"%.2f".format(java.util.Locale.US, turnDeg)} deg."
                notes += "Sky turn resampled ${stack.rotatedFrames} frames."
                store.writeFloatFile(dir.resolve(SessionLayout.MASTER_DIR).resolve("stack.f32"), stack.mean)
                val preview = dir.resolve(SessionLayout.MASTER_DIR).resolve("preview.jpg")
                val previewStarted = System.nanoTime()
                System.gc()
                try {
                    writeStackPreview(
                        store,
                        preview,
                        stack.mean,
                        stack.width,
                        stack.height,
                        camera.colorFilterArrangement,
                        jpegOrientationDegrees(
                            sensorOrientation = camera.sensorOrientationDegrees ?: 0,
                            deviceRotation = deviceRotation(context),
                            facingBack = camera.lensFacing != "FRONT",
                        ),
                        levelScale = levelScaleFor(camera.whiteLevel),
                        blackLevel = blackLevelOf(camera.blackLevelPattern),
                        darkSubtracted = darkSubtracted,
                        releaseMean = { stack.releaseMean() },
                        colorMatrix = camera.daylightColorMatrix.ifEmpty { camera.colorMatrix },
                        forwardMatrix = camera.forwardMatrix,
                    )
                } catch (error: OutOfMemoryError) {
                    System.gc()
                    try {
                        writeStackPreview(
                            store,
                            preview,
                            stack.mean,
                            stack.width,
                            stack.height,
                            camera.colorFilterArrangement,
                            jpegOrientationDegrees(
                                sensorOrientation = camera.sensorOrientationDegrees ?: 0,
                                deviceRotation = deviceRotation(context),
                                facingBack = camera.lensFacing != "FRONT",
                            ),
                            levelScale = levelScaleFor(camera.whiteLevel),
                            blackLevel = blackLevelOf(camera.blackLevelPattern),
                            darkSubtracted = darkSubtracted,
                            fullResolution = false,
                            releaseMean = { stack.releaseMean() },
                            colorMatrix = camera.daylightColorMatrix.ifEmpty { camera.colorMatrix },
                            forwardMatrix = camera.forwardMatrix,
                        )
                    } catch (retry: Throwable) {
                        notes += "Stack preview was not written: ${retry.message}"
                    }
                } catch (error: Throwable) {
                    notes += "Stack preview was not written: ${error.message}"
                }
                Log.i(TAG, "stack preview ${(System.nanoTime() - previewStarted) / 1_000_000} ms")
                if (java.nio.file.Files.isRegularFile(preview)) {
                    val saved = runCatching {
                        GalleryStore(context).publishJpeg(
                            plan.galleryRelativePath,
                            "${dir.fileName}.jpg",
                            java.nio.file.Files.readAllBytes(preview),
                        )
                    }.getOrNull()
                    if (saved != null) {
                        store.writeGalleryLocation(dir, saved)
                        notes += "Gallery copy saved to $saved."
                    } else {
                        notes += "The gallery copy could not be saved."
                    }
                }
                val stackFile = dir.resolve(SessionLayout.MASTER_DIR).resolve("stack.f32")
                if (plan.keepStackedRaw || !java.nio.file.Files.isRegularFile(preview)) {
                    notes += "Running mean saved to ${SessionLayout.MASTER_DIR}/stack.f32 " +
                        if (darkSubtracted) "with the master dark removed." else "without a master dark."
                } else {
                    java.nio.file.Files.deleteIfExists(stackFile)
                    notes += "Stacked RAW was not kept. The preview JPEG is the finished still."
                }
            }
            notes
        } catch (error: Exception) {
            notes + "The stack file could not be written: ${error.message}"
        }
    }

    private suspend fun collectRepeating(
        device: CameraDevice,
        chars: CameraCharacteristics,
        camera: CameraCapability,
        plan: CapturePlan,
        settings: UserSettings,
        sessionDir: Path,
        startedMs: Long,
        worker: StackWorker?,
        frames: MutableList<FrameRecord>,
        manifest: SessionManifest,
        bytesWritten: Long,
    ): StreamRun {
        var reason = StopReasons.USER
        var bytes = bytesWritten
        var current = manifest
        var started = false
        val frameLimit = plan.frameCount
        val pump = RepeatingRawPump(handler)
        val holdNs = max(plan.exposureTimeNs ?: 0L, 500_000_000L) * 4 + 1_000_000_000L
        // A hung HAL never delivers a frame or a failure. Give up instead of waiting forever.
        val stallNs = max(plan.exposureTimeNs ?: 0L, 1_000_000_000L) * 6 + 30_000_000_000L
        var lastArrivalNs = System.nanoTime()
        fun take(record: FrameRecord) {
            frames += record
            bytes += record.fileSizeBytes
            current = current.copy(
                bytesWritten = bytes,
                capturedFrames = frames.count { it.success },
                failedFrames = frames.count { !it.success },
            )
            if (frames.size <= 4 || frames.size % 10 == 0) {
                store.writeFrames(sessionDir, FrameLog(frames = frames))
                store.writeManifest(sessionDir, current)
            }
            publish(plan, current.id, frames, bytes, startedMs, record.failureReason)
            val outOfMemory = record.notes.any { it.contains("out of memory") }
            if (settings.problemSoundEnabled && (!record.success || outOfMemory)) {
                sounds.problem(record.failureReason ?: "A frame was left out because the phone ran out of memory.")
            }
        }
        suspend fun accept(arrival: RepeatingRawPump.Arrival) {
            val record = when (arrival) {
                is RepeatingRawPump.Arrival.Frame -> {
                    val wait = if (arrival.startedAtNs > 0L && arrival.imageAtNs >= arrival.startedAtNs) {
                        arrival.imageAtNs - arrival.startedAtNs
                    } else {
                        0L
                    }
                    recordDeliveredFrame(
                        chars = chars,
                        camera = camera,
                        plan = plan,
                        sessionDir = sessionDir,
                        sequence = frames.size + 1,
                        worker = worker,
                        image = arrival.image,
                        result = arrival.result,
                        wallStart = arrival.startedWallMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        captureWaitNs = wait,
                        extraNotes = emptyList(),
                        sideJpeg = false,
                    )
                }
                is RepeatingRawPump.Arrival.Failed -> failureRecord(
                    sequence = frames.size + 1,
                    plan = plan,
                    reason = arrival.reason,
                    wallStart = arrival.startedWallMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                )
            }
            take(record)
        }
        try {
            val active = session
            val raw = rawSurface
            if (active != null && raw != null) {
                try {
                    pump.start(
                        session = active,
                        request = buildStillRequest(
                            device = device,
                            chars = chars,
                            camera = camera,
                            plan = plan,
                            stream = true,
                            frameDurationNs = streamFrameDurationNs(plan, camera),
                        ),
                        raw = raw,
                    ) { rawPump = pump }
                    started = true
                } catch (error: Exception) {
                    Log.e(TAG, "Continuous RAW did not start", error)
                    current = current.copy(
                        notes = current.notes +
                            "Continuous RAW did not start (${error.message}). Frames are taken one at a time.",
                    )
                }
            }
            if (started) {
                val streamNotes = mutableListOf(
                    "The viewfinder pauses for this run. The sensor keeps the selected exposure, and each RAW is collected when it arrives.",
                )
                if (plan.saveJpeg) {
                    streamNotes += "Continuous RAW does not write a separate JPEG for each frame."
                }
                current = current.copy(notes = current.notes + streamNotes)
                store.writeManifest(sessionDir, current)
                while (!deviceLost) {
                    if (stopRequested) {
                        reason = StopReasons.USER
                        break
                    }
                    if (frameLimit != null && frames.size >= frameLimit) {
                        reason = StopReasons.FRAME_COUNT
                        break
                    }
                    val elapsed = System.currentTimeMillis() - startedMs
                    val durationMs = plan.durationMs
                    if (durationMs != null && elapsed >= durationMs) {
                        reason = StopReasons.DURATION
                        break
                    }
                    val nextSize = if (plan.keepAllRaw) {
                        frames.lastOrNull { it.success && it.fileSizeBytes > 0 }?.fileSizeBytes
                    } else {
                        0L
                    }
                    val decision = evaluateStorage(
                        bytesWritten = bytes,
                        nextFrameBytes = nextSize,
                        budgetBytes = plan.storageBudgetBytes,
                        usableDiskBytes = store.usableBytes(),
                    )
                    if (!decision.proceed) {
                        reason = decision.reason ?: StopReasons.STORAGE_BUDGET
                        current = current.copy(notes = current.notes + decision.notes)
                        break
                    }
                    if (previewGeneration.get() != sessionGeneration) {
                        pump.finish { rawPump = null }
                        while (true) {
                            val pending = pump.poll(0) ?: break
                            val under = frameLimit == null || frames.size < frameLimit
                            when {
                                pending is RepeatingRawPump.Arrival.Frame && under -> accept(pending)
                                pending is RepeatingRawPump.Arrival.Frame -> pending.image.close()
                                pending is RepeatingRawPump.Arrival.Failed &&
                                    under &&
                                    !pending.reason.startsWith("Capture stopped") -> accept(pending)
                                else -> Unit
                            }
                        }
                        closeSession()
                        val rawSize = camera.selectedRaw
                        if (rawSize == null) {
                            reason = StopReasons.CAMERA_ERROR
                            break
                        }
                        val again = openCaptureSession(device, camera, plan, rawSize)
                        session = again.session
                        val restarted = session
                        val surface = rawSurface
                        if (restarted == null || surface == null) {
                            reason = StopReasons.CAMERA_ERROR
                            current = current.copy(notes = current.notes + "The capture session could not be reopened.")
                            break
                        }
                        pump.start(
                            session = restarted,
                            request = buildStillRequest(
                                device = device,
                                chars = chars,
                                camera = camera,
                                plan = plan,
                                stream = true,
                                frameDurationNs = streamFrameDurationNs(plan, camera),
                            ),
                            raw = surface,
                        ) { rawPump = pump }
                        current = current.copy(
                            sessionOutputs = again.description,
                            notes = current.notes + "Preview surface changed. The capture session was recreated.",
                        )
                    }
                    val dropped = pump.drainOverflow()
                    repeat(dropped) {
                        if (frameLimit != null && frames.size >= frameLimit) return@repeat
                        take(
                            failureRecord(
                                sequence = frames.size + 1,
                                plan = plan,
                                reason = "The processing queue was full. This frame was dropped and capture continued.",
                            ),
                        )
                    }
                    val arrival = pump.poll(200)
                    if (arrival == null) {
                        pump.expire(holdNs)
                        if (System.nanoTime() - lastArrivalNs > stallNs) {
                            reason = StopReasons.CAMERA_ERROR
                            current = current.copy(
                                notes = current.notes + "The camera stopped delivering frames. Capture was ended and the frames so far were kept.",
                            )
                            break
                        }
                        continue
                    }
                    accept(arrival)
                    lastArrivalNs = System.nanoTime()
                    if (deviceLost) {
                        reason = StopReasons.CAMERA_ERROR
                        break
                    }
                }
                if (deviceLost) reason = StopReasons.CAMERA_ERROR
            }
        } finally {
            pump.finish { rawPump = null }
            while (started) {
                val extra = pump.poll(0) ?: break
                val underLimit = frameLimit == null || frames.size < frameLimit
                when {
                    extra is RepeatingRawPump.Arrival.Frame && underLimit -> accept(extra)
                    extra is RepeatingRawPump.Arrival.Frame -> extra.image.close()
                    extra is RepeatingRawPump.Arrival.Failed &&
                        underLimit &&
                        !extra.reason.startsWith("Capture stopped") -> accept(extra)
                    else -> Unit
                }
            }
            while (true) {
                val leftover = pump.poll(0) ?: break
                if (leftover is RepeatingRawPump.Arrival.Frame) leftover.image.close()
            }
        }
        return StreamRun(started = started, stopReason = reason, manifest = current, bytesWritten = bytes)
    }

    private fun streamFrameDurationNs(plan: CapturePlan, camera: CameraCapability): Long {
        val exposure = plan.exposureTimeNs ?: 0L
        val minFrame = camera.selectedRaw?.minFrameDurationNs ?: 0L
        // With stacking on, every frame helps the stack, so the timelapse cadence must not slow capture.
        val paced = if (plan.timelapseEnabled && !plan.stackingEnabled && plan.timelapseFps > 0) {
            1_000_000_000L / plan.timelapseFps
        } else {
            0L
        }
        return max(max(exposure, minFrame), paced)
    }

    private suspend fun captureFrame(
        device: CameraDevice,
        chars: CameraCharacteristics,
        camera: CameraCapability,
        plan: CapturePlan,
        sessionDir: Path,
        sequence: Int,
        worker: StackWorker?,
    ): FrameRecord {
        val active = session ?: return failureRecord(sequence, plan, "SESSION_MISSING")
        val wallStart = System.currentTimeMillis()
        val waitStart = System.nanoTime()
        val exposureBudget = plan.exposureTimeNs ?: camera.exposureTimeMaxNs ?: 1_000_000_000L
        val stall = camera.selectedRaw?.stallDurationNs ?: 0L
        val timeoutMs = (exposureBudget + stall) / 1_000_000L + 15_000L
        val request = buildStillRequest(device, chars, camera, plan)
        val ready = try {
            awaitCapture(active, request, timeoutMs)
        } catch (timeout: TimeoutCancellationException) {
            return failureRecord(sequence, plan, "TIMEOUT", wallStart)
        } catch (error: Exception) {
            return failureRecord(sequence, plan, error.message ?: "CAPTURE_FAILED", wallStart)
        }
        if (ready == null) return failureRecord(sequence, plan, "TIMEOUT", wallStart)
        return recordDeliveredFrame(
            chars = chars,
            camera = camera,
            plan = plan,
            sessionDir = sessionDir,
            sequence = sequence,
            worker = worker,
            image = ready.image,
            result = ready.result,
            wallStart = wallStart,
            captureWaitNs = System.nanoTime() - waitStart,
            extraNotes = ready.notes,
            sideJpeg = true,
        )
    }

    private suspend fun recordDeliveredFrame(
        chars: CameraCharacteristics,
        camera: CameraCapability,
        plan: CapturePlan,
        sessionDir: Path,
        sequence: Int,
        worker: StackWorker?,
        image: Image,
        result: TotalCaptureResult,
        wallStart: Long,
        captureWaitNs: Long,
        extraNotes: List<String>,
        sideJpeg: Boolean,
    ): FrameRecord {
        val imageTimestamp = image.timestamp
        return try {
            val sensorTs = result.get(CaptureResult.SENSOR_TIMESTAMP)
            val notes = extraNotes.toMutableList()
            if (sensorTs != null && image.timestamp != sensorTs) {
                notes += "Image timestamp ${image.timestamp} did not match the sensor timestamp $sensorTs."
            }
            val primaryJpeg = image.format == ImageFormat.JPEG
            val warmup = sequence <= plan.warmupFrames
            if (warmup) {
                notes += if (plan.integrateAsDark) {
                    "Warm-up frame. It is not part of the master dark."
                } else {
                    "Settle frame. It is left out of the stack and the video."
                }
            }
            val queued = if (primaryJpeg || warmup) true else queueForStack(image, worker, notes)
            val jpegTimestamp = sensorTs ?: image.timestamp
            val writeDng = !primaryJpeg && plan.keepAllRaw && !plan.integrateAsDark && !warmup
            val dngPath = sessionDir.resolve(SessionLayout.RAW_DIR).resolve(rawFileName(sequence))
            val orientation = jpegOrientationDegrees(
                sensorOrientation = camera.sensorOrientationDegrees ?: 0,
                deviceRotation = deviceRotation(context),
                facingBack = camera.lensFacing != "FRONT",
            )
            val writeStart = System.nanoTime()
            var dngBytes = 0L
            var dngRelative: String? = null
            val inlineJpeg: Image? = if (primaryJpeg) image else null
            try {
                if (writeDng) {
                    store.writeAtomically(dngPath) { out ->
                        DngWriter.write(
                            characteristics = lensCharacteristics ?: chars,
                            result = lensPhysicalId?.let { result.physicalCameraResults[it] } ?: result,
                            image = image,
                            output = out,
                            orientationDegrees = orientation,
                            description = "MeteorCam ${sessionDir.fileName} frame $sequence",
                        )
                    }
                    dngBytes = java.nio.file.Files.size(dngPath)
                    dngRelative = "${SessionLayout.RAW_DIR}/${rawFileName(sequence)}"
                    val galleryName = "${sessionDir.fileName}_${rawFileName(sequence)}"
                    val published = GalleryStore(context).publishRaw(
                        plan.galleryRelativePath,
                        galleryName,
                        dngPath.toFile(),
                    )
                    if (published == null) notes += "The gallery RAW copy was not saved."
                }
            } finally {
                if (!primaryJpeg) image.close()
            }
            val jpeg = if (sideJpeg) {
                inlineJpeg ?: if (plan.saveJpeg && jpegSurface != null) takeJpeg(jpegTimestamp) else null
            } else {
                inlineJpeg
            }
            if (sideJpeg && plan.saveJpeg && jpeg == null) notes += "JPEG was not delivered for this frame."
            var jpegRelative: String? = null
            if (jpeg != null) {
                val jpegPath = sessionDir.resolve(SessionLayout.RAW_DIR).resolve(jpegFileName(sequence))
                try {
                    store.writeAtomically(jpegPath) { out ->
                        val buffer = jpeg.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        out.write(bytes)
                    }
                    jpegRelative = "${SessionLayout.RAW_DIR}/${jpegFileName(sequence)}"
                } catch (error: Exception) {
                    notes += "JPEG write failed: ${error.message}"
                } finally {
                    jpeg.close()
                }
            }
            val writeNs = System.nanoTime() - writeStart
            FrameRecord(
                sequenceNumber = sequence,
                cameraFrameNumber = result.frameNumber,
                cameraId = plan.cameraId,
                success = true,
                wallStartEpochMs = wallStart,
                wallEndEpochMs = System.currentTimeMillis(),
                requestedExposureNs = plan.exposureTimeNs,
                actualExposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                requestedIso = plan.iso,
                actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                postRawSensitivityBoost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST),
                sensorTimestampNs = sensorTs,
                imageTimestampNs = imageTimestamp,
                frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION),
                rollingShutterSkewNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
                focusDistanceDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                aperture = result.get(CaptureResult.LENS_APERTURE),
                awbMode = plan.awbMode,
                fileSizeBytes = dngBytes,
                dngRelativePath = dngRelative,
                jpegRelativePath = jpegRelative,
                writeDurationNs = writeNs,
                captureWaitNs = captureWaitNs,
                sensorTemperature = readSensorTemperature(chars, result),
                notes = notes,
                queuedForStack = queued,
            )
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            runCatching { image.close() }
            if (error is OutOfMemoryError) System.gc()
            failureRecord(sequence, plan, "FRAME_FAILED: ${error.message}", wallStart)
        }
    }

    private fun queueForStack(
        image: Image,
        worker: StackWorker?,
        notes: MutableList<String>,
    ): Boolean {
        if (worker == null) return true
        val crop = activeCrop
        val sizeMismatch = if (crop == null) {
            image.width != worker.width || image.height != worker.height
        } else {
            image.width < crop.x + crop.width || image.height < crop.y + crop.height ||
                crop.width != worker.width || crop.height != worker.height
        }
        if (sizeMismatch) {
            notes += "RAW size ${image.width}x${image.height} did not match the stack."
            return false
        }
        val samples = try {
            copyRawSamples(image, crop, worker.obtainSamples())
        } catch (error: OutOfMemoryError) {
            System.gc()
            try {
                copyRawSamples(image, crop, worker.obtainSamples())
            } catch (retry: OutOfMemoryError) {
                android.util.Log.e(TAG, "Skipped a frame that could not be copied", retry)
                notes += "This frame was left out because the phone ran out of memory. Capture continued."
                System.gc()
                return false
            }
        }
        var videoOk = false
        var stackOk = false
        // Without this hold the grader could finish and free the copy before the stack takes it.
        worker.holdSamples(samples)
        if (worker.gradesFrames) {
            videoOk = worker.offerTimelapse(samples)
            if (!videoOk) {
                notes += "The video queue was full. This frame was left out of the timelapse, and capture continued."
            }
        }
        if (worker.integrating) {
            val stackRoom = worker.depth() < worker.capacity || worker.waitForRoom(120L)
            stackOk = stackRoom && worker.offer(samples, 80L)
            if (!stackOk) {
                notes += "The stack queue was full. This frame was left out of the stack, and capture continued."
            }
        }
        worker.doneWithSamples(samples)
        if (!videoOk && !stackOk) return false
        return if (worker.integrating) stackOk else videoOk
    }

    private suspend fun takeJpeg(timestamp: Long): Image? {
        val deadline = System.nanoTime() + 400_000_000L
        val fallbackAfter = System.nanoTime() + 120_000_000L
        while (System.nanoTime() < deadline) {
            jpegByTimestamp.remove(timestamp)?.let { return it }
            if (System.nanoTime() >= fallbackAfter && jpegByTimestamp.isNotEmpty()) break
            delay(16)
        }
        jpegByTimestamp.remove(timestamp)?.let { return it }
        val key = jpegByTimestamp.keys.minOrNull() ?: return null
        return jpegByTimestamp.remove(key)
    }

    private suspend fun awaitCapture(
        session: CameraCaptureSession,
        request: CaptureRequest,
        timeoutMs: Long,
    ): ReadyFrame? = withTimeout(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            val slot = FrameSlot(cont)
            activeSlot.set(slot)
            cont.invokeOnCancellation {
                synchronized(slot) {
                    if (!slot.resumed) {
                        slot.resumed = true
                        slot.image?.close()
                        slot.image = null
                    }
                }
                activeSlot.compareAndSet(slot, null)
            }
            try {
                session.capture(
                    request,
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult,
                        ) {
                            deliverResult(slot, result)
                        }

                        override fun onCaptureFailed(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: CaptureFailure,
                        ) {
                            val reason = when (failure.reason) {
                                CaptureFailure.REASON_FLUSHED -> "CAPTURE_FLUSHED"
                                else -> "CAPTURE_FAILED"
                            }
                            deliverFailure(slot, reason)
                        }

                        override fun onCaptureBufferLost(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            target: Surface,
                            frameNumber: Long,
                        ) {
                            if (target == rawSurface) {
                                deliverFailure(slot, "RAW_BUFFER_LOST")
                            } else {
                                synchronized(slot) {
                                    slot.sideNotes += "A non-RAW output lost its buffer. The RAW frame was kept."
                                }
                            }
                        }
                    },
                    handler,
                )
            } catch (error: Exception) {
                activeSlot.compareAndSet(slot, null)
                cont.failIfActive(error)
            }
        }
    }

    private fun deliverResult(slot: FrameSlot, result: TotalCaptureResult) {
        val ready = synchronized(slot) {
            if (slot.resumed) return
            slot.result = result
            takeReady(slot)
        }
        resumeSlot(slot, ready)
    }

    private fun deliverFailure(slot: FrameSlot, reason: String) {
        val ready = synchronized(slot) {
            if (slot.resumed) return
            slot.failure = reason
            takeReady(slot)
        }
        resumeSlot(slot, ready)
    }

    private fun takeReady(slot: FrameSlot): ReadyFrame? {
        val failure = slot.failure
        if (failure != null) {
            slot.image?.close()
            slot.image = null
            slot.resumed = true
            activeSlot.compareAndSet(slot, null)
            return null
        }
        val image = slot.image
        val result = slot.result
        if (image == null || result == null) return null
        slot.image = null
        slot.resumed = true
        activeSlot.compareAndSet(slot, null)
        return ReadyFrame(image, result, slot.sideNotes.toList())
    }

    private fun resumeSlot(slot: FrameSlot, ready: ReadyFrame?) {
        if (!slot.resumed) {
            ready?.image?.close()
            return
        }
        if (ready != null) {
            slot.cont.resumeOrDispose(ready) { it.image.close() }
        } else if (slot.failure != null) {
            slot.cont.failIfActive(IllegalStateException(slot.failure))
        }
    }

    private val rawListener = ImageReader.OnImageAvailableListener { reader ->
        val image = try {
            reader.acquireNextImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return@OnImageAvailableListener
        val pump = rawPump
        if (pump != null) {
            pump.onImage(image)
            return@OnImageAvailableListener
        }
        val slot = activeSlot.get()
        if (slot == null) {
            image.close()
            unexpectedImages += 1
            return@OnImageAvailableListener
        }
        val ready = synchronized(slot) {
            if (slot.resumed) {
                image.close()
                null
            } else {
                if (slot.image != null) image.close() else slot.image = image
                takeReady(slot)
            }
        }
        if (ready != null || slot.resumed) resumeSlot(slot, ready)
    }

    private val jpegListener = ImageReader.OnImageAvailableListener { reader ->
        val image = try {
            reader.acquireNextImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return@OnImageAvailableListener
        if (jpegIsFrame) {
            deliverFrameImage(image)
        } else {
            val previous = jpegByTimestamp.put(image.timestamp, image)
            previous?.close()
        }
    }

    private fun deliverFrameImage(image: Image) {
        val slot = activeSlot.get()
        if (slot == null) {
            image.close()
            unexpectedImages += 1
            return
        }
        val ready = synchronized(slot) {
            if (slot.resumed) {
                image.close()
                null
            } else {
                if (slot.image != null) image.close() else slot.image = image
                takeReady(slot)
            }
        }
        if (ready != null || slot.resumed) resumeSlot(slot, ready)
    }

    private suspend fun openCaptureSession(
        device: CameraDevice,
        camera: CameraCapability,
        plan: CapturePlan,
        raw: com.meteorcam.session.model.StreamSize,
    ): OpenedOutputs {
        closeReaders()
        jpegIsFrame = false
        val previewSize = camera.selectedPreview
        val singleStill = plan.saveJpeg && !plan.stackingEnabled && !plan.integrateAsDark && !plan.timelapseEnabled && !plan.keepAllRaw
        if (plan.saveJpeg) {
            val jpeg = com.meteorcam.session.analysis.chooseLargest(camera.jpegSizes)
            if (jpeg != null) {
                jpegReader = ImageReader.newInstance(jpeg.width, jpeg.height, ImageFormat.JPEG, 2).also {
                    it.setOnImageAvailableListener(jpegListener, handler)
                }
                jpegSurface = jpegReader!!.surface
            }
        }
        val preview = previewSize?.let { currentPreviewSurface(it.width, it.height) }
        val jpegGroups = if (singleStill && jpegSurface != null) {
            listOf(listOfNotNull(jpegSurface, preview), listOfNotNull(jpegSurface)).filter { it.isNotEmpty() }.distinct()
        } else {
            emptyList()
        }
        var lastError: Exception? = null
        for (surfaces in jpegGroups) {
            try {
                return configuredOutputs(device, surfaces, previewSize, preview, raw)
            } catch (error: TimeoutCancellationException) {
                lastError = error
                Log.w(TAG, "JPEG session configuration failed for ${surfaces.size} outputs", error)
                delay(200)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                lastError = error
                Log.w(TAG, "JPEG session configuration failed for ${surfaces.size} outputs", error)
                delay(200)
            }
        }
        rawReader = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, 5).also {
            it.setOnImageAvailableListener(rawListener, handler)
        }
        rawSurface = rawReader!!.surface
        val groups = buildList {
            add(listOfNotNull(rawSurface, jpegSurface, preview))
            if (jpegSurface != null) add(listOfNotNull(rawSurface, preview))
            add(listOfNotNull(rawSurface))
        }.distinct()
        for (surfaces in groups) {
            try {
                return configuredOutputs(device, surfaces, previewSize, preview, raw, lastError)
            } catch (error: TimeoutCancellationException) {
                lastError = error
                Log.w(TAG, "Session configuration failed for ${surfaces.size} outputs", error)
                delay(200)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                lastError = error
                Log.w(TAG, "Session configuration failed for ${surfaces.size} outputs", error)
                delay(200)
            }
        }
        throw lastError ?: IllegalStateException("No capture session could be configured.")
    }

    private suspend fun configuredOutputs(
        device: CameraDevice,
        surfaces: List<Surface>,
        previewSize: com.meteorcam.session.model.StreamSize?,
        preview: Surface?,
        raw: com.meteorcam.session.model.StreamSize,
        earlier: Exception? = null,
    ): OpenedOutputs {
        val created = createSession(device, surfaces)
        session = created
        sessionGeneration = previewGeneration.get()
        boundPreview = preview?.takeIf { it in surfaces }
        val description = surfaces.joinToString(" + ") { surface ->
            when (surface) {
                rawSurface -> "RAW ${raw.width}x${raw.height}"
                jpegSurface -> "JPEG"
                else -> "preview ${previewSize?.width}x${previewSize?.height}"
            }
        }
        val notes = mutableListOf<String>()
        if (rawSurface != null && rawSurface !in surfaces) {
            rawReader?.close()
            rawReader = null
            rawSurface = null
            notes += "Astro is off. This frame is the camera JPEG, without a RAW copy."
        }
        jpegIsFrame = jpegSurface != null && jpegSurface in surfaces && rawSurface == null
        if (jpegSurface != null && jpegSurface !in surfaces) {
            notes += "JPEG was requested, but this session did not accept RAW+JPEG. JPEG files were not written."
            jpegReader?.close()
            jpegReader = null
            jpegSurface = null
            jpegIsFrame = false
        }
        earlier?.let { notes += "An earlier session configuration failed: ${it.message}" }
        if (jpegIsFrame) notes += "Astro is off. This frame is the camera JPEG, without a RAW copy."
        return OpenedOutputs(created, description, notes)
    }

    private suspend fun ensureCamera(cameraId: String): CameraDevice {
        val current = device
        if (current != null && openId == cameraId && !deviceLost) return current
        closeQuietly()
        deviceLost = false
        val opened = openCamera(cameraId)
        device = opened
        openId = cameraId
        characteristics = cameraManager.getCameraCharacteristics(cameraId)
        return opened
    }

    private suspend fun openCamera(cameraId: String): CameraDevice = suspendCancellableCoroutine { cont ->
        try {
            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cont.resumeOrDispose(camera) { it.close() }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        deviceLost = true
                        camera.close()
                        if (device === camera) {
                            device = null
                            openId = null
                        }
                        cont.failIfActive(CameraAccessException(CameraAccessException.CAMERA_DISCONNECTED))
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        deviceLost = true
                        camera.close()
                        if (device === camera) {
                            device = null
                            openId = null
                        }
                        cont.failIfActive(CameraAccessException(error))
                    }
                },
                handler,
            )
        } catch (error: Exception) {
            cont.failIfActive(error)
        }
    }

    private suspend fun createSession(device: CameraDevice, surfaces: List<Surface>): CameraCaptureSession =
        withTimeout(15_000) {
            suspendCancellableCoroutine { cont ->
                configureCont = cont
                closeSignal = CompletableDeferred()
                cont.invokeOnCancellation {
                    if (configureCont === cont) configureCont = null
                }
                try {
                    device.createCaptureSession(
                        android.hardware.camera2.params.SessionConfiguration(
                            android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                            surfaces.map { surface ->
                                android.hardware.camera2.params.OutputConfiguration(surface).also { config ->
                                    lensPhysicalId?.let { config.setPhysicalCameraId(it) }
                                }
                            },
                            { command -> handler.post(command) },
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    val waiting = configureCont
                                    configureCont = null
                                    if (waiting == null) {
                                        session.close()
                                    } else {
                                        waiting.resumeOrDispose(session) { it.close() }
                                    }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    session.close()
                                    val waiting = configureCont
                                    configureCont = null
                                    waiting?.failIfActive(
                                        IllegalStateException("Capture session configuration was rejected."),
                                    )
                                }

                                override fun onClosed(session: CameraCaptureSession) {
                                    closeSignal?.complete(Unit)
                                }
                            },
                        ),
                    )
                } catch (error: Exception) {
                    configureCont = null
                    cont.failIfActive(error)
                }
            }
        }

    private fun keepViewfinder(device: CameraDevice, camera: CameraCapability, settings: UserSettings) {
        val active = session
        val surface = boundPreview
        if (active == null || surface == null) {
            viewfinderRepeating = false
            return
        }
        try {
            val request = buildPreviewRequest(device, camera, settings, surface)
            active.setRepeatingRequest(request, previewMeterCallback, handler)
            viewfinderRepeating = true
        } catch (error: Exception) {
            viewfinderRepeating = false
            Log.w(TAG, "The viewfinder could not stay running during capture", error)
        }
    }

    private suspend fun closeSession() {
        viewfinderRepeating = false
        val current = session ?: return
        session = null
        val signal = closeSignal ?: CompletableDeferred<Unit>().also { it.complete(Unit) }
        current.close()
        try {
            withTimeout(3_000) { signal.await() }
        } catch (_: TimeoutCancellationException) {
            Log.w(TAG, "Timed out waiting for the capture session to close.")
        }
    }

    private fun buildPreviewRequest(
        device: CameraDevice,
        camera: CameraCapability,
        settings: UserSettings,
        surface: Surface,
    ): CaptureRequest {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        builder.addTarget(surface)
        val shutterAuto = com.meteorcam.session.analysis.shutterFollowsScene(settings)
        val isoAuto = com.meteorcam.session.analysis.isoFollowsScene(settings)
        val lockedExposure = resolveExposureNs(
            settings.copy(shutterAuto = false, isoAuto = false, exposureMode = ExposureMode.MANUAL),
            camera,
        )
        val showManual = !shutterAuto && !isoAuto &&
            lockedExposure != null &&
            lockedExposure <= PREVIEW_MANUAL_LIMIT_NS
        applyControls(
            builder = builder,
            camera = camera,
            mode = if (showManual) ExposureMode.MANUAL else ExposureMode.AUTOMATIC,
            exposureNs = if (showManual) lockedExposure else null,
            iso = if (showManual) settings.iso else null,
            focus = settings.focusDiopters,
            focusAuto = settings.focusAuto,
            awb = settings.awbMode,
            still = false,
        )
        return builder.build()
    }

    private val previewMeterCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
            if (exposure == publishedExposureNs && iso == publishedIso) return
            publishedExposureNs = exposure
            publishedIso = iso
            onViewMeter?.invoke(ViewMeter(exposure, iso))
        }
    }

    private fun buildStillRequest(
        device: CameraDevice,
        chars: CameraCharacteristics,
        camera: CameraCapability,
        plan: CapturePlan,
        stream: Boolean = false,
        frameDurationNs: Long? = null,
    ): CaptureRequest {
        val template = if (plan.exposureMode == ExposureMode.MANUAL && camera.manualSensorSupported) {
            CameraDevice.TEMPLATE_MANUAL
        } else {
            CameraDevice.TEMPLATE_STILL_CAPTURE
        }
        val builder = device.createCaptureRequest(template)
        rawSurface?.let { builder.addTarget(it) }
        if (!stream && plan.saveJpeg) jpegSurface?.let { builder.addTarget(it) }
        if (!stream && !viewfinderRepeating) boundPreview?.let { builder.addTarget(it) }
        applyControls(
            builder = builder,
            camera = camera,
            mode = plan.exposureMode,
            exposureNs = plan.exposureTimeNs,
            iso = plan.iso,
            focus = plan.focusDistanceDiopters,
            focusAuto = plan.focusAuto,
            awb = plan.awbMode,
            still = true,
        )
        val minFrame = camera.selectedRaw?.minFrameDurationNs ?: 0L
        val exposureNs = plan.exposureTimeNs
        val duration = frameDurationNs ?: if (exposureNs != null) max(exposureNs, minFrame) else null
        if (duration != null) {
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, duration)
        }
        if (stream) {
            builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_MANUAL)
            if (chars.availableCaptureRequestKeys?.contains(CaptureRequest.CONTROL_ENABLE_ZSL) == true) {
                builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
            }
        }
        val scientific = plan.stackingEnabled || plan.integrateAsDark || plan.timelapseEnabled || plan.keepAllRaw
        if (scientific) setProcessingOff(builder, chars)
        if (plan.saveJpeg) {
            builder.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            val degrees = jpegOrientationDegrees(
                sensorOrientation = camera.sensorOrientationDegrees ?: 0,
                deviceRotation = deviceRotation(context),
                facingBack = camera.lensFacing != "FRONT",
            )
            builder.set(CaptureRequest.JPEG_ORIENTATION, degrees)
        }
        return builder.build()
    }

    private fun applyControls(
        builder: CaptureRequest.Builder,
        camera: CameraCapability,
        mode: ExposureMode,
        exposureNs: Long?,
        iso: Int?,
        focus: Float,
        focusAuto: Boolean,
        awb: String,
        still: Boolean,
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(
            CaptureRequest.CONTROL_CAPTURE_INTENT,
            if (still) CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE else CameraMetadata.CONTROL_CAPTURE_INTENT_PREVIEW,
        )
        val af = afModeFor(camera, focusAuto)
        builder.set(CaptureRequest.CONTROL_AF_MODE, af)
        builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
        disableStabilization(builder)
        if (af == CameraMetadata.CONTROL_AF_MODE_OFF && camera.focusRequestKeyPresent) {
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
        }
        awbModeFromName(awb)?.let { builder.set(CaptureRequest.CONTROL_AWB_MODE, it) }
        when (mode) {
            ExposureMode.MANUAL -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                exposureNs?.let { builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, it) }
                iso?.let { builder.set(CaptureRequest.SENSOR_SENSITIVITY, it) }
            }
            ExposureMode.HYBRID -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                if (Build.VERSION.SDK_INT >= 36 && camera.hybridExposureSupported) {
                    applyExposurePriority(builder, exposureNs)
                }
            }
            ExposureMode.AUTOMATIC -> builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        }
        val array = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (array != null) builder.set(CaptureRequest.SCALER_CROP_REGION, array)
        val zoomKeys = characteristics?.availableCaptureRequestKeys
        if (zoomKeys?.contains(CaptureRequest.CONTROL_ZOOM_RATIO) == true) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, if (!still && camera.cropFactor > 1) lensZoom else 1f)
        } else if (!still && camera.cropFactor > 1 && array != null) {
            // Android 10 has no zoom-ratio key. A centered crop keeps the 2x viewfinder on that path.
            val cropW = array.width() / camera.cropFactor
            val cropH = array.height() / camera.cropFactor
            val left = array.left + (array.width() - cropW) / 2
            val top = array.top + (array.height() - cropH) / 2
            builder.set(
                CaptureRequest.SCALER_CROP_REGION,
                android.graphics.Rect(left, top, left + cropW, top + cropH),
            )
        }
    }

    private fun selectLens(camera: CameraCapability) {
        lensKey = camera.cameraId
        lensPhysicalId = camera.physicalId
        lensZoom = camera.lensZoom
        lensCharacteristics = camera.physicalId?.let {
            runCatching { cameraManager.getCameraCharacteristics(it) }.getOrNull()
        }
    }

    @RequiresApi(36)
    private fun applyExposurePriority(builder: CaptureRequest.Builder, exposureNs: Long?) {
        builder.set(
            CaptureRequest.CONTROL_AE_PRIORITY_MODE,
            CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY,
        )
        exposureNs?.let { builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, it) }
    }

    private fun afModeFor(camera: CameraCapability, focusAuto: Boolean): Int {
        if (!focusAuto) return CameraMetadata.CONTROL_AF_MODE_OFF
        val name = when {
            "CONTINUOUS_PICTURE" in camera.afModes -> "CONTINUOUS_PICTURE"
            "AUTO" in camera.afModes -> "AUTO"
            else -> "OFF"
        }
        return afModeFromName(name) ?: CameraMetadata.CONTROL_AF_MODE_OFF
    }

    private fun setProcessingOff(builder: CaptureRequest.Builder, chars: CameraCharacteristics) {
        setModeIfListed(
            builder,
            chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
            CameraMetadata.NOISE_REDUCTION_MODE_OFF,
            CaptureRequest.NOISE_REDUCTION_MODE,
        )
        setModeIfListed(
            builder,
            chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES),
            CameraMetadata.EDGE_MODE_OFF,
            CaptureRequest.EDGE_MODE,
        )
        setModeIfListed(
            builder,
            chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES),
            CameraMetadata.HOT_PIXEL_MODE_OFF,
            CaptureRequest.HOT_PIXEL_MODE,
        )
        if (chars.availableCaptureRequestKeys.any { it.name.contains("blackLevel.lock") || it.name.endsWith("BLACK_LEVEL_LOCK") }) {
            builder.set(CaptureRequest.BLACK_LEVEL_LOCK, true)
        }
    }

    /** Star frames stay still only when the lens and the video path are not shifting the image. */
    private fun disableStabilization(builder: CaptureRequest.Builder) {
        val chars = characteristics ?: return
        val keys = chars.availableCaptureRequestKeys ?: return
        if (keys.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE)) {
            setModeIfListed(
                builder,
                chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            )
        }
        if (keys.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE)) {
            setModeIfListed(
                builder,
                chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            )
        }
    }

    private fun setModeIfListed(
        builder: CaptureRequest.Builder,
        available: IntArray?,
        mode: Int,
        key: CaptureRequest.Key<Int>,
    ) {
        if (available != null && mode in available) builder.set(key, mode)
    }

    private fun currentPreviewSurface(width: Int, height: Int): Surface? {
        val ui = previewSurface
        if (ui != null && ui.isValid) {
            return ui
        }
        val existing = offscreenSurface
        if (existing != null && existing.isValid) return existing
        val texture = android.graphics.SurfaceTexture(false)
        texture.setDefaultBufferSize(width, height)
        offscreenTexture?.release()
        offscreenTexture = texture
        val surface = Surface(texture)
        offscreenSurface = surface
        return surface
    }

    private fun failureRecord(
        sequence: Int,
        plan: CapturePlan,
        reason: String,
        wallStart: Long = System.currentTimeMillis(),
    ) = FrameRecord(
        sequenceNumber = sequence,
        cameraId = plan.cameraId,
        success = false,
        failureReason = reason,
        wallStartEpochMs = wallStart,
        wallEndEpochMs = System.currentTimeMillis(),
        requestedExposureNs = plan.exposureTimeNs,
        requestedIso = plan.iso,
        awbMode = plan.awbMode,
    )

    /** Delivers [value], or disposes it when this waiter already finished or was cancelled. */
    private fun <T> CancellableContinuation<T>.resumeOrDispose(value: T, dispose: (T) -> Unit) {
        try {
            resume(value) { _, _, _ -> dispose(value) }
        } catch (_: IllegalStateException) {
            dispose(value)
        }
    }

    private fun CancellableContinuation<*>.failIfActive(error: Throwable) {
        try {
            resumeWithException(error)
        } catch (_: IllegalStateException) {
            // The waiter already finished, timed out, or was cancelled.
        }
    }

    private fun closeReaders() {
        rawReader?.close()
        rawReader = null
        rawSurface = null
        jpegReader?.close()
        jpegReader = null
        jpegSurface = null
        jpegByTimestamp.values.forEach { it.close() }
        jpegByTimestamp.clear()
    }

    private suspend fun closeQuietly() {
        runCatching { closeSession() }
        closeReaders()
        device?.close()
        device = null
        openId = null
        offscreenSurface?.release()
        offscreenSurface = null
        offscreenTexture?.release()
        offscreenTexture = null
    }

    suspend fun releaseCamera() {
        closeQuietly()
    }

    private data class FrameSlot(
        val cont: CancellableContinuation<ReadyFrame>,
    ) {
        var image: Image? = null
        var result: TotalCaptureResult? = null
        var failure: String? = null
        var resumed: Boolean = false
        val sideNotes = mutableListOf<String>()
    }

    private data class ReadyFrame(
        val image: Image,
        val result: TotalCaptureResult,
        val notes: List<String> = emptyList(),
    )

    private data class StreamRun(
        val started: Boolean,
        val stopReason: String,
        val manifest: SessionManifest,
        val bytesWritten: Long,
    )

    private data class OpenedOutputs(
        val session: CameraCaptureSession,
        val description: String,
        val notes: List<String>,
    )

    private companion object {
        const val TAG = "MeteorCam"
        /** Longer locks stay off the viewfinder so a multi-second exposure does not freeze the preview. */
        const val PREVIEW_MANUAL_LIMIT_NS = 100_000_000L
    }
}
