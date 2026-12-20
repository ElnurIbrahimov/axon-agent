package me.rerere.rikkahub.data.ai.tools.local

import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.AgentTurnTracker
import me.rerere.rikkahub.data.ai.conversationUuid
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.service.ActionLogEntry
import me.rerere.rikkahub.service.RikkaAccessibilityService

private val ALLOWED_BY = setOf("text", "content_description", "view_id_resource_name")
private const val MATCH_CAP = 50

/** P4 - find_node's wait_ms ceiling and how often it looks again. */
private const val MAX_WAIT_MS = 10_000
private const val WAIT_POLL_MS = 400L

private data class NodeMatch(val node: AccessibilityNodeInfo, val traversalIndex: Int)

/**
 * Matches nodes via the same traversal (and therefore the same traversalIndex numbering)
 * as read_window_tree, so returned node_ids agree across tools and a node visible in the
 * tree can never be no_match. Exact string match per axis. recycle stays OFF because
 * matched nodes are retained for clicking.
 */
private fun findMatchesUnified(
    svc: RikkaAccessibilityService,
    root: AccessibilityNodeInfo,
    by: String,
    value: String,
    /** P3 - exact (default), contains or ignore_case; a view id always compares exactly. */
    mode: String? = null,
): Pair<List<NodeMatch>, Boolean> {
    val out = mutableListOf<NodeMatch>()
    val (_, _, truncated) = svc.traverseTree(
        root = root,
        filter = { n, _ ->
            when (by) {
                "text" -> selectorMatches(n.text?.toString(), value, mode)
                "content_description" -> selectorMatches(n.contentDescription?.toString(), value, mode)
                "view_id_resource_name" -> n.viewIdResourceName == value
                else -> false
            }
        },
        cap = MATCH_CAP,
        emit = { n, _, idx -> out.add(NodeMatch(n, idx)) },
    )
    return out to truncated
}

/**
 * The node a click_node or set_text call names, found on [root] as the tool finds it: its node_id,
 * else the nth match (default the first) of by/value under its match mode. Null when it names
 * nothing there. The approval probe uses this so the card judges and shows the element the tool
 * will really act on.
 */
