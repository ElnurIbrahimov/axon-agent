package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.subagent.SUBAGENT_DISPATCH_TOOL
import me.rerere.rikkahub.ui.components.subagent.SubAgentApprovalBody
import me.rerere.rikkahub.ui.components.subagent.TeamBrief
import me.rerere.rikkahub.ui.components.subagent.firstSentence
import me.rerere.rikkahub.ui.components.subagent.teamBriefsOf

/**
 * `subagent_dispatch` as a step: only while it waits for his OK (the approval card lists who
 * works on what), when he declined it, or for the moment it streams in. Once it runs, the team
 * card in the reply takes over (see isSubAgentTeamCard).
 */
object SubAgentDispatchToolUI : ToolUIRenderer {
    override val toolName: String = SUBAGENT_DISPATCH_TOOL

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.UserGroup

    @Composable
    override fun title(context: ToolUIContext): String {
        val briefs = remember(context.arguments) { teamBriefsOf(context.arguments) }
        return if (briefs.size > 1) {
            stringResource(R.string.subagent_team_of, briefs.size)
        } else {
            stringResource(R.string.subagent_result_chip_title, briefs.firstOrNull()?.shortName().orEmpty())
        }
    }

    @Composable
    override fun runningTitle(context: ToolUIContext): String = stringResource(R.string.subagent_team_running_title)

    @Composable
    override fun approvalTitle(context: ToolUIContext): String? {
        val count = remember(context.arguments) { teamBriefsOf(context.arguments).size }
        return if (count > 1) {
            stringResource(R.string.subagent_team_approval_team, count)
        } else {
            stringResource(R.string.subagent_team_approval_single)
        }
    }

    /** Who will work: the names, as he gave them (data, not wording). */
    override fun approvalDetail(context: ToolUIContext): String? =
        teamBriefsOf(context.arguments).map { it.shortName() }.filter { it.isNotEmpty() }.distinct()
            .joinToString(", ").ifEmpty { null }

    @Composable
    override fun ApprovalBody(context: ToolUIContext) {
        val briefs = remember(context.arguments) { teamBriefsOf(context.arguments) }
        SubAgentApprovalBody(briefs)
    }
}

/** A member's name for one line: its agent, else its label, else the start of its task. */
private fun TeamBrief.shortName(): String =
    agent?.trim()?.takeIf { it.isNotEmpty() }
        ?: label?.trim()?.takeIf { it.isNotEmpty() }
        ?: firstSentence(task, maxChars = 40)
