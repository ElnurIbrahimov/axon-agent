package me.rerere.rikkahub.data.ai.tools.local

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkahub.service.RikkaAccessibilityService
import me.rerere.rikkahub.data.ai.tools.withEffect

// Pure core of the post-action screen-state envelope. Everything in this section is
// JVM-testable: no framework calls, no Context.

/** FNV-1a 64-bit over the UTF-8 bytes of each part, order sensitive, with a separator
 *  fold between parts so ["ab","c"] and ["a","bc"] hash differently. */
internal fun fnv1a64(parts: Iterable<String>): Long {
    var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325, FNV offset basis
    val prime = 0x100000001b3L
    for (part in parts) {
        for (b in part.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (b.toLong() and 0xff)
            hash *= prime
        }
        hash = hash xor 0x1f
        hash *= prime
    }
    return hash
}

/** The facts about one on-screen window that the surface heuristics need. */
internal data class SurfaceFacts(
    val pkg: String,
    val type: Int,
    val top: Int,
    val bottom: Int,
)

/** The notification shade (or quick settings) is a SystemUI-owned TYPE_SYSTEM window
 *  covering more than half the display height. Status bar alone is far smaller. */
internal fun shadeOpen(windows: List<SurfaceFacts>, displayHeight: Int): Boolean =
    windows.any {
        it.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
            it.pkg.contains("systemui") &&
            (it.bottom - it.top) > displayHeight / 2
    }

internal fun imeVisible(windows: List<SurfaceFacts>): Boolean =
    windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

/** Parses the "windowId:traversalIndex" node_id emitted by read_window_tree.
 *  Traversal indices are 1-based (the service counts nodes from 1). */
internal fun parseNodeId(raw: String): Pair<Int, Int>? {
    val parts = raw.split(":")
    if (parts.size != 2) return null
    val windowId = parts[0].toIntOrNull() ?: return null
    val traversalIndex = parts[1].toIntOrNull() ?: return null
    if (traversalIndex < 1) return null
    return windowId to traversalIndex
}

/**
 * What a node_id pointed at when it was handed to the model (read_window_tree, find_node, an
 * action's "changes"). Ids are "window:preorder index": a list that loads or a new chat row
 * shifts every index after it while the window id stays, so an old id resolved to a different
 * element and was clicked with no error. [matches] compares the live node with what the model saw.
 * When full it forgets the id used least recently, not every id at once.
 */
internal object NodeIdLedger {
    private const val MAX_ENTRIES = 4_000
    private val seen = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > MAX_ENTRIES
    }

    @Synchronized
    fun remember(nodeId: String, fingerprint: String) {
        seen[nodeId] = fingerprint
    }

    /** False only when the id was handed out for a different element; an id never handed out passes. */
    @Synchronized
    fun matches(nodeId: String, fingerprint: String): Boolean = seen[nodeId]?.let { it == fingerprint } ?: true

    @Synchronized
    fun clear() = seen.clear()
}

/**
 * What tells one element from another across reads: its class, view id and words. A field's own
 * text is left out (typing into it changes it); its bounds too (the keyboard opening moves them).
 */
internal fun nodeFingerprint(className: String?, viewId: String?, text: String?, description: String?, editable: Boolean): String =
    listOf(className.orEmpty(), viewId.orEmpty(), if (editable) "" else text.orEmpty(), description.orEmpty()).joinToString("\u0001")

/** Negative coordinates are rejected earlier by the tools; this catches the far edges. */
internal fun coordsOutOfBounds(x: Double, y: Double, displayW: Int, displayH: Int): Boolean =
    x >= displayW || y >= displayH

/**
 * Waits until [quietMs] elapse with no window event, or [timeoutMs] total. [floor] is the
 * uptime at which the action was dispatched: the quiet window is measured from
 * max(lastEvent(), floor) so a stale lastEvent cannot satisfy the wait instantly.
 * Returns true if the UI went quiet, false on timeout.
 */
