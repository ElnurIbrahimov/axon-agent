package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull

/**
 * 工具调用的渲染上下文, 预解析好工具入参与输出, 避免各渲染器重复解析
 */
data class ToolUIContext(
    val tool: UIMessagePart.Tool,
    /** 工具入参 ([UIMessagePart.Tool.input] 的 JSON 解析结果) */
    val arguments: JsonElement,
    /** 输出文本部件解析出的 JSON, 工具未执行时为 null */
    val content: JsonElement?,
    /** 该工具调用是否在生成中 */
    val loading: Boolean,
    /**
     * The chat-level citation handler, when this step renders inside a
     * message. Preview sheets (deep-research report) pass it into their markdown so
     * citation chips are tappable there too.
     */
    val onClickCitation: ((String) -> Unit)? = null,
)

/**
 * 单个工具的 UI 渲染器
 *
 * 在 [ToolUIRegistry] 注册后, 聊天消息中对应的工具调用将使用该渲染器展示;
 * 未注册的工具 fallback 到接口的默认实现 (通用标题/图标 + JSON 详情)
 */
interface ToolUIRenderer {
    /** 渲染器对应的工具名 */
    val toolName: String

    /** 折叠步骤的图标 */
    fun icon(context: ToolUIContext): ImageVector = HugeIcons.Tools

    /** 折叠步骤的标题 */
    @Composable
    fun title(context: ToolUIContext): String = humanToolName(context.tool.toolName)

    /** The step's title while the call runs: what it is doing now ("Searching the web"). */
    @Composable
    fun runningTitle(context: ToolUIContext): String =
        RUNNING_TOOL_NAMES[context.tool.toolName] ?: title(context)

    /**
     * The approval card's title, shown before the call runs, so it must not read as done. Null
     * means this renderer has no wording of its own and the card asks "Run <tool>?". A renderer
     * whose [title] is past tense overrides this.
     */
    @Composable
    fun approvalTitle(context: ToolUIContext): String? = title(context)

    /** The approval card's line under this renderer's own [approvalTitle]; null shows the tool's name. */
    fun approvalDetail(context: ToolUIContext): String? = null

    /** What the call will do, shown in full on the approval card under its title. */
    @Composable
    fun ApprovalBody(context: ToolUIContext) {
    }

    /** 步骤展开时是否显示内联摘要 */
    fun hasSummary(context: ToolUIContext): Boolean = false

    /** 步骤展开时的内联摘要 */
    @Composable
    fun Summary(context: ToolUIContext) {
    }

    /** 点击步骤后的详情, 渲染在 BottomSheet 内 */
    @Composable
    fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        DefaultToolPreview(context = context)
    }
}

/** 未注册工具使用的默认渲染器, 除审批标题外全部行为来自 [ToolUIRenderer] 的默认实现 */
private object DefaultToolUIRenderer : ToolUIRenderer {
    override val toolName: String get() = ""

    @Composable
    override fun approvalTitle(context: ToolUIContext): String? = null
}

/**
 * 工具 UI 渲染器注册表, 为新工具定制渲染时在 [renderers] 中注册即可
 */
object ToolUIRegistry {
    private val renderers: Map<String, ToolUIRenderer> = listOf(
        ContextCompactionToolUI,
        MemoryToolUI,
        SearchWebToolUI,
        ScrapeWebToolUI,
        DeepResearchToolUI,
        GetTimeInfoToolUI,
        UpdatePlanToolUI,
        ClipboardToolUI,
        TextToSpeechToolUI,
        GetScreenTimeToolUI,
        CalendarQueryToolUI,
        CalendarCreateToolUI,
        UseSkillToolUI,
        RecentChatsToolUI,
        ConversationSearchToolUI,
        EditFileToolUI,
        ReadFileToolUI,
        WriteFileToolUI,
        WorkspaceShellToolUI("workspace_shell"),
        WorkspaceShellToolUI("workspace_run_background"),
        RunJsToolUI,
        EvalJsToolUI,
        CreateCalendarEventToolUI,
        CreateContactToolUI,
        SendSmsIntentToolUI,
        SendEmailIntentToolUI,
        OpenWifiSettingsToolUI,
        ShowLocationOnMapToolUI,
        TermuxRunCommandToolUI,
        TermuxWriteFileToolUI,
        TermuxEditFileToolUI,
        TermuxSessionStartToolUI,
        TermuxSessionSendToolUI,
        TermuxReadFileToolUI,
        ShizukuExecToolUI,
        SshExecToolUI,
        SshExecSavedToolUI,
        SubAgentDispatchToolUI,
    ).associateBy { it.toolName }

