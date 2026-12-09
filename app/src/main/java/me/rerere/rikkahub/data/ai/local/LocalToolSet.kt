package me.rerere.rikkahub.data.ai.local

import android.util.Log
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool

private const val TAG = "LocalToolSet"

/** The memory tools: kept whatever the budget while memory is on, or the chat cannot remember. */
internal val LOCAL_MEMORY_TOOLS: Set<String> = setOf("memory_tool", "memory_search")

/**
 * Kept whatever the budget, when the assistant has them: the clock (a few hundred characters; the
 * context block gives only the date) and asking back (a small model that cannot ask guesses, and a
 * guess costs more than a question). On a CPU without a measured speed the budget is small enough
 * that the core set would otherwise squeeze them out.
 */
internal val LOCAL_TOOL_FLOOR: Set<String> = setOf("get_time_info", "ask_user")

/**
 * The tools a chat on the phone shows its model, by name, picked once per chat and then kept: the
 * tool list sits at the head of the prompt, and any change to it makes the engine read the whole
 * prompt again. That is also why there is no tool search on the phone.
 *
 * [reserved] are always kept (the memory tools while memory is on, a room's own tools, the floor)
 * and are counted first. Then [first] (the tools this chat already used), then [core] (the
 * everyday set), then the rest in the assistant's order, each while its declaration still fits
 * what is left of [budgetChars]; one that does not fit leaves the room to smaller ones. The names
 * come back in the assistant's own order.
 *
 * The declarations are measured as they are: no tool has a shorter form to fall back on.
 */
internal fun rankLocalTools(
    full: List<Tool>,
    reserved: Set<String>,
    first: Set<String>,
    core: Set<String>,
    budgetChars: Int,
): List<String> {
    fun rank(tool: Tool): Int = when (tool.name) {
        in reserved -> 0
        in first -> 1
        in core -> 2
        else -> 3
    }
    var used = 0
    val kept = HashSet<String>()
    // A stable sort: within a rank the assistant's order decides.
    for (tool in full.sortedBy(::rank)) {
        val cost = declarationChars(tool)
        if (tool.name !in reserved && used + cost > budgetChars) continue
        used += cost
        kept += tool.name
    }
    return full.map { it.name }.filter { it in kept }
}

/** About how many characters [tool]'s declaration takes in a request: its name, description and parameters. */
internal fun declarationChars(tool: Tool): Int {
    val schema = try {
        tool.parameters()
    } catch (e: Exception) {
        Log.w(TAG, "unreadable parameters of ${tool.name}", e)
        null
    }
    val parameters = (schema as? InputSchema.Obj)
        ?.let { it.properties.toString().length + it.required.orEmpty().sumOf { name -> name.length + 3 } }
        ?: 0
    return tool.name.length + tool.description.length + parameters + DECLARATION_FRAME_CHARS
}

/** The JSON around a declaration's own text: keys, quotes and braces. */
private const val DECLARATION_FRAME_CHARS = 64
