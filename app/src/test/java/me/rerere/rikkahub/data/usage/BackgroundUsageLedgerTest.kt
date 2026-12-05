package me.rerere.rikkahub.data.usage

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Model calls made outside a chat turn (journal, research, titles, workflows) used to reach no cost total. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackgroundUsageLedgerTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `two background calls of one kind on one day add up in one row`() = runBlocking {
        val ledger = BackgroundUsageLedger(db.backgroundUsageDao())
        ledger.recordNow("title", "conv-1", "deepseek-chat", TokenUsage(promptTokens = 100, completionTokens = 20, cachedTokens = 40, totalTokens = 120), day = "2026-11-09")
        ledger.recordNow("title", "conv-1", "deepseek-chat", TokenUsage(promptTokens = 50, completionTokens = 10, totalTokens = 60, cost = 0.002), day = "2026-11-09")
        ledger.recordNow("journal", null, "deepseek-chat", TokenUsage(promptTokens = 7, completionTokens = 3, totalTokens = 10), day = "2026-11-09")

        val rows = db.backgroundUsageDao().all()
        assertEquals(2, rows.size)
        val title = rows.single { it.source == "title" }
        assertEquals(2, title.calls)
        assertEquals(150, title.promptTokens)
        assertEquals(30, title.completionTokens)
        assertEquals(40, title.cachedTokens)
        assertEquals(0.002, title.reportedCostUsd, 1e-9)
        assertEquals("conv-1", title.conversationId)
        assertEquals("", rows.single { it.source == "journal" }.conversationId)
    }

    @Test
    fun `a background call is booked under its kind and chat`() = runBlocking {
        val ledger = BackgroundUsageLedger(db.backgroundUsageDao())
        val provider = object : me.rerere.ai.provider.Provider<me.rerere.ai.provider.ProviderSetting.OpenAI> {
            override suspend fun listModels(providerSetting: me.rerere.ai.provider.ProviderSetting.OpenAI) = emptyList<me.rerere.ai.provider.Model>()
            override suspend fun generateText(
                providerSetting: me.rerere.ai.provider.ProviderSetting.OpenAI,
                messages: List<me.rerere.ai.ui.UIMessage>,
                params: me.rerere.ai.provider.TextGenerationParams,
            ) = me.rerere.ai.provider.TextGenerationResult(
                id = "r", model = params.model.modelId,
                message = me.rerere.ai.ui.UIMessage.assistant("A title"),
                usage = TokenUsage(promptTokens = 80, completionTokens = 5, totalTokens = 85),
            )
            override suspend fun streamText(
                providerSetting: me.rerere.ai.provider.ProviderSetting.OpenAI,
                messages: List<me.rerere.ai.ui.UIMessage>,
                params: me.rerere.ai.provider.TextGenerationParams,
            ) = kotlinx.coroutines.flow.emptyFlow<me.rerere.ai.ui.StreamChunk>()
            override suspend fun generateImage(
                providerSetting: me.rerere.ai.provider.ProviderSetting,
                params: me.rerere.ai.provider.ImageGenerationParams,
            ) = kotlinx.coroutines.flow.emptyFlow<me.rerere.ai.ui.ImageGenerationItem>()
        }

        val model = me.rerere.ai.provider.Model(modelId = "deepseek-chat")
        provider.generateBackgroundText(
            source = "title",
            conversationId = "conv-9",
            providerSetting = me.rerere.ai.provider.ProviderSetting.OpenAI(),
            messages = listOf(me.rerere.ai.ui.UIMessage.user("name this chat")),
            params = me.rerere.ai.provider.TextGenerationParams(model = model),
            ledger = ledger,
        )

        val row = db.backgroundUsageDao().all().single()
        assertEquals(listOf("title", "conv-9", model.id.toString()), listOf(row.source, row.conversationId, row.modelId))
        assertEquals(80, row.promptTokens)
    }
}
