package me.rerere.rikkahub.data.ai.tools

/**
 * What the caller ASKED to see happen.
 *
 * Actuation tools (tap, click_node, set_text, swipe, launch_app) can all be asked to verify their
 * own effect: the accessibility envelope already computes a before/after tree hash
 * (`ScreenState.kt:210`, `screen_changed`) that had zero consumers, and the foreground package is
 * readable on demand. Until now the model could only hope a tap landed; it had no way to say what
 * "landed" meant.
 *
 * Each field is optional and independent. An expectation that was requested and cannot be observed is
 * UNVERIFIABLE, never silently satisfied - the whole point is to stop guessing.
 */
data class ToolExpect(
    /** The app that must be in the foreground after the action. */
    val packageName: String? = null,
    /** Text that must appear on screen after the action. */
    val textPresent: String? = null,
    /** The screen tree must differ from the one captured before the action. */
    val screenChanged: Boolean? = null,
) {
    val isEmpty: Boolean
        get() = packageName == null && textPresent == null && screenChanged == null

    companion object {
        val NONE = ToolExpect()
    }
}

/** Result of evaluating a [ToolExpect] against what was actually observed. */
enum class ExpectVerdict {
    /** Every requested expectation was observed to hold. */
    SATISFIED,

    /** At least one requested expectation was observed NOT to hold. Outranks [UNVERIFIABLE]. */
    VIOLATED,

    /** Nothing was violated, but at least one requested expectation could not be observed. */
    UNVERIFIABLE,
}

/**
 * Evaluates [expect] against observations. Pure, so the precedence rules are unit-testable without a
 * device.
 *
 * Precedence is deliberate: a VIOLATED observation is final even when another expectation could not
 * be checked - a known failure is stronger evidence than an unknown. Otherwise, any unchecked
 * expectation downgrades a would-be SATISFIED to UNVERIFIABLE.
 */
fun evaluateExpect(
    expect: ToolExpect,
    observedPackage: String? = null,
    observedScreenText: String? = null,
    observedScreenChanged: Boolean? = null,
): ExpectVerdict {
    if (expect.isEmpty) return ExpectVerdict.SATISFIED

    var unverifiable = false

    expect.packageName?.let { wanted ->
        val actual = observedPackage
        if (actual == null) unverifiable = true
        else if (actual != wanted) return ExpectVerdict.VIOLATED
    }

    expect.textPresent?.let { wanted ->
        val actual = observedScreenText
        if (actual == null) unverifiable = true
        else if (!actual.contains(wanted, ignoreCase = true)) return ExpectVerdict.VIOLATED
    }

    expect.screenChanged?.let { wanted ->
        val actual = observedScreenChanged
        if (actual == null) unverifiable = true
        else if (actual != wanted) return ExpectVerdict.VIOLATED
    }

    return if (unverifiable) ExpectVerdict.UNVERIFIABLE else ExpectVerdict.SATISFIED
}

/**
 * Parse the optional `expect` object a caller may pass to an actuation tool.
 *
 * Unknown/invalid fields are dropped rather than failing the call: an unparsable expectation must
 * degrade to "no expectation", never to a silent claim that something was checked.
 */
fun parseExpect(obj: kotlinx.serialization.json.JsonObject?): ToolExpect {
    if (obj == null) return ToolExpect.NONE
    fun str(key: String): String? =
        (obj[key] as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    val pkg = str("package")
    val text = str("text_present")
    val changed = (obj["screen_changed"] as? kotlinx.serialization.json.JsonPrimitive)
        ?.takeIf { it.isString.not() }?.content?.toBooleanStrictOrNull()
    return ToolExpect(packageName = pkg, textPresent = text, screenChanged = changed)
}

/**
 * P2 - the "expect" parameter as the actuation tools declare it. Tap already read it but no schema
 * offered it, so the model never sent one; now tap, long_press, click_node, set_text and swipe say so.
 */
internal fun expectSchema(): kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.buildJsonObject {
    put("type", kotlinx.serialization.json.JsonPrimitive("object"))
    put(
        "description",
        kotlinx.serialization.json.JsonPrimitive(
            "Optional: what must be true after the action. The result says expect_verdict satisfied / violated / " +
                "unverifiable, so you know the action worked without a screenshot.",
        ),
    )
    put(
        "properties",
        kotlinx.serialization.json.buildJsonObject {
            put("package", kotlinx.serialization.json.buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("string"))
                put("description", kotlinx.serialization.json.JsonPrimitive("App that must be in front afterwards"))
            })
            put("text_present", kotlinx.serialization.json.buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("string"))
                put("description", kotlinx.serialization.json.JsonPrimitive("Text that must be on screen afterwards"))
            })
            put("screen_changed", kotlinx.serialization.json.buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("boolean"))
            })
        },
    )
}

/** The expectation in a tool call's input, or [ToolExpect.NONE]. */
internal fun expectOf(input: kotlinx.serialization.json.JsonElement): ToolExpect =
    parseExpect((input as? kotlinx.serialization.json.JsonObject)?.get("expect") as? kotlinx.serialization.json.JsonObject)
