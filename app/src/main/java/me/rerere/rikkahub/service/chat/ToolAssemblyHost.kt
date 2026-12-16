package me.rerere.rikkahub.service.chat

import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.StateFlow
import me.rerere.rikkahub.data.model.Conversation

/**
 * What [ChatToolAssembly] uses from the chat engine (B9, E3): the stores and managers the tools are
 * built over, the chat as it stands and its error list. Built by ChatService the way [RoomHost] is.
 */
internal interface ToolAssemblyHost {
    val context: android.content.Context
    val providerManager: me.rerere.ai.provider.ProviderManager
    val okHttpClient: okhttp3.OkHttpClient
    val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore
    val researchRunDao: me.rerere.rikkahub.data.db.dao.ResearchRunDao
    val agentRunRepository: me.rerere.rikkahub.data.agentrun.AgentRunRepository
    val localTools: me.rerere.rikkahub.data.ai.tools.LocalToolSource
    val skillManager: me.rerere.rikkahub.data.files.SkillManager
    val conversationRepo: me.rerere.rikkahub.data.repository.ConversationRepository
    val workspaceRepository: me.rerere.rikkahub.data.repository.WorkspaceRepository
    val mcpManager: me.rerere.rikkahub.data.ai.mcp.McpManager
    val toolApprovalPreferences: me.rerere.rikkahub.data.preferences.ToolApprovalPreferences

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation>
    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation)
    fun addError(error: Throwable, conversationId: Uuid?)

    /** The open session's messages once its saved chat was read; null otherwise (nothing is opened). */
    fun loadedMessages(conversationId: Uuid): List<me.rerere.ai.ui.UIMessage>?
}
