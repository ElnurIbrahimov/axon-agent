package me.rerere.rikkahub.workflow.record

import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.rikkahub.BuildConfig

/**
 * SOTA plan 5.3 - teach-by-demonstration recorder. While [recording] is true the
 * accessibility service funnels VIEW_CLICKED / VIEW_TEXT_CHANGED / VIEW_SCROLLED /
 * WINDOW_STATE_CHANGED events here as [RecordedEvent]s (bounded: ≤200 events, ≤5 min,
 * consecutive duplicates within 2s dropped, sensitive packages and our own app skipped).
 * Stops itself at the caps so a forgotten session can never run unbounded.
 */
object ScreenRecorder {

    const val MAX_EVENTS = 200
    const val MAX_DURATION_MS = 5 * 60 * 1000L
    private const val DEDUP_WINDOW_MS = 2_000L

    const val KIND_FOREGROUND = "foreground"
    const val KIND_CLICK = "click"
    const val KIND_TEXT = "text"
    const val KIND_SCROLL = "scroll"

    data class RecordedEvent(
        val kind: String,
        val packageName: String? = null,
        val by: String? = null,
        val value: String? = null,
        val text: String? = null,
        val direction: String? = null,
        val atMs: Long = 0L,
        /** P3 - a click's target described several ways, so a replay finds it after the app changed. */
        val locator: me.rerere.rikkahub.data.ai.tools.local.NodeLocator? = null,
    )

    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()

    /** Phase 4 - set when the session is stopped from the notification; claimed once. */
    private val reviewClaim = java.util.concurrent.atomic.AtomicBoolean(false)

    private val _events = MutableStateFlow<List<RecordedEvent>>(emptyList())
    val events: StateFlow<List<RecordedEvent>> = _events.asStateFlow()

    private var startedAtMs = 0L

    fun start(context: android.content.Context? = null) {
        _events.value = emptyList()
        startedAtMs = System.currentTimeMillis()
        reviewClaim.set(false)
        _recording.value = true
        context?.let { RecordNotifier.start(it) }
    }

    fun stop() {
        _recording.value = false
        RecordNotifier.cancel()
    }

    /** Phase 4 - the notification's tap: stop and hand the buffer to the review sheet. */
    fun requestStopAndReview() {
        stop()
        reviewClaim.set(true)
    }

    /** Claims the pending review exactly once; the Workflows screen calls this on open. */
    fun claimReview(): Boolean = reviewClaim.getAndSet(false)

    /**
     * Records one event if the session is live and the event passes the filters
     * (denylist, self-app, dedup, caps). Also the auto-stop point for the time cap.
     */
    fun note(event: RecordedEvent, nowMs: Long = System.currentTimeMillis()) {
        if (!_recording.value) return
        if (nowMs - startedAtMs > MAX_DURATION_MS) {
            stop()
            return
        }
        val stamped = event.copy(atMs = nowMs)
        val accepted = shouldAccept(_events.value, stamped, nowMs)
        if (!accepted) return
        _events.update { current ->
            if (typesIntoSameField(current.lastOrNull(), stamped)) {
                // Each keystroke reports the whole field: keep only its latest value.
                current.dropLast(1) + stamped
            } else if (current.size >= MAX_EVENTS) {
                stop()
                current
            } else {
                RecordNotifier.update(current.size + 1)
                current + stamped
            }
        }
    }

    /** Pure filter: denylist/self-app, empty payloads, and 2s consecutive duplicates. */
    internal fun shouldAccept(existing: List<RecordedEvent>, event: RecordedEvent, nowMs: Long): Boolean {
        if (isDenylistedPackage(event.packageName)) return false
        val hasPayload = when (event.kind) {
            KIND_FOREGROUND -> !event.packageName.isNullOrBlank()
            KIND_CLICK, KIND_TEXT -> !event.value.isNullOrBlank()
            KIND_SCROLL -> !event.direction.isNullOrBlank()
            else -> false
        }
        if (!hasPayload) return false
        val last = existing.lastOrNull() ?: return true
        val duplicate = last.kind == event.kind &&
            last.packageName == event.packageName &&
            last.by == event.by &&
            last.value == event.value &&
            last.text == event.text &&
            last.direction == event.direction
        if (!duplicate) return true
        return nowMs - last.atMs > DEDUP_WINDOW_MS
    }

