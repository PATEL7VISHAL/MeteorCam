package com.meteorcam.camera.capture

import android.content.Context
import android.content.Intent
import com.meteorcam.camera.benchmark.PhoneProbe
import com.meteorcam.camera.benchmark.ProbeOutcome
import com.meteorcam.camera.dng.jpegOrientationDegrees
import com.meteorcam.camera.gallery.GalleryStore
import com.meteorcam.camera.inspect.CapabilityInspector
import com.meteorcam.camera.stack.writeStackPreview
import com.meteorcam.session.analysis.ViewMeter
import com.meteorcam.session.analysis.applyViewMeter
import com.meteorcam.session.analysis.clampViewMeter
import com.meteorcam.session.analysis.buildPlan
import com.meteorcam.session.analysis.formatDuration
import com.meteorcam.session.analysis.isoFollowsScene
import com.meteorcam.session.analysis.sessionSpace
import com.meteorcam.session.analysis.lockIso
import com.meteorcam.session.analysis.lockShutter
import com.meteorcam.session.analysis.lockedCaptureSettings
import com.meteorcam.session.analysis.shutterFollowsScene
import com.meteorcam.session.analysis.snapSettings
import com.meteorcam.session.model.DarkRecord
import com.meteorcam.session.model.ExposureMode
import com.meteorcam.session.model.FrameMeasurement
import com.meteorcam.session.model.RunChoice
import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.DeviceCapabilityReport
import com.meteorcam.session.model.SessionSummary
import com.meteorcam.session.model.SessionLayout
import com.meteorcam.session.model.PhoneThroughput
import com.meteorcam.session.model.UserSettings
import com.meteorcam.session.report.CapabilityReportText
import com.meteorcam.session.storage.MeteorStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Job
import java.nio.file.Path
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference

interface CaptureHost {
    val captureCoordinator: CaptureCoordinator
}

class CaptureCoordinator(private val context: Context) {
    private val cameraManager = context.getSystemService(android.hardware.camera2.CameraManager::class.java)
    val store = MeteorStore(meteorRoot(context))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val previewRebuild = Mutex()
    private val pending = AtomicReference<PendingCapture?>(null)

    private val _settings = MutableStateFlow(UserSettings())
    val settings: StateFlow<UserSettings> = _settings.asStateFlow()
    private val _settingsNote = MutableStateFlow<String?>(null)
    val settingsNote: StateFlow<String?> = _settingsNote.asStateFlow()
    private val _capability = MutableStateFlow<DeviceCapabilityReport?>(null)
    val capability: StateFlow<DeviceCapabilityReport?> = _capability.asStateFlow()
    private val _fit = MutableStateFlow<com.meteorcam.session.analysis.DeviceFit?>(null)
    val fit: StateFlow<com.meteorcam.session.analysis.DeviceFit?> = _fit.asStateFlow()
    private val _capabilityText = MutableStateFlow<String?>(null)
    val capabilityText: StateFlow<String?> = _capabilityText.asStateFlow()
    private val _benchmarkText = MutableStateFlow<String?>(null)
    val benchmarkText: StateFlow<String?> = _benchmarkText.asStateFlow()
    private val _capture = MutableStateFlow(LiveCapture())
    val capture: StateFlow<LiveCapture> = _capture.asStateFlow()
    private val _sessions = MutableStateFlow<List<SessionSummary>>(emptyList())
    val sessions: StateFlow<List<SessionSummary>> = _sessions.asStateFlow()
    private val _diskBytes = MutableStateFlow<Long?>(null)
    val diskBytes: StateFlow<Long?> = _diskBytes.asStateFlow()
    private val _viewMeter = MutableStateFlow<ViewMeter?>(null)
    val viewMeter: StateFlow<ViewMeter?> = _viewMeter.asStateFlow()
    private val _frameMeasurement = MutableStateFlow<FrameMeasurement?>(null)
    val frameMeasurement: StateFlow<FrameMeasurement?> = _frameMeasurement.asStateFlow()
    private val _presets = MutableStateFlow<List<com.meteorcam.session.analysis.QuickPreset>>(emptyList())
    val presets: StateFlow<List<com.meteorcam.session.analysis.QuickPreset>> = _presets.asStateFlow()