internal suspend fun awaitQuiet(
    quietMs: Long,
    timeoutMs: Long,
    now: () -> Long,
    lastEvent: () -> Long,
    floor: Long,
): Boolean {
    val start = now()
    while (true) {
        val n = now()
        if (n - maxOf(lastEvent(), floor) >= quietMs) return true
        if (n - start >= timeoutMs) return false
        delay(25)
    }
}

// Framework half: capture from the live service. Kept out of the pure core above so the
// core stays JVM-testable.

private const val SETTLE_QUIET_MS = 300L
private const val SETTLE_TIMEOUT_MS = 2_000L
private const val HASH_NODE_CAP = 500

internal fun surfaceFactsOf(svc: RikkaAccessibilityService): List<SurfaceFacts> =
    try {
        svc.windows.orEmpty().map { w ->
            val r = Rect()
            w.getBoundsInScreen(r)
            SurfaceFacts(
                pkg = w.root?.packageName?.toString().orEmpty(),
                type = w.type,
                top = r.top,
                bottom = r.bottom,
            )
        }
    } catch (t: Throwable) {
        Log.w("ScreenState", "getWindows failed: ${t.message}")
        emptyList()
    }

internal fun nodeFingerprint(n: android.view.accessibility.AccessibilityNodeInfo): String =
    nodeFingerprint(n.className?.toString(), n.viewIdResourceName, n.text?.toString(), n.contentDescription?.toString(), n.isEditable)

/**
 * The top window containing (x, y). Axon's own accessibility overlays (the agent pill, the tap
 * ring) are skipped: they step out of the way of the agent's gesture, so it lands in the window
 * below, and that window's package is the one the guards must judge.
 */
internal fun topWindowAt(windows: List<AccessibilityWindowInfo>, x: Int, y: Int, ownPackage: String): AccessibilityWindowInfo? =
    windows.filter { w ->
        Rect().also(w::getBoundsInScreen).contains(x, y) &&
            !(w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && w.root?.packageName?.toString() == ownPackage)
    }.maxByOrNull { it.layer }

/**
 * F8 - the window an action lands in: the top window containing [point] (a tap's coordinates),
 * else the active one. Its package decides [me.rerere.rikkahub.data.ai.tools.ScreenTargetGuard];
 * the active window alone missed overlays and the shade.
 */
internal fun screenTargetAt(
    svc: RikkaAccessibilityService,
    point: Pair<Int, Int>?,
    windowId: Int? = null,
): me.rerere.rikkahub.data.ai.tools.ScreenTargetGuard.ScreenTarget {
    val windows = try {
        svc.windows.orEmpty()
    } catch (t: Throwable) {
        Log.w("ScreenState", "getWindows failed: ${t.message}")
        emptyList()
    }
    return screenTargetIn(windows, point, windowId, svc.packageName, AccessibilityServiceHandle::currentForegroundPackage) { pkg ->
        pkg == "com.android.systemui" && axonApprovalInShade(svc)
    }
}

/**
 * [screenTargetAt] on [windows]. T6: when a window is found its own root names the app, and a root
 * that can't be read names none (the guard refuses), never the [cachedForeground] package, which may
 * be the app before the change under way. The cache is asked only when no window is found at all.
 */
internal fun screenTargetIn(
    windows: List<AccessibilityWindowInfo>,
    point: Pair<Int, Int>?,
    windowId: Int?,
    ownPackage: String,
    cachedForeground: () -> String?,
    approvalInShade: (String?) -> Boolean,
): me.rerere.rikkahub.data.ai.tools.ScreenTargetGuard.ScreenTarget {
    val hit = point?.let { (x, y) -> topWindowAt(windows, x, y, ownPackage) }
    val window = windowId?.let { id -> windows.firstOrNull { it.id == id } } ?: hit ?: windows.firstOrNull { it.isActive }
    val pkg = if (window != null) window.root?.packageName?.toString() else cachedForeground()
    return me.rerere.rikkahub.data.ai.tools.ScreenTargetGuard.ScreenTarget(
        packageName = pkg,
        windowTitle = window?.title?.toString(),
        approvalInShade = approvalInShade(pkg),
    )
}

