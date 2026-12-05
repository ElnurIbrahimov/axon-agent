package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

const val RENDER_CHART_TOOL = "render_chart"
internal const val CHART_MAX_SERIES = 6
internal const val CHART_MAX_POINTS = 1000
internal const val CHART_MAX_PIE_SLICES = 24
internal val CHART_TYPES = listOf("line", "bar", "stacked_bar", "pie", "scatter")

@Serializable
data class ChartSeries(
    val name: String = "",
    val values: List<Double> = emptyList(),
    /** Scatter charts (and line charts without categories): each point's x value. */
    val x: List<Double>? = null,
)

@Serializable
data class ChartSpec(
    val type: String = "line",
    val title: String = "",
    @SerialName("x_label") val xLabel: String = "",
    @SerialName("y_label") val yLabel: String = "",
    val categories: List<String> = emptyList(),
    val series: List<ChartSeries> = emptyList(),
)

sealed interface ChartParse {
    data class Ok(val spec: ChartSpec) : ChartParse
    data class Invalid(val reason: String) : ChartParse
}

private val chartJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

/** The chart in the tool's arguments, or the plain reason it cannot be drawn. */
fun parseChart(arguments: JsonElement): ChartParse {
    val spec = runCatching { chartJson.decodeFromJsonElement(ChartSpec.serializer(), arguments) }.getOrElse {
        return ChartParse.Invalid("The chart arguments do not match the expected shape: every value must be a number.")
    }
    return validateChart(spec)?.let { ChartParse.Invalid(it) } ?: ChartParse.Ok(spec)
}

fun parseChart(input: String): ChartParse {
    val element = runCatching { chartJson.parseToJsonElement(input) }.getOrElse {
        return ChartParse.Invalid("The chart arguments are not valid JSON.")
    }
    return parseChart(element)
}

/** Null when [spec] can be drawn; otherwise what is wrong, in words the model can act on. */
internal fun validateChart(spec: ChartSpec): String? {
    if (spec.type !in CHART_TYPES) return "type must be line, bar, stacked_bar, pie or scatter."
    if (spec.series.isEmpty()) return "Give at least one series with values."
    if (spec.type == "pie") {
        val slices = spec.series.first().values
        return when {
            spec.series.size != 1 -> "A pie chart takes one series (one value per slice)."
            slices.any { !it.isFinite() } -> "Every value in the pie must be a finite number."
            spec.categories.size != slices.size ->
                "A pie chart needs one category per slice: ${slices.size} values for ${spec.categories.size} categories."
            slices.size > CHART_MAX_PIE_SLICES -> "At most $CHART_MAX_PIE_SLICES slices in a pie."
            slices.any { it < 0 } -> "A pie cannot show a negative value."
            slices.sum() <= 0.0 -> "A pie needs at least one value above zero."
            else -> null
        }
    }
    if (spec.series.size > CHART_MAX_SERIES) return "At most $CHART_MAX_SERIES series per chart."
    if (spec.series.sumOf { it.values.size } > CHART_MAX_POINTS) return "At most 1,000 points per chart."
    spec.series.forEachIndexed { i, s ->
        val label = s.name.ifBlank { "series ${i + 1}" }
        if (s.values.isEmpty()) return "$label has no values."
        if (s.values.any { !it.isFinite() } || s.x.orEmpty().any { !it.isFinite() }) {
            return "Every value in $label must be a finite number."
        }
        when {
            spec.type == "scatter" && s.x?.size != s.values.size ->
                return "A scatter chart needs x for every point: $label has ${s.values.size} values and ${s.x?.size ?: 0} x."
            (spec.type == "bar" || spec.type == "stacked_bar") && s.values.size != spec.categories.size ->
                return "A bar chart needs one category per value: $label has ${s.values.size} values for ${spec.categories.size} categories."
            spec.type == "line" && spec.categories.isNotEmpty() && s.values.size != spec.categories.size ->
                return "$label has ${s.values.size} values for ${spec.categories.size} categories."
            spec.type == "line" && s.x != null && s.x.size != s.values.size ->
                return "$label has ${s.values.size} values and ${s.x.size} x."
        }
    }
    return null
}

private fun Double.plain(): String =
    if (this == kotlin.math.floor(this) && kotlin.math.abs(this) < 1e15) toLong().toString() else toString()

/** The label of point [i] of [series]: its category, its x, or its position. */
internal fun ChartSpec.pointLabel(series: ChartSeries, i: Int): String =
    categories.getOrNull(i) ?: series.x?.getOrNull(i)?.plain() ?: (i + 1).toString()

