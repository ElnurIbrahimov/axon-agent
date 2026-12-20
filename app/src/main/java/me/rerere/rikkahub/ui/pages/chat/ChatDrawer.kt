package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.focusable
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.paging.compose.collectAsLazyPagingItems
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.hugeicons.stroke.Image01
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.FolderAdd
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Folder
import me.rerere.rikkahub.data.model.pickableAssistants
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.components.ai.AssistantPickerHost
import me.rerere.rikkahub.ui.components.ui.BackupReminderBanner
import me.rerere.rikkahub.ui.components.ui.Tooltip
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import androidx.compose.ui.draw.clip
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import com.dokar.sonner.ToastType
import me.rerere.rikkahub.ui.hooks.EditStateContent
import me.rerere.rikkahub.ui.hooks.readBooleanPreference
import me.rerere.rikkahub.ui.hooks.useEditState
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.switchToChatPage
import me.rerere.rikkahub.utils.toDp
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSheetItem
import me.rerere.rikkahub.ui.components.ui.Switch

@Composable
fun ChatDrawerContent(
    // The big-screen branch pins this pane permanently; the modal sheet
    // chrome (shape/drag affordances) does not belong inside PermanentNavigationDrawer.
    permanent: Boolean = false,
    /** fix 2026-10-15 - true while the modal drawer is open; the drawer then takes focus
     *  so the chat composer releases the soft keyboard. */
    focusOnOpen: Boolean = false,
    navController: Navigator,
    vm: ChatVM,
    settings: Settings,
    /** The open chat (its id only: the whole chat changed on every streamed chunk). */
    currentId: Uuid,
    /** Closes the modal drawer (a teammate's "Ask directly" leaves the draft in the composer). */
    onCloseDrawer: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val repo = koinInject<ConversationRepository>()

    val activity = context as ComponentActivity
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = activity)

    val conversations = drawerVm.conversations.collectAsLazyPagingItems()
    val folders by drawerVm.folders.collectAsStateWithLifecycle()
    val rooms by drawerVm.rooms.collectAsStateWithLifecycle()
    var showCreateRoom by remember { mutableStateOf(false) }
    // Team: the current assistant's sub-agents - the add sheet, the one being edited, its desk.
    var teamAdding by remember { mutableStateOf(false) }
    var teamEditId by remember { mutableStateOf<Uuid?>(null) }
    var teamDeskId by remember { mutableStateOf<Uuid?>(null) }
    val selectedFolderId by drawerVm.selectedFolderId.collectAsStateWithLifecycle()
    val conversationListState = rememberLazyListState(
        initialFirstVisibleItemIndex = drawerVm.scrollIndex,
        initialFirstVisibleItemScrollOffset = drawerVm.scrollOffset,
    )

    LaunchedEffect(conversationListState) {
        snapshotFlow {
            conversationListState.firstVisibleItemIndex to
                conversationListState.firstVisibleItemScrollOffset
        }
            .distinctUntilChanged()
            .collectLatest { (index, offset) ->
                drawerVm.saveScrollPosition(index, offset)
            }
    }

    val lifecycleState by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val resumed = lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
    val conversationJobs by vm.conversationJobs.collectAsStateWithLifecycle(
        initialValue = emptyMap(),
    )
    // U1 - chats that wait on the owner wear a ring.
    val waiting by vm.waitingOnOwner.collectAsStateWithLifecycle()
    val waitingIds = remember(waiting) { waiting.mapTo(HashSet()) { it.conversationId } }

    // 昵称编辑状态
    val nicknameEditState = useEditState<String> { newNickname ->
        vm.updateSettings(
            settings.copy(
                displaySetting = settings.displaySetting.copy(
                    userNickname = newNickname
                )
            )
        )
    }

    // 移动对话状态
    var showMoveToAssistantSheet by remember { mutableStateOf(false) }
    var conversationToMove by remember { mutableStateOf<Conversation?>(null) }
    val bottomSheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)

    // 文件夹相关状态
    var showMoveToFolderSheet by remember { mutableStateOf(false) }
    var conversationToMoveFolder by remember { mutableStateOf<Conversation?>(null) }
    val folderSheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    var showCreateFolderDialog by remember { mutableStateOf(false) }
    var folderToRename by remember { mutableStateOf<Folder?>(null) }
    var folderToDelete by remember { mutableStateOf<Folder?>(null) }
    // Conversation delete: confirm dialog + snapshot-backed undo bar. The undo lives in the
    // activity-scoped drawerVm: deleting the open chat replaces its screen, and this drawer with it.
    var pendingDeleteConversation by remember { mutableStateOf<Conversation?>(null) }
    val undoDeletedChat by drawerVm.undoDeleted.collectAsStateWithLifecycle()
    val deleteFailed = stringResource(R.string.setting_files_page_delete_failed_toast)
    // A pick: the open chat again only closes the drawer (switchChat leaves the stack as it is, and
    // the drawer used to close only because a new chat page came up); another chat takes its place.
    val pickChat: (Uuid) -> Unit = { id -> if (id == currentId) onCloseDrawer() else switchToChatPage(navController, id) }
    // 与顶部标题点击共享，见 ChatDrawerVM.conversationToRename
    val conversationToRename by drawerVm.conversationToRename.collectAsStateWithLifecycle()
    var showAssistantPicker by remember { mutableStateOf(false) }
    var showMoreSheet by remember { mutableStateOf(false) }
    val drawerSearch by drawerVm.searchQuery.collectAsStateWithLifecycle()
    var showLockedChats by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val lockChat = rememberLockChatAction()
    if (showLockedChats) {
        LockedChatsSheet(onDismiss = { showLockedChats = false }, onPick = pickChat)
    }
    val binCount by drawerVm.binCount.collectAsStateWithLifecycle()
    // A deleted assistant's memories wait in the same bin, with or without chats of its own.
    val memoryBins by drawerVm.memoryBins.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(binCount) { drawerVm.loadMemoryBins() }
    var showChatBin by remember { mutableStateOf(false) }
    if (showChatBin) {
        ChatBinSheet(drawerVm = drawerVm, navController = navController, onDismiss = { showChatBin = false })
    }


    val drawerFrame: @Composable (@Composable () -> Unit) -> Unit = { frameBody ->
        if (permanent) {
            Surface(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(300.dp),
                color = MaterialTheme.colorScheme.background,
            ) {
                frameBody()
            }
        } else {
            // A hairline on the open edge: in black mode the sheet and the dimmed chat
            // behind it are both near-black.
            val edge = MaterialTheme.colorScheme.outlineVariant
            ModalDrawerSheet(
                // The drawer is a layer above the chat: the card colour, not the page's paper.
                drawerContainerColor = MaterialTheme.appSurfaces.card,
                // The card is not a scheme colour, so the sheet can't work out its text colour
                // itself: without this, plain text in the drawer drew in black.
                drawerContentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .width(300.dp)
                    .drawWithContent {
                        drawContent()
                        drawLine(
                            color = edge,
                            start = Offset(size.width - 0.5.dp.toPx(), 0f),
                            end = Offset(size.width - 0.5.dp.toPx(), size.height),
                            strokeWidth = 1.dp.toPx(),
                        )
                    },
            ) {
                frameBody()
            }
        }
    }
    // fix 2026-10-15 - taking focus here is what actually dismisses the IME: the drawer
    // becomes the focused view, the composer loses focus, and Android closes the keyboard
    // (a bare hide() call raced the re-show).
    val drawerFocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(focusOnOpen) {
        if (focusOnOpen) {
            runCatching { drawerFocusRequester.requestFocus() }
        }
    }
    drawerFrame {
        // The header scrolls inside the list (one natural scroll; nothing can be crushed);
        // the backup banner and the profile bar stay pinned under the list.
        Column(
            modifier = Modifier
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .imePadding()
                .focusRequester(drawerFocusRequester)
                .focusable(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ConversationList(
                headerContent = {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        SidebarHeader(
                            assistantName = settings.getCurrentAssistant().name
                                .ifBlank { stringResource(R.string.assistant_page_default_assistant) },
                            onPickAssistant = { showAssistantPicker = true },
                        )
                        SidebarSearch(
                            query = drawerSearch,
                            onQueryChange = drawerVm::setSearchQuery,
                            onSearchEverything = { navController.navigate(Screen.MessageSearch(drawerSearch.trim())) },
                        )
                        LockedChatsRow(refreshKey = binCount, onOpen = { showLockedChats = true })
                        ChatBinRow(count = binCount + memoryBins.size, onOpen = { showChatBin = true })
                        SidebarNavRows(navController = navController, onMore = { showMoreSheet = true })
                        // The Crew: the current assistant's crew, live while they work, then the
                        // crew chats (they span assistants, so they are not in the list below).
                        if (drawerSearch.isBlank()) {
                            val lead = settings.getCurrentAssistant()
                            me.rerere.rikkahub.ui.components.room.DrawerCrewSection(
                                ownerId = lead.id,
                                seats = lead.subAgents,
                                live = drawerVm.subAgentLive,
                                rooms = rooms,
                                currentId = currentId,
                                assistants = settings.assistants,
                                running = conversationJobs.keys,
                                onOpenSeat = { teamDeskId = it.id },
                                onAddSeat = { teamAdding = true },
                                onOpen = { pickChat(it.id) },
                                onNewRoom = { showCreateRoom = true },
                                // On screen: the app in front, and the panel pinned or (modal) open:
                                // focusOnOpen is true exactly then. Otherwise the faces hold still.
                                visible = resumed && (permanent || focusOnOpen),
                            )
                        }
                        if (folders.isNotEmpty()) {
                            FolderBar(
                                folders = folders,
                                selectedFolderId = selectedFolderId,
                                onSelect = { drawerVm.selectFolder(it) },
                                onCreate = { showCreateFolderDialog = true },
                                onRename = { folderToRename = it },
                                onDelete = { folderToDelete = it },
                            )
                        }
                    }
                },
                currentId = currentId,
                conversations = conversations,
                searching = drawerSearch.isNotBlank(),
                conversationJobs = conversationJobs.keys,
                waitingIds = waitingIds,
                listState = conversationListState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                onClick = { pickChat(it.id) },
                onRename = { drawerVm.requestRenameConversation(it) },
                onDelete = { pendingDeleteConversation = it },
                onPin = { vm.updatePinnedStatus(it) },
                onMoveToAssistant = {
                    conversationToMove = it
                    showMoveToAssistantSheet = true
                },
                onLock = { lockChat(it.id) },
                onMoveToFolder = {
                    conversationToMoveFolder = it
                    showMoveToFolderSheet = true
                },
                onToggleEphemeral = { conv -> drawerVm.setEphemeral(conv.id, !conv.isEphemeral) },
            )

            // Pinned above the bottom bar, where it can be seen: at the top of the list it was
            // off screen after deleting a chat further down.
            undoDeletedChat?.let { deleted ->
                DeletedChatBar(incognito = deleted.isEphemeral, onUndo = { drawerVm.undoDelete { conversations.refresh() } })
            }

            BackupReminderBanner(
                settings = settings,
                onClick = { navController.navigate(Screen.Backup) },
                onDismiss = {
                    // The dismissal is persisted (a day-long snooze).
                    vm.updateSettings(
                        settings.copy(
                            backupReminderConfig = settings.backupReminderConfig.copy(
                                dismissedAt = System.currentTimeMillis(),
                            ),
                        ),
                    )
                },
            )
            val nickname = settings.displaySetting.userNickname.ifBlank { stringResource(R.string.user_default_name) }
            SidebarBottomBar(
                nickname = nickname,
                avatar = {
                    UIAvatar(
                        name = nickname,
                        value = settings.displaySetting.userAvatar,
                        onUpdate = { newAvatar ->
                            vm.updateSettings(settings.copy(displaySetting = settings.displaySetting.copy(userAvatar = newAvatar)))
                        },
                        modifier = Modifier.size(36.dp),
                    )
                },
                onEditNickname = { nicknameEditState.open(settings.displaySetting.userNickname) },
                onOpenSettings = { navController.navigate(Screen.Setting) },
                onNewChat = { switchToChatPage(navController) },
            )
        }
    }
    if (showCreateRoom) {
        me.rerere.rikkahub.ui.components.room.CreateRoomSheet(
            assistants = settings.assistants,
            onDismiss = { showCreateRoom = false },
            onCreate = { members, purpose, kind ->
                showCreateRoom = false
                scope.launch {
                    val id = drawerVm.createRoom(members, purpose, kind)
                    switchToChatPage(navController, id)
                }
            },
        )
    }
    TeamSheets(
        settings = settings,
        drawerVm = drawerVm,
        adding = teamAdding,
        editId = teamEditId,
        deskId = teamDeskId,
        onCloseEditor = {
            teamAdding = false
            teamEditId = null
        },
        onCloseDesk = { teamDeskId = null },
        onEdit = { id ->
            teamDeskId = null
            teamEditId = id
        },
        onAskDirectly = { owner, name ->
            teamDeskId = null
            val open = vm.conversation.value
            if (open.roomMode.isRoom || open.assistantId != owner.id) {
                // Not this assistant's 1:1 chat: start one with the mention in the composer.
                navigateToChatPage(navController, initText = "@${name.trim()} ")
            } else {
                vm.inputState.setMessageText(
                    me.rerere.rikkahub.ui.components.subagent.SubAgentRosterOps.askDirectlyDraft(
                        vm.inputState.textContent.text.toString(),
                        name,
                    ),
                )
                vm.inputState.requestFocus()
                onCloseDrawer()
            }
        },
        onOpenRun = { childId ->
            teamDeskId = null
            navigateToChatPage(navController, childId)
        },
    )
    AssistantPickerHost(
        settings = settings,
        onUpdateSettings = {
            val updateJob = vm.updateSettings(it)
            scope.launch {
                updateJob.join()
                val id = if (context.readBooleanPreference("create_new_conversation_on_start", true)) {
                    Uuid.random()
                } else {
                    repo.getConversationsOfAssistant(it.assistantId).first().firstOrNull()?.id ?: Uuid.random()
                }
                pickChat(id)
            }
        },
        show = showAssistantPicker,
        onDismiss = { showAssistantPicker = false },
    )
    if (showMoreSheet) {
        SidebarMoreSheet(
            navController = navController,
            onDismiss = { showMoreSheet = false },
            onNewRoom = if (rooms.isEmpty()) {
                { showCreateRoom = true }
            } else {
                null
            },
        )
    }

    // 昵称编辑对话框
    nicknameEditState.EditStateContent { nickname, onUpdate ->
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = {
                nicknameEditState.dismiss()
            },
            title = {
                Text(stringResource(R.string.chat_page_edit_nickname))
            },
            text = {
                AppTextField(
                    value = nickname,
                    onValueChange = onUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.chat_page_nickname_placeholder)) }
                )
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        nicknameEditState.confirm()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_save))
                }
            },
            dismissButton = {
                AppQuietButton(
                    onClick = {
                        nicknameEditState.dismiss()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 移动到文件夹 Bottom Sheet
    if (showMoveToFolderSheet) {
        val doMove: (Uuid?) -> Unit = { folderId ->
            conversationToMoveFolder?.let { conversation ->
                drawerVm.moveConversationToFolder(conversation.id, folderId)
                scope.launch {
                    folderSheetState.hide()
                    showMoveToFolderSheet = false
                    conversationToMoveFolder = null
                    conversations.refresh()
                }
            }
        }
        AppBottomSheet(
            onDismissRequest = {
                showMoveToFolderSheet = false
                conversationToMoveFolder = null
            },
            sheetState = folderSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 400.dp)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.chat_page_move_to_folder),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                AppSheetItem(
                    text = stringResource(R.string.chat_page_create_folder),
                    icon = HugeIcons.FolderAdd,
                    onClick = { showCreateFolderDialog = true },
                )

                // 移出文件夹（未归类）
                Surface(
                    onClick = { doMove(null) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = if (conversationToMoveFolder?.folderId == null) {
                        MaterialTheme.colorScheme.surfaceVariant
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                    // Explicit: contentColorFor(surfaceVariant) is the secondary grey.
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(HugeIcons.Folder01, null)
                        Text(
                            text = stringResource(R.string.chat_page_remove_from_folder),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(folders, key = { it.id }) { folder ->
                        val isCurrent = folder.id == conversationToMoveFolder?.folderId
                        Surface(
                            onClick = { doMove(folder.id) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium,
                            color = if (isCurrent) {
                                MaterialTheme.colorScheme.surfaceVariant
                            } else {
                                MaterialTheme.colorScheme.surface
                            },
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            // No tonal elevation: the surface tint is terracotta and tinted the row pink.
                            tonalElevation = 0.dp
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(HugeIcons.Folder01, null)
                                Text(
                                    text = folder.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // 新建文件夹对话框
    if (showCreateFolderDialog) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { showCreateFolderDialog = false },
            title = { Text(stringResource(R.string.chat_page_create_folder)) },
            text = {
                AppTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.chat_page_folder_name)) }
                )
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        drawerVm.createFolder(name)
                        showCreateFolderDialog = false
                    },
                    enabled = name.isNotBlank()
                ) { Text(stringResource(R.string.chat_page_save)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { showCreateFolderDialog = false }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 重命名文件夹对话框
    folderToRename?.let { folder ->
        var name by remember(folder.id) { mutableStateOf(folder.name) }
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { folderToRename = null },
            title = { Text(stringResource(R.string.chat_page_rename_folder)) },
            text = {
                AppTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        drawerVm.renameFolder(folder.id, name)
                        folderToRename = null
                    },
                    enabled = name.isNotBlank()
                ) { Text(stringResource(R.string.chat_page_save)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { folderToRename = null }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 重命名会话对话框（顶部标题点击与本抽屉的 Rename 菜单项共享同一个目标状态）
    conversationToRename?.let { conversation ->
        var title by remember(conversation.id) { mutableStateOf(conversation.title) }
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { drawerVm.dismissRenameConversation() },
            title = { Text(stringResource(R.string.chat_page_rename_chat)) },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AppTextField(
                        value = title,
                        onValueChange = { title = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    AppQuietButton(
                        onClick = {
                            vm.generateTitle(conversation, true)
                            drawerVm.dismissRenameConversation()
                        }
                    ) {
                        Text(stringResource(R.string.chat_page_regenerate_title))
                    }
                }
            },
            confirmButton = {
                AppPrimaryButton(
                    onClick = {
                        drawerVm.renameConversation(conversation.id, title)
                    },
                    enabled = title.isNotBlank()
                ) { Text(stringResource(R.string.chat_page_save)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { drawerVm.dismissRenameConversation() }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 删除文件夹确认
    pendingDeleteConversation?.let { conv ->
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { pendingDeleteConversation = null },
            title = { Text(stringResource(R.string.chat_page_delete)) },
            text = {
                Text(stringResource(chatDeleteConfirmRes(conv.isEphemeral), conv.title.ifBlank { stringResource(R.string.chat_page_new_message) }))
            },
            confirmButton = {
                AppDangerButton(
                    onClick = {
                        pendingDeleteConversation = null
                        scope.launch {
                            if (drawerVm.deleteChat(conv)) {
                                conversations.refresh()
                                // The open chat gives way to a new one; its other entries go too.
                                navController.dropDeletedChat(conv.id.toString(), Screen.Chat(Uuid.random().toString()))
                            } else toaster.show(deleteFailed, type = ToastType.Error)
                        }
                    },
                ) { Text(stringResource(R.string.chat_page_delete)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { pendingDeleteConversation = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    folderToDelete?.let { folder ->
        AlertDialog(
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            onDismissRequest = { folderToDelete = null },
            title = { Text(stringResource(R.string.chat_page_delete_folder)) },
            text = { Text(stringResource(R.string.chat_page_delete_folder_confirm, folder.name)) },
            confirmButton = {
                AppDangerButton(
                    onClick = {
                        if (drawerVm.deleteFolder(folder.id)) {
                            folderToDelete = null
                            conversations.refresh()
                        } else {
                            toaster.show(context.getString(R.string.chat_page_delete_folder_generating), type = ToastType.Warning)
                        }
                    }
                ) { Text(stringResource(R.string.chat_page_delete)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { folderToDelete = null }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 移动到助手 Bottom Sheet
    if (showMoveToAssistantSheet) {
        val moveRefused = stringResource(R.string.chat_page_move_to_assistant_generating)
        AppBottomSheet(
            onDismissRequest = {
                showMoveToAssistantSheet = false
                conversationToMove = null
            },
            sheetState = bottomSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 400.dp)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.chat_page_move_to_assistant),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 8.dp)
                )

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(moveTargets(settings), key = { it.id }) { assistant ->
                        AssistantItem(
                            assistant = assistant,
                            isCurrentAssistant = assistant.id == conversationToMove?.assistantId,
                            onClick = {
                                conversationToMove?.let { conversation ->
                                    if (!vm.moveConversationToAssistant(conversation, assistant.id)) {
                                        toaster.show(moveRefused, type = ToastType.Warning)
                                    }
                                    scope.launch {
                                        bottomSheetState.hide()
                                        showMoveToAssistantSheet = false
                                        conversationToMove = null
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

/** Where "Move to assistant" can move a chat: the assistants he chats with, never a hidden crew member. */
internal fun moveTargets(settings: Settings): List<Assistant> = settings.pickableAssistants()

/** The delete confirm's words: an incognito chat is never kept in Recently deleted, so it does not promise it. */
@androidx.annotation.StringRes
internal fun chatDeleteConfirmRes(incognito: Boolean): Int =
    if (incognito) R.string.chat_drawer_delete_confirm_incognito else R.string.chat_drawer_delete_confirm

/** The line over a just-deleted chat's Undo: only a binned chat "moved to Recently deleted". */
@androidx.annotation.StringRes
internal fun chatDeletedRes(incognito: Boolean): Int =
    if (incognito) R.string.chat_drawer_chat_deleted else R.string.chat_drawer_conversation_deleted

@Composable
private fun DeletedChatBar(incognito: Boolean, onUndo: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.appSurfaces.raised)
            .padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(chatDeletedRes(incognito)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        AppQuietButton(onClick = onUndo) { Text(stringResource(R.string.history_page_undo)) }
    }
}

@Composable
private fun FolderBar(
    folders: List<Folder>,
    selectedFolderId: Uuid?,
    onSelect: (Uuid?) -> Unit,
    onCreate: () -> Unit,
    onRename: (Folder) -> Unit,
    onDelete: (Folder) -> Unit,
) {
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item {
            FolderChip(
                label = stringResource(R.string.chat_page_folder_default),
                selected = selectedFolderId == null,
                onClick = { onSelect(null) },
                onLongClick = {},
            )
        }
        items(folders, key = { it.id }) { folder ->
            var menuExpanded by remember { mutableStateOf(false) }
            Box {
                FolderChip(
                    label = folder.name,
                    icon = HugeIcons.Folder01,
                    selected = selectedFolderId == folder.id,
                    onClick = { onSelect(folder.id) },
                    onLongClick = { menuExpanded = true },
                )
                AppDropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    AppMenuItem(
                        text = { Text(stringResource(R.string.chat_page_rename)) },
                        leadingIcon = { Icon(HugeIcons.PencilEdit01, null) },
                        onClick = {
                            onRename(folder)
                            menuExpanded = false
                        }
                    )
                    AppMenuItem(
                        destructive = true,
                        text = { Text(stringResource(R.string.chat_page_delete)) },
                        leadingIcon = { Icon(HugeIcons.Delete01, null) },
                        onClick = {
                            onDelete(folder)
                            menuExpanded = false
                        }
                    )
                }
            }
        }
        item {
            FolderChip(
                label = stringResource(R.string.chat_page_folder_add),
                icon = HugeIcons.FolderAdd,
                selected = false,
                onClick = onCreate,
                onLongClick = {},
            )
        }
    }
}

@Composable
private fun FolderChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    icon: ImageVector? = null,
) {
    Surface(
        shape = CircleShape,
        color = if (selected) {
            MaterialTheme.appSurfaces.accentContainer
        } else {
            MaterialTheme.appSurfaces.raised
        },
        contentColor = if (selected) {
            MaterialTheme.appSurfaces.onAccentContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        modifier = Modifier
            .clip(CircleShape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .minimumInteractiveComponentSize()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (icon != null) {
                Icon(icon, null, modifier = Modifier.size(14.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * The Team section's sheets for the current assistant: add or edit a teammate, and a teammate's
 * desk. Saves go through the settings store; removing one offers Undo.
 */
@Composable
private fun TeamSheets(
    settings: Settings,
    drawerVm: ChatDrawerVM,
    adding: Boolean,
    editId: Uuid?,
    deskId: Uuid?,
    onCloseEditor: () -> Unit,
    onCloseDesk: () -> Unit,
    onEdit: (Uuid) -> Unit,
    onAskDirectly: (owner: Assistant, name: String) -> Unit,
    onOpenRun: (Uuid) -> Unit,
) {
    val owner = settings.getCurrentAssistant()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val haptics = me.rerere.rikkahub.ui.components.ui.rememberAppHaptics()
    val undoLabel = stringResource(R.string.history_page_undo)
    val saveFailed = stringResource(R.string.subagent_roster_save_failed)

    val editing = editId?.let { id -> owner.subAgents.firstOrNull { it.id == id } }
    // What the sheet shows as it opens: only what he changes from it is written to the crew member.
    val opened = remember(editId, adding) {
        editing?.let { me.rerere.rikkahub.ui.components.subagent.SubAgentRosterOps.draftOf(it, settings.assistants) }
    }
    if (adding || editing != null) {
        me.rerere.rikkahub.ui.components.subagent.SubAgentEditSheet(
            owner = owner,
            initial = editing,
            settings = settings,
            onDismiss = onCloseEditor,
            onSave = { profile ->
                scope.launch {
                    if (drawerVm.saveSubAgent(owner.id, profile, opened)) {
                        onCloseEditor()
                    } else {
                        haptics.reject()
                        toaster.show(saveFailed, type = ToastType.Error)
                    }
                }
            },
        )
    }

    val desk = deskId?.let { id -> owner.subAgents.firstOrNull { it.id == id } } ?: return
    val inks = me.rerere.rikkahub.ui.components.subagent.rememberTeammateInks(owner.subAgents)
    me.rerere.rikkahub.ui.components.subagent.SubAgentDetailSheet(
        owner = owner,
        profile = desk,
        ink = inks.getValue(desk.id),
        settings = settings,
        live = drawerVm.subAgentLive,
        loadPastRuns = { drawerVm.recentSubAgentRuns(desk.id) },
        onDismiss = onCloseDesk,
        onAskDirectly = { onAskDirectly(owner, desk.name) },
        onEdit = { onEdit(desk.id) },
        onSetEnabled = { on -> drawerVm.setSubAgentEnabled(owner.id, desk.id, on) },
        onRemove = {
            val ownerId = owner.id
            onCloseDesk()
            scope.launch {
                val removed = drawerVm.removeSubAgent(ownerId, desk.id) ?: return@launch
                toaster.show(
                    message = resources.getString(R.string.subagent_roster_removed, removed.profile.name),
                    action = com.dokar.sonner.TextToastAction(
                        text = undoLabel,
                        onClick = { toast ->
                            drawerVm.restoreSubAgent(ownerId, removed)
                            toaster.dismiss(toast)
                        },
                    ),
                )
            }
        },
        onTeach = { lesson -> drawerVm.teachSubAgent(owner.id, desk.id, lesson) },
        onForgetLesson = { index -> drawerVm.forgetSubAgentLesson(owner.id, desk.id, index) },
        onOpenRun = onOpenRun,
    )
}

@Composable
private fun AssistantItem(
    assistant: Assistant,
    isCurrentAssistant: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (isCurrentAssistant) {
            MaterialTheme.colorScheme.surfaceVariant
        } else {
            MaterialTheme.colorScheme.surface
        },
        contentColor = MaterialTheme.colorScheme.onSurface,
        // No tonal elevation: the surface tint is terracotta and tinted the row pink.
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            UIAvatar(
                name = assistant.name,
                value = assistant.avatar,
                onUpdate = {},
                modifier = Modifier.size(40.dp),
            )
            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (isCurrentAssistant) {
                    Text(
                        text = stringResource(R.string.assistant_page_current_assistant),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
