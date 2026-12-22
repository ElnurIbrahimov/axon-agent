package me.rerere.rikkahub.data.ai.tools.local

import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.sensitiveRecheckRefusal
import me.rerere.rikkahub.data.ai.tools.ApprovalPoint
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.data.ai.tools.ToolCallScope
import me.rerere.rikkahub.service.RikkaAccessibilityService

private const val TAG = "SensitiveTargetProbe"

/** Apps where Enter in a text field usually sends what was typed. */
private val MESSENGERS = listOf(
    "com.whatsapp", "org.telegram", "org.thunderdog", "com.google.android.apps.messaging", "com.samsung.android.messaging",
    "com.google.android.gm", "com.instagram", "com.facebook", "org.thoughtcrime.securesms", "com.viber", "com.discord",
    "com.Slack", "com.microsoft.teams", "com.twitter", "com.linkedin",
)

internal val MESSAGE_FIELD = Regex("(?i)message|chat|compose|reply|comment|caption|tweet|post|mesaj|сообщ")

/** Phone, contacts and messages apps where a sideways swipe across a row calls, messages or deletes. */
private val SWIPE_ACTION_APPS = listOf(
    "com.samsung.android.dialer", "com.samsung.android.app.contacts", "com.samsung.android.messaging",
    "com.google.android.dialer", "com.google.android.contacts", "com.google.android.apps.messaging",
)

/** Shorter sideways moves are scrolling jitter, not a row swipe. */
private const val ROW_SWIPE_MIN_PX = 100

/** A swipe that moves less than this either way is a tap. */
private const val TAP_SLOP_PX = 24

/** The hold card's words for a row swipe (also what an approval is checked against again). */
internal const val ROW_SWIPE_LABEL = "Swipe across a row (calls, messages or deletes)"

/** The card's words for Enter in a chat box, on the screen or on a web page. */
internal const val ENTER_IN_MESSAGE_LABEL = "Enter in a message field"

/** Tools whose target a probe reads ([probePressTarget]), so they are read again right before they run. */
internal val PROBED_TOOLS: Set<String> = setOf(
    "tap", "long_press", "click_node", "keyboard_press_key", "swipe",
    "shizuku_exec", "termux_run_command", "termux_session_start", "termux_session_send",
) + BROWSER_PRESS_TOOLS

/**
 * F8 - what a screen call is about to press, read from the live screen before it is approved:
 * a tap's or long press's point, the control a click_node really clicks, an Enter in a messaging
 * field, a swipe's start, or a shell `input tap` / `input swipe` / Enter (Shizuku, Termux). With
 * [cautious] ([SensitiveTargets.cautiousFor]) a tap, long press, click or a swipe that does not move
 * also stops on the wider list (OK, Confirm, ...) and on a control with no words and no id. Null
 * when nothing sensitive is targeted (or the screen cannot be read: the normal approval rules then apply).
 */
fun probeSensitiveTarget(toolName: String, input: JsonElement, cautious: Boolean = false): SensitiveTargets.Target? {
    val svc = RikkaAccessibilityService.instance ?: return null
    return try {
        when (toolName) {
            "tap", "long_press" -> {
                val obj = input as? JsonObject ?: return null
                // A tap on the 0-999 grid (nx/ny) is checked like one in pixels.
                val (x, y) = pointOf(svc, obj) ?: return null
                pointTarget(svc, x, y, cautious)
            }
            "swipe" -> {
                val obj = input as? JsonObject ?: return null
                fun num(key: String) = (obj[key] as? JsonPrimitive)?.doubleOrNull?.toInt()
                val sx = num("start_x") ?: return null
                val sy = num("start_y") ?: return null
                swipeTarget(svc, sx, sy, num("end_x") ?: sx, num("end_y") ?: sy, cautious)
            }
            "click_node" -> clickTarget(svc, input as? JsonObject ?: return null, cautious)
            "keyboard_press_key" -> {
                // Enter is its only key, and a call naming no key presses Enter too.
                val key = (input as? JsonObject)?.get("key")?.jsonPrimitive?.contentOrNull
                if (!me.rerere.rikkahub.data.ai.tools.isEnterKey(key)) return null
                enterTarget(svc)
            }
            else -> {
                // A shell `input tap` / `input swipe` presses the screen past the screen tools. Only the
                // commitments are read here: a shell command after outside text asks through its own review.
                val command = shellCommandOf(toolName, input as? JsonObject ?: return null) ?: return null
                shellInputGestures(command).firstNotNullOfOrNull { (sx, sy, ex, ey) -> swipeTarget(svc, sx, sy, ex, ey, cautious = false) }
                    ?: if (shellPressesEnter(command)) enterTarget(svc) else null
            }
        }
    } catch (t: Throwable) {
        Log.w(TAG, "could not read the target of $toolName: ${t.message}")
        null
    }
}

