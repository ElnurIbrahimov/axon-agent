package me.rerere.rikkahub.ui.components.subagent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.res.stringResource
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.ui.context.LocalToaster

/**
 * "Add a crew member" outside the side panel (the chat's options, in a 1:1 whose assistant has no
 * crew yet): the add sheet on [lead]'s crew, shown by the chat page itself so it never waits for
 * the side panel to be on screen. [onSave] writes it (the side panel's save); a save that fails
 * keeps the sheet open and says so.
 */
@Composable
fun AddCrewMemberSheet(
    lead: Assistant,
    settings: Settings,
    onDismiss: () -> Unit,
    onSave: suspend (lead: Assistant, member: SubAgentProfile) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val haptics = rememberAppHaptics()
    val saveFailed = stringResource(R.string.subagent_roster_save_failed)
    SubAgentEditSheet(
        owner = lead,
        initial = null,
        settings = settings,
        onDismiss = onDismiss,
        onSave = { profile ->
            scope.launch {
                if (onSave(lead, profile)) {
                    onDismiss()
                } else {
                    haptics.reject()
                    toaster.show(saveFailed, type = ToastType.Error)
                }
            }
        },
    )
}
