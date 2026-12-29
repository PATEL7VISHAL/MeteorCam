package com.meteorcam.app.ui.camera

import android.Manifest
import android.graphics.SurfaceTexture
import android.view.HapticFeedbackConstants
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.delay
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.meteorcam.camera.capture.CaptureCoordinator
import com.meteorcam.camera.capture.EnginePhase
import com.meteorcam.session.analysis.assumedRawBytes
import com.meteorcam.session.analysis.buildPlan
import com.meteorcam.session.analysis.captureProgress
import com.meteorcam.session.analysis.estimateCapture
import com.meteorcam.session.analysis.focusScale
import com.meteorcam.session.analysis.formatDuration
import com.meteorcam.session.analysis.formatFocus
import com.meteorcam.session.analysis.formatShutter
import com.meteorcam.session.analysis.isoFollowsScene
import com.meteorcam.session.analysis.isoScale
import com.meteorcam.session.analysis.lensSupportsAutoFocus
import com.meteorcam.session.analysis.lockIso
import com.meteorcam.session.analysis.GROUP_CUSTOM
import com.meteorcam.session.analysis.GROUP_MANUAL
import com.meteorcam.session.analysis.QuickPreset
import com.meteorcam.session.analysis.applyQuickPreset
import com.meteorcam.session.analysis.matchesQuickPreset
import com.meteorcam.session.analysis.lockedCaptureSettings
import com.meteorcam.session.analysis.lockShutter
import com.meteorcam.session.analysis.nearestStopIndex
import com.meteorcam.session.analysis.resolveExposureNs
import com.meteorcam.session.analysis.shutterFollowsScene
import com.meteorcam.session.analysis.shutterScale
import com.meteorcam.session.analysis.toggleIsoAuto
import com.meteorcam.session.analysis.toggleShutterAuto
import com.meteorcam.session.analysis.paceAdvice
import com.meteorcam.session.analysis.sessionSpace
import com.meteorcam.session.analysis.timelapseGapMs
import com.meteorcam.session.model.CombinationStatus
import com.meteorcam.session.model.ExposureMode
import com.meteorcam.session.model.RunChoice
import com.meteorcam.session.model.StorageBudget
import com.meteorcam.session.model.UserSettings
import com.meteorcam.session.report.formatBytes
import com.meteorcam.session.stack.resolveDark

internal enum class Dial { SHUTTER, ISO, FOCUS }

