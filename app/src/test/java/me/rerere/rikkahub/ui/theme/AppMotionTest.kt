package me.rerere.rikkahub.ui.theme

import androidx.compose.animation.core.SnapSpec
import androidx.compose.material3.MotionScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** One motion system: every role reads the theme's scheme, pages never overshoot, and "Remove animations" snaps all. */
class AppMotionTest {

    private val scheme = MotionScheme.expressive()

    @Test
    fun `each role is the theme scheme's spec`() {
        val motion = AppMotion(scheme, reduced = false)
        assertEquals(scheme.fastSpatialSpec<Float>(), motion.fastSpatial<Float>())
        assertEquals(scheme.defaultSpatialSpec<Float>(), motion.spatial<Float>())
        assertEquals(scheme.slowSpatialSpec<Float>(), motion.slowSpatial<Float>())
        assertEquals(scheme.fastEffectsSpec<Float>(), motion.fastEffects<Float>())
        assertEquals(scheme.defaultEffectsSpec<Float>(), motion.effects<Float>())
        assertEquals(scheme.slowEffectsSpec<Float>(), motion.slowEffects<Float>())
    }

    @Test
    fun `pages ride the calm standard spring`() {
        val motion = AppMotion(scheme, reduced = false)
        assertEquals(MotionScheme.standard().slowSpatialSpec<Float>(), motion.page<Float>())
    }

    @Test
    fun `with animations off every role snaps`() {
        val motion = AppMotion(scheme, reduced = true)
        listOf(
            motion.fastSpatial<Float>(), motion.spatial<Float>(), motion.slowSpatial<Float>(),
            motion.fastEffects<Float>(), motion.effects<Float>(), motion.slowEffects<Float>(), motion.page<Float>(),
        ).forEach { spec -> assertTrue("$spec should snap", spec is SnapSpec<*>) }
    }
}