/** True while one of Axon's own "needs approval" notices is posted (its text starts with that label). */
internal fun axonApprovalInShade(context: android.content.Context): Boolean = try {
    val marker = context.getString(me.rerere.rikkahub.R.string.setting_mcp_page_needs_approval)
    val manager = context.getSystemService(android.app.NotificationManager::class.java)
    manager?.activeNotifications.orEmpty().any { sbn ->
        sbn.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.startsWith(marker) == true
    }
} catch (t: Throwable) {
    // Unknown counts as "an approval may be up": refusing a shade tap is the safe side.
    Log.w("ScreenState", "could not read Axon's notifications: ${t.message}")
    true
}

/** Hash of the filtered node tree; null when there is no active window. */
internal fun treeHash(svc: RikkaAccessibilityService): Long? {
    val root = svc.rootInActiveWindow ?: return null
    val parts = mutableListOf<String>()
    val rect = Rect()
    svc.traverseTree(
        root = root,
        filter = ::defaultFilter,
        cap = HASH_NODE_CAP,
        emit = { n, _, _ ->
            n.getBoundsInScreen(rect)
            parts.add(
                "${n.className}|${n.text}|${n.contentDescription}|" +
                    "${rect.left},${rect.top},${rect.right},${rect.bottom}"
            )
        },
        recycle = true,
    )
    return fnv1a64(parts)
}

/**
 * Compact screen-state object. screenChanged: true/false when both hashes were captured,
 * null to omit the field (observation tools, capture failure). False-y fields are omitted
 * to save tokens; "display" is always present so the model knows the coordinate space.
 */
internal fun screenStateJson(
    svc: RikkaAccessibilityService,
    screenChanged: Boolean?,
    settleTimedOut: Boolean = false,
): JsonObject {
    val root = try { svc.rootInActiveWindow } catch (t: Throwable) { null }
    val windows = surfaceFactsOf(svc)
    val dm = svc.resources.displayMetrics
    val pm = svc.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val km = svc.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    return buildJsonObject {
        put("package", JsonPrimitive(root?.packageName?.toString() ?: ""))
        root?.window?.title?.toString()?.takeIf { it.isNotEmpty() }?.let {
            put("window", JsonPrimitive(it))
        }
        if (shadeOpen(windows, dm.heightPixels)) put("shade_open", JsonPrimitive(true))
        if (imeVisible(windows)) put("ime_visible", JsonPrimitive(true))
        if (pm?.isInteractive == false) put("screen_on", JsonPrimitive(false))
        if (km?.isKeyguardLocked == true) put("keyguard_locked", JsonPrimitive(true))
        put("display", buildJsonObject {
            put("w", JsonPrimitive(dm.widthPixels))
            put("h", JsonPrimitive(dm.heightPixels))
        })
        if (screenChanged != null) put("screen_changed", JsonPrimitive(screenChanged))
        if (settleTimedOut) put("settle", JsonPrimitive("timeout"))
    }
}

/**
 * Wraps an action body: captures a before tree-hash, runs the action, waits for the UI to
 * go quiet, captures after-state and attaches it under "after". Error results ("error"
 * key present) pass through untouched. Never throws; envelope capture failures degrade to
 * screen_changed=null.
 */