/** What a screen reader says for the chart: its kind, title, axes and numbers (capped). */
fun chartSummary(spec: ChartSpec, maxPoints: Int = 60): String = buildString {
    append(spec.type.replaceFirstChar { it.uppercase() }).append(" chart")
    if (spec.title.isNotBlank()) append(": ").append(spec.title)
    append(". ")
    if (spec.xLabel.isNotBlank()) append("X: ").append(spec.xLabel).append(". ")
    if (spec.yLabel.isNotBlank()) append("Y: ").append(spec.yLabel).append(". ")
    spec.series.forEachIndexed { i, s ->
        append(s.name.ifBlank { "Series ${i + 1}" }).append(": ")
        append(s.values.take(maxPoints).mapIndexed { p, v -> "${spec.pointLabel(s, p)} ${v.plain()}" }.joinToString(", "))
        if (s.values.size > maxPoints) append(", and ${s.values.size - maxPoints} more")
        append(". ")
    }
}.trim()

/** The chart's numbers as a Markdown table, for exports. */
fun chartMarkdownTable(spec: ChartSpec): String = buildString {
    if (spec.title.isNotBlank()) appendLine("**${spec.title}**").appendLine()
    if (spec.type == "scatter") {
        appendLine("| Series | ${spec.xLabel.ifBlank { "x" }} | ${spec.yLabel.ifBlank { "y" }} |")
        appendLine("|---|---|---|")
        spec.series.forEachIndexed { i, s ->
            s.values.forEachIndexed { p, v ->
                appendLine("| ${s.name.ifBlank { "Series ${i + 1}" }} | ${spec.pointLabel(s, p)} | ${v.plain()} |")
            }
        }
    } else {
        val names = spec.series.mapIndexed { i, s -> s.name.ifBlank { "Series ${i + 1}" } }
        appendLine("| ${spec.xLabel} | ${names.joinToString(" | ")} |")
        appendLine("|" + "---|".repeat(names.size + 1))
        val rows = spec.series.maxOf { it.values.size }
        for (p in 0 until rows) {
            val label = spec.pointLabel(spec.series.first(), p)
            appendLine("| $label | ${spec.series.joinToString(" | ") { s -> s.values.getOrNull(p)?.plain() ?: "" }} |")
        }
    }
}

/**
 * Draws a chart in the chat from numbers the model gives. Nothing leaves the phone. With
 * `save_png` (and a [saver]) the same chart is also drawn by the document engine and saved as a
 * PNG in Pictures/Axon or Documents/Axon.
 */
