package me.rerere.rikkahub.data.ai.tools.local

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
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

private val ALLOWED_DIRECTIONS = setOf("up", "down", "left", "right")
private const val SCROLL_GESTURE_MS = 300L

private fun findScrollableAt(
    root: AccessibilityNodeInfo,
    x: Int,
    y: Int,
): AccessibilityNodeInfo? {
    val rect = Rect()
    fun matches(n: AccessibilityNodeInfo): Boolean {
        n.getBoundsInScreen(rect)
        return n.isScrollable && rect.contains(x, y)
    }
    fun walk(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            walk(c)?.let { return it }
        }
        return if (matches(n)) n else null
    }
    return walk(root)
}

private fun findFirstScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    if (root.isScrollable) return root
    for (i in 0 until root.childCount) {
        val c = root.getChild(i) ?: continue
        findFirstScrollable(c)?.let { return it }
    }
    return null
}

fun scrollTool(
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "scroll",
    description = """
        Scroll the active window (up/down/left/right). With x/y, scrolls the container at that
        point; otherwise the first scrollable container. Uses real horizontal scroll actions for
        left/right and falls back to a direction-true swipe. success=true means the scroll was
        accepted; after.screen_changed is the ground truth, and a note is added when the scroll
        was accepted but nothing moved (usually end of list).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("direction", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add("up"); add("down"); add("left"); add("right")
                    })
                })
                put("x", buildJsonObject { put("type", "number"); put("description", "Optional anchor px") })
                put("y", buildJsonObject { put("type", "number"); put("description", "Optional anchor px") })
                put("until_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Keep scrolling until this text is on screen (at most max_scrolls times); the result says found")
                })
                put("max_scrolls", buildJsonObject {
                    put("type", "integer")
                    put("description", "With until_text: most scrolls (default 8, max 20)")
                })
            },
            required = listOf("direction")
        )
    },
    execute = { input ->
        AgentTurnTracker.recordAutomationAction(invocationContext.conversationUuid())
        val wakeOk = me.rerere.rikkahub.service.RikkaAccessibilityService.instance
            ?.let { wakeScreenIfNeeded(it) } ?: true
        val direction = input.jsonObject["direction"]?.jsonPrimitive?.contentOrNull
        if (direction == null || direction !in ALLOWED_DIRECTIONS) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "direction must be one of [up, down, left, right]")
                    }.toString()
                )
            )
        }
        val anchorX = input.jsonObject["x"]?.jsonPrimitive?.doubleOrNull?.takeIf { it.isFinite() }
        val anchorY = input.jsonObject["y"]?.jsonPrimitive?.doubleOrNull?.takeIf { it.isFinite() }

        // P4 - until_text: scroll, look, repeat - one call instead of a scroll-and-screenshot loop.
        val untilText = input.jsonObject["until_text"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        if (untilText != null) {
            val most = (input.jsonObject["max_scrolls"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: DEFAULT_UNTIL_SCROLLS).coerceIn(1, MAX_UNTIL_SCROLLS)
            val result = AccessibilityServiceHandle.withService { svc ->
                var scrolls = 0
                var found = screenTextOf(svc).contains(untilText, ignoreCase = true)
                var stuck = false
                var rowSwipe = false
                while (!found && scrolls < most && !stuck) {
                    val step = withActionEnvelope(svc, guarded = false) { _ ->
                        val root = svc.rootInActiveWindow ?: return@withActionEnvelope buildJsonObject { put("error", "no_active_window") }
                        val target = findFirstScrollable(root)
                        val ok = target?.let { scrollNode(it, direction) }
                            ?: dispatchFallbackSwipe(svc, root, direction)
                            ?: return@withActionEnvelope rowSwipeRefused()
                        buildJsonObject { put("success", ok) }
                    }
                    scrolls++
                    if (step.containsKey("error")) {
                        rowSwipe = (step["error"] as? JsonPrimitive)?.contentOrNull == ROW_SWIPE_REFUSED
                        break
                    }
                    stuck = ((step["after"] as? JsonObject)?.get("screen_changed") as? JsonPrimitive)?.booleanOrNull == false
                    found = screenTextOf(svc).contains(untilText, ignoreCase = true)
                }
                buildJsonObject {
                    put("found", found)
                    put("scrolls", scrolls)
                    if (rowSwipe) put("note", ROW_SWIPE_HINT)
                    if (stuck && !found) put("note", "the list stopped moving: its end, and the text is not on it")
                    put("after", screenStateJson(svc, screenChanged = scrolls > 0))
                }
            }
            streamer.streamIfHeadless(invocationContext, "Scroll $direction until \"${untilText.take(30)}\"")
            return@Tool listOf(UIMessagePart.Text(result.toString()))
        }
        val payload = AccessibilityServiceHandle.withService { svc ->
            withActionEnvelope(svc, guarded = false) { _ ->
                val root = svc.rootInActiveWindow
                    ?: return@withActionEnvelope buildJsonObject { put("error", "no_active_window") }

                val target = if (anchorX != null && anchorY != null) {
                    findScrollableAt(root, anchorX.toInt(), anchorY.toInt())
                } else {
                    findFirstScrollable(root)
                }

                var usedFallback = false
                val ok = if (target != null) {
                    val action = when (direction) {
                        "down" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        "up" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                        "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                        else /* left */ -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                    }
                    val supported = target.actionList.any { it.id == action }
                    if (supported) {
                        target.performAction(action)
                    } else {
                        // Container does not support this axis; fall back to a direction-true swipe.
                        usedFallback = true
                        dispatchFallbackSwipe(svc, root, direction) ?: return@withActionEnvelope rowSwipeRefused()
                    }
                } else {
                    usedFallback = true
                    dispatchFallbackSwipe(svc, root, direction) ?: return@withActionEnvelope rowSwipeRefused()
                }
                svc.appendLog(
                    ActionLogEntry(
                        type = "scroll",
                        paramsSummary = "$direction" + (if (!usedFallback) " (node)" else " (fallback swipe)"),
                        success = ok,
                        timestampMs = System.currentTimeMillis(),
                    )
                )
                buildJsonObject {
                    put("success", ok)
                    if (!ok) put("reason", "no_scroll_action_accepted")
                    if (!wakeOk) put("wake_failed", true)
                }
            }
        }
        val finalPayload = run {
            val after = payload["after"] as? JsonObject
            val changed = (after?.get("screen_changed") as? JsonPrimitive)?.booleanOrNull
            val succeeded = (payload["success"] as? JsonPrimitive)?.booleanOrNull == true
            if (succeeded && changed == false) {
                JsonObject(
                    payload + ("note" to JsonPrimitive(
                        "scroll accepted but the screen did not change; likely already at the end"
                    ))
                )
            } else payload
        }
        streamer.streamIfHeadless(invocationContext, "Scroll $direction")
        listOf(UIMessagePart.Text(finalPayload.toString()))
    }
)

/** The error a scroll gets instead of a sideways swipe across a row of a phone, contacts or messages app. */
private const val ROW_SWIPE_REFUSED = "row_swipe_refused"
private const val ROW_SWIPE_HINT =
    "Here a sideways swipe across the middle of the screen lands on a row of the phone, contacts or messages " +
        "app, which calls, messages or deletes, so it was not made. Read the screen and tap what you need instead."

private fun rowSwipeRefused(): JsonObject = buildJsonObject {
    put("error", ROW_SWIPE_REFUSED)
    put("hint", ROW_SWIPE_HINT)
}

/**
 * Swipe-based fallback when no scrollable node was found (or the node doesn't support the
 * requested axis). Shared by both the node and no-node paths so left/right and up/down
 * behave identically whichever way scroll() reaches them. Null, with nothing dispatched, when the
 * swipe would cross a row in a phone, contacts or messages app ([isRowSwipe]): One UI calls,
 * messages or deletes on that swipe.
 */
private suspend fun dispatchFallbackSwipe(
    svc: RikkaAccessibilityService,
    root: AccessibilityNodeInfo,
    direction: String,
): Boolean? {
    val rect = Rect()
    root.getBoundsInScreen(rect)
    val cx = (rect.left + rect.right) / 2f
    val cy = (rect.top + rect.bottom) / 2f
    val w = (rect.width() / 3f).coerceAtLeast(100f)
    val h = (rect.height() / 3f).coerceAtLeast(100f)
    val (sx, sy, ex, ey) = when (direction) {
        "down" -> floatArrayOf(cx, cy + h, cx, cy - h)
        "up" -> floatArrayOf(cx, cy - h, cx, cy + h)
        "right" -> floatArrayOf(cx + w, cy, cx - w, cy)
        else /* left */ -> floatArrayOf(cx - w, cy, cx + w, cy)
    }.let { arr -> Quadruple(arr[0], arr[1], arr[2], arr[3]) }
    if (isRowSwipe(root.packageName?.toString(), (ex - sx).toInt(), (ey - sy).toInt())) {
        android.util.Log.w("ScrollTool", "refused a $direction fallback swipe across a row in ${root.packageName}")
        return null
    }
    val path = Path().apply { moveTo(sx, sy); lineTo(ex, ey) }
    return svc.dispatchGestureAsync(
        GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, SCROLL_GESTURE_MS))
            .build()
    )
}

private data class Quadruple<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

/** P4 - until_text's default and most scrolls. */
private const val DEFAULT_UNTIL_SCROLLS = 8
private const val MAX_UNTIL_SCROLLS = 20

/** One scroll of [node] in [direction] with its own action; false when it does not take that axis. */
private fun scrollNode(node: AccessibilityNodeInfo, direction: String): Boolean {
    val action = when (direction) {
        "down" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        "up" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
        else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
    }
    return node.actionList.any { it.id == action } && node.performAction(action)
}