/**
 * The check a press runs inside its action, on the spot or node the tool resolved itself, right
 * before it presses: what is there now ([now], given whether this call is judged with the wider
 * list, [ToolCallScope.pressCautious]) against what the owner approved for this call
 * ([ToolCallScope.approvedTarget]). A call run outside the agent loop carries neither and is judged
 * like a new proposal. Null lets the press go ahead.
 */
internal suspend fun pressRefusal(now: suspend (cautious: Boolean) -> SensitiveTargets.Target?): JsonObject? {
    val scope = currentCoroutineContext()[ToolCallScope]
    val target = try {
        now(scope?.pressCautious == true)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Log.w(TAG, "could not read what the press lands on: ${t.message}")
        null
    }
    return sensitiveRecheckRefusal(scope?.approvedTarget, target)
}

/** What a tap or long press at (x, y) presses: the smallest control under the point, judged by [pressTarget]. */
internal fun pointTarget(svc: RikkaAccessibilityService, x: Int, y: Int, cautious: Boolean): SensitiveTargets.Target? =
    controlAt(svc, x, y)?.let { hitTarget(it, cautious) }

/**
 * A swipe from (sx, sy) to (ex, ey): the control it starts on (a "Slide to pay" handle), or a
 * sideways swipe across a row in a phone, contacts or messages app (One UI calls, messages or
 * deletes on it). A swipe that does not move is a tap and is judged like one, [cautious] included;
 * a moving swipe only on the commitments.
 */
