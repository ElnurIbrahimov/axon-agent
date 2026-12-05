package me.rerere.rikkahub.ui.components.message.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.research.LocalResearchProgress
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.highlight.CodeHighlightText
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ListTodo
import me.rerere.hugeicons.stroke.Clipboard
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Eraser
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.MagicWand01
import me.rerere.hugeicons.stroke.Share01
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.QuillWrite01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Calendar03
import me.rerere.hugeicons.stroke.CalendarAdd01
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.Time02
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.research.ResearchPlanPreview
import me.rerere.rikkahub.data.ai.research.ResearchRequest
import me.rerere.rikkahub.data.ai.research.planNotes
import me.rerere.rikkahub.data.db.dao.ResearchRunDao
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.ui.components.ui.FaviconRow
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.toLocalString
import org.koin.compose.koinInject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * 记忆工具: 按 action 区分标题/图标, 摘要显示记忆内容, 详情附带删除按钮
 */
object MemoryToolUI : ToolUIRenderer {
    private const val ACTION_CREATE = "create"
    private const val ACTION_EDIT = "edit"
    private const val ACTION_DELETE = "delete"

    override val toolName: String = "memory_tool"

    private fun action(context: ToolUIContext): String? =
        context.arguments.getStringContent("action")

    override fun icon(context: ToolUIContext): ImageVector = when (action(context)) {
        ACTION_DELETE -> HugeIcons.Eraser
        else -> HugeIcons.QuillWrite01
    }

    @Composable
    override fun title(context: ToolUIContext): String = when (action(context)) {
        ACTION_CREATE -> stringResource(R.string.chat_message_tool_create_memory)
        ACTION_EDIT -> stringResource(R.string.chat_message_tool_edit_memory)
        ACTION_DELETE -> stringResource(R.string.chat_message_tool_delete_memory)
        else -> stringResource(R.string.chat_message_tool_call_generic, toolName)
    }

    @Composable
    override fun runningTitle(context: ToolUIContext): String = when (action(context)) {
        ACTION_CREATE -> stringResource(R.string.chat_message_tool_create_memory_running)
        ACTION_EDIT -> stringResource(R.string.chat_message_tool_edit_memory_running)
        ACTION_DELETE -> stringResource(R.string.chat_message_tool_delete_memory_running)
        else -> title(context)
    }

    @Composable
    override fun approvalTitle(context: ToolUIContext): String? = when (action(context)) {
        ACTION_CREATE -> stringResource(R.string.tool_approval_create_memory)
        ACTION_EDIT -> stringResource(R.string.tool_approval_edit_memory)
        ACTION_DELETE -> stringResource(R.string.tool_approval_delete_memory)
        else -> null
    }