internal suspend fun withActionEnvelope(
    svc: RikkaAccessibilityService,
    /**
     * What the caller asked to see happen. The envelope already captures
     * exactly the observations needed (before/after tree hash, foreground package), so the verdict
     * is computed here rather than making every actuation tool re-derive it.
     */
    expect: me.rerere.rikkahub.data.ai.tools.ToolExpect = me.rerere.rikkahub.data.ai.tools.ToolExpect.NONE,
    /**
     * Back/home/recents and scrolling press nothing (they leave a screen or only move it), so
     * they skip [me.rerere.rikkahub.data.ai.tools.ScreenTargetGuard].
     */
    guarded: Boolean = true,
    /** Where the action lands, for a tap or a swipe; null uses the active window. */
    point: Pair<Int, Int>? = null,
    /** P2 - the window of the node a click or text entry acts on (it may not be the active one). */
    windowId: Int? = null,
    act: suspend (RikkaAccessibilityService) -> JsonObject,
): JsonObject {
    // P9g - behind a secure lock nothing on screen can be reached: ask the owner to unlock and
    // go on the moment they do.
    if (!UnlockHandoff.awaitUnlock(svc)) {
        return buildJsonObject {
            put("error", "phone_locked")
            put("hint", "The phone is locked with a PIN or fingerprint and the owner did not unlock it. Ask them to unlock, then try again.")
        }
    }
    // P6 - the owner took the phone back (tapped it, or Pause on the pill): wait for Resume.
    if (!AgentPause.awaitResumed()) {
        return buildJsonObject {
            put("error", "paused_by_owner")
            put("hint", "The owner took over the phone and has not resumed. Stop acting on the screen; ask what to do next.")
        }
    }
    // A tap or keystroke into Termux, Axon itself, a permission/install screen, a password
    // manager or Axon's own approval in the shade is refused (F8).
    if (guarded) {
        me.rerere.rikkahub.data.ai.tools.ScreenTargetGuard.reasonFor(screenTargetAt(svc, point, windowId))?.let { reason ->
            return me.rerere.rikkahub.data.ai.tools.ScreenTargetGuard.refusal(reason)
        }
    }
    val beforeShot = try { screenSnapshot(svc) } catch (t: Throwable) {
        Log.w("ScreenState", "before-hash failed: ${t.message}")
        null
    }
    val before = beforeShot?.hash
    val actionStart = SystemClock.uptimeMillis()
    // P6 - from here until the screen settles, a click on screen is the agent's own, not the owner's.
    AgentPause.beginAction()
    val result: JsonObject
    val quiet: Boolean
    try {
        result = try {
            act(svc)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w("ScreenState", "action threw: ${t.message}", t)
            buildJsonObject {
                put("error", "tool_exception")
                put("message", t.message ?: t::class.java.simpleName)
            }
        }
        if (result.containsKey("error")) return result
        quiet = awaitQuiet(
            quietMs = SETTLE_QUIET_MS,
            timeoutMs = SETTLE_TIMEOUT_MS,
            now = { SystemClock.uptimeMillis() },
            lastEvent = { svc.lastWindowEventUptime },
            floor = actionStart,
        )
    } finally {
        AgentPause.endAction(SystemClock.uptimeMillis())
    }
    val afterShot = try { screenSnapshot(svc) } catch (t: Throwable) {
        Log.w("ScreenState", "after-hash failed: ${t.message}")
        null
    }
    val after = afterShot?.hash
    // P4 - what the action added and removed, so the model need not read the whole tree again.
    val changes = if (beforeShot != null && afterShot != null && before != after) diffScreens(beforeShot.lines, afterShot.lines) else null
    // The added lines hand their node_ids to the model: remember what each one points at.
    (changes?.get("added") as? kotlinx.serialization.json.JsonArray)?.forEach { line ->
        val id = (line as? JsonPrimitive)?.contentOrNull?.substringBefore(' ') ?: return@forEach
        afterShot?.fingerprints?.get(id)?.let { NodeIdLedger.remember(id, it) }
    }
    val changed = if (before != null && after != null) before != after else null
    val state = screenStateJson(svc, screenChanged = changed, settleTimedOut = !quiet)
    // Evaluate the caller's expectation against what was actually observed.
    // `screen_changed` was computed here and consumed by nobody; this is its first consumer.
    // With no explicit expectation, the envelope still knows whether the
    // UI reacted at all, so it publishes that as the verdict: changed -> VERIFIED, unchanged ->
    // DISPATCHED, unreadable tree -> UNKNOWN. Weaker than a semantic expect, but observed.
    if (expect.isEmpty) {
        val baseline = when (changed) {
            true -> me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
            false -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
            null -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
        }
        return JsonObject(
            result + ("after" to state) + listOfNotNull(changes?.let { "changes" to it }) +
                ("effect" to kotlinx.serialization.json.JsonPrimitive(baseline.wire)),
        )
    }
    val observedPackage = (state["package"] as? kotlinx.serialization.json.JsonPrimitive)
        ?.contentOrNull?.takeIf { it.isNotBlank() }
    val verdict = me.rerere.rikkahub.data.ai.tools.evaluateExpect(
        expect = expect,
        observedPackage = observedPackage,
        // P2 - a text expectation is checked against every visible window's text after the action.
        observedScreenText = expect.textPresent?.let {
            try {
                screenTextOf(svc)
            } catch (t: Throwable) {
                Log.w("ScreenState", "screen text read failed: ${t.message}")
                null
            }
        },
        observedScreenChanged = changed,
    )
    val effect = when (verdict) {
        me.rerere.rikkahub.data.ai.tools.ExpectVerdict.SATISFIED ->
            me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
        // The caller asked for this and it was observed NOT to hold, so the
        // action did not achieve what was asked: an observed contradiction, not an open question.
        me.rerere.rikkahub.data.ai.tools.ExpectVerdict.VIOLATED ->
            me.rerere.rikkahub.data.ai.tools.ToolEffect.FAILED
        me.rerere.rikkahub.data.ai.tools.ExpectVerdict.UNVERIFIABLE ->
            me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
    }
    // Route the verdict through withEffect so `success` cannot contradict it: a VIOLATED expect used
    // to ride next to the action's own success:true.
    return JsonObject(
        result + ("after" to state) + listOfNotNull(changes?.let { "changes" to it }) + (
            "expect_verdict" to kotlinx.serialization.json.JsonPrimitive(verdict.name.lowercase())
            )
    ).withEffect(effect)
}

