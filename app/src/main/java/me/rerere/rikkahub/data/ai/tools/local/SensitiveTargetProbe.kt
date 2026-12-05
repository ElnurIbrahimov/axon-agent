package me.rerere.rikkahub.data.ai.tools.local

import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.tools.ApprovalPoint
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.service.RikkaAccessibilityService

private const val TAG = "SensitiveTargetProbe"

/** Apps where Enter in a text field usually sends what was typed. */
private val MESSENGERS = listOf(
    "com.whatsapp", "org.telegram", "org.thunderdog", "com.google.android.apps.messaging", "com.samsung.android.messaging",
    "com.google.android.gm", "com.instagram", "com.facebook", "org.thoughtcrime.securesms", "com.viber", "com.discord",
    "com.Slack", "com.microsoft.teams", "com.twitter", "com.linkedin",
)

private val MESSAGE_FIELD = Regex("(?i)message|chat|compose|reply|comment|caption|tweet|post|mesaj|сообщ")

/** Phone, contacts and messages apps where a sideways swipe across a row calls, messages or deletes. */
private val SWIPE_ACTION_APPS = listOf(
    "com.samsung.android.dialer", "com.samsung.android.app.contacts", "com.samsung.android.messaging",
    "com.google.android.dialer", "com.google.android.contacts", "com.google.android.apps.messaging",
)

/** Shorter sideways moves are scrolling jitter, not a row swipe. */
private const val ROW_SWIPE_MIN_PX = 100

/** The hold card's words for a row swipe (also what an approval is checked against again). */
internal const val ROW_SWIPE_LABEL = "Swipe across a row (calls, messages or deletes)"

/** Tools whose target this probe reads, so they are read again right before they run. */
internal val PROBED_TOOLS: Set<String> = setOf(
    "tap", "click_node", "keyboard_press_key", "swipe",
    "shizuku_exec", "termux_run_command", "termux_session_start", "termux_session_send",
)

/**
 * F8 - what a screen call is about to press, read from the live screen before it is approved:
 * a tap's point, a click_node's node or text, an Enter in a messaging field, a swipe's start, or
 * a shell `input tap` / `input swipe` / Enter (Shizuku, Termux). Null when nothing sensitive is
 * targeted (or the screen cannot be read: the normal approval rules then apply).
 */
fun probeSensitiveTarget(toolName: String, input: JsonElement): SensitiveTargets.Target? {
    val svc = RikkaAccessibilityService.instance ?: return null
    return try {
        when (toolName) {
            "tap" -> {
                val obj = input as? JsonObject ?: return null
                // A tap on the 0-999 grid (nx/ny) is checked like one in pixels.
                val (x, y) = pointOf(svc, obj) ?: return null
                pointTarget(svc, x, y)
            }
            "swipe" -> {
                val obj = input as? JsonObject ?: return null
                fun num(key: String) = (obj[key] as? JsonPrimitive)?.doubleOrNull?.toInt()
                val sx = num("start_x") ?: return null
                val sy = num("start_y") ?: return null
                swipeTarget(svc, sx, sy, num("end_x") ?: sx, num("end_y") ?: sy)
            }
            "click_node" -> {
                val obj = input as? JsonObject ?: return null
                val by = obj["by"]?.jsonPrimitive?.contentOrNull
                val value = obj["value"]?.jsonPrimitive?.contentOrNull
                val nodeId = obj["node_id"]?.jsonPrimitive?.contentOrNull?.let(::parseNodeId)
                val root = nodeId?.let { rootForWindow(svc, it.first) } ?: svc.rootInActiveWindow
                val pkg = root?.packageName?.toString()
                val label = when {
                    nodeId != null && root != null ->
                        resolveByNodeId(svc, root, nodeId.first, nodeId.second).first?.let(::nodeLabel)
                    by == "text" || by == "content_description" -> value
                    else -> null
                } ?: return null
                SensitiveTargets.classify(label)?.let { SensitiveTargets.Target(it, label, pkg) }
            }
            "keyboard_press_key" -> {
                val key = (input as? JsonObject)?.get("key")?.jsonPrimitive?.contentOrNull?.lowercase() ?: return null
                // "return" and the raw keycode 66 are Enter too.
                val enter = key == "send" || key == "ime_action" ||
                    me.rerere.rikkahub.data.ai.tools.resolveKeyCode(key) == android.view.KeyEvent.KEYCODE_ENTER
                if (!enter) return null
                enterTarget(svc)
            }
            else -> {
                // A shell `input tap` / `input swipe` presses the screen past the screen tools.
                val command = shellCommandOf(toolName, input as? JsonObject ?: return null) ?: return null
                shellInputGestures(command).firstNotNullOfOrNull { (sx, sy, ex, ey) -> swipeTarget(svc, sx, sy, ex, ey) }
                    ?: if (shellPressesEnter(command)) enterTarget(svc) else null
            }
        }
    } catch (t: Throwable) {
        Log.w(TAG, "could not read the target of $toolName: ${t.message}")
        null
    }
}

