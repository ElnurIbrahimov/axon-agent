package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

/**
 * `tool_search` - the discovery half of deferred tool loading (tool-search round).
 *
 * The model calls it with a short query ("screen tap", "generate image", "ssh"); the tool
 * scores every tool in the run's FULL list (including ones hidden from the current schema),
 * returns the best matches with their one-line descriptions, and ACTIVATES them for the
 * following steps of the same turn. Activation is the shared [activated] set owned by the
 * generation loop, so the mutating side effect is visible where the exposure filter runs.
 */
internal fun buildToolSearchTool(
    full: List<Tool>,
    activated: MutableSet<String>,
): Tool = Tool(
    name = TOOL_SEARCH_NAME,
    description = """
        Find tools by keyword when the one you need is not in your current toolbox.
        MOST tools are deferred: you see a core set, and everything else (media generation,
        files, workspaces, ssh, termux, telegram admin, MCP, sensors, ...) is discoverable
        only through this tool. Call it with short keywords (verb + object, e.g.
        "screenshot", "generate image", "workspace shell", "delete file"). Matched tools are
        added to your toolbox immediately and can be called directly in your NEXT step.
        Search again with different words if the first query misses.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Short keyword query describing the capability you need (verb + object).")
                })
            },
            required = listOf("query"),
        )
    },
    parallelSafe = false,
    execute = { args ->
        val query = args.jsonObject["query"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val matches = rankToolMatches(query, full)
        val matchedNames = matches.mapTo(HashSet()) { it.name }
        var activatedNow = 0
        // Tools taken out to make room. [activated] iterates least recently used first.
        val putAway = mutableListOf<String>()
        for (tool in matches) {
            // Core tools are always in the toolbox; they take no slot.
            if (tool.name in CORE_TOOL_NAMES) continue
            if (tool.name in activated) {
                // Found again: now the most recently used.
                activated.remove(tool.name)
                activated.add(tool.name)
                continue
            }
            if (activated.size >= MAX_ACTIVATED_TOOLS) {
                // Full: once it was, every later search activated nothing for the rest of the
                // chat. Put away the least recently used tool this search did not find instead.
                val oldest = activated.firstOrNull { it !in matchedNames } ?: break
                activated.remove(oldest)
                putAway += oldest
            }
            activated.add(tool.name)
            activatedNow++
        }
        val available = { name: String -> name in activated || name in CORE_TOOL_NAMES }
        val payload = buildJsonObject {
            put("query", query)
            put("matched", matches.size)
            put("newly_activated", activatedNow)
            put("tools", buildJsonArray {
                matches.forEach { tool ->
                    add(buildJsonObject {
                        put("name", tool.name)
                        put("description", tool.description.lineSequence().first().trim().take(200))
                        // Only tools actually in the toolbox may claim
                        // availability; at the activation cap the rest used to be listed as
                        // "available_now" and then failed with tool_not_found.
                        put("status", if (available(tool.name)) "available_now" else "cap_reached")
                    })
                }
            })
            if (putAway.isNotEmpty()) {
                put("put_away", buildJsonArray { putAway.forEach { add(JsonPrimitive(it)) } })
            }
            if (matches.isEmpty()) {
                put(
                    "hint",
                    "No tools matched \"$query\". Try different keywords (verb + object), " +
                        "or a broader term like \"file\", \"media\", \"telegram\", \"screen\"."
                )
            } else if (matches.any { !available(it.name) }) {
                put(
                    "hint",
                    "Your toolbox is full: only the tools marked available_now can be called. " +
                        "Use one of those, or answer with what you have."
                )
            } else {
                put(
                    "hint",
                    "These tools are now in your toolbox - call the right one directly in " +
                        "your next step. Search again for anything else you still need." +
                        (if (putAway.isNotEmpty()) " To make room, the put_away tools left it; search again if you need one." else "")
                )
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)
