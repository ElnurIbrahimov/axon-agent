package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.hugeicons.stroke.ShieldCheck
import me.rerere.hugeicons.stroke.Puzzle
import me.rerere.hugeicons.stroke.ArrowShrink02
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Deferred
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.Voice
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Files02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getCompactionContextLength
import me.rerere.rikkahub.data.datastore.getContextCompactionTargetTokens
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.ui.ExtensionSelector
import me.rerere.rikkahub.ui.components.ui.permission.PermissionCamera
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.compose.koinInject
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppQuietButton

@Composable
internal fun FilesPicker(
    conversation: Conversation,
    assistant: Assistant,
    state: ChatInputState,
    mcpManager: McpManager,
    onCompressContext: (additionalPrompt: String, targetTokens: Int, keepRecentMessages: Int) -> Deferred<Result<Unit>>,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    showInjectionSheet: Boolean,
    onShowInjectionSheetChange: (Boolean) -> Unit,
    showCompressDialog: Boolean,
    onShowCompressDialogChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onTakePic: () -> Unit,
    onPickImage: () -> Unit,
    onPickVideo: () -> Unit,
    onPickAudio: () -> Unit,
    onPickFile: () -> Unit,
    onStartVoiceMode: (() -> Unit)? = null,
    /** The composer's model, search and thinking rows (they left the composer for this sheet). */
    composerOptions: (@Composable () -> Unit)? = null,
) {
    val settings = LocalSettings.current
    val provider = settings.getCurrentChatModel()?.findProvider(providers = settings.providers)
    val navController = LocalNavController.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    val workspaces by androidx.compose.runtime.remember(workspaceRepository) { workspaceRepository.listFlow() }.collectAsState(initial = emptyList())

    // Scrolls: in landscape or with a large font the lower rows used to be cut off.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(androidx.compose.foundation.rememberScrollState())
            .padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        PlusGroupTitle(stringResource(R.string.plus_sheet_attach))
        val attachPhotos = rememberAttachPhotos(inputState = state, onAttached = onDismiss)
        // Equal-width tiles, the camera first: four sit on one row; five split into two even rows.
        val showVideo = acceptsAudioVideo(provider)
        val tileCount = 4 + (if (showVideo) 1 else 0) + (if (onStartVoiceMode != null) 1 else 0)
        val tile = Modifier.weight(1f)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.Start),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            maxItemsInEachRow = if (tileCount <= 4) tileCount else (tileCount + 1) / 2,
        ) {
            BigIconTextButton(
                modifier = tile,
                icon = { Icon(HugeIcons.Camera01, contentDescription = null) },
                text = { Text(stringResource(R.string.take_picture)) },
                onClick = onTakePic,
            )
            ImagePickButton(onClick = onPickImage, modifier = tile)

            if (showVideo) {
                VideoPickButton(onClick = onPickVideo, modifier = tile)
            }
            // The audio picker is available for every provider; whether
            // the selected model can process the audio depends on the model, so non-Google
            // routes get an explicit note instead of a hidden button.
            AudioPickButton(onClick = onPickAudio, modifier = tile)

            FilePickButton(onClick = onPickFile, modifier = tile)

            onStartVoiceMode?.let { start ->
                BigIconTextButton(
                    modifier = tile,
                    icon = { Icon(HugeIcons.Voice, contentDescription = null) },
                    text = { Text(stringResource(R.string.chat_page_voice_title)) },
                    onClick = start,
                )
            }
        }
        // His newest photos under the tiles (or one quiet line asking to show them).
        RecentPhotosStrip(onAttach = attachPhotos)
        PlusGroupTitle(stringResource(R.string.plus_sheet_this_chat))
        Column(modifier = Modifier.plusGroup()) {
        composerOptions?.invoke()

        if (workspaces.isNotEmpty()) {
            WorkspacePickerListItem(
                assistant = assistant,
                conversation = conversation,
                workspaces = workspaces,
                onUpdateAssistant = onUpdateAssistant,
                onUpdateConversation = onUpdateConversation,
                onNavigateToDetail = { id ->
                    onDismiss()
                    navController.navigate(Screen.WorkspaceDetail(id))
                },
                onNavigateToTerminal = { id ->
                    onDismiss()
                    navController.navigate(Screen.WorkspaceTerminal(id))
                },
                onNavigateToManage = {
                    onDismiss()
                    navController.navigate(Screen.Workspaces)
                },
            )
        }

        if (settings.mcpServers.isNotEmpty()) {
            McpPickerListItem(
                assistant = assistant,
                servers = settings.mcpServers,
                mcpManager = mcpManager,
                // Adapter: this picker chain still carries the old
                // whole-object callback; McpPickerListItem writes through a transform now.
                onUpdateAssistant = { transform -> onUpdateAssistant(transform(assistant)) },
            )
        }

        // Extensions (Quick Messages + Prompt Injections + Skills)
        val modeAndLorebookCount =
            if (assistant.allowConversationPromptInjection) {
                conversation.modeInjectionIds.size + conversation.lorebookIds.size
            } else {
                assistant.modeInjectionIds.size + assistant.lorebookIds.size
            }
        val activeCount =
            assistant.quickMessageIds.size +
                modeAndLorebookCount +
                assistant.enabledSkills.size
        ListItem(
            leadingContent = { PlusSheetIcon(HugeIcons.Puzzle) },
            headlineContent = {
                Text(stringResource(R.string.assistant_page_tab_extensions))
            },
            supportingContent = if (activeCount > 0) {
                { PlusSheetValue(activeCount.toString()) }
            } else {
                null
            },
            trailingContent = { PlusSheetChevron() },
            colors = ListItemDefaults.colors(
                containerColor = Color.Transparent
            ),
            modifier = Modifier
                .clip(MaterialTheme.shapes.large)
                .clickable {
                    onShowInjectionSheetChange(true)
                },
        )

        }

        PlusGroupTitle(stringResource(R.string.plus_sheet_actions))
        Column(modifier = Modifier.plusGroup()) {
        // Compress History Button
        ListItem(
            leadingContent = { PlusSheetIcon(HugeIcons.ArrowShrink02) },
            headlineContent = {
                Text(stringResource(R.string.chat_page_compress_context))
            },
            supportingContent = if (conversation.messageNodes.isNotEmpty()) {
                { PlusSheetValue(stringResource(R.string.chat_page_message_count, conversation.messageNodes.size)) }
            } else {
                null
            },
            trailingContent = { PlusSheetChevron() },
            colors = ListItemDefaults.colors(
                containerColor = Color.Transparent
            ),
            modifier = Modifier
                .clip(MaterialTheme.shapes.large)
                .clickable {
                    onShowCompressDialogChange(true)
                },
        )

        // Auto-approve: the global switch, one tap from any chat. While it is on, the chat shows a
        // bar with Turn off. Hardline blocks still apply.
        val approvalPrefs = koinInject<me.rerere.rikkahub.data.preferences.ToolApprovalPreferences>()
        val yolo by approvalPrefs.globalYoloFlow.collectAsState(initial = false)
        val approvalScope = androidx.compose.runtime.rememberCoroutineScope()
        // While on, the row wears the warning colour: every tool runs without asking.
        val approveTint = if (yolo) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        ListItem(
            leadingContent = { PlusSheetIcon(HugeIcons.ShieldCheck, tint = approveTint) },
            headlineContent = { Text(stringResource(R.string.chat_auto_approve_title), color = approveTint) },
            supportingContent = {
                Text(
                    stringResource(if (yolo) R.string.chat_auto_approve_on else R.string.chat_auto_approve_off),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (yolo) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            trailingContent = {
                me.rerere.rikkahub.ui.components.ui.Switch(
                    checked = yolo,
                    onCheckedChange = { on -> approvalScope.launch { approvalPrefs.setYolo(on) } },
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier
                .clip(MaterialTheme.shapes.large)
                .clickable { approvalScope.launch { approvalPrefs.setYolo(!yolo) } },
        )
        // Long task: keep working past the step and time limits, within a budget.
        LongTaskRow(conversation.id)
        }

        // Workspace CWD
        val boundWorkspace = remember(workspaces, assistant.workspaceId) {
            workspaces.find { it.id == assistant.workspaceId?.toString() }
        }
        if (boundWorkspace != null && boundWorkspace.shellStatus == WorkspaceShellStatus.READY.name) {
            var showCwdSheet by remember { mutableStateOf(false) }
            AppQuietButton(
                onClick = { showCwdSheet = true },
                modifier = Modifier.fillMaxWidth(),
                accent = true,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Folder01,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = conversation.workspaceCwd ?: "/workspace",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (showCwdSheet) {
                WorkspaceCwdPickerSheet(
                    workspaceId = boundWorkspace.id,
                    currentCwd = conversation.workspaceCwd,
                    onSelectCwd = { newCwd ->
                        onUpdateConversation(conversation.copy(workspaceCwd = newCwd))
                    },
                    onDismiss = { showCwdSheet = false },
                )
            }
        }
    }

    // Injection Bottom Sheet
    if (showInjectionSheet) {
        InjectionQuickConfigSheet(
            conversation = conversation,
            assistant = assistant,
            settings = settings,
            onUpdateAssistant = onUpdateAssistant,
            onUpdateConversation = onUpdateConversation,
            onDismiss = { onShowInjectionSheetChange(false) },
            onDismissAll = onDismiss,
        )
    }

    // Compress Context Dialog
    if (showCompressDialog) {
        CompressContextDialog(
            defaultTargetTokens = settings.getContextCompactionTargetTokens(
                settings.getCompactionContextLength(settings.getCurrentChatModel()),
            ),
            onDismiss = {
            onShowCompressDialogChange(false)
            onDismiss()
        }, onConfirm = { additionalPrompt, targetTokens, keepRecentMessages ->
            onCompressContext(additionalPrompt, targetTokens, keepRecentMessages)
        })
    }
}

@Composable
private fun WorkspacePickerListItem(
    assistant: Assistant,
    conversation: Conversation,
    workspaces: List<WorkspaceEntity>,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    onNavigateToDetail: (String) -> Unit,
    onNavigateToTerminal: (String) -> Unit,
    onNavigateToManage: () -> Unit,
) {
    var showSheet by remember { mutableStateOf(false) }
    val boundWorkspace = remember(workspaces, assistant.workspaceId) {
        workspaces.find { it.id == assistant.workspaceId?.toString() }
    }

    ListItem(
        leadingContent = {
            Icon(
                imageVector = HugeIcons.Codesandbox,
                contentDescription = stringResource(R.string.assistant_page_workspace),
            )
        },
        headlineContent = {
            Text(stringResource(R.string.assistant_page_workspace))
        },
        supportingContent = {
            Text(
                text = boundWorkspace?.name ?: stringResource(R.string.assistant_page_workspace_unbound),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (boundWorkspace != null) {
                    IconButton(onClick = { onNavigateToDetail(boundWorkspace.id) }) {
                        Icon(
                            imageVector = HugeIcons.Settings02,
                            contentDescription = stringResource(R.string.workspace_detail),
                        )
                    }
                    if (boundWorkspace.shellStatus != WorkspaceShellStatus.DISABLED.name) {
                        IconButton(onClick = { onNavigateToTerminal(boundWorkspace.id) }) {
                            Icon(
                                imageVector = HugeIcons.ComputerTerminal01,
                                contentDescription = stringResource(R.string.workspace_terminal),
                            )
                        }
                    }
                }
            }
        },
        colors = ListItemDefaults.colors(
            containerColor = Color.Transparent
        ),
        modifier = Modifier
            .clip(MaterialTheme.shapes.large)
            .clickable { showSheet = true },
    )

    if (showSheet) {
        WorkspaceSelectSheet(
            assistant = assistant,
            workspaces = workspaces,
            onSelect = { workspaceId ->
                val newId = workspaceId?.let { Uuid.parse(it) }
                if (newId != assistant.workspaceId) {
                    onUpdateAssistant(assistant.copy(workspaceId = newId))
                    if (conversation.workspaceCwd != null) {
                        onUpdateConversation(conversation.copy(workspaceCwd = null))
                    }
                }
                showSheet = false
            },
            onManage = {
                showSheet = false
                onNavigateToManage()
            },
            onDismiss = { showSheet = false },
        )
    }
}

@Composable
private fun InjectionQuickConfigSheet(
    conversation: Conversation,
    assistant: Assistant,
    settings: Settings,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    onDismiss: () -> Unit,
    onDismissAll: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    val navController = LocalNavController.current

    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.75f)
                .padding(horizontal = 16.dp),
        ) {
            ExtensionSelector(
                assistant = assistant,
                settings = settings,
                onUpdate = onUpdateAssistant,
                conversation = conversation,
                onUpdateConversation = onUpdateConversation,
                modifier = Modifier.weight(1f),
                onNavigateToQuickMessages = {
                    onDismissAll()
                    navController.navigate(Screen.QuickMessages)
                },
                onNavigateToPrompts = {
                    onDismissAll()
                    navController.navigate(Screen.Prompts)
                },
                onNavigateToSkills = {
                    onDismissAll()
                    navController.navigate(Screen.Skills)
                })

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun ImagePickButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    BigIconTextButton(modifier = modifier, icon = {
        Icon(HugeIcons.Image02, null)
    }, text = {
        Text(stringResource(R.string.photo))
    }) {
        onClick()
    }
}

@Composable
fun VideoPickButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    BigIconTextButton(modifier = modifier, icon = {
        Icon(HugeIcons.Video01, null)
    }, text = {
        Text(stringResource(R.string.video))
    }) {
        onClick()
    }
}

@Composable
fun AudioPickButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    BigIconTextButton(modifier = modifier, icon = {
        Icon(HugeIcons.MusicNote03, null)
    }, text = {
        Text(stringResource(R.string.audio))
    }) {
        onClick()
    }
}