/** The label under a point, when it names a commitment. */
private fun pointTarget(svc: RikkaAccessibilityService, x: Int, y: Int): SensitiveTargets.Target? {
    val (label, pkg) = labelAt(svc, x, y) ?: return null
    return SensitiveTargets.classify(label)?.let { SensitiveTargets.Target(it, label, pkg) }
}

/**
 * A swipe from (sx, sy) to (ex, ey): the control it starts on (a "Slide to pay" handle), or a
 * sideways swipe across a row in a phone, contacts or messages app (One UI calls, messages or
 * deletes on it). A tap is a swipe that does not move.
 */
private fun swipeTarget(svc: RikkaAccessibilityService, sx: Int, sy: Int, ex: Int, ey: Int): SensitiveTargets.Target? {
    val hit = controlAt(svc, sx, sy) ?: return null
    hit.label?.let { label ->
        SensitiveTargets.classify(label)?.let { return SensitiveTargets.Target(it, label, hit.packageName) }
    }
    return if (isRowSwipe(hit.packageName, ex - sx, ey - sy)) {
        SensitiveTargets.Target(SensitiveTargets.Kind.CALL, ROW_SWIPE_LABEL, hit.packageName)
    } else {
        null
    }
}

/** Whether a move of (dx, dy) in [packageName] is a sideways swipe across a row of a phone, contacts or messages app. */
internal fun isRowSwipe(packageName: String?, dx: Int, dy: Int): Boolean =
    packageName != null && SWIPE_ACTION_APPS.any { packageName.startsWith(it) } &&
        kotlin.math.abs(dx) >= ROW_SWIPE_MIN_PX && kotlin.math.abs(dx) > 2 * kotlin.math.abs(dy)

/** Enter in the focused field, when that field is a message box (Enter there usually sends). */
private fun enterTarget(svc: RikkaAccessibilityService): SensitiveTargets.Target? {
    val focused = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
    val pkg = focused.packageName?.toString()
    val field = listOfNotNull(focused.hintText, focused.viewIdResourceName, focused.contentDescription).joinToString(" ")
    if (MESSENGERS.none { pkg?.startsWith(it) == true } && !MESSAGE_FIELD.containsMatchIn(field)) return null
    return SensitiveTargets.Target(SensitiveTargets.Kind.SEND, "Enter in a message field", pkg)
}

/** The shell text of a call that runs commands on this phone (Shizuku, Termux), else null. */
private fun shellCommandOf(toolName: String, obj: JsonObject): String? {
    fun str(key: String) = (obj[key] as? JsonPrimitive)?.contentOrNull
    return when (toolName) {
        "shizuku_exec", "termux_session_start" -> str("command")
        "termux_session_send" -> str("input")
        "termux_run_command" -> listOfNotNull(
            str("command"),
            str("executable"),
            (obj["arguments"] as? JsonArray)?.joinToString(" ") { (it as? JsonPrimitive)?.contentOrNull.orEmpty() },
        ).joinToString(" ").takeIf { it.isNotBlank() }
        else -> null
    }
}

