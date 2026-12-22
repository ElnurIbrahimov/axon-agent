package me.rerere.rikkahub.service

import android.app.Application
import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.chat.ApprovalHost
import me.rerere.rikkahub.service.chat.AuxHost
import me.rerere.rikkahub.service.chat.ChatApprovalController
import me.rerere.rikkahub.service.chat.ChatAuxJobController
import me.rerere.rikkahub.service.chat.ChatCompactionController
import me.rerere.rikkahub.service.chat.ChatConversationMutationController
import me.rerere.rikkahub.service.chat.ChatNotificationController
import me.rerere.rikkahub.service.chat.ChatRoomOrchestrator
import me.rerere.rikkahub.service.chat.ChatToolAssembly
import me.rerere.rikkahub.service.chat.CompactionHost
import me.rerere.rikkahub.service.chat.MutationHost
import me.rerere.rikkahub.service.chat.NotificationHost
import me.rerere.rikkahub.service.chat.ToolAssemblyHost
import me.rerere.rikkahub.service.chat.turn.TurnHost
import me.rerere.rikkahub.service.chat.turn.TurnRunner
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * B9 (E3): the split controllers reach the engine through a narrow host each (the way RoomHost
 * works), never the whole ChatService; the room side, which still takes it, is built by lazy. It
 * replaces the "by lazy { Controller(this) }" text pins of ChatServiceSplitPinsTest, and the pins on
 * the aux and mutation controllers' title and pin writes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatServiceSeamsTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    /** Each controller with its host. */
    private val hosted: Map<Class<*>, Class<*>> = mapOf(
        ChatApprovalController::class.java to ApprovalHost::class.java,
        ChatNotificationController::class.java to NotificationHost::class.java,
        ChatToolAssembly::class.java to ToolAssemblyHost::class.java,
        ChatCompactionController::class.java to CompactionHost::class.java,
        ChatAuxJobController::class.java to AuxHost::class.java,
        ChatConversationMutationController::class.java to MutationHost::class.java,
        TurnRunner::class.java to TurnHost::class.java,
    )

    @Test
    fun `the split controllers take a narrow host, never the whole service`() {
        hosted.forEach { (controller, host) ->
            val parameters = controller.declaredConstructors.flatMap { it.parameterTypes.toList() }
            assertFalse("${controller.simpleName} takes ChatService", ChatService::class.java in parameters)
            assertTrue("${controller.simpleName} takes ${host.simpleName}", host in parameters)
        }
    }

    /**
     * The controllers that still take the whole service (the room side, parked since B7's Crew
     * rewrite) are built by lazy: one built during ChatService's construction would see it half
     * made. An eager field shows up as a field of the controller's type; a `by lazy` one as a
     * Lazy delegate.
     */
    @Test
    fun `a controller that takes the whole service is built by lazy`() {
        fun takesTheService(type: Class<*>) = type.declaredConstructors.any { ChatService::class.java in it.parameterTypes }
        for (owner in listOf(ChatService::class.java, ChatRoomOrchestrator::class.java)) {
            val eager = owner.declaredFields.filter { takesTheService(it.type) }.map { it.name }
            assertEquals("built eagerly in ${owner.simpleName}", emptyList<String>(), eager)
        }
        assertTrue(takesTheService(ChatRoomOrchestrator::class.java))
        assertEquals(Lazy::class.java, ChatService::class.java.getDeclaredField("rooms\$delegate").type)
        assertEquals(Lazy::class.java, ChatRoomOrchestrator::class.java.getDeclaredField("roomAside\$delegate").type)
    }

    /**
     * The hosted controllers too: each host reads ChatService's fields when it is called, so a
     * controller built eagerly (before `sessions` or `streamingPersistence` exist) and reading its
     * host while it is built would see them null.
     */
    @Test
    fun `the hosted controllers are built by lazy too`() {
        val eager = ChatService::class.java.declaredFields.filter { it.type in hosted.keys }.map { it.name }
        assertEquals("built eagerly", emptyList<String>(), eager)
        for (property in listOf("approval", "notifications", "toolAssembly", "compactionController", "aux", "mutations", "turns")) {
            assertEquals(property, Lazy::class.java, ChatService::class.java.getDeclaredField("$property\$delegate").type)
        }
    }

    @Test
    fun `a generated title is written as a rename, never over a newer chat`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("plan the trip to Sheki"), UIMessage.assistant("Sure.")))
        val read = rig.service.getConversationFlow(id).value
        // The chat moves on after the title job read it.
        rig.drive { rig.service.saveConversation(id, read.copy(messageNodes = read.messageNodes + MessageNode.of(UIMessage.user("and the hotel?")))) }
        // No fast model: the title falls back to his first words.
        rig.drive { rig.service.generateTitle(id, read, force = true) }
        val saved = rig.persisted(id) ?: error("the chat is gone")
        assertTrue("a title was written", saved.title.isNotBlank())
        assertEquals("the newer message stays", 3, saved.messageNodes.size)
    }

    @Test
    fun `pinning a chat writes the pin only, never the live state`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat(listOf(UIMessage.user("hi"), UIMessage.assistant("hello")))
        // A reply half written lives in memory only; a whole-row save would put it on disk.
        rig.drive {
            rig.service.updateConversationState(id) { it.copy(messageNodes = it.messageNodes + MessageNode.of(UIMessage.assistant("half a"))) }
        }
        rig.drive { rig.service.setConversationPinned(id, true) }
        val saved = rig.persisted(id) ?: error("the chat is gone")
        assertTrue(saved.isPinned)
        assertEquals(2, saved.messageNodes.size)
        assertTrue("the open chat shows it too", rig.service.getConversationFlow(id).value.isPinned)
    }

    @Test
    fun `a chat's live-update clock goes with its session, on both teardown paths`() {
        val rig = ChatEngineRig().also { rig = it }
        val notifications = rig.service.notifications
        for (teardown in listOf<(Uuid) -> Unit>({ rig.service.removeSession(it) }, { rig.service.dropSession(it) })) {
            val id = Uuid.random()
            rig.drive { rig.service.getOrCreateSession(id) }
            assertTrue(notifications.liveUpdateDue(id))
            assertFalse("held back within the interval", notifications.liveUpdateDue(id))
            rig.drive { teardown(id) }
            assertFalse("the session is gone", rig.service.sessions.containsKey(id))
            assertTrue("its clock went with it", notifications.liveUpdateDue(id))
        }
    }
}
