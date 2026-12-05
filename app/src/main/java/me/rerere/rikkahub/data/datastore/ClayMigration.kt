package me.rerere.rikkahub.data.datastore

import me.rerere.rikkahub.ui.theme.presets.CLAY_THEME_ID

/**
 * Paper & Clay rollout: an install that predates the redesign is moved to the Clay theme once,
 * with wallpaper colours off, so the update is visible. Once the flag is set the owner's theme
 * choice is never touched again.
 */
internal fun Settings.withClaySwitch(): Settings =
    if (claySwitchApplied) {
        this
    } else {
        copy(themeId = CLAY_THEME_ID, dynamicColor = false, claySwitchApplied = true)
    }
