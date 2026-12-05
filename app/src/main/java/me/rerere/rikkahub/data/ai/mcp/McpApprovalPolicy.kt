package me.rerere.rikkahub.data.ai.mcp

import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.isIrreversibleTool

/**
 * Per-server `readOnly` declaration.
 *
 * MCP tool names are an opaque, server-defined surface (`mcp__...`), so
 * [ToolApprovalDefaults.requiresApproval] deliberately fails closed for all of them and the
 * user had no way to say "this whole server is read-only" - every call to a read-only MCP
 * tool still raised an approval card. The declaration is now persisted on the server
 * (`McpCommonOptions.readOnly`) and this pure predicate decides the gate:
 *
 *  - hardline names that can never be blanket-approved, and names that delete, send or post,
 *    keep their per-call prompt even on a readOnly server ([mcpReadOnlyWaivable]; readOnly is not
 *    a bypass of the NO_ALWAYS_ALLOW classes);
 *  - on a readOnly server the remaining tools skip the prompt (the user vouched for the
 *    server's read-only nature when declaring it);
 *  - otherwise behaviour is unchanged: name policy OR the per-tool flag decides.
 *
 * Pure so the matrix is unit-tested; the caller passes the two central-policy answers.
 */
internal fun mcpToolRequiresApproval(
    alwaysAsk: Boolean,
    toolNeedsApproval: Boolean,
    serverReadOnly: Boolean,
    allowsAlwaysAllow: Boolean,
): Boolean = when {
    !allowsAlwaysAllow -> true
    // A read-only server skips the prompt, except for a tool the owner marked "Needs Approval".
    serverReadOnly -> toolNeedsApproval
    else -> alwaysAsk || toolNeedsApproval
}

/**
 * Whether a readOnly declaration may waive the prompt for the tool the server calls [bare]
 * (its own name, without the `mcp__server__` prefix, which is in no list): not a hardline name,
 * and not one that deletes, sends, posts, pushes or uploads ([isIrreversibleTool], read as an MCP
 * name), whatever the server claims.
 */
internal fun mcpReadOnlyWaivable(bare: String) =
    ToolApprovalDefaults.grantableBeyondChat(bare) && !isIrreversibleTool(bare, mcp = true)

/** True when the server with [serverId] carries the readOnly declaration. */
internal fun isMcpServerReadOnly(
    servers: List<McpServerConfig>,
    serverId: kotlin.uuid.Uuid,
): Boolean = servers.firstOrNull { it.id == serverId }?.commonOptions?.readOnly == true
