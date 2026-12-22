package me.rerere.rikkahub.browser

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Kind
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The agent stops at "Place your order" in the in-app browser and asks. The card stood only in the
 * chat behind that screen, and leaving the screen to answer closed the page, so his Allow was
 * refused. The browser screen shows the card itself now.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class BrowserWaitingCardTest {

    @get:Rule
    val compose = createComposeRule()

    private var rig: ChatEngineRig? = null
    private val onScreen = mutableStateOf(true)

    @After
    fun tearDown() {
        // The screen goes before the engine it reads.
        onScreen.value = false
        compose.waitForIdle()
        BrowserController.claimForeground(null)
        BrowserController.clearTaskWindow()
        rig?.close()
    }

    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun pending(id: String, name: String, input: String = "{}", target: SensitiveTargets.Target? = null) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = name,
        input = input,
        approvalState = ToolApprovalState.Pending,
        metadata = target?.let { buildJsonObject { put(SensitiveTargets.METADATA_KEY, it.toJson()) } },
    )

    private val press = pending(
        "c1", "browser_click", """{"selector":"#go"}""",
        SensitiveTargets.Target(Kind.PAY, "Place your order", "shop.example"),
    )

    private val question = pending("q1", "ask_user", """{"questions":[{"id":"size","question":"Which size?"}]}""")

    /**
     * What waits, over a page that counts the taps it gets. [applied] is what the service answers;
     * with [leaves] an answered call is gone at once, as when the turn goes on.
     */
    private inner class Overlay(
        vararg calls: UIMessagePart.Tool,
        private val applied: Boolean = true,
        private val leaves: Boolean = false,
    ) {
        private val chat = Uuid.random()
        val waiting = mutableStateOf(calls.toList())
        val answers = mutableListOf<String>()
        var pageTaps = 0

        init {
            compose.setContent {
                CompositionLocalProvider(
                    LocalSettings provides Settings.dummy(),
                    LocalNavController provides Navigator(mutableListOf()),
                ) {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize().testTag("page").clickable { pageTaps++ })
                            WaitingCalls(waiting.value.takeIf { it.isNotEmpty() }?.let { WaitingChat(chat, it) }) { _, call, approved, scope ->
                                answers += "${call.toolCallId} $approved $scope"
                                if (leaves) waiting.value = waiting.value - call
                                applied
                            }
                        }
                    }
                }
            }
        }
    }

    /** The card's first moment, in which it takes no answer, passes. */
    private fun pauseOver() {
        compose.mainClock.advanceTimeBy(CARD_PAUSE_MS + 50)
        compose.waitForIdle()
    }

    /** A finger on the screen at [at], whatever stands there. */
    private fun tap(at: Offset) {
        compose.onRoot().performTouchInput { click(at) }
        compose.waitForIdle()
    }

    private fun middleOf(text: String): Offset = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.center

    private fun cards() = compose.onAllNodesWithTag(BROWSER_WAITING_CARD).fetchSemanticsNodes().size

    @Test
    fun `a press that pays names the button and the site, and needs a hold`() {
        val overlay = Overlay(press)
        pauseOver()

        compose.onNodeWithText("Press “Place your order” in shop.example?").assertIsDisplayed()
        compose.onNodeWithText("selector: #go").assertExists()
        compose.onNodeWithText("Deny").assertIsDisplayed()
        // Never covered by a grant, as in the chat.
        compose.onNodeWithText("Allow in this chat").assertDoesNotExist()
        compose.onNodeWithText("Always").assertDoesNotExist()

        val hold = compose.onNodeWithText("Hold to allow")
        hold.performClick()
        compose.waitForIdle()
        assertEquals("a tap is not a hold", emptyList<String>(), overlay.answers)

        hold.performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(listOf("c1 true Once"), overlay.answers)
    }

    @Test
    fun `a chat grant is offered where the chat's card offers one, a grant for good is not`() {
        val overlay = Overlay(pending("c1", "list_jobs"))
        pauseOver()

        compose.onNodeWithText("Always").assertDoesNotExist()
        compose.onNodeWithText("Allow in this chat").performClick()
        compose.waitForIdle()

        assertEquals(listOf("c1 true ChatScope"), overlay.answers)
    }

    @Test
    fun `Deny answers no for this call, and one answer is enough`() {
        val overlay = Overlay(press)
        pauseOver()

        compose.onNodeWithText("Deny").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Deny").assertIsNotEnabled()
        assertEquals(listOf("c1 false Once"), overlay.answers)
    }

    @Test
    fun `an answer that came too late leaves the card usable`() {
        Overlay(press, applied = false)
        pauseOver()

        compose.onNodeWithText("Deny").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Deny").assertIsEnabled()
    }

    @Test
    fun `several calls are asked about one after the other, in order`() {
        val second = pending("c2", "list_jobs")
        val overlay = Overlay(press, second)

        compose.onNodeWithText("Press “Place your order” in shop.example?").assertExists()
        compose.onNodeWithText("List jobs?").assertDoesNotExist()

        pauseOver()
        compose.onNodeWithText("Deny").performClick()
        overlay.waiting.value = listOf(second)
        compose.waitForIdle()

        compose.onNodeWithText("List jobs?").assertExists()
        pauseOver()
        compose.onNodeWithText("Deny").assertIsEnabled()
        overlay.waiting.value = emptyList()
        compose.waitForIdle()
        assertEquals("answered elsewhere: the card goes", 0, cards())
    }

    @Test
    fun `a tap in the card's first moment answers nothing, by finger or by TalkBack`() {
        val overlay = Overlay(pending("c1", "list_jobs"), leaves = true)

        compose.onNodeWithText("Allow").assertIsNotEnabled()
        for (button in listOf("Allow", "Allow in this chat", "Deny")) {
            tap(middleOf(button))
            compose.onNodeWithText(button).performSemanticsAction(SemanticsActions.OnClick)
        }
        compose.waitForIdle()
        assertEquals(emptyList<String>(), overlay.answers)
        assertEquals("nor does the page get it", 0, overlay.pageTaps)

        pauseOver()
        tap(middleOf("Allow"))
        assertEquals(listOf("c1 true Once"), overlay.answers)
    }

    @Test
    fun `a hold waits out the first moment too`() {
        val overlay = Overlay(press)

        compose.onNodeWithText("Hold to allow").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()

        assertEquals(emptyList<String>(), overlay.answers)
    }

    @Test
    fun `a double tap on one card does not answer the next one`() {
        val overlay = Overlay(pending("c1", "list_jobs"), pending("c2", "list_jobs"), leaves = true)
        pauseOver()
        val spot = middleOf("Allow")

        tap(spot)
        tap(spot)
        assertEquals("the second card stands there, unanswered", listOf("c1 true Once"), overlay.answers)
        assertEquals(1, cards())

        pauseOver()
        tap(spot)
        assertEquals(listOf("c1 true Once", "c2 true Once"), overlay.answers)
    }

    @Test
    fun `a second tap after the last card has gone does not reach the page`() {
        val overlay = Overlay(pending("c1", "list_jobs"), leaves = true)
        pauseOver()
        val spot = middleOf("Allow")

        tap(spot)
        assertEquals("the card is gone", 0, cards())
        tap(spot)
        assertEquals("the page is not pressed", 0, overlay.pageTaps)
        tap(Offset(spot.x, 3f))
        assertEquals("the rest of the page takes taps at once", 1, overlay.pageTaps)

        compose.mainClock.advanceTimeBy(TAP_AFTER_CARD_MS + 50)
        tap(spot)
        assertEquals("half a second later the page is all his again", 2, overlay.pageTaps)
    }

    @Test
    fun `a question waits in the chat, and one line says so and what going there costs`() {
        val overlay = Overlay(question)

        compose.onNodeWithText("Axon is waiting for your answer in the chat. Going there closes this page.").assertIsDisplayed()
        assertEquals("no card for a question", 0, cards())

        // A call the card can answer is not held up by it.
        overlay.waiting.value = listOf(question, press)
        compose.waitForIdle()
        compose.onNodeWithText("Hold to allow").assertIsDisplayed()
    }

    @Test
    fun `a long call leaves the page in sight, and its buttons are reached by scrolling`() {
        val lines = JsonPrimitive((1..60).joinToString("\n") { "line $it" }).toString()
        Overlay(pending("c1", "mcp__notes__create", """{"title":$lines,"body":$lines,"footer":$lines}"""))

        val page = compose.onNodeWithTag("page").getUnclippedBoundsInRoot()
        val card = compose.onNodeWithTag(BROWSER_WAITING_CARD).getUnclippedBoundsInRoot()
        assertTrue("$card on $page", card.height <= page.height * 0.6f + 1.dp)
        assertTrue("at the bottom: $card on $page", card.bottom <= page.bottom && card.bottom >= page.bottom - 24.dp)

        compose.onNodeWithText("Allow").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w891dp-h411dp-land")
    fun `with the phone on its side the page stands beside the card`() {
        Overlay(press)

        val page = compose.onNodeWithTag("page").getUnclippedBoundsInRoot()
        val card = compose.onNodeWithTag(BROWSER_WAITING_CARD).getUnclippedBoundsInRoot()
        assertTrue("$card on $page", card.width <= page.width / 2)
        compose.onNodeWithText("Hold to allow").assertIsDisplayed()
        compose.onNodeWithText("Deny").assertIsDisplayed()
    }

    @Test
    fun `a tap on the card never reaches the page, one above it does`() {
        val overlay = Overlay(press)

        compose.onNodeWithTag(BROWSER_WAITING_CARD).performTouchInput { click(Offset(centerX, 3f)) }
        compose.waitForIdle()
        assertEquals(0, overlay.pageTaps)

        compose.onNodeWithTag("page").performTouchInput { click(Offset(centerX, 3f)) }
        compose.waitForIdle()
        assertEquals(1, overlay.pageTaps)
    }

    @Test
    fun `a screen reader is told that something waits`() {
        Overlay(press)

        compose.onNodeWithTag(BROWSER_WAITING_CARD)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, app.getString(R.string.waiting_on_you_title)))
    }

    // ---- with the real engine behind it, and nothing the browser screen does not have ----

    private val ran = mutableListOf<String>()

    /** A chat, saved, whose last reply stopped on [tool]. */
    private fun parkedChat(rig: ChatEngineRig, tool: String = "send_note"): Uuid = rig.newChat(
        listOf(
            UIMessage.user("send it"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pending("call-1", tool))),
        ),
    )

    private fun engine(): ChatEngineRig = ChatEngineRig(
        listOf("send_note", "send_mail").map { name ->
            Tool(
                name = name,
                description = "test tool",
                needsApproval = { true },
                execute = {
                    ran += name
                    listOf(UIMessagePart.Text("sent"))
                },
            )
        },
    ).also { rig = it }

    private fun showBrowserOf(id: Uuid) = compose.setContent {
        MaterialTheme { if (onScreen.value) BrowserWaitingCard(rememberWaitingOverPage(id)) }
    }

    /** Taps [button] on the card and lets the turn go on to its end. */
    private fun answer(rig: ChatEngineRig, id: Uuid, button: String) {
        rig.provider.script(MODEL_ID, reply("done"))
        pauseOver()
        compose.onNodeWithText(button).performClick()
        compose.waitForIdle()
        rig.awaitState(id, timeoutMs = 10_000) { !rig.call(id).isPending }
        rig.awaitIdle(id, timeoutMs = 10_000)
    }

    private fun awaitText(text: String) =
        compose.waitUntil(timeoutMillis = 10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }

    private fun ChatEngineRig.call(id: Uuid) =
        service.getConversationFlow(id).value.currentMessages.flatMap { it.getTools() }.single { it.toolCallId == "call-1" }

    private fun awaitCards(count: Int) = compose.waitUntil(timeoutMillis = 10_000) { cards() == count }

    private var stops = 0

    private fun showWholeBrowserOf(id: Uuid) {
        compose.setContent {
            MaterialTheme {
                if (onScreen.value) {
                    BrowserView(
                        onWebViewReady = {},
                        onUrlChange = {},
                        onTitleChange = {},
                        onLoadProgress = {},
                        onCanGoBackChange = {},
                        onCanGoForwardChange = {},
                        canGoBackState = remember { mutableStateOf(false) },
                        canGoForwardState = remember { mutableStateOf(false) },
                        currentUrlState = remember { mutableStateOf("https://shop.example/cart") },
                        currentTitleState = remember { mutableStateOf("Cart") },
                        loadProgressState = remember { mutableStateOf(100) },
                        onClose = {},
                        onBackTap = {},
                        onForwardTap = {},
                        onRefreshTap = {},
                        onStopAi = { stops++ },
                        onNavigate = {},
                        initialUrl = "about:blank",
                        conversationId = id,
                    )
                }
            }
        }
    }

    @Test
    fun `the browser screen shows the card of the chat that opened it`() {
        val rig = engine()
        val id = parkedChat(rig)
        showWholeBrowserOf(id)

        awaitCards(1)
        compose.onNodeWithText("Deny").assertIsDisplayed()
    }

    @Test
    fun `Stop on the browser screen ends the call that waits, as in the chat`() {
        val rig = engine()
        val id = parkedChat(rig)
        BrowserController.startTaskWindow()
        BrowserController.recordAction(BrowserAiActionKind.CLICK, "#go")
        showWholeBrowserOf(id)
        awaitCards(1)

        compose.onNodeWithText(app.getString(R.string.browser_ai_stripe_stop)).performClick()

        awaitCards(0)
        assertEquals("the browser's time ends too", 1, stops)
        val closed = rig.call(id).output.filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
        assertTrue(closed, "cancelled" in closed)
        assertTrue("it never ran", ran.isEmpty())
    }

    @Test
    fun `after a restart of the app the card is there again`() {
        val rig = engine()
        val id = parkedChat(rig)
        // Nothing of the chat is in memory any more; the call waits in the database.
        rig.drive { rig.service.dropSession(id) }
        showBrowserOf(id)

        awaitCards(1)
        answer(rig, id, "Allow")
        assertEquals(listOf("send_note"), ran)
    }

    @Test
    fun `Allow over the page runs the call that waits`() {
        val rig = engine()
        val id = parkedChat(rig)
        showBrowserOf(id)
        awaitCards(1)

        answer(rig, id, "Allow")

        assertEquals(listOf("send_note"), ran)
        awaitCards(0)
    }

    @Test
    fun `Deny over the page refuses it`() {
        val rig = engine()
        val id = parkedChat(rig)
        showBrowserOf(id)
        awaitCards(1)

        answer(rig, id, "Deny")

        assertTrue(rig.call(id).approvalState is ToolApprovalState.Denied)
        assertTrue("it never ran", ran.isEmpty())
        awaitCards(0)
    }

    @Test
    fun `a call answered in Telegram or from a notice leaves the page`() {
        val rig = engine()
        val id = parkedChat(rig)
        showBrowserOf(id)
        awaitCards(1)

        rig.provider.script(MODEL_ID, reply("done"))
        rig.drive { assertTrue(rig.service.answerToolApproval(id, "call-1", approved = false)) }
        rig.awaitIdle(id, timeoutMs = 10_000)

        awaitCards(0)
    }

    @Test
    fun `the page's chat is asked about first, then the chat that opened the screen`() {
        val rig = engine()
        val opener = parkedChat(rig, "send_note")
        val onPage = parkedChat(rig, "send_mail")
        // Another chat has opened its own page here since.
        BrowserController.claimForeground(onPage.toString())
        showBrowserOf(opener)

        awaitText("Send mail?")
        answer(rig, onPage, "Allow")
        assertEquals(listOf("send_mail"), ran)

        // Nothing waits on the page's side any more: the call of the chat he can type to here shows.
        awaitText("Send note?")
        answer(rig, opener, "Allow")
        assertEquals(listOf("send_mail", "send_note"), ran)
        awaitCards(0)
    }
}
