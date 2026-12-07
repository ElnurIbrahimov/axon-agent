package me.rerere.rikkahub.subagent

import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunDao
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.agentrun.FakeAgentRunDao
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.3.6 - aggregate sub-agent cost control: a daily token budget summed from
 * the ledger, plus bounded admission waiting instead of instant concurrency-cap rejection. The
 * day also has a money limit on models paid per token, and an unreadable ledger refuses a run.
 */
class SubAgentBudgetTest {

    @Test
    fun `the budget decision trips exactly at the cap and can be disabled`() {
        assertTrue(SubAgentBudget.decide(0, 5_000) is SubAgentBudget.Decision.Ok)
        assertTrue(SubAgentBudget.decide(4_999, 5_000) is SubAgentBudget.Decision.Ok)
        assertTrue(SubAgentBudget.decide(5_000, 5_000) is SubAgentBudget.Decision.Exceeded)
        assertTrue(SubAgentBudget.decide(9_000, 5_000) is SubAgentBudget.Decision.Exceeded)
        assertTrue("0 disables the budget", SubAgentBudget.decide(9_000, 0) is SubAgentBudget.Decision.Ok)
        assertEquals(SubAgentDefaults.DAILY_TOKEN_BUDGET, 5_000_000L)
    }

    @Test
    fun `usage is read from ledger metadata and merged without dropping keys`() {
        val metadata = """
            {"label":"research","parent_assistant_id":"asst-1","tokens_in":120,"tokens_out":30}
        """.trimIndent()
        val usage = SubAgentBudget.usageOf(metadata)
        assertEquals(120, usage.inputTokens)
        assertEquals(30, usage.outputTokens)
        assertEquals(150, usage.total)
        assertEquals(SubAgentBudget.Usage(0, 0), SubAgentBudget.usageOf("not json"))
        assertEquals(SubAgentBudget.Usage(0, 0), SubAgentBudget.usageOf(null))

        val merged = SubAgentBudget.metadataWithUsage(metadata, inputTokens = 200, outputTokens = 50)
        assertEquals("research", merged["label"]!!.toString().trim('"'))
        assertEquals(200L, merged["tokens_in"]!!.toString().toLong())
        assertEquals(50L, merged["tokens_out"]!!.toString().toLong())
        assertFalse("no money key without a cost", merged.containsKey("cost_usd"))
        // A fresh row with no metadata still gets the token stamp.
        val fresh = SubAgentBudget.metadataWithUsage(null, 1, 2)
        assertEquals(1L, fresh["tokens_in"]!!.toString().toLong())
        // The run's money rides the same row and reads back.
        val paid = SubAgentBudget.metadataWithUsage(metadata, inputTokens = 200, outputTokens = 50, costUsd = 0.42)
        assertEquals(0.42, SubAgentBudget.usageOf(paid.toString()).costUsd, 1e-12)
        assertEquals("research", paid["label"]!!.toString().trim('"'))
    }

    private fun row(id: String, atMs: Long, metadata: String) = AgentRun(
        id = id,
        kind = AgentRunKind.SubAgent.wire,
        domainId = id,
        status = AgentRunStatus.succeeded.name,
        createdAtMs = atMs,
        updatedAtMs = atMs,
        metadataJson = metadata,
    )

    @Test
    fun `an unreadable run log refuses a new run instead of counting zero`() {
        runBlocking {
            val broken = object : AgentRunDao by FakeAgentRunDao() {
                override suspend fun getByKindSince(kind: String, sinceMs: Long): List<AgentRun> = error("disk I/O error")
            }
            val ledger = SubAgentBudget.usedToday(AgentRunRepository(broken))
            assertNull("a failed read is unknown, not zero", ledger)
            val refusal = SubAgentBudget.admission(ledger, LiveTally())
            assertEquals(SubAgentBudget.BUDGET_UNKNOWN, refusal?.first)
        }
    }

    @Test
    fun `today's rows give tokens and money, and an empty day reads zero`() {
        runBlocking {
            val dao = FakeAgentRunDao()
            val repo = AgentRunRepository(dao)
            val now = System.currentTimeMillis()
            assertEquals(SubAgentBudget.Spend(), SubAgentBudget.usedToday(repo, now))
            dao.insert(row("run-1", now, """{"tokens_in":1000,"tokens_out":200,"cost_usd":1.25}"""))
            dao.insert(row("run-2", now, """{"tokens_in":500,"tokens_out":100}"""))
            val today = SubAgentBudget.usedToday(repo, now)!!
            assertEquals(1_800L, today.tokens)
            assertEquals(1.25, today.usd, 1e-12)
            assertNull("a readable, quiet day lets a run start", SubAgentBudget.admission(today, LiveTally()))
        }
    }