    /** The first non-blank line of an event's text (a clicked row's title), at most 80 characters. */
    internal fun firstLine(texts: List<CharSequence?>): String? =
        texts.firstNotNullOfOrNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }?.take(80)

    private fun firstLineOf(event: AccessibilityEvent): String? = firstLine(event.text)

    /** How a replay finds a typed-in field: its view id, else its hint (as text), else its description. */
    internal fun fieldSelector(viewId: String?, hint: String?, description: String?): Pair<String, String>? = when {
        !viewId.isNullOrBlank() -> "view_id_resource_name" to viewId
        !hint.isNullOrBlank() -> "text" to hint.trim().take(80)
        !description.isNullOrBlank() -> "content_description" to description.trim().take(80)
        else -> null
    }

    /** True when [event] is more typing into the field [last] recorded (same app and selector). */
    internal fun typesIntoSameField(last: RecordedEvent?, event: RecordedEvent): Boolean =
        last != null && last.kind == KIND_TEXT && event.kind == KIND_TEXT &&
            last.packageName == event.packageName && last.by == event.by && last.value == event.value

    /**
     * Clipboard/keyboard apps never record; also skips system UI noise. Deliberately a
     * small explicit list (substring heuristics false-positive on ordinary apps).
     */
    internal fun isDenylistedPackage(packageName: String?): Boolean {
        val pkg = packageName ?: return true
        if (pkg == BuildConfig.APPLICATION_ID) return true
        if (pkg == "com.android.systemui") return true
        return SENSITIVE_PACKAGES.any { pkg.startsWith(it) }
    }

    internal val SENSITIVE_PACKAGES = listOf(
        "com.1password", "com.agilebits", "com.bitwarden", "com.lastpass", "com.dashlane",
        "com.onepassword", "com.keepersecurity", "com.authy", "com.google.android.apps.authenticator",
        "com.samsung.android.samsungpass",
    )

    /**
     * Maps an accessibility event to a [RecordedEvent] (service thread). Keyboard and IME
     * nodes are skipped so typing does not fill the buffer with key presses.
     */
    fun captureEvent(event: AccessibilityEvent) {
        if (!_recording.value) return
        val pkg = event.packageName?.toString()
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (!pkg.isNullOrBlank()) {
                    note(RecordedEvent(kind = KIND_FOREGROUND, packageName = pkg))
                }
            }

            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val src = runCatching { event.source }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                val className = src?.className?.toString().orEmpty()
                if (className.contains("Keyboard", ignoreCase = true) ||
                    className.contains("InputMethod", ignoreCase = true)
                ) {
                    return
                }
                val text = src?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                val desc = src?.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                // A list or Settings row is a clickable container whose words sit in its children;
                // the event carries them. Its first line finds the row again (click_node then
                // presses the nearest clickable ancestor).
                val rowLine = if (text == null && desc == null && src?.isEditable != true && !event.isPassword) firstLineOf(event) else null
                val by = when {
                    text != null -> "text"
                    desc != null -> "content_description"
                    rowLine != null -> "text"
                    else -> null
                }
                val value = text ?: desc ?: rowLine
                if (by != null && value != null) {
                    note(RecordedEvent(kind = KIND_CLICK, packageName = pkg, by = by, value = value.take(80), locator = locatorFor(src, event)))
                }
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val src = runCatching { event.source }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                // A password field is never recorded: the recording becomes a workflow that types
                // its steps back, and a saved password would sit in it in the clear.
                if (event.isPassword || src?.isPassword == true) return
                if (src?.isEditable == true) {
                    val typed = event.text.joinToString("").trim()
                    // The field by its view id, else by its hint (an empty field reads as its hint
                    // when the replay looks for it), else by its description.
                    val field = fieldSelector(
                        viewId = src.viewIdResourceName,
                        hint = src.hintText?.toString(),
                        description = src.contentDescription?.toString(),
                    )
                    if (typed.isNotEmpty() && field != null) {
                        note(
                            RecordedEvent(
                                kind = KIND_TEXT,
                                packageName = pkg,
                                by = field.first,
                                value = field.second,
                                text = typed.take(200),
                            ),
                        )
                    }
                }
            }

            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                // scrollDelta* are API 28+; older devices simply skip scroll capture.
                if (android.os.Build.VERSION.SDK_INT < 28) return
                val dy = event.scrollDeltaY
                val dx = event.scrollDeltaX
                val direction = when {
                    kotlin.math.abs(dy) >= kotlin.math.abs(dx) && dy != 0 -> if (dy > 0) "down" else "up"
                    dx != 0 -> if (dx > 0) "right" else "left"
                    else -> null
                }
                if (direction != null) {
                    note(RecordedEvent(kind = KIND_SCROLL, packageName = pkg, direction = direction))
                }
            }
        }
    }
}

/**
 * P3 - the clicked node described several ways: its text and description, view id, class, where its
 * middle was on the 0-999 grid, and the text of the row it sat in (a list item's other lines).
 */
private fun locatorFor(src: android.view.accessibility.AccessibilityNodeInfo?, event: AccessibilityEvent): me.rerere.rikkahub.data.ai.tools.local.NodeLocator? {
    src ?: return null
    val rect = android.graphics.Rect()
    src.getBoundsInScreen(rect)
    val size = me.rerere.rikkahub.service.RikkaAccessibilityService.instance
        ?.let { me.rerere.rikkahub.data.ai.tools.local.realScreenSize(it) }
    val grid = me.rerere.rikkahub.data.ai.tools.local.NORMALIZED_GRID
    val text = src.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.take(80)
    val row = event.text.joinToString(" ").trim().takeIf { it.isNotEmpty() && it != text }?.take(120)
    return me.rerere.rikkahub.data.ai.tools.local.NodeLocator(
        text = text,
        description = src.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.take(80),
        viewId = src.viewIdResourceName?.takeIf { it.isNotBlank() },
        className = src.className?.toString(),
        nx = size?.first?.takeIf { it > 0 }?.let { rect.centerX() * grid / it },
        ny = size?.second?.takeIf { it > 0 }?.let { rect.centerY() * grid / it },
        row = row,
    ).takeIf { !it.isEmpty }
}
