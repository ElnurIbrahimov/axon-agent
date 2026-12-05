package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import me.rerere.rikkahub.data.ai.tools.withEffect
import me.rerere.rikkahub.data.documents.DocEngineException
import me.rerere.rikkahub.data.documents.DocFormat
import me.rerere.rikkahub.data.documents.DocImages
import me.rerere.rikkahub.data.documents.DocOutput
import me.rerere.rikkahub.data.documents.DocumentRenderer
import me.rerere.rikkahub.data.documents.SavedDocument
import java.io.IOException
import java.time.ZoneId
import java.util.Base64

const val MAKE_DOCUMENT_TOOL = "make_document"
const val MAKE_SLIDES_TOOL = "make_slides"
const val MAKE_SPREADSHEET_TOOL = "make_spreadsheet"

/** The tools whose result is a made file ({path, uri, mime, bytes}): chips and Telegram use this. */
val DOCUMENT_MAKER_TOOLS: Set<String> = setOf(MAKE_DOCUMENT_TOOL, MAKE_SLIDES_TOOL, MAKE_SPREADSHEET_TOOL)

/**
 * What a maker answers: [text] for the model, or [saved] (the result object) with the bytes the
 * engine made ([writtenBytes]) and the size the kept file has when read back ([readBackBytes]),
 * from which the tool's effect verdict is drawn.
 */
class MadeResult(
    val text: String,
    val saved: JsonObject? = null,
    val writtenBytes: Long? = null,
    val readBackBytes: Long? = null,
)

/** Files the three makers may save in one local day, all together. */
const val DOC_MAKERS_DAILY_CAP = 30

/**
 * How many files the makers and render_chart's save_png made today; kept on the phone, no
 * database. A file is reserved before the engine runs (check and take are one step, so parallel
 * calls cannot overshoot) and given back when nothing was made.
 */
interface DocMakerQuota {
    fun usedToday(nowMs: Long = System.currentTimeMillis()): Int

    /** Takes one of today's [DOC_MAKERS_DAILY_CAP] files; false when none is left. */
    fun tryReserve(nowMs: Long = System.currentTimeMillis()): Boolean

    /** Gives back a reserved file that was not made (the engine or the save failed). */
    fun release(nowMs: Long = System.currentTimeMillis())
}

class PrefsDocMakerQuota(private val prefs: SharedPreferences) : DocMakerQuota {
    constructor(context: Context) : this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    private fun today(nowMs: Long) = java.time.Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()

    private fun countOn(day: Long) = if (prefs.getLong("day", -1) == day) prefs.getInt("count", 0) else 0

    override fun usedToday(nowMs: Long): Int = synchronized(LOCK) { countOn(today(nowMs)) }

    override fun tryReserve(nowMs: Long): Boolean = synchronized(LOCK) {
        val day = today(nowMs)
        val count = countOn(day)
        if (count >= DOC_MAKERS_DAILY_CAP) {
            false
        } else {
            prefs.edit { putLong("day", day).putInt("count", count + 1) }
            true
        }
    }

    override fun release(nowMs: Long): Unit = synchronized(LOCK) {
        val day = today(nowMs)
        val count = countOn(day)
        if (count > 0) prefs.edit { putLong("day", day).putInt("count", count - 1) }
    }

    /** One more file counted today. */
    fun record(nowMs: Long = System.currentTimeMillis()): Unit = synchronized(LOCK) {
        val day = today(nowMs)
        prefs.edit { putLong("day", day).putInt("count", countOn(day) + 1) }
    }

    companion object {
        private const val PREFS_NAME = "document_makers"

        /** One lock for every instance over the same counter. */
        private val LOCK = Any()

        @Volatile
        private var shared: PrefsDocMakerQuota? = null

        /** The one quota the makers and the chart saver share. */
        fun shared(context: Context): PrefsDocMakerQuota =
            shared ?: synchronized(LOCK) { shared ?: PrefsDocMakerQuota(context.applicationContext).also { shared = it } }
    }
}