    private val _darks = MutableStateFlow<List<DarkRecord>>(emptyList())
    val darks: StateFlow<List<DarkRecord>> = _darks.asStateFlow()
    private val _galleryNote = MutableStateFlow<String?>(null)
    val galleryNote: StateFlow<String?> = _galleryNote.asStateFlow()
    private val _saving = MutableStateFlow(false)
    val saving: StateFlow<Boolean> = _saving.asStateFlow()
    private val _hostVisible = MutableStateFlow(false)
    val hostVisible: StateFlow<Boolean> = _hostVisible.asStateFlow()
    private val _throughput = MutableStateFlow<PhoneThroughput?>(null)
    val throughput: StateFlow<PhoneThroughput?> = _throughput.asStateFlow()
    private val _probeMessage = MutableStateFlow<String?>(null)
    val probeMessage: StateFlow<String?> = _probeMessage.asStateFlow()
    private val _probing = MutableStateFlow(false)
    val probing: StateFlow<Boolean> = _probing.asStateFlow()
    private var previewRefresh: Job? = null

    @Volatile var notificationText: ((String) -> Unit)? = null

    private val engine = CameraEngine(context, cameraManager, store) { live ->
        _capture.value = if (live.phase == EnginePhase.PREVIEW) {
            _capture.value.copy(phase = EnginePhase.PREVIEW, message = live.message)
        } else {
            live
        }
        if (live.phase == EnginePhase.CAPTURING) {
            notificationText?.invoke(
                "${live.captured} saved, ${live.failed} failed, ${formatDuration(live.elapsedMs)}",
            )
        }
    }

    init {
        engine.onViewMeter = { meter ->
            val camera = selectedCamera()
            val clamped = if (camera != null) clampViewMeter(meter, camera) else meter
            val current = _viewMeter.value
            val moved = current == null ||
                current.iso != clamped.iso ||
                kotlin.math.abs(current.exposureTimeNs - clamped.exposureTimeNs) > current.exposureTimeNs / 12
            if (moved) _viewMeter.value = clamped
        }
    }

    val rootPath: String get() = store.root.toAbsolutePath().toString()

    fun start() {
        store.prepare()
        val recovery = store.recoverInterrupted(System.currentTimeMillis())
        _settings.value = store.readSettings()
        _capabilityText.value = store.readCapabilityText()
        _benchmarkText.value = store.latestBenchmarkText()
        _sessions.value = store.listSessions()
        _diskBytes.value = store.usableBytes().takeIf { it >= 0 }
        _frameMeasurement.value = store.readFrameMeasurement() ?: store.measurementFromSavedSessions()?.also {
            store.writeFrameMeasurement(it)
        }
        _darks.value = store.listDarks()
        _presets.value = store.readQuickPresets().orEmpty()
        _throughput.value = store.readPhoneThroughput()
        ensureGalleryFolder()
        if (recovery.interruptedIds.isNotEmpty()) {
            val count = recovery.interruptedIds.size
            _capture.value = LiveCapture(
                message = "Marked $count interrupted session(s). RAW files were kept.",
            )
            if (_settings.value.problemSoundEnabled) {
                engine.playProblem(
                    if (count == 1) "A session was interrupted. RAW files were kept."
                    else "$count sessions were interrupted. RAW files were kept.",
                )
            }
        }
    }

    fun runPhoneBenchmark() {
        if (_probing.value) return
        if (_capture.value.phase == EnginePhase.CAPTURING) return
        val camera = _capability.value?.cameras?.firstOrNull { it.cameraId == _settings.value.cameraId && it.error == null }
            ?: _capability.value?.cameras?.firstOrNull { it.error == null }
        if (camera == null) {
            _probeMessage.value = "The camera report is not ready, so this phone was not timed."
            return
        }
        _probing.value = true
        _probeMessage.value = "Measuring this phone…"
        scope.launch {
            try {
                when (val outcome = PhoneProbe.measure(
                    context,
                    camera,
                    _frameMeasurement.value?.sensorIntervalNs,
                ) { status -> _probeMessage.value = status }) {
                    is ProbeOutcome.Measured -> {
                        store.writePhoneThroughput(outcome.throughput)
                        _throughput.value = outcome.throughput
                        _probeMessage.value = null
                    }
                    is ProbeOutcome.Failed -> _probeMessage.value = outcome.message
                }
            } finally {
                _probing.value = false
            }
        }
    }

