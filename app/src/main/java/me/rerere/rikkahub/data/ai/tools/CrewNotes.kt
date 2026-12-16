package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage

/**
 * B7 crew: `appOrigin` of a crew task's cue as a 1:1 turn's input carries it (the app's words,
 * never his) and of the hidden record of its helpers' results (outside text: its sub-agent
 * report parts). Neither is where his turn starts (ShellRisk.turnStart) nor his typed words.
 * Kept out of ShellRisk, whose length is frozen (ShellRiskLineBudgetTest).
 */
object CrewNotes {
    const val CREW_CUE_ORIGIN = "crew_cue"
    const val CREW_RESULTS_ORIGIN = "crew_helper_results"

    /** A user message the crew writes into a turn ([CREW_CUE_ORIGIN], [CREW_RESULTS_ORIGIN]). */
    fun isCrewNote(message: UIMessage): Boolean =
        message.role == MessageRole.USER && (message.appOrigin == CREW_CUE_ORIGIN || message.appOrigin == CREW_RESULTS_ORIGIN)
}
