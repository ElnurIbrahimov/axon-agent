package me.rerere.rikkahub.ui.components.ai

import me.rerere.rikkahub.data.codex.CodexAccount
import me.rerere.rikkahub.data.codex.CodexTokenStatus
import me.rerere.rikkahub.data.codex.CodexUsageSnapshot
import me.rerere.rikkahub.data.codex.CodexUsageWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexUsageTextTest {

    private fun account(
        usage: CodexUsageSnapshot? = null,
        enabled: Boolean = true,
        tokenStatus: CodexTokenStatus = CodexTokenStatus.AVAILABLE,
    ) = CodexAccount(
        id = "account",
        name = "Sam",
        chatgptAccountId = "acc",
        accessToken = "token",
        refreshToken = "refresh",
        expiresAt = 0L,
        enabled = enabled,
        tokenStatus = tokenStatus,
        usage = usage,
    )

    private fun snapshot(primaryUsed: Double?, secondaryUsed: Double?) = CodexUsageSnapshot(
        primary = primaryUsed?.let { CodexUsageWindow(usedPercent = it, windowMinutes = 300L) },
        secondary = secondaryUsed?.let { CodexUsageWindow(usedPercent = it, windowMinutes = 10_080L) },
    )

    private val labels: (Long?) -> String = { minutes ->
        when (minutes) {
            300L -> "5h"
            10_080L -> "wk"
            else -> ""
        }
    }

    @Test
    fun `compact text joins both windows with remaining percent`() {
        assertEquals("5h 62% · wk 91%", codexUsageCompactText(snapshot(38.0, 9.0), labels))
    }

    @Test
    fun `remaining percent is clamped against out-of-range reports`() {
        assertEquals(0, codexRemainingPercent(CodexUsageWindow(usedPercent = 130.0)))
        assertEquals(100, codexRemainingPercent(CodexUsageWindow(usedPercent = -5.0)))
        assertEquals(62, codexRemainingPercent(CodexUsageWindow(usedPercent = 37.6)))
    }

    @Test
    fun `null usage yields no text`() {
        assertNull(codexUsageCompactText(null, labels))
        assertNull(codexUsageCompactText(CodexUsageSnapshot(), labels))
    }

    @Test
    fun `prefers a healthy enabled account and falls back when none carry data`() {
        val disabledWithData = account(snapshot(10.0, null), enabled = false)
        val enabledNoData = account(null, enabled = true)
        val enabledWithData = account(snapshot(50.0, null), enabled = true)
        assertEquals(
            50.0,
            codexUsageSnapshot(listOf(disabledWithData, enabledNoData, enabledWithData))?.primary?.usedPercent,
        )
        assertEquals(
            10.0,
            codexUsageSnapshot(listOf(disabledWithData, enabledNoData))?.primary?.usedPercent,
        )
    }

    @Test
    fun `invalid token accounts are skipped while a healthy one has data`() {
        val invalidWithData = account(snapshot(5.0, null), enabled = true, tokenStatus = CodexTokenStatus.INVALID)
        val validWithData = account(snapshot(25.0, null), enabled = true)
        assertEquals(
            25.0,
            codexUsageSnapshot(listOf(invalidWithData, validWithData))?.primary?.usedPercent,
        )
    }

    @Test
    fun `unknown window minutes fall back to the bare percent`() {
        val usage = CodexUsageSnapshot(primary = CodexUsageWindow(usedPercent = 38.0))
        assertEquals("62%", codexUsageCompactText(usage, labels))
    }
}