    fun inspect() {
        scope.launch {
            val report = CapabilityInspector(cameraManager).inspect()
            val text = CapabilityReportText.render(report)
            store.writeCapability(report, text)
            _capability.value = report
            _capabilityText.value = text
            val base = report.cameras.firstOrNull {
                it.cameraId == report.defaultCameraId && it.error == null
            } ?: report.cameras.firstOrNull { it.error == null }
            if (base != null) {
                val generated = com.meteorcam.session.analysis.generateQuickPresets(base)
                val merged = com.meteorcam.session.analysis.mergeQuickPresets(_presets.value, generated)
                if (merged != _presets.value) {
                    store.writeQuickPresets(merged)
                    _presets.value = merged
                }
            }
            val snap = snapSettings(_settings.value, report.cameras, report.defaultCameraId)
            if (snap.settings != _settings.value) {
                _settings.value = snap.settings
                store.writeSettings(snap.settings)
            }
            _settingsNote.value = snap.note
            refreshFit(report)
            val camera = selectedCamera()
            val meter = _viewMeter.value
            if (camera != null && meter != null) {
                _viewMeter.value = clampViewMeter(meter, camera)
            }
            refreshFiles()
            maybeStartBenchmark()
        }
    }

    private fun maybeStartBenchmark() {
        val camera = selectedCamera() ?: return
        val raw = camera.selectedRaw ?: return
        val measured = _throughput.value
        val current = measured != null &&
            measured.schemaVersion >= com.meteorcam.session.analysis.PHONE_THROUGHPUT_SCHEMA &&
            measured.cameraId == camera.cameraId &&
            measured.rawWidth == raw.width &&
            measured.rawHeight == raw.height &&
            measured.fullFrameNs > 0L
        if (!current) runPhoneBenchmark()
    }

    fun refreshFit(report: DeviceCapabilityReport? = _capability.value) {
        if (report == null) return
        val activityManager = context.getSystemService(android.app.ActivityManager::class.java)
        val gles = activityManager?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
        val ramInfo = android.app.ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(ramInfo)
        val fit = com.meteorcam.session.analysis.evaluateDeviceFit(
            sdkInt = android.os.Build.VERSION.SDK_INT,
            heapBytes = Runtime.getRuntime().maxMemory(),
            glesVersion = gles,
            cameras = report.cameras,
            totalRamBytes = ramInfo.totalMem.takeIf { it > 0L },
            freeStorageBytes = store.usableBytes().takeIf { it >= 0L },
        )
        _fit.value = fit
        if (!fit.astroReady && _settings.value.astroEnabled) {
            _settings.value = _settings.value.copy(astroEnabled = false)
            store.writeSettings(_settings.value)
        }
    }

    fun addQuickPreset(preset: com.meteorcam.session.analysis.QuickPreset) {
        val updated = _presets.value + preset
        _presets.value = updated
        scope.launch { store.writeQuickPresets(updated) }
    }

    fun removeQuickPreset(id: String) {
        val updated = _presets.value.filterNot { it.id == id }
        _presets.value = updated
        scope.launch { store.writeQuickPresets(updated) }
    }

    fun updateSettings(
        persist: Boolean = true,
        refreshPreview: Boolean = false,
        transform: (UserSettings) -> UserSettings,
    ) {
        val updated = transform(_settings.value)
        _settings.value = updated
        _settingsNote.value = null
        if (persist) scope.launch { store.writeSettings(updated) }
        if (refreshPreview) refreshPreviewSoon()
    }

    fun ensureGalleryFolder() {
        scope.launch {
            val path = com.meteorcam.session.model.GalleryLocation.sanitize(_settings.value.galleryRelativePath)
            val ready = GalleryStore(context).ensureFolder(path)
            _galleryNote.value = if (ready) {
                "Gallery folder ready: $path and $path/raw"
            } else {
                "Could not create $path yet. Saving a photo will try again."
            }
        }
    }

    fun sessionPreviewPath(sessionId: String): String =
        store.sessionsDir.resolve(sessionId).resolve("master_stack").resolve("preview.jpg").toString()

    fun sessionStackRecord(sessionId: String) =
        store.readStackRecord(store.sessionsDir.resolve(sessionId))

    fun sessionGalleryLocation(sessionId: String): String? =
        store.readGalleryLocation(store.sessionsDir.resolve(sessionId))

