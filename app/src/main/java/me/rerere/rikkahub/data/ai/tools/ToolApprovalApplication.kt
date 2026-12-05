package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.Tool

/**
 * The single place a resolved tool set is given the approval
 * policy.
 *
 * The policy lives in [ToolApprovalDefaults.requiresApproval], but the enforcement point in
 * the generation loop reads `Tool.needsApproval`. Applying the policy inside one factory
 * (`LocalTools.getTools`) covered only that factory: tools assembled anywhere else - memory
 * tools appended by the loop, future integration tools - carried the definition default
 * (`{ false }`) and never prompted, even when the policy said "per-call consent forever".
 *
 * Apply this to the FINAL list, after every factory has contributed, so a new tool cannot
 * ship ungated by construction.
 */
fun Tool.withApprovalPolicy(): Tool = when {
    // MCP tools carry their own decision from where they are built (the server's readOnly
    // declaration, the per-tool switch, the hardline floor first); forcing them back to
    // "ask" here made those settings do nothing.
    name.startsWith("mcp__") -> this
    ToolApprovalDefaults.requiresApproval(name) -> copy(needsApproval = { true })
    else -> this
}

fun List<Tool>.withApprovalPolicy(): List<Tool> = map { it.withApprovalPolicy() }
