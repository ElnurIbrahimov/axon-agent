package me.rerere.rikkahub.ui.pages.chat

/**
 * 2026-10-10 program Phase 5 - header secondary-line chip priority. The model name is the
 * information that must survive; quota/meter chips yield in order (wk first, then meter)
 * as the WINDOW narrows ([widthDp] is the window width; the model name ellipsizes to make
 * room). Pure so the policy is unit-testable.
 */
internal data class HeaderChipVisibility(
    val showWeek: Boolean,
    val showMeter: Boolean,
)

internal fun headerChipVisibility(widthDp: Int, hasMeter: Boolean): HeaderChipVisibility = when {
    widthDp >= 420 -> HeaderChipVisibility(showWeek = true, showMeter = hasMeter)
    widthDp >= 360 -> HeaderChipVisibility(showWeek = false, showMeter = hasMeter)
    else -> HeaderChipVisibility(showWeek = false, showMeter = false)
}

/** The "5h X%" part of a codex compact text ("5h X% · wk Y%"), week segment dropped. */
internal fun fiveHourOnly(codexText: String): String = codexText.substringBefore(" \u00b7 ")
