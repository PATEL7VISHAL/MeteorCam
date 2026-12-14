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
    /** "scene" and "manual" are generated for the phone. "custom" is saved by the user. */
    val group: String = GROUP_SCENE,
)

const val GROUP_SCENE = "scene"
const val GROUP_MANUAL = "manual"
const val GROUP_CUSTOM = "custom"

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

/** Shutter and ISO pairs with infinity focus. Smaller shutters get more ISO. */
private val MANUAL_GRID = listOf(
    0.25 to 400, 0.5 to 400, 1.0 to 400, 2.0 to 400,
    0.25 to 800, 0.5 to 800, 1.0 to 800,
    0.25 to 1600, 0.5 to 1600, 1.0 to 1600,
    0.1 to 3200, 0.25 to 3200,
)

/** Builds the starter list from what this camera can do. Values stay inside its shutter and ISO limits. */
fun generateQuickPresets(camera: CameraCapability): List<QuickPreset> {
    val analog = camera.maxAnalogIso
        ?: camera.isoMax?.let { minOf(it, 1600) }
        ?: 800
    val manual = MANUAL_GRID.map { (seconds, iso) ->
        val ns = clampShutter((seconds * 1_000_000_000.0).toLong(), camera)
        val clamped = clampIso(iso, camera)
        QuickPreset(
            id = "manual_${seconds}_$iso",
            name = "${formatShutter(ns)} · ISO $clamped",
            note = "Infinity focus",
            shutterNs = ns,
            iso = clamped,
            group = GROUP_MANUAL,
        )
    }.distinctBy { it.shutterNs to it.iso }
    return RECIPES.map { recipe ->
        QuickPreset(
            id = recipe.id,
            name = recipe.name,
            note = recipe.note,
            shutterNs = clampShutter((recipe.shutterSeconds * 1_000_000_000.0).toLong(), camera),
            iso = clampIso((analog * recipe.isoShare).toInt(), camera),
            focusAuto = recipe.autoFocus,
        )
    } + manual
}

/** Keeps the user's own presets and swaps in a fresh generated set when the generated ids changed. */
fun mergeQuickPresets(stored: List<QuickPreset>, generated: List<QuickPreset>): List<QuickPreset> {
    val own = stored.filter { it.group == GROUP_CUSTOM }
    val oldIds = stored.filter { it.group != GROUP_CUSTOM }.map { it.id }
    return if (oldIds == generated.map { it.id }) stored else own + generated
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
