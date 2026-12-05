package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 4.3 remainder - per-chat wallpaper precedence: conversation override beats the
 * assistant; "none"/"gradient" are modes; anything else is an image ref.
 */
class WallpaperResolveTest {

    @Test
    fun `conversation override wins over the assistant`() {
        assertEquals(
            WallpaperMode.None,
            resolveWallpaper("none", assistantGradient = true, assistantBackground = "file:///a.jpg"),
        )
        assertEquals(
            WallpaperMode.Gradient,
            resolveWallpaper("gradient", assistantGradient = false, assistantBackground = "file:///a.jpg"),
        )
        assertEquals(
            WallpaperMode.Image("file:///mine.jpg"),
            resolveWallpaper("file:///mine.jpg", assistantGradient = true, assistantBackground = null),
        )
    }

    @Test
    fun `blank inherits the assistant background`() {
        assertEquals(
            WallpaperMode.Gradient,
            resolveWallpaper(null, assistantGradient = true, assistantBackground = "file:///a.jpg"),
        )
        assertEquals(
            WallpaperMode.Gradient,
            resolveWallpaper("", assistantGradient = true, assistantBackground = null),
        )
        assertEquals(
            WallpaperMode.Image("file:///a.jpg"),
            resolveWallpaper(null, assistantGradient = false, assistantBackground = "file:///a.jpg"),
        )
        assertEquals(
            WallpaperMode.None,
            resolveWallpaper(null, assistantGradient = false, assistantBackground = null),
        )
    }
}
