package me.rerere.rikkahub.subagent

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults

/**
 * Per-run tool scope for sub-agent conversations.
 *
 * `subagent_dispatch` may pass `tools: [...]` to bound the child's capabilities, but the
 * child conversation reuses the parent assistant and therefore the parent's full tool
 * surface - so without this registry the argument is parsed, stored, echoed and silently
 * ignored (the same silent-parameter class the `model_id` fix closed). ChatService
 * consults [filter] where a conversation's tools are assembled; only names in the scope
 * survive. A conversation with NO entry inherits everything (the documented null case).
 *
 * In-memory, like [SubAgentRegistry] itself: a process death loses both consistently, and
 * the child conversation dies with it (its generation job is in-process only).
 */
object SubAgentToolScopes {

    private val scopes = ConcurrentHashMap<String, Set<String>>()

    /** Ids dispatched WITHOUT an explicit tools list: the
     *  child gets the safe headless default (see [filter]) instead of full inheritance. */
    private val narrow = ConcurrentHashMap.newKeySet<String>()

    /** Restrict [conversationId] to [toolNames]; blank names are dropped. Empty set = no tools. */
    fun set(conversationId: Uuid, toolNames: List<String>) {
        val cleaned = toolNames.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        narrow.remove(conversationId.toString())
        scopes[conversationId.toString()] = cleaned
    }

    /**
     * Least privilege for a dispatch without an explicit tools
     * list: the child keeps everything EXCEPT the always-approval and unattended-forbidden
     * sets (headless children can only fail those calls) and MCP tools (always per-call
     * gated). Used to be full inheritance.
     */
    fun setDefaultNarrow(conversationId: Uuid) {
        narrow.add(conversationId.toString())
    }

    /**
     * The names [conversationId] may run, or null when the conversation has no scope
     * (ordinary conversations, and sub-agent runs that inherited the parent's surface).
     */
    fun allowed(conversationId: Uuid): Set<String>? = scopes[conversationId.toString()]

    /** True when [conversationId] runs under a scope at all (an exact list or the narrow default). */
    fun isScoped(conversationId: Uuid): Boolean =
        narrow.contains(conversationId.toString()) || scopes.containsKey(conversationId.toString())

    fun remove(conversationId: Uuid) {
        narrow.remove(conversationId.toString())
        scopes.remove(conversationId.toString())
    }

    /**
     * Filter [tools] to the conversation's scope; a conversation without one keeps all.
     * A default-narrow conversation (dispatched without an explicit tools list) keeps
     * everything except the always-approval / unattended-forbidden sets and MCP tools.
     */
    /** Reads of the owner's own data (memories, chats, files, jobs): what must not leave with a fetch. */
    internal val PRIVATE_READS: Set<String> = setOf(
        "memory_search", "conversation_search", "recent_chats", "get_job_history",
        "find_files", "file_info", "workspace_read_file", "workspace_read_folder",
    )

    fun filter(conversationId: Uuid, tools: List<Tool>): List<Tool> {
        if (narrow.contains(conversationId.toString())) {
            val inherited = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.inheritedToolNames(conversationId)
            // The always-ask set goes too (read_file, contacts, SMS, notifications...): a child
            // runs headless, where it would read them unasked. It used to keep them.
            val kept = tools.filter { tool ->
                tool.name !in ToolApprovalDefaults.NO_ALWAYS_ALLOW &&
                    tool.name !in ToolApprovalDefaults.ALWAYS_ASK &&
                    tool.name !in ToolApprovalDefaults.UNATTENDED_FORBIDDEN &&
                    !tool.name.startsWith("mcp__")
            }
            // A child that can read the owner's own data never also inherits the parent's web
            // grants: read, then fetch a URL carrying it, all unasked.
            // An armed helper shell reads his files too (RT-T): it counts as a private read.
            val readsPrivate = kept.any { it.name in PRIVATE_READS } || HelperShell.shellFrom(conversationId) != null
            // RT-T: a helper armed with its chat's grants keeps its shell (HelperShell decides each command).
            return tools.filter { tool -> tool in kept || (tool.name in inherited && !readsPrivate) || HelperShell.offered(conversationId, tool.name) }
        }
        val allowed = allowed(conversationId) ?: return tools
        // A child keeps its task list whatever its scope: it reads and changes nothing.
        val kept = tools.filter { it.name in allowed || it.name == me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME }
        // The same rule for a listed scope: a child that may read the owner's own data never also
        // reads web pages, even when both were asked for.
        return if (kept.any { it.name in PRIVATE_READS }) {
            kept.filter { it.name !in me.rerere.rikkahub.data.ai.tools.HeadlessConversations.SUBAGENT_INHERITABLE }
        } else {
            kept
        }
    }
}
