package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.dokar.sonner.rememberToasterState
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.ManagedFileDAO
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.ui.components.message.tools.prettyModelName
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import org.junit.After
import org.junit.Before
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RuntimeEnvironment
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** Calm messages (no header unless the model changes) and versions as pages (dots, swipe). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CalmMessagesTest {

    @get:Rule
    val compose = createComposeRule()

    private val deepSeek = Uuid.random()
    private val opus = Uuid.random()

    @Before
    fun startDependencies() {
        // An assistant's picture draws through UIAvatar, which takes FilesManager for picking a new
        // one; nothing here picks.
        val noFiles = Proxy.newProxyInstance(ManagedFileDAO::class.java.classLoader, arrayOf(ManagedFileDAO::class.java)) { _, _, _ ->
            null
        } as ManagedFileDAO
        startKoin {
            modules(module { single { FilesManager(RuntimeEnvironment.getApplication(), FilesRepository(noFiles), AppScope()) } })
        }
    }

    @After
    fun stopDependencies() {
        stopKoin()
    }

    @Test
    fun `a reply names its model only when the model changes`() {
        assertFalse("the first reply: the header names the model", modelChangeVisible(null, deepSeek))
        assertFalse("same model as before", modelChangeVisible(deepSeek, deepSeek))
        assertTrue("switched to another model", modelChangeVisible(deepSeek, opus))
        assertFalse("a reply with no model recorded", modelChangeVisible(deepSeek, null))
    }

    @Test
    fun `with the defaults a message has no line above it`() {
        fun header(role: MessageRole, inRoom: Boolean = false, changed: Boolean = false, name: Boolean = false, avatar: Boolean = false) =
            messageHeaderVisible(role, inRoom, showUserAvatar = avatar, showModelIcon = false, showModelName = name, modelChanged = changed)

        assertFalse(header(MessageRole.USER))
        assertFalse(header(MessageRole.ASSISTANT))
        assertTrue("a new model is named once", header(MessageRole.ASSISTANT, changed = true))
        assertFalse("a room names its speaker in the run row, not in the message", header(MessageRole.ASSISTANT, inRoom = true))
        assertFalse("even with the model name switched on", header(MessageRole.ASSISTANT, inRoom = true, name = true))
        assertTrue("the owner switched the model name on", header(MessageRole.ASSISTANT, name = true))
        assertTrue("the owner switched the avatar on", header(MessageRole.USER, avatar = true))
    }

    private val flash = Model(modelId = "deepseek-v4.1-flash", displayName = "DeepSeek V4.1 Flash")

    /** A reply's header with the faces on and the model name off, as a new install has them. */
    private fun showReplyHeader(modelChanged: Boolean, assistant: Assistant? = null) {
        val settings = Settings.dummy().let { it.copy(displaySetting = it.displaySetting.copy(showModelIcon = true, showModelName = false)) }
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides settings, LocalToaster provides rememberToasterState()) {
                MaterialTheme {
                    ChatMessageAssistantAvatar(
                        message = UIMessage.assistant("Hello"),
                        loading = false,
                        model = flash,
                        assistant = assistant,
                        modelChanged = modelChanged,
                    )
                }
            }
        }
    }

    @Test
    fun `next to the model's logo, a newly picked model is named`() {
        showReplyHeader(modelChanged = true)
        compose.onNodeWithText(prettyModelName(flash.displayName, flash.modelId)).assertExists()
    }

    @Test
    fun `next to the model's logo, the same model goes unnamed`() {
        showReplyHeader(modelChanged = false)
        compose.onNodeWithText(prettyModelName(flash.displayName, flash.modelId)).assertDoesNotExist()
    }

    @Test
    fun `next to the assistant's picture, a newly picked model is named`() {
        showReplyHeader(modelChanged = true, assistant = Assistant(name = "Ines", useAssistantAvatar = true))
        compose.onNodeWithText(prettyModelName(flash.displayName, flash.modelId)).assertExists()
    }

    @Test
    fun `a sideways drag turns to the version on that side, if there is one`() {
        assertEquals(2, versionSwipeTarget(index = 1, count = 3, dx = -120f))
        assertEquals(0, versionSwipeTarget(index = 1, count = 3, dx = 120f))
        assertNull("no earlier version: the drag is left to the drawer", versionSwipeTarget(index = 0, count = 3, dx = 120f))
        assertNull("no later version", versionSwipeTarget(index = 2, count = 3, dx = -120f))
    }

    @Test
    fun `a message with one version carries no page machinery`() {
        // Every row used to sit in an AnimatedContent with a SizeTransform, for a feature most
        // messages never use.
        assertFalse(pagesVersions(count = 1))
        assertFalse(pagesVersions(count = 0))
        assertTrue(pagesVersions(count = 2))
    }

    @Test
    fun `only a clearly sideways drag is a page turn`() {
        assertTrue(versionSwipeClaims(dx = -40f, dy = 10f))
        assertFalse("a diagonal drag stays the list's scroll", versionSwipeClaims(dx = -40f, dy = 30f))
        assertFalse(versionSwipeClaims(dx = 5f, dy = 40f))
        assertTrue(versionSwipePast(total = -80f, threshold = 72f, forward = true))
        assertFalse("pulled back under the threshold", versionSwipePast(total = -60f, threshold = 72f, forward = true))
        assertFalse("past the threshold the other way", versionSwipePast(total = 80f, threshold = 72f, forward = true))
    }

    @Test
    fun `versions show as dots and read out as their place`() {
        assertFalse(versionDotsShown(1))
        assertTrue(versionDotsShown(3))
        assertFalse("too many to count at a glance", versionDotsShown(9))
        val node = MessageNode(
            messages = listOf(UIMessage.assistant("one"), UIMessage.assistant("two"), UIMessage.assistant("three")),
            selectIndex = 1,
        )
        compose.setContent { MaterialTheme { ChatMessageBranchSelector(node = node, onUpdate = {}) } }

        compose.onNodeWithContentDescription("Version 2 of 3").assertExists()
        compose.onNodeWithText("2/3").assertDoesNotExist()
    }
}