    /**
     * Rewrites older gray, sideways stack previews from the saved mean.
     * Returns true when a file changed.
     */
    suspend fun rebuildColorPreviews(): Boolean = previewRebuild.withLock {
        withContext(Dispatchers.IO) {
        val report = _capability.value ?: store.readCapability() ?: return@withContext false
        var changed = false
        for (session in store.listSessions()) {
            val dir = store.sessionsDir.resolve(session.manifest.directoryName)
            val record = store.readStackRecord(dir) ?: continue
            if (record.previewRevision >= 4 || record.width < 2 || record.height < 2) continue
            val samples = store.readFloatFile(
                dir.resolve(SessionLayout.MASTER_DIR).resolve("stack.f32"),
                record.width * record.height,
            ) ?: continue
            val camera = report.cameras.firstOrNull { it.cameraId == session.manifest.plan.cameraId } ?: continue
            val preview = dir.resolve(SessionLayout.MASTER_DIR).resolve("preview.jpg")
            val wrote = runCatching {
                writeStackPreview(
                    store,
                    preview,
                    samples,
                    record.width,
                    record.height,
                    camera.colorFilterArrangement,
                    jpegOrientationDegrees(
                        sensorOrientation = camera.sensorOrientationDegrees ?: 0,
                        deviceRotation = deviceRotation(context),
                        facingBack = camera.lensFacing != "FRONT",
                    ),
                    blackLevel = com.meteorcam.session.stack.blackLevelOf(camera.blackLevelPattern),
                    darkSubtracted = record.darkSubtracted,
                    colorMatrix = camera.daylightColorMatrix.ifEmpty { camera.colorMatrix },
                    forwardMatrix = camera.forwardMatrix,
                )
            }.isSuccess
            if (!wrote || !java.nio.file.Files.isRegularFile(preview)) continue
            store.writeStackRecord(dir, record.copy(previewRevision = 4))
            val gallery = store.readGalleryLocation(dir)
            if (gallery != null) {
                runCatching {
                    val file = java.io.File(android.os.Environment.getExternalStorageDirectory(), gallery)
                    if (file.isFile) file.writeBytes(java.nio.file.Files.readAllBytes(preview))
                }
            }
            changed = true
        }
            changed
        }
    }

    fun exportDark(id: String) {
        if (_capture.value.phase == EnginePhase.CAPTURING) return
        val dark = _darks.value.firstOrNull { it.id == id } ?: return
        scope.launch {
            val master = store.darksDir.resolve(dark.id).resolve("master.f32")
            val samples = store.readFloatFile(master, dark.width * dark.height)
            if (samples == null) {
                _galleryNote.value = "This master dark has no RAW plane to save."
                return@launch
            }
            val camera = _capability.value?.cameras?.firstOrNull { it.cameraId == dark.cameraId }
            val tmp = java.io.File(context.cacheDir, "${dark.id}.dng")
            try {
                tmp.outputStream().use { output ->
                    com.meteorcam.session.stack.writeBayerDng(
                        output = output,
                        samples = samples,
                        width = dark.width,
                        height = dark.height,
                        cfa = camera?.colorFilterArrangement,
                        blackLevel = com.meteorcam.session.stack.blackLevelOf(camera?.blackLevelPattern),
                        whiteLevel = camera?.whiteLevel ?: 65535,
                        cameraModel = "MeteorCam",
                        description = "MeteorCam master dark ${dark.id}",
                        colorMatrix = camera?.colorMatrix.orEmpty(),
                    )
                }
                val saved = GalleryStore(context).publishRaw(
                    _settings.value.galleryRelativePath,
                    "${dark.id}.dng",
                    tmp,
                )
                _galleryNote.value = if (saved == null) {
                    "The gallery could not save this master dark."
                } else {
                    "Saved RAW to $saved"
                }
            } catch (error: Exception) {
                _galleryNote.value = "The master dark RAW could not be written: ${error.message ?: error.javaClass.simpleName}"
            } finally {
                tmp.delete()
            }
        }
    }

    fun deleteDark(id: String) {
        if (_capture.value.phase == EnginePhase.CAPTURING) return
        val dark = _darks.value.firstOrNull { it.id == id } ?: return
        scope.launch {
            val linked = linkedDarkSessions(dark)
            for (name in linked) {
                val dir = store.sessionsDir.resolve(name)
                val gallery = store.readGalleryLocation(dir)
                if (gallery != null) {
                    runCatching { GalleryStore(context).deletePublished(gallery) }
                }
                store.deleteSession(name)
            }
            store.deleteDark(dark.id)
            refreshFiles()
        }
    }

    private fun linkedDarkSessions(dark: DarkRecord): List<String> {
        val names = mutableListOf<String>()
        if (dark.sessionId.isNotEmpty()) names += dark.sessionId
        for (session in store.listSessions()) {
            val manifest = session.manifest
            if (!manifest.plan.integrateAsDark && !manifest.directoryName.startsWith("DarkMaster")) continue
            val notes = manifest.notes.joinToString(" ")
            val sameRun = manifest.plan.cameraId == dark.cameraId &&
                manifest.plan.iso == dark.iso &&
                manifest.plan.exposureTimeNs == dark.exposureNs &&
                kotlin.math.abs(manifest.startedAtEpochMs - dark.createdAtEpochMs) < 5 * 60_000L
            if (notes.contains(dark.id) || sameRun) names += manifest.directoryName
        }
        return names.distinct()
    }

