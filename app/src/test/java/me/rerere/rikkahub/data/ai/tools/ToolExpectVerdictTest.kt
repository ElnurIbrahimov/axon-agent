package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * audit-2026-10-25 1.2 - the semantics of "did what I asked for actually happen".
 *
 * These pin the two rules that make the predicate trustworthy: a known violation always wins, and an
 * expectation that could not be observed is never reported as satisfied.
 */
class ToolExpectVerdictTest {

    @Test
    fun `no expectation is trivially satisfied`() {
        assertEquals(ExpectVerdict.SATISFIED, evaluateExpect(ToolExpect.NONE))
        assertEquals(true, ToolExpect.NONE.isEmpty)
    }

    @Test
    fun `an observed match is satisfied`() {
        val verdict = evaluateExpect(
            expect = ToolExpect(packageName = "com.whatsapp", screenChanged = true),
            observedPackage = "com.whatsapp",
            observedScreenChanged = true,
        )
        assertEquals(ExpectVerdict.SATISFIED, verdict)
    }

    @Test
    fun `a wrong package is violated`() {
        assertEquals(
            ExpectVerdict.VIOLATED,
            evaluateExpect(
                expect = ToolExpect(packageName = "com.whatsapp"),
                observedPackage = "com.android.settings",
            ),
        )
    }

    @Test
    fun `an unchanged screen is violated when a change was requested`() {
        assertEquals(
            ExpectVerdict.VIOLATED,
            evaluateExpect(
                expect = ToolExpect(screenChanged = true),
                observedScreenChanged = false,
            ),
        )
    }

    @Test
    fun `missing text is violated and matching text is case-insensitive`() {
        assertEquals(
            ExpectVerdict.VIOLATED,
            evaluateExpect(
                expect = ToolExpect(textPresent = "Sent"),
                observedScreenText = "Message not delivered",
            ),
        )
        assertEquals(
            ExpectVerdict.SATISFIED,
            evaluateExpect(
                expect = ToolExpect(textPresent = "sent"),
                observedScreenText = "Message SENT to Bob",
            ),
        )
    }

    @Test
    fun `an unobservable expectation is never satisfied`() {
        // The tree could not be read back: we must not claim the tap worked.
        assertEquals(
            ExpectVerdict.UNVERIFIABLE,
            evaluateExpect(
                expect = ToolExpect(screenChanged = true),
                observedScreenChanged = null,
            ),
        )
        assertEquals(
            ExpectVerdict.UNVERIFIABLE,
            evaluateExpect(
                expect = ToolExpect(packageName = "com.whatsapp"),
                observedPackage = null,
            ),
        )
    }

    @Test
    fun `a known violation outranks an unverifiable one`() {
        // Package could not be observed (unverifiable) BUT the screen demonstrably did not change.
        assertEquals(
            ExpectVerdict.VIOLATED,
            evaluateExpect(
                expect = ToolExpect(packageName = "com.whatsapp", screenChanged = true),
                observedPackage = null,
                observedScreenChanged = false,
            ),
        )
    }

    @Test
    fun `one satisfied and one unobserved expectation is unverifiable`() {
        assertEquals(
            ExpectVerdict.UNVERIFIABLE,
            evaluateExpect(
                expect = ToolExpect(packageName = "com.whatsapp", screenChanged = true),
                observedPackage = "com.whatsapp",
                observedScreenChanged = null,
            ),
        )
    }
}
