package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.ui.theme.presets.CLAY_THEME_ID
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** An install from before the redesign sees Clay once; after that its theme choice is kept. */
class ClayMigrationTest {

    @Test
    fun `an older install moves to clay with wallpaper colours off`() {
        val after = Settings(themeId = "sakura", dynamicColor = true).withClaySwitch()

        assertEquals(CLAY_THEME_ID, after.themeId)
        assertFalse(after.dynamicColor)
        assertTrue(after.claySwitchApplied)
    }

    @Test
    fun `once applied, the owner's later choice is left alone`() {
        val chosen = Settings(themeId = "ocean", dynamicColor = true, claySwitchApplied = true)

        assertSame(chosen, chosen.withClaySwitch())
    }

    @Test
    fun `the flag survives serialization and an old backup decodes without it`() {
        val roundTrip = JsonInstant.decodeFromString<Settings>(
            JsonInstant.encodeToString(Settings(claySwitchApplied = true))
        )
        assertTrue(roundTrip.claySwitchApplied)

        val old = JsonObject(
            JsonInstant.parseToJsonElement(JsonInstant.encodeToString(Settings()))
                .jsonObject.filterKeys { it != "claySwitchApplied" }
        )
        assertFalse(JsonInstant.decodeFromString<Settings>(old.toString()).claySwitchApplied)
    }
}