    /** 查找工具对应的渲染器, 未注册时返回默认渲染器 */
    fun resolve(toolName: String): ToolUIRenderer = renderers[toolName] ?: DefaultToolUIRenderer
}

internal fun JsonElement?.getStringContent(key: String): String? =
    this?.jsonObjectOrNull?.get(key)?.jsonPrimitiveOrNull?.contentOrNull

/**
 * 默认工具详情: 入参与输出的 JSON 高亮展示
 *
 * @param headerActions 标题栏右侧的附加操作区
 */
@Composable
fun DefaultToolPreview(
    context: ToolUIContext,
    headerActions: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxHeight(0.8f)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.chat_message_tool_call_title),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center
            )
            headerActions?.invoke()
        }
        FormItem(
            label = {
                Text(stringResource(R.string.chat_message_tool_call_label, context.tool.toolName))
            }
        ) {
            HighlightCodeBlock(
                code = JsonInstantPretty.encodeToString(context.arguments),
                language = "json",
                style = TextStyle(fontSize = 10.sp, lineHeight = 12.sp)
            )
        }
        if (context.tool.output.isNotEmpty()) {
            FormItem(
                label = {
                    Text(stringResource(R.string.chat_message_tool_call_result))
                }
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    context.tool.output.fastForEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> HighlightCodeBlock(
                                code = runCatching {
                                    JsonInstantPretty.encodeToString(
                                        JsonInstant.parseToJsonElement(part.text)
                                    )
                                }.getOrElse { part.text },
                                language = "json",
                                style = TextStyle(fontSize = 10.sp, lineHeight = 12.sp)
                            )

                            is UIMessagePart.Image -> ZoomableAsyncImage(
                                model = part.url,
                                contentDescription = null,
                                modifier = Modifier.fillMaxWidth(),
                            )

                            else -> {}
                        }
                    }
                }
            }
        }
    }
}

/** What the common tools are doing while they run (the finished title stays [humanToolName]). */
private val RUNNING_TOOL_NAMES = mapOf(
    "web_fetch" to "Reading a web page",
    "web_extract" to "Reading a web page",
    "scrape_web" to "Reading a web page",
    "memory_search" to "Searching memory",
    "conversation_search" to "Searching chats",
)

private val TOOL_NAME_OVERRIDES = mapOf(
    "search_web" to "Web search",
    "web_fetch" to "Read a web page",
    "web_extract" to "Read a web page",
    "scrape_web" to "Read a web page",
    "read_window_tree" to "Read the screen",
    "take_screenshot" to "Screenshot",
    "launch_app" to "Open an app",
    "open_url" to "Open a link",
    "tap" to "Tap",
    "long_press" to "Long press",
    "set_text" to "Type text",
    "type_text" to "Type text",
    "swipe" to "Swipe",
    "scroll" to "Scroll",
    "press_key" to "Press a key",
    "go_back" to "Go back",
    "go_home" to "Go home",
    "memory_tool" to "Memory",
    "memory_search" to "Search memory",
    "conversation_search" to "Search chats",
    "recent_chats" to "Recent chats",
    "use_skill" to "Use a skill",
    "skill_get_content" to "Read a skill",
    "tool_search" to "Find a tool",
    "schedule_job" to "Schedule a job",
    "list_jobs" to "List jobs",
    "trigger_job_now" to "Run a job now",
    "telegram_send_message" to "Telegram message",
    "send_sms" to "Send SMS",
    "termux_run_command" to "Termux command",
    "workspace_shell" to "Shell",
    "ssh_exec" to "SSH command",
    "run_js" to "Run JavaScript",
    "subagent_dispatch" to "Start a sub-agent",
    "deep_research" to "Deep research",
    "get_battery_status" to "Battery status",
    "get_location" to "Location",
)

/**
 * A readable name for a tool row: a short override for the common tools, else the snake_case
 * name as a sentence ("get_wifi_info" -> "Get wifi info"). MCP tools drop their server prefix.
 */
internal fun humanToolName(name: String): String {
    TOOL_NAME_OVERRIDES[name]?.let { return it }
    val bare = if (name.startsWith("mcp__")) name.substringAfterLast("__") else name
    val words = bare.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").replace('_', ' ').replace('-', ' ').trim().lowercase()
    return words.replaceFirstChar { it.titlecase() }.ifBlank { name }
}