    fun deleteSessions(ids: List<String>) {
        if (_capture.value.phase == EnginePhase.CAPTURING) return
        val names = ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (names.isEmpty()) return
        scope.launch {
            for (name in names) {
                val dir = store.sessionsDir.resolve(name)
                val gallery = store.readGalleryLocation(dir)
                if (gallery != null) {
                    runCatching { GalleryStore(context).deletePublished(gallery) }
                }
                store.deleteSession(name)
            }
            refreshFiles()
        }
    }

    fun saveSessionToGallery(sessionId: String) {
        scope.launch {
            val dir = store.sessionsDir.resolve(sessionId)
            val preview = dir.resolve("master_stack").resolve("preview.jpg")
            if (!java.nio.file.Files.isRegularFile(preview)) {
                _galleryNote.value = "This session has no preview image yet."
                return@launch
            }
            val saved = GalleryStore(context).publishJpeg(
                _settings.value.galleryRelativePath,
                "$sessionId.jpg",
                java.nio.file.Files.readAllBytes(preview),
            )
            if (saved == null) {
                _galleryNote.value = "The gallery could not save this image."
            } else {
                store.writeGalleryLocation(dir, saved)
                _galleryNote.value = "Saved to $saved"
            }
        }
    }

    suspend fun sessionMedia(sessionId: String): com.meteorcam.camera.finetune.SessionMedia =
        withContext(Dispatchers.IO) {
            com.meteorcam.camera.finetune.FineTuneEngine(context, store)
                .resolveMedia(sessionId, _settings.value.galleryRelativePath)
        }

    suspend fun fineTunePreview(
        sessionId: String,
        source: com.meteorcam.camera.finetune.FineTuneSource,
        strength: com.meteorcam.session.stack.FineTuneStrength,
    ): android.graphics.Bitmap? = withContext(Dispatchers.IO) {
        val session = store.readManifest(store.sessionsDir.resolve(sessionId))
        val camera = _capability.value?.cameras?.firstOrNull { it.cameraId == session?.plan?.cameraId }
            ?: selectedCamera()
        com.meteorcam.camera.finetune.FineTuneEngine(context, store).preview(
            sessionId,
            _settings.value.galleryRelativePath,
            source,
            strength,
            camera,
            deviceRotation(context),
        )
    }

    suspend fun fineTuneTimelapseHint(sessionId: String): com.meteorcam.camera.finetune.TimelapseTuneHint? =
        withContext(Dispatchers.IO) {
            com.meteorcam.camera.finetune.FineTuneEngine(context, store)
                .timelapseHint(sessionId, _settings.value.galleryRelativePath)
        }

    suspend fun exportFineTune(
        sessionId: String,
        source: com.meteorcam.camera.finetune.FineTuneSource,
        strength: com.meteorcam.session.stack.FineTuneStrength,
        onProgress: (com.meteorcam.camera.finetune.FineTuneProgress) -> Unit = {},
    ): com.meteorcam.camera.finetune.FineTuneExport = withContext(Dispatchers.IO) {
        if (_capture.value.phase == EnginePhase.CAPTURING) {
            return@withContext com.meteorcam.camera.finetune.FineTuneExport(
                emptyList(),
                "Wait until capture finishes before exporting.",
            )
        }
        val session = store.readManifest(store.sessionsDir.resolve(sessionId))
        val camera = _capability.value?.cameras?.firstOrNull { it.cameraId == session?.plan?.cameraId }
            ?: selectedCamera()
        val result = com.meteorcam.camera.finetune.FineTuneEngine(context, store).export(
            sessionId,
            _settings.value.galleryRelativePath,
            source,
            strength,
            camera,
            deviceRotation(context),
            onProgress,
        )
        _galleryNote.value = result.message
        result
    }

    fun exportStackedRaw(sessionId: String) {
        if (_capture.value.phase == EnginePhase.CAPTURING) return
        scope.launch {
            val session = store.readManifest(store.sessionsDir.resolve(sessionId))
            val camera = _capability.value?.cameras?.firstOrNull { it.cameraId == session?.plan?.cameraId }
                ?: selectedCamera()
            val result = withContext(Dispatchers.IO) {
                com.meteorcam.camera.finetune.FineTuneEngine(context, store).exportStackedRaw(
                    sessionId,
                    _settings.value.galleryRelativePath,
                    camera,
                    deviceRotation(context),
                )
            }
            _galleryNote.value = result.message
        }
    }

