package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.ai.tools.withEffectField
import me.rerere.rikkahub.data.ai.tools.withEffect
import android.os.Build
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.keyboard.KeyboardApiClient

/**
 * LLM tools that drive the active text field through the co-signed agent-keyboard IME.
 *
 * Every tool funnels through [KeyboardApiClient], whose calls are bind- and
 * transaction-time-bounded, so no tool here can hang. Failures come back as a
 * [KeyboardApiClient.Failure] which [failureEnvelope] turns into a `{error, detail,
 * recovery}` object — the recovery text spells out the install / set-as-IME requirement
 * verbatim when that is the cause.
 *
 * `keyboard_read_field` and every mutator are approval-gated (listed in
 * [ToolApprovalDefaults.ALWAYS_ASK]); `keyboard_editor_info` (metadata only) stays free
 * interactively. The whole family is unattended-forbidden. None need a HARDLINE arm:
 * typing a string into a focused field is not shell execution and the keyboard itself
 * refuses password / sensitive fields.
 */

// Settle delay between committing typed text and firing Enter in keyboard_type(submit=true).
// Gives the target app a beat to commit the text and re-focus before the key event, which
// is what prevents the type/press_key race that garbles terminal input.
private const val SUBMIT_SETTLE_DELAY_MS = 120L

// keycode aliases the LLM is likely to use, mapped to android.view.KeyEvent constants.
private val KEY_NAME_ALIASES: Map<String, Int> = mapOf(
    "enter" to KeyEvent.KEYCODE_ENTER,
    "return" to KeyEvent.KEYCODE_ENTER,
    "tab" to KeyEvent.KEYCODE_TAB,
    "backspace" to KeyEvent.KEYCODE_DEL,
    "delete" to KeyEvent.KEYCODE_FORWARD_DEL,
    "space" to KeyEvent.KEYCODE_SPACE,
    "escape" to KeyEvent.KEYCODE_ESCAPE,
    "esc" to KeyEvent.KEYCODE_ESCAPE,
    "up" to KeyEvent.KEYCODE_DPAD_UP,
    "down" to KeyEvent.KEYCODE_DPAD_DOWN,
    "left" to KeyEvent.KEYCODE_DPAD_LEFT,
    "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
    "home" to KeyEvent.KEYCODE_MOVE_HOME,
    "end" to KeyEvent.KEYCODE_MOVE_END,
    "page_up" to KeyEvent.KEYCODE_PAGE_UP,
    "page_down" to KeyEvent.KEYCODE_PAGE_DOWN,
)

/** Resolve a "key" arg that may be a known name OR a raw int keycode. Null if unresolvable. */
internal fun resolveKeyCode(raw: String?): Int? {
    if (raw.isNullOrBlank()) return null
    raw.trim().toIntOrNull()?.let { return it }
    return KEY_NAME_ALIASES[raw.trim().lowercase()]
}

private fun ok(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): List<UIMessagePart> =
    // The agent keyboard reports that it ACCEPTED the call; whether the
    // focused field changed (a key can be swallowed, or no field is focused) is not read back here.
    // DISPATCHED is the honest ceiling for everything that goes through this builder.
    listOf(UIMessagePart.Text(
        buildJsonObject { put("ok", true); build() }
            .withEffectField(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED)
            .toString(),
    ))

private fun errEnvelope(error: String, detail: String, recovery: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject {
        put("error", error)
        put("detail", detail)
        put("recovery", recovery)
    }.toString()))

/** Maps a client [KeyboardApiClient.Failure] to the standard error envelope. */
private fun failureEnvelope(failure: KeyboardApiClient.Failure): List<UIMessagePart> = when (failure) {
    KeyboardApiClient.Failure.NOT_INSTALLED -> errEnvelope(
        error = "keyboard_not_installed",
        detail = "The agent-keyboard companion app is not installed on this device.",
        recovery = "Install the agent-keyboard app and set it as the active keyboard " +
            "(Settings > System > Languages & input > On-screen keyboard) before using keyboard tools.",
    )
    KeyboardApiClient.Failure.BIND_REFUSED -> errEnvelope(
        error = "keyboard_bind_refused",
        detail = "Could not bind to the agent-keyboard service or the handshake was rejected.",
        recovery = "Confirm the agent-keyboard app is installed and that it is set as the " +
            "active keyboard. If it is installed but binding still fails, the two apps may " +
            "not be co-signed with the same key.",
    )
    KeyboardApiClient.Failure.OPERATION_FAILED -> errEnvelope(
        error = "keyboard_operation_failed",
        detail = "The keyboard could not perform the action: there may be no focused text " +
            "field, the field may be a password / sensitive field, the request was " +
            "rate-limited, or agent-keyboard is not the active keyboard.",
        recovery = "Make sure a text field is focused and that agent-keyboard is set as the " +
            "active keyboard. Password and sensitive fields are always refused.",
    )
}