internal fun swipeTarget(
    svc: RikkaAccessibilityService,
    sx: Int,
    sy: Int,
    ex: Int,
    ey: Int,
    cautious: Boolean,
): SensitiveTargets.Target? {
    val hit = controlAt(svc, sx, sy) ?: return null
    val tap = kotlin.math.abs(ex - sx) < TAP_SLOP_PX && kotlin.math.abs(ey - sy) < TAP_SLOP_PX
    hitTarget(hit, cautious && tap)?.let { return it }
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

/**
 * The control a click_node call really clicks (the node it names, found as the tool finds it, or
 * that node's nearest clickable ancestor), judged by [pressTarget]. When the node is not on screen
 * yet (a replayed step that waits for it), the words it was asked for are judged instead.
 */
private fun clickTarget(svc: RikkaAccessibilityService, obj: JsonObject, cautious: Boolean): SensitiveTargets.Target? {
    val nodeId = (obj["node_id"] as? JsonPrimitive)?.contentOrNull?.let(::parseNodeId)
    val root = nodeId?.let { rootForWindow(svc, it.first) } ?: svc.rootInActiveWindow
    val pkg = root?.packageName?.toString()
    val node = root?.let { selectedNode(svc, it, obj) }
    if (node != null) {
        val clickable = svc.resolveClickable(node) ?: return null
        return pressTarget(clickable, pkg, cautious, matched = node)
    }
    if (obj["node_id"] != null) return null
    val value = (obj["value"] as? JsonPrimitive)?.contentOrNull ?: return null
    val label = when ((obj["by"] as? JsonPrimitive)?.contentOrNull) {
        "text", "content_description" -> value
        "view_id_resource_name" -> idWords(value)
        else -> null
    } ?: return null
    return SensitiveTargets.classify(label, cautious, pkg)?.let { SensitiveTargets.Target(it, label, pkg) }
}

/**
 * What pressing [control] commits, judged on its words ([pressLabels]) and, for a click whose match
 * was not itself clickable, on the [matched] node's words too. A commitment (Send, Pay, Delete, ...)
 * on any of them wins; with [cautious] the wider list counts next, and a control with no words and
 * no id at all is [SensitiveTargets.Kind.UNREADABLE]. The probe and the tools both judge through
 * here, so an approval is checked again against the same reading.
 */
internal fun pressTarget(
    control: AccessibilityNodeInfo,
    packageName: String?,
    cautious: Boolean,
    matched: AccessibilityNodeInfo? = null,
): SensitiveTargets.Target? {
    val labels = pressLabels(control) + (matched?.takeIf { it !== control }?.let(::pressLabels) ?: emptyList())
    labels.firstNotNullOfOrNull { label ->
        SensitiveTargets.classify(label, cautious = false, packageName = packageName)?.let { SensitiveTargets.Target(it, label, packageName) }
    }?.let { return it }
    if (!cautious) return null
    labels.firstNotNullOfOrNull { label ->
        SensitiveTargets.classify(label, cautious = true)?.let { SensitiveTargets.Target(it, label, packageName) }
    }?.let { return it }
    return if (labels.isEmpty()) unreadable(packageName) else null
}

/**
 * The words a control is judged by: its own text and its own description, each; with neither, the
 * text and description of the first labelled node inside it that is not a control of its own (up to
 * three levels down: an icon button's caption); with none of those, its view id after the "/" with
 * "_" read as spaces ("com.example:id/send_button" reads "send button"). Text with no letter or digit
 * (a glyph such as "➤") is not words. Empty when the control has none of these.
 */
internal fun pressLabels(control: AccessibilityNodeInfo): List<String> {
    val own = listOfNotNull(readable(control.text), readable(control.contentDescription))
    if (own.isNotEmpty()) return own
    labelledDescendant(control, depth = 1)?.let { return it }
    return listOfNotNull(idWords(control.viewIdResourceName))
}

/** The text and description of the first labelled non-clickable node under [node], depth first, [LABEL_DEPTH] levels at most. */
private fun labelledDescendant(node: AccessibilityNodeInfo, depth: Int): List<String>? {
    if (depth > LABEL_DEPTH) return null
    for (i in 0 until minOf(node.childCount, LABEL_CHILDREN)) {
        val child = node.getChild(i) ?: continue
        // A clickable child is a control of its own: its words name it, not this one.
        if (child.isClickable) continue
        val words = listOfNotNull(readable(child.text), readable(child.contentDescription))
        if (words.isNotEmpty()) return words
        labelledDescendant(child, depth + 1)?.let { return it }
    }
    return null
}

private fun readable(text: CharSequence?): String? =
    text?.toString()?.trim()?.takeIf { s -> s.any { it.isLetterOrDigit() } }

/** A view id's own name as words: "com.example:id/send_button" is "send button". */
internal fun idWords(viewId: String?): String? =
    viewId?.substringAfterLast('/')?.replace('_', ' ')?.let { readable(it) }

/** [pressTarget] on the control a [Hit] found; a spot with no control under it at all is unreadable too. */
private fun hitTarget(hit: Hit, cautious: Boolean): SensitiveTargets.Target? {
    val node = hit.node ?: return if (cautious) unreadable(hit.packageName) else null
    return pressTarget(node, hit.packageName, cautious)
}

private fun unreadable(packageName: String?): SensitiveTargets.Target =
    SensitiveTargets.Target(SensitiveTargets.Kind.UNREADABLE, SensitiveTargets.UNREADABLE_LABEL, packageName)

/** Enter in the focused field, when that field is a message box (Enter there usually sends). */
private fun enterTarget(svc: RikkaAccessibilityService): SensitiveTargets.Target? {
    val focused = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
    val pkg = focused.packageName?.toString()
    val field = listOfNotNull(focused.hintText, focused.viewIdResourceName, focused.contentDescription).joinToString(" ")
    if (MESSENGERS.none { pkg?.startsWith(it) == true } && !MESSAGE_FIELD.containsMatchIn(field)) return null
    return SensitiveTargets.Target(SensitiveTargets.Kind.SEND, ENTER_IN_MESSAGE_LABEL, pkg)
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
                ApprovalPoint(hit?.node?.let { pressLabels(it).firstOrNull() }, hit?.packageName, x, y, hit?.radius ?: ApprovalPoint.DEFAULT_RADIUS)
            }
            "swipe" -> {
                val x = (obj["start_x"] as? JsonPrimitive)?.doubleOrNull?.toInt() ?: return null
                val y = (obj["start_y"] as? JsonPrimitive)?.doubleOrNull?.toInt() ?: return null
                ApprovalPoint(null, controlAt(svc, x, y)?.packageName, x, y, ApprovalPoint.DEFAULT_RADIUS)
            }
            "click_node", "set_text" -> nodePoint(svc, obj, toolName)
            // T9: a screen read is about the app in front as it asks; its "Always" covers that app.
            in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.SCOPED_SCREEN_TOOLS -> {
                val (w, h) = realScreenSize(svc)
                svc.rootInActiveWindow?.packageName?.toString()
                    ?.let { ApprovalPoint(null, it, w / 2, h / 2, ApprovalPoint.DEFAULT_RADIUS) }
            }
            else -> null
        }
    } catch (t: Throwable) {
        Log.w(TAG, "could not read where $toolName lands: ${t.message}")
        null
    }
}

