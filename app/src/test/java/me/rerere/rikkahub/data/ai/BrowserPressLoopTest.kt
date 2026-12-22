package me.rerere.rikkahub.data.ai

import android.app.Application
import android.content.Context
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.browser.BrowserController
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.recordingTool
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.text
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.toolCall
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Kind
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.ToolCallScope
import me.rerere.rikkahub.data.ai.tools.local.BROWSER_PRESS_TOOLS
import me.rerere.rikkahub.data.ai.tools.local.browserTargetOf
import me.rerere.rikkahub.data.ai.tools.local.createBrowserTool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Signed in to a shop in the built-in browser, with YOLO on or browser_click allowed in the chat,
 * "Place your order" was pressed with no card, though the same press in the shop's app always asks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrowserPressLoopTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private val click = """{"selector":"#go"}"""

    /** What the page says stands under the press now. */
    private var button = "Next"

    private var open: WebView? = null

    @After
    fun closePage() {
        open?.let(BrowserController::unbindForeground)
    }

    /** A page in the built-in browser: its address, and what its script answers. */
    private class Page(context: Context, private val address: String, private val answer: () -> String) : WebView(context) {
        /** The scripts that clicked something. */
        val clicks = mutableListOf<String>()
        override fun getUrl(): String? = address
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
            if (".click()" in script) clicks += script
            resultCallback?.onReceiveValue(if ("readyState" in script) "\"complete\"" else answer())
        }
    }

    private fun openPage(label: () -> String): Page =
        Page(context, "https://shop.example/cart") { JsonPrimitive(says(label()).toString()).toString() }.also {
            open = it
            BrowserController.bindForeground(it)
        }

    /** The real browser_click, run the way Re-run runs it: outside the loop, with what he once approved. */
    private fun rerun(approved: SensitiveTargets.Target?): String = offMain {
        withContext(ToolCallScope("c1", approvedTarget = approved, pressCautious = approved?.kind?.cautious == true)) {
            val tool = checkNotNull(createBrowserTool("browser_click", context))
            tool.execute(Json.parseToJsonElement("""{"selector":"12","full":true}""")).filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
        }
    }

    @Test
    fun `Re-run does not press a number that now stands for another button`() {
        val page = openPage { "Place your order" }
        val answer = rerun(approved = null)
        assertTrue(answer, "needs_approval_now" in answer && "Place your order" in answer)
        assertTrue("nothing was pressed", page.clicks.isEmpty())
    }

    @Test
    fun `Re-run presses an ordinary button, and one he had approved`() {
        var label = "Show more"
        val page = openPage { label }
        rerun(approved = null)
        assertEquals(1, page.clicks.size)
        label = "Place your order"
        rerun(approved = SensitiveTargets.Target(Kind.PAY, "Place your order", "shop.example"))
        assertEquals(2, page.clicks.size)
    }

    @Test
    fun `a press approved on a page that did not answer runs once the page says it is harmless`() = runBlocking {
        val calls = mutableListOf<String>()
        button = "Next"
        val approved = UIMessagePart.Tool(
            toolCallId = "c1",
            toolName = "browser_click",
            input = click,
            approvalState = ToolApprovalState.Approved,
            metadata = buildJsonObject {
                put(SensitiveTargets.METADATA_KEY, SensitiveTargets.Target(Kind.UNREADABLE, SensitiveTargets.NO_ANSWER_LABEL, "shop.example").toJson())
            },
        )
        val result = GenerationLoopHarness(context, listOf(text("done"))).run(
            listOf(UIMessage.user("go on"), UIMessage.assistant("").copy(parts = listOf(approved))),
            listOf(recordingTool("browser_click", needsApproval = true, calls = calls)),
            isToolAutoApproved = { true },
            probeTarget = onPage,
        )
        assertTrue(result.click().isExecuted)
        assertEquals("his Allow was not wasted", 1, calls.size)
    }

    private fun says(label: String) = buildJsonObject {
        put("labels", buildJsonArray { add(label) })
        put("button", true)
    }

    private val onPage: (String, JsonElement, Boolean) -> SensitiveTargets.Target? = { name, _, cautious ->
        if (name in BROWSER_PRESS_TOOLS) browserTargetOf(says(button), cautious, "shop.example") else null
    }

    private fun List<UIMessage>.click(id: String = "c1") =
        flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>().single { it.toolCallId == id }

    /** Runs [block] off the main thread while the main thread keeps answering, as in the app. */
    private fun <T> offMain(block: suspend () -> T): T {
        val work = CoroutineScope(Dispatchers.IO).async { block() }
        val deadline = System.currentTimeMillis() + 30_000
        while (!work.isCompleted) {
            check(System.currentTimeMillis() < deadline) { "the turn did not end" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        return runBlocking { work.await() }
    }

    @Test
    fun `placing an order in the browser asks past every grant, naming the button and the site`() {
        val calls = mutableListOf<String>()
        openPage { "Place your order" }
        val harness = GenerationLoopHarness(context, listOf(toolCall("c1", "browser_click", click), text("done")))

        // The loop's own probe on the open page; YOLO or a chat grant says yes to everything.
        val (messages, _) = offMain {
            harness.runToFailure(
                listOf(UIMessage.user("buy it")),
                listOf(recordingTool("browser_click", needsApproval = true, calls = calls)),
                isToolAutoApproved = { true },
            )
        }

        assertEquals(ToolApprovalState.Pending, messages.click().approvalState)
        assertEquals(SensitiveTargets.Target(Kind.PAY, "Place your order", "shop.example"), SensitiveTargets.of(messages.click()))
        assertTrue("nothing was pressed", calls.isEmpty())
    }

    @Test
    fun `an ordinary press in the browser still runs under a grant`() = runBlocking {
        val calls = mutableListOf<String>()
        val result = GenerationLoopHarness(context, listOf(toolCall("c1", "browser_click", click), text("done"))).run(
            listOf(UIMessage.user("go on")),
            listOf(recordingTool("browser_click", needsApproval = true, calls = calls)),
            isToolAutoApproved = { true },
            probeTarget = onPage,
        )
        assertTrue(result.click().isExecuted)
        assertEquals(1, calls.size)
    }

    @Test
    fun `a button that turned into a payment after the call was proposed is not pressed`() = runBlocking {
        val calls = mutableListOf<String>()
        var reads = 0
        val changing: (String, JsonElement, Boolean) -> SensitiveTargets.Target? = { name, input, cautious ->
            // "Next" when the call is judged, "Pay now" by the time it would run.
            button = if (reads++ == 0) "Next" else "Pay now"
            onPage(name, input, cautious)
        }
        val result = GenerationLoopHarness(context, listOf(toolCall("c1", "browser_click", click), text("done"))).run(
            listOf(UIMessage.user("go on")),
            listOf(recordingTool("browser_click", needsApproval = true, calls = calls)),
            isToolAutoApproved = { true },
            probeTarget = changing,
        )
        assertTrue("nothing was pressed", calls.isEmpty())
        val answer = result.click().output.filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
        assertTrue(answer, "needs_approval_now" in answer && "Pay now" in answer)
    }

    @Test
    fun `an approved button that changed while its card waited is not pressed`() = runBlocking {
        val calls = mutableListOf<String>()
        button = "Delete account"
        val approved = UIMessagePart.Tool(
            toolCallId = "c1",
            toolName = "browser_click",
            input = click,
            approvalState = ToolApprovalState.Approved,
            metadata = buildJsonObject {
                put(SensitiveTargets.METADATA_KEY, SensitiveTargets.Target(Kind.PAY, "Place your order", "shop.example").toJson())
            },
        )
        val result = GenerationLoopHarness(context, listOf(text("done"))).run(
            listOf(UIMessage.user("buy it"), UIMessage.assistant("").copy(parts = listOf(approved))),
            listOf(recordingTool("browser_click", needsApproval = true, calls = calls)),
            isToolAutoApproved = { true },
            probeTarget = onPage,
        )
        assertTrue("nothing was pressed", calls.isEmpty())
        assertTrue(result.click().output.filterIsInstance<UIMessagePart.Text>().any { "target_changed" in it.text })
    }

    @Test
    fun `an unattended run cannot press it`() = runBlocking {
        val calls = mutableListOf<String>()
        button = "Place your order"
        val result = GenerationLoopHarness(context, listOf(toolCall("c1", "browser_click", click), text("done"))).run(
            listOf(UIMessage.user("buy it")),
            listOf(recordingTool("browser_click", needsApproval = true, calls = calls)),
            isToolAutoApproved = { true },
            isHeadlessPerCallConsentBlock = { name, _ -> !ToolApprovalDefaults.allowedUnattended(name) },
            probeTarget = onPage,
        )
        assertTrue("$BROWSER_PRESS_TOOLS", BROWSER_PRESS_TOOLS.none(ToolApprovalDefaults::allowedUnattended))
        assertTrue(result.click().approvalState is ToolApprovalState.Denied)
        assertTrue("nothing was pressed", calls.isEmpty())
    }
}