private inline fun <T> handle(
    result: KeyboardApiClient.Result<T>,
    onOk: (T) -> List<UIMessagePart>,
): List<UIMessagePart> = when (result) {
    is KeyboardApiClient.Result.Ok -> onOk(result.value)
    is KeyboardApiClient.Result.Err -> failureEnvelope(result.failure)
}

/**
 * Keystrokes into Termux are commands the approval card never shows ([TermuxScreenGuard]); typing
 * into Axon itself, a permission screen or a password manager is refused the same way (F8).
 */
private suspend fun termuxEditorRefusal(client: KeyboardApiClient): List<UIMessagePart>? {
    val pkg = (client.getEditorInfo() as? KeyboardApiClient.Result.Ok)?.value?.packageName
        ?: me.rerere.rikkahub.data.ai.tools.local.AccessibilityServiceHandle.currentForegroundPackage()
    val reason = ScreenTargetGuard.reasonFor(ScreenTargetGuard.ScreenTarget(pkg)) ?: return null
    return errEnvelope(reason.error, reason.detail, reason.recovery)
}

// -- tools ------------------------------------------------------------------------------

fun keyboardTypeTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_type",
    description = "Type text into the currently focused text field on the device via the " +
        "agent-keyboard IME. Inserts at the cursor. Set submit=true to press Enter right " +
        "after typing, as one atomic action - prefer this over a separate keyboard_press_key " +
        "call, which can race the app and garble input (especially in terminals). Fails if " +
        "no field is focused or the field is a password field. In terminal-like apps " +
        "keyboard_read_field returns empty, so take a screenshot first to confirm the prompt " +
        "is ready before typing. Example: keyboard_type(text=\"whoami\", submit=true).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "The text to insert at the cursor.")
                })
                put("submit", buildJsonObject {
                    put("type", "boolean")
                    put("description", "If true, press Enter after typing as one atomic " +
                        "action (default false). Use for terminals, search boxes, and chat " +
                        "inputs to avoid a type/press_key race.")
                })
            },
            required = listOf("text"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        termuxEditorRefusal(client)?.let { return@Tool it }
        val text = args.jsonObject["text"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool errEnvelope(
                "missing_text", "text is required",
                "Provide the text to type.",
            )
        val submit = args.jsonObject["submit"]?.jsonPrimitive?.booleanOrNull ?: false
        when (val typed = client.typeText(text)) {
            is KeyboardApiClient.Result.Err -> failureEnvelope(typed.failure)
            is KeyboardApiClient.Result.Ok -> {
                // Readback: the IME can read the focused field, so confirm
                // the text landed. UNKNOWN when the field hides its buffer (terminals).
                val after = (client.getCurrentText() as? KeyboardApiClient.Result.Ok)?.value
                val effect = when {
                    after == null -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
                    after.contains(text) -> me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                    else -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
                }
                if (!submit) {
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", true)
                        put("typed", text.length)
                    }.withEffect(effect).toString()))
                } else {
                    // Let the app commit the text and re-focus before Enter fires.
                    delay(SUBMIT_SETTLE_DELAY_MS)
                    when (val entered = client.pressKey(KeyEvent.KEYCODE_ENTER)) {
                        is KeyboardApiClient.Result.Err -> failureEnvelope(entered.failure)
                        is KeyboardApiClient.Result.Ok -> {
                            // After submit the field usually clears, so the original readback no
                            // longer applies; report DISPATCHED rather than claiming the text is
                            // still there.
                            listOf(UIMessagePart.Text(buildJsonObject {
                                put("ok", true)
                                put("typed", text.length)
                                put("submitted", true)
                            }.withEffect(
                                me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED,
                            ).toString()))
                        }
                    }
                }
            }
        }
    },
)

fun keyboardReadFieldTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_read_field",
    description = "Read the full text content of the currently focused text field via the " +
        "agent-keyboard IME. Returns the field text and the selected substring (if any). " +
        "Read-only. Note: terminal emulators (e.g. Termux) and some custom views do not " +
        "expose their buffer to the IME, so this can return empty even when text is " +
        "visible on screen - take a screenshot to read those. Example: keyboard_read_field().",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    // The reader returns the focused field's full text + selection; the
    // same content class as clipboard_tool (approval-gated, unattended-forbidden).
    needsApproval = { true },
    execute = {
        when (val text = client.getCurrentText()) {
            is KeyboardApiClient.Result.Ok -> {
                val selected = (client.getSelectedText() as? KeyboardApiClient.Result.Ok)?.value
                ok {
                    put("text", text.value ?: "")
                    put("selected_text", selected ?: "")
                }
            }
            is KeyboardApiClient.Result.Err -> failureEnvelope(text.failure)
        }
    },
)