    override fun hasSummary(context: ToolUIContext): Boolean =
        action(context) in listOf(ACTION_CREATE, ACTION_EDIT) &&
            context.content.getStringContent("content") != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        context.content.getStringContent("content")?.let { memoryContent ->
            Text(
                text = memoryContent,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.shimmer(isLoading = context.loading),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val memoryRepo: MemoryRepository = koinInject()
        val scope = rememberCoroutineScope()
        val memoryId = (context.content as? JsonObject)?.get("id")?.jsonPrimitiveOrNull?.intOrNull
        // The header trash used to delete on a single tap with no confirm
        // (worst case: a mis-tap on a scrollable preview); destructive actions ask first.
        var confirmDelete by remember { mutableStateOf(false) }
        DefaultToolPreview(
            context = context,
            headerActions = if (action(context) in listOf(ACTION_CREATE, ACTION_EDIT) && memoryId != null) {
                {
                    IconButton(
                        onClick = { confirmDelete = true }
                    ) {
                        Icon(
                            imageVector = HugeIcons.Delete01,
                            contentDescription = stringResource(R.string.tool_ui_delete_memory)
                        )
                    }
                }
            } else {
                null
            },
        )
        if (confirmDelete && memoryId != null) {
            AlertDialog(
                containerColor = MaterialTheme.appSurfaces.card,
                tonalElevation = 0.dp,
                onDismissRequest = { confirmDelete = false },
                title = { Text(stringResource(R.string.tool_ui_delete_memory)) },
                text = { Text(stringResource(R.string.tool_ui_delete_memory_confirm)) },
                confirmButton = {
                    AppDangerButton(
                        onClick = {
                            confirmDelete = false
                            scope.launch {
                                memoryRepo.deleteMemory(memoryId)
                                onDismissRequest()
                            }
                        }
                    ) {
                        Text(stringResource(R.string.delete))
                    }
                },
                dismissButton = {
                    AppQuietButton(onClick = { confirmDelete = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                },
            )
        }
    }
}

/**
 * 网络搜索: 标题带查询词, 摘要显示 answer 与结果数, 详情为结果列表
 */
object SearchWebToolUI : ToolUIRenderer {
    override val toolName: String = "search_web"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Search01

    @Composable
    override fun title(context: ToolUIContext): String = stringResource(
        R.string.chat_message_tool_search_web,
        context.arguments.getStringContent("query") ?: ""
    )

    @Composable
    override fun runningTitle(context: ToolUIContext): String = stringResource(
        R.string.chat_message_tool_search_web_running,
        context.arguments.getStringContent("query") ?: ""
    )

    private fun items(context: ToolUIContext): List<JsonElement> =
        context.content?.jsonObjectOrNull?.get("items")?.jsonArray ?: emptyList()

    override fun hasSummary(context: ToolUIContext): Boolean =
        context.content.getStringContent("answer") != null || items(context).isNotEmpty()

    @Composable
    override fun Summary(context: ToolUIContext) {
        context.content.getStringContent("answer")?.let { answer ->
            Text(
                text = answer,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.shimmer(isLoading = context.loading),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val items = items(context)
        if (items.isNotEmpty()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FaviconRow(
                    urls = items.mapNotNull { it.getStringContent("url") },
                    size = 18.dp,
                )
                Text(
                    text = stringResource(R.string.chat_message_tool_search_results_count, items.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                )
            }
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val content = context.content
        if (content == null) {
            DefaultToolPreview(context = context)
            return
        }
        SearchWebPreview(arguments = context.arguments, content = content)
    }
}

/**
 * 网页抓取: 摘要显示 URL, 详情为各网页的 Markdown 内容
 */
object ScrapeWebToolUI : ToolUIRenderer {
    override val toolName: String = "scrape_web"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.GlobalSearch

    @Composable
    override fun title(context: ToolUIContext): String =
        stringResource(R.string.chat_message_tool_scrape_web)

    override fun hasSummary(context: ToolUIContext): Boolean =
        context.arguments.getStringContent("url") != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        Text(
            text = context.arguments.getStringContent("url") ?: "",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
        )
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val content = context.content
        if (content == null) {
            DefaultToolPreview(context = context)
            return
        }
        ScrapeWebPreview(content = content)
    }
}

/**
 * 获取时间信息
 */
object GetTimeInfoToolUI : ToolUIRenderer {
    override val toolName: String = "get_time_info"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Time02

    @Composable
    override fun title(context: ToolUIContext): String =
        stringResource(R.string.chat_message_tool_get_time)
}

/**
 * 剪贴板: 按 action 区分读/写标题
 */
object ClipboardToolUI : ToolUIRenderer {
    private const val ACTION_READ = "read"
    private const val ACTION_WRITE = "write"

    override val toolName: String = "clipboard_tool"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Clipboard

    @Composable
    override fun title(context: ToolUIContext): String =
        when (context.arguments.getStringContent("action")) {
            ACTION_READ -> stringResource(R.string.chat_message_tool_clipboard_read)
            ACTION_WRITE -> stringResource(R.string.chat_message_tool_clipboard_write)
            else -> stringResource(R.string.chat_message_tool_call_generic, toolName)
        }

    @Composable
    override fun approvalTitle(context: ToolUIContext): String? =
        when (context.arguments.getStringContent("action")) {
            ACTION_READ, ACTION_WRITE -> title(context)
            else -> null
        }
}

/**
 * 文本转语音: 摘要显示朗读文本与重播按钮
 */
object TextToSpeechToolUI : ToolUIRenderer {
    override val toolName: String = "text_to_speech"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.VolumeHigh

    @Composable
    override fun title(context: ToolUIContext): String {
        val preview = context.arguments.getStringContent("text")?.let { text ->
            if (text.length > 24) text.take(24) + "…" else text
        } ?: ""
        return stringResource(R.string.tool_ui_speaking, preview)
    }

    @Composable
    override fun approvalTitle(context: ToolUIContext): String? = stringResource(R.string.tool_approval_read_aloud)

    override fun approvalDetail(context: ToolUIContext): String? =
        context.arguments.getStringContent("text")?.replace('\n', ' ')?.takeIf { it.isNotBlank() }

    override fun hasSummary(context: ToolUIContext): Boolean =
        context.arguments.getStringContent("text") != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val eventBus: AppEventBus = koinInject()
        val scope = rememberCoroutineScope()
        val text = context.arguments.getStringContent("text") ?: ""
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            FilledTonalIconButton(
                onClick = { scope.launch { eventBus.emit(AppEvent.Speak(text)) } },
                modifier = Modifier.size(28.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Refresh01,
                    contentDescription = stringResource(R.string.tool_ui_replay),
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

/**
 * 技能调用: 标题显示技能名与路径
 */
object UseSkillToolUI : ToolUIRenderer {
    override val toolName: String = "use_skill"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.MagicWand01

    @Composable
    override fun title(context: ToolUIContext): String {
        val skillName = context.arguments.getStringContent("name") ?: ""
        val path = context.arguments.getStringContent("path")
        return if (path != null) "Skill: $skillName / $path" else "Skill: $skillName"
    }
}

/**
 * 最近聊天: 标题固定, 摘要列出最近对话的标题
 */
object RecentChatsToolUI : ToolUIRenderer {
    override val toolName: String = "recent_chats"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Message02

    @Composable
    override fun title(context: ToolUIContext): String =
        stringResource(R.string.chat_message_tool_recent_chats)

    private fun chats(context: ToolUIContext): List<JsonElement> =
        (context.content as? JsonArray) ?: emptyList()

    override fun hasSummary(context: ToolUIContext): Boolean = chats(context).isNotEmpty()

    @Composable
    override fun Summary(context: ToolUIContext) {
        val titles = chats(context).mapNotNull { it.getStringContent("title") }
        if (titles.isEmpty()) return
        Text(
            text = titles.joinToString(", "),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.shimmer(isLoading = context.loading),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 对话历史搜索: 标题带查询词, 摘要显示命中数
 */
object ConversationSearchToolUI : ToolUIRenderer {
    override val toolName: String = "conversation_search"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Search01

    @Composable
    override fun title(context: ToolUIContext): String = stringResource(
        R.string.chat_message_tool_conversation_search,
        context.arguments.getStringContent("query") ?: ""
    )

    private fun results(context: ToolUIContext): List<JsonElement> =
        (context.content as? JsonArray) ?: emptyList()

    override fun hasSummary(context: ToolUIContext): Boolean = results(context).isNotEmpty()

    @Composable
    override fun Summary(context: ToolUIContext) {
        val results = results(context)
        if (results.isEmpty()) return
        Text(
            text = stringResource(R.string.chat_message_tool_search_results_count, results.size),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
        )
    }
}

/**
 * 屏幕使用时间: 摘要显示总时长与用时最多的应用, 详情为按时长排序的应用列表 (带占比条);
 * 无权限时回退到默认 JSON 详情
 */
object GetScreenTimeToolUI : ToolUIRenderer {
    private const val SUMMARY_MAX_APPS = 3

    override val toolName: String = "get_screen_time"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.SmartPhone01

    @Composable
    override fun title(context: ToolUIContext): String =
        stringResource(R.string.chat_message_tool_screen_time)

    private fun apps(context: ToolUIContext): List<JsonElement> =
        context.content?.jsonObjectOrNull?.get("apps")?.let { it as? JsonArray } ?: emptyList()

    private fun isNoPermission(context: ToolUIContext): Boolean =
        context.content.getStringContent("error") == "NO_PERMISSION"

    override fun hasSummary(context: ToolUIContext): Boolean =
        isNoPermission(context) || apps(context).isNotEmpty()

    @Composable
    override fun Summary(context: ToolUIContext) {
        if (isNoPermission(context)) {
            Text(
                text = stringResource(R.string.assistant_page_local_tools_screen_time_permission_required),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
            return
        }
        val apps = apps(context)
        if (apps.isEmpty()) return
        val totalMinutes = context.content?.jsonObjectOrNull?.get("total_minutes")
            ?.jsonPrimitiveOrNull?.longOrNull ?: 0
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.shimmer(isLoading = context.loading),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.tool_ui_screen_time_total),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = formatMinutes(totalMinutes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            apps.take(SUMMARY_MAX_APPS).forEach { app ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = app.getStringContent("app_name")
                            ?: app.getStringContent("package") ?: "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = formatMinutes(app.appMinutes()),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                    )
                }
            }
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val apps = apps(context)
        if (apps.isEmpty()) {
            DefaultToolPreview(context = context)
            return
        }
        ScreenTimePreview(content = context.content!!, apps = apps)
    }
}

object CalendarQueryToolUI : ToolUIRenderer {
    override val toolName: String = "calendar_query"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Calendar03

    @Composable
    override fun title(context: ToolUIContext): String =
        stringResource(R.string.chat_message_tool_calendar_query)

    private fun events(context: ToolUIContext): List<JsonElement> =
        context.content?.jsonObjectOrNull?.get("events")?.let { it as? JsonArray } ?: emptyList()

    override fun hasSummary(context: ToolUIContext): Boolean = events(context).isNotEmpty()

    @Composable
    override fun Summary(context: ToolUIContext) {
        val events = events(context)
        if (events.isEmpty()) return
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.shimmer(isLoading = context.loading),
        ) {
            Text(
                text = stringResource(R.string.chat_message_tool_search_results_count, events.size),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
            )
            events.take(3).forEach { event ->
                val title = event.getStringContent("title") ?: return@forEach
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

object CalendarCreateToolUI : ToolUIRenderer {
    override val toolName: String = "calendar_create"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.CalendarAdd01

    @Composable
    override fun title(context: ToolUIContext): String {
        val eventTitle = context.arguments.getStringContent("title") ?: ""
        return stringResource(R.string.chat_message_tool_calendar_create, eventTitle)
    }
}

@Composable
private fun ScreenTimePreview(content: JsonElement, apps: List<JsonElement>) {
    val totalMinutes = content.jsonObjectOrNull?.get("total_minutes")
        ?.jsonPrimitiveOrNull?.longOrNull ?: 0
    val maxAppMs = apps.maxOfOrNull { it.appMs() }?.takeIf { it > 0 } ?: 1L
    LazyColumn(
        modifier = Modifier
            .fillMaxHeight(0.8f)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.tool_ui_screen_time_total),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = formatMinutes(totalMinutes),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                val begin = content.getStringContent("start")
                val finish = content.getStringContent("end")
                if (begin != null && finish != null) {
                    Text(
                        text = "${formatRangeTime(begin)} → ${formatRangeTime(finish)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    )
                }
            }
        }
        items(apps) { app ->
            val name = app.getStringContent("app_name")
                ?: app.getStringContent("package") ?: return@items
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = formatMinutes(app.appMinutes()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    )
                }
                LinearProgressIndicator(
                    progress = { (app.appMs().toFloat() / maxAppMs).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** 读取单个应用条目的前台时长 (毫秒) */
private fun JsonElement.appMs(): Long =
    jsonObjectOrNull?.get("total_ms")?.jsonPrimitiveOrNull?.longOrNull ?: 0

/** 读取单个应用条目的前台时长 (分钟) */
private fun JsonElement.appMinutes(): Long =
    jsonObjectOrNull?.get("total_minutes")?.jsonPrimitiveOrNull?.longOrNull ?: (appMs() / 60000)

private val SCREEN_TIME_RANGE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm")

/**
 * 将工具返回的 ISO 时间字符串格式化为 "MM-dd HH:mm", 解析失败时原样返回.
 *
 * 工具用 ZonedDateTime.toString() 输出, 区域 ID 时会带 "[Asia/Shanghai]" 后缀,
 * 故优先用 ZonedDateTime.parse, 再回退到 offset / 本地日期时间.
 */
private fun formatRangeTime(iso: String): String = runCatching {
    ZonedDateTime.parse(iso).format(SCREEN_TIME_RANGE_FORMATTER)
}.recoverCatching {
    OffsetDateTime.parse(iso).format(SCREEN_TIME_RANGE_FORMATTER)
}.recoverCatching {
    LocalDateTime.parse(iso).format(SCREEN_TIME_RANGE_FORMATTER)
}.getOrDefault(iso)

/** 将分钟数格式化为 "Xh Ym" / "Xh" / "Ym" */
private fun formatMinutes(minutes: Long): String {
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h > 0 && m > 0 -> "${h}h ${m}m"
        h > 0 -> "${h}h"
        else -> "${m}m"
    }
}

@Composable
private fun SearchWebPreview(
    arguments: JsonElement,
    content: JsonElement,
) {
    val context = LocalContext.current
    val items = content.jsonObject["items"]?.jsonArray ?: emptyList()
    val answer = content.getStringContent("answer")
    val query = arguments.getStringContent("query") ?: ""
    val parameters = arguments.jsonObjectOrNull?.entries?.filter { it.key != "query" }.orEmpty()
    val images = content.jsonObject["images"]?.jsonArray
        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
        ?.filter { it.isNotBlank() }
        ?: emptyList()

    LazyColumn(
        modifier = Modifier
            .fillMaxHeight(0.8f)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Text(stringResource(R.string.chat_message_tool_search_prefix, query))
        }

        if (parameters.isNotEmpty()) {
            item {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    parameters.forEach { (name, value) ->
                        val displayValue = when (value) {
                            is JsonArray -> value.joinToString(", ") {
                                it.jsonPrimitiveOrNull?.contentOrNull ?: it.toString()
                            }
                            else -> value.jsonPrimitiveOrNull?.contentOrNull ?: value.toString()
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ) {
                            Text(
                                text = "$name: $displayValue",
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
            }
        }

        if (answer != null) {
            item {
                // Flat tiles: the tool sheet is already the card colour.
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.appSurfaces.accentContainer,
                    contentColor = MaterialTheme.appSurfaces.onAccentContainer,
                ) {
                    MarkdownBlock(
                        content = answer,
                        modifier = Modifier
                            .padding(16.dp)
                            .fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        if (images.isNotEmpty()) {
            item {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(images) { imageUrl ->
                        AsyncImage(
                            model = imageUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .height(120.dp)
                                .width(160.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { context.openUrl(imageUrl) },
                        )
                    }
                }
            }
        }

        if (items.isNotEmpty()) {
            items(items) { item ->
                val url = item.getStringContent("url") ?: return@items
                val title = item.getStringContent("title") ?: return@items
                val text = item.getStringContent("text") ?: return@items
                val publishedDate = item.getStringContent("publishedDate")?.takeIf { it.isNotBlank() }
                val dateLabel = remember(publishedDate) {
                    publishedDate?.let { value ->
                        runCatching {
                            LocalDate.parse(value, DateTimeFormatter.ISO_DATE_TIME)
                        }.recoverCatching {
                            LocalDate.parse(value, DateTimeFormatter.ISO_DATE)
                        }.getOrNull()?.toLocalString(includeYear = true) ?: value
                    }
                }

                Surface(
                    onClick = { context.openUrl(url) },
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp, horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Favicon(
                            url = url,
                            modifier = Modifier.size(24.dp)
                        )
                        Column {
                            Text(text = title, maxLines = 1)
                            if (dateLabel != null) {
                                Text(
                                    text = dateLabel,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = text,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = url,
                                maxLines = 1,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                    }
                }
            }
        } else {
            item {
                CodeHighlightText(
                    code = JsonInstantPretty.encodeToString(content),
                    language = "json",
                    fontSize = 12.sp
                )
            }
        }
    }
}

@Composable
private fun ScrapeWebPreview(content: JsonElement) {
    val urls = content.jsonObject["urls"]?.jsonArray ?: emptyList()

    LazyColumn(
        modifier = Modifier
            .fillMaxHeight(0.8f)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Text(
                text = stringResource(
                    R.string.chat_message_tool_scrape_prefix,
                    urls.joinToString(", ") { it.getStringContent("url") ?: "" }
                )
            )
        }

        items(urls) { url ->
            val urlObject = url.jsonObject
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = urlObject["url"]?.jsonPrimitive?.content ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                    modifier = Modifier.fillMaxWidth()
                )
                // A flat raised tile: the tool sheet is already the card colour.
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.appSurfaces.raised,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    MarkdownBlock(
                        content = urlObject["content"]?.jsonPrimitive?.content ?: "",
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp)
                    )
                }
            }
        }
    }
}

// --- Fork tools: per-step icon + readable title ---------------------------------
// These tools are fully wired and invocable; without a renderer their chat steps
// fell through to the generic wrench icon + raw tool name. Ported from the fork's
// pre-merge getToolIcon/title branches so the steps read the same as before.

/** JS skill execution (run_js). */
object RunJsToolUI : ToolUIRenderer {
    override val toolName: String = "run_js"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.MagicWand01

    @Composable
    override fun title(context: ToolUIContext): String {
        val skillName = context.arguments.getStringContent("skill_name").orEmpty()
        return if (skillName.isNotBlank()) "JS skill: $skillName" else "JS skill"
    }

    /** SOTA round - artifact-aware preview: HTML/SVG skill results open the render sheet. */
    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val artifact = artifactOf(context)
        if (artifact != null) {
            val skillName = context.arguments.getStringContent("skill_name")?.takeIf { it.isNotBlank() }
            ArtifactPreviewSheet(
                artifact = artifact,
                onDismissRequest = onDismissRequest,
                source = skillName?.let { "run_js:$it" } ?: "run_js",
            )
        } else {
            DefaultToolPreview(context = context)
        }
    }
}

/** Raw JavaScript evaluation (eval_javascript) - results may be HTML/SVG artifacts. */
object EvalJsToolUI : ToolUIRenderer {
    override val toolName: String = "eval_javascript"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Code

    @Composable
    override fun title(context: ToolUIContext): String {
        val artifact = artifactOf(context)
        return if (artifact != null) {
            "JavaScript \u00b7 ${artifact.kind.uppercase()} artifact"
        } else {
            "JavaScript"
        }
    }

    /** SOTA round - artifact-aware preview (see [RunJsToolUI.Preview]). */
    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val artifact = artifactOf(context)
        if (artifact != null) {
            ArtifactPreviewSheet(
                artifact = artifact,
                onDismissRequest = onDismissRequest,
                source = "eval_javascript",
            )
        } else {
            DefaultToolPreview(context = context)
        }
    }
}

// System-intent tools fire a system intent the user finalises in the destination
// app. The title prefers the executed result's `summary` field (e.g. "Calendar
// event: Lunch") and falls back to an args-derived preview pre-execution.

object CreateCalendarEventToolUI : ToolUIRenderer {
    override val toolName: String = "create_calendar_event"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Clock02

    @Composable
    override fun title(context: ToolUIContext): String {
        context.content.getStringContent("summary")?.let { return it }
        val t = context.arguments.getStringContent("title").orEmpty()
        return if (t.isNotBlank()) "Calendar event: $t" else "Create calendar event"
    }
}

object CreateContactToolUI : ToolUIRenderer {
    override val toolName: String = "create_contact"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.SmartPhone01

    @Composable
    override fun title(context: ToolUIContext): String {
        context.content.getStringContent("summary")?.let { return it }
        val first = context.arguments.getStringContent("first_name").orEmpty()
        val last = context.arguments.getStringContent("last_name").orEmpty()
        val name = listOf(first, last).filter { it.isNotBlank() }.joinToString(" ")
        return if (name.isNotBlank()) "Contact: $name" else "Create contact"
    }
}

object SendSmsIntentToolUI : ToolUIRenderer {
    override val toolName: String = "send_sms_intent"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.SmartPhone01

    @Composable
    override fun title(context: ToolUIContext): String {
        context.content.getStringContent("summary")?.let { return it }
        val ph = context.arguments.getStringContent("phone_number").orEmpty()
        return if (ph.isNotBlank()) "SMS to $ph" else "Compose SMS"
    }
}

object SendEmailIntentToolUI : ToolUIRenderer {
    override val toolName: String = "send_email_intent"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Message02

    @Composable
    override fun title(context: ToolUIContext): String {
        context.content.getStringContent("summary")?.let { return it }
        val to = context.arguments.getStringContent("to").orEmpty()
        return if (to.isNotBlank()) "Email to $to" else "Compose email"
    }
}

object OpenWifiSettingsToolUI : ToolUIRenderer {
    override val toolName: String = "open_wifi_settings"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Settings03

    @Composable
    override fun title(context: ToolUIContext): String =
        context.content.getStringContent("summary") ?: "WiFi Settings"
}

object ShowLocationOnMapToolUI : ToolUIRenderer {
    override val toolName: String = "show_location_on_map"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Pin

    @Composable
    override fun title(context: ToolUIContext): String {
        context.content.getStringContent("summary")?.let { return it }
        val q = context.arguments.getStringContent("query").orEmpty()
        return if (q.isNotBlank()) "Map: $q" else "Open map"
    }
}

/**
 * Deep research (deep_research): title carries the question, the summary is
 * "N sources · status", and the detail sheet shows the cited report as markdown plus
 * the source trail (tap opens the URL). Falls back to the default JSON view before the
 * run finishes.
 */
object DeepResearchToolUI : ToolUIRenderer {
    override val toolName: String = "deep_research"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.GlobalSearch

    @Composable
    override fun title(context: ToolUIContext): String {
        val question = context.arguments.getStringContent("question").orEmpty()
        val preview = if (question.length > 48) question.take(48) + "…" else question
        return stringResource(R.string.chat_message_tool_deep_research, preview)
    }

    private fun sources(context: ToolUIContext): List<JsonElement> =
        context.content?.jsonObjectOrNull?.get("sources")?.jsonArray ?: emptyList()

    override fun hasSummary(context: ToolUIContext): Boolean =
        context.loading || context.content.getStringContent("status") != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val status = context.content.getStringContent("status")
        // Research upgrade R3.2 - a run that went to the background: the card follows its row.
        val backgroundRun = context.content.getStringContent("run_id")
            ?.takeIf { context.content.getStringContent("background") == "true" }
        if (backgroundRun != null) {
            BackgroundResearchSummary(backgroundRun)
            return
        }
        if (status == null) {
            // Live stage + ticking elapsed while the run has no result
            // yet (the deep_research part is empty until the tool returns).
            val progress = LocalResearchProgress.current
            // R9 - an inline run shows the same live card as a background one: plan, pages found
            // and read, the latest sources (no Stop: the chat's own stop ends an inline run).
            progress?.runId?.let { inlineRun ->
                BackgroundResearchSummary(inlineRun, showStop = false, inline = true)
                return
            }
            val live = progress?.let { entry ->
                val elapsed = androidx.compose.runtime.produceState(0L, entry.stage) {
                    while (true) {
                        value = (System.currentTimeMillis() - entry.startedAtMs) / 1000L
                        kotlinx.coroutines.delay(1_000L)
                    }
                }.value
                entry.stage + " \u00b7 " + elapsed + "s"
            } ?: stringResource(R.string.tool_ui_research_running)
            Text(
                text = live,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.shimmer(isLoading = context.loading),
            )
            return
        }
        val summary = stringResource(
            R.string.tool_ui_research_summary,
            sources(context).size,
            researchStatusLabel(status),
        )
        // Research upgrade R1.5 - "18/20 claims verified": supported plus narrowed, of all checked.
        val claims = context.content?.jsonObjectOrNull?.get("claims") as? JsonObject
        val checked = claims?.get("checked")?.jsonPrimitive?.intOrNull ?: 0
        val verified = (claims?.get("supported")?.jsonPrimitive?.intOrNull ?: 0) +
            (claims?.get("narrowed")?.jsonPrimitive?.intOrNull ?: 0)
        Text(
            text = if (checked > 0) {
                summary + " · " + stringResource(R.string.tool_ui_research_claims, verified, checked)
            } else {
                summary
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.shimmer(isLoading = context.loading),
        )
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val content = context.content
        val backgroundRun = content.getStringContent("run_id")
            ?.takeIf { content.getStringContent("background") == "true" }
        if (backgroundRun != null) {
            val fields = content?.jsonObjectOrNull
            BackgroundResearchPreview(
                question = context.arguments.getStringContent("question").orEmpty(),
                runId = backgroundRun,
                plan = fields?.get("plan")?.let {
                    runCatching { JsonInstant.decodeFromJsonElement(ResearchPlanPreview.serializer(), it) }.getOrNull()
                },
                request = fields?.get("request")?.let {
                    runCatching { JsonInstant.decodeFromJsonElement(ResearchRequest.serializer(), it) }.getOrNull()
                },
                onDismissRequest = onDismissRequest,
            )
            return
        }
        if (content == null || content.getStringContent("report_md").isNullOrBlank()) {
            DefaultToolPreview(context = context)
            return
        }
        // The report sheet renders citation chips with the chat handler.
        ResearchPreview(
            arguments = context.arguments,
            content = content,
            onClickCitation = context.onClickCitation,
        )
    }
}

/**
 * The live card of a background research run, shown in the chat without a tap: the step and time,
 * pages found and read, the plan, the latest pages, and Stop. It used to be one line of small text
 * inside the collapsed tool chip, so the owner had no idea what the run was doing.
 */
@Composable
private fun BackgroundResearchSummary(runId: String, showStop: Boolean = true, inline: Boolean = false) {
    val context = LocalContext.current
    val dao: ResearchRunDao = koinInject()
    val checkpoints: me.rerere.rikkahub.data.ai.research.ResearchCheckpointStore = koinInject()
    // The app's scope: a Stop must finish even when the card or sheet leaves the screen.
    val scope: me.rerere.rikkahub.AppScope = koinInject()
    val load by remember(runId) { dao.observe(runId).map { RowLoad.Loaded(it) } }.collectAsState(initial = RowLoad.Loading)
    val live by remember(runId) { me.rerere.rikkahub.data.ai.research.ResearchLive.observe(runId) }.collectAsState(initial = null)
    val row = (load as? RowLoad.Loaded)?.row
    val running = cardRunning(load, live != null)
    val labelColor = MaterialTheme.colorScheme.onPrimaryContainer
    when {
        row?.status == ResearchRunEntity.STATUS_PLANNED ->
            Text(stringResource(R.string.research_plan_ready), style = MaterialTheme.typography.labelSmall, color = labelColor)
        running -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val progress = live
            val stage = progress?.stage ?: row?.stage
            Text(
                text = stringResource(
                    if (inline) R.string.research_inline_running else R.string.research_background_running,
                    listOfNotNull(stage, elapsedLabel(progress?.startedAtMs ?: row?.createdAt)).joinToString(" \u00b7 "),
                ),
                style = MaterialTheme.typography.labelMedium,
                color = labelColor,
                modifier = Modifier.shimmer(isLoading = true),
            )
            if (progress != null) {
                // R9 - the answer first, as soon as it is written, while it is checked against the sources.
                progress.draft?.let { draft ->
                    Text(stringResource(R.string.research_live_draft), style = MaterialTheme.typography.labelSmall, color = labelColor)
                    Text(
                        text = draft,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = MAX_LIVE_DRAFT_LINES,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
                val counts = stringResource(R.string.research_live_counts, progress.found, progress.read) +
                    if (progress.unreadable > 0) " \u00b7 " + stringResource(R.string.research_live_unreadable, progress.unreadable) else ""
                Text(counts, style = MaterialTheme.typography.labelSmall, color = labelColor)
                if (progress.workers.isNotEmpty()) {
                    // A team run: one line per worker, what it is doing and what it has so far.
                    Text(
                        stringResource(R.string.research_live_team, progress.workers.size, progress.round, progress.facts),
                        style = MaterialTheme.typography.labelSmall,
                        color = labelColor,
                    )
                    progress.workers.take(MAX_LIVE_WORKER_LINES).forEach { worker ->
                        val state = when (worker.state) {
                            me.rerere.rikkahub.data.ai.research.LiveWorker.SCREENING -> R.string.research_worker_screening
                            me.rerere.rikkahub.data.ai.research.LiveWorker.READING -> R.string.research_worker_reading
                            me.rerere.rikkahub.data.ai.research.LiveWorker.DONE -> R.string.research_worker_done
                            else -> R.string.research_worker_searching
                        }
                        Text(
                            text = stringResource(R.string.research_live_worker, worker.area, stringResource(state), worker.read, worker.facts),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                } else if (progress.subQuestions.isNotEmpty()) {
                    Text(stringResource(R.string.research_live_plan), style = MaterialTheme.typography.labelSmall, color = labelColor)
                    progress.subQuestions.take(MAX_LIVE_PLAN_LINES).forEach { sub ->
                        Text("\u2022 $sub", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                    }
                }
                if (progress.recent.isNotEmpty()) {
                    Text(stringResource(R.string.research_live_latest), style = MaterialTheme.typography.labelSmall, color = labelColor)
                    progress.recent.asReversed().take(MAX_LIVE_SOURCE_LINES).forEach { source ->
                        Text(
                            text = (if (source.read) "\u2713 " else "\u2717 ") + source.domain + " \u2014 " + source.title,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (source.read) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outline,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (showStop) {
                AppSecondaryButton(onClick = { scope.launch { me.rerere.rikkahub.service.ResearchWork.stop(context, dao, checkpoints, runId) } }) {
                    Text(stringResource(R.string.research_stop))
                }
            }
        }
        row != null && row.status == ResearchRunEntity.STATUS_FAILED ->
            Text(
                text = stringResource(R.string.research_failed_reason, row.error ?: researchStatusLabel(row.status)),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
            )
        row == null ->
            Text(stringResource(R.string.research_run_removed), style = MaterialTheme.typography.labelSmall, color = labelColor)
        else ->
            Text(stringResource(R.string.research_background_ready), style = MaterialTheme.typography.labelSmall, color = labelColor)
    }
}

/** A research card's view of its run row: still loading, or loaded (null once the row is deleted). */
internal sealed interface RowLoad {
    data object Loading : RowLoad

    data class Loaded(val row: ResearchRunEntity?) : RowLoad
}

/**
 * True while the card shows its run as running: the row is still loading or running, or the run
 * keeps no row (an incognito run) and is [live]. A deleted row used to read as running for good.
 */
internal fun cardRunning(state: RowLoad, live: Boolean): Boolean = when (state) {
    RowLoad.Loading -> true
    is RowLoad.Loaded -> state.row?.status == ResearchRunEntity.STATUS_RUNNING || (state.row == null && live)
}

private const val MAX_LIVE_PLAN_LINES = 5
private const val MAX_LIVE_DRAFT_LINES = 10
private const val MAX_LIVE_WORKER_LINES = 12
private const val MAX_LIVE_SOURCE_LINES = 6

@Composable
private fun elapsedLabel(startedAt: Long?): String? {
    if (startedAt == null) return null
    val seconds = androidx.compose.runtime.produceState(0L, startedAt) {
        while (true) {
            value = ((System.currentTimeMillis() - startedAt) / 1000L).coerceAtLeast(0L)
            kotlinx.coroutines.delay(1_000L)
        }
    }.value
    return if (seconds >= 60) "${seconds / 60}m ${seconds % 60}s" else "${seconds}s"
}

/**
 * Research upgrade R3.2 / R3.3 - the sheet of a background run: its plan to edit and start while it
 * waits, then what it is doing, a way to add an instruction, and a way to stop it.
 */
@Composable
private fun BackgroundResearchPreview(
    question: String,
    runId: String,
    plan: ResearchPlanPreview?,
    request: ResearchRequest?,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val dao: ResearchRunDao = koinInject()
    val checkpoints: me.rerere.rikkahub.data.ai.research.ResearchCheckpointStore = koinInject()
    // The app's scope: a Stop must finish even when the card or sheet leaves the screen.
    val scope: me.rerere.rikkahub.AppScope = koinInject()
    val load by remember(runId) { dao.observe(runId).map { RowLoad.Loaded(it) } }.collectAsState(initial = RowLoad.Loading)
    val row = (load as? RowLoad.Loaded)?.row
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.chat_message_tool_deep_research, question),
            style = MaterialTheme.typography.titleSmall,
        )
        if (row?.status == ResearchRunEntity.STATUS_PLANNED && plan != null && request != null) {
            ResearchPlanEditor(plan = plan, request = request, onStarted = onDismissRequest)
            return@Column
        }
        BackgroundResearchSummary(runId, showStop = false)
        // A deleted row has no run left to steer or stop.
        if (load is RowLoad.Loading || row?.status == ResearchRunEntity.STATUS_RUNNING) {
            var notes by remember(runId) { mutableStateOf(me.rerere.rikkahub.service.ResearchNotes.get(context, runId)) }
            var draft by remember(runId) { mutableStateOf("") }
            notes?.let {
                Text(
                    text = stringResource(R.string.research_your_notes, it),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            androidx.compose.material3.OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.research_add_instruction)) },
                placeholder = { Text(stringResource(R.string.research_add_instruction_hint)) },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppSecondaryButton(
                    enabled = draft.isNotBlank(),
                    onClick = {
                        me.rerere.rikkahub.service.ResearchNotes.append(context, runId, draft)
                        notes = me.rerere.rikkahub.service.ResearchNotes.get(context, runId)
                        draft = ""
                    },
                ) {
                    Text(stringResource(R.string.research_add))
                }
                AppSecondaryButton(
                    onClick = {
                        scope.launch { me.rerere.rikkahub.service.ResearchWork.stop(context, dao, checkpoints, runId) }
                        onDismissRequest()
                    },
                ) {
                    Text(stringResource(R.string.research_stop))
                }
            }
        }
    }
}

/** Research upgrade R3.3 - the plan of a waiting deep run: edit it, answer its questions, start. */
@Composable
private fun ResearchPlanEditor(plan: ResearchPlanPreview, request: ResearchRequest, onStarted: () -> Unit) {
    val context = LocalContext.current
    val dao: ResearchRunDao = koinInject()
    val scope = rememberCoroutineScope()
    var subQuestions by remember(plan) { mutableStateOf(plan.subQuestions.joinToString("\n")) }
    val answers = remember(plan) { androidx.compose.runtime.mutableStateListOf(*Array(plan.questions.size) { "" }) }
    fun start(notes: String?) {
        scope.launch {
            me.rerere.rikkahub.service.ResearchWork.startPlanned(context, dao, request, notes)
            onStarted()
        }
    }
    Text(text = stringResource(R.string.research_plan_subquestions), style = MaterialTheme.typography.labelLarge)
    androidx.compose.material3.OutlinedTextField(
        value = subQuestions,
        onValueChange = { subQuestions = it },
        modifier = Modifier.fillMaxWidth(),
        textStyle = MaterialTheme.typography.bodyMedium,
    )
    if (plan.questions.isNotEmpty()) {
        Text(text = stringResource(R.string.research_plan_questions), style = MaterialTheme.typography.labelLarge)
        plan.questions.forEachIndexed { index, question ->
            androidx.compose.material3.OutlinedTextField(
                value = answers[index],
                onValueChange = { answers[index] = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(question) },
            )
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
    ) {
        AppSecondaryButton(onClick = { start(null) }) {
            Text(stringResource(R.string.research_plan_just_go))
        }
        androidx.compose.material3.Button(
            onClick = { start(planNotes(plan, subQuestions.lines(), answers.toList())) },
        ) {
            Text(stringResource(R.string.research_plan_start))
        }
    }
}

@Composable
private fun researchStatusLabel(status: String): String = stringResource(
    when (status) {
        "succeeded" -> R.string.runs_status_succeeded
        "partial" -> R.string.runs_status_partial
        "failed" -> R.string.runs_status_failed
        else -> R.string.runs_status_running
    },
)

@Composable
private fun ResearchPreview(
    arguments: JsonElement,
    content: JsonElement,
    onClickCitation: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val question = arguments.getStringContent("question").orEmpty()
    val status = content.getStringContent("status").orEmpty()
    val error = content.getStringContent("error")
    val report = content.getStringContent("report_md").orEmpty()
    val sources = content.jsonObjectOrNull?.get("sources")?.jsonArray ?: emptyList()
    val runId = content.getStringContent("run_id")
    val navController = me.rerere.rikkahub.ui.context.LocalNavController.current

    LazyColumn(
        modifier = Modifier
            .fillMaxHeight(0.8f)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Text(
                text = stringResource(R.string.chat_message_tool_deep_research, question),
                style = MaterialTheme.typography.titleSmall,
            )
        }
        item {
            Text(
                text = stringResource(
                    R.string.tool_ui_research_summary,
                    sources.size,
                    researchStatusLabel(status),
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
        }
        if (error != null) {
            item {
                Text(
                    text = error,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (report.isNotBlank()) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Research upgrade R3.5 - the report on its own screen (contents, sources, export).
                    runId?.let { id ->
                        androidx.compose.material3.Button(
                            onClick = { navController.navigate(me.rerere.rikkahub.Screen.ResearchReport(id)) },
                        ) {
                            Text(stringResource(R.string.research_full_report))
                        }
                    }
                    AppSecondaryButton(
                        onClick = {
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, question)
                                putExtra(Intent.EXTRA_TEXT, report)
                            }
                            context.startActivity(Intent.createChooser(intent, null))
                        },
                    ) {
                        Icon(HugeIcons.Share01, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(stringResource(R.string.share))
                    }
                    AppSecondaryButton(
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("research", report))
                            Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
                        },
                    ) {
                        Icon(HugeIcons.Copy01, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(stringResource(R.string.copy))
                    }
                }
            }
            item {
                // Flat tiles: the tool sheet is already the card colour.
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.appSurfaces.accentContainer,
                    contentColor = MaterialTheme.appSurfaces.onAccentContainer,
                ) {
                    MarkdownBlock(
                        content = report,
                        modifier = Modifier
                            .padding(16.dp)
                            .fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                        // Report citations resolve through the chat resolver.
                        onClickCitation = onClickCitation ?: {},
                    )
                }
            }
        }
        if (sources.isNotEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.tool_ui_research_sources_header),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            items(sources) { source ->
                val url = source.getStringContent("url") ?: return@items
                val title = source.getStringContent("title") ?: return@items
                val domain = source.getStringContent("domain").orEmpty()
                Surface(
                    onClick = { context.openUrl(url) },
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp, horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Favicon(url = url, modifier = Modifier.size(24.dp))
                        Column {
                            Text(text = title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                text = buildString {
                                    append(domain.ifBlank { url })
                                    if (source.getStringContent("read_error") != null) {
                                        append(" · ")
                                        append(stringResource(R.string.research_not_read))
                                    } else if (source.getStringContent("read_via") == "render") {
                                        append(" · ")
                                        append(stringResource(R.string.research_rendered))
                                    }
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The model's task list: the row says how far it has got. */
object UpdatePlanToolUI : ToolUIRenderer {
    override val toolName: String = me.rerere.rikkahub.data.ai.tools.UPDATE_PLAN_TOOL_NAME

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.ListTodo

    @Composable
    override fun title(context: ToolUIContext): String {
        val plan = me.rerere.rikkahub.data.ai.tools.parseUpdatePlan(context.arguments)
            ?: return stringResource(R.string.chat_message_tool_update_plan_pending)
        val done = plan.statuses.count { it == me.rerere.rikkahub.data.ai.PlanStatus.DONE }
        return stringResource(R.string.chat_message_tool_update_plan, done, plan.steps.size)
    }
}