/** A tap's point in screen pixels ([tapPoint] on the whole screen). */
private fun pointOf(svc: RikkaAccessibilityService, obj: JsonObject): Pair<Int, Int>? {
    val (w, h) = realScreenSize(svc)
    return tapPoint(obj, w, h)
}

/**
 * Where a tap or long press lands, in pixels: x/y when both are given, finite and not negative,
 * else nx/ny on the 0-999 grid mapped onto a [width] x [height] screen. Null when neither pair is
 * usable. The tools press here and the probe judges here, so both see the same spot.
 */
internal fun tapPointPx(obj: JsonObject?, width: Int, height: Int): Pair<Double, Double>? {
    fun coord(key: String) = (obj?.get(key) as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it >= 0.0 }
    val x = coord("x")
    val y = coord("y")
    if (x != null && y != null) return x to y
    val nx = coord("nx") ?: return null
    val ny = coord("ny") ?: return null
    if (width <= 0 || height <= 0) return null
    return normalizedToPixels(nx, ny, width, height)
}

/** [tapPointPx] in whole pixels. */
internal fun tapPoint(obj: JsonObject, width: Int, height: Int): Pair<Int, Int>? =
    tapPointPx(obj, width, height)?.let { (x, y) -> x.toInt() to y.toInt() }

/**
 * The element a click_node or set_text call names (found as the tool finds it), as a point. For a
 * click that is the control the click really presses: the match, or its nearest clickable ancestor.
 */
private fun nodePoint(svc: RikkaAccessibilityService, obj: JsonObject, toolName: String): ApprovalPoint? {
    val nodeId = (obj["node_id"] as? JsonPrimitive)?.contentOrNull?.let(::parseNodeId)
    val root = nodeId?.let { rootForWindow(svc, it.first) } ?: svc.rootInActiveWindow ?: return null
    val matched = selectedNode(svc, root, obj) ?: return null
    val node = if (toolName == "click_node") svc.resolveClickable(matched) ?: matched else matched
    val rect = Rect().also(node::getBoundsInScreen)
    if (rect.isEmpty) return null
    return ApprovalPoint(pressLabels(node).firstOrNull(), root.packageName?.toString(), rect.centerX(), rect.centerY(), ringFor(rect))
}

/** A ring that fits around a control. */
private fun ringFor(rect: Rect): Int =
    (maxOf(rect.width(), rect.height()) / 2 + RING_PADDING).coerceIn(MIN_RING, MAX_RING)

/** The control found under a point ([node], null when there is none), its window's package, and a ring for it. */
private class Hit(val node: AccessibilityNodeInfo?, val packageName: String?, val radius: Int)

/** The smallest clickable control under (x, y) in the top window there, the window's package, a ring for it. */
private fun controlAt(svc: RikkaAccessibilityService, x: Int, y: Int): Hit? {
    val window = topWindowAt(svc.windows.orEmpty(), x, y, svc.packageName)
    val root = window?.root ?: svc.rootInActiveWindow ?: return null
    var best: AccessibilityNodeInfo? = null
    var bestArea = Long.MAX_VALUE
    val bestRect = Rect()
    val rect = Rect()
    // Only controls under the point are kept, and only they count toward the cap, so a crowded
    // screen cannot push the pressed control past it.
    svc.traverseTree(
        root = root,
        filter = { n, _ ->
            n.getBoundsInScreen(rect)
            (n.isClickable || n.isLongClickable) && rect.contains(x, y)
        },
        cap = PROBE_NODE_CAP,
        emit = { n, _, _ ->
            n.getBoundsInScreen(rect)
            val area = rect.width().toLong() * rect.height()
            if (area < bestArea) {
                best = n
                bestArea = area
                bestRect.set(rect)
            }
        },
    )
    val radius = if (best != null) ringFor(bestRect) else ApprovalPoint.DEFAULT_RADIUS
    return Hit(best, root.packageName?.toString(), radius)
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

/** How deep and how wide the search for a control's caption looks. */
private const val LABEL_DEPTH = 3
private const val LABEL_CHILDREN = 8
