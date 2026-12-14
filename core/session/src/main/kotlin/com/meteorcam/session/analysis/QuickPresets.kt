package com.meteorcam.session.analysis

import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.UserSettings
import kotlinx.serialization.Serializable

/** One-tap shutter, ISO, and focus combination for a common night subject. */
@Serializable
data class QuickPreset(
    val id: String,
    val name: String,
    val note: String,
    val shutterNs: Long,
    val iso: Int,
    /** 0 is infinity. Used when [focusAuto] is off or the lens has no autofocus. */
    val focusDiopters: Float = 0f,
    val focusAuto: Boolean = false,
)

private data class Recipe(
    val id: String,
    val name: String,
    val note: String,
    val shutterSeconds: Double,
    /** ISO as a share of the sensor's analog limit. Above 1 uses digital gain. */
    val isoShare: Double,
    val autoFocus: Boolean = false,
)

private val RECIPES = listOf(
    Recipe("milky_way_max", "Milky Way · Max light", "Longest shutter, best for dark skies on a tripod", 8.0, 1.0),
    Recipe("milky_way", "Milky Way · Balanced", "Slightly shorter, less star trailing", 5.0, 1.0),
    Recipe("starfield", "Starfield", "General stars and constellations", 4.0, 1.0),
    Recipe("meteor", "Meteor watch", "Short shutter, higher ISO, many frames", 2.0, 1.4),
    Recipe("aurora", "Aurora", "Moving light needs a shorter shutter", 2.0, 1.0),
    Recipe("light_pollution", "City-glow sky", "Keeps a bright sky from clipping", 1.0, 0.6),
    Recipe("twilight", "Twilight", "Blue hour with autofocus", 0.5, 0.4, autoFocus = true),
    Recipe("moon", "Moon & landscape", "Bright moonlit scene", 0.01, 0.25),
    Recipe("planets", "Planets", "Very short shutter for bright objects", 0.02, 0.3),
    Recipe("quick_test", "Quick test", "Fast 1 s check of framing and focus", 1.0, 0.5, autoFocus = true),
)

/** Builds the starter list from what this camera can do. Values stay inside its shutter and ISO limits. */
fun generateQuickPresets(camera: CameraCapability): List<QuickPreset> {
    val analog = camera.maxAnalogIso
        ?: camera.isoMax?.let { minOf(it, 1600) }
        ?: 800
    return RECIPES.map { recipe ->
        QuickPreset(
            id = recipe.id,
            name = recipe.name,
            note = recipe.note,
            shutterNs = clampShutter((recipe.shutterSeconds * 1_000_000_000.0).toLong(), camera),
            iso = clampIso((analog * recipe.isoShare).toInt(), camera),
            focusAuto = recipe.autoFocus,
        )
    }
}

private fun clampShutter(ns: Long, camera: CameraCapability): Long {
    val min = camera.exposureTimeMinNs ?: return ns
    val max = camera.exposureTimeMaxNs ?: return ns
    return if (max < min) ns else ns.coerceIn(min, max)
}

private fun clampIso(iso: Int, camera: CameraCapability): Int {
    val min = camera.isoMin ?: 50
    val max = camera.isoMax ?: return iso.coerceAtLeast(min)
    val rounded = if (iso >= 100) (iso + 5) / 10 * 10 else iso
    return rounded.coerceIn(min, maxOf(min, max))
}

/** Applies a preset to the live settings, clamped to the selected lens. */
fun applyQuickPreset(settings: UserSettings, preset: QuickPreset, camera: CameraCapability?): UserSettings {
    val shutter = camera?.let { clampShutter(preset.shutterNs, it) } ?: preset.shutterNs
    val iso = camera?.let { clampIso(preset.iso, it) } ?: preset.iso
    val locked = lockIso(lockShutter(settings, shutter), iso)
    val autoFocus = preset.focusAuto && lensSupportsAutoFocus(camera?.afModes.orEmpty())
    return locked.copy(focusAuto = autoFocus, focusDiopters = if (autoFocus) locked.focusDiopters else preset.focusDiopters)
}

/** Preset matching the live settings, so the list can mark it. */
fun matchesQuickPreset(settings: UserSettings, preset: QuickPreset, camera: CameraCapability?): Boolean {
    if (camera == null || shutterFollowsScene(settings) || isoFollowsScene(settings)) return false
    val applied = applyQuickPreset(settings, preset, camera)
    return resolveExposureNs(settings.copy(exposureMode = applied.exposureMode), camera) == resolveExposureNs(applied, camera) &&
        settings.iso == applied.iso
}