internal fun selectedNode(svc: RikkaAccessibilityService, root: AccessibilityNodeInfo, input: JsonObject): AccessibilityNodeInfo? {
    fun str(key: String) = (input[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
    val rawNodeId = str("node_id")
    if (rawNodeId != null) {
        val (windowId, index) = parseNodeId(rawNodeId) ?: return null
        return resolveByNodeId(svc, root, windowId, index).first
    }
    val by = str("by")?.takeIf { it in ALLOWED_BY } ?: return null
    val value = str("value") ?: return null
    val nth = (input["nth"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull ?: 0
    if (nth < 0) return null
    return findMatchesUnified(svc, root, by, value, str("match")).first.getOrNull(nth)?.node
}

/**
 * Resolves a read_window_tree node_id back to a live node. Returns the node or null with
 * a reason string. Staleness detection: window changed, index out of range, or the node
 * is no longer visible.
 */
internal fun resolveByNodeId(
    svc: RikkaAccessibilityService,
    root: AccessibilityNodeInfo,
    windowId: Int,
    traversalIndex: Int,
): Pair<AccessibilityNodeInfo?, String?> {
    if (root.windowId != windowId) return null to "stale_node_id"
    var found: AccessibilityNodeInfo? = null
    // filter=true makes emitted == seen, so cap=traversalIndex stops exactly at the node.
    svc.traverseTree(
        root = root,
        filter = { _, _ -> true },
        cap = traversalIndex,
        emit = { n, _, idx -> if (idx == traversalIndex) found = n },
    )
    val node = found ?: return null to "stale_node_id"
    if (!node.isVisibleToUser) return null to "stale_node_id"
    // The index now holds a different element than the one this id was handed out for (a list
    // loaded, a row was added above it): acting would press the wrong thing.
    if (!NodeIdLedger.matches("$windowId:$traversalIndex", nodeFingerprint(node))) return null to "stale_node_id"
    return node to null
}

/**
 * A replayed step's element may not be there yet (the app is still opening or loading): look again
 * every [WAIT_POLL_MS], for up to [waitMs], until the expected app is in front and the selector matches.
 */
private suspend fun awaitSelector(
    svc: RikkaAccessibilityService,
    by: String,
    value: String,
    mode: String?,
    pkgFilter: String?,
    waitMs: Int,
) {
    val deadline = android.os.SystemClock.uptimeMillis() + waitMs
    while (true) {
        val root = svc.rootInActiveWindow
        if (root != null && (pkgFilter == null || pkgFilter == root.packageName?.toString()) &&
            findMatchesUnified(svc, root, by, value, mode).first.isNotEmpty()
        ) {
            return
        }
        if (android.os.SystemClock.uptimeMillis() >= deadline) return
        kotlinx.coroutines.delay(WAIT_POLL_MS)
    }
}

/**
 * What a click pressed, described so a saved workflow can find it again: its words (a row's first
 * line when it has none of its own), description, view id, class, place on the 0-999 grid and app.
 * A field's typed text and a password are never kept.
 */
private fun clickedTarget(svc: RikkaAccessibilityService, node: AccessibilityNodeInfo, pkg: String): JsonObject {
    val rect = android.graphics.Rect().also(node::getBoundsInScreen)
    val (screenW, screenH) = realScreenSize(svc)
    val own = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    val description = node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    val words = when {
        node.isEditable || node.isPassword -> null
        own != null -> own
        description == null -> nodeLabel(node)
        else -> null
    }
    val locator = NodeLocator(
        text = words?.take(80),
        description = description?.take(80),
        viewId = node.viewIdResourceName?.takeIf { it.isNotBlank() },
        className = node.className?.toString(),
        nx = if (screenW > 0) rect.centerX() * NORMALIZED_GRID / screenW else null,
        ny = if (screenH > 0) rect.centerY() * NORMALIZED_GRID / screenH else null,
    )
    return JsonObject(locator.toJson() + ("package" to kotlinx.serialization.json.JsonPrimitive(pkg)))
}

/**
 * T9: why find_node may not read the window in front, of [currentApp], in [conversationId]; null
 * when it may. A call the 8-hour app grant alone approved (ScreenReadGrants) reads that app's
 * window only, as read_window_tree's filter does: another app in front (split screen, a switch
 * since the approval) is refused, and the next call asks him. Otherwise the package_name it asked
 * for ([requested]) is the check. The refusal names the app in front ("current"), so the model can
 * tell what happened; that window's title and nodes are never read ([findNodeScreenState]).
 */
internal fun findNodeWindowRefusal(conversationId: String?, requested: String?, currentApp: String): JsonObject? {
    val granted = me.rerere.rikkahub.data.ai.tools.ScreenReadGrants.of(conversationId, "find_node")
    val allowed = granted ?: requested ?: return null
    if (allowed == currentApp) return null
    return buildJsonObject {
        put("error", "wrong_foreground_app")
        put("current", currentApp)
        if (granted != null) {
            put("detail", "The 8-hour grant that approved this read covers $granted only. Call again and the user will be asked.")
        }
        put("matches", buildJsonArray {})
    }
}

/**
 * The screen_state find_node hands back. It is read after the matches, and the window in front may
 * have changed since (a wait_ms poll, a switch): when that app is not one this call may read
 * ([findNodeWindowRefusal]), its package and window title are left out, as its nodes were.
 */
internal fun findNodeScreenState(conversationId: String?, requested: String?, state: JsonObject): JsonObject {
    val front = (state["package"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
    if (findNodeWindowRefusal(conversationId, requested, front) == null) return state
    return JsonObject(state - "package" - "window")
}

/**
 * Polls until [find] matches something in a window this call may read, or [deadlineMs] (an uptime)
 * passes. Returns the window the matches came from with them: node ids and the ledger are keyed by
 * that window's id, which is no longer the first window's when a match turned up in a later one.
 */
internal suspend fun <W : Any, F> pollForMatches(
    first: W,
    firstFound: F,
    isEmpty: (F) -> Boolean,
    deadlineMs: Long,
    pollMs: Long,
    now: () -> Long,
    next: () -> W?,
    readable: (W) -> Boolean,
    find: (W) -> F,
): Pair<W, F> {
    var window = first
    var found = firstFound
    while (isEmpty(found) && now() < deadlineMs) {
        kotlinx.coroutines.delay(pollMs)
        val fresh = next() ?: continue
        // The window in front may have changed while it waited: another app's is not read.
        if (!readable(fresh)) continue
        window = fresh
        found = find(fresh)
    }
    return window to found
}

private fun parseSelector(input: kotlinx.serialization.json.JsonElement): Triple<String?, String?, String?> {
    val by = input.jsonObject["by"]?.jsonPrimitive?.contentOrNull
    val value = input.jsonObject["value"]?.jsonPrimitive?.contentOrNull
    val pkg = input.jsonObject["package_name"]?.jsonPrimitive?.contentOrNull
    return Triple(by, value, pkg)
}

fun findNodeTool(
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "find_node",
    description = """
        Find accessibility nodes in the active window matching a selector. by: text |
        content_description | view_id_resource_name. Returns {matches: [...]} with at most 50
        node summaries. Use read_window_tree first to see what's available, then this for
        targeted lookups. Matching runs over the same traversal as read_window_tree, so
        returned node_ids agree across both tools; truncated=true means more than 50 nodes
        matched.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("by", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add("text"); add("content_description"); add("view_id_resource_name") })
                    put("description", "Selector axis")
                })
                put("value", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact value to match")
                })
                put("package_name", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional foreground package guard")
                })
                put("match", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add(MATCH_EXACT); add(MATCH_CONTAINS); add(MATCH_IGNORE_CASE) })
                    put("description", "How value compares: exact (default), contains (any part, any case) or ignore_case")
                })
                put("wait_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "Wait up to this long (max 10000) for a match to appear, e.g. after opening a page")
                })
            },
            required = listOf("by", "value")
        )
    },
    execute = { input ->
        me.rerere.rikkahub.service.RikkaAccessibilityService.instance?.let { wakeScreenIfNeeded(it) }
        val (by, value, pkgFilter) = parseSelector(input)
        if (by == null || by !in ALLOWED_BY || value == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "by must be one of [text, content_description, view_id_resource_name] and value is required")
                    }.toString()
                )
            )
        }
        val payload = AccessibilityServiceHandle.withService { svc ->
            val root = svc.rootInActiveWindow
            if (root == null) {
                return@withService buildJsonObject {
                    put("error", "no_active_window")
                    put("matches", buildJsonArray {})
                }
            }
            val pkg = root.packageName?.toString().orEmpty()
            findNodeWindowRefusal(invocationContext.callerConversationId, pkgFilter, pkg)?.let { return@withService it }
            val mode = input.jsonObject["match"]?.jsonPrimitive?.contentOrNull
            // P4 - waiting here costs one call instead of a screenshot-and-retry loop.
            val waitMs = (input.jsonObject["wait_ms"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, MAX_WAIT_MS)
            val (readRoot, found) = pollForMatches(
                first = root,
                firstFound = findMatchesUnified(svc, root, by, value, mode),
                isEmpty = { it.first.isEmpty() },
                deadlineMs = android.os.SystemClock.uptimeMillis() + waitMs,
                pollMs = WAIT_POLL_MS,
                now = { android.os.SystemClock.uptimeMillis() },
                next = { svc.rootInActiveWindow },
                readable = { fresh ->
                    findNodeWindowRefusal(invocationContext.callerConversationId, pkgFilter, fresh.packageName?.toString().orEmpty()) == null
                },
                find = { fresh -> findMatchesUnified(svc, fresh, by, value, mode) },
            )
            val (matches, truncated) = found
            svc.appendLog(
                ActionLogEntry(
                    type = "find_node",
                    paramsSummary = "$by=\"${value.take(40)}\" -> ${matches.size}",
                    success = true,
                    timestampMs = System.currentTimeMillis(),
                )
            )
            buildJsonObject {
                put("matches", buildJsonArray {
                    // Keyed by the window the matches came from (a later one after a wait).
                    matches.forEach { m ->
                        NodeIdLedger.remember("${readRoot.windowId}:${m.traversalIndex}", nodeFingerprint(m.node))
                        add(nodeToJson(m.node, readRoot.windowId, m.traversalIndex))
                    }
                })
                if (truncated) put("truncated", true)
                put("screen_state", findNodeScreenState(invocationContext.callerConversationId, pkgFilter, screenStateJson(svc, screenChanged = null)))
            }
        }
        streamer.streamIfHeadless(invocationContext, "FindNode $by=\"${value.take(30)}\"")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun clickNodeTool(
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "click_node",
    description = """
        Click a node. Preferred selector: node_id from read_window_tree / find_node. Alternative:
        by (text | content_description | view_id_resource_name) + value with optional nth. If the
        matched node is not clickable, the nearest clickable ancestor is clicked. On stale_node_id
        the screen changed since your last read: re-run read_window_tree. The result carries an
        "after" object; check screen_changed to confirm the click did something.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("node_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Node handle from read_window_tree/find_node (\"windowId:index\"). Preferred over by/value; on a stale id you get stale_node_id and should re-read the tree.")
                })
                put("by", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add("text"); add("content_description"); add("view_id_resource_name") })
                })
                put("value", buildJsonObject { put("type", "string") })
                put("package_name", buildJsonObject { put("type", "string") })
                put("nth", buildJsonObject {
                    put("type", "integer")
                    put("description", "Zero-based index when multiple nodes match (default 0)")
                })
                put("expect", me.rerere.rikkahub.data.ai.tools.expectSchema())
                put("match", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add(MATCH_EXACT); add(MATCH_CONTAINS); add(MATCH_IGNORE_CASE) })
                    put("description", "How value compares: exact (default), contains (any part, any case) or ignore_case")
                })
                put("locator", buildJsonObject {
                    put("type", "object")
                    put("description", "A saved step's target described several ways (text, description, view_id, class, nx/ny, row); used when by/value finds nothing")
                })
                put("wait_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "With by/value: wait up to this long (max 10000) for the app (package_name) and the element to appear")
                })
            },
        )
    },
    execute = { input ->
        AgentTurnTracker.recordAutomationAction(invocationContext.conversationUuid())
        RikkaAccessibilityService.instance?.let { wakeScreenIfNeeded(it) }
        val (by, value, pkgFilter) = parseSelector(input)
        val nth = input.jsonObject["nth"]?.jsonPrimitive?.intOrNull ?: 0
        val rawNodeId = input.jsonObject["node_id"]?.jsonPrimitive?.contentOrNull
        val parsedNodeId = rawNodeId?.let { parseNodeId(it) }
        if (rawNodeId != null && parsedNodeId == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "node_id must look like \"windowId:index\" as returned by read_window_tree")
                    }.toString()
                )
            )
        }
        if (rawNodeId == null && (by == null || by !in ALLOWED_BY || value == null)) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "provide node_id, or by (one of [text, content_description, view_id_resource_name]) plus value")
                    }.toString()
                )
            )
        }
        if (nth < 0) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "nth must be >= 0")
                    }.toString()
                )
            )
        }
        val waitMs = (input.jsonObject["wait_ms"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, MAX_WAIT_MS)
        val payload = AccessibilityServiceHandle.withService { svc ->
            // A replayed step waits for its app and element before the guard and the click look.
            if (parsedNodeId == null && waitMs > 0) {
                awaitSelector(svc, by!!, value!!, input.jsonObject["match"]?.jsonPrimitive?.contentOrNull, pkgFilter, waitMs)
            }
            // P2 - a node may sit in a dialog or the keyboard, not the active window: act (and guard) there.
            withActionEnvelope(svc, me.rerere.rikkahub.data.ai.tools.expectOf(input), windowId = parsedNodeId?.first) { _ ->
                val root = parsedNodeId?.let { rootForWindow(svc, it.first) } ?: svc.rootInActiveWindow
                    ?: return@withActionEnvelope buildJsonObject { put("error", "no_active_window") }
                val pkg = root.packageName?.toString().orEmpty()
                if (pkgFilter != null && pkgFilter != pkg) {
                    return@withActionEnvelope buildJsonObject {
                        put("error", "wrong_foreground_app")
                        put("current", pkg)
                    }
                }
                val (target, staleReason) = if (parsedNodeId != null) {
                    resolveByNodeId(svc, root, parsedNodeId.first, parsedNodeId.second)
                } else {
                    val (matches, truncated) = findMatchesUnified(svc, root, by!!, value!!, input.jsonObject["match"]?.jsonPrimitive?.contentOrNull)
                    when {
                        matches.isEmpty() -> null to "no_match"
                        nth >= matches.size -> return@withActionEnvelope buildJsonObject {
                            put("error", "nth_out_of_range")
                            put("available", matches.size)
                            if (truncated) put("truncated", true)
                        }
                        else -> matches[nth].node to null
                    }
                }
                // P3 - a saved step's locator finds the element after the app moved or renamed it.
                val located = if (target == null && staleReason == "no_match") {
                    locatorOf(input.jsonObject["locator"] as? kotlinx.serialization.json.JsonObject)?.let { locator ->
                        locateByFeatures(svc, root, locator)
                    }
                } else {
                    null
                }
                if (target == null && located == null) {
                    return@withActionEnvelope buildJsonObject {
                        put("error", staleReason ?: "no_match")
                        if (staleReason == "stale_node_id") {
                            put("hint", "the screen changed since read_window_tree; re-run it and use a fresh node_id")
                        }
                    }
                }
                // A locator-found element was not what the step named: never one that sends, pays,
                // deletes, accepts or grants (F8 only saw the recorded label).
                located?.first?.let(::nodeLabel)?.let { label ->
                    me.rerere.rikkahub.data.ai.tools.SensitiveTargets.classify(label)?.let { kind ->
                        return@withActionEnvelope buildJsonObject {
                            put("error", "sensitive_target")
                            put("hint", "the saved step's element is gone; the closest one on screen is \"$label\", which would ${kind.wire} something")
                        }
                    }
                }
                val chosen = target ?: located!!.first
                val clickable = svc.resolveClickable(chosen)
                    ?: return@withActionEnvelope buildJsonObject { put("error", "no_clickable_ancestor") }
                // What this click really presses, read right before it does, against what the owner approved.
                pressRefusal { cautious -> pressTarget(clickable, root.packageName?.toString(), cautious, matched = chosen) }
                    ?.let { return@withActionEnvelope it }
                val ok = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                svc.appendLog(
                    ActionLogEntry(
                        type = "click_node",
                        paramsSummary = (rawNodeId ?: "$by=\"${value?.take(40)}\" nth=$nth") + " -> " + if (ok) "ok" else "fail",
                        success = ok,
                        timestampMs = System.currentTimeMillis(),
                    )
                )
                buildJsonObject {
                    put("success", ok)
                    put("clicked", buildJsonObject {
                        val rect = android.graphics.Rect()
                        clickable.getBoundsInScreen(rect)
                        put("bounds", buildJsonArray {
                            add(rect.left); add(rect.top); add(rect.right); add(rect.bottom)
                        })
                        // Same redaction as nodeToJson: a clicked password
                        // field reports no content.
                        put("text", if (clickable.isPassword) "" else (clickable.text?.toString() ?: ""))
                        put("resolved_via_ancestor", clickable !== chosen)
                    })
                    located?.let { put("matched_by", "locator"); put("locator_score", it.second) }
                    // "Save as workflow" keeps a node_id click by what it pressed.
                    put("target", clickedTarget(svc, chosen, pkg))
                }
            }
        }
        streamer.streamIfHeadless(invocationContext, "ClickNode " + (rawNodeId ?: "$by=\"${value?.take(30)}\""))
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

/**
 * Type text into an editable accessibility node by selector. Works on standard input fields
 * (URL bars, search boxes, form fields, IME-driven text views). Does NOT work on terminals
 * like Termux because they render to a Surface and do not expose editable nodes; for Termux
 * use termux_run_command instead.
 */
fun setTextTool(
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "set_text",
    description = """
        Type or replace text in an editable field, selected by node_id (preferred) or by/value.
        Type or replace text in an editable input field on screen. Find the field by selector
        (text / content_description / view_id_resource_name). Works for URL bars, search boxes,
        form fields. Does NOT work for terminals like Termux that render natively - for Termux
        use termux_run_command if that tool is enabled, otherwise report that terminals cannot
        be typed into. Returns {success, set_to, ...} or a structured error. The result carries
        an "after" object; check screen_changed in the after object to confirm the text landed.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("node_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Node handle from read_window_tree/find_node (\"windowId:index\"). Preferred over by/value; on a stale id you get stale_node_id and should re-read the tree.")
                })
                put("by", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add("text"); add("content_description"); add("view_id_resource_name") })
                    put("description", "Selector axis to find the editable node")
                })
                put("value", buildJsonObject {
                    put("type", "string")
                    put("description", "Selector value to match against")
                })
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "The text to set on the matched node")
                })
                put("package_name", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional foreground package guard")
                })
                put("nth", buildJsonObject {
                    put("type", "integer")
                    put("description", "Zero-based index when multiple nodes match (default 0)")
                })
                put("expect", me.rerere.rikkahub.data.ai.tools.expectSchema())
                put("match", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add(MATCH_EXACT); add(MATCH_CONTAINS); add(MATCH_IGNORE_CASE) })
                    put("description", "How value compares: exact (default), contains (any part, any case) or ignore_case")
                })
                put("wait_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "With by/value: wait up to this long (max 10000) for the app (package_name) and the field to appear")
                })
            },
            required = listOf("text")
        )
    },
    execute = { input ->
        AgentTurnTracker.recordAutomationAction(invocationContext.conversationUuid())
        RikkaAccessibilityService.instance?.let { wakeScreenIfNeeded(it) }
        val (by, value, pkgFilter) = parseSelector(input)
        val nth = input.jsonObject["nth"]?.jsonPrimitive?.intOrNull ?: 0
        val newText = input.jsonObject["text"]?.jsonPrimitive?.contentOrNull
        val rawNodeId = input.jsonObject["node_id"]?.jsonPrimitive?.contentOrNull
        val parsedNodeId = rawNodeId?.let { parseNodeId(it) }
        if (newText == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "text is required") }.toString()
                )
            )
        }
        if (rawNodeId != null && parsedNodeId == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "node_id must look like \"windowId:index\" as returned by read_window_tree")
                    }.toString()
                )
            )
        }
        if (rawNodeId == null && (by == null || by !in ALLOWED_BY || value == null)) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "provide node_id, or by (one of [text, content_description, view_id_resource_name]) plus value")
                    }.toString()
                )
            )
        }
        if (nth < 0) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "nth must be >= 0") }.toString()
                )
            )
        }
        val waitMs = (input.jsonObject["wait_ms"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, MAX_WAIT_MS)
        val payload = AccessibilityServiceHandle.withService { svc ->
            // A replayed step waits for its app and field before the guard and the typing look.
            if (parsedNodeId == null && waitMs > 0) {
                awaitSelector(svc, by!!, value!!, input.jsonObject["match"]?.jsonPrimitive?.contentOrNull, pkgFilter, waitMs)
            }
            // P2 - a node may sit in a dialog or the keyboard, not the active window: act (and guard) there.
            withActionEnvelope(svc, me.rerere.rikkahub.data.ai.tools.expectOf(input), windowId = parsedNodeId?.first) { _ ->
                val root = parsedNodeId?.let { rootForWindow(svc, it.first) } ?: svc.rootInActiveWindow
                    ?: return@withActionEnvelope buildJsonObject { put("error", "no_active_window") }
                val pkg = root.packageName?.toString().orEmpty()
                if (pkgFilter != null && pkgFilter != pkg) {
                    return@withActionEnvelope buildJsonObject {
                        put("error", "wrong_foreground_app")
                        put("current", pkg)
                    }
                }
                val (target, staleReason) = if (parsedNodeId != null) {
                    resolveByNodeId(svc, root, parsedNodeId.first, parsedNodeId.second)
                } else {
                    val (matches, truncated) = findMatchesUnified(svc, root, by!!, value!!, input.jsonObject["match"]?.jsonPrimitive?.contentOrNull)
                    when {
                        matches.isEmpty() -> null to "no_match"
                        nth >= matches.size -> return@withActionEnvelope buildJsonObject {
                            put("error", "nth_out_of_range")
                            put("available", matches.size)
                            if (truncated) put("truncated", true)
                        }
                        else -> matches[nth].node to null
                    }
                }
                if (target == null) {
                    return@withActionEnvelope buildJsonObject {
                        put("error", staleReason ?: "no_match")
                        if (staleReason == "stale_node_id") {
                            put("hint", "the screen changed since read_window_tree; re-run it and use a fresh node_id")
                        }
                    }
                }
                // ACTION_SET_TEXT requires the node to be editable. Walk up the parent chain
                // looking for one - some apps wrap their EditText in a non-editable container.
                var editable: AccessibilityNodeInfo? = target
                while (editable != null && !editable.isEditable) {
                    editable = editable.parent
                }
                if (editable == null) {
                    return@withActionEnvelope buildJsonObject {
                        put("error", "node_not_editable")
                        put("recovery", "The matched node is not an editable input. Terminals (Termux) render natively and do not expose editable nodes; if the termux_run_command tool is enabled use it instead, otherwise report that terminals cannot be typed into.")
                    }
                }
                // Phase 7.6 - never type into password fields. The agent-keyboard already
                // refuses to READ them; set_text is the same capability by a different
                // route, so it refuses too. Checks both the resolved editable node and the
                // originally-matched node (either can carry the password flag).
                if (editable.isPassword || target.isPassword) {
                    svc.appendLog(
                        ActionLogEntry(
                            type = "set_text",
                            paramsSummary = (rawNodeId ?: "$by=\"${value?.take(30)}\"") + " -> refused (password field)",
                            success = false,
                            timestampMs = System.currentTimeMillis(),
                        )
                    )
                    return@withActionEnvelope buildJsonObject {
                        put("error", "password_field")
                        put("recovery", "Password fields cannot be filled by automation. Ask the user to type into it themselves.")
                    }
                }
                val args = android.os.Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        newText
                    )
                }
                val ok = editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                svc.appendLog(
                    ActionLogEntry(
                        type = "set_text",
                        paramsSummary = (rawNodeId ?: "$by=\"${value?.take(30)}\"") + " -> \"${newText.take(30)}\"",
                        success = ok,
                        timestampMs = System.currentTimeMillis(),
                    )
                )
                buildJsonObject {
                    put("success", ok)
                    if (!ok) put("reason", "action_rejected")
                    put("set_to", newText)
                }
            }
        }
        streamer.streamIfHeadless(invocationContext, "SetText " + (rawNodeId ?: "$by=\"${value?.take(20)}\"") + " -> \"${newText.take(20)}\"")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

/**
 * P3 - the visible element that best fits a saved step's [locator] (text, description, view id,
 * class and position), or null when nothing fits well enough or two fit equally.
 */
internal fun locateByFeatures(
    svc: RikkaAccessibilityService,
    root: AccessibilityNodeInfo,
    locator: NodeLocator,
): Pair<AccessibilityNodeInfo, Int>? {
    val (screenW, screenH) = realScreenSize(svc)
    val candidates = mutableListOf<Pair<AccessibilityNodeInfo, NodeFeatures>>()
    svc.traverseTree(
        root = root,
        filter = { n, _ -> n.isVisibleToUser && (n.isClickable || !n.text.isNullOrEmpty() || !n.contentDescription.isNullOrEmpty()) },
        cap = MATCH_CAP * 4,
        emit = { n, _, _ ->
            val rect = android.graphics.Rect()
            n.getBoundsInScreen(rect)
            candidates += n to NodeFeatures(
                text = n.text?.toString(),
                description = n.contentDescription?.toString(),
                viewId = n.viewIdResourceName,
                className = n.className?.toString(),
                nx = if (screenW > 0) rect.centerX() * NORMALIZED_GRID / screenW else null,
                ny = if (screenH > 0) rect.centerY() * NORMALIZED_GRID / screenH else null,
            )
        },
    )
    return bestByLocator(locator, candidates)
}
