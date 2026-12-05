package me.rerere.rikkahub.data.ai

import android.app.Application
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A reply the provider ended early says so, instead of looking finished. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CutOffReplyTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `a reply cut by the length limit is marked as cut off`() = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(UIMessage.assistant("half a sent").copy(finishReason = "length")))
        val messages = harness.run(listOf(UIMessage.user("q")), emptyList())
        assertEquals("truncated", messages.last().stopReason)
    }

    @Test
    fun `a streamed reply cut by the length limit is marked as cut off`() = runBlocking {
        val harness = GenerationLoopHarness(
            context,
            listOf(UIMessage.assistant("half a sent").copy(finishReason = "max_tokens")),
            stream = true,
        )
        val messages = harness.run(listOf(UIMessage.user("q")), emptyList())
        assertEquals("truncated", messages.last().stopReason)
    }

    @Test
    fun `a reply DeepSeek could not finish is marked as cut off`() = runBlocking {
        val harness = GenerationLoopHarness(
            context,
            listOf(UIMessage.assistant("half a sent").copy(finishReason = "insufficient_system_resource")),
        )
        val messages = harness.run(listOf(UIMessage.user("q")), emptyList())
        assertEquals("truncated", messages.last().stopReason)
    }

    @Test
    fun `a reply the provider filtered is marked as filtered, not cut off`() = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(UIMessage.assistant("I can").copy(finishReason = "content_filter")))
        val messages = harness.run(listOf(UIMessage.user("q")), emptyList())
        assertEquals("filtered", messages.last().stopReason)
    }

    @Test
    fun `a reply that ended by itself carries no mark`() = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(UIMessage.assistant("done.")))
        val messages = harness.run(listOf(UIMessage.user("q")), emptyList())
        assertNull(messages.last().stopReason)
    }
}
