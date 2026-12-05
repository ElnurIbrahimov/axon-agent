package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * audit-2026-10-25 round 151 - every branch of the expectation evaluator and parser.
 *
 * `evaluateExpect` encodes a precedence rule that is easy to get wrong and impossible to test on a
 * device: a VIOLATED observation is final even when another expectation could not be checked, because a
 * known failure is stronger evidence than an unknown. The parser next to it must likewise degrade an
 * unparsable expectation to "no expectation" rather than to a silent claim that something was checked.
 *
 * These are pure functions, so the whole rule table is exercised here without Android.
 */
class ToolExpectBranchesTest {

    private fun expect(
        pkg: String? = null,
        text: String? = null,
        changed: Boolean? = null,
    ) = ToolExpect(packageName = pkg, textPresent = text, screenChanged = changed)

    // --- no expectation at all ---------------------------------------------------------------

    @Test
    fun `an empty expectation is satisfied without observing anything`() {
        assertEquals(ExpectVerdict.SATISFIED, evaluateExpect(ToolExpect.NONE))
    }

    // --- package ---------------------------------------------------------------------------

    @Test
    fun `matching package satisfies`() {
        assertEquals(
            ExpectVerdict.SATISFIED,
            evaluateExpect(expect(pkg = "com.a"), observedPackage = "com.a"),
        )
    }

    @Test
    fun `wrong package violates`() {
        assertEquals(
            ExpectVerdict.VIOLATED,
            evaluateExpect(expect(pkg = "com.a"), observedPackage = "com.b"),
        )
    }

    @Test
    fun `unobserved package is unverifiable`() {
        assertEquals(
            ExpectVerdict.UNVERIFIABLE,
            evaluateExpect(expect(pkg = "com.a"), observedPackage = null),
        )
    }

    // --- screen text -------------------------------------------------------------------------

    @Test
    fun `present text satisfies case-insensitively`() {
        assertEquals(
            ExpectVerdict.SATISFIED,
            evaluateExpect(expect(text = "SETTINGS"), observedScreenText = "open settings now"),
        )
    }

    @Test
    fun `absent text violates`() {
        assertEquals(
            ExpectVerdict.VIOLATED,
            evaluateExpect(expect(text = "settings"), observedScreenText = "home screen"),
        )
    }

    @Test
    fun `unobserved text is unverifiable`() {
        assertEquals(
            ExpectVerdict.UNVERIFIABLE,
            evaluateExpect(expect(text = "settings"), observedScreenText = null),
        )
    }

    // --- screen_changed -----------------------------------------------------------------------

    @Test
    fun `expected change that happened satisfies`() {
        assertEquals(
            ExpectVerdict.SATISFIED,
            evaluateExpect(expect(changed = true), observedScreenChanged = true),
        )
    }

    @Test
    fun `expected change that did not happen violates`() {
        assertEquals(
            ExpectVerdict.VIOLATED,
            evaluateExpect(expect(changed = true), observedScreenChanged = false),
        )
    }

    @Test
    fun `unobserved change is unverifiable`() {
        assertEquals(
            ExpectVerdict.UNVERIFIABLE,
            evaluateExpect(expect(changed = false), observedScreenChanged = null),
        )
    }

    // --- precedence --------------------------------------------------------------------------

    @Test
    fun `a known violation outranks an unchecked expectation`() {
        // package is wrong (decisive) while the text expectation cannot be checked at all.
        assertEquals(
            ExpectVerdict.VIOLATED,
            evaluateExpect(
                expect(pkg = "com.a", text = "hello"),
                observedPackage = "com.b",
                observedScreenText = null,
            ),
        )
    }

    @Test
    fun `an unchecked expectation downgrades a satisfied one`() {
        assertEquals(
            ExpectVerdict.UNVERIFIABLE,
            evaluateExpect(
                expect(pkg = "com.a", text = "hello"),
                observedPackage = "com.a",
                observedScreenText = null,
            ),
        )
    }

    @Test
    fun `everything observed and matching satisfies`() {
        assertEquals(
            ExpectVerdict.SATISFIED,
            evaluateExpect(
                expect(pkg = "com.a", text = "hello", changed = true),
                observedPackage = "com.a",
                observedScreenText = "say hello",
                observedScreenChanged = true,
            ),
        )
    }

    // --- parser ------------------------------------------------------------------------------

    @Test
    fun `a missing object parses to no expectation`() {
        assertEquals(ToolExpect.NONE, parseExpect(null))
    }

    @Test
    fun `a blank object parses to no expectation`() {
        assertEquals(ToolExpect.NONE, parseExpect(buildJsonObject { }))
    }

    @Test
    fun `blank and non-string values are dropped rather than treated as expectations`() {
        val parsed = parseExpect(
            buildJsonObject {
                put("package", JsonPrimitive("   "))
                put("text_present", JsonPrimitive(42))
            },
        )
        assertEquals(ToolExpect.NONE, parsed)
    }

    @Test
    fun `a well formed expectation is parsed field by field`() {
        val parsed = parseExpect(
            buildJsonObject {
                put("package", JsonPrimitive("com.a"))
                put("text_present", JsonPrimitive("hello"))
                put("screen_changed", JsonPrimitive(true))
            },
        )
        assertEquals("com.a", parsed.packageName)
        assertEquals("hello", parsed.textPresent)
        assertEquals(true, parsed.screenChanged)
    }

    @Test
    fun `a non-boolean screen_changed is dropped, not coerced`() {
        val parsed = parseExpect(
            buildJsonObject { put("screen_changed", JsonPrimitive("yes-please")) },
        )
        assertEquals(null, parsed.screenChanged)
    }
}
