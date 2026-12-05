package me.rerere.rikkahub.ui.theme

/**
 * Capability-aware dynamic-color availability.
 *
 * The stored preference may request dynamic color, but the platform only produces it on
 * API 31+. The theme resolver, the preference switch and the theme picker must agree on the
 * *effective* state: keying the picker on the raw preference hid every manual theme on
 * Android 8-11 even though the switch was disabled there.
 */
internal data class ThemeAvailability(
    val supported: Boolean,
    val active: Boolean,
) {
    val showManualThemes: Boolean get() = !active
}

internal fun themeAvailability(requested: Boolean, sdkInt: Int): ThemeAvailability {
    val supported = sdkInt >= 31
    return ThemeAvailability(supported = supported, active = requested && supported)
}
