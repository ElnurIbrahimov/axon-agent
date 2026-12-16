package me.rerere.rikkahub.data.datastore

/**
 * Paper & Clay rollout: an install that predates the redesign is moved to the Clay theme once,
 * with wallpaper colours off, so the update is visible. Once the flag is set the owner's theme
 * choice is never touched again. Clay is [DEFAULT_THEME_ID], so the data layer needs no ui.theme import.
 */
internal fun Settings.withClaySwitch(): Settings =
    if (claySwitchApplied) {
        this
    } else {
        copy(themeId = DEFAULT_THEME_ID, dynamicColor = false, claySwitchApplied = true)
    }