/** P2 - most characters of screen text a text_present check reads. */
private const val SCREEN_TEXT_MAX_CHARS = 20_000

/**
 * P2 - the text of every visible window (the active one first), for a text_present check. Password
 * fields are skipped.
 */
internal fun screenTextOf(svc: RikkaAccessibilityService, maxChars: Int = SCREEN_TEXT_MAX_CHARS): String {
    val out = StringBuilder()
    for (root in windowRoots(svc)) {
        svc.traverseTree(
            root = root,
            filter = { n, _ -> n.isVisibleToUser && !n.isPassword },
            cap = 2_000,
            emit = { n, _, _ ->
                if (out.length < maxChars) {
                    n.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.append(it).append('\n') }
                    n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out.append(it).append('\n') }
                }
            },
        )
        if (out.length >= maxChars) break
    }
    return out.toString().take(maxChars)
}

/** P2 - the roots of the visible windows, the active one first; never throws. */
internal fun windowRoots(svc: RikkaAccessibilityService): List<android.view.accessibility.AccessibilityNodeInfo> {
    val active = try { svc.rootInActiveWindow } catch (t: Throwable) {
        Log.w("ScreenState", "active root failed: ${t.message}")
        null
    }
    val others = try {
        svc.windows.orEmpty().mapNotNull { it.root }.filter { it.windowId != active?.windowId }
    } catch (t: Throwable) {
        Log.w("ScreenState", "window roots failed: ${t.message}")
        emptyList()
    }
    return listOfNotNull(active) + others
}

/** P2 - the root of window [windowId] (a dialog, the keyboard, the shade), or null. */
internal fun rootForWindow(svc: RikkaAccessibilityService, windowId: Int): android.view.accessibility.AccessibilityNodeInfo? =
    windowRoots(svc).firstOrNull { it.windowId == windowId }

/** P2 - the whole screen in pixels (system bars included), where gestures land. */
internal fun realScreenSize(svc: RikkaAccessibilityService): Pair<Int, Int> =
    try {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val bounds = svc.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            svc.getSystemService(android.view.WindowManager::class.java).defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    } catch (t: Throwable) {
        Log.w("ScreenState", "real screen size failed: ${t.message}")
        svc.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
    }

/** Positions on a 0-999 grid across the screen, the same on any image size. */
internal const val NORMALIZED_GRID = 1000

/** P2 - a 0-999 position as pixels on a [width] x [height] screen (the middle of its cell). */
internal fun normalizedToPixels(nx: Double, ny: Double, width: Int, height: Int): Pair<Double, Double> =
    ((nx.coerceIn(0.0, NORMALIZED_GRID - 1.0) + 0.5) / NORMALIZED_GRID * width) to
        ((ny.coerceIn(0.0, NORMALIZED_GRID - 1.0) + 0.5) / NORMALIZED_GRID * height)