@Composable
fun FilePickButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    BigIconTextButton(modifier = modifier, icon = {
        Icon(HugeIcons.Files02, null)
    }, text = {
        Text(stringResource(R.string.upload_file))
    }) {
        onClick()
    }
}

@Composable
private fun BigIconTextButton(
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit,
    text: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    // One Clay tile: the bare icon over its label on the raised fill, like the recent-photos
    // strip above (it was a grey disc inside a grey stock tile).
    Surface(
        color = MaterialTheme.appSurfaces.raised,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(
                interactionSource = interactionSource, indication = LocalIndication.current, onClick = onClick
            )
            .semantics {
                role = Role.Button
            },
    ) {
        Column(
            modifier = Modifier.padding(vertical = 14.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.size(28.dp), contentAlignment = Alignment.Center) { icon() }
            ProvideTextStyle(MaterialTheme.typography.bodyMedium.copy(textAlign = TextAlign.Center)) {
                text()
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun BigIconTextButtonPreview() {
    Row(
        modifier = Modifier.padding(16.dp)
    ) {
        BigIconTextButton(icon = {
            Icon(HugeIcons.Image02, null)
        }, text = {
            Text(stringResource(R.string.photo))
        }) {}
    }
}

/** A small heading over a group of the "+" sheet. */
@Composable
private fun PlusGroupTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 8.dp, top = 6.dp),
    )
}

/** One rounded raised card holding a group's rows. */
@Composable
private fun Modifier.plusGroup(): Modifier = this
    .fillMaxWidth()
    .clip(MaterialTheme.shapes.large)
    .background(MaterialTheme.appSurfaces.raised)

/**
 * Whether the chat's provider takes audio and video attachments: Gemini, by API key or Vertex
 * (Google) and by his Google sign-in (GeminiOAuth, which sends the same request), inline up to 20 MB.
 */
internal fun acceptsAudioVideo(provider: ProviderSetting?): Boolean =
    provider is ProviderSetting.Google || provider is ProviderSetting.GeminiOAuth
