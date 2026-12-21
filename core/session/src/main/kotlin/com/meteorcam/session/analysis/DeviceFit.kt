package com.meteorcam.session.analysis

import com.meteorcam.session.model.CameraCapability

enum class FitLevel {
    GOOD,
    LIMITED,
    BLOCKED,
}

data class FitItem(
    val title: String,
    val detail: String,
    val level: FitLevel,
)

data class LensFit(
    val cameraId: String,
    val label: String,
    val facing: String,
    val rawSupported: Boolean,
    val manualSupported: Boolean,
    val isoMin: Int?,
    val isoMax: Int?,
    val shutterMinNs: Long?,
    val shutterMaxNs: Long?,
    val rawWidth: Int?,
    val rawHeight: Int?,
    val level: FitLevel,
    val detail: String,
)

data class DeviceFit(
    val overall: FitLevel,
    val astroReady: Boolean,
    val summary: String,
    val cause: String?,
    val items: List<FitItem>,
    val lenses: List<LensFit>,
)

/**
 * Simple phone check for Astro capture. A blocked result means the current
 * RAW stack cannot keep its quality on this phone. Limited means capture can
 * run, with a fallback such as the CPU timelapse grade.
 */
fun evaluateDeviceFit(
    sdkInt: Int,
    heapBytes: Long,
    glesVersion: Int,
    cameras: List<CameraCapability>,
    totalRamBytes: Long? = null,
    freeStorageBytes: Long? = null,
): DeviceFit {
    val items = mutableListOf<FitItem>()
    val androidLevel = when {
        sdkInt >= 31 -> FitLevel.GOOD
        sdkInt >= 29 -> FitLevel.GOOD
        else -> FitLevel.BLOCKED
    }
    items += FitItem(
        title = "Android version",
        detail = if (sdkInt >= 29) {
            "Android ${androidRelease(sdkInt)} can run this build."
        } else {
            "This build needs Android 10 or newer."
        },
        level = androidLevel,
    )

    val usable = cameras.filter { it.error == null }
    val rearRaw = usable.filter { it.lensFacing == "BACK" && it.rawSensorSupported && it.selectedRaw != null }
    val manual = rearRaw.any { it.manualSensorSupported }
    items += FitItem(
        title = "RAW camera",
        detail = when {
            usable.isEmpty() -> "No camera report yet. Grant camera access to finish the check."
            rearRaw.isEmpty() -> "No rear camera offers RAW. Astro needs RAW frames."
            else -> "${rearRaw.size} rear lens${if (rearRaw.size == 1) "" else "es"} can save RAW."
        },
        level = when {
            usable.isEmpty() -> FitLevel.LIMITED
            rearRaw.isEmpty() -> FitLevel.BLOCKED
            else -> FitLevel.GOOD
        },
    )
    items += FitItem(
        title = "Manual shutter and ISO",
        detail = if (manual) {
            "The rear RAW camera can lock shutter and ISO."
        } else if (rearRaw.isEmpty()) {
            "Manual controls need a RAW camera first."
        } else {
            "This camera cannot lock shutter and ISO."
        },
        level = if (manual) FitLevel.GOOD else if (usable.isEmpty()) FitLevel.LIMITED else FitLevel.BLOCKED,
    )

    val heapMb = heapBytes / (1024L * 1024L)
    val heapLevel = when {
        heapBytes >= 384L * 1024L * 1024L -> FitLevel.GOOD
        heapBytes >= 256L * 1024L * 1024L -> FitLevel.LIMITED
        else -> FitLevel.BLOCKED
    }
    items += FitItem(
        title = "Memory for the stack",
        detail = when (heapLevel) {
            FitLevel.GOOD -> "The app can use about ${heapMb} MB. That is enough for the full-size stack."
            FitLevel.LIMITED -> "The app can use about ${heapMb} MB. Capture can run, but a long full-size stack is tight."
            FitLevel.BLOCKED -> "The app can use only about ${heapMb} MB. That is too small for the current stack."
        },
        level = heapLevel,
    )

    if (totalRamBytes != null && totalRamBytes > 0L) {
        val ramGb = totalRamBytes / (1024.0 * 1024.0 * 1024.0)
        val ramText = String.format(java.util.Locale.US, "%.1f", ramGb)
        val ramLevel = when {
            totalRamBytes >= 6L * 1024L * 1024L * 1024L -> FitLevel.GOOD
            else -> FitLevel.LIMITED
        }
        items += FitItem(
            title = "Phone memory",
            detail = when {
                totalRamBytes >= 6L * 1024L * 1024L * 1024L ->
                    "This phone has about $ramText GB of RAM. That is comfortable for stacking."
                totalRamBytes >= 4L * 1024L * 1024L * 1024L ->
                    "This phone has about $ramText GB of RAM. Capture can run. 6 GB is more comfortable."
                else ->
                    "This phone has about $ramText GB of RAM. Stacking can be tight. 4 GB is the recommended minimum."
            },
            level = ramLevel,
        )
    }

    if (freeStorageBytes != null && freeStorageBytes >= 0L) {
        val freeGb = freeStorageBytes / (1024.0 * 1024.0 * 1024.0)
        val freeText = String.format(java.util.Locale.US, "%.1f", freeGb)
        val storageOk = freeStorageBytes >= 5L * 1024L * 1024L * 1024L
        items += FitItem(
            title = "Free storage",
            detail = if (storageOk) {
                "About $freeText GB is free. That is enough for normal sessions."
            } else {
                "About $freeText GB is free. Around 5 GB free is better for sessions."
            },
            level = if (storageOk) FitLevel.GOOD else FitLevel.LIMITED,
        )
    }

    val glesMajor = glesVersion shr 16
    val glesMinor = glesVersion and 0xffff
    val gpuOk = glesMajor > 3 || (glesMajor == 3 && glesMinor >= 1)
    items += FitItem(
        title = "Timelapse grade",
        detail = if (gpuOk) {
            "The phone reports OpenGL ES $glesMajor.$glesMinor, so the GPU grade can run."
        } else {
            "The GPU grade needs OpenGL ES 3.1. The same look can still run on the CPU, a bit slower."
        },
        level = if (gpuOk) FitLevel.GOOD else FitLevel.LIMITED,
    )

    val lenses = usable
        .filter { it.physicalId == null || it.rawSensorSupported }
        .sortedWith(compareBy<CameraCapability> { it.lensFacing != "BACK" }.thenBy { it.lensZoom })
        .map { camera ->
            val raw = camera.selectedRaw
            val ready = camera.rawSensorSupported && camera.manualSensorSupported && raw != null
            LensFit(
                cameraId = camera.cameraId,
                label = camera.lensLabel.ifEmpty { if (camera.cropFactor > 1) "2" else "1" },
                facing = camera.lensFacing,
                rawSupported = camera.rawSensorSupported,
                manualSupported = camera.manualSensorSupported,
                isoMin = camera.isoMin,
                isoMax = camera.isoMax,
                shutterMinNs = camera.exposureTimeMinNs,
                shutterMaxNs = camera.exposureTimeMaxNs,
                rawWidth = raw?.width,
                rawHeight = raw?.height,
                level = when {
                    ready -> FitLevel.GOOD
                    camera.rawSensorSupported -> FitLevel.LIMITED
                    else -> FitLevel.BLOCKED
                },
                detail = when {
                    ready -> "RAW ${raw!!.width}×${raw.height}"
                    camera.rawSensorSupported -> "RAW is present, but manual shutter or ISO is missing."
                    else -> "This lens does not offer RAW."
                },
            )
        }

    val blocked = items.any { it.level == FitLevel.BLOCKED }
    val limited = items.any { it.level == FitLevel.LIMITED }
    val overall = when {
        blocked -> FitLevel.BLOCKED
        limited -> FitLevel.LIMITED
        else -> FitLevel.GOOD
    }
    val cause = items.firstOrNull { it.level == FitLevel.BLOCKED }?.detail
        ?: items.firstOrNull { it.level == FitLevel.LIMITED }?.detail
    val summary = when (overall) {
        FitLevel.GOOD -> "This phone can run Astro capture."
        FitLevel.LIMITED -> "This phone can run Astro, with a limit."
        FitLevel.BLOCKED -> "This phone cannot run Astro capture."
    }
    return DeviceFit(
        overall = overall,
        astroReady = !blocked && usable.isNotEmpty(),
        summary = summary,
        cause = if (overall == FitLevel.GOOD) null else cause,
        items = items,
        lenses = lenses,
    )
}

private fun androidRelease(sdkInt: Int): String = when (sdkInt) {
    29 -> "10"
    30 -> "11"
    31 -> "12"
    32 -> "12L"
    33 -> "13"
    34 -> "14"
    35 -> "15"
    36 -> "16"
    else -> sdkInt.toString()
}