@Composable
fun CameraScreen(coordinator: CaptureCoordinator, onOpenReport: () -> Unit) {
    val settings by coordinator.settings.collectAsStateWithLifecycle()
    val report by coordinator.capability.collectAsStateWithLifecycle()
    val capturing by remember(coordinator) {
        coordinator.capture.map { it.phase == EnginePhase.CAPTURING }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(coordinator.capture.value.phase == EnginePhase.CAPTURING)
    val capturePhase by remember(coordinator) {
        coordinator.capture.map { it.phase }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(coordinator.capture.value.phase)
    val note by coordinator.settingsNote.collectAsStateWithLifecycle()
    val disk by coordinator.diskBytes.collectAsStateWithLifecycle()
    val measuredFrame by coordinator.frameMeasurement.collectAsStateWithLifecycle()
    val darks by coordinator.darks.collectAsStateWithLifecycle()
    val presets by coordinator.presets.collectAsStateWithLifecycle()
    val saving by coordinator.saving.collectAsStateWithLifecycle()
    val fit by coordinator.fit.collectAsStateWithLifecycle()
    var granted by remember { mutableStateOf(false) }
    var fitHint by remember { mutableStateOf<String?>(null) }
    var dial by remember { mutableStateOf(Dial.SHUTTER) }
    var paceHeadline by remember { mutableStateOf<String?>(null) }
    var more by remember { mutableStateOf(false) }
    var countdown by remember { mutableIntStateOf(0) }
    var pendingStart by remember { mutableStateOf(false) }
    var askDark by remember { mutableStateOf<Pair<Long, Int>?>(null) }
    var darkNext by remember { mutableStateOf(false) }
    var savePresetOpen by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        granted = result[Manifest.permission.CAMERA] == true
    }
    LaunchedEffect(Unit) {
        permission.launch(cameraPermissionNames())
    }
    LaunchedEffect(granted) {
        if (granted) coordinator.inspect()
    }
    LaunchedEffect(fit?.astroReady, fit?.cause) {
        if (fit?.astroReady == false) {
            fitHint = fit?.cause ?: "This phone cannot run Astro capture."
        }
    }
    LaunchedEffect(fitHint) {
        if (fitHint == null) return@LaunchedEffect
        delay(4_000)
        fitHint = null
    }
    LaunchedEffect(countdown) {
        if (countdown <= 0) return@LaunchedEffect
        delay(1_000)
        if (countdown == 1) {
            countdown = 0
            pendingStart = true
        } else {
            countdown -= 1
        }
    }
    val hostVisible by coordinator.hostVisible.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> coordinator.onHostStarted()
                Lifecycle.Event.ON_STOP -> coordinator.onHostStopped()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            coordinator.onHostStarted()
        }
        onDispose {
            lifecycle.removeObserver(observer)
            coordinator.onHostStopped()
        }
    }
    LaunchedEffect(granted, report, settings.cameraId, capturePhase, hostVisible) {
        if (hostVisible && granted && report != null && capturePhase != EnginePhase.CAPTURING) {
            coordinator.startPreview()
        }
    }

    val camera = report?.cameras?.firstOrNull { it.cameraId == settings.cameraId && it.error == null }
    LaunchedEffect(pendingStart) {
        if (!pendingStart) return@LaunchedEffect
        pendingStart = false
        if (darkNext) {
            darkNext = false
            coordinator.requestDarkCapture(16)
        } else {
            coordinator.requestCapture()
        }
    }
    // The dark check runs when the shutter is pressed, before any countdown, and returns the shutter and ISO it checked.
    fun missingDark(): Pair<Long, Int>? {
        if (!settings.astroEnabled || !settings.stackingEnabled) return null
        val meter = coordinator.viewMeter.value
        val plan = buildPlan(lockedCaptureSettings(settings, meter), camera).plan ?: return null
        val exposure = plan.exposureTimeNs ?: return null
        val iso = plan.iso ?: return null
        val raw = camera?.selectedRaw ?: return null
        val found = camera.let { resolveDark(darks, plan.cameraId, it.cropFactor, it.cropBaseKey, raw.width, raw.height, exposure, iso) }
        val usable = found != null && coordinator.darkLooksCovered(found, camera, raw.width, raw.height)
        return if (!usable) exposure to iso else null
    }
    fun beginRun() {
        if (settings.shutterDelaySeconds > 0) countdown = settings.shutterDelaySeconds else pendingStart = true
    }
    val exposureMin = camera?.exposureTimeMinNs
    val exposureMax = camera?.exposureTimeMaxNs
    val focusAvailable = lensSupportsAutoFocus(camera?.afModes.orEmpty())
    val focusAuto = settings.focusAuto && focusAvailable
    val preview = rememberUpdatedState(camera?.selectedPreview)
    val orientation = rememberUpdatedState(camera?.sensorOrientationDegrees ?: 0)
    val facingBack = rememberUpdatedState(camera?.lensFacing != "FRONT")
    val grantedState = rememberUpdatedState(granted)
    var held by remember { mutableStateOf<Surface?>(null) }

    fun TextureView.fitPreview() {
        val size = preview.value ?: return
        applyPreviewFrame(size.width, size.height, orientation.value, facingBack.value)
    }

    fun leaveExposureAuto(current: UserSettings, shutter: Long?, iso: Int?): UserSettings {
        return if (shutter != null) lockShutter(current, shutter) else if (iso != null) lockIso(current, iso) else current
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color.Black),
        ) {
            if (!granted) {
                Column(
                    Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Camera permission is required.", color = Color.White)
                    TextButton(onClick = {
                        permission.launch(cameraPermissionNames())
                    }) { Text("Grant camera access") }
                }
            } else {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        TextureView(context).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                    fitPreview()
                                    val surface = Surface(st)
                                    held = surface
                                    coordinator.setPreviewSurface(surface)
                                    if (grantedState.value) coordinator.startPreview()
                                    post { fitPreview() }
                                }

                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                    fitPreview()
                                }

                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    coordinator.setPreviewSurface(null)
                                    held?.release()
                                    held = null
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                            }
                        }
                    },
                    update = { texture ->
                        texture.fitPreview()
                        if (texture.width == 0) texture.post { texture.fitPreview() }
                    },
                )
            }
            fitHint?.let { hint ->
                Text(
                    text = hint,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Column(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .widthIn(max = 260.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CaptureStatusChip(
                    coordinator = coordinator,
                    settingsAstroStack = settings.astroEnabled && settings.stackingEnabled,
                    saving = saving,
                    granted = granted,
                    note = note,
                )
                paceHeadline?.let { headline ->
                    Text(
                        text = headline,
                        color = Color.White,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.Black.copy(alpha = 0.4f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                Modifier.align(Alignment.TopStart).padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                report?.cameras?.filter { it.error == null && it.physicalId == null && it.cropFactor == 1 }?.forEach { lens ->
                    val selected = camera?.lensFacing == lens.lensFacing
                    Text(
                        text = if (lens.lensFacing == "FRONT") "Front" else "Rear",
                        color = if (selected) Color.Black else Color.White,
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) Color.White else Color.Black.copy(alpha = 0.45f))
                            .clickable(enabled = !capturing && !selected) {
                                coordinator.updateSettings { current -> withLens(current, lens) }
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
            val lensChoices = report?.cameras
                ?.filter { it.error == null && it.lensFacing == camera?.lensFacing }
                ?.sortedBy { it.lensZoom }
                .orEmpty()
            if (lensChoices.size > 1) {
                Row(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    lensChoices.forEach { lens ->
                        val selected = lens.cameraId == settings.cameraId
                        val label = lens.lensLabel.ifEmpty { "1" }
                        Box(
                            Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(if (selected) Color(0xFFFFD54F) else Color.Black.copy(alpha = 0.55f))
                                .clickable(enabled = !capturing && !selected) {
                                    coordinator.updateSettings { current -> withLens(current, lens) }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (selected) "${label}x" else label,
                                color = if (selected) Color.Black else Color.White,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
            }
        }

        Controls {
        Column(
            Modifier
                .fillMaxWidth()
                .then(if (more) Modifier.weight(1f) else Modifier.wrapContentHeight())
                .verticalScroll(rememberScrollState())
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val meter by coordinator.viewMeter.collectAsStateWithLifecycle()
            val throughput by coordinator.throughput.collectAsStateWithLifecycle()
            val probeMessage by coordinator.probeMessage.collectAsStateWithLifecycle()
            val probing by coordinator.probing.collectAsStateWithLifecycle()
            val captureSnapshot = lockedCaptureSettings(settings, meter)
            val built = buildPlan(captureSnapshot, camera)
            val measuredBytes = measuredFrame?.takeIf { it.sizeMeasured }?.fileBytes?.takeIf { it > 0 }
            val frameBytes = measuredBytes
                ?: camera?.selectedRaw?.let { assumedRawBytes(it.width, it.height) }
                ?: 0L
            val estimate = built.plan?.let { plan ->
                camera?.let {
                    estimateCapture(it, plan, frameBytes.takeIf { bytes -> bytes > 0 }, measuredFrame?.writeNs?.takeIf { measuredBytes != null })
                }
            }
            val space = built.plan?.let { plan ->
                sessionSpace(
                    frameCount = plan.frameCount,
                    durationMs = plan.durationMs,
                    pipelineLowerBoundNs = estimate?.lowerBoundIntervalNs,
                    measuredIntervalNs = measuredFrame?.sensorIntervalNs,
                    frameBytes = frameBytes,
                    measuredSize = measuredBytes != null,
                    budgetBytes = plan.storageBudgetBytes,
                    usableDiskBytes = disk,
                    keepAllRaw = settings.keepAllRaw,
                    untilStop = settings.astroEnabled && settings.stackingEnabled && !settings.timelapseEnabled && settings.runChoice == RunChoice.UNTIL_STOP,
                    bufferFrames = settings.processBufferFrames,
                    rawWidth = camera?.selectedRaw?.width ?: 0,
                    rawHeight = camera?.selectedRaw?.height ?: 0,
                )
            }
            val matchedDark = built.plan?.let { plan ->
                val raw = camera?.selectedRaw
                val exposure = plan.exposureTimeNs
                val iso = plan.iso
                if (raw != null && exposure != null && iso != null) {
                    camera?.let { resolveDark(darks, plan.cameraId, it.cropFactor, it.cropBaseKey, raw.width, raw.height, exposure, iso)?.record }
                } else {
                    null
                }
            }
            val shutterAuto = shutterFollowsScene(settings)
            val isoAuto = isoFollowsScene(settings)
            val shutterNs = if (shutterAuto) {
                meter?.exposureTimeNs ?: camera?.let { resolveExposureNs(settings.copy(shutterAuto = false, exposureMode = ExposureMode.MANUAL), it) }
            } else {
                camera?.let { resolveExposureNs(settings.copy(shutterAuto = false, exposureMode = ExposureMode.MANUAL), it) }
            }
            val isoShown = if (isoAuto) meter?.iso ?: settings.iso else settings.iso
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(48.dp), contentAlignment = Alignment.Center) {
                    PresetButton(
                        presets = presets,
                        enabled = !capturing && camera != null,
                        isActive = { preset -> matchesQuickPreset(settings, preset, camera) },
                        onPick = { preset ->
                            coordinator.updateSettings(refreshPreview = true) { applyQuickPreset(it, preset, camera) }
                        },
                        camera = camera,
                        onSave = { savePresetOpen = true },
                        onDelete = { coordinator.removeQuickPreset(it.id) },
                    )
                }
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    DialColumn("Shutter", shutterNs?.let(::formatShutter) ?: "—", dial == Dial.SHUTTER, shutterAuto) { dial = Dial.SHUTTER }
                    DialColumn("ISO", isoShown.toString(), dial == Dial.ISO, isoAuto) { dial = Dial.ISO }
                    DialColumn(
                        "Focus",
                        if (focusAuto) "Auto" else formatFocus(settings.focusDiopters),
                        dial == Dial.FOCUS,
                        focusAuto,
                    ) { dial = Dial.FOCUS }
                }
                Spacer(Modifier.width(48.dp))
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AutoMark(
                    on = when (dial) {
                        Dial.FOCUS -> focusAuto
                        Dial.SHUTTER -> shutterAuto
                        Dial.ISO -> isoAuto
                    },
                    enabled = !capturing && (dial != Dial.FOCUS || focusAvailable),
                    onClick = {
                        when (dial) {
                            Dial.FOCUS -> if (focusAvailable) {
                                coordinator.updateSettings(refreshPreview = true) { it.copy(focusAuto = !focusAuto) }
                            }
                            Dial.SHUTTER -> coordinator.updateSettings(refreshPreview = true) {
                                toggleShutterAuto(it, meter)
                            }
                            Dial.ISO -> coordinator.updateSettings(refreshPreview = true) {
                                toggleIsoAuto(it, meter)
                            }
                        }
                    },
                    modifier = Modifier.padding(end = 8.dp),
                )
                ActiveRuler(
                    modifier = Modifier.weight(1f),
                    dial = dial,
                    capturing = capturing,
                    exposureMin = exposureMin,
                    exposureMax = exposureMax,
                    shutterReading = shutterNs,
                    isoShown = isoShown,
                    isoMin = camera?.isoMin,
                    isoMax = camera?.isoMax,
                    focusMax = camera?.minimumFocusDistanceDiopters ?: 0f,
                    focusDiopters = settings.focusDiopters,
                    onShutter = { ns ->
                        coordinator.updateSettings(persist = false, refreshPreview = true) { current ->
                            leaveExposureAuto(current, shutter = ns, iso = null)
                        }
                    },
                    onIso = { next ->
                        coordinator.updateSettings(persist = false, refreshPreview = true) { current ->
                            leaveExposureAuto(current, shutter = null, iso = next)
                        }
                    },
                    onFocus = { diopters ->
                        coordinator.updateSettings(persist = false, refreshPreview = true) {
                            it.copy(focusAuto = false, focusDiopters = diopters)
                        }
                    },
                    onFinished = { coordinator.updateSettings(refreshPreview = true) { it } },
                )
            }
            val runLabel = when (settings.runChoice) {
                RunChoice.QUICK_8 -> "8 frames"
                RunChoice.MIN_1 -> "1 min"
                RunChoice.MIN_3 -> "3 min"
                RunChoice.MIN_5 -> "5 min"
                RunChoice.MIN_10 -> "10 min"
                RunChoice.MIN_20 -> "20 min"
                RunChoice.MIN_30 -> "30 min"
                RunChoice.MIN_60 -> "60 min"
                RunChoice.UNTIL_STOP -> "Until stop"
                else -> settings.runChoice
            }
            if (settings.astroEnabled && (settings.stackingEnabled || settings.timelapseEnabled)) {
                Text(
                    "Run $runLabel · open More to change",
                    modifier = Modifier.fillMaxWidth().clickable { more = true },
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val blocked = built.reason ?: space?.reason
            if (blocked != null) {
                Text(
                    blocked,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val pace = paceAdvice(
                measured = throughput,
                exposureNs = if (shutterAuto) meter?.exposureTimeNs else built.plan?.exposureTimeNs,
                shutterAuto = shutterAuto,
                iso = if (isoAuto) meter?.iso else settings.iso,
                isoAuto = isoAuto,
                analogIsoMax = camera?.maxAnalogIso,
                stacking = settings.astroEnabled && settings.stackingEnabled,
                timelapse = settings.astroEnabled && settings.timelapseEnabled,
                intervalSeconds = if (settings.timelapseEnabled) {
                    val gap = timelapseGapMs(settings.timelapseFps, built.plan?.exposureTimeNs)
                    ((gap + 999L) / 1000L).toInt()
                } else {
                    0
                },
                bufferFrames = settings.processBufferFrames,
                sensorMinFrameNs = camera?.selectedRaw?.minFrameDurationNs,
                safeCompute = settings.safeCompute,
                cameraId = camera?.cameraId,
                rawWidth = camera?.selectedRaw?.width ?: 0,
                rawHeight = camera?.selectedRaw?.height ?: 0,
            )
            SideEffect { paceHeadline = pace.headline }
            val canStart = granted && !capturing && countdown == 0 && space?.allowed != false && built.accepted
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val astroReady = fit?.astroReady != false
                val astroOn = astroReady && settings.astroEnabled && (settings.stackingEnabled || settings.timelapseEnabled)
                SideControl("Astro", astroOn, !capturing) {
                    if (!astroReady) {
                        fitHint = fit?.cause ?: "This phone cannot run Astro capture."
                        return@SideControl
                    }
                    coordinator.updateSettings {
                        if (astroOn) {
                            it.copy(astroEnabled = false)
                        } else {
                            it.copy(
                                astroEnabled = true,
                                stackingEnabled = it.stackingEnabled || !it.timelapseEnabled,
                            )
                        }
                    }
                }
                CaptureShutter(
                    coordinator = coordinator,
                    capturing = capturing,
                    countdown = countdown,
                    canStart = canStart,
                    astro = settings.astroEnabled && (settings.stackingEnabled || settings.timelapseEnabled),
                    frameCount = built.plan?.frameCount,
                    durationMs = built.plan?.durationMs,
                    onStop = { coordinator.requestStop() },
                    onCancelCountdown = { countdown = 0 },
                    onStart = {
                        val missing = missingDark()
                        if (missing != null) askDark = missing else beginRun()
                    },
                )
                GearButton(open = more) { more = !more }
            }
            if (more) {
                Text("Run length", style = MaterialTheme.typography.bodyMedium)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        RunChoice.QUICK_8 to "8",
                        RunChoice.MIN_1 to "1m",
                        RunChoice.MIN_3 to "3m",
                        RunChoice.MIN_5 to "5m",
                        RunChoice.MIN_10 to "10m",
                        RunChoice.MIN_20 to "20m",
                        RunChoice.MIN_30 to "30m",
                        RunChoice.MIN_60 to "60m",
                        RunChoice.UNTIL_STOP to "Until stop",
                    ).forEach { (choice, label) ->
                        RunPill(
                            label,
                            settings.astroEnabled && (settings.stackingEnabled || settings.timelapseEnabled) && settings.runChoice == choice,
                            !capturing && settings.astroEnabled && (settings.stackingEnabled || settings.timelapseEnabled),
                        ) {
                            coordinator.updateSettings { it.copy(runChoice = choice) }
                        }
                    }
                }
                val stackLine = when {
                    !settings.astroEnabled ->
                        "Astro is off. The shutter saves one normal frame."
                    settings.timelapseEnabled && settings.stackingEnabled ->
                        "Stack and timelapse, ${settings.timelapsePlaybackFps} frames play as one second"
                    settings.timelapseEnabled ->
                        "Timelapse, ${settings.timelapsePlaybackFps} frames play as one second"
                    !settings.stackingEnabled ->
                        "Single JPEG"
                    settings.keepAllRaw ->
                        "Keeps every DNG · ${space?.bytesRequested?.let(::formatBytes) ?: "size unknown"}"
                    else ->
                        "One stack ${space?.bytesRequested?.let(::formatBytes) ?: ""}".trim()
                }
                Text(stackLine, style = MaterialTheme.typography.bodySmall)
                Text(
                    if (!settings.astroEnabled || (!settings.stackingEnabled && !settings.timelapseEnabled)) {
                        if (settings.keepAllRaw) {
                            "Astro is off. This shutter saves one JPEG and one RAW."
                        } else {
                            "Astro is off, so this shutter saves one JPEG."
                        }
                    } else if (!settings.stackingEnabled) {
                        "Stacking is off. This run is a timelapse only."
                    } else if (matchedDark != null) {
                        "Dark ${matchedDark.id} matches this lens, shutter, and ISO."
                    } else {
                        "No matching dark. The shutter asks before a stack."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Text("Timer", style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0 to "Off", 3 to "3s", 5 to "5s", 10 to "10s").forEach { (seconds, label) ->
                        RunPill(label, settings.shutterDelaySeconds == seconds, !capturing && countdown == 0) {
                            coordinator.updateSettings { it.copy(shutterDelaySeconds = seconds) }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Shutter sound", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings.captureSoundEnabled,
                        onCheckedChange = { checked -> coordinator.updateSettings { it.copy(captureSoundEnabled = checked) } },
                        enabled = !capturing,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Problem sound", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings.problemSoundEnabled,
                        onCheckedChange = { checked -> coordinator.updateSettings { it.copy(problemSoundEnabled = checked) } },
                        enabled = !capturing,
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Sounds", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    com.meteorcam.app.ui.InfoHint(
                        "The shutter tone plays when a run finishes. The problem tone is different, and a notification appears, when a frame fails or a session was interrupted.",
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Stacking", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings.stackingEnabled,
                        onCheckedChange = { checked ->
                            coordinator.updateSettings {
                                it.copy(
                                    stackingEnabled = checked,
                                    astroEnabled = if (!checked && !it.timelapseEnabled) false else it.astroEnabled,
                                )
                            }
                        },
                        enabled = !capturing,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Timelapse", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = settings.timelapseEnabled,
                        onCheckedChange = { checked ->
                            coordinator.updateSettings {
                                it.copy(
                                    timelapseEnabled = checked,
                                    astroEnabled = if (!checked && !it.stackingEnabled) false else it.astroEnabled,
                                )
                            }
                        },
                        enabled = !capturing,
                    )
                }
                if (settings.timelapseEnabled) {
                    Text("Playback", style = MaterialTheme.typography.bodyMedium)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(1, 2, 5, 10, 24).forEach { fps ->
                            RunPill("$fps", settings.timelapsePlaybackFps == fps, !capturing) {
                                coordinator.updateSettings { it.copy(timelapsePlaybackFps = fps) }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Playback note", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        com.meteorcam.app.ui.InfoHint(
                            "${settings.timelapsePlaybackFps} captured frames play as one second. Every shutter frame is used.",
                        )
                    }
                    Text("Capture pace", style = MaterialTheme.typography.bodyMedium)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0 to "Max", 1 to "1", 2 to "2", 4 to "4").forEach { (fps, label) ->
                            RunPill(label, settings.timelapseFps == fps, !capturing) {
                                coordinator.updateSettings { it.copy(timelapseFps = fps) }
                            }
                        }
                    }
                    val exposureNs = built.plan?.exposureTimeNs
                    val slower = settings.timelapseFps > 0 && exposureNs != null &&
                        exposureNs > 1_000_000_000L / settings.timelapseFps
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Pace note", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        com.meteorcam.app.ui.InfoHint(
                            if (slower) {
                                "This shutter is ${formatShutter(exposureNs)}. Frames arrive as fast as the shutter allows, which is slower than ${settings.timelapseFps} each second. The length buttons above set how long it runs."
                            } else {
                                "Max follows the shutter. 1, 2, or 4 limits how many frames are taken each second."
                            },
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Safe compute", modifier = Modifier.weight(1f))
                    com.meteorcam.app.ui.InfoHint(
                        "On by default. If this shutter is shorter than the phone can fully process, capture skips star refine, and below 0.4 s the sky turn, so fewer frames miss the queue. Off keeps the full path even if frames drop.",
                    )
                    Switch(
                        checked = settings.safeCompute,
                        onCheckedChange = { checked -> coordinator.updateSettings { it.copy(safeCompute = checked) } },
                        enabled = !capturing,
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Keep stacked RAW", modifier = Modifier.weight(1f))
                    com.meteorcam.app.ui.InfoHint(
                        if (settings.keepStackedRaw) {
                            "The finished session keeps the stacked mean, so Photos can save or fine-tune that RAW."
                        } else {
                            "After capture only the preview JPEG is kept. Save stacked RAW stays off for that session."
                        },
                    )
                    Switch(
                        checked = settings.keepStackedRaw,
                        onCheckedChange = { checked -> coordinator.updateSettings { it.copy(keepStackedRaw = checked) } },
                        enabled = !capturing && settings.stackingEnabled,
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Keep every RAW", modifier = Modifier.weight(1f))
                    com.meteorcam.app.ui.InfoHint(
                        "Keeps every captured DNG. A normal session stores one stack, plus the gallery JPEG.",
                    )
                    Switch(
                        checked = settings.keepAllRaw,
                        onCheckedChange = { checked -> coordinator.updateSettings { it.copy(keepAllRaw = checked) } },
                        enabled = !capturing,
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Processing buffer", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                    com.meteorcam.app.ui.InfoHint(
                        "The camera keeps capturing while this many frames wait for the stacker. A full buffer drops the new frame from the stack.",
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1, 2, 3, 6, 8).forEach { frames ->
                        FilterChip(
                            selected = settings.processBufferFrames == frames,
                            onClick = { coordinator.updateSettings { it.copy(processBufferFrames = frames) } },
                            enabled = !capturing,
                            label = { Text("$frames") },
                        )
                    }
                }
                val jpegEnabled = camera?.rawJpegCombination?.status != CombinationStatus.UNSUPPORTED
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Also save JPEG")
                    Switch(
                        checked = settings.saveJpeg && jpegEnabled,
                        onCheckedChange = { checked -> coordinator.updateSettings { it.copy(saveJpeg = checked) } },
                        enabled = jpegEnabled && !capturing,
                    )
                }
                val awb = camera?.awbModes?.filter { it != "OFF" || camera.awbOffOffered }.orEmpty()
                if (awb.isNotEmpty()) {
                    Text("White balance", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        awb.forEach { mode ->
                            FilterChip(
                                selected = settings.awbMode == mode,
                                onClick = {
                                    coordinator.updateSettings(refreshPreview = true) { it.copy(awbMode = mode) }
                                },
                                enabled = !capturing,
                                label = { Text(mode) },
                            )
                        }
                    }
                }
                Text("Storage budget", style = MaterialTheme.typography.labelLarge)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        StorageBudget.PREFERRED_BYTES to "500 MB",
                        StorageBudget.DEFAULT_BUDGET_BYTES to "1 GB",
                        2_000_000_000L to "2 GB",
                        4_000_000_000L to "4 GB",
                    ).forEach { (bytes, label) ->
                        FilterChip(
                            selected = settings.storageBudgetBytes == bytes,
                            onClick = { coordinator.updateSettings { it.copy(storageBudgetBytes = bytes) } },
                            enabled = !capturing,
                            label = { Text(label) },
                        )
                    }
                }
                Text("Usable disk ${disk?.let(::formatBytes) ?: "not read"}", style = MaterialTheme.typography.bodySmall)
                space?.notes?.take(2)?.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                Text("Phone benchmark", style = MaterialTheme.typography.labelLarge)
                if (probeMessage != null) {
                    Text(probeMessage ?: "", style = MaterialTheme.typography.bodySmall)
                }
                pace.detail.forEach { line ->
                    Text(line, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(
                    onClick = { coordinator.runPhoneBenchmark() },
                    enabled = !capturing && !probing,
                ) {
                    Text(if (probing) "Measuring…" else if (throughput == null) "Benchmark this phone" else "Run benchmark again")
                }
                TextButton(onClick = onOpenReport) { Text("Capability report") }
            }
        }
        }
    }
    askDark?.let { (exposureNs, iso) ->
        AlertDialog(
            onDismissRequest = { askDark = null },
            title = { Text("Create a dark first?") },
            text = {
                Text(
                    "Astro stacking is on and no usable master dark matches this lens, ${formatShutter(exposureNs)}, ISO $iso. " +
                        "Cover the lens fully, then capture a dark. A dark that still saw light is skipped, because subtracting it drives the sky negative. " +
                        "Shutter and ISO are locked to these values so the dark matches your next capture.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        askDark = null
                        coordinator.updateSettings(refreshPreview = true) { lockIso(lockShutter(it, exposureNs), iso) }
                        darkNext = true
                        beginRun()
                    },
                ) { Text("16-frame dark") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { askDark = null }) { Text("Cancel") }
                    TextButton(
                        onClick = {
                            askDark = null
                            beginRun()
                        },
                    ) { Text("Continue") }
                }
            },
        )
    }
    if (savePresetOpen) {
        val shutterText = camera?.let { resolveExposureNs(settings.copy(shutterAuto = false, exposureMode = ExposureMode.MANUAL), it) }
        val currentShutter = if (shutterFollowsScene(settings)) coordinator.viewMeter.value?.exposureTimeNs ?: shutterText else shutterText
        val currentIso = if (isoFollowsScene(settings)) coordinator.viewMeter.value?.iso ?: settings.iso else settings.iso
        var name by remember(savePresetOpen) {
            mutableStateOf(currentShutter?.let { "${formatShutter(it)} · ISO $currentIso" } ?: "My preset")
        }
        AlertDialog(
            onDismissRequest = { savePresetOpen = false },
            title = { Text("Save preset") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Saves the current shutter, ISO, and focus: " +
                            "${currentShutter?.let(::formatShutter) ?: "—"}, ISO $currentIso, " +
                            if (focusAuto) "autofocus" else formatFocus(settings.focusDiopters),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    androidx.compose.material3.OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(40) },
                        singleLine = true,
                        label = { Text("Name") },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = currentShutter != null && name.isNotBlank(),
                    onClick = {
                        savePresetOpen = false
                        coordinator.addQuickPreset(
                            QuickPreset(
                                id = "custom_${System.currentTimeMillis()}",
                                name = name.trim(),
                                note = "Saved by you",
                                shutterNs = currentShutter ?: return@TextButton,
                                iso = currentIso,
                                focusDiopters = settings.focusDiopters,
                                focusAuto = focusAuto,
                                group = GROUP_CUSTOM,
                            ),
                        )
                    },
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { savePresetOpen = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun CaptureStatusChip(
    coordinator: CaptureCoordinator,
    settingsAstroStack: Boolean,
    saving: Boolean,
    granted: Boolean,
    note: String?,
) {
    val capture by coordinator.capture.collectAsStateWithLifecycle()
    val capturing = capture.phase == EnginePhase.CAPTURING
    val captureStatus = when {
        capturing && settingsAstroStack ->
            "${capture.captured} shot · ${capture.stackedFrames} stacked · ${capture.stackSkipped} skip"
        capturing -> "Saving · ${formatDuration(capture.elapsedMs)}"
        saving -> "Processing"
        granted && capture.phase != EnginePhase.PREVIEW -> "Opening the view"
        else -> capture.message?.takeUnless { it == "Viewfinder running." } ?: note
    }
    if (captureStatus != null) {
        Text(
            text = captureStatus,
            color = Color.White,
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CaptureShutter(
    coordinator: CaptureCoordinator,
    capturing: Boolean,
    countdown: Int,
    canStart: Boolean,
    astro: Boolean,
    frameCount: Int?,
    durationMs: Long?,
    onStop: () -> Unit,
    onCancelCountdown: () -> Unit,
    onStart: () -> Unit,
) {
    val capture by coordinator.capture.collectAsStateWithLifecycle()
    val runProgress = if (capturing) {
        captureProgress(
            astro = astro,
            frameCount = frameCount,
            durationMs = durationMs,
            captured = capture.captured,
            elapsedMs = capture.elapsedMs,
        )
    } else {
        null
    }
    val shutterLabel = when {
        runProgress == null -> "Shutter"
        frameCount != null -> "Captured ${capture.captured} of $frameCount"
        else -> "Capture ${(runProgress * 100f).toInt()} percent"
    }
    Box(Modifier.size(84.dp), contentAlignment = Alignment.Center) {
        if (runProgress != null) {
            val arc = MaterialTheme.colorScheme.primary
            val trackColor = Color.White.copy(alpha = 0.28f)
            Canvas(Modifier.fillMaxSize()) {
                val strokeWidth = 3.dp.toPx()
                val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                val inset = strokeWidth / 2f
                val arcSize = androidx.compose.ui.geometry.Size(size.width - strokeWidth, size.height - strokeWidth)
                val origin = Offset(inset, inset)
                drawArc(trackColor, startAngle = -90f, sweepAngle = 360f, useCenter = false, topLeft = origin, size = arcSize, style = stroke)
                if (runProgress > 0f) {
                    drawArc(arc, startAngle = -90f, sweepAngle = 360f * runProgress, useCenter = false, topLeft = origin, size = arcSize, style = stroke)
                }
            }
        }
        Box(
            Modifier
                .size(72.dp)
                .clip(CircleShape)
                .border(
                    3.dp,
                    if (countdown > 0) MaterialTheme.colorScheme.primary else Color.White,
                    CircleShape,
                )
                .semantics { contentDescription = shutterLabel }
                .clickable(enabled = capturing || countdown > 0 || canStart) {
                    when {
                        capturing -> onStop()
                        countdown > 0 -> onCancelCountdown()
                        else -> onStart()
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (countdown > 0) {
                Box(
                    Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        countdown.toString(),
                        color = MaterialTheme.colorScheme.onPrimary,
                        style = MaterialTheme.typography.headlineMedium,
                    )
                }
            } else {
                Box(
                    Modifier
                        .size(if (capturing) 26.dp else 56.dp)
                        .clip(if (capturing) RoundedCornerShape(6.dp) else CircleShape)
                        .background(if (canStart || capturing) MaterialTheme.colorScheme.primary else Color.DarkGray),
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.Controls(content: @Composable ColumnScope.() -> Unit) {
    content()
}

@Composable
internal fun ActiveRuler(
    dial: Dial,
    capturing: Boolean,
    exposureMin: Long?,
    exposureMax: Long?,
    shutterReading: Long?,
    isoShown: Int,
    isoMin: Int?,
    isoMax: Int?,
    focusMax: Float,
    focusDiopters: Float,
    onShutter: (Long) -> Unit,
    onIso: (Int) -> Unit,
    onFocus: (Float) -> Unit,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    when (dial) {
        Dial.SHUTTER -> {
            val scale = remember(exposureMin, exposureMax) {
                if (exposureMin != null && exposureMax != null && exposureMax > exposureMin) {
                    shutterScale(exposureMin, exposureMax)
                } else {
                    null
                }
            }
            val stops = scale?.nanos ?: longArrayOf()
            val index = if (stops.isNotEmpty() && shutterReading != null) nearestStopIndex(stops, shutterReading) else 0
            RulerRow(
                modifier = modifier,
                label = "shutter",
                valueText = shutterReading?.let(::formatShutter) ?: "—",
                enabled = !capturing && stops.size > 1,
                index = index,
                count = stops.size,
                major = scale?.major ?: booleanArrayOf(),
                labels = scale?.labels ?: emptyArray(),
                windowStops = 16f,
                onStep = { delta ->
                    if (stops.isEmpty()) return@RulerRow
                    val next = (index + delta).coerceIn(0, stops.lastIndex)
                    if (next == index) return@RulerRow
                    feedback(view, scale?.major.isMajorAt(next))
                    onShutter(stops[next])
                },
                onIndex = { next ->
                    if (next == index || stops.isEmpty()) return@RulerRow
                    feedback(view, crossedMajor(scale?.major, index, next))
                    onShutter(stops[next])
                },
                onFinished = onFinished,
            )
        }
        Dial.ISO -> {
            val scale = remember(isoMin, isoMax) {
                if (isoMin != null && isoMax != null && isoMax > isoMin) isoScale(isoMin, isoMax) else null
            }
            val stops = scale?.values ?: intArrayOf()
            val index = if (stops.isNotEmpty()) nearestStopIndex(stops, isoShown) else 0
            RulerRow(
                modifier = modifier,
                label = "ISO",
                valueText = isoShown.toString(),
                enabled = !capturing && stops.size > 1,
                index = index,
                count = stops.size,
                major = scale?.major ?: booleanArrayOf(),
                labels = scale?.labels ?: emptyArray(),
                windowStops = 14f,
                onStep = { delta ->
                    if (stops.isEmpty()) return@RulerRow
                    val next = (index + delta).coerceIn(0, stops.lastIndex)
                    if (next == index) return@RulerRow
                    feedback(view, scale?.major.isMajorAt(next))
                    onIso(stops[next])
                },
                onIndex = { next ->
                    if (next == index || stops.isEmpty()) return@RulerRow
                    feedback(view, crossedMajor(scale?.major, index, next))
                    onIso(stops[next])
                },
                onFinished = onFinished,
            )
        }
        Dial.FOCUS -> {
            val scale = remember(focusMax) { focusScale(focusMax) }
            val stops = scale.diopters
            val index = nearestStopIndex(stops, focusDiopters)
            RulerRow(
                modifier = modifier,
                label = "focus",
                valueText = formatFocus(focusDiopters),
                enabled = !capturing && focusMax > 0f && stops.size > 1,
                index = index,
                count = stops.size,
                major = scale.major,
                labels = scale.labels,
                windowStops = 28f,
                onStep = { delta ->
                    val next = (index + delta).coerceIn(0, stops.lastIndex)
                    if (next == index) return@RulerRow
                    feedback(view, scale.major.isMajorAt(next))
                    onFocus(stops[next])
                },
                onIndex = { next ->
                    if (next == index) return@RulerRow
                    feedback(view, crossedMajor(scale.major, index, next))
                    onFocus(stops[next])
                },
                onFinished = onFinished,
            )
        }
    }
}

private fun feedback(view: android.view.View, major: Boolean) {
    val kind = if (major) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CLOCK_TICK
    view.performHapticFeedback(kind)
}

private fun BooleanArray?.isMajorAt(index: Int): Boolean = this != null && index in indices && this[index]

private fun crossedMajor(major: BooleanArray?, from: Int, to: Int): Boolean {
    if (major == null) return false
    val start = minOf(from, to)
    val end = maxOf(from, to)
    for (mark in start..end) {
        if (mark in major.indices && major[mark]) return true
    }
    return false
}

@Composable
private fun RulerRow(
    label: String,
    valueText: String,
    enabled: Boolean,
    index: Int,
    count: Int,
    major: BooleanArray,
    labels: Array<String>,
    windowStops: Float,
    onStep: (Int) -> Unit,
    onIndex: (Int) -> Unit,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        StepButton("−", "Decrease $label", enabled) {
            onStep(-1)
            onFinished()
        }
        ValueRuler(
            index = index,
            count = count.coerceAtLeast(1),
            major = major,
            labels = labels,
            valueText = valueText,
            description = "$label ruler",
            enabled = enabled,
            windowStops = windowStops,
            onIndex = onIndex,
            onFinished = onFinished,
            modifier = Modifier.weight(1f),
        )
        StepButton("+", "Increase $label", enabled) {
            onStep(1)
            onFinished()
        }
    }
}

@Composable
private fun GearButton(open: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val ink = if (open) scheme.onPrimary else scheme.onSurface
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(if (open) scheme.primary else scheme.surfaceVariant)
            .semantics { contentDescription = if (open) "Close settings" else "Settings" }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(22.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val outer = size.minDimension * 0.42f
            val hole = size.minDimension * 0.16f
            drawCircle(ink, radius = outer, center = center, style = Stroke(width = size.minDimension * 0.14f))
            drawCircle(ink, radius = hole, center = center, style = Stroke(width = size.minDimension * 0.08f))
            repeat(8) { tooth ->
                val angle = Math.toRadians(tooth * 45.0 - 90.0)
                val cos = kotlin.math.cos(angle).toFloat()
                val sin = kotlin.math.sin(angle).toFloat()
                drawLine(
                    ink,
                    start = Offset(center.x + cos * outer * 0.78f, center.y + sin * outer * 0.78f),
                    end = Offset(center.x + cos * size.minDimension * 0.5f, center.y + sin * size.minDimension * 0.5f),
                    strokeWidth = size.minDimension * 0.12f,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

@Composable
private fun SideControl(label: String, on: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Text(
        text = label,
        color = if (on) scheme.onPrimary else scheme.onSurface,
        style = MaterialTheme.typography.labelLarge,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .widthIn(min = 76.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (on) scheme.primary else scheme.surfaceVariant)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

@Composable
internal fun RowScope.DialColumn(label: String, value: String, selected: Boolean, auto: Boolean, onSelect: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier
            .weight(1f)
            .clickable(onClick = onSelect)
            .padding(vertical = 1.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) scheme.primary else scheme.onSurfaceVariant,
            )
            if (auto) {
                Text("A", style = MaterialTheme.typography.labelSmall, color = scheme.primary)
            }
        }
        Text(
            value,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) scheme.onSurface else scheme.onSurface.copy(alpha = 0.72f),
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun RunPill(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Text(
        text = label,
        color = if (selected) scheme.onPrimary else scheme.onSurface,
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) scheme.primary else scheme.surfaceVariant)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

private fun withLens(current: com.meteorcam.session.model.UserSettings, lens: com.meteorcam.session.model.CameraCapability) =
    current.copy(
        cameraId = lens.cameraId,
        focusDiopters = lens.minimumFocusDistanceDiopters.let { limit ->
            when {
                limit == null || limit <= 0f -> 0f
                current.focusDiopters < 0f -> 0f
                current.focusDiopters > limit -> limit
                else -> current.focusDiopters
            }
        },
    )

@Composable
internal fun PresetButton(
    presets: List<QuickPreset>,
    enabled: Boolean,
    isActive: (QuickPreset) -> Boolean,
    onPick: (QuickPreset) -> Unit,
    camera: com.meteorcam.session.model.CameraCapability?,
    onSave: () -> Unit,
    onDelete: (QuickPreset) -> Unit,
    allowSave: Boolean = true,
) {
    var open by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val tint = if (enabled) scheme.primary else scheme.onSurface.copy(alpha = 0.3f)
    Box {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable(enabled = enabled) { open = true },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(22.dp)) {
                val stroke = 2.dp.toPx()
                val knobs = floatArrayOf(0.7f, 0.3f, 0.6f)
                for (row in 0..2) {
                    val y = size.height * (0.2f + 0.3f * row)
                    drawLine(tint, androidx.compose.ui.geometry.Offset(0f, y), androidx.compose.ui.geometry.Offset(size.width, y), stroke)
                    drawCircle(tint, 3.2.dp.toPx(), androidx.compose.ui.geometry.Offset(size.width * knobs[row], y))
                }
            }
        }
        androidx.compose.material3.DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            modifier = Modifier.heightIn(max = 440.dp),
        ) {
            if (allowSave) {
            androidx.compose.material3.DropdownMenuItem(
                modifier = Modifier.heightIn(min = 36.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                text = { Text("+ Save current", color = scheme.primary) },
                onClick = {
                    open = false
                    onSave()
                },
            )
            }
            val sections = listOf(
                GROUP_CUSTOM to "My presets",
                com.meteorcam.session.analysis.GROUP_SCENE to "Sky scenes",
                GROUP_MANUAL to "Shutter · ISO",
            )
            sections.forEach { (group, title) ->
                val items = presets.filter { it.group == group }
                if (items.isEmpty()) return@forEach
                Text(
                    title,
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                )
                items.forEach { preset ->
                    val active = isActive(preset)
                    val focus = if (preset.focusAuto && lensSupportsAutoFocus(camera?.afModes.orEmpty())) "AF" else "∞"
                    androidx.compose.material3.DropdownMenuItem(
                        modifier = Modifier.heightIn(min = 36.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        text = {
                            Row(
                                Modifier.widthIn(min = 290.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    preset.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (active) scheme.primary else scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (group != GROUP_MANUAL) {
                                    Text(
                                        "${formatShutter(preset.shutterNs)} · ${preset.iso} · $focus",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = scheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                            }
                        },
                        trailingIcon = if (allowSave && group == GROUP_CUSTOM) {
                            {
                                Text(
                                    "✕",
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .clickable { onDelete(preset) }
                                        .padding(8.dp),
                                )
                            }
                        } else {
                            null
                        },
                        onClick = {
                            open = false
                            onPick(preset)
                        },
                    )
                }
            }
        }
    }
}

private fun cameraPermissionNames(): Array<String> =
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        arrayOf(Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS)
    } else {
        arrayOf(Manifest.permission.CAMERA)
    }