/**
 * A model id as its maker writes it: "deepseek-v4.1-flash" -> "DeepSeek V4.1 Flash",
 * "claude-opus-4-5" -> "Claude Opus 4.5", "gpt-4o-mini" -> "GPT-4o mini". A vendor path
 * ("anthropic/claude-sonnet-4.5") drops its prefix; OpenAI's o-series keeps its own spelling.
 */
internal fun prettyModelName(id: String): String {
    val bare = id.trim().substringAfterLast('/').replace(':', ' ').trim()
    val tokens = bare.split('-', '_', ' ').filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return id.trim()
    if (O_SERIES.matches(tokens.first().lowercase())) return tokens.joinToString("-") { it.lowercase() }
    // Two lone digits in a row are a version written with a dash: "4-5" is 4.5.
    val merged = mutableListOf<String>()
    for (token in tokens) {
        val last = merged.lastOrNull()
        if (last != null && last.length == 1 && last[0].isDigit() && token.length == 1 && token[0].isDigit()) {
            merged[merged.lastIndex] = "$last.$token"
        } else {
            merged += token
        }
    }
    val brand = merged.first().lowercase()
    val joinedBrand = HYPHEN_BRANDS[brand]
    return if (joinedBrand != null && merged.size > 1) {
        // "GPT-5", "GLM-4.6": the brand and its version are one word.
        val rest = merged.drop(2).map { modelWord(it, keepLower = brand == "gpt" && it.lowercase() in GPT_LOWER_WORDS) }
        (listOf(joinedBrand + "-" + merged[1].lowercase()) + rest).joinToString(" ")
    } else {
        merged.joinToString(" ") { modelWord(it, keepLower = false) }
    }
}

/**
 * The name to show for a model: its own name when someone chose one, else the readable id. A
 * name typed onto the id the add-model form filled in ("deepseek-flashFlash") reads as the id
 * made readable, plus whatever was added that it does not already say.
 */
internal fun prettyModelName(displayName: String, modelId: String): String {
    val name = displayName.trim()
    val id = modelId.trim()
    if (name.isEmpty() || name.equals(id, ignoreCase = true)) return prettyModelName(id).ifEmpty { name }
    if (id.isNotEmpty() && name.startsWith(id)) {
        val added = name.removePrefix(id).trim().trimStart('-', '_', '·', ' ')
        val pretty = prettyModelName(id)
        return if (added.isEmpty() || pretty.contains(added, ignoreCase = true)) pretty else "$pretty $added"
    }
    return name
}

private fun modelWord(token: String, keepLower: Boolean): String {
    val lower = token.lowercase()
    MODEL_WORDS[lower]?.let { return it }
    return when {
        // Already cased by its maker ("Qwen2.5", "72B").
        token.any { it.isUpperCase() } -> token.replaceFirstChar { it.uppercaseChar() }
        // Sizes: 70b -> 70B, 128k -> 128K, 8x7b -> 8x7B.
        MODEL_SIZE.matches(lower) -> lower.dropLast(1) + lower.last().uppercaseChar()
        // A letter and a version: v3 -> V3, r1 -> R1, k2 -> K2, a22b -> A22B.
        LETTER_VERSION.matches(lower) -> lower.uppercase()
        lower.first().isDigit() -> lower
        keepLower -> lower
        else -> lower.replaceFirstChar { it.uppercaseChar() }
    }
}

private val O_SERIES = Regex("""o\d+""")
private val MODEL_SIZE = Regex("""(\d+x)?\d+(\.\d+)?[bkmt]""")
private val LETTER_VERSION = Regex("""[a-z]\d+(\.\d+)*[a-z]?""")
private val HYPHEN_BRANDS = mapOf("gpt" to "GPT", "glm" to "GLM")
private val GPT_LOWER_WORDS = setOf("mini", "nano")
private val MODEL_WORDS = mapOf(
    "deepseek" to "DeepSeek",
    "openai" to "OpenAI",
    "chatgpt" to "ChatGPT",
    "qwq" to "QwQ",
    "minimax" to "MiniMax",
    "mimo" to "MiMo",
    "ernie" to "ERNIE",
    "gpt" to "GPT",
    "glm" to "GLM",
    "vl" to "VL",
    "tts" to "TTS",
    "ocr" to "OCR",
)
