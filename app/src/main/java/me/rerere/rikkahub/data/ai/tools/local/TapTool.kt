package me.rerere.rikkahub.data.ai.tools.local

import android.accessibilityservice.GestureDescription
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.AgentTurnTracker
import me.rerere.rikkahub.data.ai.conversationUuid
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.service.ActionLogEntry

private const val DEFAULT_LONG_PRESS_MS = 600L

/**
 * x/y in pixels, or nx/ny on the 0-999 grid turned into pixels of the whole screen ([tapPointPx],
 * the same reading the approval probe judges). Null when neither pair is usable.
 */
private fun tapPoint(input: kotlinx.serialization.json.JsonElement): Pair<Double, Double>? {
    val svc = me.rerere.rikkahub.service.RikkaAccessibilityService.instance
    val (w, h) = svc?.let { realScreenSize(it) } ?: (0 to 0)
    return tapPointPx(input as? kotlinx.serialization.json.JsonObject, w, h)
}

fun tapTool(
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "tap",
    description = """
        Tap at absolute screen coordinates (pixels). Requires the AccessibilityService to be
        enabled. The result carries an "after" object: foreground package/window, shade_open,
        ime_visible, display size, and screen_changed telling you whether the tap actually
        changed the UI. Read it before deciding your next action instead of taking a screenshot.
        Coordinates outside the display are rejected with the display size. Prefer click_node
        with a node_id from read_window_tree over raw coordinates when a node exists.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("x", buildJsonObject {
                    put("type", "number")
                    put("description", "Absolute x in pixels of the active display")
                })
                put("y", buildJsonObject {
                    put("type", "number")
                    put("description", "Absolute y in pixels of the active display")
                })
                put("nx", buildJsonObject {
                    put("type", "number")
                    put("description", "Instead of x: the position across the screen on a 0-999 grid (0 left edge, 999 right edge), read off a screenshot of any size")
                })
                put("ny", buildJsonObject {
                    put("type", "number")
                    put("description", "Instead of y: the position down the screen on a 0-999 grid (0 top, 999 bottom)")
                })
                put("expect", me.rerere.rikkahub.data.ai.tools.expectSchema())
            },
        )
    },
    execute = { input ->
        AgentTurnTracker.recordAutomationAction(invocationContext.conversationUuid())
        // Wake screen so gestures land on a visible surface, not a dark screen.
        val wakeOk = me.rerere.rikkahub.service.RikkaAccessibilityService.instance
            ?.let { wakeScreenIfNeeded(it) } ?: true
        // P2 - nx/ny (0-999 across the screen) when the model read the spot off a screenshot.
        val point = tapPoint(input)
        // Optional expectation, evaluated after the gesture settles.
        val expect = me.rerere.rikkahub.data.ai.tools.parseExpect(
            (input as? kotlinx.serialization.json.JsonObject)?.get("expect") as? kotlinx.serialization.json.JsonObject,
        )
        if (point == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "give x and y in pixels, or nx and ny on the 0-999 grid")
                    }.toString()
                )
            )
        }
        val (x, y) = point
        val payload = AccessibilityServiceHandle.withService { svc ->
            withActionEnvelope(svc, expect, point = x.toInt() to y.toInt()) { _ ->
                val dm = svc.resources.displayMetrics
                val (realW, realH) = realScreenSize(svc)
                if (coordsOutOfBounds(x, y, maxOf(dm.widthPixels, realW), maxOf(dm.heightPixels, realH))) {
                    return@withActionEnvelope buildJsonObject {
                        put("error", "out_of_bounds")
                        put("display", buildJsonObject {
                            put("w", dm.widthPixels)
                            put("h", dm.heightPixels)
                        })
                    }
                }
                // What is under this very point, read right before the tap, against what the owner approved.
                pressRefusal { cautious -> pointTarget(svc, x.toInt(), y.toInt(), cautious) }
                    ?.let { return@withActionEnvelope it }
                val path = svc.buildTapPath(x.toFloat(), y.toFloat())
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, 50L))
                    .build()
                val ok = svc.dispatchGestureAsync(gesture)
                // P9b - show the owner where the agent pressed.
                if (ok) me.rerere.rikkahub.service.FingerRing.show(svc, x.toFloat(), y.toFloat())
                svc.appendLog(
                    ActionLogEntry(
                        type = "tap",
                        paramsSummary = "(${x.toInt()}, ${y.toInt()})",
                        success = ok,
                        timestampMs = System.currentTimeMillis(),
                    )
                )
                buildJsonObject {
                    put("success", ok)
                    if (!ok) put("reason", "gesture_cancelled_or_timeout")
                    if (!wakeOk) put("wake_failed", true)
                }
            }
        }
        streamer.streamIfHeadless(invocationContext, "Tap (${x.toInt()}, ${y.toInt()})")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun longPressTool(
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "long_press",
    description = """
        Long-press at absolute screen coordinates (pixels). Default duration 600ms; duration_ms
        (100-5000) overrides. Same return shape as tap including the "after" state object; check
        after.screen_changed to verify the press had an effect.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("x", buildJsonObject {
                    put("type", "number")
                    put("description", "Absolute x in pixels")
                })
                put("y", buildJsonObject {
                    put("type", "number")
                    put("description", "Absolute y in pixels")
                })
                put("nx", buildJsonObject {
                    put("type", "number")
                    put("description", "Instead of x: 0-999 across the screen")
                })
                put("ny", buildJsonObject {
                    put("type", "number")
                    put("description", "Instead of y: 0-999 down the screen")
                })
                put("duration_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "Hold duration in milliseconds (default 600, range 100-5000)")
                })
                put("expect", me.rerere.rikkahub.data.ai.tools.expectSchema())
            },
        )
    },
    execute = { input ->
        AgentTurnTracker.recordAutomationAction(invocationContext.conversationUuid())
        val wakeOk = me.rerere.rikkahub.service.RikkaAccessibilityService.instance
            ?.let { wakeScreenIfNeeded(it) } ?: true
        // P2 - nx/ny (0-999 across the screen) when the model read the spot off a screenshot.
        val point = tapPoint(input)
        // Optional expectation, evaluated after the gesture settles.
        val expect = me.rerere.rikkahub.data.ai.tools.parseExpect(
            (input as? kotlinx.serialization.json.JsonObject)?.get("expect") as? kotlinx.serialization.json.JsonObject,
        )
        if (point == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "give x and y in pixels, or nx and ny on the 0-999 grid")
                    }.toString()
                )
            )
        }
        val (x, y) = point
        val durationRaw = input.jsonObject["duration_ms"]?.jsonPrimitive?.longOrNull
            ?: DEFAULT_LONG_PRESS_MS
        if (durationRaw < 100L || durationRaw > 5000L) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "duration_ms must be between 100 and 5000")
                    }.toString()
                )
            )
        }
        val payload = AccessibilityServiceHandle.withService { svc ->
            withActionEnvelope(svc, expect, point = x.toInt() to y.toInt()) { _ ->
                val dm = svc.resources.displayMetrics
                val (realW, realH) = realScreenSize(svc)
                if (coordsOutOfBounds(x, y, maxOf(dm.widthPixels, realW), maxOf(dm.heightPixels, realH))) {
                    return@withActionEnvelope buildJsonObject {
                        put("error", "out_of_bounds")
                        put("display", buildJsonObject {
                            put("w", dm.widthPixels)
                            put("h", dm.heightPixels)
                        })
                    }
                }
                // A long press commits like a tap: the same check, on the same point.
                pressRefusal { cautious -> pointTarget(svc, x.toInt(), y.toInt(), cautious) }
                    ?.let { return@withActionEnvelope it }
                val path = svc.buildTapPath(x.toFloat(), y.toFloat())
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, durationRaw))
                    .build()
                val ok = svc.dispatchGestureAsync(gesture)
                // P9b - show the owner where the agent pressed.
                if (ok) me.rerere.rikkahub.service.FingerRing.show(svc, x.toFloat(), y.toFloat())
                svc.appendLog(
                    ActionLogEntry(
                        type = "long_press",
                        paramsSummary = "(${x.toInt()}, ${y.toInt()}) ${durationRaw}ms",
                        success = ok,
                        timestampMs = System.currentTimeMillis(),
                    )
                )
                buildJsonObject {
                    put("success", ok)
                    if (!ok) put("reason", "gesture_cancelled_or_timeout")
                    if (!wakeOk) put("wake_failed", true)
                }
            }
        }
        streamer.streamIfHeadless(invocationContext, "LongPress (${x.toInt()}, ${y.toInt()}) ${durationRaw}ms")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
