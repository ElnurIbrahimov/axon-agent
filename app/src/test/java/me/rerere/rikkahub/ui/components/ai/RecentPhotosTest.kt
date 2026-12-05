package me.rerere.rikkahub.ui.components.ai

import org.junit.Assert.assertEquals
import org.junit.Test

/** The "+" sheet's recent photos: what it asks for on each Android, what it may show, and how picks add up. */
class RecentPhotosTest {

    @Test
    fun `it asks for what each Android has`() {
        assertEquals(
            listOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"),
            recentPhotoPermissions(34),
        )
        assertEquals(listOf("android.permission.READ_MEDIA_IMAGES"), recentPhotoPermissions(33))
        assertEquals(listOf("android.permission.READ_EXTERNAL_STORAGE"), recentPhotoPermissions(26))
    }

    @Test
    fun `all photos, his chosen ones, or none`() {
        val all = setOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
        assertEquals(PhotoAccess.FULL, photoAccess(34) { it in all })
        assertEquals(PhotoAccess.PARTIAL, photoAccess(34) { it == "android.permission.READ_MEDIA_VISUAL_USER_SELECTED" })
        assertEquals(PhotoAccess.NONE, photoAccess(34) { false })
        // Before 14 there is no partial grant; before 13 it is the old storage read.
        assertEquals(PhotoAccess.NONE, photoAccess(33) { it == "android.permission.READ_MEDIA_VISUAL_USER_SELECTED" })
        assertEquals(PhotoAccess.FULL, photoAccess(30) { it == "android.permission.READ_EXTERNAL_STORAGE" })
        assertEquals(PhotoAccess.NONE, photoAccess(30) { it == "android.permission.READ_MEDIA_IMAGES" })
    }

    @Test
    fun `picks keep their order, a second tap unpicks, and the cap holds`() {
        var picked = emptyList<String>()
        picked = togglePick(picked, "a")
        picked = togglePick(picked, "b")
        picked = togglePick(picked, "c")
        assertEquals(listOf("a", "b", "c"), picked)
        picked = togglePick(picked, "b")
        assertEquals(listOf("a", "c"), picked)
        assertEquals(listOf("a", "c"), togglePick(picked, "d", max = 2))
        assertEquals(listOf("c"), togglePick(picked, "a", max = 2))
    }
}