    @Test
    fun `the money limit trips at three dollars and says it starts again tomorrow`() {
        assertEquals(3.0, SubAgentDefaults.DAILY_USD_BUDGET, 0.0)
        assertTrue(SubAgentBudget.decide(1_000, usedUsd = 2.99) is SubAgentBudget.Decision.Ok)
        val exceeded = SubAgentBudget.decide(1_000, usedUsd = 3.0) as SubAgentBudget.Decision.MoneyExceeded
        assertEquals(
            "sub-agent money limit for today is used up (\$3 of \$3 on pay-per-token models). It starts again tomorrow.",
            exceeded.detail,
        )
        assertTrue("0 switches it off", SubAgentBudget.decide(1_000, usedUsd = 50.0, budgetUsd = 0.0) is SubAgentBudget.Decision.Ok)
        // At dispatch: refused the same way as the token budget, with the money in the detail.
        val refusal = SubAgentBudget.admission(SubAgentBudget.Spend(tokens = 10_000, usd = 3.10), LiveTally())
        assertEquals("daily_budget_exceeded", refusal?.first)
        assertTrue(refusal!!.second, refusal.second.contains("\$3.1 of \$3"))
    }

    @Test
    fun `sign-ins and models on the phone count tokens only`() {
        val paidModel = Model(modelId = "gpt-test", pricePromptPerToken = 0.000002, priceCompletionPerToken = 0.000008)
        // A sign-in can carry a listed price; it is still not billed per token.
        val signInModel = Model(modelId = "gpt-test", pricePromptPerToken = 0.000002, priceCompletionPerToken = 0.000008)
        val phoneModel = Model(modelId = "gemma-local", pricePromptPerToken = 0.000001, priceCompletionPerToken = 0.000001)
        val settings = Settings(
            providers = listOf(
                ProviderSetting.OpenAI(name = "Paid", models = listOf(paidModel)),
                ProviderSetting.Codex(models = listOf(signInModel)),
                ProviderSetting.LlamaCppLocal(models = listOf(phoneModel)),
            ),
        )
        val usage = TokenUsage(promptTokens = 100_000, completionTokens = 10_000)
        fun reply(model: Model) =
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("done")), modelId = model.id, usage = usage)

        // 100k in at $2 a million plus 10k out at $8 a million.
        assertEquals(0.28, SubAgentBudget.paidUsd(listOf(reply(paidModel)), settings), 1e-9)
        assertEquals(0.0, SubAgentBudget.paidUsd(listOf(reply(signInModel), reply(phoneModel)), settings), 0.0)
        assertEquals(0.28, SubAgentBudget.paidUsd(listOf(reply(paidModel), reply(signInModel), reply(phoneModel)), settings), 1e-9)
        assertFalse(SubAgentBudget.paysPerToken(ProviderSetting.Grok()))
        assertFalse(SubAgentBudget.paysPerToken(ProviderSetting.GeminiOAuth()))
        assertTrue(SubAgentBudget.paysPerToken(ProviderSetting.Google()))

        // While a turn runs, the reply being written counts the whole turn so far.
        val ask = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Find the train times for Sam.")))
        val writing = reply(paidModel).copy(usage = TokenUsage(promptTokens = 10))
        assertEquals(0.28, SubAgentBudget.paidUsdSoFar(listOf(ask, writing), usage, settings), 1e-9)
        assertEquals(0.0, SubAgentBudget.paidUsdSoFar(listOf(ask), usage, settings), 0.0)
    }

    @Test
    fun `the budget window is the local day and admission waits are bounded`() {
        // 2026-10-18 00:00 in Asia/Baku (UTC+4) = 1792267200000 ms.
        val now = java.time.Instant.parse("2026-10-18T10:30:00Z").toEpochMilli()
        val start = SubAgentBudget.dayStartMs(now, ZoneId.of("Asia/Baku"))
        assertEquals(1792267200000L, start)
        assertTrue(start <= now)
        assertTrue(now - start < 24L * 60 * 60 * 1000)
        assertTrue(SubAgentDefaults.ADMISSION_WAIT_FOREGROUND_MS >= 60_000L)
        assertTrue(SubAgentDefaults.ADMISSION_WAIT_BACKGROUND_MS <= 10_000L)
        assertFalse("background must not wait as long as foreground",
            SubAgentDefaults.ADMISSION_WAIT_BACKGROUND_MS >= SubAgentDefaults.ADMISSION_WAIT_FOREGROUND_MS)
    }
}