/**
 * make_document, make_slides and make_spreadsheet: real PDF, Word, PowerPoint and Excel files made
 * offline by the document engine and saved as NEW files in Documents/Axon (never overwriting).
 * The model gives content only; Kotlin picks the name, folder and extension and checks every
 * picture against this chat's files and the Axon folders.
 */
class DocumentMakers(
    private val context: Context,
    private val renderer: DocumentRenderer,
    /** The file:// URLs this conversation holds (attachments, made pictures). */
    private val chatFileUrls: suspend (conversationId: String?) -> Collection<String>,
    private val save: (rawName: String?, format: DocFormat, bytes: ByteArray) -> SavedDocument = { name, format, bytes ->
        DocOutput.save(context, name, format, bytes)
    },
    private val quota: DocMakerQuota = PrefsDocMakerQuota.shared(context),
    private val roots: () -> List<String> = DocImages::sharedRoots,
    /** The size of the kept file read back after the write (MediaStore row or file); null if unreadable. */
    private val readBack: (SavedDocument) -> Long? = { saved -> DocOutput.readBackSize(context, saved) },
) {
    fun tools(invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext): List<Tool> = listOf(
        makeDocumentTool(invocation),
        makeSlidesTool(invocation),
        makeSpreadsheetTool(invocation),
    )

    fun makeDocumentTool(invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext): Tool = Tool(
        name = "make_document",
        description = """
            Make a real PDF or Word (.docx) file from Markdown and save it on the phone in Documents/Axon
            (a new file, never replacing one). Markdown may use headings, lists, tables, links, bold and
            italics, code, math (${'$'}...${'$'} and ${'$'}${'$'}...${'$'}${'$'}), ```mermaid diagrams, ```chart blocks holding
            a render_chart JSON spec (line, bar, stacked_bar, pie, scatter), and pictures ![alt](path)
            from this chat's files, Documents/Axon or Pictures/Axon (not web addresses). theme: clean
            (default), classic (serif) or compact. Returns {path, uri, mime, bytes}; the chat shows the
            file with Open and Share. Say the file name in your reply.
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("format", enumSchema(listOf("pdf", "docx"), "pdf or docx"))
                    put("file_name", stringSchema("File name without folder; the extension is set by the format"))
                    put("markdown", stringSchema("The whole document in Markdown"))
                    put("theme", enumSchema(DOCUMENT_THEMES, "clean (default), classic or compact"))
                },
                required = listOf("format", "file_name", "markdown"),
            )
        },
        execute = { input ->
            val made = makeDocument(input.jsonObject, invocation)
            // The kept file is read back after the write: VERIFIED only when it holds every byte
            // written, otherwise UNKNOWN. A refusal or failure carries no effect.
            val effect = me.rerere.rikkahub.data.ai.tools.readbackEffect(made.readBackBytes, made.writtenBytes)
                .takeIf { it == me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED } ?: me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
            listOf(UIMessagePart.Text(made.saved?.withEffect(effect)?.toString() ?: made.text))
        },
    )

    fun makeSlidesTool(invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext): Tool = Tool(
        name = "make_slides",
        description = """
            Make a real PowerPoint (.pptx) deck and save it on the phone in Documents/Axon (a new file).
            Each slide: title, bullets (a bullet starting with two spaces is a sub-point), notes (speaker
            notes), image (a path from this chat's files, Documents/Axon or Pictures/Axon), chart (a
            render_chart spec: line, bar, stacked_bar, pie or scatter; drawn as an editable chart) and
            layout: title, content (default) or section. The first slide defaults to title. theme: light
            (default), dark or bold. Returns {path, uri, mime, bytes, slides}.
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("file_name", stringSchema("File name without folder"))
                    put("theme", enumSchema(SLIDE_THEMES, "light (default), dark or bold"))
                    put("slides", buildJsonObject {
                        put("type", "array")
                        put("description", "1 to $MAX_SLIDES slides")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("title", stringSchema("Slide title"))
                                put("bullets", buildJsonObject {
                                    put("type", "array")
                                    put("items", buildJsonObject { put("type", "string") })
                                })
                                put("notes", stringSchema("Speaker notes"))
                                put("image", stringSchema("Path of a picture on the phone"))
                                put("chart", buildJsonObject {
                                    put("type", "object")
                                    put("description", "A render_chart spec: type, title, x_label, y_label, categories, series")
                                })
                                put("layout", enumSchema(listOf("title", "content", "section"), "title, content or section"))
                            })
                        })
                    })
                },
                required = listOf("file_name", "slides"),
            )
        },
        execute = { input ->
            val made = makeSlides(input.jsonObject, invocation)
            // The kept file is read back after the write: VERIFIED only when it holds every byte
            // written, otherwise UNKNOWN. A refusal or failure carries no effect.
            val effect = me.rerere.rikkahub.data.ai.tools.readbackEffect(made.readBackBytes, made.writtenBytes)
                .takeIf { it == me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED } ?: me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
            listOf(UIMessagePart.Text(made.saved?.withEffect(effect)?.toString() ?: made.text))
        },
    )

    fun makeSpreadsheetTool(invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext): Tool = Tool(
        name = "make_spreadsheet",
        description = """
            Make a real Excel (.xlsx) workbook and save it on the phone in Documents/Axon (a new file).
            Each sheet: name, columns [{header, width, format}] and rows (arrays of cells: text, numbers,
            true/false, null, or a formula object {"formula": "SUM(B2:B9)"}; a text starting with = stays
            text; formulas that fetch, run or link out such as WEBSERVICE, IMPORTXML, HYPERLINK are
            refused). format: text,
            number, integer, currency, percent (0.15 shows 15%), date or datetime (ISO text such as
            2026-03-15), or an Excel format code. The header row is bold, filtered and frozen unless
            freeze_header is false. Returns {path, uri, mime, bytes, sheets}.
        """.trimIndent().replace("\n", " "),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("file_name", stringSchema("File name without folder"))
                    put("sheets", buildJsonObject {
                        put("type", "array")
                        put("description", "1 to $MAX_SHEETS sheets")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("name", stringSchema("Sheet name (31 characters at most)"))
                                put("columns", buildJsonObject {
                                    put("type", "array")
                                    put("items", buildJsonObject {
                                        put("type", "object")
                                        put("properties", buildJsonObject {
                                            put("header", stringSchema("Column header"))
                                            put("width", buildJsonObject { put("type", "number") })
                                            put("format", stringSchema("text, number, integer, currency, percent, date, datetime or an Excel format code"))
                                        })
                                    })
                                })
                                put("rows", buildJsonObject {
                                    put("type", "array")
                                    put("description", "Each row is a list of cells: text, number, true/false, null, or {\"formula\": \"SUM(B2:B9)\"} (a text starting with = stays text)")
                                    put("items", buildJsonObject {
                                        put("type", "array")
                                        put("description", "One row: a cell per column, left to right")
                                        put("items", cellSchema())
                                    })
                                })
                                put("freeze_header", buildJsonObject { put("type", "boolean") })
                            })
                        })
                    })
                },
                required = listOf("file_name", "sheets"),
            )
        },
        execute = { input ->
            val made = makeSpreadsheet(input.jsonObject, invocation)
            // The kept file is read back after the write: VERIFIED only when it holds every byte
            // written, otherwise UNKNOWN. A refusal or failure carries no effect.
            val effect = me.rerere.rikkahub.data.ai.tools.readbackEffect(made.readBackBytes, made.writtenBytes)
                .takeIf { it == me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED } ?: me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
            listOf(UIMessagePart.Text(made.saved?.withEffect(effect)?.toString() ?: made.text))
        },
    )

    // ---------- the three makers ----------

    internal suspend fun makeDocument(args: JsonObject, invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext): MadeResult {
        notPresent(invocation)?.let { return it }
        val conversationId = invocation.callerConversationId
        val format = when (args.string("format")?.lowercase()) {
            "pdf" -> DocFormat.PDF
            "docx", "word" -> DocFormat.DOCX
            else -> return error("invalid_arguments", "format must be pdf or docx")
        }
        val markdown = args.string("markdown")
        if (markdown.isNullOrBlank()) return error("invalid_arguments", "markdown is empty")
        if (markdown.length > MAX_MARKDOWN_CHARS) return error("invalid_arguments", "markdown is longer than $MAX_MARKDOWN_CHARS characters")
        // Each ```chart or ```mermaid block is a canvas in the engine's renderer; hundreds exhaust it.
        val diagrams = DIAGRAM_FENCE.findAll(markdown).count()
        if (diagrams > MAX_DIAGRAMS) return error("too_many_diagrams", "at most $MAX_DIAGRAMS chart and mermaid blocks in one document ($diagrams given)")
        val theme = args.string("theme")?.lowercase() ?: "clean"
        if (theme !in DOCUMENT_THEMES) return error("invalid_arguments", "theme must be one of ${DOCUMENT_THEMES.joinToString()}")
        val warnings = mutableListOf<String>()
        val images = resolveImages(markdownImageSources(markdown), conversationId, warnings)
        val spec = buildJsonObject {
            put("kind", format.extension)
            put("title", DocOutput.sanitizeBaseName(args.string("file_name"), format))
            put("markdown", markdown)
            put("theme", theme)
            put("images", images)
        }
        return render(format, args.string("file_name"), spec, warnings)
    }

    internal suspend fun makeSlides(args: JsonObject, invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext): MadeResult {
        notPresent(invocation)?.let { return it }
        val conversationId = invocation.callerConversationId
        val slides = (args["slides"] as? JsonArray)?.map { it as? JsonObject ?: return error("invalid_arguments", "each slide must be an object") }
            ?: return error("invalid_arguments", "slides must be a list")
        if (slides.isEmpty() || slides.size > MAX_SLIDES) return error("invalid_arguments", "give 1 to $MAX_SLIDES slides")
        val theme = args.string("theme")?.lowercase() ?: "light"
        if (theme !in SLIDE_THEMES) return error("invalid_arguments", "theme must be one of ${SLIDE_THEMES.joinToString()}")
        val warnings = mutableListOf<String>()
        val clean = buildJsonArray {
            slides.forEachIndexed { i, slide ->
                val n = i + 1
                val bullets = when (val raw = slide["bullets"]) {
                    null, is JsonNull -> emptyList()
                    is JsonArray -> raw.map { (it as? JsonPrimitive)?.contentOrNull ?: return error("invalid_arguments", "slide $n: bullets must be text") }
                    else -> return error("invalid_arguments", "slide $n: bullets must be a list")
                }
                if (bullets.size > MAX_BULLETS) return error("invalid_arguments", "slide $n: at most $MAX_BULLETS bullets")
                if (bullets.any { it.length > MAX_BULLET_CHARS }) return error("invalid_arguments", "slide $n: a bullet is longer than $MAX_BULLET_CHARS characters")
                val layout = slide.string("layout")?.lowercase()
                if (layout != null && layout !in setOf("title", "content", "section")) return error("invalid_arguments", "slide $n: layout must be title, content or section")
                val chart = slide["chart"]?.takeIf { it !is JsonNull }
                if (chart != null) {
                    when (val parsed = parseChart(chart)) {
                        is ChartParse.Invalid -> return error("invalid_arguments", "slide $n chart: ${parsed.reason}")
                        is ChartParse.Ok -> Unit
                    }
                }
                add(buildJsonObject {
                    put("title", (slide.string("title") ?: "").take(MAX_BULLET_CHARS))
                    put("bullets", buildJsonArray { bullets.forEach { add(JsonPrimitive(it)) } })
                    slide.string("notes")?.let { put("notes", it.take(MAX_NOTES_CHARS)) }
                    slide.string("image")?.let { put("image", it) }
                    chart?.let { put("chart", it) }
                    layout?.let { put("layout", it) }
                })
            }
        }
        val sources = slides.mapNotNull { it.string("image") }
        val images = resolveImages(sources, conversationId, warnings)
        val spec = buildJsonObject {
            put("kind", "pptx")
            put("title", DocOutput.sanitizeBaseName(args.string("file_name"), DocFormat.PPTX))
            put("theme", theme)
            put("slides", clean)
            put("images", images)
        }
        return render(DocFormat.PPTX, args.string("file_name"), spec, warnings) { put("slides", slides.size) }
    }

    internal suspend fun makeSpreadsheet(args: JsonObject, invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext): MadeResult {
        notPresent(invocation)?.let { return it }
        val sheets = (args["sheets"] as? JsonArray)?.map { it as? JsonObject ?: return error("invalid_arguments", "each sheet must be an object") }
            ?: return error("invalid_arguments", "sheets must be a list")
        if (sheets.isEmpty() || sheets.size > MAX_SHEETS) return error("invalid_arguments", "give 1 to $MAX_SHEETS sheets")
        var cells = 0
        val clean = buildJsonArray {
            sheets.forEachIndexed { i, sheet ->
                val label = sheet.string("name") ?: "sheet ${i + 1}"
                val columns = (sheet["columns"] as? JsonArray)?.map { it as? JsonObject ?: return error("invalid_arguments", "$label: each column must be an object") }
                    ?: return error("invalid_arguments", "$label: columns must be a list")
                if (columns.isEmpty() || columns.size > MAX_COLUMNS) return error("invalid_arguments", "$label: give 1 to $MAX_COLUMNS columns")
                val rows = (sheet["rows"] as? JsonArray) ?: JsonArray(emptyList())
                if (rows.size > MAX_ROWS) return error("invalid_arguments", "$label: at most $MAX_ROWS rows")
                val cleanRows = buildJsonArray {
                    rows.forEachIndexed { r, row ->
                        val values = row as? JsonArray ?: return error("invalid_arguments", "$label row ${r + 1}: a row must be a list of cells")
                        if (values.size > columns.size) return error("invalid_arguments", "$label row ${r + 1}: ${values.size} cells for ${columns.size} columns")
                        add(buildJsonArray {
                            for (v in values) {
                                if (v is JsonObject) {
                                    // A formula comes only as {"formula": "..."}; a text starting with "=" stays text.
                                    val formula = (v["formula"] as? JsonPrimitive)?.takeIf { it.isString && v.size == 1 }?.content?.trim()?.removePrefix("=")
                                    if (formula.isNullOrBlank() || formula.length > MAX_FORMULA_CHARS) {
                                        return error("invalid_arguments", "$label row ${r + 1}: a formula cell is {\"formula\": \"SUM(B2:B9)\"}")
                                    }
                                    if (UNSAFE_FORMULA.containsMatchIn(formula)) {
                                        return error("formula_refused", "$label row ${r + 1}: formulas that reach the network, run programs or link out are not written (WEBSERVICE, IMPORT…, IMAGE, FILTERXML, RTD, HYPERLINK, CALL, REGISTER, |)")
                                    }
                                    add(buildJsonObject { put("formula", formula) })
                                    continue
                                }
                                if (v !is JsonPrimitive && v !is JsonNull) return error("invalid_arguments", "$label row ${r + 1}: a cell must be text, a number, true/false, null or a formula object")
                                if (v is JsonPrimitive && v.isString && v.content.length > MAX_CELL_CHARS) return error("invalid_arguments", "$label row ${r + 1}: a cell is longer than $MAX_CELL_CHARS characters")
                                // JsonNull is a JsonPrimitive too: an empty cell is fine, not a bad number.
                                if (v is JsonPrimitive && v !is JsonNull && !v.isString && v.booleanOrNull == null && v.doubleOrNull?.isFinite() != true) {
                                    return error("invalid_arguments", "$label row ${r + 1}: a number must be finite")
                                }
                                add(v)
                            }
                        })
                        cells += values.size
                    }
                }
                if (cells > MAX_CELLS) return error("invalid_arguments", "at most $MAX_CELLS cells in a workbook")
                add(buildJsonObject {
                    put("name", label)
                    put("columns", buildJsonArray {
                        columns.forEach { c ->
                            add(buildJsonObject {
                                put("header", (c.string("header") ?: "").take(MAX_CELL_CHARS))
                                (c["width"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it in 2.0..120.0 }?.let { put("width", it) }
                                c.string("format")?.take(40)?.let { put("format", it) }
                            })
                        }
                    })
                    put("rows", cleanRows)
                    (sheet["freeze_header"] as? JsonPrimitive)?.booleanOrNull?.let { put("freeze_header", it) }
                })
            }
        }
        val spec = buildJsonObject {
            put("kind", "xlsx")
            put("title", DocOutput.sanitizeBaseName(args.string("file_name"), DocFormat.XLSX))
            put("sheets", clean)
        }
        return render(DocFormat.XLSX, args.string("file_name"), spec, mutableListOf()) { put("sheets", sheets.size) }
    }

    // ---------- shared ----------

    /**
     * The refusal for a turn he is not present for, before anything is read, drawn, counted or saved:
     * the same rule as My servers, web_fetch writes, keys and personal reads (isInteractiveCaller).
     * The makers ask nothing in his own chats, so a Telegram group, another person's chat, a room
     * bridged to others or a turn the app wrote must not fill Documents/Axon or spend his 30 a day.
     */
    private fun notPresent(invocation: me.rerere.rikkahub.data.ai.tools.ToolInvocationContext): MadeResult? =
        if (me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(invocation)) {
            null
        } else {
            error("not_present", "Only the owner can make files, in the app or in their own Telegram chat.")
        }

    private suspend fun render(
        format: DocFormat,
        rawName: String?,
        spec: JsonObject,
        warnings: List<String>,
        extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
    ): MadeResult {
        if (!quota.tryReserve()) {
            return error("daily_cap", "$DOC_MAKERS_DAILY_CAP documents were already made today; the limit resets at midnight")
        }
        var made = false
        var written = 0L
        val saved = try {
            val bytes = try {
                renderer.render(format, spec.toString(), spec["title"]?.jsonPrimitive?.contentOrNull.orEmpty())
            } catch (e: DocEngineException) {
                return error(e.code, e.message ?: "the document engine failed")
            }
            written = bytes.size.toLong()
            try {
                save(rawName, format, bytes).also { made = true }
            } catch (e: IOException) {
                android.util.Log.w("DocumentMakers", "saving the document failed", e)
                return error("save_failed", "the file could not be saved in ${DocOutput.RELATIVE_DIR}: ${e.message ?: e.javaClass.simpleName}")
            }
        } finally {
            if (!made) quota.release()
        }
        val result = buildJsonObject {
            put("path", saved.path)
            put("uri", saved.uri)
            put("mime", saved.mime)
            put("bytes", saved.bytes)
            put("file_name", java.io.File(saved.path).name)
            extra()
            if (warnings.isNotEmpty()) put("warnings", buildJsonArray { warnings.forEach { add(JsonPrimitive(it)) } })
        }
        return MadeResult(result.toString(), result, written, readBack(saved))
    }

    /** Allowed pictures as {source: {mime, b64}}; refused ones become warnings (shown as [alt] in the file). */
    private suspend fun resolveImages(sources: List<String>, conversationId: String?, warnings: MutableList<String>): JsonObject {
        val distinct = sources.distinct()
        if (distinct.isEmpty()) return JsonObject(emptyMap())
        val chat = DocImages.chatFileSet(chatFileUrls(conversationId))
        val roots = roots()
        var total = 0L
        return buildJsonObject {
            for ((n, src) in distinct.withIndex()) {
                if (n >= DocImages.MAX_IMAGES) {
                    warnings += "only the first ${DocImages.MAX_IMAGES} pictures are used"
                    break
                }
                if (src.startsWith("http://") || src.startsWith("https://")) {
                    warnings += "$src: web pictures are not downloaded; save it to Pictures/Axon first"
                    continue
                }
                when (val r = DocImages.resolve(src, chat, roots)) {
                    is DocImages.Resolution.Refused -> warnings += "$src: ${r.reason}"
                    is DocImages.Resolution.Allowed -> {
                        if (total + r.bytes.size > DocImages.MAX_TOTAL_BYTES) {
                            warnings += "$src: pictures over ${DocImages.MAX_TOTAL_BYTES / 1024 / 1024} MB in all are left out"
                            continue
                        }
                        total += r.bytes.size
                        put(src, buildJsonObject {
                            put("mime", r.mime)
                            put("b64", Base64.getEncoder().encodeToString(r.bytes))
                        })
                    }
                }
            }
        }
    }

    private fun error(code: String, detail: String) = MadeResult(
        buildJsonObject {
            put("error", code)
            put("detail", detail)
        }.toString(),
    )

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    companion object {
        val DOCUMENT_THEMES = listOf("clean", "classic", "compact")
        val SLIDE_THEMES = listOf("light", "dark", "bold")
        const val MAX_MARKDOWN_CHARS = 400_000
        const val MAX_SLIDES = 60
        const val MAX_BULLETS = 12
        const val MAX_BULLET_CHARS = 500
        const val MAX_NOTES_CHARS = 4_000
        const val MAX_SHEETS = 20
        const val MAX_COLUMNS = 50
        const val MAX_ROWS = 10_000
        const val MAX_CELLS = 200_000
        const val MAX_CELL_CHARS = 32_767
        const val MAX_FORMULA_CHARS = 8_192
        const val MAX_DIAGRAMS = 40

        /**
         * An opening chart / mermaid fence line in any form markdown-it accepts: three or more
         * backticks or tildes, indented, or inside quotes and list items. A fast first pass; the
         * engine counts again where it renders the fences.
         */
        private val DIAGRAM_FENCE = Regex("(?m)^[ \\t]*(?:(?:>|[-+*]|\\d{1,9}[.)])[ \\t]*)*(?:`{3,}|~{3,})[ \\t]*(?:chart|mermaid)\\b")

        /**
         * Formulas that fetch (WEBSERVICE, IMPORTXML/IMPORTDATA/…, IMAGE, FILTERXML over a fetch),
         * reach a server (RTD), link out (HYPERLINK), call code (CALL, REGISTER) or DDE (`|`): text
         * from outside (an email subject, a scraped cell) must never become one in his workbook.
         */
        private val UNSAFE_FORMULA = Regex("(?i)\\b(WEBSERVICE|IMPORT\\w*|IMAGE|FILTERXML|RTD|HYPERLINK|CALL|REGISTER)\\b|\\|")

        private val IMAGE_REF = Regex("!\\[[^\\]]*\\]\\(\\s*<?([^)\\s>]+)>?")

        /** The picture sources a Markdown text names (`![alt](src)`), in order. */
        fun markdownImageSources(markdown: String): List<String> = IMAGE_REF.findAll(markdown).map { it.groupValues[1] }.toList()

        private fun stringSchema(description: String) = buildJsonObject {
            put("type", "string")
            put("description", description)
        }

        private fun enumSchema(values: List<String>, description: String) = buildJsonObject {
            put("type", "string")
            put("enum", JsonArray(values.map { JsonPrimitive(it) }))
            put("description", description)
        }

        /**
         * One spreadsheet cell, exactly what makeSpreadsheet accepts: text, a number, true/false,
         * null (nullable), or a formula object {"formula": "SUM(B2:B9)"} (its only key).
         */
        internal fun cellSchema() = buildJsonObject {
            put("anyOf", buildJsonArray {
                add(buildJsonObject { put("type", "string") })
                add(buildJsonObject { put("type", "number") })
                add(buildJsonObject { put("type", "boolean") })
                add(buildJsonObject {
                    put("type", "object")
                    put("properties", buildJsonObject { put("formula", stringSchema("An Excel formula without or with its leading =, e.g. SUM(B2:B9)")) })
                    put("required", buildJsonArray { add(JsonPrimitive("formula")) })
                })
            })
            put("nullable", true)
            put("description", "Text (a text starting with = stays text), a number, true/false, null, or {\"formula\": \"SUM(B2:B9)\"}")
        }
    }
}