private const val SHELL_INPUT_PREFIX = """\binput\s+(?:(?:touchscreen|touchpad|stylus|mouse)\s+)?(?:-d\s+\d+\s+)?"""
private const val SHELL_NUMBER = """(\d+(?:\.\d+)?)"""
private val SHELL_TAP = Regex(SHELL_INPUT_PREFIX + """tap\s+""" + SHELL_NUMBER + """\s+""" + SHELL_NUMBER, RegexOption.IGNORE_CASE)
private val SHELL_SWIPE = Regex(
    SHELL_INPUT_PREFIX + """(?:swipe|draganddrop)\s+""" + SHELL_NUMBER + """\s+""" + SHELL_NUMBER + """\s+""" +
        SHELL_NUMBER + """\s+""" + SHELL_NUMBER,
    RegexOption.IGNORE_CASE,
)
private val SHELL_ENTER = Regex(
    """\binput\s+(?:keyboard\s+)?keyevent\s+(?:--\w+\s+)*(?:66|160|keycode_enter|keycode_numpad_enter)\b""",
    RegexOption.IGNORE_CASE,
)

/**
 * The gestures a shell command makes with `input tap X Y` (start = end) and `input swipe X1 Y1 X2
 * Y2`, in screen pixels, as (startX, startY, endX, endY).
 */
internal fun shellInputGestures(command: String): List<List<Int>> {
    fun px(raw: String) = raw.toDouble().toInt()
    val taps = SHELL_TAP.findAll(command).map { m ->
        val x = px(m.groupValues[1])
        val y = px(m.groupValues[2])
        listOf(x, y, x, y)
    }
    val swipes = SHELL_SWIPE.findAll(command).map { m -> (1..4).map { px(m.groupValues[it]) } }
    return (taps + swipes).toList()
}

/** Whether a shell command presses Enter (`input keyevent 66` / `KEYCODE_ENTER`). */
internal fun shellPressesEnter(command: String): Boolean = SHELL_ENTER.containsMatchIn(command)

/**
 * U2 - where a screen call that now asks will land and what is there, for the card's sentence and
 * its picture. Null when the screen cannot be read or the call has no single spot.
 */
fun probeApprovalPoint(toolName: String, input: JsonElement): ApprovalPoint? {
    val svc = RikkaAccessibilityService.instance ?: return null
    val obj = input as? JsonObject ?: return null
    return try {
        when (toolName) {
            "tap", "long_press" -> {
                val (x, y) = pointOf(svc, obj) ?: return null
                val hit = controlAt(svc, x, y)
                ApprovalPoint(hit?.label, hit?.packageName, x, y, hit?.radius ?: ApprovalPoint.DEFAULT_RADIUS)
            }
            "swipe" -> {
                val x = (obj["start_x"] as? JsonPrimitive)?.doubleOrNull?.toInt() ?: return null
                val y = (obj["start_y"] as? JsonPrimitive)?.doubleOrNull?.toInt() ?: return null
                ApprovalPoint(null, controlAt(svc, x, y)?.packageName, x, y, ApprovalPoint.DEFAULT_RADIUS)
            }
            "click_node", "set_text" -> nodePoint(svc, obj)
            else -> null
        }
    } catch (t: Throwable) {
        Log.w(TAG, "could not read where $toolName lands: ${t.message}")
        null
    }
}

/** A tap's point in screen pixels: x/y as given, else the 0-999 grid (nx/ny) mapped onto the screen. */
private fun pointOf(svc: RikkaAccessibilityService, obj: JsonObject): Pair<Int, Int>? {
    val (w, h) = realScreenSize(svc)
    return tapPoint(obj, w, h)
}

/** x/y win; else nx/ny on the 0-999 grid. Null when neither pair is there. */
internal fun tapPoint(obj: JsonObject, width: Int, height: Int): Pair<Int, Int>? {
    val x = (obj["x"] as? JsonPrimitive)?.doubleOrNull
    val y = (obj["y"] as? JsonPrimitive)?.doubleOrNull
    if (x != null && y != null) return x.toInt() to y.toInt()
    val nx = (obj["nx"] as? JsonPrimitive)?.doubleOrNull ?: return null
    val ny = (obj["ny"] as? JsonPrimitive)?.doubleOrNull ?: return null
    if (width <= 0 || height <= 0) return null
    val (px, py) = normalizedToPixels(nx, ny, width, height)
    return px.toInt() to py.toInt()
}

