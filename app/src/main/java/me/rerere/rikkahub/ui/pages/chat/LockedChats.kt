package me.rerere.rikkahub.ui.pages.chat

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.biometric.BiometricManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.LockKeyhole
import me.rerere.hugeicons.stroke.LockKeyholeOpen
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.BiometricResult
import me.rerere.rikkahub.data.ai.tools.local.BiometricResultBuffer
import me.rerere.rikkahub.data.ai.tools.local.ToolHostActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.lock.LockSession
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.switchToChatPage
import me.rerere.rikkahub.ui.context.LocalNavController
import org.koin.compose.koinInject
import java.util.UUID
import kotlin.uuid.Uuid

/** The fingerprint or the phone's own PIN, pattern or password. */
private const val OWNER_AUTHENTICATORS =
    BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL

/** Whether the phone has a fingerprint or a screen lock to prove the owner with. */
fun canProveOwner(context: Context): Boolean =
    BiometricManager.from(context).canAuthenticate(OWNER_AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS

/**
 * Asks for the fingerprint or the phone's PIN through the transparent tool host. True when the
 * owner proved it; false on cancel, failure, timeout or a phone with no screen lock.
 */
suspend fun authenticateOwner(context: Context, buffer: BiometricResultBuffer, title: String): Boolean {
    if (!canProveOwner(context)) return false
    val requestId = UUID.randomUUID().toString()
    val deferred = buffer.register(requestId)
    context.startActivity(
        Intent(context, ToolHostActivity::class.java).apply {
            putExtra(ToolHostActivity.EXTRA_MODE, ToolHostActivity.MODE_BIOMETRIC)
            putExtra(ToolHostActivity.EXTRA_REQUEST_ID, requestId)
            putExtra(ToolHostActivity.EXTRA_BIO_TITLE, title)
            putExtra(ToolHostActivity.EXTRA_BIO_ALLOW_CRED, true)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    )
    val result = withTimeoutOrNull(120_000L) { deferred.await() }
    if (result == null) buffer.complete(requestId, BiometricResult.Error("timeout"))
    return result is BiometricResult.Success
}

/**
 * Shows [content] unless the chat is locked and the owner has not unlocked this session; then
 * a lock screen asks once for the fingerprint or PIN. Nothing of the chat is loaded before.
 */
@Composable
fun LockedChatGuard(conversationId: String, content: @Composable () -> Unit) {
    val loaded by LockedChats.loaded.collectAsStateWithLifecycle()
    val locked by LockedChats.ids.collectAsStateWithLifecycle()
    val unlocked by LockSession.unlocked.collectAsStateWithLifecycle()
    // Nothing until the locked list is read: at cold start it read as empty for a moment and a
    // locked chat flashed open.
    if (!loaded) return
    if (conversationId !in locked || unlocked) {
        content()
    } else {
        LockedChatGate()
    }
}

@Composable
private fun LockedChatGate() {
    val context = LocalContext.current
    val buffer = koinInject<BiometricResultBuffer>()
    val scope = rememberCoroutineScope()
    val promptTitle = stringResource(R.string.locked_chat_unlock_title)
    fun unlock() {
        scope.launch { if (authenticateOwner(context, buffer, promptTitle)) LockSession.unlock() }
    }
    // Ask once on arrival; the button asks again.
    LaunchedEffect(Unit) { unlock() }
    AppPage(title = stringResource(R.string.locked_chat_title), compact = true) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        ) {
            Icon(HugeIcons.LockKeyhole, contentDescription = null, modifier = Modifier.size(40.dp))
            Text(
                text = stringResource(R.string.locked_chat_body),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AppPrimaryButton(onClick = { unlock() }) { Text(stringResource(R.string.locked_chat_unlock)) }
        }
    }
}

/**
 * Locks or unlocks [conversationId]: the in-memory set first (so the lists reloading next see
 * it), then Settings, then a no-op write that makes the lists reload.
 */
suspend fun setChatLocked(
    repository: ConversationRepository,
    settingsStore: SettingsStore,
    conversationId: Uuid,
    locked: Boolean,
) {
    repository.setLocked(conversationId, locked) { ids ->
        settingsStore.update { it.copy(lockedChatIds = ids) }
    }
}

/**
 * The drawer row into the locked chats; shown only when some still exist. It counts with the
 * sheet's own lookup, so a locked chat in "Recently deleted" or a stale lock is not counted (the
 * row and its fingerprint prompt used to open an empty sheet). [refreshKey] changes when a chat
 * leaves or returns (the bin count).
 */
@Composable
internal fun LockedChatsRow(refreshKey: Any?, onOpen: () -> Unit) {
    val repository = koinInject<ConversationRepository>()
    val locked by LockedChats.ids.collectAsStateWithLifecycle()
    val present by produceState(initialValue = 0, locked, refreshKey) {
        value = if (locked.isEmpty()) 0 else repository.getTitlesByIds(locked.toList()).size
    }
    if (present == 0) return
    val context = LocalContext.current
    val buffer = koinInject<BiometricResultBuffer>()
    val scope = rememberCoroutineScope()
    val promptTitle = stringResource(R.string.locked_chat_unlock_title)
    SidebarRow(
        icon = HugeIcons.LockKeyhole,
        label = stringResource(R.string.locked_chats_row, present),
        onClick = {
            scope.launch {
                if (LockSession.unlocked.value || authenticateOwner(context, buffer, promptTitle)) {
                    LockSession.unlock()
                    onOpen()
                }
            }
        },
    )
}

/** The locked chats: a tap opens one, the open lock removes its lock. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun LockedChatsSheet(onDismiss: () -> Unit) {
    val repository = koinInject<ConversationRepository>()
    val settingsStore = koinInject<SettingsStore>()
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    val locked by LockedChats.ids.collectAsStateWithLifecycle()
    val untitled = stringResource(R.string.locked_chat_untitled)
    val titles by produceState(initialValue = emptyMap<String, String>(), locked) {
        value = repository.getTitlesByIds(locked.toList()).associate { it.id to it.title }
    }
    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp)
                .navigationBarsPadding(),
        ) {
            Text(
                text = stringResource(R.string.locked_chats_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
            // A locked chat in "Recently deleted" has no row: it is not offered as an empty chat.
            locked.filter { it in titles }.forEach { id ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clip(MaterialTheme.shapes.medium)
                        .clickable {
                            onDismiss()
                            switchToChatPage(navController, chatId = Uuid.parse(id))
                        }
                        .padding(start = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = titles[id]?.ifBlank { untitled } ?: untitled,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { scope.launch { setChatLocked(repository, settingsStore, Uuid.parse(id), locked = false) } }) {
                        Icon(HugeIcons.LockKeyholeOpen, contentDescription = stringResource(R.string.locked_chat_remove_lock))
                    }
                }
            }
        }
    }
}

/** The row menu's Lock: refused (with a word why) on a phone without a screen lock. */
@Composable
internal fun rememberLockChatAction(): (Uuid) -> Unit {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val needsScreenLock = stringResource(R.string.locked_chat_needs_screen_lock)
    val lockedMessage = stringResource(R.string.locked_chat_done)
    return { id ->
        if (!canProveOwner(context)) {
            toaster.show(needsScreenLock)
        } else {
            scope.launch {
                // Looked up on the tap, not while the menu draws.
                val koin = org.koin.core.context.GlobalContext.get()
                setChatLocked(koin.get<ConversationRepository>(), koin.get<SettingsStore>(), id, locked = true)
                // The owner is right here; the lock applies once the app leaves the screen.
                LockSession.unlock()
                toaster.show(lockedMessage)
            }
        }
    }
}