    private fun refreshPreviewSoon() {
        previewRefresh?.cancel()
        previewRefresh = scope.launch {
            delay(160)
            if (!mutex.tryLock()) return@launch
            try {
                if (!_hostVisible.value || pending.get() != null || _capture.value.phase == EnginePhase.CAPTURING) return@launch
                val camera = selectedCamera() ?: return@launch
                engine.refreshPreviewControls(camera, _settings.value)
            } finally {
                mutex.unlock()
            }
        }
    }

    fun selectedCamera(): CameraCapability? {
        val id = _settings.value.cameraId ?: return null
        return _capability.value?.cameras?.firstOrNull { it.cameraId == id && it.error == null }
    }

    fun setExposureFromView(): Boolean {
        val camera = selectedCamera()
        val meter = _viewMeter.value
        if (camera == null || meter == null) {
            _settingsNote.value = "The viewfinder has not metered the scene yet."
            return false
        }
        val snap = applyViewMeter(_settings.value, camera, meter)
        _settingsNote.value = snap.note
        if (!snap.applied) return false
        _settings.value = snap.settings
        scope.launch { store.writeSettings(snap.settings) }
        refreshPreviewSoon()
        return true
    }

    fun requestCapture() {
        if (_capture.value.phase == EnginePhase.CAPTURING || pending.get() != null) return
        val camera = selectedCamera()
        val live = _settings.value
        val meter = _viewMeter.value
        val needsMeter = shutterFollowsScene(live) || isoFollowsScene(live)
        if (needsMeter && meter == null) {
            _capture.value = _capture.value.copy(message = "The viewfinder has not metered the scene yet.")
            return
        }
        val settings = lockedCaptureSettings(live, meter)
        val built = buildPlan(settings, camera)
        if (!built.accepted || camera == null) {
            _capture.value = _capture.value.copy(message = built.reason ?: "Capture was not started.")
            return
        }
        val plan = built.plan
        if (plan != null) {
            val measured = _frameMeasurement.value
            _diskBytes.value = store.usableBytes().takeIf { it >= 0 }
            val raw = camera.selectedRaw
            val measuredBytes = measured?.takeIf { it.sizeMeasured }?.fileBytes?.takeIf { it > 0 }
            val frameBytes = measuredBytes
                ?: if (raw != null) {
                    com.meteorcam.session.analysis.assumedRawBytes(raw.width, raw.height)
                } else {
                    0L
                }
            val space = sessionSpace(
                frameCount = plan.frameCount,
                durationMs = plan.durationMs,
                pipelineLowerBoundNs = plan.exposureTimeNs?.let { exposure ->
                    maxOf(exposure, raw?.minFrameDurationNs ?: 0L) + (raw?.stallDurationNs ?: 0L)
                },
                measuredIntervalNs = measured?.sensorIntervalNs,
                frameBytes = frameBytes,
                measuredSize = measuredBytes != null,
                budgetBytes = plan.storageBudgetBytes,
                usableDiskBytes = _diskBytes.value,
                keepAllRaw = plan.keepAllRaw,
                untilStop = plan.stackingEnabled && !plan.timelapseEnabled && settings.runChoice == RunChoice.UNTIL_STOP,
                bufferFrames = plan.processBufferFrames,
                rawWidth = raw?.width ?: 0,
                rawHeight = raw?.height ?: 0,
            )
            if (!space.allowed) {
                _capture.value = _capture.value.copy(message = space.reason)
                return
            }
        }
        val exposure = plan?.exposureTimeNs
        val planIso = plan?.iso
        if (exposure != null && planIso != null) _lastLight.value = exposure to planIso
        pending.set(PendingCapture(camera, settings, darkFrameCount = null))
        context.startForegroundService(Intent(context, CaptureService::class.java))
    }

    private val _lastLight = MutableStateFlow<Pair<Long, Int>?>(null)

