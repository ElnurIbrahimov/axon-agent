package me.rerere.rikkahub.ui.components.subagent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SculptureShaderSourceTest {
    @Test
    fun `the shader is AGSL, not GLSL`() {
        for (glslOnly in listOf("vec2", "vec3", "vec4", "mat2(", "gl_FragCoord", "gl_FragColor", "precision ", "#define")) {
            assertFalse("GLSL-only token $glslOnly", SCULPTURE_AGSL.contains(glslOnly))
        }
        assertTrue(SCULPTURE_AGSL.contains("half4 main(float2 fragCoord)"))
    }

    @Test
    fun `every uniform the composable sets is declared`() {
        assertTrue(SCULPTURE_UNIFORMS.contains("uWork"))
        for (name in SCULPTURE_UNIFORMS) assertTrue("missing $name", Regex("uniform float[234]? $name;").containsMatchIn(SCULPTURE_AGSL))
    }

    @Test
    fun `no eased speed multiplies the clock, so a presence change never jumps a phase`() {
        assertFalse(Regex("""uTime \* \(""").containsMatchIn(SCULPTURE_AGSL))
        assertTrue(SCULPTURE_AGSL.contains("0.9 * uWork"))
        assertTrue(SCULPTURE_AGSL.contains("1.3 * uWork"))
    }

    @Test
    fun `the frame loop runs while active and on until the last change has eased out`() {
        assertTrue(sculptureMoving(reduced = false, active = true, working = 0f, needs = 0f, done = 0f))
        // Just became done: working fades out while done fills in.
        assertTrue(sculptureMoving(reduced = false, active = false, working = 0.5f, needs = 0f, done = 0.5f))
        assertTrue(sculptureMoving(reduced = false, active = false, working = 0f, needs = 0.3f, done = 0f))
        assertTrue(sculptureMoving(reduced = false, active = false, working = 0f, needs = 0f, done = 0.5f))
        // Settled: idle, or fully done.
        assertFalse(sculptureMoving(reduced = false, active = false, working = 0f, needs = 0f, done = 0f))
        assertFalse(sculptureMoving(reduced = false, active = false, working = 0f, needs = 0f, done = 1f))
        // Reduced motion: never.
        assertFalse(sculptureMoving(reduced = true, active = true, working = 1f, needs = 1f, done = 0.5f))
    }

    @Test
    fun `needs-you holds still once its attention pulse is over`() {
        // The pulse counts as active; after it the tint stays at full but the frame loop stops
        // (the side panel stays composed while closed: a waiting teammate must not redraw forever).
        assertTrue(sculptureMoving(reduced = false, active = true, working = 0f, needs = 1f, done = 0f))
        assertFalse(sculptureMoving(reduced = false, active = false, working = 0f, needs = 1f, done = 0f))
        // Easing out once he answers.
        assertTrue(sculptureMoving(reduced = false, active = false, working = 0f, needs = 0.6f, done = 0f))
    }
}