fun renderChartTool(
    saver: ChartPngSaver? = null,
    invocationContext: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext = me.rerere.rikkahub.data.ai.tools.ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = RENDER_CHART_TOOL,
    description = "Draw a chart (graph, plot) in the chat: line, bar, stacked_bar, pie or scatter. Use it when numbers are " +
        "easier to see than to read: a trend over time, a comparison, a share of a whole. The user sees the " +
        "chart under your message; say in a sentence what it shows. Up to $CHART_MAX_SERIES series and " +
        "1,000 points in total. Bar and stacked_bar charts need categories (one per value); a pie takes one " +
        "series and one category per slice; scatter charts need x for every point; line charts take " +
        "categories, x, or neither (points in order). save_png also saves the chart as a picture: a file " +
        "name (saved in Pictures/Axon) or a full path in Pictures/Axon or Documents/Axon.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("type", buildJsonObject {
                    put("type", "string")
                    put("enum", kotlinx.serialization.json.JsonArray(CHART_TYPES.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                })
                put("title", buildJsonObject { put("type", "string") })
                put("x_label", buildJsonObject { put("type", "string") })
                put("y_label", buildJsonObject { put("type", "string") })
                put("categories", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Labels along the x axis, one per value (bar, stacked_bar, line), or the pie's slice names")
                })
                put("series", buildJsonObject {
                    put("type", "array")
                    put("description", "1 to $CHART_MAX_SERIES series (a pie takes one)")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("name", buildJsonObject { put("type", "string") })
                            put("values", buildJsonObject {
                                put("type", "array")
                                put("items", buildJsonObject { put("type", "number") })
                            })
                            put("x", buildJsonObject {
                                put("type", "array")
                                put("items", buildJsonObject { put("type", "number") })
                                put("description", "x of each point (scatter; optional for line)")
                            })
                        })
                        put("required", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("values"))))
                    })
                })
                put("save_png", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional: also save the chart as a PNG (a file name, or a path in Pictures/Axon or Documents/Axon)")
                })
            },
            required = listOf("type", "series"),
        )
    },
    execute = { input ->
        val payload = when (val parsed = parseChart(input)) {
            is ChartParse.Invalid -> buildJsonObject {
                put("error", "invalid_chart")
                put("detail", parsed.reason)
            }
            is ChartParse.Ok -> {
                val savePng = (input as? kotlinx.serialization.json.JsonObject)?.get("save_png")
                    ?.let { it as? kotlinx.serialization.json.JsonPrimitive }?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                val saved = savePng?.let { path ->
                    saver?.save(input, path, invocationContext)
                        ?: buildJsonObject {
                            put("save_error", "save_png_refused")
                            put("save_detail", "saving charts is not available here")
                        }
                }
                buildJsonObject {
                    put("shown", true)
                    put("points", parsed.spec.series.sumOf { it.values.size })
                    saved?.forEach { (key, value) -> put(key, value) }
                }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

/**
 * Saves a chart as a PNG drawn by the document engine (Chart.js; BitmapComposer needs a live
 * Activity). Only in a turn he is present for (isInteractiveCaller: the app, or his own private
 * Telegram chat; refused `not_present` otherwise), only into Pictures/Axon
 * or Documents/Axon (a bare name goes to Pictures/Axon), never over a file, within the document
 * makers' 30 files a day.
 */
class ChartPngSaver(
    private val renderer: me.rerere.rikkahub.data.documents.DocumentRenderer,
    private val quota: DocMakerQuota,
    /** Canonical folder -> its MediaStore relative path ("Pictures/Axon"). */
    private val roots: () -> Map<String, String>,
    private val save: (relativeDir: String, rawName: String, bytes: ByteArray) -> me.rerere.rikkahub.data.documents.SavedDocument,
) {
    /** The `saved` object, or `save_error`/`save_detail`; the chart is shown in the chat either way. */
    suspend fun save(
        chart: kotlinx.serialization.json.JsonElement,
        rawPath: String,
        invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext,
    ): kotlinx.serialization.json.JsonObject {
        fun refused(detail: String) = buildJsonObject {
            put("save_error", "save_png_refused")
            put("save_detail", detail)
        }
        // Presence, the one rule My servers, web_fetch writes, keys and personal reads use: his in-app
        // chat or his own private Telegram chat. Not a group or another person's chat (an "owner
        // channel" only for approvals), not a turn the app wrote, not a run with no context.
        if (!me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(invocation)) {
            return buildJsonObject {
                put("save_error", "not_present")
                put("save_detail", "Only the owner can save charts, in the app or in their own Telegram chat.")
            }
        }
        val path = rawPath.trim().removePrefix("file://")
        val target: Pair<String, String> = if (!path.contains('/') && !path.contains('\\')) {
            DEFAULT_CHART_DIR to path
        } else {
            if (!java.io.File(path).isAbsolute) return refused("give a file name or a full path in Pictures/Axon or Documents/Axon")
            PathSafetyGuard.check(path)?.let { return refused(it.detail) }
            val canonical = try {
                PathSafetyGuard.canonicalize(path)
            } catch (_: java.io.IOException) {
                return refused("the path could not be resolved")
            }
            val parent = canonical.substringBeforeLast('/')
            val dir = roots()[parent] ?: return refused("charts are saved only in Pictures/Axon or Documents/Axon")
            dir to canonical.substringAfterLast('/')
        }
        // Reserved before drawing (check and take in one step), given back if nothing is saved.
        if (!quota.tryReserve()) return refused("$DOC_MAKERS_DAILY_CAP files were already made today")
        val spec = buildJsonObject {
            put("kind", "chart_png")
            put("chart", chart)
            put("images", kotlinx.serialization.json.JsonObject(emptyMap()))
        }
        var made = false
        val saved = try {
            val bytes = try {
                renderer.render(me.rerere.rikkahub.data.documents.DocFormat.PNG, spec.toString(), "chart")
            } catch (e: me.rerere.rikkahub.data.documents.DocEngineException) {
                return buildJsonObject {
                    put("save_error", e.code)
                    put("save_detail", e.message ?: "the chart could not be drawn")
                }
            }
            try {
                save(target.first, target.second, bytes).also { made = true }
            } catch (e: java.io.IOException) {
                android.util.Log.w("ChartPngSaver", "saving the chart failed", e)
                return buildJsonObject {
                    put("save_error", "save_failed")
                    put("save_detail", "the picture could not be saved: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        } finally {
            if (!made) quota.release()
        }
        return buildJsonObject {
            put("saved", buildJsonObject {
                put("path", saved.path)
                put("uri", saved.uri)
                put("mime", saved.mime)
                put("bytes", saved.bytes)
            })
        }
    }

    companion object {
        const val DEFAULT_CHART_DIR = "Pictures/Axon"
    }
}