/**
 * P4 - one element as one short line: its node_id, class, text, description, what it can do and
 * its bounds. A JSON object per node cost about four times the tokens for the same facts.
 */
internal fun nodeLine(n: android.view.accessibility.AccessibilityNodeInfo, nodeId: String?): String {
    val rect = Rect()
    n.getBoundsInScreen(rect)
    val flags = listOfNotNull(
        "click".takeIf { n.isClickable },
        "edit".takeIf { n.isEditable },
        "scroll".takeIf { n.isScrollable },
        (if (n.isChecked) "checked" else "unchecked").takeIf { n.isCheckable },
        "selected".takeIf { n.isSelected },
        "focused".takeIf { n.isFocused },
        "off".takeIf { !n.isEnabled },
        "password".takeIf { n.isPassword },
    )
    return buildString {
        nodeId?.let { append(it).append(' ') }
        append(n.className?.toString()?.substringAfterLast('.') ?: "View")
        if (!n.isPassword) {
            n.text?.toString()?.takeIf { it.isNotBlank() }?.let { append(" \"").append(it.replace('\n', ' ').take(80)).append('"') }
            n.contentDescription?.toString()?.takeIf { it.isNotBlank() && it != n.text?.toString() }
                ?.let { append(" ~\"").append(it.replace('\n', ' ').take(80)).append('"') }
        }
        if (flags.isNotEmpty()) append(" [").append(flags.joinToString(",")).append(']')
        append(" (").append(rect.left).append(',').append(rect.top).append(',').append(rect.right).append(',').append(rect.bottom).append(')')
    }
}

/** P4 - the active window's interesting elements as lines (with node_ids) and its tree hash. */
internal data class ScreenSnapshot(
    val hash: Long,
    val lines: List<String>,
    /** Each line's node_id and what it points at ([nodeFingerprint]). */
    val fingerprints: Map<String, String> = emptyMap(),
)

internal fun screenSnapshot(svc: RikkaAccessibilityService): ScreenSnapshot? {
    val root = svc.rootInActiveWindow ?: return null
    val parts = mutableListOf<String>()
    val lines = mutableListOf<String>()
    val fingerprints = HashMap<String, String>()
    val rect = Rect()
    svc.traverseTree(
        root = root,
        filter = ::defaultFilter,
        cap = HASH_NODE_CAP,
        emit = { n, _, idx ->
            n.getBoundsInScreen(rect)
            parts.add(
                "${n.className}|${n.text}|${n.contentDescription}|" +
                    "${rect.left},${rect.top},${rect.right},${rect.bottom}"
            )
            val id = "${root.windowId}:$idx"
            lines.add(nodeLine(n, id))
            fingerprints[id] = nodeFingerprint(n)
        },
    )
    return ScreenSnapshot(fnv1a64(parts), lines, fingerprints)
}

/** Lines an action's "changes" lists on each side. */
internal const val CHANGE_LINES_MAX = 12

/**
 * P4 - the elements an action added (with node_ids, ready for click_node) and removed. Lines are
 * compared without their node_ids, which shift when anything above them changes.
 */
internal fun diffScreens(before: List<String>, after: List<String>): JsonObject? {
    fun key(line: String) = line.substringAfter(' ')
    val beforeKeys = before.mapTo(HashSet(), ::key)
    val afterKeys = after.mapTo(HashSet(), ::key)
    val added = after.filter { key(it) !in beforeKeys }
    val removed = before.filter { key(it) !in afterKeys }.map(::key)
    if (added.isEmpty() && removed.isEmpty()) return null
    return buildJsonObject {
        put("added", kotlinx.serialization.json.buildJsonArray { added.take(CHANGE_LINES_MAX).forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        put("removed", kotlinx.serialization.json.buildJsonArray { removed.take(CHANGE_LINES_MAX).forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        val more = (added.size - CHANGE_LINES_MAX).coerceAtLeast(0) + (removed.size - CHANGE_LINES_MAX).coerceAtLeast(0)
        if (more > 0) put("more", more)
    }
}