fun keyboardPressKeyTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_press_key",
    description = "Send a single key press to the focused field via the agent-keyboard IME. " +
        "The 'key' argument accepts a common name (enter, tab, backspace, delete, space, " +
        "escape, up, down, left, right, home, end, page_up, page_down) or a raw Android " +
        "keycode integer. Example: keyboard_press_key(key=\"enter\").",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("key", buildJsonObject {
                    put("type", "string")
                    put("description", "Key name (enter/tab/backspace/...) or raw keycode integer.")
                })
            },
            required = listOf("key"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        termuxEditorRefusal(client)?.let { return@Tool it }
        val raw = args.jsonObject["key"]?.jsonPrimitive?.contentOrNull
        val keyCode = resolveKeyCode(raw)
            ?: return@Tool errEnvelope(
                "invalid_key", "could not resolve key '$raw' to a keycode",
                "Use a known key name (enter, tab, backspace, ...) or a raw Android keycode integer.",
            )
        val pressed = client.pressKey(keyCode)
        // Without the agent keyboard, Enter still works: the focused field's own action key.
        if (pressed is KeyboardApiClient.Result.Err && keyCode == KeyEvent.KEYCODE_ENTER) {
            val focused = me.rerere.rikkahub.service.RikkaAccessibilityService.instance
                ?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            imeEnterOnFocused(focused)?.let { return@Tool it }
        }
        handle(pressed) { ok { put("key_code", keyCode) } }
    },
)

/**
 * Enter without the agent keyboard: the focused field's own IME action (Search, Go, Send, Done)
 * through accessibility, which works with any keyboard (Android 11+). Null when it cannot be
 * pressed this way: older Android, no focused editable field, or a password field.
 */
internal fun imeEnterOnFocused(focused: AccessibilityNodeInfo?): List<UIMessagePart>? {
    val field = focused?.takeIf { it.isEditable && !it.isPassword } ?: return null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val done = field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return listOf(UIMessagePart.Text(buildJsonObject {
            put("ok", done)
            put("key_code", KeyEvent.KEYCODE_ENTER)
            put("via", "accessibility_ime_enter")
        }.withEffect(
            if (done) me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED else me.rerere.rikkahub.data.ai.tools.ToolEffect.FAILED,
        ).toString()))
    }
    return null
}

fun keyboardDeleteTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_delete",
    description = "Delete a number of characters before the cursor in the focused field via " +
        "the agent-keyboard IME. Example: keyboard_delete(count=3).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("count", buildJsonObject {
                    put("type", "integer")
                    put("description", "How many characters before the cursor to delete (>= 1).")
                })
            },
            required = listOf("count"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        termuxEditorRefusal(client)?.let { return@Tool it }
        val count = args.jsonObject["count"]?.jsonPrimitive?.intOrNull
            ?: return@Tool errEnvelope(
                "missing_count", "count is required and must be an integer",
                "Provide a positive integer count.",
            )
        if (count < 1) return@Tool errEnvelope(
            "invalid_count", "count must be >= 1",
            "Provide a positive integer count.",
        )
        // A delete needs TWO observations to be verifiable: the field length
        // before, and after. One read cannot tell a successful delete from an ignored one, so both
        // are taken here (each may be null on fields that hide their buffer).
        val before = (client.getCurrentText() as? KeyboardApiClient.Result.Ok)?.value?.length
        handle(client.deleteChars(count)) {
            val after = (client.getCurrentText() as? KeyboardApiClient.Result.Ok)?.value?.length
            val effect = when {
                before == null || after == null -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
                // Deleting at the start of a field removes fewer than requested; the length must
                // still have gone DOWN and by no more than the requested count.
                after < before && before - after <= count ->
                    me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                else -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
            }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", true)
                put("deleted", count)
                if (before != null && after != null) put("observed_removed", before - after)
            }.withEffect(effect).toString()))
        }
    },
)

fun keyboardClearTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_clear",
    description = "Clear all text from the currently focused text field via the " +
        "agent-keyboard IME. Example: keyboard_clear().",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    needsApproval = { true },
    execute = {
        termuxEditorRefusal(client)?.let { return@Tool it }
        handle(client.clearField()) {
            // Readback: the IME can read the focused field, so confirm the
            // text is actually empty. A field that does not expose its buffer (terminals, some
            // custom views) is UNKNOWN rather than a claimed success.
            val after = (client.getCurrentText() as? KeyboardApiClient.Result.Ok)?.value
            listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", true)
                put("cleared", after == "")
            }.withEffect(
                when (after) {
                    "" -> me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                    null -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
                    else -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
                },
            ).toString()))
        }
    },
)