    fun requestDarkCapture(
        frameCount: Int,
        exposureNs: Long? = null,
        iso: Int? = null,
        warmupFrames: Int = 0,
        cameraId: String? = null,
    ) {
        if (_capture.value.phase == EnginePhase.CAPTURING || pending.get() != null) return
        if (frameCount !in 1..300) {
            _capture.value = _capture.value.copy(message = "A dark uses between 1 and 300 frames.")
            return
        }
        if (warmupFrames !in 0..50) {
            _capture.value = _capture.value.copy(message = "Warm-up uses between 0 and 50 frames.")
            return
        }
        val camera = cameraId?.let { id ->
            _capability.value?.cameras?.firstOrNull { it.cameraId == id && it.error == null }
        } ?: selectedCamera()
        val live = _settings.value
        val meter = _viewMeter.value
        val chosen = if (exposureNs != null && iso != null) {
            lockIso(lockShutter(live, exposureNs), iso)
        } else {
            live
        }
        val needsMeter = exposureNs == null && (shutterFollowsScene(chosen) || isoFollowsScene(chosen))
        if (needsMeter && meter == null) {
            _capture.value = _capture.value.copy(message = "The viewfinder has not metered the scene yet.")
            return
        }
        // A covered lens drives the meter to a different shutter and ISO, so auto values come from the last light capture.
        val last = _lastLight.value
        var base = chosen
        if (needsMeter) {
            if (last == null) {
                _capture.value = _capture.value.copy(
                    message = "Set a manual shutter and ISO, or take one light capture first, so the dark matches it.",
                )
                return
            }
            if (shutterFollowsScene(base)) base = lockShutter(base, last.first)
            if (isoFollowsScene(base)) base = lockIso(base, last.second)
        }
        val settings = lockedCaptureSettings(base, meter).let { locked ->
            if (camera != null) locked.copy(cameraId = camera.cameraId) else locked
        }
        val built = buildPlan(settings, camera)
        val plan = built.plan
        val exposure = plan?.exposureTimeNs
        if (!built.accepted || camera == null || plan == null || exposure == null || plan.iso == null) {
            _capture.value = _capture.value.copy(
                message = built.reason ?: "Set a manual exposure and ISO before capturing a dark.",
            )
            return
        }
        val measured = _frameMeasurement.value
        _diskBytes.value = store.usableBytes().takeIf { it >= 0 }
        val raw = camera.selectedRaw
        val measuredBytes = measured?.takeIf { it.sizeMeasured }?.fileBytes?.takeIf { it > 0 }
        val frameBytes = measuredBytes
            ?: if (raw != null) com.meteorcam.session.analysis.assumedRawBytes(raw.width, raw.height) else 0L
        val space = sessionSpace(
            frameCount = frameCount + warmupFrames,
            durationMs = null,
            pipelineLowerBoundNs = maxOf(exposure, raw?.minFrameDurationNs ?: 0L) + (raw?.stallDurationNs ?: 0L),
            measuredIntervalNs = measured?.sensorIntervalNs,
            frameBytes = frameBytes,
            measuredSize = measuredBytes != null,
            budgetBytes = plan.storageBudgetBytes,
            usableDiskBytes = _diskBytes.value,
            keepAllRaw = false,
            untilStop = false,
            bufferFrames = plan.processBufferFrames,
            rawWidth = raw?.width ?: 0,
            rawHeight = raw?.height ?: 0,
        )
        if (!space.allowed) {
            _capture.value = _capture.value.copy(message = space.reason)
            return
        }
        pending.set(PendingCapture(camera, settings, darkFrameCount = frameCount, darkWarmupFrames = warmupFrames))
        context.startForegroundService(Intent(context, CaptureService::class.java))
    }