/** The node a click_node / set_text names (its node_id, else the first node showing its text) as a point. */
private fun nodePoint(svc: RikkaAccessibilityService, obj: JsonObject): ApprovalPoint? {
    val nodeId = (obj["node_id"] as? JsonPrimitive)?.contentOrNull?.let(::parseNodeId)
    val root = nodeId?.let { rootForWindow(svc, it.first) } ?: svc.rootInActiveWindow ?: return null
    val node = (
        if (nodeId != null) {
            resolveByNodeId(svc, root, nodeId.first, nodeId.second).first
        } else {
            val value = (obj["value"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            firstShowing(svc, root, value)
        }
        ) ?: return null
    val rect = Rect().also(node::getBoundsInScreen)
    if (rect.isEmpty) return null
    return ApprovalPoint(nodeLabel(node), root.packageName?.toString(), rect.centerX(), rect.centerY(), ringFor(rect))
}

/** The first visible node whose text or description shows [value]. */
private fun firstShowing(svc: RikkaAccessibilityService, root: AccessibilityNodeInfo, value: String): AccessibilityNodeInfo? {
    var found: AccessibilityNodeInfo? = null
    svc.traverseTree(
        root = root,
        filter = { _, _ -> true },
        cap = PROBE_NODE_CAP,
        emit = { n, _, _ ->
            if (found == null && n.isVisibleToUser) {
                val words = listOfNotNull(n.text?.toString(), n.contentDescription?.toString())
                if (words.any { it.contains(value, ignoreCase = true) }) found = n
            }
        },
    )
    return found
}

/** A ring that fits around a control. */
private fun ringFor(rect: Rect): Int =
    (maxOf(rect.width(), rect.height()) / 2 + RING_PADDING).coerceIn(MIN_RING, MAX_RING)

private class Hit(val label: String?, val packageName: String?, val radius: Int)

/** The label of the clickable control under (x, y) in the top window there, and that window's package. */
private fun labelAt(svc: RikkaAccessibilityService, x: Int, y: Int): Pair<String, String?>? =
    controlAt(svc, x, y)?.let { hit -> hit.label?.let { it to hit.packageName } }

/** The smallest clickable control under (x, y) in the top window there: its words, the window's package, a ring for it. */
private fun controlAt(svc: RikkaAccessibilityService, x: Int, y: Int): Hit? {
    val window = topWindowAt(svc.windows.orEmpty(), x, y, svc.packageName)
    val root = window?.root ?: svc.rootInActiveWindow ?: return null
    var best: AccessibilityNodeInfo? = null
    var bestArea = Long.MAX_VALUE
    val bestRect = Rect()
    val rect = Rect()
    svc.traverseTree(
        root = root,
        filter = { _, _ -> true },
        cap = PROBE_NODE_CAP,
        emit = { n, _, _ ->
            n.getBoundsInScreen(rect)
            if ((n.isClickable || n.isLongClickable) && rect.contains(x, y)) {
                val area = rect.width().toLong() * rect.height()
                if (area < bestArea) {
                    best = n
                    bestArea = area
                    bestRect.set(rect)
                }
            }
        },
    )
    val radius = if (best != null) ringFor(bestRect) else ApprovalPoint.DEFAULT_RADIUS
    return Hit(best?.let(::nodeLabel), root.packageName?.toString(), radius)
}

/** A control's own text or description, else the first text inside it (an icon button's caption). */
internal fun nodeLabel(node: AccessibilityNodeInfo): String? {
    node.text?.toString()?.takeIf { it.isNotBlank() }?.let { return it.trim() }
    node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { return it.trim() }
    for (i in 0 until minOf(node.childCount, 8)) {
        val child = node.getChild(i) ?: continue
        child.text?.toString()?.takeIf { it.isNotBlank() }?.let { return it.trim() }
        child.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { return it.trim() }
    }
    return null
}

private const val PROBE_NODE_CAP = 600
private const val RING_PADDING = 12
private const val MIN_RING = 36
private const val MAX_RING = 220