fun keyboardEditorInfoTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_editor_info",
    parallelSafe = true,
    description = "Get metadata about the currently focused editor via the agent-keyboard " +
        "IME: owning package, field hint, input type, whether it is a password / multi-line " +
        "field, and the current selection range. Read-only. Use this to decide whether " +
        "typing is safe before calling keyboard_type. Example: keyboard_editor_info().",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    execute = {
        handle(client.getEditorInfo()) { info ->
            if (info == null) {
                failureEnvelope(KeyboardApiClient.Failure.OPERATION_FAILED)
            } else {
                ok {
                    put("package_name", info.packageName ?: "")
                    put("field_hint", info.fieldHint ?: "")
                    put("input_type", info.inputType)
                    put("ime_options", info.imeOptions)
                    put("is_password", info.isPassword)
                    put("is_multi_line", info.isMultiLine)
                    put("selection_start", info.selectionStart)
                    put("selection_end", info.selectionEnd)
                }
            }
        }
    },
)

fun keyboardSetCursorTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_set_cursor",
    description = "Move the cursor in the focused text field to a character position via the " +
        "agent-keyboard IME. Example: keyboard_set_cursor(pos=0) moves to the start.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("pos", buildJsonObject {
                    put("type", "integer")
                    put("description", "Character offset to place the cursor at (>= 0).")
                })
            },
            required = listOf("pos"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val pos = args.jsonObject["pos"]?.jsonPrimitive?.intOrNull
            ?: return@Tool errEnvelope(
                "missing_pos", "pos is required and must be an integer",
                "Provide a non-negative integer position.",
            )
        if (pos < 0) return@Tool errEnvelope(
            "invalid_pos", "pos must be >= 0",
            "Provide a non-negative integer position.",
        )
        handle(client.setCursorPosition(pos)) {
            // Readback: the editor info exposes the selection, and a cursor
            // move leaves an empty selection AT the requested offset. Verified only when the field
            // reports exactly that; a clamped position or a hidden buffer is DISPATCHED/UNKNOWN.
            val info = (client.getEditorInfo() as? KeyboardApiClient.Result.Ok)?.value
            val effect = when {
                info == null -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
                info.selectionStart == pos && info.selectionEnd == pos ->
                    me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                else -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
            }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", true)
                put("cursor", pos)
                if (info != null) put("observed_selection_start", info.selectionStart)
            }.withEffect(effect).toString()))
        }
    },
)

fun keyboardSelectRangeTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_select_range",
    description = "Select a character range in the focused text field via the agent-keyboard " +
        "IME. Example: keyboard_select_range(start=0, end=5) selects the first 5 characters.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("start", buildJsonObject {
                    put("type", "integer")
                    put("description", "Start character offset of the selection (>= 0).")
                })
                put("end", buildJsonObject {
                    put("type", "integer")
                    put("description", "End character offset of the selection (>= 0).")
                })
            },
            required = listOf("start", "end"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val params = args.jsonObject
        val start = params["start"]?.jsonPrimitive?.intOrNull
            ?: return@Tool errEnvelope(
                "missing_start", "start is required and must be an integer",
                "Provide non-negative integer start and end offsets.",
            )
        val end = params["end"]?.jsonPrimitive?.intOrNull
            ?: return@Tool errEnvelope(
                "missing_end", "end is required and must be an integer",
                "Provide non-negative integer start and end offsets.",
            )
        if (start < 0 || end < 0) return@Tool errEnvelope(
            "invalid_range", "start and end must both be >= 0",
            "Provide non-negative integer start and end offsets.",
        )
        handle(client.selectRange(start, end)) {
            // The selection is directly readable: the selected substring must
            // be the field text between start and end. Clamped ends are legitimate, so compare
            // against what the field actually contains rather than claiming the request verbatim.
            val field = (client.getCurrentText() as? KeyboardApiClient.Result.Ok)?.value
            val selected = (client.getSelectedText() as? KeyboardApiClient.Result.Ok)?.value
            val expected = field?.let { text ->
                val s = start.coerceIn(0, text.length)
                val e = end.coerceIn(s, text.length)
                text.substring(s, e)
            }
            val effect = when {
                field == null || selected == null ->
                    me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
                selected == expected -> me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                else -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
            }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", true)
                put("selection_start", start)
                put("selection_end", end)
                if (selected != null) put("selected_length", selected.length)
            }.withEffect(effect).toString()))
        }
    },
)