    fun onServiceStarted() {
        val job = pending.getAndSet(null) ?: return
        scope.launch {
            val ready = try {
                mutex.withLock {
                    val result = engine.runCapture(
                        job.camera,
                        job.settings,
                        ZoneId.systemDefault(),
                        job.darkFrameCount,
                        job.darkWarmupFrames,
                    )
                    if (result is CaptureRunResult.Ready) {
                        _saving.value = true
                        _capture.value = _capture.value.copy(phase = EnginePhase.PREVIEW, message = "Processing")
                    }
                    if (result is CaptureRunResult.NotStarted) {
                        _capture.value = _capture.value.copy(phase = EnginePhase.IDLE, message = result.reason)
                    }
                    val camera = selectedCamera()
                    if (!_hostVisible.value) {
                        if (pending.get() == null && _capture.value.phase != EnginePhase.CAPTURING) {
                            engine.releaseCamera()
                        }
                    } else if (result !is CaptureRunResult.Ready && camera != null && pending.get() == null) {
                        val error = engine.startPreview(camera, _settings.value)
                        if (error != null && pending.get() == null && _capture.value.phase != EnginePhase.CAPTURING) {
                            _capture.value = _capture.value.copy(phase = EnginePhase.IDLE, message = error)
                        }
                    }
                    if (result is CaptureRunResult.Ready && pending.get() == null && _capture.value.phase != EnginePhase.CAPTURING) {
                        _capture.value = _capture.value.copy(phase = EnginePhase.PREVIEW, message = "Processing")
                    }
                    result
                }
            } finally {
                context.stopService(Intent(context, CaptureService::class.java))
            }
            if (ready is CaptureRunResult.NotStarted) refreshFiles()
            if (ready is CaptureRunResult.Ready) {
                try {
                    val finished = engine.completeSave(ready.work)
                    _benchmarkText.value = finished.benchmarkText
                    refreshFiles()
                    if (_capture.value.phase != EnginePhase.CAPTURING) {
                        val latestDark = if (ready.work.plan.integrateAsDark) _darks.value.firstOrNull() else null
                        val saved = latestDark?.qualityScore?.let { score ->
                            "Saved · dark quality $score/100 · ${latestDark.qualityNote.ifEmpty { "rated" }}"
                        } ?: "Saved"
                        _capture.value = _capture.value.copy(phase = EnginePhase.PREVIEW, message = saved)
                    }
                } catch (error: Exception) {
                    if (_capture.value.phase != EnginePhase.CAPTURING) {
                        _capture.value = _capture.value.copy(message = error.message ?: "The photo could not be saved.")
                    }
                } finally {
                    _saving.value = false
                    if (_hostVisible.value &&
                        pending.get() == null &&
                        _capture.value.phase != EnginePhase.CAPTURING
                    ) {
                        startPreview()
                    }
                }
            }
        }
    }

    fun requestStop() {
        engine.requestStop()
    }

    fun setPreviewSurface(surface: android.view.Surface?) {
        engine.setPreviewSurface(surface)
    }

    fun onHostStarted() {
        _hostVisible.value = true
        startPreview()
    }

    fun onHostStopped() {
        _hostVisible.value = false
        releasePreview()
    }

    fun startPreview() {
        scope.launch {
            mutex.withLock {
                if (!_hostVisible.value || pending.get() != null || _capture.value.phase == EnginePhase.CAPTURING) return@withLock
                val camera = selectedCamera() ?: return@withLock
                val error = engine.startPreview(camera, _settings.value)
                if (error != null && _hostVisible.value && _capture.value.phase != EnginePhase.CAPTURING) {
                    _capture.value = _capture.value.copy(phase = EnginePhase.IDLE, message = error)
                }
            }
        }
    }

    fun releasePreview() {
        scope.launch {
            mutex.withLock {
                if (_hostVisible.value || pending.get() != null || _capture.value.phase == EnginePhase.CAPTURING) return@withLock
                engine.releaseCamera()
                if (_capture.value.phase == EnginePhase.PREVIEW) {
                    _capture.value = _capture.value.copy(phase = EnginePhase.IDLE, message = "Viewfinder paused.")
                }
            }
        }
    }

    fun darkLooksCovered(
        choice: com.meteorcam.session.stack.DarkChoice,
        camera: CameraCapability,
        rawWidth: Int,
        rawHeight: Int,
    ): Boolean {
        val crop = choice.crop
        val expected = if (crop != null) rawWidth * rawHeight else choice.record.width * choice.record.height
        val data = store.readFloatFile(
            store.darksDir.resolve(choice.record.id).resolve("master.f32"),
            expected,
        ) ?: return false
        val samples = if (crop != null) com.meteorcam.session.stack.cropFloats(data, rawWidth, crop) else data
        val width = if (crop != null) rawWidth else choice.record.width
        val height = if (crop != null) rawHeight else choice.record.height
        return com.meteorcam.session.stack.darkLooksCovered(
            samples,
            com.meteorcam.session.stack.blackLevelOf(camera.blackLevelPattern),
            width,
            height,
        )
    }

    fun refreshFiles() {
        _sessions.value = store.listSessions()
        _diskBytes.value = store.usableBytes().takeIf { it >= 0 }
        _frameMeasurement.value = store.readFrameMeasurement() ?: _frameMeasurement.value
        _benchmarkText.value = store.latestBenchmarkText() ?: _benchmarkText.value
        _darks.value = store.listDarks()
    }

    fun benchmarkText(sessionId: String): String? = store.readBenchmarkText(store.sessionsDir.resolve(sessionId))

    private data class PendingCapture(
        val camera: CameraCapability,
        val settings: UserSettings,
        val darkFrameCount: Int?,
        val darkWarmupFrames: Int = 0,
    )
}

fun meteorRoot(context: Context): Path {
    val base = context.getExternalFilesDir(null) ?: context.filesDir
    return base.toPath().resolve("MeteorCam")
}
